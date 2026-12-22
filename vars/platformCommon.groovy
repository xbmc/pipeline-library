/*
 * What buildFreeBSD, buildWindows and buildDarwin share.
 */

import groovy.transform.Field

@Field final List RELEASE_BRANCHES = ['Nexus', 'Omega', 'Piers']

/**
 * A workspace of its own for each release branch of xbmc's own repository, or a PR to one, or a branch
 * based on one.
 */
String workspaceSuffix(String repo, String revision, String ghRepository, String targetBranch) {
  if (repo == 'xbmc' && revision in RELEASE_BRANCHES) {
    return '_' + revision
  }
  if (ghRepository == 'xbmc/xbmc' && targetBranch in RELEASE_BRANCHES) {
    return '_' + targetBranch
  }
  String base = targetBranch ? null : releaseBranch(repo, revision)
  return base in RELEASE_BRANCHES ? '_' + base : ''
}

/**
 * Checks `revision` of `repo`'s xbmc out, with the refs of PR `pullId` if there is one, and names the
 * build after it. The freestyle jobs retried the checkout 4 times: five attempts. Objects are borrowed
 * from the kodi clone next to the workspace, if there is one. Returns the SCM variables.
 */
Map checkoutRevision(String repo, String revision, String pullId) {
  String refspec = "+refs/heads/*:refs/remotes/origin/* +refs/heads/*:refs/remotes/${repo}/*"
  if (pullId) {
    refspec += " +refs/pull/${pullId}/*:refs/remotes/origin/pr/${pullId}/* +refs/pull/${pullId}/*:refs/remotes/${repo}/pr/${pullId}/*"
  }
  Map scm = retry(5) {
    checkout([$class: 'GitSCM',
      branches: [[name: revision]],
      browser: [$class: 'GithubWeb', repoUrl: "https://github.com/${repo}/xbmc/"],
      userRemoteConfigs: [[url: "https://github.com/${repo}/xbmc.git", credentialsId: 'github-app-xbmc', refspec: refspec]],
      extensions: [
        [$class: 'CloneOption', shallow: false, noTags: false, reference: "${env.WORKSPACE}/../kodi".toString(), timeout: 60,
         depth: 0, honorRefspec: true],
        [$class: 'CheckoutOption', timeout: 20],
        [$class: 'PruneStaleBranch'],
      ]])
  }
  currentBuild.displayName = "${repo}-${revision}-${scm.GIT_COMMIT.take(7)}-#${env.BUILD_NUMBER}"
  return scm
}

/** Publishes the gtest results at `results`, if the build wrote any, and fails the build if a test failed. */
void publishTests(String results) {
  if (!fileExists(results)) {
    return
  }
  def summary = junit testResults: results, checksName: 'Tests'
  archiveArtifacts artifacts: results, allowEmptyArchive: true
  if (summary.failCount > 0) {
    currentBuild.result = 'FAILURE'
  }
}

/** Whether this is a timer build, which uploads to the nightlies. */
boolean isNightly() {
  return env.BUILD_CAUSE == 'TIMERTRIGGER' || env.UPSTREAM_BUILD_CAUSE == 'TIMERTRIGGER'
}

/** Sends the transfers to the mirrors as the freestyle jobs did: three tries, 30 seconds apart, and a failed upload doesn't fail the build. */
void uploadToMirrors(List transfers) {
  int attempt = 0
  try {
    retry(3) {
      if (attempt++ > 0) {
        sleep time: 30, unit: 'SECONDS'
      }
      sshPublisher(failOnError: true, publishers: [
        sshPublisherDesc(configName: 'Mirrors', verbose: false, transfers: transfers),
      ])
    }
  } catch (InterruptedException e) {
    throw e
  } catch (Exception e) {
    echo "Upload failed: ${e.message}"
  }
}

/** Adds the status of the binary addon build to the build's summary, and marks it unstable if any failed. */
def addonStatusBadge(pathesSuccess, pathesFailure) {

    println '#------------- BINARY ADDON STATUS ----------------#'
    if (fileExists(pathesSuccess)) {
        addonsOk = readFile file: pathesSuccess
        println 'addonsSucceeded: ' + addonsOk
        manager.listener.logger.println 'GROOVY: binary addons succeeded marker exists!'
        summary = manager.createSummary('accept.png')
        summary.appendText('<h1>The following binary addons were built successfully:</h1><ul>', false)
        addonsOk.split('\n').each {
            line -> summary.appendText('<li><b>' + line + '</b></li>', false)
        }
        summary.appendText('</ul>', false)
    } else {
        println "addon status file ${pathesSuccess} not found"
    }

    if (fileExists(pathesFailure)) {
        addonsFailed = readFile file: pathesFailure
        println 'addonsFailed: ' + addonsFailed
        manager.listener.logger.println 'GROOVY: binary addons failed marker exists!'
        manager.addWarningBadge('Build of binary addons failed.')
        summary = manager.createSummary('warning.gif')
        summary.appendText('<h1>Build of binary addons failed. This is treated as non-fatal. Following addons failed to build:</h1><ul>', false, false, false, 'red')
        addonsFailed.split('\n').each {
            line -> summary.appendText('<li><b>' + line + '</b></li>', false)
        }
        summary.appendText('</ul>', false)
        manager.buildUnstable()
    } else {
        println 'addonsFailed: none'
    }
    println '#--------------------------------------------------#'
}
