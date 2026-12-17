import com.lesfurets.jenkins.unit.BasePipelineTest
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class KodiCommonTest extends BasePipelineTest {
    def script
    Map params = [GITHUB_REPO: ' lrusak ']
    List checkouts = []
    List scripts = []
    Map files = [:]
    Map written = [:]
    List publishers = []
    int retries = 0

    @BeforeEach
    void setUp() {
        super.setUp()
        binding.setVariable('params', params)
        binding.getVariable('env').putAll([WORKSPACE: '/ws', Revision: 'master', BUILD_HOST: 'x86_64-linux-gnu',
                                           CONFIGURATION: 'Debug', BUILD_NUMBER: '7'])
        helper.registerAllowedMethod('checkout', [Map]) { Map m -> checkouts << m; [GIT_COMMIT: '0123456789abcdef'] }
        helper.registerAllowedMethod('retry', [Integer, Closure]) { Integer n, Closure body -> retries = n; body() }
        helper.registerAllowedMethod('sh', [String]) { String s -> scripts << s }
        helper.registerAllowedMethod('sh', [Map]) { Map m -> m.script.toString().startsWith('git rev-list') ? 'abc123\n' : '' }
        helper.registerAllowedMethod('readFile', [Map]) { Map m ->
            String file = m.file.toString()
            if (!files.containsKey(file)) {
                throw new FileNotFoundException(file)
            }
            files[file]
        }
        helper.registerAllowedMethod('writeFile', [Map]) { Map m -> written[m.file.toString()] = m.text.toString() }
        helper.registerAllowedMethod('sshPublisher', [Map]) { Map m -> publishers << m }
        helper.registerAllowedMethod('sshPublisherDesc', [Map]) { Map m -> m }
        helper.registerAllowedMethod('sshTransfer', [Map]) { Map m -> m }
        binding.setVariable('platformCommon', loadScript('vars/platformCommon.groovy'))
        script = loadScript('vars/kodiCommon.groovy')
    }

    @Test
    void readsBooleansPassedAsStrings() {
        assert script.isTrue(true)
        assert script.isTrue('true')
        assert script.isTrue('True')
        assert !script.isTrue(false)
        assert !script.isTrue('false')
        assert !script.isTrue(null)
    }

    @Test
    void uploadsOnlyWhenUploadResultIsTrue() {
        params.UPLOAD_RESULT = 'false'
        assert !script.uploadRequested()
        params.UPLOAD_RESULT = 'true'
        assert script.uploadRequested()
        params.UPLOAD_RESULT = false
        binding.getVariable('env').UPLOAD_RESULT = 'true'
        assert script.uploadRequested()
    }

    @Test
    void checksOutTheRevisionOfTheTrimmedRepository() {
        script.checkoutScm()
        assert binding.getVariable('env').GITHUB_REPO == 'lrusak'
        assert checkouts[0].branches == [[name: 'master']]
        assert checkouts[0].userRemoteConfigs[0].url == 'https://github.com/lrusak/xbmc.git'
        assert !binding.getVariable('env').PULLID
        assert !checkouts[0].userRemoteConfigs[0].refspec.contains('refs/pull')
    }

    @Test
    void fetchesThePullRequestRefsOfATriggeredBuild() {
        binding.getVariable('env').putAll([ghprbPullId: '123 '])
        script.checkoutScm()
        assert binding.getVariable('env').PULLID == '123'
        assert checkouts[0].branches == [[name: 'master']]
        assert checkouts[0].userRemoteConfigs[0].refspec.endsWith(
            '+refs/pull/123/*:refs/remotes/origin/pr/123/* +refs/pull/123/*:refs/remotes/lrusak/pr/123/*')
    }

    @Test
    void ignoresAPullRequestIdOfNull() {
        binding.getVariable('env').putAll([ghprbPullId: 'null'])
        script.checkoutScm()
        assert !binding.getVariable('env').PULLID
    }

    @Test
    void reusesTheDependsWhenTheHashMatches() {
        files['/ws/tools/depends/.last_success_revision'] = 'abc123_Debug_gl'
        script.checkDepends('_Debug_gl')
        assert binding.getVariable('env').BUILD_DEPENDS == 'no'
    }

    @Test
    void rebuildsTheDependsWhenTheHashDiffersOrIsMissing() {
        files['/ws/tools/depends/.last_success_revision'] = 'abc123_Release_gl'
        script.checkDepends('_Debug_gl')
        assert binding.getVariable('env').BUILD_DEPENDS == 'yes'
        files.clear()
        script.checkDepends('_Debug_gl')
        assert binding.getVariable('env').BUILD_DEPENDS == 'yes'
    }

    @Test
    void recordsTheHashOfTheDependsItBuilt() {
        script.buildDepends('_Release_gl')
        assert binding.getVariable('env').DEBUG_SWITCH == '--enable-debug'
        assert scripts[0].contains('--host=$BUILD_HOST')
        assert written == ['/ws/tools/depends/.last_success_revision': 'abc123_Release_gl']
    }

    @Test
    void usesTheReleaseSwitchForAReleaseBuild() {
        binding.getVariable('env').CONFIGURATION = 'Release'
        script.buildDepends('')
        assert binding.getVariable('env').DEBUG_SWITCH == '--disable-debug'
    }

    @Test
    void uploadsToTheMirrorsAndMovesTheFiles() {
        script.upload('kodi-1-x86', 'kodi-1-x86.apk,kodi-1-x86.aab', 'test-builds', 'android/x86')
        assert publishers[0].failOnError
        assert retries == 3
        List<Map> descs = publishers[0].publishers
        assert descs*.configName == ['mirrors-upload', 'jenkins-move-kodi']
        assert descs[0].transfers == [[sourceFiles: 'kodi-1-x86*']]
        assert descs[1].transfers == [[execCommand:
            '/usr/local/bin/jenkins-move-kodi.sh kodi-1-x86.apk,kodi-1-x86.aab test-builds/android/x86']]
    }

    @Test
    void givesAReleaseBranchOfXbmcAWorkspaceOfItsOwn() {
        params.putAll([GITHUB_REPO: 'xbmc', Revision: 'Piers'])
        binding.getVariable('env').putAll([JOB_BASE_NAME: 'webos-docker'])
        script.setEnvironment([:])
        assert binding.getVariable('env').CUSTOM_WORKSPACE == 'workspace/webos-docker_Piers'
    }

    @Test
    void givesAPullRequestToAReleaseBranchTheBranchsWorkspace() {
        params.putAll([GITHUB_REPO: 'xbmc', Revision: 'PR1'])
        binding.getVariable('env').putAll([JOB_BASE_NAME: 'webos-docker', ghprbGhRepository: 'xbmc/xbmc',
                                           ghprbTargetBranch: 'Omega'])
        script.setEnvironment([:])
        assert binding.getVariable('env').CUSTOM_WORKSPACE == 'workspace/webos-docker_Omega'
    }

    @Test
    void keepsAForksBranchOutOfTheReleaseBranchWorkspace() {
        params.putAll([GITHUB_REPO: 'lrusak', Revision: 'Piers'])
        binding.getVariable('env').putAll([JOB_BASE_NAME: 'webos-docker'])
        script.setEnvironment([:])
        assert binding.getVariable('env').CUSTOM_WORKSPACE == ''
    }

    @Test
    void takesTheThreadsFromTheCallOverTheNode() {
        binding.getVariable('env').BUILDTHREADS = '16'
        script.setBuildThreads([buildthreads: 8])
        assert binding.getVariable('env').BUILDTHREADS == 8
    }

    @Test
    void takesTheNodesThreadsWhenTheCallHasNone() {
        binding.getVariable('env').BUILDTHREADS = '16'
        script.setBuildThreads([:])
        assert binding.getVariable('env').BUILDTHREADS == '16'
    }

    @Test
    void usesAtMost64ThreadsFromTheCallAndDefaultsTo64() {
        script.setBuildThreads([buildthreads: 128])
        assert binding.getVariable('env').BUILDTHREADS == 64
        binding.getVariable('env').remove('BUILDTHREADS')
        script.setBuildThreads([:])
        assert binding.getVariable('env').BUILDTHREADS == 64
    }
}
