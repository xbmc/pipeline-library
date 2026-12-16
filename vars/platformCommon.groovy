/*
 * What buildFreeBSD, buildWindows and buildDarwin share.
 */

import groovy.transform.Field
import hudson.plugins.throttleconcurrents.ThrottleJobProperty

@Field final List RELEASE_BRANCHES = ['Nexus', 'Omega', 'Piers']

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

@NonCPS
void addThrottleCategory(String name, int perNode, int total) {
  ThrottleJobProperty.DescriptorImpl descriptor = ThrottleJobProperty.fetchDescriptor()
  if (descriptor.getCategories().every { it.getCategoryName() != name }) {
    descriptor.getCategories().add(new ThrottleJobProperty.ThrottleCategory(name, perNode, total, null))
    descriptor.save()
  }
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
