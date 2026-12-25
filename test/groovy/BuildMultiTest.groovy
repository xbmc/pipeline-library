import com.lesfurets.jenkins.unit.BasePipelineTest
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class BuildMultiTest extends BasePipelineTest {
    static final String SHA = '0123456789abcdef'
    static final List ALL = ['android-arm-docker', 'android-arm64-docker', 'android-x86-docker', 'FreeBSD',
        'LINUX-64-GL-docker', 'LINUX-64-GLES-docker', 'LINUX-arm-GLES', 'LINUX-aarch64-GLES-docker', 'IOS-ARM64', 'TVOS',
        'OSX-64', 'OSX-ARM64', 'WIN-32', 'WIN-64', 'WIN-ARM64', 'WIN-UWP-64', 'wasm', 'webos-docker']
    static final List CHOICE = ['android-arm-docker', 'android-arm64-docker', 'android-x86-docker', 'FreeBSD',
        'LINUX-64-GL-docker', 'LINUX-64-GLES-docker', 'LINUX-arm-GLES', 'LINUX-aarch64-GLES-docker', 'IOS-ARM64', 'TVOS',
        'OSX-64', 'OSX-ARM64', 'WIN-32', 'WIN-64', 'WIN-ARM64', 'WIN-UWP-64',
        'webos-docker']
    static final List CHOICE_DEFAULTS = ['android-arm-docker', 'android-arm64-docker', 'IOS-ARM64', 'TVOS', 'OSX-64',
        'WIN-64', 'webos-docker']
    static final Map CURRENT = [Configuration: 'Default', Revision: 'master', GITHUB_REPO: 'xbmc', UPLOAD_RESULT: 'true',
        RUN_TESTS: 'true', BUILD_BINARY_ADDONS: 'true']

    def script
    // What releaseBranch finds for a revision: null when it can't tell
    String base
    def jobs
    Map params = [:]
    // What each platform was started with, by name
    Map<String, Map> started = [:]
    Map<String, String> results = [:]
    List marks = []
    List definitions
    List crons = []
    List slack = []
    List summaries = []
    Map discarder
    List workspaces = []

    @BeforeEach
    void setUp() {
        super.setUp()
        helper.registerAllowedMethod('releaseBranch', [String, String]) { String repo, String revision -> base }
        binding.getVariable('env').putAll([JOB_NAME: 'BuildMulti-All-pipeline', JOB_BASE_NAME: 'BuildMulti-All-pipeline', BUILD_NUMBER: '9',
            BUILD_URL: 'https://jenkins/all/9/', WORKSPACE: '/ws'])
        binding.setVariable('params', params)
        binding.getVariable('currentBuild').putAll([durationString: '2 hr 3 min and counting', previousBuild: null])
        binding.setVariable('manager', [createSummary: { String icon ->
            Map summary = [icon: icon]
            summaries << summary
            [appendText: { String html, boolean escape -> summary.html = html }]
        }])

        helper.registerAllowedMethod('properties', [List], null)
        helper.registerAllowedMethod('disableConcurrentBuilds', [], null)
        helper.registerAllowedMethod('buildDiscarder', [Object], null)
        helper.registerAllowedMethod('logRotator', [Map]) { Map m -> discarder = m }
        helper.registerAllowedMethod('parameters', [List]) { List d -> definitions = d }
        helper.registerAllowedMethod('choice', [Map]) { Map m -> m + [type: 'choice'] }
        helper.registerAllowedMethod('string', [Map]) { Map m -> m + [type: 'string'] }
        helper.registerAllowedMethod('booleanParam', [Map]) { Map m -> m + [type: 'boolean'] }
        helper.registerAllowedMethod('pipelineTriggers', [List], null)
        helper.registerAllowedMethod('cron', [String]) { String spec -> crons << spec }
        helper.registerAllowedMethod('ws', [String, Closure]) { String d, Closure body -> workspaces << d; body() }
        helper.registerAllowedMethod('sh', [Map]) { Map m -> m.returnStdout ? SHA + '\n' : 0 }
        helper.registerAllowedMethod('slackSend', [Map]) { Map m -> slack << m }
        helper.registerAllowedMethod('error', [String]) { String m -> throw new Exception(m) }
        helper.registerAllowedMethod('catchError', [Map, Closure]) { Map m, Closure body ->
            try {
                body()
            } catch (Exception e) {
                marks << [m.stageResult, m.buildResult, e.message]
            }
        }

        jobs = loadScript('vars/platformJobs.groovy')
        binding.setVariable('platformJobs', jobs)
        jobs.metaClass.run = { Map p, Map jobParams, String pin, int retries, String pinRepo ->
            started[p.name] = [job: p.job, params: jobParams, pin: pin, retries: retries, pinRepo: pinRepo]
            [result: results[p.name] ?: 'SUCCESS', runId: "${p.job}#1".toString()]
        }
        script = loadScript('vars/buildMulti.groovy')
        script.metaClass.buildCause = { build -> 'TIMERTRIGGER' }
        script.metaClass.addonBadges = { Map runs -> [:] }
    }

    String result() {
        binding.getVariable('currentBuild').result
    }

    // BuildMulti-All

    @Test
    void allBuildsEveryEnabledPlatform() {
        script.call()
        assert started.keySet() as List == ALL
    }

    @Test
    void allPinsEveryJobAndPassesItsParameters() {
        script.call()
        ALL.each { name ->
            Map s = started[name]
            assert s.pin == SHA, name
            assert s.retries == 1, name
            assert s.params.UPSTREAM_BUILD_CAUSE == 'TIMERTRIGGER', name
            assert s.params.subMap(['Configuration', 'Revision', 'GITHUB_REPO', 'RUN_TESTS']) ==
                CURRENT.subMap(['Configuration', 'Revision', 'GITHUB_REPO', 'RUN_TESTS']), name
        }
        assert started['FreeBSD'].params.subMap(['UPLOAD_RESULT', 'BUILD_BINARY_ADDONS']) ==
            [UPLOAD_RESULT: 'false', BUILD_BINARY_ADDONS: 'true']
        assert started['OSX-64'].params.subMap(CURRENT.keySet()) == CURRENT
        assert started['LINUX-64-GL-docker'].job == 'linux-x86_64-gl-pipeline'
        assert started['LINUX-64-GL-docker'].params.BUILD_BINARY_ADDONS == 'false'
        assert started['LINUX-aarch64-GLES-docker'].job == 'linux-arm64-gles-pipeline'
        assert started['LINUX-aarch64-GLES-docker'].params.BUILD_BINARY_ADDONS == 'false'
        assert started['LINUX-arm-GLES'].job == 'linux-arm-gles-pipeline'
        assert started['LINUX-arm-GLES'].params.keySet() == (CURRENT.keySet() + 'UPSTREAM_BUILD_CAUSE') as Set
        assert started['LINUX-arm-GLES'].params.BUILD_BINARY_ADDONS == 'false'
        assert started['webos-docker'].params.keySet() == (CURRENT.keySet() + 'UPSTREAM_BUILD_CAUSE') as Set
    }

    @Test
    void allPassesTheParametersItWasStartedWith() {
        params.putAll([Configuration: 'Release', Revision: 'Piers', GITHUB_REPO: 'lrusak', UPLOAD_RESULT: false,
            RUN_TESTS: false, BUILD_BINARY_ADDONS: false])
        script.call()
        assert started['OSX-64'].params.subMap(CURRENT.keySet()) == [Configuration: 'Release', Revision: 'Piers',
            GITHUB_REPO: 'lrusak', UPLOAD_RESULT: 'false', RUN_TESTS: 'false', BUILD_BINARY_ADDONS: 'false']
        assert binding.getVariable('currentBuild').displayName == 'lrusak-Piers-0123456-9'
    }

    @Test
    void allPinsTheCommitInTheRepoItBuilds() {
        script.call()
        assert started.values()*.pinRepo.unique() == ['xbmc/xbmc']
        params.GITHUB_REPO = 'lrusak'
        script.call()
        assert started.values()*.pinRepo.unique() == ['lrusak/xbmc']
    }

    @Test
    void allNamesTheBuildAfterTheRevision() {
        script.call()
        assert binding.getVariable('currentBuild').displayName == 'xbmc-master-0123456-9'
    }

    @Test
    void allOffersTheFreestyleParameters() {
        script.call()
        assert definitions*.name == ['Configuration', 'Revision', 'GITHUB_REPO', 'UPLOAD_RESULT', 'RUN_TESTS',
            'BUILD_BINARY_ADDONS']
        assert definitions.find { it.name == 'Configuration' }.choices == ['Default', 'Release', 'Debug']
        assert discarder == [daysToKeepStr: '14', numToKeepStr: '20', artifactNumToKeepStr: '5']
    }

    @Test
    void allBuildsWasmOnlyForMaster() {
        script.call()
        assert started.containsKey('wasm')
        started.clear()
        params.Revision = 'Piers'
        script.call()
        assert started.keySet() as List == ALL - 'wasm'
    }

    @Test
    void allBuildsWasmByTheBranchARevisionIsBasedOn() {
        params.putAll([Revision: 'feature', GITHUB_REPO: 'lrusak'])
        base = 'Piers'
        script.call()
        assert !started.containsKey('wasm')
        started.clear()
        base = ''
        script.call()
        assert started.containsKey('wasm')
    }

    @Test
    void allTakesTheRevisionDefaultFromTheJob() {
        script.call(revision: 'Piers')
        assert definitions.find { it.name == 'Revision' }.defaultValue == 'Piers'
        assert started['OSX-64'].params.Revision == 'Piers'
        assert !started.containsKey('wasm')
        started.clear()
        params.Revision = 'master'
        script.call(revision: 'Piers')
        assert started['OSX-64'].params.Revision == 'master'
        assert started.containsKey('wasm')
    }

    @Test
    void buildsInTheWorkspaceOfItsOwnJob() {
        script.call()
        script.call(revision: 'Piers')
        binding.getVariable('env').JOB_BASE_NAME = 'BuildMulti-Piers-pipeline'
        script.call(revision: 'Piers')
        binding.getVariable('env').JOB_BASE_NAME = 'BuildMulti-Choice-pipeline'
        script.call(choice: true)
        assert workspaces == ['workspace/BuildMulti-All-pipeline', 'workspace/BuildMulti-All-pipeline',
            'workspace/BuildMulti-Piers-pipeline', 'workspace/BuildMulti-Choice-pipeline']
    }

    @Test
    void setsNoTimerUnlessGivenOne() {
        script.call()
        assert crons.isEmpty()
        script.call(cron: '0 5 1-31/2 * *')
        assert crons == ['0 5 1-31/2 * *']
    }

    // BuildMulti-Choice

    @Test
    void choiceOffersEveryPlatformWithTheDefaultsTicked() {
        script.call(choice: true)
        List boxes = definitions.findAll { it.type == 'boolean' && it.name in CHOICE }
        assert boxes*.name == CHOICE
        assert boxes.findAll { it.defaultValue }*.name == CHOICE_DEFAULTS
        assert discarder == [daysToKeepStr: '7', numToKeepStr: '20', artifactNumToKeepStr: '5']
    }

    @Test
    void choiceBuildsTheDefaultsOnItsFirstBuild() {
        script.call(choice: true)
        assert started.keySet() as List == CHOICE_DEFAULTS
    }

    @Test
    void choiceBuildsTheTickedPlatforms() {
        CHOICE.each { params[it] = false }
        params['FreeBSD'] = true
        params['WIN-64'] = true
        script.call(choice: true)
        assert started.keySet() as List == ['FreeBSD', 'WIN-64']
    }

    @Test
    void choicePinsEveryJobAndPassesItsParameters() {
        CHOICE.each { params[it] = true }
        script.call(choice: true)
        assert started.keySet() as List == CHOICE
        CHOICE.each { name ->
            Map s = started[name]
            assert s.pin == SHA, name
            assert s.retries == 1, name
            assert s.params.UPSTREAM_BUILD_CAUSE == 'TIMERTRIGGER', name
        }
        assert started['FreeBSD'].params.subMap(['UPLOAD_RESULT', 'BUILD_BINARY_ADDONS']) ==
            [UPLOAD_RESULT: 'false', BUILD_BINARY_ADDONS: 'false']
        assert started['LINUX-arm-GLES'].params.BUILD_BINARY_ADDONS == 'false'
        assert started['OSX-64'].params.subMap(CURRENT.keySet()) == CURRENT
    }

    // Results, Slack and the add-on table

    @Test
    void failsWhenAPlatformFails() {
        results['TVOS'] = 'FAILURE'
        results['OSX-64'] = 'UNSTABLE'
        script.call()
        assert result() == 'FAILURE'
    }

    @Test
    void marksTheBranchesOfPlatformsThatDidNotSucceed() {
        results['TVOS'] = 'FAILURE'
        results['OSX-64'] = 'UNSTABLE'
        script.call()
        assert marks.sort { it[2] } == [['UNSTABLE', null, 'OSX-64: UNSTABLE'], ['FAILURE', null, 'TVOS: FAILURE']]
    }

    @Test
    void marksNoBranchWhenEveryPlatformSucceeds() {
        script.call()
        assert marks.isEmpty()
    }

    @Test
    void isUnstableWhenAPlatformIsUnstable() {
        results['OSX-64'] = 'UNSTABLE'
        script.call()
        assert result() == 'UNSTABLE'
        assert slack.isEmpty()
    }

    @Test
    void notifiesSlackOnlyOfFailures() {
        script.call()
        assert slack.isEmpty()
        results['TVOS'] = 'FAILURE'
        script.call()
        assert slack == [[color: 'danger',
            message: 'BuildMulti-All-pipeline - xbmc-master-0123456-9 Failure after 2 hr 3 min (<https://jenkins/all/9/|Open>)']]
        slack.clear()
        binding.getVariable('currentBuild').previousBuild = [result: 'FAILURE']
        script.call()
        assert slack[0].message.contains(' Still Failing after ')
    }

    @Test
    void namesTheBuildCauseAsEnvInjectDoes() {
        assert script.causeNames(['hudson.triggers.TimerTrigger$TimerTriggerCause']) == 'TIMERTRIGGER'
        assert script.causeNames(['hudson.model.Cause$UserIdCause']) == 'MANUALTRIGGER'
        assert script.causeNames(['hudson.model.Cause$UserIdCause', 'hudson.model.Cause$UpstreamCause']) ==
            'MANUALTRIGGER,UPSTREAMTRIGGER'
    }

    @Test
    void tablesTheBinaryAddons() {
        String built = 'The following binary addons were built successfully:<br/><b>audiodecoder.a</b><br/><b>pvr.b</b>'
        String failed = 'Build of binary addons failed.<br/><b>pvr.b</b>'
        List tables = script.addonTables([
            'OSX-64': [built],
            'android-arm-docker': [built.replace('<b>pvr.b</b>', ''), failed],
            'WIN-64': ['Unrelated badge'],
        ])
        assert tables*.icon == ['completed.gif', 'warning.gif']
        assert tables[0].html.startsWith('<h1>binary addons build successfully on all platforms</h1>\n<table')
        assert tables[0].html.contains('<td>android-arm-docker</td>\n   <td>OSX-64</td>')
        assert !tables[0].html.contains('WIN-64')
        assert tables[0].html.contains('<td>audiodecoder.a</td>\n   <td style="text-align: center;">&#9989;</td>\n' +
            '   <td style="text-align: center;">&#9989;</td>')
        assert tables[1].html.contains('<td>pvr.b</td>\n   <td style="text-align: center;">&#10060;</td>\n' +
            '   <td style="text-align: center;">&#9989;</td>')
    }

    @Test
    void readsTheSummariesThePlatformBuildsAdd() {
        List actions = [new AppendTextBadgeSummaryAction(text: 'groovy-postbuild'),
            new BadgeSummaryAction(text: 'badge'), new OtherAction(text: 'other')]
        assert script.summaryTexts(actions) == ['groovy-postbuild', 'badge']
    }

    @Test
    void publishesTheAddonTables() {
        script.metaClass.addonBadges = { Map runs ->
            assert runs.keySet() == ALL as Set
            ['OSX-64': ['Build of binary addons failed.<br/><b>pvr.b</b>']]
        }
        script.call()
        assert summaries*.icon == ['error.gif']
        assert summaries[0].html.startsWith('<h1>binary addons failed on all platforms</h1>')
    }

    @Test
    void namesTheAddonColumnsAfterThePlatforms() {
        List columns
        script.metaClass.addonBadges = { Map runs -> columns = runs.keySet() as List; [:] }
        CHOICE.each { params[it] = false }
        params['IOS-ARM64'] = true
        script.call(choice: true)
        assert columns == ['IOS-ARM64']
    }
}

class AppendTextBadgeSummaryAction { String text }

class BadgeSummaryAction { String text }

class OtherAction { String text }
