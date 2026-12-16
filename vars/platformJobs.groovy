/*
 * Starts the platform jobs the BuildMulti jobs build, and follows them until they finish: queued
 * with parameters and a pinned commit, and retried as MultiJob does on a known failure.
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
import org.jenkinsci.plugins.workflow.steps.FlowInterruptedException

@Field final String RETRY_RULES = '/var/jenkins_home/rules/failures.txt'

/**
 * Starts a platform job with the parameters and pinned commit, waits for it, and retries it as
 * MultiJob does on a known failure. Returns its result.
 */
String run(Map p, Map params, String pin, int retries) {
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
