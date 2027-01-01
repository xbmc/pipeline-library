import com.lesfurets.jenkins.unit.declarative.AgentDeclaration
import com.lesfurets.jenkins.unit.declarative.DeclarativePipelineTest
import com.lesfurets.jenkins.unit.declarative.ParametersDeclaration
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertThrows

class BuildWasmTest extends DeclarativePipelineTest {
    def script
    Map params = [Configuration: 'Default', Revision: 'master', GITHUB_REPO: 'xbmc', BUILD_BINARY_ADDONS: true,
                  ADDONS: 'peripheral.joystick', UPLOAD_RESULT: false]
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

    @BeforeEach
    void setUp() {
        super.setUp()
        helper.registerAllowedMethod('stage', [String, Closure]) { String n, Closure c -> stagesRun << n; c() }
        helper.registerAllowedMethod('releaseBranch', [String, String]) { String repo, String revision -> null }
        binding.setVariable('kodiCommon', loadScript('vars/kodiCommon.groovy'))
        def common = loadScript('vars/platformCommon.groovy')
        common.metaClass.addonStatusBadge = { a, b -> badges << [a, b] }
        binding.setVariable('platformCommon', common)
        binding.setVariable('params', params)
        binding.getVariable('env').putAll([JOB_BASE_NAME: 'wasm-pipeline', WORKSPACE: '/ws', BUILD_NUMBER: '7', Revision: 'master'])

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
        helper.registerAllowedMethod('recordIssues', [Map]) { Map m -> issues << m }
        helper.registerAllowedMethod('clang', [], { -> 'clang' })
        helper.registerAllowedMethod('includeFile', [String]) { String f -> "include:${f}".toString() }
        helper.registerAllowedMethod('excludeFile', [String]) { String f -> "exclude:${f}".toString() }
        helper.registerAllowedMethod('addEmbeddableBadgeConfiguration', [Map], null)
        helper.registerAllowedMethod('sshPublisher', [Map]) { Map m -> uploads << m }
        helper.registerAllowedMethod('sshPublisherDesc', [Map]) { Map m -> m }
        helper.registerAllowedMethod('sshTransfer', [Map]) { Map m -> m }

        script = loadScript('vars/buildWasm.groovy')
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
    void declaresOnlyTheParametersWasmUses() {
        script.call()
        assert definitions*.name == ['Configuration', 'Revision', 'GITHUB_REPO', 'BUILD_BINARY_ADDONS', 'ADDONS',
                                     'UPLOAD_RESULT']
        assert oneAtATime == 1
        assert definitions.findAll { it.name in ['Revision', 'ADDONS'] }*.trim == [true, true]
    }

    @Test
    void buildsInTheWasmImage() {
        script.call()
        assert agents()[0].contains('image:localhost/kodi/jenkins/wasm:latest')
        assert nodes() == ['Executing on agent [label:docker-android || docker-linux]']
        assert agents()[0].contains('reuseNode:true')
        assert agents()[0].contains('/home/jenkins/jenkins-root/workspace/.ccacheWasm_wasm32:/home/jenkins/.ccache:rw')
        assert workspaces == ['']
    }

    @Test
    void takesTheImageAddonsAndThreadsFromTheCall() {
        script.call(image: 'localhost/kodi/jenkins/wasm:2', binary_addons: 'pvr.*', buildthreads: 8)
        assert agents()[0].contains('image:localhost/kodi/jenkins/wasm:2')
        assert definitions.find { it.name == 'ADDONS' }.defaultValue == 'pvr.*'
        assert binding.getVariable('env').BUILDTHREADS == 8
    }

    @Test
    void capsTheThreadsAt64() {
        script.call(buildthreads: 128)
        assert binding.getVariable('env').BUILDTHREADS == 64
    }

    @Test
    void buildsReleaseBranchesInTheirOwnWorkspace() {
        params.Revision = 'Piers'
        script.call()
        assert workspaces == ['workspace/wasm-pipeline_Piers']
    }

    @Test
    void rejectsAnUnknownOption() {
        helper.registerAllowedMethod('error', [String]) { String m -> throw new IllegalArgumentException(m) }
        String message = assertThrows(IllegalArgumentException) { script.call(buildthread: 8) }.message
        assert message.startsWith("buildWasm: unknown parameter 'buildthread' (did you mean 'buildthreads'?)")
    }

    @Test
    void buildsDependsAddonsKodiAndPackagesIt() {
        script.call()
        assert binding.getVariable('env').BUILD_HOST == 'wasm32-unknown-emscripten'
        assert binding.getVariable('env').CONFIGEXTRA == '--with-platform=wasm --with-toolchain=${EMSDK}'
        assert scripts.any { it.contains('./bootstrap') && it.contains('--host=$BUILD_HOST') }
        assert scripts.any { it.contains('binary-addons') }
        assert scripts.any { it.contains('cmakebuildsys') }
        assert scripts.any { it.contains('make -j$BUILDTHREADS package') }
        assert scripts.any { it.contains("--transform 's,^wasm_packaging,kodi-20261216-abcd1234-master-7-wasm,'") }
        assert archived == [[artifacts: 'build/wasm_packaging/**', followSymlinks: false]]
        assert uploads.isEmpty()
    }

    @Test
    void reusesTheDependsWhenTheirHashMatches() {
        files['/ws/tools/depends/.last_success_revision'] = 'abc123_Release_4.0.1'
        script.call()
        assert !scripts.any { it.contains('./bootstrap') }
    }

    @Test
    void skipsTheAddonsWhenNotAskedFor() {
        params.BUILD_BINARY_ADDONS = false
        script.call()
        assert !scripts.any { it.contains('binary-addons') }
    }

    @Test
    void skipsTheAddonsWhenTheJobPassesFalseAsAString() {
        params.BUILD_BINARY_ADDONS = 'false'
        script.call()
        assert !scripts.any { it.contains('binary-addons') }
        assert badges.isEmpty()
    }

    @Test
    void doesNotUploadWhenTheJobPassesFalseAsAString() {
        params.UPLOAD_RESULT = 'false'
        script.call()
        assert uploads.isEmpty()
        params.UPLOAD_RESULT = 'true'
        script.call()
        assert uploads.size() == 1
    }

    @Test
    void uploadsToTheNightliesOnATimerBuild() {
        params.UPLOAD_RESULT = true
        binding.getVariable('env').BUILD_CAUSE = 'TIMERTRIGGER'
        script.call()
        assert uploads[0].publishers[1].transfers[0].execCommand ==
            '/usr/local/bin/jenkins-move-kodi.sh kodi-20261216-abcd1234-master-7-wasm.tar.gz nightlies/wasm/master'
    }

    @Test
    void uploadsToTheTestBuildsOtherwise() {
        params.UPLOAD_RESULT = true
        script.call()
        assert uploads[0].publishers[1].transfers[0].execCommand ==
            '/usr/local/bin/jenkins-move-kodi.sh kodi-20261216-abcd1234-master-7-wasm.tar.gz test-builds/wasm'
        assert uploads[0].publishers[0].transfers == [[sourceFiles: 'kodi-20261216-abcd1234-master-7-wasm*']]
    }

    @Test
    void recordsWarningsAndTheAddonStatus() {
        script.call(qualityGateThreshold: 3)
        assert issues[0].qualityGates == [[threshold: 3, type: 'TOTAL', criticality: 'FAILURE']]
        assert issues[0].filters == ['include:xbmc/.*', 'exclude:.*/tools/depends/.*']
        assert badges == [['/ws/cmake/addons/.success', '/ws/cmake/addons/.failure']]
    }

    @Test
    void runsTheStagesInTheUnifiedOrder() {
        params.UPLOAD_RESULT = true
        script.call()
        assert stagesRun == ['Container', 'Checkout', 'Prepare', 'Depends', 'Binary addons', 'Build', 'Package', 'Upload']
    }
}
