/*
 * Builds a revision on every platform the way the freestyle BuildMulti-All job does, or on the
 * platforms ticked the way BuildMulti-Choice does with `choice: true`: the same parameters,
 * retries, binary add-on table and Slack messages. Every platform job gets the pinned commit and
 * the build cause.
 *
 * `cron` is BuildMulti-All's timer. Leave it out until the pipeline takes over the nightly, or both
 * jobs build it.
 * `revision` is the default of the Revision parameter, for a job of its own for a release branch.
 */

import groovy.transform.Field
import hudson.model.Run

@Field final String GITHUB_APP_ID = 'github-app-xbmc'
@Field final List CHOICE_DEFAULTS = ['android-arm-docker', 'android-arm64-docker', 'IOS-ARM64', 'TVOS', 'OSX-64',
    'WIN-64', 'webos-docker']

def call(Map config = [:]) {
  boolean isChoice = config.choice as boolean
  List platforms = platformJobs.forMode(isChoice ? 'choice' : 'all')
  String defaultRevision = config.revision ?: 'master'

  List definitions = [
    choice(name: 'Configuration', choices: ['Default', 'Release', 'Debug'],
        description: 'Default is decided by the in tree build scripts (see tools/buildsteps/defaultenv).'),
    string(name: 'Revision', defaultValue: defaultRevision, description: 'Revision (Branch/Tag/Commit)'),
    string(name: 'GITHUB_REPO', defaultValue: 'xbmc',
        description: 'The repository/fork to build from (e.g. the name of the GitHub user).'),
    booleanParam(name: 'UPLOAD_RESULT', defaultValue: true,
        description: 'Whether the resulting builds should be uploaded to test-builds'),
    booleanParam(name: 'RUN_TESTS', defaultValue: true, description: ''),
    booleanParam(name: 'BUILD_BINARY_ADDONS', defaultValue: true,
        description: 'Whether binary addons should be built or not.'),
  ]
  if (isChoice) {
    for (Map p : platforms) {
      definitions.add(booleanParam(name: p.name, defaultValue: p.name in CHOICE_DEFAULTS, description: "Build ${p.name}"))
    }
  }
  properties([
    disableConcurrentBuilds(),
    buildDiscarder(logRotator(daysToKeepStr: isChoice ? '7' : '14', numToKeepStr: '20', artifactNumToKeepStr: '5')),
    parameters(definitions),
    pipelineTriggers(config.cron ? [cron(config.cron)] : []),
  ])

  // The first build has no parameters yet, so it takes the defaults
  Map current = currentParams(params, defaultRevision)
  String base = releaseBranch(current.GITHUB_REPO, current.Revision)
  String built = base == null ? current.Revision : (base ?: 'master')
  platforms = platforms.findAll { !it.onlyOn || it.onlyOn == built }
  if (isChoice) {
    platforms = ticked(platforms, params)
  }
  String cause = buildCause(currentBuild.rawBuild)

  Map results = [:]
  Map runs = [:]
  node('buildall') {
    ws("workspace/${env.JOB_BASE_NAME}") {
      String sha = checkoutRevision(current.GITHUB_REPO, current.Revision)
      currentBuild.displayName = "${current.GITHUB_REPO}-${current.Revision}-${sha.take(7)}-${env.BUILD_NUMBER}"

      Map branches = [:]
      for (Map p : platforms) {
        Map platform = p
        branches[platform.name] = {
          Map run = platformJobs.run(platform, jobParams(platform, current, cause), sha,
              platform.containsKey('retries') ? platform.retries as int : 1, "${current.GITHUB_REPO}/xbmc".toString())
          results[platform.name] = run.result
          platformJobs.markBranch(platform.name, run.result)
          runs[platform.name] = run.runId
        }
      }
      parallel branches
    }
  }

  for (Map t : addonTables(addonBadges(runs))) {
    echo t.log
    manager.createSummary(t.icon).appendText(t.html, false)
  }
  String result = platformJobs.combined(results.values())
  if (result != 'SUCCESS') {
    currentBuild.result = result
  }
  notifySlack(result)
}

String checkoutRevision(String repo, String revision) {
  checkout([$class: 'GitSCM',
    branches: [[name: revision]],
    userRemoteConfigs: [[url: "https://github.com/${repo}/xbmc", credentialsId: GITHUB_APP_ID]],
    extensions: [
      [$class: 'CloneOption', shallow: true, noTags: false, reference: "${env.WORKSPACE}/../kodi", timeout: 40,
       depth: 250, honorRefspec: true],
      [$class: 'CheckoutOption', timeout: 20],
    ]])
  return sh(returnStdout: true, script: 'git rev-parse HEAD').trim()
}

/** The Slack plugin's messages for the results the BuildMulti jobs notify on: failures only. */
void notifySlack(String result) {
  if (result != 'FAILURE') {
    return
  }
  String status = currentBuild.previousBuild?.result == 'FAILURE' ? 'Still Failing' : 'Failure'
  String duration = currentBuild.durationString.replace(' and counting', '')
  slackSend color: 'danger',
      message: "${env.JOB_NAME} - ${currentBuild.displayName} ${status} after ${duration} (<${env.BUILD_URL}|Open>)"
}

/** The job's own parameters, which MultiJob passes on to every platform job. */
@NonCPS
Map currentParams(Map params, String defaultRevision) {
  return [
    Configuration: params.Configuration ?: 'Default',
    Revision: params.Revision ?: defaultRevision,
    GITHUB_REPO: params.GITHUB_REPO ?: 'xbmc',
    UPLOAD_RESULT: (params.UPLOAD_RESULT != false).toString(),
    RUN_TESTS: (params.RUN_TESTS != false).toString(),
    BUILD_BINARY_ADDONS: (params.BUILD_BINARY_ADDONS != false).toString(),
  ]
}

/** The platforms ticked; a box the job doesn't have yet counts as its default. */
@NonCPS
List ticked(List platforms, Map params) {
  return platforms.findAll { p -> params[p.name] == null ? p.name in CHOICE_DEFAULTS : params[p.name] }
}

@NonCPS
Map jobParams(Map p, Map current, String cause) {
  Map params = new LinkedHashMap(current)
  params.UPSTREAM_BUILD_CAUSE = cause
  params.putAll(p.params)
  return params
}

/** EnvInject's BUILD_CAUSE, which MultiJob passes on as UPSTREAM_BUILD_CAUSE. */
@NonCPS
String buildCause(Run build) {
  return causeNames(build.causes.collect { it.getClass().name })
}

@NonCPS
String causeNames(List classNames) {
  Map names = [
    'hudson.triggers.TimerTrigger$TimerTriggerCause': 'TIMERTRIGGER',
    'hudson.model.Cause$UserIdCause': 'MANUALTRIGGER',
    'hudson.model.Cause$UserCause': 'MANUALTRIGGER',
    'hudson.model.Cause$UpstreamCause': 'UPSTREAMTRIGGER',
    'hudson.triggers.SCMTrigger$SCMTriggerCause': 'SCMTRIGGER',
    'hudson.model.Cause$RemoteCause': 'REMOTETRIGGER',
  ]
  return classNames.collect { names[it] ?: it.tokenize('.$').last().toUpperCase() }.unique().join(',')
}

/** The text of the badge summaries each platform's last run has, by add-on table column. */
@NonCPS
Map addonBadges(Map runs) {
  Map badges = [:]
  runs.each { column, runId ->
    Run run = runId ? Run.fromExternalizableId(runId) : null
    if (run != null) {
      badges[column] = summaryTexts(run.getAllActions())
    }
  }
  return badges
}

/** manager.createSummary adds groovy-postbuild's AppendTextBadgeSummaryAction, not the badge plugin's class. */
@NonCPS
List summaryTexts(List actions) {
  return actions.findAll { it.getClass().name.endsWith('BadgeSummaryAction') }*.text
}

/**
 * The BuildMulti jobs' binary add-on tables: the add-ons built on every platform, on some, and on
 * none, each with the platforms as columns.
 */
@NonCPS
List addonTables(Map badges) {
  Map addons = [:]
  badges.each { column, texts ->
    Map built = [:]
    texts.each { String text ->
      String type = text.contains('The following binary addons were built successfully') ? 'success' :
          text.contains('Build of binary addons failed.') ? 'failure' : null
      if (type) {
        built[type] = (text =~ /<b>([^\s<]+)/).collect { it[1] }
      }
    }
    if (built) {
      addons[column] = built
    }
  }
  addons = addons.sort(String.CASE_INSENSITIVE_ORDER)

  Map states = [success: [], mixed: [], failure: []]
  addons.values().collectMany { (it.failure ?: []) + (it.success ?: []) }.unique().sort().each { addon ->
    boolean failure = addons.values().any { it.failure?.contains(addon) }
    boolean success = addons.values().any { it.success?.contains(addon) }
    states[success && failure ? 'mixed' : success ? 'success' : 'failure'].add(addon)
  }

  List tables = []
  Map sections = [
    success: [icon: 'completed.gif', log: 'GROOVY: binary addons succeed on all platforms',
              title: 'binary addons build successfully on all platforms'],
    mixed: [icon: 'warning.gif', log: 'GROOVY: binary addons failed on some platforms',
            title: 'binary addons build successfully on some platforms'],
    failure: [icon: 'error.gif', log: 'GROOVY: binary addons failed on all platforms',
              title: 'binary addons failed on all platforms'],
  ]
  sections.each { state, s ->
    if (states[state]) {
      tables.add([icon: s.icon, log: s.log, html: "<h1>${s.title}</h1>\n".toString() + addonTable(addons, states[state])])
    }
  }
  return tables
}

@NonCPS
String addonTable(Map addons, List rows) {
  StringBuilder html = new StringBuilder()
  html.append('<table border="1" style="border-collapse: collapse;">\n')
  html.append(' <thead style="text-align: center;">\n')
  html.append('  <tr>\n')
  html.append('   <td></td>\n')
  addons.each { column, built -> html.append('   <td>' + column + '</td>\n') }
  html.append('  </tr>\n')
  html.append(' </thead>\n')
  html.append(' <tbody>\n')
  rows.each { addon ->
    html.append('  <tr>\n')
    html.append('   <td>' + addon + '</td>\n')
    addons.each { column, built ->
      String mark = built.success?.contains(addon) ? '&#9989;' : built.failure?.contains(addon) ? '&#10060;' : ''
      html.append('   <td style="text-align: center;">' + mark + '</td>\n')
    }
    html.append('  </tr>\n')
  }
  html.append(' </tbody>\n')
  html.append('</table>\n')
  return html.toString()
}
