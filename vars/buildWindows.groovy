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
          mingwlibs: 'noclean', setup: 'project/Win32BuildSetup', uploadTo: 'windows/win64',
          packages: 'project/Win32BuildSetup/*Setup-*-x64.exe',
          transfers: [[files: '*Setup-*', nightly: '*Setup-*-x64.exe', test: '*Setup-*-x64.*']]],
  'win32': [label: 'win32', upload: true, binaryAddons: true, runTests: true, tests: 'kodi-build.x86', gatedDepends: true,
            mingwlibs: 'noclean', setup: 'project/Win32BuildSetup', uploadTo: 'windows/win32',
            packages: 'project/Win32BuildSetup/*Setup-*-x86.exe',
            transfers: [[files: '*Setup-*', nightly: '*Setup-*-x86.exe', test: '*Setup-*-x86.*']]],
  'arm64': [label: 'winarm64', upload: false, binaryAddons: false, runTests: false,
            discarder: [numToKeepStr: '10', artifactNumToKeepStr: '15'], setup: 'project/Win32BuildSetup',
            uploadTo: 'windows/winarm64', packages: 'project/Win32BuildSetup/*Setup-*-arm64.exe',
            transfers: [[files: '*Setup-*', nightly: '*Setup-*-arm64.exe', test: '*Setup-*-arm64.*']]],
  'x64-uwp': [label: 'winUWP', upload: true, binaryAddons: true, runTests: true, uwp: true, gatedDepends: true,
              mingwlibs: 'clean', setup: 'project/UWPBuildSetup', uploadTo: 'windows/uwp64', verbose: true,
              packages: 'project/UWPBuildSetup/*-x64.msix,project/UWPBuildSetup/*-x64.cer',
              transfers: [[files: '*-x64.msix', nightly: '*-x64.msix', test: '*-x64.msix'],
                          [files: '*-x64.appxsym', nightly: '*-x64.appxsym', test: '*-x64.appxsym'],
                          [files: '*-x64.appx', nightly: '*-x64.appx', test: '*-x64.appx', nightlyOk: true, testOk: true],
                          [files: '*-x64.cer', nightly: '*-x64.cer', test: '*-x64.cer', nightlyOk: true]]],
]

// The freestyle jobs' batch steps, with @DIR@ for %WORKSPACE%\tools\buildsteps\windows\<platform>
@Field final List RELEASE_BRANCHES = ['Nexus', 'Omega', 'Piers']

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
  // The first build has no parameters yet, so it takes the defaults
  String repo = params.GITHUB_REPO ?: 'xbmc'
  String revision = params.Revision ?: 'master'
  // A job that hasn't declared its parameters yet gets them as strings
  boolean upload = params.UPLOAD_RESULT == null ? p.upload : params.UPLOAD_RESULT.toString() == 'true'
  String pullId = env.ghprbPullId && env.ghprbPullId != 'null' ? env.ghprbPullId : null
  String suffix = workspaceSuffix(repo, revision, env.ghprbGhRepository, env.ghprbTargetBranch)
  // The node's default workspace is workspace/<job>; asking for it again gives <job>@2
  String workspace = suffix ? "workspace/${env.JOB_BASE_NAME}${suffix}" : ''
  String path = "%WORKSPACE%\\tools\\buildsteps\\windows\\${dir}"
  String agentLabel = upload ? "${p.label} && upload" : p.label
  Map discarder = p.discarder ?: [daysToKeepStr: '2', artifactNumToKeepStr: '15']
  String addons = p.uwp ? '*' : '^peripheral\\.joystick$'
  String addonsHelp = p.uwp ?
      'Addons to build. eg "pvr.iptvsimple inputstream.ffmpegdirect" to build those two addons only.' :
      'Which binary addons should be built.'

  // At most one build of each job per agent and two in all, as the freestyle jobs' throttle has
  String category = "windows/${dir}"
  addThrottleCategory(category, 1, 2)

  pipeline {
    agent none
    options {
      skipDefaultCheckout()
      buildDiscarder(logRotator(daysToKeepStr: discarder.daysToKeepStr, numToKeepStr: discarder.numToKeepStr,
          artifactNumToKeepStr: discarder.artifactNumToKeepStr))
    }
    parameters {
      choice(name: 'Configuration', choices: ['Default', 'Debug', 'Release'],
          description: 'Default is decided by the in tree build scripts (see tools/buildsteps/defaultenv).')
      string(name: 'Revision', defaultValue: 'master', trim: true, description: 'Revision (Branch/Tag/Commit)')
      string(name: 'GITHUB_REPO', defaultValue: 'xbmc',
          description: 'The repository/fork to build from. (e.g. the name of the github user).')
      booleanParam(name: 'UPLOAD_RESULT', defaultValue: p.upload,
          description: 'Whether the resulting builds should be uploaded to test-builds')
      booleanParam(name: 'RUN_TESTS', defaultValue: p.runTests,
          description: 'Turn this on if you want to build and run the xbmc unit tests based on gtest.')
      booleanParam(name: 'BUILD_BINARY_ADDONS', defaultValue: p.binaryAddons,
          description: 'Whether binary addons should be built or not.')
      string(name: 'ADDONS', defaultValue: addons, trim: true, description: addonsHelp)
    }
    stages {
      // The throttle is an option of a stage so that it is taken before the stage's agent is
      stage('Windows') {
        options {
          throttle([category])
        }
        agent {
          node {
            label agentLabel
            customWorkspace workspace
          }
        }
        stages {
          stage('Checkout') {
            steps {
              script {
                // The freestyle jobs' SCM checkout retry count of 4: five attempts
                Map scm = retry(5) { checkoutRevision(repo, revision, pullId) }
                currentBuild.displayName = "${repo}-${revision}-${scm.GIT_COMMIT.take(7)}-#${env.BUILD_NUMBER}"
              }
            }
          }
          stage('Build') {
            steps {
              script {
                String tmp = "${env.WORKSPACE}/project/BuildDependencies/scripts/tmp"
                withEnv(['MAXTHREADS=24', "TEMP=${tmp}", "TMP=${tmp}", "TMPDIR=${tmp}", "_MSPDBSRV_ENDPOINT_=${env.BUILD_TAG}",
                         'USE_LESSMSI=YES']) {
                  for (String step : buildSteps(p, fileExists("tools/buildsteps/windows/${dir}/make-depends.bat"))) {
                    bat step.replace('@DIR@', path)
                  }
                }
              }
            }
          }
        }
        post {
          always {
            script {
              publishResults(p, revision, upload)
            }
          }
        }
      }
    }
  }
}

/** The freestyle jobs' publishers: the tests, the packages, the addon badge and the upload. */
void publishResults(Map p, String revision, boolean upload) {
  boolean built = currentBuild.currentResult in ['SUCCESS', 'UNSTABLE']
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
  if (upload && currentBuild.currentResult in ['SUCCESS', 'UNSTABLE']) {
    uploadPackages(p, revision)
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
      [$class: 'CloneOption', shallow: false, noTags: false, reference: "${env.WORKSPACE}/../kodi", timeout: 60, depth: 0, honorRefspec: true],
      [$class: 'CheckoutOption', timeout: 20],
      [$class: 'PruneStaleBranch'],
    ]])
}

/** Uploads the build to the nightlies on a timer build, otherwise to the test builds. */
void uploadPackages(Map p, String revision) {
  boolean nightly = env.BUILD_CAUSE == 'TIMERTRIGGER' || env.UPSTREAM_BUILD_CAUSE == 'TIMERTRIGGER'
  List transfers = p.transfers.collect { Map t ->
    sshTransfer(sourceFiles: "${p.setup}/${t.files}", removePrefix: p.setup, remoteDirectory: 'upload', flatten: false,
        execTimeout: 120000, execCommand: moveCommand(t, p.uploadTo, revision, nightly))
  }
  // As the freestyle upload: three tries, 30 seconds apart, and a failed upload doesn't fail the build
  int attempt = 0
  try {
    retry(3) {
      if (attempt++ > 0) {
        sleep time: 30, unit: 'SECONDS'
      }
      sshPublisher(failOnError: true, publishers: [
        sshPublisherDesc(configName: 'Mirrors', verbose: p.verbose ?: false, transfers: transfers),
      ])
    }
  } catch (InterruptedException e) {
    throw e
  } catch (Exception e) {
    echo "Upload failed: ${e.message}"
  }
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
