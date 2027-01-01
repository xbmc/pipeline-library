import com.lesfurets.jenkins.unit.declarative.AgentDeclaration
import com.lesfurets.jenkins.unit.declarative.DeclarativePipelineTest
import com.lesfurets.jenkins.unit.declarative.ParametersDeclaration
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class BuildWindowsTest extends DeclarativePipelineTest {
    def script
    Map params = [:]
    List scripts = []
    List stagesRun = []
    List checkouts = []
    List retries = []
    List workspaces = []
    int oneAtATime = 0
    def common
    List environments = []
    List archived = []
    List junit = []
    List uploads = []
    List workspaceFiles = []
    List badges = []
    List existing = []
    List definitions = []
    Map discarder
    boolean testsFail = false
    List issues = []
    String failOn

    @BeforeEach
    void setUp() {
        super.setUp()
        helper.registerAllowedMethod('stage', [String, Closure]) { String n, Closure c -> stagesRun << n; c() }
        helper.registerAllowedMethod('releaseBranch', [String, String]) { String repo, String revision -> null }
        TrackedBuild.install(binding)
        common = loadScript('vars/platformCommon.groovy')
        common.metaClass.addonStatusBadge = { String ok, String failed -> badges << [ok, failed] }
        binding.setVariable('platformCommon', common)
        binding.getVariable('env').putAll([JOB_BASE_NAME: 'WIN-64-pipeline', BUILD_NUMBER: '7', WORKSPACE: 'C:/ws',
            BUILD_TAG: 'jenkins-WIN-64-pipeline-7'])
        binding.getVariable('currentBuild').currentResult = 'SUCCESS'
        binding.setVariable('params', params)

        helper.registerAllowedMethod('error', [String]) { String m -> throw new Exception(m) }
        helper.registerAllowedMethod('buildDiscarder', [Object], null)
        helper.registerAllowedMethod('logRotator', [Map]) { Map m -> discarder = m.findAll { it.value != null } }
        // The library's declarative pipeline doesn't call these for us: record what it declares
        ParametersDeclaration.metaClass.choice = { Map m -> definitions << m + [type: 'choice'] }
        ParametersDeclaration.metaClass.string = { Map m -> definitions << m + [type: 'string'] }
        ParametersDeclaration.metaClass.booleanParam = { Map m -> definitions << m + [type: 'boolean'] }
        AgentDeclaration.metaClass.customWorkspace = { String w -> workspaces << w }
        helper.registerAllowedMethod('disableConcurrentBuilds', [], { -> oneAtATime++ })
        helper.registerAllowedMethod('retry', [Integer, Closure]) { Integer n, Closure body ->
            retries << n
            for (int i = 1; ; i++) {
                try {
                    return body()
                } catch (InterruptedException e) {
                    throw e
                } catch (Exception e) {
                    if (i >= n) {
                        throw e
                    }
                }
            }
        }
        helper.registerAllowedMethod('checkout', [Map]) { Map m -> checkouts << m; [GIT_COMMIT: '0123456789abcdef'] }
        helper.registerAllowedMethod('withEnv', [List, Closure]) { List e, Closure body -> environments << e; body() }
        helper.registerAllowedMethod('bat', [String]) { String s ->
            scripts << s
            if (failOn && s.contains(failOn)) {
                throw new Exception('script returned exit code 1')
            }
        }
        helper.registerAllowedMethod('isUnix', [], { -> false })
        helper.registerAllowedMethod('bat', [Map]) { Map m -> listing((m.script =~ /\(([^)]*)\)/)[0][1].tokenize(' ')) }
        helper.registerAllowedMethod('fileExists', [String]) { String f -> f in existing }
        helper.registerAllowedMethod('archiveArtifacts', [Map]) { Map m -> archived << m }
        helper.registerAllowedMethod('junit', [Map]) { Map m -> junit << m; [failCount: testsFail ? 2 : 0] }
        helper.registerAllowedMethod('msBuild', [], { -> 'msBuild' })
        helper.registerAllowedMethod('includeFile', [String]) { String f -> "include:${f}".toString() }
        helper.registerAllowedMethod('excludeFile', [String]) { String f -> "exclude:${f}".toString() }
        helper.registerAllowedMethod('recordIssues', [Map]) { Map m -> issues << m }
        helper.registerAllowedMethod('sshTransfer', [Map]) { Map m -> m }
        helper.registerAllowedMethod('sshPublisherDesc', [Map]) { Map m -> m }
        helper.registerAllowedMethod('sshPublisher', [Map]) { Map m -> uploads << m }

        workspaceFiles.addAll(['x64', 'x86', 'arm64'].collectMany { a ->
            ['exe', 'pdb'].collect { "project/Win32BuildSetup/KodiSetup-20261216-abcdef0-master-${a}.${it}".toString() } })
        workspaceFiles.addAll(['msix', 'appxsym', 'appx', 'cer'].collect { "project/UWPBuildSetup/Kodi-20261216-master-x64.${it}".toString() })

        script = loadScript('vars/buildWindows.groovy')
    }

    /** What `for %f in (patterns)` prints for the workspace's files: the ones the globs match, with backslashes. */
    String listing(List patterns) {
        patterns.collectMany { String pattern ->
            String re = pattern.replace('\\', '/').split('\\*', -1).collect { java.util.regex.Pattern.quote(it) }.join('[^/]*')
            workspaceFiles.findAll { it ==~ re }
        }*.replace('/', '\\').join('\n')
    }

    @AfterEach
    void restoreDeclarations() {
        GroovySystem.metaClassRegistry.removeMetaClass(ParametersDeclaration)
        GroovySystem.metaClassRegistry.removeMetaClass(AgentDeclaration)
    }

    List nodes() {
        helper.callStack.findAll { it.methodName == 'echo' }.collect { (it.args[0] =~ /Executing on agent \[label:(.*?)\]/) }
            .findAll { it && it[0][1] != 'none' }.collect { it[0][1] }
    }

    List buildsteps() {
        scripts.findAll { !it.startsWith('ren ') }.collect { s -> (s =~ /\\([\w-]+)\.bat/)[0][1] }
    }

    @Test
    void runsTheFreestyleJobsSteps() {
        params.putAll([BUILD_BINARY_ADDONS: true, RUN_TESTS: true])
        script.call(platform: 'x64')
        assert buildsteps() == ['prepare-env', 'download-dependencies', 'download-msys2', 'make-mingwlibs', 'make-addons',
            'BuildSetup', 'run-tests']
        assert scripts[0] == 'echo "TEMP: %TEMP%"\n%WORKSPACE%\\tools\\buildsteps\\windows\\x64\\prepare-env.bat'
        assert scripts[5].startsWith('set ghprbPullTitle=\n')
        assert scripts[5].endsWith('\n%WORKSPACE%\\tools\\buildsteps\\windows\\x64\\BuildSetup.bat nobinaryaddons noclean noprompt sh')
        assert nodes() == ['win64']
        assert environments == [['MAXTHREADS=24', 'TEMP=C:/ws/project/BuildDependencies/scripts/tmp',
            'TMP=C:/ws/project/BuildDependencies/scripts/tmp', 'TMPDIR=C:/ws/project/BuildDependencies/scripts/tmp',
            '_MSPDBSRV_ENDPOINT_=jenkins-WIN-64-pipeline-7', 'USE_LESSMSI=YES']] * 5
    }

    @Test
    void runsTheStagesInTheUnifiedOrderAndSkipsWhatIsNotAskedFor() {
        params.UPLOAD_RESULT = false
        script.call(platform: 'x64')
        assert stagesRun == ['Checkout', 'Prepare', 'Depends', 'Build']
        assert buildsteps() == ['prepare-env', 'download-dependencies', 'download-msys2', 'make-mingwlibs', 'BuildSetup']
        stagesRun.clear()
        params.putAll([BUILD_BINARY_ADDONS: true, RUN_TESTS: true, UPLOAD_RESULT: true])
        script.call(platform: 'x64')
        assert stagesRun == ['Checkout', 'Prepare', 'Depends', 'Binary addons', 'Build', 'Tests', 'Upload']
    }

    @Test
    void readsTheFlagsAsStringsWhenTheJobHasNoParametersYet() {
        params.putAll([BUILD_BINARY_ADDONS: 'false', RUN_TESTS: 'false', UPLOAD_RESULT: 'false'])
        script.call(platform: 'x64')
        assert stagesRun == ['Checkout', 'Prepare', 'Depends', 'Build']
        stagesRun.clear()
        params.putAll([BUILD_BINARY_ADDONS: 'true', RUN_TESTS: 'true', UPLOAD_RESULT: 'true'])
        script.call(platform: 'x64')
        assert stagesRun == ['Checkout', 'Prepare', 'Depends', 'Binary addons', 'Build', 'Tests', 'Upload']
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
        params.putAll([BUILD_BINARY_ADDONS: true, RUN_TESTS: true])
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
            ['Configuration', 'choice', null, null], ['Revision', 'string', 'master', true],
            ['GITHUB_REPO', 'string', 'xbmc', null], ['BUILD_BINARY_ADDONS', 'boolean', true, null],
            ['ADDONS', 'string', '^peripheral\\.joystick$', true], ['RUN_TESTS', 'boolean', true, null],
            ['UPLOAD_RESULT', 'boolean', true, null]]
        assert definitions[0].choices == ['Default', 'Debug', 'Release']
        assert discarder == [daysToKeepStr: '7', numToKeepStr: '35', artifactNumToKeepStr: '20']
    }

    @Test
    void buildsOneAtATime() {
        script.call(platform: 'win32')
        assert oneAtATime == 1
        assert nodes() == ['win32']
    }

    @Test
    void checksOutTheSameWayOnEveryPlatform() {
        ['x64', 'win32', 'arm64', 'x64-uwp'].each { script.call(platform: it) }
        assert retries.findAll { it == 5 } == [5, 5, 5, 5]
        assert checkouts*.extensions.every { it == [
            [$class: 'CloneOption', shallow: false, noTags: false, reference: 'C:/ws/../kodi', timeout: 60, depth: 0, honorRefspec: true],
            [$class: 'CheckoutOption', timeout: 20], [$class: 'PruneStaleBranch']] }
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
        params.putAll([UPLOAD_RESULT: true, Revision: 'master', RUN_TESTS: true])
        script.call(platform: 'x64')
        assert archived == [[artifacts: 'kodi-build.x64/gtestresults.xml', allowEmptyArchive: true],
            [artifacts: 'project/Win32BuildSetup/*Setup-*-x64.exe', allowEmptyArchive: false]]
        assert junit == [[testResults: 'kodi-build.x64/gtestresults.xml', checksName: 'Tests']]
        assert badges == [['C:/ws/cmake/addons/.success', 'C:/ws/cmake/addons/.failure']]
        assert uploads.size() == 1
        List descs = uploads[0].publishers
        assert descs*.configName == ['mirrors-upload', 'jenkins-move-kodi']
        assert descs[0].transfers == [[sourceFiles: 'project/Win32BuildSetup/KodiSetup-20261216-abcdef0-master-7-x64.exe,' +
            'project/Win32BuildSetup/KodiSetup-20261216-abcdef0-master-7-x64.pdb', flatten: true]]
        assert descs[1].transfers == [[execCommand: '/usr/local/bin/jenkins-move-kodi.sh ' +
            'KodiSetup-20261216-abcdef0-master-7-x64.exe,KodiSetup-20261216-abcdef0-master-7-x64.pdb test-builds/windows/win64', execTimeout: 120000]]
    }

    @Test
    void recordsTheCompilerWarningsWithoutALimit() {
        script.call(platform: 'x64')
        assert issues == [[tools: ['msBuild'], skipBlames: true, filters: ['include:xbmc/.*', 'exclude:.*/tools/depends/.*']]]
    }

    @Test
    void recordsNoWarningsForAFailedBuild() {
        binding.getVariable('currentBuild').currentResult = 'FAILURE'
        script.call(platform: 'x64')
        assert issues.isEmpty()
    }

    @Test
    void renamesThePackagesToCarryTheBuildNumber() {
        params.putAll([UPLOAD_RESULT: true, Revision: 'master'])
        script.call(platform: 'x64')

        assert scripts.findAll { it.startsWith('ren ') } == ['exe', 'pdb'].collect {
            'ren "project\\Win32BuildSetup\\KodiSetup-20261216-abcdef0-master-x64.' + it + '" ' +
                '"KodiSetup-20261216-abcdef0-master-7-x64.' + it + '"'
        }
    }

    @Test
    void uploadsOnlyTheInstallerToTheNightlies() {
        params.putAll([UPLOAD_RESULT: true, Revision: 'master'])
        binding.getVariable('env').BUILD_CAUSE = 'TIMERTRIGGER'
        script.call(platform: 'win32')
        assert uploads[0].publishers[0].transfers == [[sourceFiles: 'project/Win32BuildSetup/KodiSetup-20261216-abcdef0-master-7-x86.exe',
            flatten: true]]
        assert uploads[0].publishers[1].transfers[0].execCommand == '/usr/local/bin/jenkins-move-kodi.sh ' +
            'KodiSetup-20261216-abcdef0-master-7-x86.exe nightlies/windows/win32/master'
    }

    @Test
    void failsTheBuildWhenAnInstallerIsMissing() {
        params.putAll([UPLOAD_RESULT: true, Revision: 'master'])
        workspaceFiles.removeAll { it.endsWith('-x86.exe') || it.endsWith('-x86.pdb') }
        try {
            script.call(platform: 'win32')
            assert false
        } catch (Exception e) {
            assert (e.cause ?: e).message == 'buildWindows: no file matches project/Win32BuildSetup/*Setup-*-x86.exe'
        }
        assert uploads.isEmpty()
    }

    @Test
    void failsATestBuildThatHasOnlyTheSymbols() {
        params.putAll([UPLOAD_RESULT: true, Revision: 'master'])
        workspaceFiles.removeAll { it.endsWith('-x86.exe') }
        try {
            script.call(platform: 'win32')
            assert false
        } catch (Exception e) {
            assert (e.cause ?: e).message == 'buildWindows: no file matches project/Win32BuildSetup/*Setup-*-x86.exe'
        }
        assert uploads.isEmpty()
    }

    @Test
    void doesNotUploadWhenTheTestsFail() {
        existing << 'kodi-build.x64/gtestresults.xml'
        testsFail = true
        params.RUN_TESTS = true
        script.call(platform: 'x64')
        assert junit.size() == 1
        assert binding.getVariable('currentBuild').result == 'FAILURE'
        assert uploads.isEmpty()
        assert badges.size() == 1
    }

    @Test
    void readsUploadResultGivenAsAString() {
        params.UPLOAD_RESULT = 'false'
        script.call(platform: 'x64')
        assert nodes() == ['win64']
        assert uploads.isEmpty()
    }

    @Test
    void stopsAtTheFirstFailedStep() {
        failOn = 'BuildSetup.bat'
        try {
            script.call(platform: 'x64')
            assert false
        } catch (Exception e) {
            assert (e.cause ?: e).message == 'script returned exit code 1'
        }
        assert !buildsteps().contains('run-tests')
    }

    @Test
    void buildsARM64WithoutTestsOrMingwlibs() {
        params.putAll([GITHUB_REPO: 'xbmc', Revision: 'Omega', BUILD_BINARY_ADDONS: true, RUN_TESTS: true])
        script.call(platform: 'arm64')
        assert buildsteps() == ['prepare-env', 'download-dependencies', 'download-msys2', 'make-addons', 'BuildSetup']
        assert nodes() == ['winarm64']
        assert definitions.find { it.name == 'RUN_TESTS' }.defaultValue == false
        assert definitions.find { it.name == 'UPLOAD_RESULT' }.defaultValue == false
        assert definitions.find { it.name == 'BUILD_BINARY_ADDONS' }.defaultValue == false
        assert discarder == [daysToKeepStr: '7', numToKeepStr: '35', artifactNumToKeepStr: '20']
        assert workspaces == ['workspace/WIN-64-pipeline_Omega']
    }

    @Test
    void buildsUWPAsItsFreestyleJobDoes() {
        params.putAll([BUILD_BINARY_ADDONS: true, RUN_TESTS: true])
        script.call(platform: 'x64-uwp')
        assert buildsteps() == ['prepare-env', 'download-dependencies', 'download-msys2', 'make-mingwlibs', 'make-addons',
            'BuildSetup']
        assert scripts[3].contains('make-mingwlibs.bat noprompt clean sh\n)\n')
        assert scripts[4].contains('IF "%ADDONS%" == "*" (\n  %WORKSPACE%\\tools\\buildsteps\\windows\\x64-uwp\\make-addons.bat\n')
        assert nodes() == ['winUWP']
        assert workspaces == ['']
        Map addons = definitions.find { it.name == 'ADDONS' }
        assert addons.defaultValue == '*'
        assert definitions*.name.contains('RUN_TESTS')
        assert junit.isEmpty()
    }

    @Test
    void uploadsEachUWPPackage() {
        params.putAll([UPLOAD_RESULT: true, Revision: 'master'])
        script.call(platform: 'x64-uwp')
        String base = 'project/UWPBuildSetup/Kodi-20261216-master-7-x64'
        assert uploads[0].publishers[0].transfers == [[sourceFiles: "${base}.msix,${base}.appxsym,${base}.appx,${base}.cer",
            flatten: true]]
        assert uploads[0].publishers[1].transfers[0].execCommand == '/usr/local/bin/jenkins-move-kodi.sh ' +
            'Kodi-20261216-master-7-x64.msix,Kodi-20261216-master-7-x64.appxsym,Kodi-20261216-master-7-x64.appx,' +
            'Kodi-20261216-master-7-x64.cer test-builds/windows/uwp64'

        uploads.clear()
        binding.getVariable('env').UPSTREAM_BUILD_CAUSE = 'TIMERTRIGGER'
        script.call(platform: 'x64-uwp')
        assert uploads[0].publishers[1].transfers[0].execCommand.endsWith(' nightlies/windows/uwp64/master')
    }

    @Test
    void uploadsWithoutTheUWPPackagesThatMayBeMissing() {
        params.putAll([UPLOAD_RESULT: true, Revision: 'master'])
        workspaceFiles.removeAll { it.endsWith('.appx') }
        script.call(platform: 'x64-uwp')
        assert uploads[0].publishers[0].transfers[0].sourceFiles.tokenize(',')*.tokenize('.').collect { it.last() } ==
            ['msix', 'appxsym', 'cer']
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
        binding.getVariable('currentBuild').currentResult = 'FAILURE'
        script.publishResults(script.PLATFORMS.win32)
        assert archived == [[artifacts: 'project/Win32BuildSetup/*Setup-*-x86.exe', allowEmptyArchive: true]]
        assert badges.size() == 1
        assert uploads.isEmpty()
    }
}
