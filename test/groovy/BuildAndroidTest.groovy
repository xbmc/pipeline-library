import com.lesfurets.jenkins.unit.declarative.AgentDeclaration
import com.lesfurets.jenkins.unit.declarative.DeclarativePipelineTest
import com.lesfurets.jenkins.unit.declarative.ParametersDeclaration
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertThrows

class BuildAndroidTest extends DeclarativePipelineTest {
    def script
    Map params = [Configuration: 'Default', Revision: 'master', GITHUB_REPO: 'xbmc', BUILD_BINARY_ADDONS: true,
                  ADDONS: 'peripheral.joystick', UPLOAD_RESULT: false, NDK: '28.2.13676358']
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
        helper.registerAllowedMethod('releaseBranch', [String, String]) { String repo, String revision -> null }
        binding.setVariable('kodiCommon', loadScript('vars/kodiCommon.groovy'))
        def common = loadScript('vars/platformCommon.groovy')
        common.metaClass.addonStatusBadge = { a, b -> badges << [a, b] }
        binding.setVariable('platformCommon', common)
        files['/ws/tools/buildsteps/defaultenv'] = 'DEFAULT_NDK_VERSION="28.2.13676358"'
        helper.registerAllowedMethod('withCredentials', [List, Closure]) { List l, Closure c -> c() }
        helper.registerAllowedMethod('string', [Map]) { Map m -> m }
        binding.setVariable('params', params)
        binding.getVariable('env').putAll([JOB_BASE_NAME: 'android-arm64-docker', WORKSPACE: '/ws', BUILD_NUMBER: '7', Revision: 'master'])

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

        script = loadScript('vars/buildAndroid.groovy')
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
    void declaresOnlyTheParametersAndroidUses() {
        script.call(arch: 'arm64')
        assert definitions*.name == ['Configuration', 'Revision', 'GITHUB_REPO', 'NDK', 'BUILD_BINARY_ADDONS',
                                     'ADDONS', 'UPLOAD_RESULT']
        assert oneAtATime == 1
    }

    @Test
    void buildsInTheAndroidImageWithTheSigningAndGradleMounts() {
        script.call(arch: 'arm64')
        assert agents()[0].contains('image:kodi/jenkins/android-build:latest')
        assert nodes() == ['Executing on agent [label:docker-android || docker-linux]']
        assert agents()[0].contains('reuseNode:true')
        assert agents()[0].contains('/home/jenkins/jenkins-root/workspace/.ccacheAndroid_arm64:/home/jenkins/.ccache:rw')
        assert agents()[0].contains('-v /home/jenkins/android-tools/signing:/home/jenkins/android-tools/signing:ro')
        assert agents()[0].contains('-v /home/jenkins/jenkins-root/workspace/Android_arm64/.gradle:/home/jenkins/.gradle:rw')
        assert workspaces == ['']
    }

    @Test
    void takesTheImageAddonsAndThreadsFromTheCall() {
        script.call(arch: 'arm64', image: 'kodi/jenkins/android-build:2', binary_addons: 'pvr.*', buildthreads: 8)
        assert agents()[0].contains('image:kodi/jenkins/android-build:2')
        assert definitions.find { it.name == 'ADDONS' }.defaultValue == 'pvr.*'
        assert binding.getVariable('env').BUILDTHREADS == 8
    }

    @Test
    void capsTheThreadsAt64() {
        script.call(arch: 'arm64', buildthreads: 128)
        assert binding.getVariable('env').BUILDTHREADS == 64
    }

    @Test
    void buildsReleaseBranchesInTheirOwnWorkspace() {
        params.Revision = 'Piers'
        script.call(arch: 'arm64')
        assert workspaces == ['workspace/android-arm64-docker_Piers']
    }

    @Test
    void rejectsAnUnknownOption() {
        helper.registerAllowedMethod('error', [String]) { String m -> throw new IllegalArgumentException(m) }
        String message = assertThrows(IllegalArgumentException) { script.call(arch: 'arm64', buildthread: 8) }.message
        assert message.startsWith("buildAndroid: unknown parameter 'buildthread' (did you mean 'buildthreads'?)")
    }

    @Test
    void buildsDependsAddonsKodiAndPackagesTheApk() {
        script.call(arch: 'arm64')
        assert binding.getVariable('env').BUILD_HOST == 'aarch64-linux-android'
        assert binding.getVariable('env').CONFIGEXTRA ==
            '-with-sdk-path=/home/jenkins/android-tools/android-sdk-linux --with-ndk-path=/home/jenkins/android-tools/android-sdk-linux/ndk/28.2.13676358'
        assert binding.getVariable('env').filename == 'kodiapp-arm64-v8a-release'
        assert scripts.any { it.contains('./bootstrap') && it.contains('--host=$BUILD_HOST') }
        assert scripts.any { it.contains('make -j$BUILDTHREADS apk') && it.contains('KODI_ANDROID_KEY_ALIAS=kodirelease') }
        assert scripts.any { it.contains('mv $WORKSPACE/${filename}.apk $WORKSPACE/${uploadFile}.apk') }
        assert binding.getVariable('env').uploadFile == 'kodi-20261216-abcd1234-master-7-arm64-v8a'
        assert archived == [[artifacts: 'kodi-20261216-abcd1234-master-7-arm64-v8a.apk,kodi-20261216-abcd1234-master-7-arm64-v8a.aab',
                             followSymlinks: false]]
        assert uploads.isEmpty()
    }

    @Test
    void namesEachArchitectureItsOwn() {
        script.call(arch: 'arm')
        assert binding.getVariable('env').BUILD_HOST == 'arm-linux-androideabi'
        assert binding.getVariable('env').filename == 'kodiapp-armeabi-v7a-release'
        assert agents()[0].contains('.ccacheAndroid_arm:')
        script.call(arch: 'x86')
        assert binding.getVariable('env').BUILD_HOST == 'i686-linux-android'
        assert binding.getVariable('env').uploadFile == 'kodi-20261216-abcd1234-master-7-x86'
        script.call(arch: 'x86_64')
        assert binding.getVariable('env').BUILD_HOST == 'x86_64-linux-android'
        assert binding.getVariable('env').uploadFile == 'kodi-20261216-abcd1234-master-7-x86_64'
    }

    @Test
    void rejectsAnUnknownArchitecture() {
        helper.registerAllowedMethod('error', [String]) { String m -> throw new IllegalArgumentException(m) }
        String message = assertThrows(IllegalArgumentException) { script.call(arch: 'mips') }.message
        assert message == "buildAndroid: unknown arch 'mips'. Valid architectures: arm, arm64, x86, x86_64"
    }

    @Test
    void takesTheNdkFromTheJobOrTheCall() {
        params.NDK = '27.2.12479018'
        script.call(arch: 'arm64')
        assert binding.getVariable('env').CONFIGEXTRA.endsWith('/ndk/27.2.12479018')
        script.call(arch: 'arm64', ndk_version: '26.2.11394342', sdk_path: '/sdk', ndk_path: '/ndks')
        assert binding.getVariable('env').CONFIGEXTRA == '-with-sdk-path=/sdk --with-ndk-path=/ndks/26.2.11394342'
    }

    @Test
    void usesNdk21OnABranchThatDefaultsToIt() {
        binding.getVariable('env').NDK_VERSION = '27.2.12479018'
        files['/ws/tools/buildsteps/defaultenv'] = 'DEFAULT_NDK_VERSION="21e"'
        script.call(arch: 'arm64')
        assert binding.getVariable('env').CONFIGEXTRA.endsWith('/ndk/21.4.7075529')
    }

    @Test
    void reusesTheDependsWhenTheirHashMatches() {
        files['/ws/tools/depends/.last_success_revision'] = 'abc123_Release_/home/jenkins/android-tools/android-sdk-linux_28.2.13676358'
        script.call(arch: 'arm64')
        assert !scripts.any { it.contains('./bootstrap') }
    }

    @Test
    void skipsTheAddonsWhenNotAskedFor() {
        params.BUILD_BINARY_ADDONS = false
        script.call(arch: 'arm64')
        assert !scripts.any { it.contains('binary-addons') }
    }

    @Test
    void skipsTheAddonsWhenTheJobPassesFalseAsAString() {
        params.BUILD_BINARY_ADDONS = 'false'
        script.call(arch: 'arm64')
        assert !scripts.any { it.contains('binary-addons') }
        assert badges.isEmpty()
    }

    @Test
    void doesNotUploadWhenTheJobPassesFalseAsAString() {
        params.UPLOAD_RESULT = 'false'
        script.call(arch: 'arm64')
        assert uploads.isEmpty()
        params.UPLOAD_RESULT = 'true'
        script.call(arch: 'arm64')
        assert uploads.size() == 1
    }

    @Test
    void uploadsToTheNightliesOnATimerBuild() {
        params.UPLOAD_RESULT = true
        binding.getVariable('env').BUILD_CAUSE = 'TIMERTRIGGER'
        script.call(arch: 'arm64')
        assert uploads[0].publishers[1].transfers[0].execCommand ==
            '/usr/local/bin/jenkins-move-kodi.sh kodi-20261216-abcd1234-master-7-arm64-v8a.apk,kodi-20261216-abcd1234-master-7-arm64-v8a.aab nightlies/android/arm64-v8a/master'
    }

    @Test
    void uploadsToTheTestBuildsOtherwise() {
        params.UPLOAD_RESULT = true
        script.call(arch: 'arm64')
        assert uploads[0].publishers[1].transfers[0].execCommand ==
            '/usr/local/bin/jenkins-move-kodi.sh kodi-20261216-abcd1234-master-7-arm64-v8a.apk,kodi-20261216-abcd1234-master-7-arm64-v8a.aab test-builds/android/arm64-v8a'
        assert uploads[0].publishers[0].transfers == [[sourceFiles: 'kodi-20261216-abcd1234-master-7-arm64-v8a*']]
    }

    @Test
    void recordsWarningsAndTheAddonStatus() {
        script.call(arch: 'arm64', qualityGateThreshold: 3)
        assert issues[0].qualityGates == [[threshold: 3, type: 'TOTAL', criticality: 'FAILURE']]
        assert issues[0].filters == ['include:xbmc/.*', 'exclude:.*/tools/depends/.*']
        assert badges == [['/ws/cmake/addons/.success', '/ws/cmake/addons/.failure']]
    }

    // isNdk21

    @Test
    void detectsTheNdk21Branch() {
        binding.getVariable('env').NDK_VERSION = '21.4.7075529'
        assert script.isNdk21('DEFAULT_NDK_VERSION="21e"\nDEFAULT_SDK_VERSION="30"')
        assert !script.isNdk21('DEFAULT_NDK_VERSION="27c"')
    }

    @Test
    void isNotNdk21WithoutADefault() {
        assert !script.isNdk21('DEFAULT_SDK_VERSION="30"')
    }
}
