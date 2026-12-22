import com.lesfurets.jenkins.unit.BasePipelineTest
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class PlatformCommonTest extends BasePipelineTest {
    def script
    List<Map> checkouts = []
    int retries
    List<Map> publishers = []
    List sleeps = []
    boolean unix = true
    String listed = ''
    List<String> listCommands = []
    // What releaseBranch finds for a revision, and what it was asked about
    String base
    List<String> asked = []

    @BeforeEach
    void setUp() {
        super.setUp()
        helper.registerAllowedMethod('releaseBranch', [String, String]) { String repo, String revision ->
            asked << "${repo}:${revision}".toString()
            base
        }
        binding.getVariable('env').putAll([BUILD_NUMBER: '7', WORKSPACE: '/ws'])
        helper.registerAllowedMethod('retry', [Integer, Closure]) { Integer n, Closure body -> retries = n; body() }
        helper.registerAllowedMethod('checkout', [Map]) { Map scm -> checkouts << scm; [GIT_COMMIT: '0123456789abcdef'] }
        helper.registerAllowedMethod('sshPublisher', [Map]) { Map m -> publishers << m }
        helper.registerAllowedMethod('sshPublisherDesc', [Map]) { Map m -> m }
        helper.registerAllowedMethod('sshTransfer', [Map]) { Map m -> m }
        helper.registerAllowedMethod('sleep', [Map]) { Map m -> sleeps << "${m.time} ${m.unit}".toString() }
        helper.registerAllowedMethod('isUnix', [], { -> unix })
        helper.registerAllowedMethod('sh', [Map]) { Map m -> listCommands << m.script; listed }
        helper.registerAllowedMethod('bat', [Map]) { Map m -> listCommands << m.script; listed }
        script = loadScript('vars/platformCommon.groovy')
    }

    @Test
    void suffixesTheReleaseBranchesOfXbmc() {
        assert script.workspaceSuffix('xbmc', 'Piers', null, null) == '_Piers'
        assert script.workspaceSuffix('xbmc', 'master', null, null) == ''
        assert script.workspaceSuffix('lrusak', 'Piers', null, null) == ''
    }

    @Test
    void suffixesABranchBasedOnAReleaseBranch() {
        base = 'Piers'
        assert script.workspaceSuffix('lrusak', 'feature', null, null) == '_Piers'
        base = ''
        assert script.workspaceSuffix('lrusak', 'feature', null, null) == ''
        assert asked == ['lrusak:feature', 'lrusak:feature']
    }

    @Test
    void asksForNoBaseWhenTheNameOrTheTargetBranchDecides() {
        base = 'Piers'
        assert script.workspaceSuffix('xbmc', 'Nexus', null, null) == '_Nexus'
        assert script.workspaceSuffix('xbmc', 'PR1', 'xbmc/xbmc', 'Omega') == '_Omega'
        assert script.workspaceSuffix('xbmc', 'PR1', 'xbmc/xbmc', 'master') == ''
        assert asked.isEmpty()
    }

    @Test
    void suffixesAPullRequestToAReleaseBranch() {
        assert script.workspaceSuffix('xbmc', 'PR1', 'xbmc/xbmc', 'Nexus') == '_Nexus'
        assert script.workspaceSuffix('xbmc', 'PR1', 'xbmc/xbmc', 'master') == ''
        assert script.workspaceSuffix('xbmc', 'PR1', 'lrusak/xbmc', 'Nexus') == ''
    }

    @Test
    void checksOutAndNamesTheBuild() {
        Map scm = script.checkoutRevision('lrusak', 'my-branch', null)
        assert scm.GIT_COMMIT == '0123456789abcdef'
        assert retries == 5
        Map c = checkouts[0]
        assert c.branches == [[name: 'my-branch']]
        assert c.userRemoteConfigs[0].url == 'https://github.com/lrusak/xbmc.git'
        assert c.userRemoteConfigs[0].refspec == '+refs/heads/*:refs/remotes/origin/* +refs/heads/*:refs/remotes/lrusak/*'
        assert c.extensions[0].subMap(['reference', 'timeout', 'honorRefspec']) ==
            [reference: '/ws/../kodi', timeout: 60, honorRefspec: true]
        assert binding.getVariable('currentBuild').displayName == 'lrusak-my-branch-0123456-#7'
    }

    @Test
    void fetchesThePullRequestRefsOnlyForAPullRequest() {
        script.checkoutRevision('xbmc', 'PR123', '123')
        assert checkouts[0].userRemoteConfigs[0].refspec.contains('+refs/pull/123/*:refs/remotes/origin/pr/123/*')
        script.checkoutRevision('xbmc', 'master', null)
        assert !checkouts[1].userRemoteConfigs[0].refspec.contains('refs/pull')
    }

    @Test
    void uploadsToTheMirrorsAndMovesTheFiles() {
        script.upload('kodi-1-x86*', 'kodi-1-x86.apk,kodi-1-x86.aab', 'test-builds/android/x86')
        assert publishers[0].failOnError
        List<Map> descs = publishers[0].publishers
        assert descs*.configName == ['mirrors-upload', 'jenkins-move-kodi']
        assert descs*.sshRetry == [[retries: 2, retryDelay: 30000]] * 2
        assert descs[0].transfers == [[sourceFiles: 'kodi-1-x86*']]
        assert descs[1].transfers == [[execCommand:
            '/usr/local/bin/jenkins-move-kodi.sh kodi-1-x86.apk,kodi-1-x86.aab test-builds/android/x86', execTimeout: 120000]]
    }

    @Test
    void stagesTheFilesWithoutTheirFoldersWhenAsked() {
        script.upload('a/b.dmg,c/d.dmg', 'b.dmg,d.dmg', 'nightlies/osx/arm64/master', true)
        assert publishers[0].publishers[0].transfers == [[sourceFiles: 'a/b.dmg,c/d.dmg', flatten: true]]
    }

    @Test
    void namesTheNightliesOrTheTestBuilds() {
        assert script.uploadDestination('osx/arm64', 'master') == 'test-builds/osx/arm64'
        binding.getVariable('env').BUILD_CAUSE = 'TIMERTRIGGER'
        assert script.uploadDestination('osx/arm64', 'master') == 'nightlies/osx/arm64/master'
    }

    @Test
    void listsTheMatchingFilesOnUnix() {
        listed = 'tools/b.dmg\n\ntools/a.dmg\ntools/a.dmg\n'
        assert script.matchingFiles(['tools/*.dmg', 'tools/a.*']) == ['tools/a.dmg', 'tools/b.dmg']
        assert listCommands == ['ls -1 -d tools/*.dmg tools/a.* 2>/dev/null || true']
    }

    @Test
    void listsTheMatchingFilesOnWindowsWithSlashes() {
        unix = false
        listed = 'project\\Win32BuildSetup\\KodiSetup-x64.pdb\r\nproject\\Win32BuildSetup\\KodiSetup-x64.exe\r\n'
        assert script.matchingFiles(['project/Win32BuildSetup/*Setup-*-x64.*']) ==
            ['project/Win32BuildSetup/KodiSetup-x64.exe', 'project/Win32BuildSetup/KodiSetup-x64.pdb']
        assert listCommands == ['@for %%f in (project\\Win32BuildSetup\\*Setup-*-x64.*) do @echo %%f']
    }

    @Test
    void listsNothingWhenNothingMatches() {
        listed = ''
        assert script.matchingFiles(['*.dmg']) == []
    }
}
