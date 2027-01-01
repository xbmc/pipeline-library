import com.lesfurets.jenkins.unit.declarative.AgentDeclaration
import com.lesfurets.jenkins.unit.declarative.DeclarativePipelineTest
import com.lesfurets.jenkins.unit.declarative.ParametersDeclaration
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class BuildDarwinTest extends DeclarativePipelineTest {
    def script
    Map params = [:]
    List scripts = []
    List checkouts = []
    List workspaces = []
    int oneAtATime = 0
    def common
    List credentials = []
    List stagesRun = []
    List environments = []
    List archived = []
    List junit = []
    int failures = 0
    List issues = []
    List uploads = []
    List workspaceFiles = []
    List badges = []
    List definitions = []
    Map discarder
    boolean testResults = false
    String failOn

    @BeforeEach
    void setUp() {
        super.setUp()
        helper.registerAllowedMethod('releaseBranch', [String, String]) { String repo, String revision -> null }
        TrackedBuild.install(binding)
        helper.registerAllowedMethod('stage', [String, Closure]) { String n, Closure c -> stagesRun << n; c() }
        common = loadScript('vars/platformCommon.groovy')
        common.metaClass.addonStatusBadge = { String ok, String failed -> badges << [ok, failed] }
        binding.setVariable('platformCommon', common)
        binding.getVariable('env').putAll([JOB_BASE_NAME: 'OSX-64-pipeline', BUILD_NUMBER: '7', WORKSPACE: '/ws'])
        helper.registerAllowedMethod('excludeCategory', [String]) { String c -> "exclude:${c}".toString() }
        binding.setVariable('params', params)

        helper.registerAllowedMethod('error', [String]) { String m -> throw new Exception(m) }
        helper.registerAllowedMethod('buildDiscarder', [Object], null)
        helper.registerAllowedMethod('logRotator', [Map]) { Map m -> discarder = m }
        // The library's declarative pipeline doesn't call these for us: record what it declares
        ParametersDeclaration.metaClass.choice = { Map m -> definitions << m + [type: 'choice'] }
        ParametersDeclaration.metaClass.string = { Map m -> definitions << m + [type: 'string'] }
        ParametersDeclaration.metaClass.booleanParam = { Map m -> definitions << m + [type: 'boolean'] }
        AgentDeclaration.metaClass.customWorkspace = { String w -> workspaces << w }
        helper.registerAllowedMethod('disableConcurrentBuilds', [], { -> oneAtATime++ })
        helper.registerAllowedMethod('ansiColor', [String], null)
        helper.registerAllowedMethod('retry', [Integer, Closure]) { Integer n, Closure body ->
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
        helper.registerAllowedMethod('certificate', [Map]) { Map m -> m.credentialsId }
        helper.registerAllowedMethod('usernamePassword', [Map]) { Map m -> m.credentialsId }
        helper.registerAllowedMethod('file', [Map]) { Map m -> m.credentialsId }
        helper.registerAllowedMethod('withEnv', [List, Closure]) { List e, Closure body -> environments << e; body() }
        helper.registerAllowedMethod('withCredentials', [List, Closure]) { List c, Closure body -> credentials = c; body() }
        helper.registerAllowedMethod('isUnix', [], { -> true })
        helper.registerAllowedMethod('sh', [Map]) { Map m -> listing((m.script =~ /ls -1 -d (.*?) 2>/)[0][1].tokenize(' ')) }
        helper.registerAllowedMethod('sh', [String]) { String s ->
            scripts << s
            if (failOn && s.contains(failOn)) {
                throw new Exception('script returned exit code 1')
            }
        }
        helper.registerAllowedMethod('fileExists', [String]) { String f -> f == 'gtestresults.xml' && testResults }
        helper.registerAllowedMethod('junit', [Map]) { Map m -> junit << m; [failCount: failures] }
        helper.registerAllowedMethod('archiveArtifacts', [Map]) { Map m -> archived << m }
        helper.registerAllowedMethod('clang', [], { -> 'clang' })
        helper.registerAllowedMethod('includeFile', [String]) { String f -> "include:${f}".toString() }
        helper.registerAllowedMethod('excludeFile', [String]) { String f -> "exclude:${f}".toString() }
        helper.registerAllowedMethod('recordIssues', [Map]) { Map m -> issues << m }
        helper.registerAllowedMethod('sshTransfer', [Map]) { Map m -> m }
        helper.registerAllowedMethod('sshPublisherDesc', [Map]) { Map m -> m }
        helper.registerAllowedMethod('sshPublisher', [Map]) { Map m -> uploads << m }

        workspaceFiles.addAll(['tools/darwin/packaging/osx/kodi-20261216-abcdef0-master-x86_64.dmg',
            'tools/darwin/packaging/osx/kodi-20261216-abcdef0-master-arm64.dmg',
            'tools/darwin/packaging/ios/kodi-20261216-abcdef0-master-ios64.deb',
            'tools/darwin/packaging/ios/kodi-20261216-abcdef0-master-ios64.ipa',
            'tools/darwin/packaging/tvos/kodi-20261216-abcdef0-master-tvos.deb'])

        script = loadScript('vars/buildDarwin.groovy')
    }

    /** What `ls -1 -d <patterns>` prints for the workspace's files: the ones the globs match. */
    String listing(List patterns) {
        patterns.collectMany { String pattern ->
            String re = pattern.split('\\*', -1).collect { java.util.regex.Pattern.quote(it) }.join('[^/]*')
            workspaceFiles.findAll { it ==~ re }
        }.join('\n')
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
        scripts.collect { s -> (s =~ /buildsteps\/([\w-]+)\/([\w-]+)/).findAll()*.getAt(2).last() }
    }

    @Test
    void runsTheFreestyleJobsStepsForEachMac() {
        params.RUN_TESTS = true
        script.call(platform: 'osx64')
        assert buildsteps() == ['prepare-depends', 'configure-depends', 'make-depends', 'prepare-xbmc', 'configure-xbmc',
            'make-xbmc', 'package', 'run-tests']
        assert scripts.every { !it.contains('@DIR@') && !it.contains('@ARCH@') }
        assert scripts[6].contains('kodi-$(getBuildRevDateStr)-x86_64.dmg')
        assert nodes() == ['osx-x86_64']

        scripts.clear()
        script.call(platform: 'osx-arm64')
        assert scripts.every { !it.contains('osx64') }
        assert scripts[0].contains('buildsteps/osx-arm64/prepare-depends')
        assert scripts[6].contains('kodi-$(getBuildRevDateStr)-arm64.dmg')
        assert nodes() == ['osx-x86_64', 'osx-arm64']
    }

    @Test
    void runsTheStagesInTheUnifiedOrderAndSkipsTheTestsWhenNotAsked() {
        params.UPLOAD_RESULT = false
        script.call(platform: 'osx64')
        assert stagesRun == ['Checkout', 'Prepare', 'Depends', 'Build', 'Package']
        assert !scripts.any { it.contains('run-tests') }
        stagesRun.clear()
        params.putAll([RUN_TESTS: true, UPLOAD_RESULT: true])
        script.call(platform: 'osx64')
        assert stagesRun == ['Checkout', 'Prepare', 'Depends', 'Build', 'Package', 'Tests', 'Upload']
    }

    @Test
    void readsRunTestsAsAStringWhenTheJobHasNoParametersYet() {
        params.putAll([RUN_TESTS: 'false', UPLOAD_RESULT: 'false'])
        script.call(platform: 'osx64')
        assert stagesRun == ['Checkout', 'Prepare', 'Depends', 'Build', 'Package']
        stagesRun.clear()
        params.putAll([RUN_TESTS: 'true', UPLOAD_RESULT: 'true'])
        script.call(platform: 'osx64')
        assert stagesRun == ['Checkout', 'Prepare', 'Depends', 'Build', 'Package', 'Tests', 'Upload']
    }

    @Test
    void signsWithAPerJobKeychainAddressedByItsFullPath() {
        script.call(platform: 'osx-arm64')
        String signing = scripts.find { it.contains('security create-keychain') }
        assert signing.contains('export KEYCHAIN_CODESIGN_NAME="${KEYCHAIN_CODESIGN_NAME}-${JOB_BASE_NAME}"')
        assert signing.contains('KEYCHAIN_PATH="$HOME/Library/Keychains/$KEYCHAIN_CODESIGN_NAME-db"')
        assert signing.readLines().findAll { it.contains('security ') && it.contains('$KEYCHAIN_CODESIGN_NAME') }.isEmpty()
        assert signing.contains('export NOTARYTOOL_KEYCHAIN_PATH="$KEYCHAIN_PATH"')
    }

    @Test
    void rejectsAnUnknownPlatform() {
        try {
            script.call(platform: 'watchos')
            assert false
        } catch (Exception e) {
            assert e.message.contains("buildDarwin: unknown platform 'watchos'")
        }
    }

    @Test
    void signsWithTheJobsCredentials() {
        script.call(platform: 'osx64')
        assert credentials == ['macos-dev-cert', 'macOS-keychain-codesigning', 'macos-notarytool-key']
        assert scripts[4].contains("--key-id '8PJBRMFK8R'")
        assert scripts[4].contains('| openssl x509 -noout -fingerprint -sha1 \\\n')
    }

    @Test
    void declaresTheFreestyleJobsParameters() {
        script.call(platform: 'osx-arm64')
        assert definitions.collect { [it.name, it.type, it.defaultValue] } == [
            ['Configuration', 'choice', null], ['Revision', 'string', 'master'], ['GITHUB_REPO', 'string', 'xbmc'],
            ['SDK_VERSION', 'choice', null], ['BUILD_BINARY_ADDONS', 'boolean', true],
            ['ADDONS', 'string', '^peripheral\\.joystick$'], ['RUN_TESTS', 'boolean', true],
            ['UPLOAD_RESULT', 'boolean', true], ['XCODE_APP', 'choice', null]]
        assert definitions[3].choices == ['Default', '26.0', '15.0', '14.2', '13.1']
        definitions.clear()
        script.call(platform: 'osx64')
        assert definitions[3].choices == ['Default', '26.0', '15.0', '14.2', '13.1']
        assert discarder == [daysToKeepStr: '7', numToKeepStr: '35', artifactNumToKeepStr: '20']
    }

    @Test
    void buildsOneAtATime() {
        script.call(platform: 'osx64')
        assert oneAtATime == 1
    }

    @Test
    void checksOutThePRWhenBuildingOne() {
        params.putAll([GITHUB_REPO: 'xbmc', Revision: 'PR123'])
        binding.getVariable('env').putAll([ghprbPullId: '123', ghprbGhRepository: 'xbmc/xbmc', ghprbTargetBranch: 'Omega'])
        script.call(platform: 'osx64')
        assert checkouts[0].userRemoteConfigs[0].refspec.contains('+refs/pull/123/*:refs/remotes/origin/pr/123/*')
        assert workspaces == ['workspace/OSX-64-pipeline_Omega']
        assert binding.getVariable('currentBuild').displayName == 'xbmc-PR123-0123456-#7'
        assert binding.getVariable('env').GIT_COMMIT == '0123456789abcdef'
    }

    @Test
    void buildsMasterInTheNodesOwnWorkspace() {
        script.call(platform: 'osx64')
        assert workspaces == ['']
    }

    @Test
    void buildsReleaseBranchesInTheirOwnWorkspace() {
        params.putAll([GITHUB_REPO: 'xbmc', Revision: 'Piers'])
        script.call(platform: 'osx64')
        assert !checkouts[0].userRemoteConfigs[0].refspec.contains('refs/pull')
        assert workspaces == ['workspace/OSX-64-pipeline_Piers']
        assert checkouts[0].extensions[0].reference == '/ws/../kodi'
        assert common.workspaceSuffix('lrusak', 'Piers', null, null) == ''
    }

    @Test
    void uploadsTestBuildsAndKeepsTheDmg() {
        params.putAll([UPLOAD_RESULT: true, Revision: 'master'])
        script.call(platform: 'osx-arm64')
        assert archived == [[artifacts: 'tools/darwin/packaging/*osx/*arm64.dmg', allowEmptyArchive: false]]
        assert uploads.size() == 1
        List descs = uploads[0].publishers
        assert descs*.configName == ['mirrors-upload', 'jenkins-move-kodi']
        assert descs[0].transfers == [[sourceFiles: 'tools/darwin/packaging/osx/kodi-20261216-abcdef0-master-arm64.dmg',
            flatten: true]]
        assert descs[1].transfers[0].execCommand ==
            '/usr/local/bin/jenkins-move-kodi.sh kodi-20261216-abcdef0-master-arm64.dmg test-builds/osx/arm64'
    }

    @Test
    void failsTheBuildWhenThePackageIsMissing() {
        params.putAll([UPLOAD_RESULT: true, Revision: 'master'])
        workspaceFiles.removeAll { it.endsWith('arm64.dmg') }
        try {
            script.call(platform: 'osx-arm64')
            assert false
        } catch (Exception e) {
            assert (e.cause ?: e).message == 'buildDarwin: no file matches tools/darwin/packaging/*osx/*arm64.dmg'
        }
        assert uploads.isEmpty()
    }

    @Test
    void uploadsTimerBuildsToTheNightlies() {
        params.putAll([UPLOAD_RESULT: true, Revision: 'master'])
        binding.getVariable('env').UPSTREAM_BUILD_CAUSE = 'TIMERTRIGGER'
        script.call(platform: 'osx64')
        assert uploads[0].publishers[1].transfers[0].execCommand ==
            '/usr/local/bin/jenkins-move-kodi.sh kodi-20261216-abcdef0-master-x86_64.dmg nightlies/osx/x86_64/master'
    }

    @Test
    void failsTheBuildAndDoesNotUploadWhenATestFailed() {
        testResults = true
        failures = 1
        params.RUN_TESTS = true
        script.call(platform: 'osx64')
        assert binding.getVariable('currentBuild').result == 'FAILURE'
        assert uploads.isEmpty()
        assert issues.isEmpty()
    }

    @Test
    void keepsTheDmgInsteadOfUploadingIt() {
        params.putAll([UPLOAD_RESULT: false, RUN_TESTS: true])
        testResults = true
        script.call(platform: 'osx64')
        assert uploads.isEmpty()
        assert archived.contains([artifacts: 'tools/darwin/packaging/*osx/*x86_64.dmg', allowEmptyArchive: false])
        assert junit == [[testResults: 'gtestresults.xml', checksName: 'Tests']]
        assert badges == [['/ws/cmake/addons/.success', '/ws/cmake/addons/.failure']]
        assert issues[0].qualityGates == [[threshold: 4, type: 'TOTAL', criticality: 'FAILURE']]
    }

    @Test
    void readsUploadResultGivenAsAString() {
        params.UPLOAD_RESULT = 'false'
        script.call(platform: 'osx64')
        assert uploads.isEmpty()
    }

    @Test
    void stopsAtTheFirstFailedStep() {
        failOn = 'make-xbmc'
        try {
            script.call(platform: 'osx64')
            assert false
        } catch (Exception e) {
            assert (e.cause ?: e).message == 'script returned exit code 1'
        }
        assert !buildsteps().contains('package')
    }

    @Test
    void doesNotGateAFailedBuild() {
        binding.getVariable('currentBuild').currentResult = 'FAILURE'
        script.publishResults(script.PLATFORMS.osx64)
        assert issues.isEmpty()
        assert badges.size() == 1
    }

    // iOS and tvOS

    @Test
    void buildsIOSWithoutSigningOrTests() {
        params.UPLOAD_RESULT = true
        params.RUN_TESTS = true
        script.call(platform: 'ios')
        assert buildsteps() == ['prepare-depends', 'configure-depends', 'make-depends', 'prepare-xbmc', 'configure-xbmc',
            'make-xbmc', 'package']
        assert stagesRun == ['Checkout', 'Prepare', 'Depends', 'Build', 'Package', 'Upload']
        assert credentials.isEmpty()
        assert junit.isEmpty()
        assert nodes() == ['ios-aarch64']
        assert definitions.find { it.name == 'RUN_TESTS' }.defaultValue == false
        assert definitions.find { it.name == 'ADDONS' }.defaultValue == 'all'
        assert definitions.find { it.name == 'SDK_VERSION' }.choices == ['Default', '26.2', '18.0', '17.4', '17.2', '16.2', '14.4']
        assert archived == [
            [artifacts: 'tools/darwin/packaging/*ios/*-ios64.deb,tools/darwin/packaging/*ios/*-ios64.ipa', allowEmptyArchive: false],
            [artifacts: 'tools/darwin/packaging/*ios/*_symbols.txz', allowEmptyArchive: true, followSymlinks: false]]
        assert uploads[0].publishers[1].transfers[0].execCommand == '/usr/local/bin/jenkins-move-kodi.sh ' +
            'kodi-20261216-abcdef0-master-ios64.deb,kodi-20261216-abcdef0-master-ios64.ipa test-builds/darwin/ios-arm64'
        assert issues[0].filters == ['exclude:-Wshorten-64-to-32', 'include:xbmc/.*', 'exclude:.*/tools/depends/.*']
        assert issues[0].qualityGates == [[threshold: 11, type: 'TOTAL', criticality: 'FAILURE']]
    }

    @Test
    void buildsTVOSWithoutAGateOrUploadByDefault() {
        script.call(platform: 'tvos')
        assert scripts.size() == 7
        assert scripts[4].contains('([ ! -f $WORKSPACE/tools/buildsteps/tvos/configure-xbmc ] ||')
        assert nodes() == ['tvos-aarch64']
        assert definitions.find { it.name == 'UPLOAD_RESULT' }.defaultValue == false
        assert uploads.isEmpty()
        assert archived == [[artifacts: 'tools/darwin/packaging/tvos/*tvos*.deb', allowEmptyArchive: false]]
        assert issues[0].filters == ['exclude:-Wshorten-64-to-32', 'include:xbmc/.*', 'exclude:.*/tools/depends/.*']
        assert !issues[0].containsKey('qualityGates')
    }

    @Test
    void allowsAMissingDmgOnlyInAFailedBuild() {
        binding.getVariable('currentBuild').currentResult = 'FAILURE'
        script.publishResults(script.PLATFORMS.osx64)
        assert archived == [[artifacts: 'tools/darwin/packaging/*osx/*x86_64.dmg', allowEmptyArchive: true]]
    }

    @Test
    void tellsThePackageStepWhetherItUploadsBeforeParametersAreDeclared() {
        script.call(platform: 'osx64')
        assert environments == [['UPLOAD_RESULT=true']] * 4
    }
}
