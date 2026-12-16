/*
 * Builds Kodi on the FreeBSD agent the way the freestyle FreeBSD job does: the in-tree
 * tools/buildsteps/freebsd scripts, with the same parameters, workspace, build name, tests and
 * warnings gate. The pinned commit a BuildMulti job passes reaches the checkout through the git
 * plugin's RevisionParameterAction.
 *
 * freebsd/package builds nothing, so there is no package to archive.
 */

import groovy.transform.Field

@Field final List RELEASE_BRANCHES = ['Nexus', 'Omega', 'Piers']

// Each step runs with the agent's bash, as the freestyle job's shell steps do: /bin/sh on FreeBSD
// isn't bash, and a script with its own #! line runs without sh's -e.
@Field final String BASH = '#!/usr/local/bin/bash\n'
@Field final List STEPS = [
  '. $WORKSPACE/tools/buildsteps/freebsd/prepare-depends',
  '. $WORKSPACE/tools/buildsteps/freebsd/configure-depends',
  '. $WORKSPACE/tools/buildsteps/freebsd/make-depends',
  '. $WORKSPACE/tools/buildsteps/freebsd/prepare-xbmc',
  '''if [ "${RUN_TESTS}" == "true" ]
then
export CONFIG_EXTRA=" --enable-gtest"
fi
. $WORKSPACE/tools/buildsteps/freebsd/configure-xbmc''',
  '. $WORKSPACE/tools/buildsteps/freebsd/make-xbmc',
  '''if [ "${RUN_TESTS}" == "true" ]
then
. $WORKSPACE/tools/buildsteps/freebsd/run-tests
fi''',
]

def call() {
  // The first build has no parameters yet, so it takes the defaults
  String repo = params.GITHUB_REPO ?: 'xbmc'
  String revision = params.Revision ?: 'master'
  String pullId = env.ghprbPullId && env.ghprbPullId != 'null' ? env.ghprbPullId : null
  String suffix = workspaceSuffix(repo, revision, env.ghprbGhRepository, env.ghprbTargetBranch)
  // The node's default workspace is workspace/<job>; asking for it again gives <job>@2
  String workspace = suffix ? "workspace/${env.JOB_BASE_NAME}${suffix}" : ''

  pipeline {
    options {
      skipDefaultCheckout()
      buildDiscarder(logRotator(numToKeepStr: '10', artifactNumToKeepStr: '15'))
    }
    parameters {
      choice(name: 'Configuration', choices: ['Default', 'Debug', 'Release'],
          description: 'Default is decided by the in tree build scripts (see tools/buildsteps/defaultenv).')
      string(name: 'Revision', defaultValue: 'master', trim: true, description: 'Revision (Branch/Tag/Commit)')
      string(name: 'GITHUB_REPO', defaultValue: 'xbmc',
          description: 'The repository/fork to build from. (e.g. the name of the github user).')
      booleanParam(name: 'UPLOAD_RESULT', defaultValue: false,
          description: "Whether the resulting builds should be uploaded to test-builds / Note: doesn't do anything yet")
      booleanParam(name: 'RUN_TESTS', defaultValue: true,
          description: 'Turn this on if you want to build and run the xbmc unit tests based on gtest.')
      booleanParam(name: 'BUILD_BINARY_ADDONS', defaultValue: false,
          description: 'Whether binary addons should be built or not.')
      string(name: 'ADDONS', defaultValue: 'all', trim: true, description: 'Which binary addons should be built.')
    }
    agent {
      node {
        label 'Freebsd'
        customWorkspace workspace
      }
    }
    stages {
      stage('Checkout') {
        steps {
          script {
            // The freestyle job's SCM checkout retry count of 4: five attempts
            Map scm = retry(5) { checkoutRevision(repo, revision, pullId) }
            currentBuild.displayName = "${repo}-${revision}-${scm.GIT_COMMIT.take(7)}-#${env.BUILD_NUMBER}"
          }
        }
      }
      stage('Build') {
        steps {
          script {
            for (String step : STEPS) {
              sh BASH + step
            }
          }
        }
      }
    }
    post {
      always {
        script {
          publishResults()
        }
      }
    }
  }
}

/** The freestyle job's publishers: test results for every build, the warnings recorder only if it hasn't failed. */
void publishResults() {
  if (fileExists('gtestresults.xml')) {
    junit testResults: 'gtestresults.xml', checksName: 'Tests'
    archiveArtifacts artifacts: 'gtestresults.xml', allowEmptyArchive: true
  }
  if (currentBuild.currentResult in ['SUCCESS', 'UNSTABLE']) {
    recordIssues tools: [clang()], filters: [includeFile('xbmc/.*')],
        qualityGates: [[threshold: 2, type: 'TOTAL', criticality: 'FAILURE']]
  }
}

Map checkoutRevision(String repo, String revision, String pullId) {
  String refspec = "+refs/heads/*:refs/remotes/origin/* +refs/heads/*:refs/remotes/${repo}/*"
  if (pullId) {
    refspec += " +refs/pull/${pullId}/*:refs/remotes/origin/pr/${pullId}/* +refs/pull/${pullId}/*:refs/remotes/${repo}/pr/${pullId}/*"
  }
  return checkout([$class: 'GitSCM',
    branches: [[name: revision]],
    browser: [$class: 'GithubWeb', repoUrl: "https://github.com/${repo}/xbmc/"],
    userRemoteConfigs: [[url: "https://github.com/${repo}/xbmc.git", credentialsId: 'github-app-xbmc', refspec: refspec]],
    extensions: [
      [$class: 'CloneOption', shallow: false, noTags: false, reference: "${env.WORKSPACE}/../kodi", timeout: 60, depth: 0,
       honorRefspec: true],
      [$class: 'CheckoutOption', timeout: 20],
      [$class: 'PruneStaleBranch'],
    ]])
}

/** A workspace of its own for each release branch of xbmc's own repository, or a PR to one. */
@NonCPS
String workspaceSuffix(String repo, String revision, String ghRepository, String targetBranch) {
  if (repo == 'xbmc' && revision in RELEASE_BRANCHES) {
    return '_' + revision
  }
  if (ghRepository == 'xbmc/xbmc' && targetBranch in RELEASE_BRANCHES) {
    return '_' + targetBranch
  }
  return ''
}
