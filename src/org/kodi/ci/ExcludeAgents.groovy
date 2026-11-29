package org.kodi.ci

import com.cloudbees.groovy.cps.NonCPS
import hudson.model.InvisibleAction
import hudson.model.Label
import hudson.model.Run
import hudson.model.labels.LabelAssignmentAction
import hudson.model.queue.SubTask
import jenkins.model.Jenkins
import jenkins.model.RunAction2

/**
 * Gives a queued build a label expression in place of its job's, to keep it off some agents.
 * The queue copies it onto the build, which drops it on arrival: Jenkins refuses to save a
 * library class, and a build record that names one fails at its first save.
 */
class ExcludeAgents extends InvisibleAction implements LabelAssignmentAction, RunAction2 {
  final String expression

  ExcludeAgents(String expression) {
    this.expression = expression
  }

  @NonCPS
  @Override
  Label getAssignedLabel(SubTask task) {
    return Jenkins.get().getLabel(expression)
  }

  @NonCPS
  @Override
  void onAttached(Run<?, ?> run) {
    run.removeAction(this)
  }

  @NonCPS
  @Override
  void onLoad(Run<?, ?> run) {
  }
}
