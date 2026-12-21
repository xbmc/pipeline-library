/*
 * Starts the platform jobs the BuildMulti jobs build, and follows them until they finish: queued
 * with parameters and a pinned commit, and retried as MultiJob does on a known failure.
 */

import groovy.transform.Field
import hudson.model.Action
import hudson.model.BooleanParameterDefinition
import hudson.model.BooleanParameterValue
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
import org.jenkinsci.plugins.workflow.steps.FlowInterruptedException

@Field final String RETRY_RULES = '/var/jenkins_home/rules/failures.txt'

/*
 * One row per platform job, in the BuildMulti jobs' order. `name` is the MultiJob alias, and `job`
 * the job it starts; `params` go to the job in every BuildMulti job. `pr`, `all` and `choice` hold
 * what BuildMulti-PR, BuildMulti-All and BuildMulti-Choice do differently; a row without one isn't
 * built by that job.
 *  - params: added to the row's;
 *  - retries: how often a known failure is retried, 1 by default;
 *  - bare: only the ghprb parameters and no pinned commit (PR);
 *  - noRevision: the PR as ghprbPullId instead of Revision (PR);
 *  - onlyOn, notOn: the target branches it is built for (PR); onlyOn also the revision it is built for (All).
 */
@Field final List PLATFORMS = [
  [name: 'android-arm-docker', job: 'android-arm-docker', pr: [:], all: [:], choice: [:]],
  [name: 'android-arm64-docker', job: 'android-arm64-docker', pr: [:], all: [:], choice: [:]],
  [name: 'android-x86-docker', job: 'android-x86-docker', pr: [bare: true], all: [:], choice: [:]],
  // FreeBSD builds aren't uploaded, like the Linux ones. Its add-ons are left off in Choice until it
  // is known whether they build.
  [name: 'FreeBSD', job: 'FreeBSD-pipeline', params: [UPLOAD_RESULT: 'false'], all: [:],
   choice: [params: [BUILD_BINARY_ADDONS: 'false']]],
  [name: 'LINUX-64-GL-docker', job: 'linux-x86_64-gl-pipeline', params: [BUILD_BINARY_ADDONS: 'false'],
   pr: [params: [RUN_TESTS: 'true']], all: [:], choice: [:]],
  [name: 'LINUX-64-GLES-docker', job: 'linux-x86_64-gles-pipeline', params: [BUILD_BINARY_ADDONS: 'false'],
   pr: [params: [RUN_TESTS: 'true']], all: [:], choice: [:]],
  [name: 'LINUX-arm-GLES', job: 'linux-arm-gles-pipeline', params: [BUILD_BINARY_ADDONS: 'false'],
   pr: [:], all: [:], choice: [:]],
  [name: 'LINUX-aarch64-GLES-docker', job: 'linux-arm64-gles-pipeline', params: [BUILD_BINARY_ADDONS: 'false'],
   pr: [:], all: [:], choice: [:]],
  [name: 'IOS-ARM64', job: 'IOS-ARM64-pipeline', pr: [retries: 2], all: [:], choice: [:]],
  [name: 'TVOS', job: 'TVOS-pipeline', pr: [retries: 2], all: [:], choice: [:]],
  [name: 'OSX-64', job: 'OSX-64-pipeline', pr: [retries: 2], all: [:], choice: [:]],
  [name: 'OSX-ARM64', job: 'OSX-ARM64-pipeline', pr: [retries: 2], all: [:], choice: [:]],
  [name: 'WIN-32', job: 'WIN-32-pipeline', pr: [notOn: 'master'], all: [:], choice: [:]],
  [name: 'WIN-64', job: 'WIN-64-pipeline', pr: [:], all: [:], choice: [:]],
  [name: 'WIN-ARM64', job: 'WIN-ARM64-pipeline', pr: [onlyOn: 'master'], all: [:], choice: [:]],
  [name: 'WIN-UWP-64', job: 'WIN-UWP-64-pipeline', pr: [:], all: [:], choice: [:]],
  // Not in BuildMulti-PR, which had wasm disabled. The wasm port only exists on master.
  [name: 'wasm', job: 'wasm-pipeline', pr: [onlyOn: 'master'], all: [onlyOn: 'master']],
  [name: 'webos-docker', job: 'webos-docker', pr: [noRevision: true, params: [qualityGateThreshold: '2']], all: [:],
   choice: [:]],
]

/** The rows a BuildMulti job builds, each with its own settings for that job merged in. */
@NonCPS
List forMode(String mode) {
  return PLATFORMS.findAll { it[mode] != null }.collect { row ->
    Map settings = row[mode]
    Map p = [name: row.name, job: row.job]
    p.putAll(settings.findAll { k, v -> k != 'params' })
    p.params = (row.params ?: [:]) + (settings.params ?: [:])
    return p
  }
}

/**
 * Starts a platform job with the parameters and pinned commit, waits for it, and retries it as
 * MultiJob does on a known failure. Returns its result.
 */
Map run(Map p, Map params, String pin, int retries, String pinRepo = 'xbmc/xbmc') {
  Long itemId = null
  String runId = null
  int attempt = 0
  try {
    while (true) {
      itemId = schedule(p.job, params, pin, currentBuild.rawBuild, pinRepo)
      runId = null
      Map s = [:]
      waitUntil(initialRecurrencePeriod: 5000, quiet: true) {
        s = queueState(itemId)
        return s.state != 'QUEUED'
      }
      if (s.state != 'STARTED') {
        echo "${p.name}: removed from the queue"
        return [result: 'ABORTED', runId: null]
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
      return [result: s.result, runId: runId]
    }
  } catch (FlowInterruptedException e) {
    stop(itemId, runId)
    throw e
  }
}

/** Shows a platform's branch as failed or unstable in the graph, without changing the build's result. */
void markBranch(String name, String result) {
  if (result != 'SUCCESS') {
    catchError(buildResult: null, stageResult: result == 'UNSTABLE' ? 'UNSTABLE' : 'FAILURE') {
      error("${name}: ${result}")
    }
  }
}

/** MultiJob's build result: FAILURE if any job did worse than UNSTABLE. */
@NonCPS
String combined(Collection results) {
  if (results.any { !(it in ['SUCCESS', 'UNSTABLE']) }) {
    return 'FAILURE'
  }
  return results.contains('UNSTABLE') ? 'UNSTABLE' : 'SUCCESS'
}

/////////////////////////////
// Jenkins API calls, outside CPS

/** Queues a platform build as MultiJob does: declared defaults, safe overrides, pinned commit. */
@NonCPS
Long schedule(String jobName, Map params, String pin, Run upstream, String pinRepo) {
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
  // A boolean parameter must stay one: 'false' is true in a when condition, and 'true' does not
  // equal true.
  params.each { k, v ->
    values[k] = definitions?.getParameterDefinition(k) instanceof BooleanParameterDefinition ?
      new BooleanParameterValue(k, v.toString().toBoolean()) : new StringParameterValue(k, v.toString())
  }

  List<Action> actions = [
    new ParametersAction(new ArrayList(values.values()), params.keySet()),
    new CauseAction(new Cause.UpstreamCause(upstream)),
  ]
  if (pin) {
    // Only for the repo built: the git plugin would also apply it to the pipeline library's checkout
    actions.add(new RevisionParameterAction(pin, new URIish("https://github.com/${pinRepo}.git".toString())))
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
