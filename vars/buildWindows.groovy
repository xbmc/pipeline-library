/*
 * Builds Kodi on the Windows agents the way the freestyle WIN-64, WIN-32, WIN-ARM64 and WIN-UWP-64
 * jobs do: the in-tree tools/buildsteps/windows/<platform> scripts with the jobs' parameters,
 * agents, workspace, environment, build name, tests and upload. `platform` is the buildsteps folder.
 * The installer or UWP package is always archived, as buildKodi archives its own.
 * The pinned commit a BuildMulti job passes reaches the checkout through the git plugin's
 * RevisionParameterAction.
 */

import groovy.transform.Field

/*
 * `upload` and `binaryAddons` are UPLOAD_RESULT's and BUILD_BINARY_ADDONS's defaults. `gatedDepends`
 * runs the dependency steps only when there is no make-depends.bat. `tests` is the folder run-tests.bat
 * writes its results to; UWP has no test step.
 * Each upload transfer publishes the files in `setup` that match `nightly` on a timer build, otherwise `test`,
 * and fails the build if none matches `nightly`, unless `nightlyOk` or `testOk` is set. `packages` are archived.
 */
@Field final Map PLATFORMS = [
  'x64': [label: 'win64', upload: true, binaryAddons: true, runTests: true, tests: 'kodi-build.x64',
          mingwlibs: 'noclean', setup: 'project/Win32BuildSetup', uploadTo: 'windows/win64',
          packages: 'project/Win32BuildSetup/*Setup-*-x64.exe',
          transfers: [[nightly: '*Setup-*-x64.exe', test: '*Setup-*-x64.*']]],
  'win32': [label: 'win32', upload: true, binaryAddons: true, runTests: true, tests: 'kodi-build.x86', gatedDepends: true,
            mingwlibs: 'noclean', setup: 'project/Win32BuildSetup', uploadTo: 'windows/win32',
            packages: 'project/Win32BuildSetup/*Setup-*-x86.exe',
            transfers: [[nightly: '*Setup-*-x86.exe', test: '*Setup-*-x86.*']]],
  'arm64': [label: 'winarm64', upload: false, binaryAddons: false, runTests: false,
            setup: 'project/Win32BuildSetup', uploadTo: 'windows/winarm64', packages: 'project/Win32BuildSetup/*Setup-*-arm64.exe',
            transfers: [[nightly: '*Setup-*-arm64.exe', test: '*Setup-*-arm64.*']]],
  'x64-uwp': [label: 'winUWP', upload: true, binaryAddons: true, runTests: true, uwp: true, gatedDepends: true,
              mingwlibs: 'clean', setup: 'project/UWPBuildSetup', uploadTo: 'windows/uwp64',
              packages: 'project/UWPBuildSetup/*-x64.msix,project/UWPBuildSetup/*-x64.cer',
              transfers: [[nightly: '*-x64.msix', test: '*-x64.msix'],
                          [nightly: '*-x64.appxsym', test: '*-x64.appxsym'],
                          [nightly: '*-x64.appx', test: '*-x64.appx', nightlyOk: true, testOk: true],
                          [nightly: '*-x64.cer', test: '*-x64.cer', nightlyOk: true]]],
]

// The freestyle jobs' batch steps, with @DIR@ for %WORKSPACE%\tools\buildsteps\windows\<platform>

@Field final String PREPARE = 'echo "TEMP: %TEMP%"\n@DIR@\\prepare-env.bat'
@Field final String MAKE_DEPENDS = '@DIR@\\make-depends.bat'
@Field final List DEPENDS = ['@DIR@\\download-dependencies.bat', '@DIR@\\download-msys2.bat sh']
@Field final Map MINGWLIBS = [
  'noclean': 'if "%BUILD_BRANCH%" == "Omega" (\n@DIR@\\make-mingwlibs.bat noprompt noclean sh\n)',
  'clean': 'if "%BUILD_BRANCH%" == "Omega" (\n@DIR@\\make-mingwlibs.bat noprompt clean sh\n)\n',
]
@Field final String ADDONS_STEP = '@DIR@\\make-addons.bat "%ADDONS%"'
@Field final String UWP_ADDONS_STEP = '''IF "%ADDONS%" == "*" (
  @DIR@\\make-addons.bat
) ELSE (
  @DIR@\\make-addons.bat "%ADDONS%"
)'''
@Field final String BUILD_SETUP = '''set ghprbPullTitle=
set ghprbPullDescription=
set ghprbPullLongDescription=
set ghprbCommentBody=
set ghprbActualCommitDescription=
set ghprbPullLink=
@DIR@\\BuildSetup.bat nobinaryaddons noclean noprompt sh'''
@Field final String TESTS_STEP = '@DIR@\\run-tests.bat'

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
  String suffix = platformCommon.workspaceSuffix(repo, revision, env.ghprbGhRepository, env.ghprbTargetBranch)
  // The node's default workspace is workspace/<job>; asking for it again gives <job>@2
  String workspace = suffix ? "workspace/${env.JOB_BASE_NAME}${suffix}" : ''
  String addons = p.uwp ? '*' : '^peripheral\\.joystick$'
  String addonsHelp = p.uwp ?
      'Addons to build. eg "pvr.iptvsimple inputstream.ffmpegdirect" to build those two addons only.' :
      'Which binary addons should be built.'

  pipeline {
    agent {
      node {
        label p.label
        customWorkspace workspace
      }
    }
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
      booleanParam(name: 'BUILD_BINARY_ADDONS', defaultValue: p.binaryAddons,
          description: 'Whether binary addons should be built or not.')
      string(name: 'ADDONS', defaultValue: addons, trim: true, description: addonsHelp)
      booleanParam(name: 'RUN_TESTS', defaultValue: p.runTests,
          description: 'Turn this on if you want to build and run the xbmc unit tests based on gtest.')
      booleanParam(name: 'UPLOAD_RESULT', defaultValue: p.upload,
          description: 'Whether the resulting builds should be uploaded to test-builds')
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
          script {
            runStage(p, dir, [PREPARE])
          }
        }
      }
      stage('Depends') {
        steps {
          script {
            runStage(p, dir, dependsSteps(p, fileExists("tools/buildsteps/windows/${dir}/make-depends.bat")))
          }
        }
      }
      stage('Binary addons') {
        when { expression { return params.BUILD_BINARY_ADDONS?.toString() == 'true' } }
        steps {
          script {
            runStage(p, dir, [p.uwp ? UWP_ADDONS_STEP : ADDONS_STEP])
          }
        }
      }
      stage('Build') {
        steps {
          script {
            runStage(p, dir, [BUILD_SETUP])
          }
        }
      }
      stage('Tests') {
        when { expression { return p.tests && params.RUN_TESTS?.toString() == 'true' } }
        steps {
          script {
            runStage(p, dir, [TESTS_STEP])
          }
        }
        post {
          always {
            script {
              platformCommon.publishTests("${p.tests}/gtestresults.xml")
            }
          }
        }
      }
      stage('Upload') {
        // As the freestyle jobs' upload, skipped once the build or its tests have failed
        when { expression { return upload && currentBuild.currentResult in ['SUCCESS', 'UNSTABLE'] } }
        steps {
          script {
            uploadPackages(p, revision)
          }
        }
      }
    }
    post {
      always {
        script {
          publishResults(p)
        }
      }
    }
  }
}

/** The freestyle jobs' publishers: the packages and the addon badge. */
void publishResults(Map p) {
  boolean built = currentBuild.currentResult in ['SUCCESS', 'UNSTABLE']
  // A missing package fails a build that hasn't already failed
  archiveArtifacts artifacts: p.packages, allowEmptyArchive: !built
  platformCommon.addonStatusBadge("${env.WORKSPACE}/cmake/addons/.success", "${env.WORKSPACE}/cmake/addons/.failure")
  // No quality gate, so warnings are recorded without failing the build. Blaming
  // every file with a warning takes minutes on UWP.
  if (built) {
    recordIssues tools: [msBuild()], skipBlames: true, filters: [includeFile('xbmc/.*'), excludeFile('.*/tools/depends/.*')]
  }
}

/** Runs batch steps with the temporary folders and limits the freestyle jobs set. */
void runStage(Map p, String dir, List steps) {
  String path = "%WORKSPACE%\\tools\\buildsteps\\windows\\${dir}"
  String tmp = "${env.WORKSPACE}/project/BuildDependencies/scripts/tmp"
  withEnv(['MAXTHREADS=24', "TEMP=${tmp}", "TMP=${tmp}", "TMPDIR=${tmp}", "_MSPDBSRV_ENDPOINT_=${env.BUILD_TAG}",
           'USE_LESSMSI=YES']) {
    for (String step : steps) {
      bat step.replace('@DIR@', path)
    }
  }
}

/** The dependency steps of the platform's freestyle job, with or without a make-depends.bat. */
@NonCPS
List dependsSteps(Map p, boolean makeDepends) {
  List list = []
  if (makeDepends) {
    list.add(MAKE_DEPENDS)
  }
  if (!(p.gatedDepends && makeDepends)) {
    list.addAll(DEPENDS)
    if (p.mingwlibs) {
      list.add(MINGWLIBS[p.mingwlibs])
    }
  }
  return list
}

/**
 * Renames the files to carry the day of the build instead of the commit's, and the build number before
 * the architecture, as the other platforms' packages do. A rebuild of a commit so doesn't have the name
 * of the one already published.
 */
List addBuildNumber(List files) {
  return files.collect { String file ->
    String renamed = file.replaceFirst(/-\d{8}-/, "-${env.BUILD_TIMESTAMP}-")
        .replaceFirst(/-(x86|x64|arm64)(\.\w+)$/, "-${env.BUILD_NUMBER}-\$1\$2")
    bat "ren \"${file.replace('/', '\\')}\" \"${renamed.tokenize('/').last()}\""
    return renamed
  }
}

/** Uploads the build to the nightlies on a timer build, otherwise to the test builds. */
void uploadPackages(Map p, String revision) {
  boolean nightly = platformCommon.isNightly()
  List files = []
  for (Map t : p.transfers) {
    String pattern = "${p.setup}/${nightly ? t.nightly : t.test}"
    List found = platformCommon.matchingFiles([pattern])
    // A test pattern can match the .pdb alone, so look for the file the nightlies take
    String required = "${p.setup}/${t.nightly}"
    if (!(nightly ? t.nightlyOk : t.testOk) && !platformCommon.matchingFiles([required])) {
      error "buildWindows: no file matches ${required}"
    }
    files.addAll(addBuildNumber(found))
  }
  if (files) {
    platformCommon.upload(files.join(','), files.collect { it.tokenize('/').last() }.join(','),
        platformCommon.uploadDestination(p.uploadTo, revision), true)
  }
}
