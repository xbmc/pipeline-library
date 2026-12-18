import com.lesfurets.jenkins.unit.BasePipelineTest
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class BuildKoreTest extends BasePipelineTest {
    def script
    List shells
    List mounts
    List transfers
    List credentials
    List envs
    List workspaces
    def triggers
    boolean timer

    @BeforeEach
    void setUp() {
        super.setUp()
        shells = []
        mounts = []
        transfers = []
        credentials = []
        envs = []
        workspaces = []
        triggers = null
        timer = false
        binding.setVariable('scm', [:])
        binding.setVariable('platformCommon', [uploadToMirrors: { List t -> transfers.addAll(t) }])
        binding.setVariable('docker', [image: { String i -> [inside: { String a, Closure c -> mounts << a; c() }] }])
        helper.registerAllowedMethod('disableResume', [], null)
        helper.registerAllowedMethod('durabilityHint', [String], null)
        helper.registerAllowedMethod('cron', [String]) { String spec -> [cron: spec] }
        helper.registerAllowedMethod('pipelineTriggers', [List]) { t -> triggers = t }
        helper.registerAllowedMethod('pipelineTriggers', [Object]) { t -> triggers = t }
        helper.registerAllowedMethod('node', [String, Closure]) { String l, Closure c -> c() }
        helper.registerAllowedMethod('ws', [String, Closure]) { String d, Closure c -> workspaces << d; c() }
        helper.registerAllowedMethod('withEnv', [List, Closure]) { List e, Closure c -> envs << e; c() }
        helper.registerAllowedMethod('checkout', [Object]) { o -> [:] }
        helper.registerAllowedMethod('pwd', []) { '/ws' }
        helper.registerAllowedMethod('string', [Map]) { Map m -> m }
        helper.registerAllowedMethod('withCredentials', [List, Closure]) { List c, Closure b -> credentials << c*.credentialsId; b() }
        helper.registerAllowedMethod('sh', [String]) { String s -> shells << s }
        helper.registerAllowedMethod('sh', [Map]) { Map m -> '2026-12-12 0123abc' }
        helper.registerAllowedMethod('sshTransfer', [Map]) { Map m -> m }
        script = loadScript('vars/buildKore.groovy')
        script.metaClass.isTimerBuild = { -> timer }
        binding.getVariable('env').putAll([BRANCH_NAME: 'master'])
    }

    @Test
    void buildsPullRequestsUnsigned() {
        binding.getVariable('env').putAll([BRANCH_NAME: 'PR-12', CHANGE_ID: '12'])
        script.call()
        assert shells == ['git fetch --tags --force origin', 'bash gradlew assembleRelease']
        assert credentials.isEmpty()
        assert mounts.every { !it.contains('signing') }
        assert transfers.isEmpty()
        assert triggers == null
    }

    @Test
    void signsAndUploadsOtherBuilds() {
        script.call()
        assert credentials == [['androidSigningKeyPassword']]
        assert mounts.every { it.contains('/home/jenkins/android-tools/signing:/home/jenkins/android-tools/signing:ro') }
        assert shells.any { it.contains('KODI_ANDROID_STORE_FILE=/home/jenkins/android-tools/signing/kodi-release.keystore') && it.contains('gradlew assembleRelease') }
        assert shells.contains("mv app/build/outputs/apk/release/app-release.apk 'kore-20261212-0123abc-master.apk'")
        assert transfers.size() == 1 && transfers[0].sourceFiles == 'kore-20261212-0123abc-master.apk'
    }

    @Test
    void choosesTheMirrorFolderFromTheBuildCause() {
        script.call()
        assert transfers[0].execCommand.endsWith('/var/www/downloads/tools/kore/test-builds/')
        transfers.clear()
        timer = true
        script.call()
        assert transfers[0].execCommand.endsWith('/var/www/downloads/tools/kore/nightlies/')
        transfers.clear()
        binding.getVariable('env').putAll([TAG_NAME: '5.1.0'])
        script.call()
        assert transfers[0].execCommand.endsWith('/var/www/downloads/tools/kore/releases/')
        assert transfers[0].sourceFiles == 'kore-20261212-0123abc-5.1.0.apk'
    }

    @Test
    void keepsGradleInTheWorkspace() {
        script.call()
        assert envs == [['GRADLE_USER_HOME=/ws/.gradle']]
    }

    @Test
    void keepsPullRequestsOutOfTheSignedWorkspace() {
        script.call()
        binding.getVariable('env').putAll([BRANCH_NAME: 'PR-12', CHANGE_ID: '12'])
        script.call()
        assert workspaces == ['workspace/kore', 'workspace/kore-pr']
    }

    @Test
    void fetchesTagsAfterTheCheckout() {
        script.call()
        assert shells.first() == 'git fetch --tags --force origin'
    }

    @Test
    void keepsSlashesOutOfTheApkName() {
        binding.getVariable('env').putAll([BRANCH_NAME: 'feature/play back'])
        script.call()
        assert transfers[0].sourceFiles == 'kore-20261212-0123abc-feature-play-back.apk'
        assert shells.contains("mv app/build/outputs/apk/release/app-release.apk 'kore-20261212-0123abc-feature-play-back.apk'")
    }

    @Test
    void runsEveryOtherDayForMasterOnly() {
        script.call()
        assert triggers == [[cron: 'H 4 * * */2']]
        binding.getVariable('env').putAll([BRANCH_NAME: '5.1.0'])
        script.call()
        assert triggers == null
    }
}
