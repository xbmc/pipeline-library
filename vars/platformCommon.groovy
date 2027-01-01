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

/** The repository, revision and pull request to build, from the job's parameters and the trigger. */
Map checkoutInputs() {
  String pullId = env.ghprbPullId && env.ghprbPullId != 'null' ? env.ghprbPullId.trim() : null
  return [repo: params.GITHUB_REPO?.trim() ?: 'xbmc', revision: params.Revision?.trim() ?: 'master', pullId: pullId]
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

/** Where a build is published: the nightlies' folder for its revision on a timer build, otherwise the test builds'. */
String uploadDestination(String folder, String revision) {
  return isNightly() ? "nightlies/${folder}/${revision}".toString() : "test-builds/${folder}".toString()
}

/**
 * The files in the workspace that match the globs `patterns`, relative to it, with `/` for separators.
 * A glob that matches nothing adds nothing.
 */
List matchingFiles(List patterns) {
  String found
  if (isUnix()) {
    found = sh(returnStdout: true, script: "ls -1 -d ${patterns.join(' ')} 2>/dev/null || true")
  } else {
    found = bat(returnStdout: true,
        script: "@for %%f in (${patterns.collect { it.replace('/', '\\') }.join(' ')}) do @echo %%f")
  }
  return found.readLines().collect { it.trim() }.findAll { it }.collect { it.replace('\\', '/') }.unique().sort()
}

/**
 * Sends the files `sourceFiles` names (globs, comma-separated, relative to the workspace) to the mirrors'
 * staging area, and has jenkins-move-kodi.sh move `names` (bare file names, comma-separated, no globs) into
 * `destination` (nightlies/... or test-builds/...). `flatten` stages the files without their folders. Three
 * tries, 30 seconds apart, and the build fails if the last one does.
 */
void upload(String sourceFiles, String names, String destination, boolean flatten = false) {
  echo "uploading ${sourceFiles}"
  echo "calling /usr/local/bin/jenkins-move-kodi.sh ${names} ${destination}"
  Map transfer = [sourceFiles: sourceFiles]
  if (flatten) {
    transfer.flatten = true
  }
  // The publisher does its own retries: a failed transfer only fails the build, so retry() never sees it
  Map sshRetry = [retries: 2, retryDelay: 30000]
  sshPublisher(
    failOnError: true,
    publishers: [
      sshPublisherDesc(configName: 'mirrors-upload', sshRetry: sshRetry, transfers: [sshTransfer(transfer)]),
      sshPublisherDesc(
        configName: 'jenkins-move-kodi',
        sshRetry: sshRetry,
        transfers: [sshTransfer(execCommand: "/usr/local/bin/jenkins-move-kodi.sh ${names} ${destination}",
            execTimeout: 120000)]
      )
    ]
  )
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
