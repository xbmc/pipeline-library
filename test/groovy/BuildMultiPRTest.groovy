import com.lesfurets.jenkins.unit.BasePipelineTest
import hudson.model.Result
import org.jenkinsci.plugins.workflow.steps.FlowInterruptedException
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertThrows

class BuildMultiPRTest extends BasePipelineTest {
    static final String MERGE_SHA = 'abcdef1234567890'
    static final List MASTER_PLATFORMS = ['android-arm-docker', 'android-arm64-docker', 'android-x86-docker',
        'LINUX-64-GL-docker', 'LINUX-64-GLES-docker', 'LINUX-arm-GLES', 'LINUX-aarch64-GLES-docker', 'IOS-ARM64',
        'TVOS', 'OSX-64', 'OSX-ARM64', 'WIN-64', 'WIN-ARM64', 'WIN-UWP-64', 'wasm', 'webos-docker']

    def script
    def jobs
    Map pr
    List files = ['xbmc/Application.cpp']
    Map preCheckResult = [result: null, log: []]
    // Results each job returns, one per attempt; SUCCESS once a job's list is used up
    Map<String, List<String>> results = [:]
    boolean knownFailure = false
    List scheduled = []
    List statuses = []
    List slack = []
    List marks = []
    List stopped = []
    int reviews = 0

    @BeforeEach
    void setUp() {
        super.setUp()
        binding.getVariable('env').putAll([CHANGE_ID: '123', BUILD_NUMBER: '7', BUILD_URL: 'https://jenkins/pr/7/',
            JOB_NAME: 'BuildMulti-PR-pipeline/PR-123', WORKSPACE: '/ws'])
        binding.getVariable('currentBuild').putAll([durationString: '1 min 2 sec and counting', previousBuild: null])

        helper.registerAllowedMethod('properties', [List], null)
        helper.registerAllowedMethod('disableConcurrentBuilds', [Map], null)
        helper.registerAllowedMethod('buildDiscarder', [Object], null)
        helper.registerAllowedMethod('logRotator', [Map], null)
        helper.registerAllowedMethod('throttle', [List, Closure]) { List c, Closure body -> body() }
        helper.registerAllowedMethod('ws', [String, Closure]) { String d, Closure body -> body() }
        helper.registerAllowedMethod('sleep', [Integer], null)
        helper.registerAllowedMethod('sh', [Map]) { Map m -> m.returnStdout ? MERGE_SHA + '\n' : 0 }
        helper.registerAllowedMethod('waitUntil', [Map, Closure]) { Map m, Closure c -> while (!c()) {} }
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
        script = loadScript('vars/buildMultiPR.groovy')
        pr = [head: 'headsha', author: 'Lukas Rusak', authorEmail: 'lukas@example.com', title: 'Fix the thing',
              body: '', base: 'master', source: 'fix-thing', login: 'lrusak',
              url: 'https://github.com/xbmc/xbmc/pull/123', labels: [], closed: false, merged: false]

        Map items = [:]
        script.metaClass.pullRequest = { b, int id -> pr }
        script.metaClass.withRepo = { b, Closure c -> files }
        script.metaClass.mergeableUnknown = { b, int id -> false }
        script.metaClass.preCheck = { b, int id -> preCheckResult }
        script.metaClass.publishStatus = { b, String sha, String state, String text, String url ->
            statuses << [sha, state, text]
        }
        jobs.metaClass.schedule = { String job, Map params, String pin, upstream, String pinRepo ->
            long id = scheduled.size() + 1
            scheduled << [job: job, params: params, pin: pin]
            items[id] = job
            return id
        }
        jobs.metaClass.queueState = { Long id -> [state: 'STARTED', id: "${items[id]}#${id}".toString(), name: items[id]] }
        jobs.metaClass.runState = { String runId ->
            String job = runId.split('#')[0]
            List queue = results[job] ?: []
            [building: false, result: queue ? queue.remove(0) : 'SUCCESS', name: job]
        }
        jobs.metaClass.isKnownFailure = { String runId -> knownFailure }
        jobs.metaClass.stop = { Long itemId, String runId -> stopped << runId }
        script.metaClass.reviewComments = { b, int id -> reviews++; [] }
    }

    String result() {
        binding.getVariable('currentBuild').result
    }

    List scheduledJobs() {
        scheduled*.job
    }

    Map paramsOf(String job, Map match = [:]) {
        scheduled.find { it.job == job && match.every { k, v -> it.params[k] == v } }
    }

    // Skip rules

    @Test
    void skipsOtherAuthorsWithoutAStatus() {
        script.call(authors: ['Someone Else'])
        assert result() == 'NOT_BUILT'
        assert statuses.isEmpty()
        assert scheduled.isEmpty()
    }

    @Test
    void buildsEveryAuthorWithoutAnAuthorList() {
        script.call()
        assert !scheduled.isEmpty()
    }

    @Test
    void matchesAuthorsIgnoringCase() {
        script.call(authors: ['lukas rusak'])
        assert !scheduled.isEmpty()
    }

    @Test
    void skipsClosedAndMergedPRs() {
        pr.closed = true
        assert script.skipReason(null, 123, pr, []) == 'PR #123 is closed, nothing to build'
        pr.merged = true
        assert script.skipReason(null, 123, pr, []) == 'PR #123 is merged, nothing to build'
    }

    @Test
    void skipsOldReleaseBranches() {
        pr.base = 'Omega'
        assert script.skipReason(null, 123, pr, []) == 'Target Omega is not built'
        pr.base = 'Piers'
        assert script.skipReason(null, 123, pr, []) == null
    }

    @Test
    void skipsLabels() {
        pr.labels = ['Type: Fix', 'Jenkins: Ignore']
        assert script.skipReason(null, 123, pr, []) == 'Labelled Jenkins: Ignore'
    }

    @Test
    void skipsTheSkipPhraseInTitleOrBody() {
        pr.body = 'Docs only.\n\n[skip ci]'
        assert script.skipReason(null, 123, pr, []) == 'Skip phrase'
        pr.body = ''
        pr.title = '[Skip CI] typo'
        assert script.skipReason(null, 123, pr, []) == 'Skip phrase'
    }

    @Test
    void skipsWhenOnlyExcludedPathsChange() {
        files = ['docs/README.Linux.md', 'addons/skin.estuary/xml/Home.xml', '.github/workflows/x.yml']
        assert script.skipReason(null, 123, pr, []) == 'Only excluded paths changed'
        files << 'xbmc/Application.cpp'
        assert script.skipReason(null, 123, pr, []) == null
    }

    // Platform jobs

    @Test
    void startsBuildMultiPRsPlatformsOnMaster() {
        script.call()
        List names = MASTER_PLATFORMS.collect { name -> jobs.PLATFORMS.find { it.name == name }.job }
        assert scheduledJobs() == names
    }

    @Test
    void startsWin32InsteadOfWinArm64OnReleaseBranches() {
        pr.base = 'Piers'
        script.call()
        assert scheduledJobs().contains('WIN-32-pipeline')
        assert !scheduledJobs().contains('WIN-ARM64-pipeline')
        assert !scheduledJobs().contains('wasm-pipeline')
    }

    @Test
    void passesThePRAndPinsTheMergeCommit() {
        script.call()
        Map gl = paramsOf('linux-x86_64-gl-pipeline')
        assert gl.pin == MERGE_SHA
        assert gl.params.subMap(['Revision', 'GITHUB_REPO', 'UPLOAD_RESULT', 'BUILD_BINARY_ADDONS', 'RUN_TESTS',
            'ghprbPullId', 'ghprbTargetBranch', 'ghprbActualCommit', 'sha1']) == [
            Revision: 'PR123', GITHUB_REPO: 'xbmc', UPLOAD_RESULT: 'false', BUILD_BINARY_ADDONS: 'false',
            RUN_TESTS: 'true', ghprbPullId: '123', ghprbTargetBranch: 'master', ghprbActualCommit: 'headsha',
            sha1: 'origin/pr/123/merge']
        // The Linux jobs' Jenkinsfiles set the platform and render system
        assert !gl.params.keySet().any { it in ['PLATFORM', 'RENDERSYSTEM', 'RENDER_SYSTEM', 'FILTER_TESTS'] }
    }

    @Test
    void pinsAndroidX86LikeTheOtherAndroidJobs() {
        script.call()
        Map x86 = paramsOf('android-x86-docker')
        assert x86.pin == MERGE_SHA
        assert x86.params.Revision == 'PR123'
        assert x86.params.ghprbPullId == '123'
        assert x86.params.GITHUB_REPO == 'xbmc'
        assert x86.params.UPLOAD_RESULT == 'false'
        assert x86.params.BUILD_BINARY_ADDONS == 'false'
    }

    @Test
    void passesWebosThePRAsGhprbPullId() {
        script.call()
        Map webos = paramsOf('webos-docker')
        assert webos.pin == MERGE_SHA
        assert !webos.params.containsKey('Revision')
        assert webos.params.ghprbPullId == '123'
        assert webos.params.qualityGateThreshold == '2'
    }

    // Results, status and Slack

    @Test
    void reportsSuccess() {
        script.call()
        assert result() != 'FAILURE'
        assert binding.getVariable('currentBuild').displayName == 'pr123-abcdef1-7'
        assert statuses == [
            ['headsha', 'PENDING', 'Build triggered for merge commit.'],
            ['headsha', 'PENDING', 'Build started for merge commit.'],
            ['headsha', 'SUCCESS', 'Build finished. '],
        ]
        assert reviews == 1
        assert slack.size() == 1
        assert slack[0].color == 'good'
        assert slack[0].message == 'BuildMulti-PR-pipeline/PR-123 - pr123-abcdef1-7 Success after 1 min 2 sec ' +
            '(<https://jenkins/pr/7/|Open>)\nFix the thing'
    }

    @Test
    void reportsUnstableAsAFailedStatus() {
        results['WIN-64-pipeline'] = ['UNSTABLE']
        script.call()
        assert result() == 'UNSTABLE'
        assert statuses.last() == ['headsha', 'FAILURE', 'Build finished. ']
        assert slack[0].color == 'warning'
        assert slack[0].message.contains(' Unstable after ')
    }

    @Test
    void marksTheBranchOfAPlatformThatFailed() {
        results['WIN-64-pipeline'] = ['FAILURE']
        results['OSX-64-pipeline'] = ['UNSTABLE']
        script.call()
        assert marks.sort { it[2] } == [['FAILURE', null, 'WIN-64: FAILURE'], ['UNSTABLE', null, 'OSX-64: UNSTABLE']].sort { it[2] }
    }

    @Test
    void reportsFailure() {
        results['OSX-64-pipeline'] = ['FAILURE']
        script.call()
        assert result() == 'FAILURE'
        assert statuses.last() == ['headsha', 'FAILURE', 'Build finished. ']
        assert slack[0].color == 'danger'
        assert slack[0].message.contains(' Failure after ')
    }

    @Test
    void reportsRepeatedFailure() {
        binding.getVariable('currentBuild').previousBuild = [result: 'FAILURE']
        results['OSX-64-pipeline'] = ['FAILURE']
        script.call()
        assert slack[0].message.contains(' Still Failing after ')
    }

    @Test
    void reportsBackToNormal() {
        binding.getVariable('currentBuild').previousBuild = [result: 'UNSTABLE']
        script.call()
        assert slack[0].message.contains(' Back to normal after ')
    }

    @Test
    void failsWhenAJobIsAborted() {
        results['TVOS-pipeline'] = ['ABORTED']
        script.call()
        assert result() == 'FAILURE'
    }

    // Pre-checks

    @Test
    void abortsOnMergeConflictsWithoutBuilding() {
        preCheckResult = [result: 'ABORTED', log: ['ERROR: This PR has merge conflicts']]
        script.call()
        assert result() == 'ABORTED'
        assert scheduled.isEmpty()
        assert reviews == 1
        assert statuses.last() == ['headsha', 'FAILURE', 'Build finished. ']
        assert slack.isEmpty()
    }

    @Test
    void stopsOnAPRClosedAfterTheTrigger() {
        preCheckResult = [result: 'NOT_BUILT', log: ['PR #123 is closed, nothing to build']]
        script.call()
        assert result() == 'NOT_BUILT'
        assert scheduled.isEmpty()
        assert reviews == 0
        assert slack.isEmpty()
    }

    // Retries

    @Test
    void retriesAKnownFailureOnce() {
        knownFailure = true
        results['WIN-64-pipeline'] = ['FAILURE', 'FAILURE', 'SUCCESS']
        script.call()
        assert scheduledJobs().count('WIN-64-pipeline') == 2
        assert result() == 'FAILURE'
    }

    @Test
    void retriesAKnownFailureTwiceOnApple() {
        knownFailure = true
        results['IOS-ARM64-pipeline'] = ['FAILURE', 'UNSTABLE', 'SUCCESS']
        script.call()
        assert scheduledJobs().count('IOS-ARM64-pipeline') == 3
        assert result() == 'SUCCESS' || result() == null
    }

    @Test
    void doesNotRetryAnUnknownFailure() {
        results['WIN-64-pipeline'] = ['FAILURE', 'SUCCESS']
        script.call()
        assert scheduledJobs().count('WIN-64-pipeline') == 1
        assert result() == 'FAILURE'
    }

    @Test
    void doesNotRetryAnAbortedJob() {
        knownFailure = true
        results['WIN-64-pipeline'] = ['ABORTED', 'SUCCESS']
        script.call()
        assert scheduledJobs().count('WIN-64-pipeline') == 1
    }

    // Errors and aborts

    @Test
    void setsAFailedStatusWhenTheBuildErrors() {
        script.metaClass.preCheck = { b, int id -> throw new IllegalStateException('GitHub is down') }
        assertThrows(IllegalStateException) { script.call() }
        assert statuses.last() == ['headsha', 'FAILURE', 'Build finished. ']
        assert slack.isEmpty()
    }

    @Test
    void stopsTheRunningJobWhenAborted() {
        jobs.metaClass.runState = { String runId ->
            if (runId.startsWith('WIN-64-pipeline#')) {
                throw new FlowInterruptedException(Result.ABORTED)
            }
            [building: false, result: 'SUCCESS', name: runId]
        }
        // JenkinsPipelineUnit's parallel rethrows a branch's exception as a RuntimeException
        assertThrows(Exception) { script.call() }
        assert stopped.any { it.startsWith('WIN-64-pipeline#') }
        assert statuses.last() == ['headsha', 'FAILURE', 'Build finished. ']
        assert reviews == 0
    }
}
