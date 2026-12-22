/*
 * The branch of xbmc's repository that a revision is based on, so that a build of any branch gets the
 * workspace of that branch: the one with the fewest commits on top of it, master when tied. Returns
 * the release branch's name, '' for master, and null when it can't be told, so that callers keep going
 * by the revision's name.
 */

import groovy.transform.Field
import hudson.model.Run
import org.jenkinsci.plugins.github_branch_source.Connector
import org.kohsuke.github.GitHub

@Field final String GITHUB_APP_ID = 'github-app-xbmc'
@Field final List BRANCHES = ['master', 'Piers', 'Omega', 'Nexus']

String call(String repo, String revision) {
  if (repo == 'xbmc' && revision in BRANCHES) {
    return revision == 'master' ? '' : revision
  }
  String head = repo == 'xbmc' ? revision : "${repo}:${revision}"
  try {
    Map ahead = [:]
    for (String branch : BRANCHES) {
      ahead[branch] = aheadBy(currentBuild.rawBuild, branch, head)
    }
    return nearest(ahead)
  } catch (Exception e) {
    echo "releaseBranch: no base found for ${head}: ${e.message}"
    return null
  }
}

/** The branch with the fewest commits on top of it; the first of the BRANCHES on a tie. */
@NonCPS
String nearest(Map ahead) {
  String best = BRANCHES.min { ahead[it] }
  return best == 'master' ? '' : best
}

@NonCPS
int aheadBy(Run build, String base, String head) {
  def credentials = Connector.lookupScanCredentials(build.parent, 'https://api.github.com', GITHUB_APP_ID, 'xbmc')
  GitHub github = Connector.connect('https://api.github.com', credentials)
  try {
    return github.getRepository('xbmc/xbmc').getCompare(base, head).aheadBy
  } finally {
    Connector.release(github)
  }
}
