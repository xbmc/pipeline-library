import com.lesfurets.jenkins.unit.declarative.AgentDeclaration
import com.lesfurets.jenkins.unit.declarative.DeclarativePipelineTest
import com.lesfurets.jenkins.unit.declarative.ParametersDeclaration
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertThrows

class BuildLinuxTest extends DeclarativePipelineTest {
    def script
    Map params = [Configuration: 'Default', Revision: 'master', GITHUB_REPO: 'xbmc', BUILD_BINARY_ADDONS: true,
                  ADDONS: 'peripheral.joystick', UPLOAD_RESULT: false, RENDERSYSTEM: 'gl', RUN_TESTS: false]
    List definitions = []
    List workspaces = []
    List scripts = []
    List issues = []
    List archived = []
    List uploads = []
    List badges = []
    Map files = [:]
    List stagesRun = []
    int oneAtATime = 0
    List junit = []
    int failures = 0

    @BeforeEach
    void setUp() {
        super.setUp()
        helper.registerAllowedMethod('stage', [String, Closure]) { String n, Closure c -> stagesRun << n; c() }
        helper.registerAllowedMethod('releaseBranch', [String, String]) { String repo, String revision -> null }
        TrackedBuild.install(binding)
        binding.setVariable('kodiCommon', loadScript('vars/kodiCommon.groovy'))
        def common = loadScript('vars/platformCommon.groovy')
        common.metaClass.addonStatusBadge = { a, b -> badges << [a, b] }
        binding.setVariable('platformCommon', common)
        binding.setVariable('params', params)
        binding.getVariable('env').putAll([JOB_BASE_NAME: 'linux-x86_64-gl', WORKSPACE: '/ws', BUILD_NUMBER: '7', Revision: 'master'])

        ParametersDeclaration.metaClass.choice = { Map m -> definitions << m + [type: 'choice'] }
        ParametersDeclaration.metaClass.string = { Map m -> definitions << m + [type: 'string'] }
        ParametersDeclaration.metaClass.booleanParam = { Map m -> definitions << m + [type: 'boolean'] }
        AgentDeclaration.metaClass.customWorkspace = { String w -> workspaces << w }

        helper.registerAllowedMethod('buildDiscarder', [Object], null)
        helper.registerAllowedMethod('logRotator', [Map], { Map m -> m })
        helper.registerAllowedMethod('disableConcurrentBuilds', [], { -> oneAtATime++ })
        helper.registerAllowedMethod('sh', [String]) { String s -> scripts << s }
        helper.registerAllowedMethod('sh', [Map]) { Map m ->
            String cmd = m.script.toString()
            cmd.contains('emcc') ? '4.0.1\n' : cmd.startsWith('git rev-list') ? 'abc123\n' : cmd.startsWith('git show') ? '2026-12-16_abcd1234' : ''
        }
        helper.registerAllowedMethod('readFile', [Map]) { Map m ->
            if (!files.containsKey(m.file.toString())) {
                throw new FileNotFoundException(m.file.toString())
            }
            files[m.file.toString()]
        }
        helper.registerAllowedMethod('writeFile', [Map], null)
        helper.registerAllowedMethod('checkout', [Map]) { Map m -> [GIT_COMMIT: '0123456789abcdef'] }
        helper.registerAllowedMethod('retry', [Integer, Closure]) { Integer n, Closure body -> body() }
        helper.registerAllowedMethod('archiveArtifacts', [Map]) { Map m -> archived << m }
        helper.registerAllowedMethod('fileExists', [String]) { String f -> f == 'gtestresults.xml' }
        helper.registerAllowedMethod('junit', [Map]) { Map m -> junit << m; [failCount: failures] }
        helper.registerAllowedMethod('recordIssues', [Map]) { Map m -> issues << m }
        helper.registerAllowedMethod('clang', [], { -> 'clang' })
        helper.registerAllowedMethod('includeFile', [String]) { String f -> "include:${f}".toString() }
        helper.registerAllowedMethod('excludeFile', [String]) { String f -> "exclude:${f}".toString() }
        helper.registerAllowedMethod('addEmbeddableBadgeConfiguration', [Map], null)
        helper.registerAllowedMethod('sshPublisher', [Map]) { Map m -> uploads << m }
        helper.registerAllowedMethod('sshPublisherDesc', [Map]) { Map m -> m }
        helper.registerAllowedMethod('sshTransfer', [Map]) { Map m -> m }

        script = loadScript('vars/buildLinux.groovy')
    }

    @AfterEach
    void restoreDeclarations() {
        GroovySystem.metaClassRegistry.removeMetaClass(ParametersDeclaration)
        GroovySystem.metaClassRegistry.removeMetaClass(AgentDeclaration)
    }

    List nodes() {
        helper.callStack.findAll { it.methodName == 'echo' }.collect { it.args[0].toString() }
            .findAll { it.startsWith('Executing on agent [label:') }
    }

    List agents() {
        helper.callStack.findAll { it.methodName == 'echo' }.collect { it.args[0].toString() }
            .findAll { it.startsWith('Executing on agent [docker:') }
    }

    @Test
    void declaresOnlyTheParametersLinuxUses() {
        script.call(arch: 'x86_64')
        assert definitions*.name == ['Configuration', 'Revision', 'GITHUB_REPO', 'RENDERSYSTEM',
                                     'TARGET_PLATFORM_X11', 'TARGET_PLATFORM_WAYLAND', 'TARGET_PLATFORM_GBM',
                                     'BUILD_BINARY_ADDONS', 'ADDONS', 'RUN_TESTS']
        assert definitions.find { it.name == 'RENDERSYSTEM' }.choices == ['gles', 'gl']
        assert oneAtATime == 1
    }

    @Test
    void buildsInTheLinuxImage() {
        script.call(arch: 'x86_64')
        assert agents()[0].contains('image:kodi/jenkins/linux-arm:latest')
        assert nodes() == ['Executing on agent [label:docker-android || docker-linux]']
        assert agents()[0].contains('reuseNode:true')
        assert agents()[0].contains('/home/jenkins/jenkins-root/workspace/.ccacheLinux_x86_64:/home/jenkins/.ccache:rw')
        assert workspaces == ['']
    }

    @Test
    void takesTheImageAddonsAndThreadsFromTheCall() {
        script.call(arch: 'x86_64', image: 'kodi/jenkins/linux:2', binary_addons: 'pvr.*', buildthreads: 8)
        assert agents()[0].contains('image:kodi/jenkins/linux:2')
        assert definitions.find { it.name == 'ADDONS' }.defaultValue == 'pvr.*'
        assert binding.getVariable('env').BUILDTHREADS == 8
    }

    @Test
    void capsTheThreadsAt64() {
        script.call(arch: 'x86_64', buildthreads: 128)
        assert binding.getVariable('env').BUILDTHREADS == 64
    }

    @Test
    void buildsReleaseBranchesInTheirOwnWorkspace() {
        params.Revision = 'Piers'
        script.call(arch: 'x86_64')
        assert workspaces == ['workspace/linux-x86_64-gl_Piers']
    }

    @Test
    void rejectsAnUnknownOption() {
        helper.registerAllowedMethod('error', [String]) { String m -> throw new IllegalArgumentException(m) }
        String message = assertThrows(IllegalArgumentException) { script.call(arch: 'x86_64', buildthread: 8) }.message
        assert message.startsWith("buildLinux: unknown parameter 'buildthread' (did you mean 'buildthreads'?)")
    }

    @Test
    void buildsDependsAddonsAndKodiForTheRenderSystem() {
        script.call(arch: 'x86_64')
        assert binding.getVariable('env').BUILD_HOST == 'x86_64-linux-gnu'
        assert binding.getVariable('env').CONFIGEXTRA == '--with-toolchain=/usr --with-rendersystem=gl'
        assert scripts.any { it.contains('./bootstrap') && it.contains('--host=$BUILD_HOST') }
        assert scripts.any { it.contains('binary-addons') }
        assert scripts.any { it.contains('cmakebuildsys') }
        assert !scripts.any { it.contains('kodi-test') }
        assert uploads.isEmpty()
    }

    @Test
    void passesTheTickedTargetPlatformsToDepends() {
        params.TARGET_PLATFORM_X11 = false
        params.TARGET_PLATFORM_WAYLAND = true
        params.TARGET_PLATFORM_GBM = 'true'
        script.call(arch: 'x86_64')
        assert binding.getVariable('env').CONFIGEXTRA.endsWith("--with-target-platform='wayland gbm'")
    }

    @Test
    void buildsEachArchitectureForItsHost() {
        script.call(arch: 'arm')
        assert binding.getVariable('env').BUILD_HOST == 'arm-linux-gnueabihf'
        assert agents()[0].contains('.ccacheLinux_arm:')
        script.call(arch: 'arm64', toolchain_path: '/opt/tc')
        assert binding.getVariable('env').BUILD_HOST == 'aarch64-linux-gnu'
        assert binding.getVariable('env').CONFIGEXTRA == '--with-toolchain=/opt/tc --with-rendersystem=gl'
    }

    @Test
    void rejectsAnUnknownArchitecture() {
        helper.registerAllowedMethod('error', [String]) { String m -> throw new IllegalArgumentException(m) }
        String message = assertThrows(IllegalArgumentException) { script.call(arch: 'mips') }.message
        assert message == "buildLinux: unknown arch 'mips'. Valid architectures: x86_64, arm, arm64"
    }

    @Test
    void takesTheRenderSystemFromTheCallOverTheParameter() {
        script.call(arch: 'x86_64', rendersystem: 'gles')
        assert definitions.find { it.name == 'RENDERSYSTEM' }.choices == 'gles'
        assert binding.getVariable('env').CONFIGEXTRA.endsWith('--with-rendersystem=gles')
        assert workspaces == ['']
    }

    @Test
    void runsTheTestsOnlyOnX86_64WhenAsked() {
        params.RUN_TESTS = 'true'
        script.call(arch: 'x86_64', FILTER_TESTS: '-TestNetwork.PingHost')
        assert scripts.any { it.contains('kodi-test --gtest_output=xml:gtestresults.xml $FILTER_TESTS') }
        assert !scripts.any { it.contains('coverage') }
        assert binding.getVariable('env').FILTER_TESTS == '--gtest_filter=-TestNetwork.PingHost'
        scripts.clear()
        script.call(arch: 'arm64')
        assert !scripts.any { it.contains('kodi-test') }
    }

    @Test
    void publishesTheTestResultsAndFailsTheBuildOnAFailedTest() {
        params.RUN_TESTS = 'true'
        script.call(arch: 'x86_64')
        assert junit == [[testResults: 'gtestresults.xml', checksName: 'Tests']]
        assert binding.getVariable('currentBuild').result != 'FAILURE'
        failures = 2
        script.call(arch: 'x86_64')
        assert binding.getVariable('currentBuild').result == 'FAILURE'
    }

    @Test
    void removesTheOldTestResultsBeforeTheTestsRun() {
        params.RUN_TESTS = 'true'
        script.call(arch: 'x86_64')
        String tests = scripts.find { it.contains('kodi-test --gtest_output') }
        assert tests.indexOf('rm -f $WORKSPACE/gtestresults.xml') in 0..<tests.indexOf('make -j')
    }

    @Test
    void publishesNoTestResultsWhenTheTestsDidNotRun() {
        script.call(arch: 'x86_64')
        assert junit.isEmpty()
        params.RUN_TESTS = 'true'
        script.call(arch: 'arm64')
        assert junit.isEmpty()
    }

    @Test
    void reusesTheDependsWhenTheirHashMatches() {
        files['/ws/tools/depends/.last_success_revision'] = 'abc123_Debug_gl'
        script.call(arch: 'x86_64')
        assert !scripts.any { it.contains('./bootstrap') }
    }

    @Test
    void skipsTheAddonsWhenNotAskedFor() {
        params.BUILD_BINARY_ADDONS = false
        script.call(arch: 'x86_64')
        assert !scripts.any { it.contains('binary-addons') }
    }

    @Test
    void skipsTheAddonsWhenTheJobPassesFalseAsAString() {
        params.BUILD_BINARY_ADDONS = 'false'
        script.call(arch: 'x86_64')
        assert !scripts.any { it.contains('binary-addons') }
        assert badges.isEmpty()
    }

    @Test
    void recordsWarningsAndTheAddonStatus() {
        script.call(arch: 'x86_64', qualityGateThreshold: 3)
        assert issues[0].qualityGates == [[threshold: 3, type: 'TOTAL', criticality: 'FAILURE']]
        assert issues[0].filters == ['include:xbmc/.*', 'exclude:.*/tools/depends/.*']
        assert badges == [['/ws/cmake/addons/.success', '/ws/cmake/addons/.failure']]
    }

    @Test
    void runsTheStagesInTheUnifiedOrder() {
        script.call(arch: 'x86_64')
        assert stagesRun == ['Container', 'Checkout', 'Prepare', 'Depends', 'Binary addons', 'Build']
        stagesRun.clear()
        params.RUN_TESTS = 'true'
        script.call(arch: 'x86_64')
        assert stagesRun.last() == 'Tests'
    }

    @Test
    void buildsWithTheNodesThreadsUnlessTheCallSetsThem() {
        binding.getVariable('env').BUILDTHREADS = '16'
        script.call(arch: 'x86_64')
        assert binding.getVariable('env').BUILDTHREADS == '16'
    }
}
