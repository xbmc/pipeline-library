import com.lesfurets.jenkins.unit.BasePipelineTest
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class BuildWindowsTest extends BasePipelineTest {
    def script
    Map params = [:]
    List scripts = []
    List checkouts = []
    List retries = []
    List workspaces = []
    List nodes = []
    List throttles = []
    List categories = []
    List environments = []
    List archived = []
    List xunit = []
    List junit = []
    List uploads = []
    List badges = []
    List existing = []
    List definitions
    Map discarder
    boolean testsFail = false
    String failOn

    @BeforeEach
    void setUp() {
        super.setUp()
        binding.getVariable('env').putAll([JOB_BASE_NAME: 'WIN-64-pipeline', BUILD_NUMBER: '7', WORKSPACE: 'C:/ws',
            BUILD_TAG: 'jenkins-WIN-64-pipeline-7'])
        binding.getVariable('currentBuild').currentResult = 'SUCCESS'
        binding.setVariable('params', params)
        binding.setVariable('buildKodi', [addonStatusBadge: { String ok, String failed -> badges << [ok, failed] }])

        helper.registerAllowedMethod('error', [String]) { String m -> throw new Exception(m) }
        helper.registerAllowedMethod('properties', [List], null)
        helper.registerAllowedMethod('buildDiscarder', [Object], null)
        helper.registerAllowedMethod('logRotator', [Map]) { Map m -> discarder = m }
        helper.registerAllowedMethod('parameters', [List]) { List d -> definitions = d }
        helper.registerAllowedMethod('choice', [Map]) { Map m -> m + [type: 'choice'] }
        helper.registerAllowedMethod('string', [Map]) { Map m -> m + [type: 'string'] }
        helper.registerAllowedMethod('booleanParam', [Map]) { Map m -> m + [type: 'boolean'] }
        helper.registerAllowedMethod('throttle', [List, Closure]) { List c, Closure body -> throttles << c; body() }
        helper.registerAllowedMethod('node', [String, Closure]) { String label, Closure body -> nodes << label; body() }
        helper.registerAllowedMethod('ws', [String, Closure]) { String d, Closure body -> workspaces << d; body() }
        helper.registerAllowedMethod('retry', [Integer, Closure]) { Integer n, Closure body -> retries << n; body() }
        helper.registerAllowedMethod('checkout', [Map]) { Map m -> checkouts << m; [GIT_COMMIT: '0123456789abcdef'] }
        helper.registerAllowedMethod('withEnv', [List, Closure]) { List e, Closure body -> environments << e; body() }
        helper.registerAllowedMethod('bat', [String]) { String s ->
            scripts << s
            if (failOn && s.contains(failOn)) {
                throw new Exception('script returned exit code 1')
            }
        }
        helper.registerAllowedMethod('fileExists', [String]) { String f -> f in existing }
        helper.registerAllowedMethod('archiveArtifacts', [Map]) { Map m -> archived << m }
        helper.registerAllowedMethod('failed', [Map]) { Map m -> m }
        helper.registerAllowedMethod('GoogleTest', [Map]) { Map m -> m }
        helper.registerAllowedMethod('xunit', [Map]) { Map m ->
            xunit << m
            if (testsFail) {
                binding.getVariable('currentBuild').currentResult = 'FAILURE'
            }
        }
        helper.registerAllowedMethod('junit', [Map]) { Map m -> junit << m }
        helper.registerAllowedMethod('sshTransfer', [Map]) { Map m -> m }
        helper.registerAllowedMethod('sshPublisherDesc', [Map]) { Map m -> m }
        helper.registerAllowedMethod('sshPublisher', [Map]) { Map m -> uploads << m }

        script = loadScript('vars/buildWindows.groovy')
        script.metaClass.addThrottleCategory = { String name, int perNode, int total -> categories << [name, perNode, total] }
    }

    List buildsteps() {
        scripts.collect { s -> (s =~ /\\([\w-]+)\.bat/)[0][1] }
    }

    @Test
    void runsTheFreestyleJobsSteps() {
        script.call(platform: 'x64')
        assert buildsteps() == ['prepare-env', 'download-dependencies', 'download-msys2', 'make-mingwlibs', 'make-addons',
            'BuildSetup', 'run-tests']
        assert scripts[0] == 'echo "TEMP: %TEMP%"\n%WORKSPACE%\\tools\\buildsteps\\windows\\x64\\prepare-env.bat'
        assert scripts[5].startsWith('set ghprbPullTitle=\n')
        assert scripts[5].endsWith('\n%WORKSPACE%\\tools\\buildsteps\\windows\\x64\\BuildSetup.bat nobinaryaddons noclean noprompt sh')
        assert nodes == ['win64 && upload']
        assert environments == [['MAXTHREADS=24', 'TEMP=C:/ws/project/BuildDependencies/scripts/tmp',
            'TMP=C:/ws/project/BuildDependencies/scripts/tmp', 'TMPDIR=C:/ws/project/BuildDependencies/scripts/tmp',
            '_MSPDBSRV_ENDPOINT_=jenkins-WIN-64-pipeline-7', 'USE_LESSMSI=YES']]
    }

    @Test
    void rejectsAnUnknownPlatform() {
        try {
            script.call(platform: 'win-arm')
            assert false
        } catch (Exception e) {
            assert e.message.contains("buildWindows: unknown platform 'win-arm'")
        }
    }

    @Test
    void runsMakeDependsWhereTheTreeHasIt() {
        existing << 'tools/buildsteps/windows/x64/make-depends.bat'
        script.call(platform: 'x64')
        assert buildsteps()[0..3] == ['prepare-env', 'make-depends', 'download-dependencies', 'download-msys2']

        scripts.clear()
        existing << 'tools/buildsteps/windows/win32/make-depends.bat'
        script.call(platform: 'win32')
        assert buildsteps() == ['prepare-env', 'make-depends', 'make-addons', 'BuildSetup', 'run-tests']
    }

    @Test
    void declaresTheFreestyleJobsParameters() {
        script.call(platform: 'x64')
        assert definitions.collect { [it.name, it.type, it.defaultValue, it.trim] } == [
            ['Configuration', 'choice', null, null], ['Revision', 'string', 'master', false],
            ['UPLOAD_RESULT', 'boolean', true, null], ['GITHUB_REPO', 'string', 'xbmc', false],
            ['RUN_TESTS', 'boolean', true, null], ['BUILD_BINARY_ADDONS', 'boolean', true, null],
            ['ADDONS', 'string', '^peripheral\\.joystick$', false]]
        assert definitions[0].choices == ['Default', 'Release', 'Debug']
        assert discarder == [daysToKeepStr: '2', artifactNumToKeepStr: '15']

        script.call(platform: 'win32')
        assert definitions.find { it.name == 'ADDONS' }.trim == true
    }

    @Test
    void buildsOneAtATimeOnEachAgentAndTwoInAll() {
        script.call(platform: 'win32')
        assert categories == [['windows/win32', 1, 2]]
        assert throttles == [['windows/win32']]
        assert nodes == ['win32 && upload']
        assert retries == [5]
        Map clone = checkouts[0].extensions[0]
        assert clone.timeout == 40
        assert clone.reference == ''
        assert !clone.honorRefspec
        assert checkouts[0].extensions[2] == [$class: 'PruneStaleBranch']
    }

    @Test
    void checksOutThePRWhenBuildingOne() {
        params.putAll([GITHUB_REPO: 'xbmc', Revision: 'PR123'])
        binding.getVariable('env').putAll([ghprbPullId: '123', ghprbGhRepository: 'xbmc/xbmc', ghprbTargetBranch: 'Omega'])
        script.call(platform: 'x64')
        assert checkouts[0].userRemoteConfigs[0].refspec.contains('+refs/pull/123/*:refs/remotes/origin/pr/123/*')
        assert workspaces == ['workspace/WIN-64-pipeline_Omega']
        assert binding.getVariable('currentBuild').displayName == 'xbmc-PR123-0123456-#7'
    }

    @Test
    void publishesTheTestsAndUploadsTheInstaller() {
        existing << 'kodi-build.x64/gtestresults.xml'
        params.putAll([UPLOAD_RESULT: true, Revision: 'master'])
        script.call(platform: 'x64')
        assert archived == [[artifacts: 'kodi-build.x64/gtestresults.xml'],
            [artifacts: 'project/Win32BuildSetup/*Setup-*-x64.exe', allowEmptyArchive: false]]
        assert xunit[0].thresholds == [[failureThreshold: '0', failureNewThreshold: '0']]
        assert xunit[0].tools[0].pattern == '**/kodi-build.x64/gtestresults.xml'
        assert badges == [['C:/ws/cmake/addons/.success', 'C:/ws/cmake/addons/.failure']]
        Map desc = uploads[0].publishers[0]
        assert desc.configName == 'Mirrors'
        assert !desc.verbose
        assert desc.transfers == [[sourceFiles: 'project/Win32BuildSetup/*Setup-*', removePrefix: 'project/Win32BuildSetup',
            remoteDirectory: 'upload', flatten: false, execTimeout: 120000,
            execCommand: 'mv upload/*Setup-*-x64.* /var/www/downloads/test-builds/windows/win64/']]
    }

    @Test
    void uploadsOnlyTheInstallerToTheNightlies() {
        params.putAll([UPLOAD_RESULT: true, Revision: 'master'])
        binding.getVariable('env').BUILD_CAUSE = 'TIMERTRIGGER'
        script.call(platform: 'win32')
        assert uploads[0].publishers[0].transfers[0].execCommand ==
            '''if [ -f "/var/www/downloads/nightlies/windows/win32/master" ]; then rm -f "/var/www/downloads/nightlies/windows/win32/master"; fi
mkdir -p "/var/www/downloads/nightlies/windows/win32/master"
mv upload/*Setup-*-x86.exe "/var/www/downloads/nightlies/windows/win32/master/"'''
    }

    @Test
    void doesNotUploadWhenTheTestsFail() {
        existing << 'kodi-build.x64/gtestresults.xml'
        testsFail = true
        script.call(platform: 'x64')
        assert xunit.size() == 1
        assert uploads.isEmpty()
        assert badges.size() == 1
    }

    @Test
    void readsUploadResultGivenAsAString() {
        params.UPLOAD_RESULT = 'false'
        script.call(platform: 'x64')
        assert nodes == ['win64']
        assert uploads.isEmpty()
    }

    @Test
    void neitherUploadsNorPublishesAFailedBuild() {
        params.UPLOAD_RESULT = true
        failOn = 'BuildSetup.bat'
        try {
            script.call(platform: 'x64')
            assert false
        } catch (Exception e) {
            assert e.message == 'script returned exit code 1'
        }
        assert !buildsteps().contains('run-tests')
        assert uploads.isEmpty()
        assert badges.size() == 1
    }

    @Test
    void buildsARM64WithoutTestsOrMingwlibs() {
        params.putAll([GITHUB_REPO: 'xbmc', Revision: 'Omega'])
        script.call(platform: 'arm64')
        assert buildsteps() == ['prepare-env', 'download-dependencies', 'download-msys2', 'make-addons', 'BuildSetup']
        assert nodes == ['winarm64']
        assert !definitions*.name.contains('RUN_TESTS')
        assert definitions.find { it.name == 'UPLOAD_RESULT' }.defaultValue == false
        assert definitions.find { it.name == 'BUILD_BINARY_ADDONS' }.defaultValue == false
        assert discarder == [numToKeepStr: '10', artifactNumToKeepStr: '15']
        assert workspaces == ['workspace/WIN-64-pipeline']
        assert script.workspaceSuffix(script.PLATFORMS['arm64'], 'xbmc', 'Piers', null, null, null) == '_Piers'
    }

    @Test
    void buildsUWPAsItsFreestyleJobDoes() {
        script.call(platform: 'x64-uwp')
        assert buildsteps() == ['prepare-env', 'download-dependencies', 'download-msys2', 'make-mingwlibs', 'make-addons',
            'BuildSetup']
        assert scripts[3].contains('make-mingwlibs.bat noprompt clean sh\n)\n')
        assert scripts[4].contains('IF "%ADDONS%" == "*" (\n    %WORKSPACE%\\tools\\buildsteps\\windows\\x64-uwp\\make-addons.bat\n')
        assert nodes == ['winUWP && upload']
        assert retries == [1]
        assert checkouts[0].extensions*.get('$class') == ['CloneOption', 'CheckoutOption']
        assert checkouts[0].extensions[0].honorRefspec
        assert workspaces == ['workspace/WIN-64-pipeline_nightly']
        Map addons = definitions.find { it.name == 'ADDONS' }
        assert addons.defaultValue == '*'
        assert definitions*.name.contains('RUN_TESTS')
        assert xunit.isEmpty()
    }

    @Test
    void keepsPRsToMasterOutOfUWPsNightlyWorkspace() {
        binding.getVariable('env').putAll([ghprbPullId: '123', ghprbGhRepository: 'xbmc/xbmc', ghprbTargetBranch: 'master'])
        script.call(platform: 'x64-uwp')
        assert workspaces == ['workspace/WIN-64-pipeline']
    }

    @Test
    void publishesUWPsTestsIfAnyTurnUp() {
        existing << 'gtestresults.xml'
        script.call(platform: 'x64-uwp')
        assert junit == [[testResults: 'gtestresults.xml', checksName: 'Tests']]
        assert archived == [[artifacts: 'gtestresults.xml', allowEmptyArchive: true],
            [artifacts: 'project/UWPBuildSetup/*-x64.msix,project/UWPBuildSetup/*-x64.cer', allowEmptyArchive: false]]
    }

    @Test
    void uploadsEachUWPPackage() {
        params.putAll([UPLOAD_RESULT: true, Revision: 'master'])
        script.call(platform: 'x64-uwp')
        Map desc = uploads[0].publishers[0]
        assert desc.verbose
        assert desc.transfers*.sourceFiles == ['project/UWPBuildSetup/*-x64.msix', 'project/UWPBuildSetup/*-x64.appxsym',
            'project/UWPBuildSetup/*-x64.appx', 'project/UWPBuildSetup/*-x64.cer']
        assert desc.transfers*.removePrefix.every { it == 'project/UWPBuildSetup' }
        assert desc.transfers*.execCommand == [
            'mv upload/*-x64.msix /var/www/downloads/test-builds/windows/uwp64/',
            'mv upload/*-x64.appxsym /var/www/downloads/test-builds/windows/uwp64/',
            'mv upload/*-x64.appx /var/www/downloads/test-builds/windows/uwp64/ || /bin/true',
            'mv upload/*-x64.cer /var/www/downloads/test-builds/windows/uwp64/']

        uploads.clear()
        binding.getVariable('env').UPSTREAM_BUILD_CAUSE = 'TIMERTRIGGER'
        script.call(platform: 'x64-uwp')
        List commands = uploads[0].publishers[0].transfers*.execCommand
        assert commands*.readLines()*.last() == [
            'mv upload/*-x64.msix "/var/www/downloads/nightlies/windows/uwp64/master/"',
            'mv upload/*-x64.appxsym "/var/www/downloads/nightlies/windows/uwp64/master/"',
            'mv upload/*-x64.appx "/var/www/downloads/nightlies/windows/uwp64/master/" || /bin/true',
            'mv upload/*-x64.cer "/var/www/downloads/nightlies/windows/uwp64/master/" || /bin/true']
    }

    @Test
    void keepsTheInstallerWithoutUploadingIt() {
        params.UPLOAD_RESULT = false
        script.call(platform: 'arm64')
        assert uploads.isEmpty()
        assert archived == [[artifacts: 'project/Win32BuildSetup/*Setup-*-arm64.exe', allowEmptyArchive: false]]
    }

    @Test
    void allowsAMissingInstallerOnlyInAFailedBuild() {
        failOn = 'download-msys2'
        try {
            script.call(platform: 'win32')
        } catch (Exception e) {
        }
        assert archived == [[artifacts: 'project/Win32BuildSetup/*Setup-*-x86.exe', allowEmptyArchive: true]]
    }
}
