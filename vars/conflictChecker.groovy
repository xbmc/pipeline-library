/*
 * Runs on each push to xbmc: labels and comments on the open pull requests that no longer merge.
 * It replaces the GitHub-ConflictChecker freestyle job. DRY_RUN only says what would change.
 */

import groovy.transform.Field
import hudson.model.Run
import org.jenkinsci.plugins.github_branch_source.Connector
import org.kohsuke.github.GHDirection
import org.kohsuke.github.GHIssueState
import org.kohsuke.github.GHPullRequestQueryBuilder
import org.kohsuke.github.GitHub

@Field final String GITHUB_APP_ID = 'github-app-xbmc'
@Field final String LABEL = 'Rebase needed'

def call() {
  pipeline {
    // Only the checkout takes an executor: the rest is GitHub calls and waiting
    agent none
    options {
      disableConcurrentBuilds()
      buildDiscarder(logRotator(numToKeepStr: '10'))
      timeout(time: 60, unit: 'MINUTES')
      skipDefaultCheckout()
    }
    triggers {
      githubPush()
    }
    parameters {
      booleanParam(name: 'DRY_RUN', defaultValue: false,
          description: 'Only list the pull requests that would be changed.')
    }
    stages {
      // The push trigger watches the repositories the job has checked out
      stage('Checkout') {
        agent any
        steps {
          checkout([$class: 'GitSCM',
              branches: [[name: '*/master']],
              userRemoteConfigs: [[url: 'https://github.com/xbmc/xbmc.git']],
              extensions: [[$class: 'CloneOption', shallow: true, depth: 1, noTags: true, honorRefspec: true]]])
        }
      }
      stage('Check pull requests') {
        steps {
          script {
            checkPullRequests(params.DRY_RUN?.toString() == 'true')
          }
        }
      }
    }
  }
}

void checkPullRequests(boolean dryRun) {
  for (Map pr : openPullRequests(currentBuild.rawBuild)) {
    echo "PR#${pr.number}: ${pr.title}"
    if (pr.labels.contains(LABEL) || mergeableState(pr.number) != false) {
      continue
    }
    String message = "@${pr.author} this needs a rebase"
    if (dryRun) {
      echo "Would label PR#${pr.number} and comment: ${message}"
      continue
    }
    echo message
    addLabel(currentBuild.rawBuild, pr.number, LABEL)
    sleep(time: 1, unit: 'SECONDS')
    comment(currentBuild.rawBuild, pr.number, message)
  }
}

/** Whether a pull request merges, or null when GitHub does not say after a minute. */
Boolean mergeableState(int number) {
  Boolean state = mergeable(currentBuild.rawBuild, number)
  // GitHub works it out after being asked, and can leave it unknown indefinitely
  for (int tries = 0; state == null && tries < 15; tries++) {
    sleep(time: 4, unit: 'SECONDS')
    state = mergeable(currentBuild.rawBuild, number)
  }
  return state
}

/////////////////////////////
// GitHub API calls, outside CPS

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

/** The open pull requests, the longest untouched first. */
@NonCPS
List openPullRequests(Run build) {
  return withRepo(build) { repo ->
    def query = repo.queryPullRequests()
    query.state(GHIssueState.OPEN)
    query.sort(GHPullRequestQueryBuilder.Sort.UPDATED)
    query.direction(GHDirection.ASC)
    List prs = []
    for (pr in query.list()) {
      prs << [number: pr.getNumber(), title: pr.getTitle(), author: pr.getUser().getLogin(),
              labels: pr.getLabels().collect { it.getName() }]
    }
    return prs
  }
}

@NonCPS
Boolean mergeable(Run build, int number) {
  return withRepo(build) { repo -> repo.getPullRequest(number).getMergeable() }
}

@NonCPS
void addLabel(Run build, int number, String label) {
  withRepo(build) { repo -> repo.getPullRequest(number).addLabels(label) }
}

@NonCPS
void comment(Run build, int number, String message) {
  withRepo(build) { repo -> repo.getPullRequest(number).comment(message) }
}
