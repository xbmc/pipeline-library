/*
 * Builds Kodi on the FreeBSD agent the way the freestyle FreeBSD job does: the in-tree
 * tools/buildsteps/freebsd scripts, with the same parameters, workspace, build name, tests and
 * warnings gate. The pinned commit a BuildMulti job passes reaches the checkout through the git
 * plugin's RevisionParameterAction.
 *
 * freebsd/package builds nothing, so there is no package to archive.
 */

import groovy.transform.Field

// Each step runs with the agent's bash, as the freestyle job's shell steps do: /bin/sh on FreeBSD
// isn't bash, and a script with its own #! line runs without sh's -e.
@Field final String BASH = '#!/usr/local/bin/bash\n'
@Field final String STEPS = '. $WORKSPACE/tools/buildsteps/freebsd/'

def call() {
  // The first build has no parameters yet, so it takes the defaults
  String repo = params.GITHUB_REPO ?: 'xbmc'
  String revision = params.Revision ?: 'master'
  String pullId = env.ghprbPullId && env.ghprbPullId != 'null' ? env.ghprbPullId : null
  String suffix = platformCommon.workspaceSuffix(repo, revision, env.ghprbGhRepository, env.ghprbTargetBranch)
  // The node's default workspace is workspace/<job>; asking for it again gives <job>@2
  String workspace = suffix ? "workspace/${env.JOB_BASE_NAME}${suffix}" : ''

  pipeline {
    options {
      skipDefaultCheckout()
      disableConcurrentBuilds()
      buildDiscarder(logRotator(daysToKeepStr: '7', numToKeepStr: '35', artifactNumToKeepStr: '20'))
    }
    parameters {
      choice(name: 'Configuration', choices: ['Default', 'Debug', 'Release'],
          description: 'Default is decided by the in tree build scripts (see tools/buildsteps/defaultenv).')
      string(name: 'Revision', defaultValue: 'master', trim: true, description: 'Revision (Branch/Tag/Commit)')
      string(name: 'GITHUB_REPO', defaultValue: 'xbmc',
          description: 'The repository/fork to build from. (e.g. the name of the github user).')
      booleanParam(name: 'BUILD_BINARY_ADDONS', defaultValue: false,
          description: 'Whether binary addons should be built or not.')
      string(name: 'ADDONS', defaultValue: 'all', trim: true, description: 'Which binary addons should be built.')
      booleanParam(name: 'RUN_TESTS', defaultValue: true,
          description: 'Turn this on if you want to build and run the xbmc unit tests based on gtest.')
      booleanParam(name: 'UPLOAD_RESULT', defaultValue: false,
          description: "Whether the resulting builds should be uploaded to test-builds / Note: doesn't do anything yet")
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
            platformCommon.checkoutRevision(repo, revision, pullId)
          }
        }
      }
      stage('Prepare') {
        steps {
          sh BASH + STEPS + 'prepare-depends'
        }
      }
      stage('Depends') {
        steps {
          sh BASH + STEPS + 'configure-depends'
          sh BASH + STEPS + 'make-depends'
        }
      }
      stage('Build') {
        steps {
          sh BASH + STEPS + 'prepare-xbmc'
          sh BASH + '''if [ "${RUN_TESTS}" == "true" ]
then
export CONFIG_EXTRA=" --enable-gtest"
fi
''' + STEPS + 'configure-xbmc'
          sh BASH + STEPS + 'make-xbmc'
        }
      }
      stage('Tests') {
        when { expression { return params.RUN_TESTS?.toString() == 'true' } }
        steps {
          sh BASH + STEPS + 'run-tests'
        }
        post {
          always {
            script {
              platformCommon.publishTests('gtestresults.xml')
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

/** The freestyle job's warnings recorder, which only runs if the build hasn't failed. */
void publishResults() {
  if (currentBuild.currentResult in ['SUCCESS', 'UNSTABLE']) {
    recordIssues tools: [clang()], filters: [includeFile('xbmc/.*'), excludeFile('.*/tools/depends/.*')],
        qualityGates: [[threshold: 2, type: 'TOTAL', criticality: 'FAILURE']]
  }
}
