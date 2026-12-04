/*
 * Builds Kodi on the Windows agents the way the freestyle WIN-64, WIN-32, WIN-ARM64 and WIN-UWP-64
 * jobs do: the in-tree tools/buildsteps/windows/<platform> scripts with the jobs' parameters,
 * agents, workspace, environment, build name, tests and upload. `platform` is the buildsteps folder.
 * The installer or UWP package is always archived, as buildKodi archives its own.
 * The pinned commit a BuildMulti job passes reaches the checkout through the git plugin's
 * RevisionParameterAction.
 */

import groovy.transform.Field
import hudson.plugins.throttleconcurrents.ThrottleJobProperty

/*
 * `upload` and `binaryAddons` are UPLOAD_RESULT's and BUILD_BINARY_ADDONS's defaults. `gatedDepends`
 * runs the dependency steps only when there is no make-depends.bat. `tests` is the folder run-tests.bat
 * writes its results to; UWP has no test step but publishes a gtestresults.xml if one turns up.
 * Each upload transfer sends `files` from `setup` and moves them on the mirror with `nightly` or
 * `test`, ignoring a failed move where `nightlyOk` or `testOk` is set. `packages` are archived.
 */
@Field final Map PLATFORMS = [
  'x64': [label: 'win64', upload: true, binaryAddons: true, runTests: true, tests: 'kodi-build.x64',
          mingwlibs: 'noclean', releases: ['Nexus', 'Omega', 'Piers'], cloneTimeout: 60, setup: 'project/Win32BuildSetup',
          uploadTo: 'windows/win64', packages: 'project/Win32BuildSetup/*Setup-*-x64.exe',
          transfers: [[files: '*Setup-*', nightly: '*Setup-*-x64.exe', test: '*Setup-*-x64.*']]],
  'win32': [label: 'win32', upload: true, binaryAddons: true, runTests: true, tests: 'kodi-build.x86', trimAddons: true,
            gatedDepends: true, mingwlibs: 'noclean', releases: ['Nexus', 'Omega', 'Piers'], cloneTimeout: 40,
            setup: 'project/Win32BuildSetup', uploadTo: 'windows/win32',
            packages: 'project/Win32BuildSetup/*Setup-*-x86.exe',
            transfers: [[files: '*Setup-*', nightly: '*Setup-*-x86.exe', test: '*Setup-*-x86.*']]],
  'arm64': [label: 'winarm64', upload: false, binaryAddons: false, runTests: false, releases: ['Piers'], cloneTimeout: 60,
            discarder: [numToKeepStr: '10', artifactNumToKeepStr: '15'], setup: 'project/Win32BuildSetup',
            uploadTo: 'windows/winarm64', packages: 'project/Win32BuildSetup/*Setup-*-arm64.exe',
            transfers: [[files: '*Setup-*', nightly: '*Setup-*-arm64.exe', test: '*Setup-*-arm64.*']]],
  'x64-uwp': [label: 'winUWP', upload: true, binaryAddons: true, runTests: true, uwp: true, gatedDepends: true,
              mingwlibs: 'clean', releases: ['Nexus', 'Omega', 'Piers'], nightlyWorkspace: true, cloneTimeout: 60,
              setup: 'project/UWPBuildSetup', uploadTo: 'windows/uwp64', verbose: true,
              packages: 'project/UWPBuildSetup/*-x64.msix,project/UWPBuildSetup/*-x64.cer',
              transfers: [[files: '*-x64.msix', nightly: '*-x64.msix', test: '*-x64.msix'],
                          [files: '*-x64.appxsym', nightly: '*-x64.appxsym', test: '*-x64.appxsym'],
                          [files: '*-x64.appx', nightly: '*-x64.appx', test: '*-x64.appx', nightlyOk: true, testOk: true],
                          [files: '*-x64.cer', nightly: '*-x64.cer', test: '*-x64.cer', nightlyOk: true]]],
]

// The freestyle jobs' batch steps, with @DIR@ for %WORKSPACE%\tools\buildsteps\windows\<platform>
@Field final String PREPARE = 'echo "TEMP: %TEMP%"\n@DIR@\\prepare-env.bat'
@Field final String MAKE_DEPENDS = '@DIR@\\make-depends.bat'
@Field final List DEPENDS = ['@DIR@\\download-dependencies.bat', '@DIR@\\download-msys2.bat sh']
@Field final Map MINGWLIBS = [
  'noclean': 'if "%BUILD_BRANCH%" == "Omega" (\n@DIR@\\make-mingwlibs.bat noprompt noclean sh\n)',
  'clean': 'if "%BUILD_BRANCH%" == "Omega" (\n@DIR@\\make-mingwlibs.bat noprompt clean sh\n)\n',
]
@Field final String ADDONS_STEP = 'IF "%BUILD_BINARY_ADDONS%" == "true" (\n  @DIR@\\make-addons.bat "%ADDONS%"\n)'
@Field final String UWP_ADDONS_STEP = '''IF "%BUILD_BINARY_ADDONS%" == "true" (
  IF "%ADDONS%" == "*" (
    @DIR@\\make-addons.bat
  ) ELSE (
    @DIR@\\make-addons.bat "%ADDONS%"
  )
)'''
@Field final String BUILD_SETUP = '''set ghprbPullTitle=
set ghprbPullDescription=
set ghprbPullLongDescription=
set ghprbCommentBody=
set ghprbActualCommitDescription=
set ghprbPullLink=
@DIR@\\BuildSetup.bat nobinaryaddons noclean noprompt sh'''
@Field final String TESTS_STEP = 'IF "%RUN_TESTS%" == "true" (\n  @DIR@\\run-tests.bat\n)'

def call(Map config) {
  String dir = config.platform
  Map p = PLATFORMS[dir]
  if (p == null) {
    error "buildWindows: unknown platform '${dir}'. Valid platforms: ${PLATFORMS.keySet().join(', ')}"
  }
  List definitions = [
    choice(name: 'Configuration', choices: ['Default', 'Release', 'Debug'],
        description: 'Default is decided by the in tree build scripts (see tools/buildsteps/defaultenv).'),
    string(name: 'Revision', defaultValue: 'master', trim: false, description: 'Revision (Branch/Tag/Commit)'),
    booleanParam(name: 'UPLOAD_RESULT', defaultValue: p.upload,
        description: 'Whether the resulting builds should be uploaded to test-builds'),
    string(name: 'GITHUB_REPO', defaultValue: 'xbmc', trim: false,
        description: 'The repository/fork to build from. (e.g. the name of the github user).'),
  ]
  if (p.runTests) {
    definitions.add(booleanParam(name: 'RUN_TESTS', defaultValue: true,
        description: 'Turn this on if you want to build and run the xbmc unit tests based on gtest.'))
  }
  definitions.add(booleanParam(name: 'BUILD_BINARY_ADDONS', defaultValue: p.binaryAddons))
  if (p.uwp) {
    definitions.add(string(name: 'ADDONS', defaultValue: '*', trim: false,
        description: 'Addons to build. eg "pvr.iptvsimple inputstream.ffmpegdirect" to build those two addons only.'))
  } else {
    definitions.add(string(name: 'ADDONS', defaultValue: '^peripheral\\.joystick$', trim: p.trimAddons ?: false,
        description: 'Which binary addons should be built.'))
  }
  properties([
    buildDiscarder(logRotator(p.discarder ?: [daysToKeepStr: '2', artifactNumToKeepStr: '15'])),
    parameters(definitions),
  ])

  // The first build has no parameters yet, so it takes the defaults
  String repo = params.GITHUB_REPO ?: 'xbmc'
  String revision = params.Revision ?: 'master'
  // A job that hasn't declared its parameters yet gets them as strings
  boolean upload = params.UPLOAD_RESULT == null ? p.upload : params.UPLOAD_RESULT.toString() == 'true'
  String pullId = env.ghprbPullId && env.ghprbPullId != 'null' ? env.ghprbPullId : null
  String suffix = workspaceSuffix(p, repo, revision, env.ghprbGhRepository, env.ghprbTargetBranch, pullId)
  String path = "%WORKSPACE%\\tools\\buildsteps\\windows\\${dir}"

  // At most one build of each job per agent and two in all, as the freestyle jobs' throttle has
  String category = "windows/${dir}"
  addThrottleCategory(category, 1, 2)
  throttle([category]) {
    node(upload ? "${p.label} && upload" : p.label) {
      ws("workspace/${env.JOB_BASE_NAME}${suffix}") {
        boolean built = false
        try {
          // The freestyle jobs' SCM checkout retry count of 4 is five attempts; UWP has none
          Map scm = retry(p.uwp ? 1 : 5) { checkoutRevision(p, repo, revision, pullId) }
          currentBuild.displayName = "${repo}-${revision}-${scm.GIT_COMMIT.take(7)}-#${env.BUILD_NUMBER}"
          String tmp = "${env.WORKSPACE}/project/BuildDependencies/scripts/tmp"
          withEnv(['MAXTHREADS=24', "TEMP=${tmp}", "TMP=${tmp}", "TMPDIR=${tmp}", "_MSPDBSRV_ENDPOINT_=${env.BUILD_TAG}",
                   'USE_LESSMSI=YES']) {
            for (String step : buildSteps(p, fileExists("tools/buildsteps/windows/${dir}/make-depends.bat"))) {
              bat step.replace('@DIR@', path)
            }
          }
          built = true
        } finally {
          if (p.tests && fileExists("${p.tests}/gtestresults.xml")) {
            archiveArtifacts artifacts: "${p.tests}/gtestresults.xml"
            xunit thresholdMode: 1, thresholds: [failed(failureThreshold: '0', failureNewThreshold: '0')],
                tools: [GoogleTest(pattern: "**/${p.tests}/gtestresults.xml", skipNoTestFiles: false, failIfNotNew: true,
                    deleteOutputFiles: true, stopProcessingIfError: true)]
          }
          if (p.uwp && fileExists('gtestresults.xml')) {
            junit testResults: 'gtestresults.xml', checksName: 'Tests'
            archiveArtifacts artifacts: 'gtestresults.xml', allowEmptyArchive: true
          }
          // A missing package fails a build that hasn't already failed
          archiveArtifacts artifacts: p.packages, allowEmptyArchive: !built
          buildKodi.addonStatusBadge("${env.WORKSPACE}/cmake/addons/.success", "${env.WORKSPACE}/cmake/addons/.failure")
          // As the freestyle jobs' upload, skipped once the build or its tests have failed
          if (built && upload && currentBuild.currentResult in ['SUCCESS', 'UNSTABLE']) {
            uploadPackages(p, revision)
          }
        }
      }
    }
  }
}

/** The batch steps the platform's freestyle job runs, with or without a make-depends.bat. */
@NonCPS
List buildSteps(Map p, boolean makeDepends) {
  List list = [PREPARE]
  if (makeDepends) {
    list.add(MAKE_DEPENDS)
  }
  if (!(p.gatedDepends && makeDepends)) {
    list.addAll(DEPENDS)
    if (p.mingwlibs) {
      list.add(MINGWLIBS[p.mingwlibs])
    }
  }
  list.add(p.uwp ? UWP_ADDONS_STEP : ADDONS_STEP)
  list.add(BUILD_SETUP)
  if (p.tests) {
    list.add(TESTS_STEP)
  }
  return list
}

Map checkoutRevision(Map p, String repo, String revision, String pullId) {
  String refspec = "+refs/heads/*:refs/remotes/origin/* +refs/heads/*:refs/remotes/${repo}/*"
  if (pullId) {
    refspec += " +refs/pull/${pullId}/*:refs/remotes/origin/pr/${pullId}/* +refs/pull/${pullId}/*:refs/remotes/${repo}/pr/${pullId}/*"
  }
  List extensions = [
    [$class: 'CloneOption', shallow: false, noTags: false, reference: '', timeout: p.cloneTimeout, depth: 0,
     honorRefspec: p.uwp ?: false],
    [$class: 'CheckoutOption', timeout: 20],
  ]
  if (!p.uwp) {
    extensions.add([$class: 'PruneStaleBranch'])
  }
  return checkout([$class: 'GitSCM',
    branches: [[name: revision]],
    browser: [$class: 'GithubWeb', repoUrl: "https://github.com/${repo}/xbmc/"],
    userRemoteConfigs: [[url: "https://github.com/${repo}/xbmc.git", credentialsId: 'github-app-xbmc', refspec: refspec]],
    extensions: extensions])
}

/** Uploads the build to the nightlies on a timer build, otherwise to the test builds. */
void uploadPackages(Map p, String revision) {
  boolean nightly = env.BUILD_CAUSE == 'TIMERTRIGGER' || env.UPSTREAM_BUILD_CAUSE == 'TIMERTRIGGER'
  List transfers = p.transfers.collect { Map t ->
    sshTransfer(sourceFiles: "${p.setup}/${t.files}", removePrefix: p.setup, remoteDirectory: 'upload', flatten: false,
        execTimeout: 120000, execCommand: moveCommand(t, p.uploadTo, revision, nightly))
  }
  sshPublisher(failOnError: false, publishers: [
    sshPublisherDesc(configName: 'Mirrors', verbose: p.verbose ?: false, retry: [retries: 3, retryDelay: 30000],
        transfers: transfers),
  ])
}

@NonCPS
String moveCommand(Map t, String folder, String revision, boolean nightly) {
  if (!nightly) {
    return "mv upload/${t.test} /var/www/downloads/test-builds/${folder}/${t.testOk ? ' || /bin/true' : ''}".toString()
  }
  String target = "/var/www/downloads/nightlies/${folder}/${revision}"
  return """if [ -f "${target}" ]; then rm -f "${target}"; fi
mkdir -p "${target}"
mv upload/${t.nightly} "${target}/\"${t.nightlyOk ? ' || /bin/true' : ''}""".toString()
}

/**
 * A workspace of its own for each of the platform's release branches of xbmc's own repository, or a
 * PR to one. UWP also keeps the builds that aren't PRs apart.
 */
@NonCPS
String workspaceSuffix(Map p, String repo, String revision, String ghRepository, String targetBranch, String pullId) {
  if (repo == 'xbmc' && revision in p.releases) {
    return '_' + revision
  }
  if (ghRepository == 'xbmc/xbmc' && targetBranch in p.releases) {
    return '_' + targetBranch
  }
  return p.nightlyWorkspace && !pullId ? '_nightly' : ''
}

@NonCPS
void addThrottleCategory(String name, int perNode, int total) {
  ThrottleJobProperty.DescriptorImpl descriptor = ThrottleJobProperty.fetchDescriptor()
  if (descriptor.getCategories().every { it.getCategoryName() != name }) {
    descriptor.getCategories().add(new ThrottleJobProperty.ThrottleCategory(name, perNode, total, null))
    descriptor.save()
  }
}
