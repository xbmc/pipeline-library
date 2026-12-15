/*
 * Builds an xbmc/xbmc pull request on every platform the way the freestyle BuildMulti-PR job does:
 * the same skip rules, pre-checks, clang-format diffs, platform jobs and parameters, retries,
 * `default` commit status, review comments and Slack messages.
 *
 * Run by a multibranch job over xbmc/xbmc's pull requests. With `authors`, it builds only pull
 * requests whose head commit is by one of them; BuildMulti-PR skips the same authors.
 */

import groovy.transform.Field
import hudson.model.Action
import hudson.model.Cause
import hudson.model.CauseAction
import hudson.model.Job
import hudson.model.ParametersAction
import hudson.model.ParametersDefinitionProperty
import hudson.model.Queue
import hudson.model.Result
import hudson.model.Run
import hudson.model.StringParameterValue
import hudson.plugins.git.RevisionParameterAction
import java.util.regex.Pattern
import jenkins.model.Jenkins
import org.eclipse.jgit.transport.URIish
import org.jenkinsci.plugins.github_branch_source.Connector
import org.jenkinsci.plugins.workflow.steps.FlowInterruptedException
import org.kohsuke.github.GHCommitState
import org.kohsuke.github.GHIssueState
import org.kohsuke.github.GHPullRequest
import org.kohsuke.github.GHPullRequestReviewBuilder
import org.kohsuke.github.GHPullRequestReviewEvent
import org.kohsuke.github.GHPullRequestReviewState
import org.kohsuke.github.GHRepository
import org.kohsuke.github.GitHub

@Field final String GITHUB_APP_ID = 'github-app-xbmc'
// BuildMulti-PR posts as jenkins4kodi, this job as the GitHub App
@Field final List BOT_LOGINS = ['jenkins4kodi', 'jenkins-xbmc[bot]']
@Field final String RETRY_RULES = '/var/jenkins_home/rules/failures.txt'

// BuildMulti-PR's ghprb trigger settings
@Field final List SKIP_LABELS = ['No-Jenkins', 'No Jenkins', 'Jenkins: Ignore', 'Stale']
@Field final List SKIP_TARGETS = ['Dharma', 'Eden', 'Eden-ATV2-iOS5', 'Frodo', 'Frodo-ATV2-iOS6', 'Gotham',
    'Gotham_ios8', 'Helix', 'Helix-Android-x86', 'Isengard', 'Isengard-iOS9', 'Jarvis', 'Krypton', 'Leia',
    'Matrix', 'Nexus', 'Omega']
@Field final String SKIP_PHRASE = '.*\\[skip\\W+ci\\].*'
@Field final List EXCLUDED_PATHS = ['\\.clang-format', '\\.gitignore', '\\.github/.*', '.*/\\.clang-format',
    '.*/\\.gitignore', 'addons/.*', 'docs/.*', 'README\\.md', '.*/README\\.md', 'system/.*\\.xml',
    'system/shaders/.*', 'xbmc/*\\.dox']

// BuildMulti-PR's enabled phase jobs, in its order. Its conditions on Leia, Nexus and Omega always
// hold, as PRs to those branches are skipped.
@Field final Map PR_PARAMS = [GITHUB_REPO: 'xbmc', UPLOAD_RESULT: 'false', BUILD_BINARY_ADDONS: 'false']
@Field final List PLATFORMS = [
  [name: 'android-arm-docker', job: 'android-arm-docker'],
  [name: 'android-arm64-docker', job: 'android-arm64-docker'],
  // Gets only BuildMulti-PR's own parameters and no pinned commit
  [name: 'android-x86-docker', job: 'android-x86-docker', bare: true],
  [name: 'LINUX-64-GL-docker', job: 'linux-docker',
   params: [RENDERSYSTEM: 'gl', PLATFORM: 'Linux_x86_64', RUN_TESTS: 'true', FILTER_TESTS: '-TestNetwork.PingHost']],
  [name: 'LINUX-64-GLES-docker', job: 'linux-docker',
   params: [RENDERSYSTEM: 'gles', PLATFORM: 'Linux_x86_64', RUN_TESTS: 'true', FILTER_TESTS: '-TestNetwork.PingHost']],
  [name: 'LINUX-arm-GLES', job: 'LINUX',
   params: [RENDER_SYSTEM: 'gles', BUILD_HOST: 'arm-linux-gnueabihf', CORE_PLATFORM_NAME: 'wayland gbm']],
  [name: 'LINUX-aarch64-GLES-docker', job: 'linux-docker', params: [RENDERSYSTEM: 'gles', PLATFORM: 'Linux_arm64']],
  [name: 'IOS-ARM64', job: 'IOS-ARM64-pipeline', retries: 2],
  [name: 'TVOS', job: 'TVOS-pipeline', retries: 2],
  [name: 'OSX-64', job: 'OSX-64-pipeline', retries: 2],
  [name: 'OSX-ARM64', job: 'OSX-ARM64-pipeline', retries: 2],
  [name: 'WIN-32', job: 'WIN-32-pipeline', notOn: 'master'],
  [name: 'WIN-64', job: 'WIN-64-pipeline'],
  [name: 'WIN-ARM64', job: 'WIN-ARM64-pipeline', onlyOn: 'master'],
  [name: 'WIN-UWP-64', job: 'WIN-UWP-64-pipeline'],
  // Gets the PR as ghprbPullId instead of Revision
  [name: 'webos-docker', job: 'webos-docker', noRevision: true, params: [qualityGateThreshold: '2']],
]

def call(Map config = [:]) {
  properties([
    disableConcurrentBuilds(abortPrevious: true),
    buildDiscarder(logRotator(daysToKeepStr: '21', numToKeepStr: '200')),
  ])

  int prId = env.CHANGE_ID as int
  Map pr = pullRequest(currentBuild.rawBuild, prId)
  String skip = skipReason(currentBuild.rawBuild, prId, pr, config.authors ?: [])
  if (skip) {
    echo skip
    currentBuild.result = 'NOT_BUILT'
    currentBuild.description = skip
    return
  }
  currentBuild.description = pr.title
  setStatus(pr.head, 'PENDING', 'Build triggered for merge commit.')

  String result
  try {
    // The category BuildMulti-PR is in, so only one PR builds at a time across both jobs
    throttle(['BuildMulti']) {
      node('buildall') {
        timeout(time: 300, unit: 'MINUTES') {
          ws('workspace/BuildMulti-PR-pipeline') {
            setStatus(pr.head, 'PENDING', 'Build started for merge commit.')
            result = buildPR(prId, pr)
          }
        }
      }
    }
  } catch (Exception e) {
    setStatus(pr.head, 'FAILURE', 'Build finished. ')
    throw e
  }
  if (result == 'NOT_BUILT') {
    currentBuild.result = result
    return
  }

  reviewComments(currentBuild.rawBuild, prId).each { echo it }
  setStatus(pr.head, result == 'SUCCESS' ? 'SUCCESS' : 'FAILURE', 'Build finished. ')
  if (result != 'SUCCESS') {
    currentBuild.result = result
  }
  notifySlack(result, pr.title)
}

String buildPR(int prId, Map pr) {
  if (mergeableUnknown(currentBuild.rawBuild, prId)) {
    sleep 10
  }
  Map check = preCheck(currentBuild.rawBuild, prId)
  check.log.each { echo it }
  if (check.result) {
    return check.result
  }

  String mergeSha = checkoutAndFormat(prId)
  currentBuild.displayName = "pr${prId}-${mergeSha.take(7)}-${env.BUILD_NUMBER}"

  Map ghprb = ghprbParams(prId, pr)
  Map results = [:]
  Map branches = [:]
  for (Map p : platformsFor(pr.base)) {
    Map platform = p
    branches[platform.name] = { results[platform.name] = runPlatform(platform, ghprb, mergeSha, prId) }
  }
  parallel branches
  return combined(results.values())
}

String checkoutAndFormat(int prId) {
  deleteDir()
  checkout([$class: 'GitSCM',
    branches: [[name: "origin/pr/${prId}/merge"]],
    userRemoteConfigs: [[url: 'https://github.com/xbmc/xbmc', credentialsId: GITHUB_APP_ID,
      refspec: "+refs/pull/${prId}/merge:refs/remotes/origin/pr/${prId}/merge"]],
    extensions: [
      [$class: 'CloneOption', shallow: false, noTags: false, reference: "${env.WORKSPACE}/../kodi", depth: 0,
       honorRefspec: true],
      [$class: 'PruneStaleBranch'],
    ]])
  withEnv(["ghprbPullId=${prId}"]) {
    sh(label: 'clang-format diffs', script: '''{ set +e; } 2>/dev/null
{ set +x; } 2>/dev/null

file=PR$ghprbPullId.diff
git-clang-format --diff HEAD~ HEAD > "$file"
if [ -f "$file" -a ! -s "$file" ] || [ "$(cat $file)" = "no modified files to format" ]
then
        rm "$file"
fi


i=0
for commit in $(git log --format=%H --no-merges --reverse HEAD~..HEAD)
do
        i=$((i+1))
        abbrev=$(git show --format="%h" -s "$commit")
        parent=$(git show --format="%P" -s "$commit")
        file=PR$ghprbPullId-$(printf %04d $i)-$abbrev-$(git show --format="%f" -s "$commit" | head -c 34).diff
        git-clang-format --diff "$parent" "$commit" -- xbmc > "$file"
        if [ -f "$file" -a ! -s "$file" ] || [ "$(cat $file)" = "no modified files to format" ]
        then
                rm "$file"
        fi
done
''')
  }
  archiveArtifacts artifacts: 'PR*.diff', allowEmptyArchive: true
  return sh(returnStdout: true, script: 'git rev-parse HEAD').trim()
}

/** Starts a platform job, waits for it, and retries it as MultiJob does on a known failure. */
String runPlatform(Map p, Map ghprb, String mergeSha, int prId) {
  Map params = jobParams(p, ghprb, prId)
  String pin = p.bare ? null : mergeSha
  int retries = (p.retries ?: 1) as int
  Long itemId = null
  String runId = null
  int attempt = 0
  try {
    while (true) {
      itemId = schedule(p.job, params, pin, currentBuild.rawBuild)
      runId = null
      Map s = [:]
      waitUntil(initialRecurrencePeriod: 5000, quiet: true) {
        s = queueState(itemId)
        return s.state != 'QUEUED'
      }
      if (s.state != 'STARTED') {
        echo "${p.name}: removed from the queue"
        return 'ABORTED'
      }
      runId = s.id
      echo "${p.name}: started ${s.name} ${s.url}"
      waitUntil(initialRecurrencePeriod: 15000, quiet: true) {
        s = runState(runId)
        return !s.building
      }
      echo "${p.name}: ${s.name} finished with ${s.result}"
      if (s.result in ['UNSTABLE', 'FAILURE'] && isKnownFailure(runId)) {
        if (attempt < retries) {
          attempt++
          echo "${p.name}: known failure, retrying (${attempt} of ${retries})"
          continue
        }
        echo "${p.name}: known failure, no retries left"
      }
      return s.result
    }
  } catch (FlowInterruptedException e) {
    stop(itemId, runId)
    throw e
  }
}

void setStatus(String sha, String state, String description) {
  try {
    publishStatus(currentBuild.rawBuild, sha, state, description, env.BUILD_URL)
  } catch (Exception e) {
    echo "Could not set the default status: ${e}"
  }
}

/** The Slack plugin's messages for the results BuildMulti-PR notifies on. */
void notifySlack(String result, String title) {
  String previous = currentBuild.previousBuild?.result
  Map messages = [
    SUCCESS: [color: 'good', status: previous in ['UNSTABLE', 'FAILURE'] ? 'Back to normal' : 'Success'],
    UNSTABLE: [color: 'warning', status: 'Unstable'],
    FAILURE: [color: 'danger', status: previous == 'FAILURE' ? 'Still Failing' : 'Failure'],
  ]
  Map m = messages[result]
  if (!m) {
    return
  }
  String duration = currentBuild.durationString.replace(' and counting', '')
  slackSend color: m.color,
      message: "${env.JOB_NAME} - ${currentBuild.displayName} ${m.status} after ${duration} (<${env.BUILD_URL}|Open>)\n${title}"
}

@NonCPS
List platformsFor(String base) {
  return PLATFORMS.findAll { p -> (!p.onlyOn || p.onlyOn == base) && (!p.notOn || p.notOn != base) }
}

/** The ghprb parameters BuildMulti-PR has and MultiJob passes on to every platform job. */
@NonCPS
Map ghprbParams(int prId, Map pr) {
  return [
    sha1: "origin/pr/${prId}/merge".toString(),
    ghprbActualCommit: pr.head,
    ghprbActualCommitAuthor: pr.author,
    ghprbActualCommitAuthorEmail: pr.authorEmail,
    ghprbPullId: prId.toString(),
    ghprbTargetBranch: pr.base,
    ghprbSourceBranch: pr.source,
    ghprbPullAuthorLogin: pr.login,
    ghprbPullTitle: pr.title,
    ghprbPullLink: pr.url,
    ghprbGhRepository: 'xbmc/xbmc',
    BUILD_BINARY_ADDONS: 'false',
  ]
}

@NonCPS
Map jobParams(Map p, Map ghprb, int prId) {
  Map params = new LinkedHashMap(ghprb)
  if (!p.bare) {
    if (p.noRevision) {
      params.ghprbPullId = prId.toString()
    } else {
      params.Revision = "PR${prId}".toString()
    }
    params.putAll(PR_PARAMS)
    params.putAll(p.params ?: [:])
  }
  return params
}

/** MultiJob's build result: FAILURE if any job did worse than UNSTABLE. */
@NonCPS
String combined(Collection results) {
  if (results.any { !(it in ['SUCCESS', 'UNSTABLE']) }) {
    return 'FAILURE'
  }
  return results.contains('UNSTABLE') ? 'UNSTABLE' : 'SUCCESS'
}

/** BuildMulti-PR's ghprb trigger rules, the author rule first. */
@NonCPS
String skipReason(Run build, int prId, Map pr, List authors) {
  if (authors && !authors.any { pr.author.equalsIgnoreCase(it) }) {
    return "Head commit by ${pr.author}, who is not in the authors built here"
  }
  if (pr.closed) {
    return "PR #${prId} is ${pr.merged ? 'merged' : 'closed'}, nothing to build"
  }
  if (SKIP_TARGETS.contains(pr.base)) {
    return "Target ${pr.base} is not built"
  }
  String label = pr.labels.find { SKIP_LABELS.contains(it) }
  if (label) {
    return "Labelled ${label}"
  }
  Pattern phrase = Pattern.compile(SKIP_PHRASE, Pattern.CASE_INSENSITIVE | Pattern.DOTALL)
  if (phrase.matcher(pr.title).matches() || phrase.matcher(pr.body).matches()) {
    return 'Skip phrase'
  }
  List files = withRepo(build) { GHRepository repo -> repo.getPullRequest(prId).listFiles().toList()*.filename }
  if (!files.isEmpty() && files.every { f -> EXCLUDED_PATHS.any { f ==~ it } }) {
    return 'Only excluded paths changed'
  }
  return null
}

/////////////////////////////
// Jenkins and GitHub API calls, outside CPS

@NonCPS
def withRepo(Run build, Closure body) {
  def credentials = Connector.lookupScanCredentials(build.parent, 'https://api.github.com', GITHUB_APP_ID, 'xbmc')
  GitHub github = Connector.connect('https://api.github.com', credentials)
  try {
    return body(github.getRepository('xbmc/xbmc'))
  } finally {
    Connector.release(github)
  }
}

@NonCPS
Map pullRequest(Run build, int prId) {
  return withRepo(build) { GHRepository repo ->
    GHPullRequest pr = repo.getPullRequest(prId)
    String head = pr.head.sha
    def author = repo.getCommit(head).commitShortInfo.author
    return [
      head: head,
      author: author.name,
      authorEmail: author.email,
      title: pr.title ?: '',
      body: pr.body ?: '',
      base: pr.base.ref,
      source: pr.head.ref,
      login: pr.user.login,
      url: pr.htmlUrl.toString(),
      labels: pr.labels*.name,
      closed: pr.state == GHIssueState.CLOSED,
      merged: pr.isMerged(),
    ]
  }
}

@NonCPS
boolean mergeableUnknown(Run build, int prId) {
  return withRepo(build) { GHRepository repo ->
    GHPullRequest pr = repo.getPullRequest(prId)
    return !pr.isMerged() && pr.getMergeable() == null
  }
}

/** BuildMulti-PR's pre-SCM checks: closed PRs, merge conflicts, merge commits, Rebase needed. */
@NonCPS
Map preCheck(Run build, int prId) {
  return withRepo(build) { GHRepository repo ->
    List log = []
    GHPullRequest pr = repo.getPullRequest(prId)
    if (pr.getState() == GHIssueState.CLOSED) {
      log.add("PR #${prId} is ${pr.isMerged() ? 'merged' : 'closed'}, nothing to build".toString())
      return [result: 'NOT_BUILT', log: log]
    }
    boolean conflicted = !pr.isMerged() && !pr.getMergeable()
    if (conflicted) {
      log.add('ERROR: This PR has merge conflicts')
    }
    int mergeCommits = pr.listCommits().toList().count { it.getParents().length >= 2 }
    if (mergeCommits) {
      log.add("ERROR: This PR contains ${mergeCommits} merge commit(s)".toString())
    } else if (!conflicted && pr.getLabels().any { it.getName() == 'Rebase needed' }) {
      String rebaseComment = '@' + pr.getUser().getLogin() + ' this needs a rebase'
      pr.listComments().toList().findAll { BOT_LOGINS.contains(it.getUser().getLogin()) && it.getBody() == rebaseComment }
          .each { it.delete() }
      pr.setLabels(*pr.getLabels().collect { it.getName() }.minus('Rebase needed'))
    }
    return [result: conflicted || mergeCommits ? 'ABORTED' : null, log: log]
  }
}

@NonCPS
void publishStatus(Run build, String sha, String state, String description, String url) {
  withRepo(build) { GHRepository repo ->
    repo.createCommitStatus(sha, GHCommitState.valueOf(state), url, description, 'default')
  }
}

/** Queues a platform build as MultiJob does: declared defaults, safe overrides, pinned commit. */
@NonCPS
Long schedule(String jobName, Map params, String pin, Run upstream) {
  Job job = Jenkins.get().getItemByFullName(jobName, Job)
  if (job == null) {
    throw new IllegalStateException("job ${jobName} not found")
  }
  Map values = [:]
  ParametersDefinitionProperty definitions = job.getProperty(ParametersDefinitionProperty)
  definitions?.parameterDefinitions?.each { d ->
    def value = d.defaultParameterValue
    if (value != null) {
      values[d.name] = value
    }
  }
  params.each { k, v -> values[k] = new StringParameterValue(k, v.toString()) }

  List<Action> actions = [
    new ParametersAction(new ArrayList(values.values()), params.keySet()),
    new CauseAction(new Cause.UpstreamCause(upstream)),
  ]
  if (pin) {
    // Only for xbmc/xbmc: the git plugin would also apply it to the pipeline library's checkout
    actions.add(new RevisionParameterAction(pin, new URIish('https://github.com/xbmc/xbmc.git')))
  }
  def result = Queue.getInstance().schedule2((Queue.Task) job, 0, actions)
  if (result.item == null) {
    throw new IllegalStateException("${jobName} was refused by the queue")
  }
  return result.item.id
}

@NonCPS
Map queueState(Long itemId) {
  def item = Queue.getInstance().getItem(itemId)
  if (item == null) {
    return [state: 'LOST']
  }
  if (item instanceof Queue.LeftItem) {
    if (item.isCancelled()) {
      return [state: 'CANCELLED']
    }
    Run run = item.getExecutable() as Run
    if (run == null) {
      return [state: 'QUEUED']
    }
    return [state: 'STARTED', id: run.externalizableId, url: run.absoluteUrl, name: run.fullDisplayName]
  }
  return [state: 'QUEUED']
}

@NonCPS
Map runState(String runId) {
  Run run = Run.fromExternalizableId(runId)
  return [building: run.isBuilding(), result: run.result?.toString() ?: 'FAILURE', url: run.absoluteUrl,
          name: run.fullDisplayName]
}

/** MultiJob's retry rule: a line of the log matches one of the failure rules. */
@NonCPS
boolean isKnownFailure(String runId) {
  List<Pattern> rules = new File(RETRY_RULES).readLines().collect { Pattern.compile(it) }
  Run run = Run.fromExternalizableId(runId)
  BufferedReader reader = new BufferedReader(run.logReader)
  try {
    String line
    while ((line = reader.readLine()) != null) {
      for (Pattern rule : rules) {
        if (rule.matcher(line).find()) {
          return true
        }
      }
    }
  } finally {
    reader.close()
  }
  return false
}

@NonCPS
void stop(Long itemId, String runId) {
  Run run = runId ? Run.fromExternalizableId(runId) : null
  if (run == null && itemId != null) {
    def item = Queue.getInstance().getItem(itemId)
    if (item instanceof Queue.LeftItem) {
      // Started since the queue was last polled
      run = item.getExecutable() as Run
    } else if (item != null) {
      Queue.getInstance().cancel(item)
    }
  }
  if (run?.isBuilding()) {
    def executor = run.getExecutor()
    if (executor) {
      executor.interrupt(Result.ABORTED)
    } else if (run.respondsTo('doStop')) {
      run.doStop()
    }
  }
}

/** BuildMulti-PR's post-build script: the log-format review and the style diff comment. */
@NonCPS
List<String> reviewComments(Run build, int prId) {
  return withRepo(build) { GHRepository repo ->
    List<String> errors = []
    GHPullRequest pr = repo.getPullRequest(prId)
    try {
      checkLogging(pr)
    } catch (Exception ex) {
      errors.add('CheckLogging failed: ' + ex.toString())
    }
    try {
      checkStyle(pr, build)
    } catch (Exception ex) {
      errors.add('CheckStyle failed: ' + ex.toString())
    }
    return errors
  }
}

@NonCPS
void checkLogging(GHPullRequest pullRequest) {
  String commentStr = "Please update to the current log standards using `{}`.\n\nFor more information please see the [libfmt documentation](https://fmt.dev/latest/syntax.html)"
  pullRequest.listReviewComments().toList()
      .findAll { BOT_LOGINS.contains(it.getUser().getLogin()) && it.getBody() == commentStr }
      .each { it.delete() }

  pullRequest.listReviews().toList().findAll { BOT_LOGINS.contains(it.getUser().getLogin()) }.each { review ->
    // BuildMulti-PR dismisses first, which GitHub refuses (422) for its own leftover pending review
    if (review.getState() == GHPullRequestReviewState.PENDING) {
      review.delete()
    } else if (review.getBody().isEmpty() && review.getState() in
        [GHPullRequestReviewState.APPROVED, GHPullRequestReviewState.CHANGES_REQUESTED]) {
      review.dismiss('')
    }
  }

  Pattern printfConversion = Pattern.compile('"[^"]*%[-+#0]*(?:\\d+|\\*)?(?:\\.(?:\\d+|\\*))?(?:hh|h|ll|l|z|j|t|L)?[diouxXeEfgGcsp]')
  GHPullRequestReviewBuilder b = pullRequest.createReview()
  for (file in pullRequest.listFiles()) {
    String patch = file.getPatch()
    if (patch == null) {
      continue
    }
    boolean inLogCall = false
    patch.split('\n').eachWithIndex { line, position ->
      if (line.startsWith('-')) {
        return
      }
      if (line.contains('CLog::Log')) {
        inLogCall = true
      }
      if (inLogCall && line.startsWith('+') && printfConversion.matcher(line).find()) {
        b.comment(commentStr, file.getFilename(), position)
      }
      if (line.contains(';') || line.startsWith('@@')) {
        inLogCall = false
      }
    }
  }
  def review = b.create()
  if (review.listReviewComments().toList().size() > 0) {
    review.submit('', GHPullRequestReviewEvent.COMMENT)
  } else {
    review.delete()
  }
}

@NonCPS
void checkStyle(GHPullRequest pullRequest, Run build) {
  String commentStr = "I've made some formatting changes to meet the current code style. The diffs are available in the following links:"
  pullRequest.listComments().toList()
      .findAll { BOT_LOGINS.contains(it.getUser().getLogin()) && it.getBody().startsWith(commentStr) }
      .each { it.delete() }

  def artifacts = build.getArtifacts()
  String url = build.getAbsoluteUrl() + 'artifact/'
  for (artifact in artifacts) {
    String displayName = artifact.getDisplayPath()
    commentStr = commentStr + "\n - [${displayName}](${url + displayName})"
  }
  if (artifacts.size() > 0) {
    commentStr = commentStr + "\n\nFor more information please see our [current code style guidelines](https://github.com/xbmc/xbmc/blob/master/docs/CODE_GUIDELINES.md)."
    pullRequest.comment(commentStr)
  }
}
