/*
 * Builds Kodi on the macOS agents the way the freestyle OSX-64, OSX-ARM64, IOS-ARM64 and TVOS jobs
 * do: the in-tree tools/buildsteps/<platform> scripts with the jobs' parameters, workspace, build
 * name, upload and warnings gate, and for the Macs their signing setup and tests. `platform` is the
 * buildsteps folder. The packages are always archived, as buildKodi archives its own. The pinned
 * commit a BuildMulti job passes reaches the checkout through the git plugin's
 * RevisionParameterAction.
 */

import groovy.transform.Field
import hudson.plugins.throttleconcurrents.ThrottleJobProperty

/*
 * `mac` platforms run STEPS with the signing credentials and have tests; the others run their single
 * `step`. `packages` are archived and uploaded, and `moved` is how the upload's command names them
 * on the mirror. `upload` is UPLOAD_RESULT's default.
 */
@Field final Map PLATFORMS = [
  'osx64': [label: 'osx-x86_64', mac: true, arch: 'x86_64', upload: true, qualityGate: 4,
            packages: 'tools/darwin/packaging/*osx/*x86_64.dmg', moved: '*x86_64.dmg', uploadTo: 'osx/x86_64',
            sdks: ['Default', '26.0', '15.0', '14.2', '13.1']],
  'osx-arm64': [label: 'osx-arm64', mac: true, arch: 'arm64', upload: true, qualityGate: 5,
                packages: 'tools/darwin/packaging/*osx/*arm64.dmg', moved: '*arm64.dmg', uploadTo: 'osx/arm64',
                sdks: ['Default', '26.0', '15.0', '14.2', '13.1']],
  'ios': [label: 'ios-aarch64', upload: true, qualityGate: 11,
          packages: 'tools/darwin/packaging/*ios/*-ios64.deb,tools/darwin/packaging/*ios/*-ios64.ipa',
          moved: '*-ios64.{deb,ipa}', uploadTo: 'darwin/ios-arm64', symbols: 'tools/darwin/packaging/*ios/*_symbols.txz',
          sdks: ['Default', '26.2', '18.0', '17.4', '17.2', '16.2', '14.4'],
          step: '''. $WORKSPACE/tools/buildsteps/ios/prepare-depends && \\
. $WORKSPACE/tools/buildsteps/ios/configure-depends && \\
. $WORKSPACE/tools/buildsteps/ios/make-depends && \\
. $WORKSPACE/tools/buildsteps/ios/prepare-xbmc && \\
. $WORKSPACE/tools/buildsteps/ios/configure-xbmc && \\
. $WORKSPACE/tools/buildsteps/ios/make-xbmc && \\
. $WORKSPACE/tools/buildsteps/ios/package'''],
  'tvos': [label: 'tvos-aarch64', upload: false,
           packages: 'tools/darwin/packaging/tvos/*tvos*.deb', moved: '*tvos*.deb', uploadTo: 'darwin/tvos',
           sdks: ['Default', '26.2', '18.0', '17.4', '17.2', '16.1', '14.3'],
           step: '''. $WORKSPACE/tools/buildsteps/tvos/prepare-depends && \\
. $WORKSPACE/tools/buildsteps/tvos/configure-depends && \\
. $WORKSPACE/tools/buildsteps/tvos/make-depends && \\
. $WORKSPACE/tools/buildsteps/tvos/prepare-xbmc && \\
([ ! -f $WORKSPACE/tools/buildsteps/tvos/configure-xbmc ] || . $WORKSPACE/tools/buildsteps/tvos/configure-xbmc) && \\
. $WORKSPACE/tools/buildsteps/tvos/make-xbmc && \\
. $WORKSPACE/tools/buildsteps/tvos/package'''],
]
@Field final List MAC_XCODES = ['Default', 'Xcode_26.0.1.app', 'Xcode_16.0.app', 'Xcode_15.2.app', 'Xcode_14.2.app']
@Field final List EMBEDDED_XCODES = ['Default', 'Xcode-26.3.0.app', 'Xcode_16.0.app', 'Xcode_15.3.app', 'Xcode_15.2.app',
    'Xcode_14.2.app', 'Xcode12.4.app']
@Field final List RELEASE_BRANCHES = ['Nexus', 'Omega', 'Piers']

// The Mac jobs' shell steps, with @DIR@ for the buildsteps folder and @ARCH@ for the dmg's architecture
@Field final List STEPS = [
  '. $WORKSPACE/tools/buildsteps/@DIR@/prepare-depends',
  '. $WORKSPACE/tools/buildsteps/@DIR@/configure-depends',
  '. $WORKSPACE/tools/buildsteps/@DIR@/make-depends',
  '''#will evaluate ${BUILD_BINARY_ADDONS} internally
. $WORKSPACE/tools/buildsteps/@DIR@/prepare-xbmc''',
  '''loadEnvScript="$WORKSPACE/tools/buildsteps/@DIR@/load-env"
if [ -f "$loadEnvScript" ]; then
  set +e
  set +x # disable echo'ing commands for security
  . "$loadEnvScript" # need to set DEVELOPER_DIR

  # Jobs sharing the credential can run at once on one builder, so each gets its own keychain.
  # It is addressed by its full path: the agent's session can't create a keychain by bare name.
  : "${JOB_BASE_NAME:?JOB_BASE_NAME not set; refusing to share a keychain}"
  export KEYCHAIN_CODESIGN_NAME="${KEYCHAIN_CODESIGN_NAME}-${JOB_BASE_NAME}"
  KEYCHAIN_PATH="$HOME/Library/Keychains/$KEYCHAIN_CODESIGN_NAME-db"
  security create-keychain -p "$KEYCHAIN_CODESIGN_PASSWORD" "$KEYCHAIN_PATH"

  security unlock-keychain -p "$KEYCHAIN_CODESIGN_PASSWORD" "$KEYCHAIN_PATH"
  security set-keychain-settings -u -t 7200 "$KEYCHAIN_PATH"

  # import signing certificate into keychain and allow codesign tool to use it
  security import "$DEV_CERT_PATH" -f pkcs12 -P "$DEV_CERT_PASSWORD" -T $(which codesign) -k "$KEYCHAIN_PATH"
  security set-key-partition-list -S apple-tool:,apple: -s -k "$KEYCHAIN_CODESIGN_PASSWORD" "$KEYCHAIN_PATH" >/dev/null

  # fetch SHA-1 of the p12 cert. Sample output for awk processing:
  # SHA1 Fingerprint=00:11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00:11:22:33
  macosMajorVersion=$(sw_vers --productVersion | awk -F . '{print $1}')
  if (( macosMajorVersion >= 26 )) ; then
    opensslFlags="-legacy"
  fi
  signingIdentitySHA=$(openssl pkcs12 -in "$DEV_CERT_PATH" -nodes -passin "pass:$DEV_CERT_PASSWORD" $opensslFlags 2>/dev/null \\
    | openssl x509 -noout -fingerprint -sha1 \\
    | awk -F = '{ gsub(/:/, "", $2); print $2 }')

  # make sure that the cert was imported
  if ! security find-identity -v -p codesigning "$KEYCHAIN_PATH" | fgrep -q "$signingIdentitySHA"; then
    echo "warning: signing identity not found!"
  fi

  # prepare variables for the script
  export CODE_SIGN_IDENTITY="$signingIdentitySHA"
  export NOTARYTOOL_KEYCHAIN_PATH="$KEYCHAIN_PATH"
  export NOTARYTOOL_KEYCHAIN_PROFILE='notarytool'

  # add dev account credentials to keychain to be used by notarytool
  xcrun notarytool store-credentials \\
    --issuer '69a6de97-a91c-47e3-e053-5b8c7c11a4d1' \\
    --key-id '8PJBRMFK8R' \\
    --key "$NOTARYTOOL_PRIVATE_KEY" \\
    --keychain "$NOTARYTOOL_KEYCHAIN_PATH" \\
    "$NOTARYTOOL_KEYCHAIN_PROFILE"

  set -x
  set -e
fi

if [ "${RUN_TESTS}" == "true" ]
then
  export CONFIG_EXTRA=" --enable-gtest"
fi
. $WORKSPACE/tools/buildsteps/@DIR@/configure-xbmc''',
  '. $WORKSPACE/tools/buildsteps/@DIR@/make-xbmc',
  '''if ! /bin/sh -xe -c '. $WORKSPACE/tools/buildsteps/@DIR@/package'
then
  set -- $WORKSPACE/build/tools/darwin/packaging/osx/*.dmg
  if [ "${UPLOAD_RESULT}" = "true" ] || [ ! -f "$1" ]
  then
    exit 1
  fi
  echo "Packaging failed; this build is not uploaded, so the dmg it made is kept"
  XBMC_PLATFORM_DIR=@DIR@
  . $WORKSPACE/tools/buildsteps/defaultenv
  # The name tools/buildsteps/@DIR@/package gives the dmg
  UPLOAD_FILENAME=kodi-$(getBuildRevDateStr)-@ARCH@.dmg
  mv "$1" $WORKSPACE/tools/darwin/packaging/osx/$UPLOAD_FILENAME
fi''',
  '''if [ "${RUN_TESTS}" == "true" ]
then
. $WORKSPACE/tools/buildsteps/@DIR@/run-tests
fi''',
]

def call(Map config) {
  String dir = config.platform
  Map p = PLATFORMS[dir]
  if (p == null) {
    error "buildDarwin: unknown platform '${dir}'. Valid platforms: ${PLATFORMS.keySet().join(', ')}"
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
  String addons = p.mac ? '^peripheral\\.joystick$' : 'all'
  List xcodes = p.mac ? MAC_XCODES : EMBEDDED_XCODES

  // One build of each job per agent, as the freestyle jobs' throttle has
  String category = "darwin/${dir}"
  addThrottleCategory(category)

  pipeline {
    agent none
    options {
      skipDefaultCheckout()
      buildDiscarder(logRotator(daysToKeepStr: '2', artifactNumToKeepStr: '50'))
      ansiColor('xterm')
    }
    parameters {
      choice(name: 'Configuration', choices: ['Default', 'Debug', 'Release'],
          description: 'Default is decided by the in tree build scripts (see tools/buildsteps/defaultenv).')
      string(name: 'Revision', defaultValue: 'master', trim: true, description: 'Revision (Branch/Tag/Commit)')
      string(name: 'GITHUB_REPO', defaultValue: 'xbmc',
          description: 'The repository/fork to build from. (e.g. the name of the github user).')
      choice(name: 'SDK_VERSION', choices: p.sdks,
          description: 'Default is decided by the in tree build scripts (see tools/buildsteps/defaultenv). SDK has to be installed on the node')
      booleanParam(name: 'UPLOAD_RESULT', defaultValue: p.upload,
          description: 'Whether the resulting builds should be uploaded to test-builds')
      booleanParam(name: 'RUN_TESTS', defaultValue: p.mac ?: false,
          description: 'Turn this on if you want to build and run the xbmc unit tests based on gtest.')
      booleanParam(name: 'BUILD_BINARY_ADDONS', defaultValue: true, description: 'Whether binary addons should be built or not.')
      string(name: 'ADDONS', defaultValue: addons, trim: true, description: 'Which binary addons should be built.')
      choice(name: 'XCODE_APP', choices: xcodes,
          description: 'Whether to use a specific xcode for building. Default comes from defaultenv (source tree).')
    }
    stages {
      // The throttle is an option of a stage so that it is taken before the stage's agent is
      stage('macOS') {
        options {
          throttle([category])
        }
        agent {
          node {
            label p.label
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
                env.GIT_COMMIT = scm.GIT_COMMIT
              }
            }
          }
          stage('Build') {
            steps {
              script {
                if (p.mac) {
                  withCredentials([
                    certificate(credentialsId: 'macos-dev-cert', keystoreVariable: 'DEV_CERT_PATH',
                        passwordVariable: 'DEV_CERT_PASSWORD'),
                    usernamePassword(credentialsId: 'macOS-keychain-codesigning', usernameVariable: 'KEYCHAIN_CODESIGN_NAME',
                        passwordVariable: 'KEYCHAIN_CODESIGN_PASSWORD'),
                    file(credentialsId: 'macos-notarytool-key', variable: 'NOTARYTOOL_PRIVATE_KEY'),
                  ]) {
                    // The package step keeps a dmg that failed to package only if it isn't uploaded
                    withEnv(["UPLOAD_RESULT=${upload}"]) {
                      for (String step : STEPS) {
                        sh step.replace('@DIR@', dir).replace('@ARCH@', p.arch)
                      }
                    }
                  }
                } else {
                  sh p.step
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

/** The freestyle jobs' publishers: the tests, the packages, the addon badge, the upload and the warnings. */
void publishResults(Map p, String revision, boolean upload) {
  boolean built = currentBuild.currentResult in ['SUCCESS', 'UNSTABLE']
  if (fileExists('gtestresults.xml')) {
    junit testResults: 'gtestresults.xml', checksName: 'Tests'
    archiveArtifacts artifacts: 'gtestresults.xml', allowEmptyArchive: true
  }
  // A missing package fails a build that hasn't already failed
  archiveArtifacts artifacts: p.packages, allowEmptyArchive: !built
  if (p.symbols) {
    archiveArtifacts artifacts: p.symbols, allowEmptyArchive: true, followSymlinks: false
  }
  buildKodi.addonStatusBadge("${env.WORKSPACE}/cmake/addons/.success", "${env.WORKSPACE}/cmake/addons/.failure")
  // The freestyle jobs' upload and warnings recorder skip failed builds
  if (built) {
    if (upload) {
      uploadPackages(p.packages, p.moved, p.uploadTo, revision)
    }
    recordWarnings(p)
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

void recordWarnings(Map p) {
  List filters = p.mac ? [includeFile('xbmc/.*')] : [excludeCategory('-Wshorten-64-to-32'), includeFile('xbmc/.*')]
  if (p.qualityGate) {
    recordIssues tools: [clang()], filters: filters,
        qualityGates: [[threshold: p.qualityGate, type: 'TOTAL', criticality: 'FAILURE']]
  } else {
    recordIssues tools: [clang()], filters: filters
  }
}

/** Uploads the packages to the nightlies on a timer build, otherwise to the test builds. */
void uploadPackages(String packages, String moved, String folder, String revision) {
  String command
  if (env.BUILD_CAUSE == 'TIMERTRIGGER' || env.UPSTREAM_BUILD_CAUSE == 'TIMERTRIGGER') {
    String nightly = "/var/www/downloads/nightlies/${folder}/${revision}"
    command = """if [ -f "${nightly}" ]; then rm -f "${nightly}"; fi
mkdir -p "${nightly}"
mv upload/${moved} "${nightly}/\""""
  } else {
    command = "mv upload/${moved} /var/www/downloads/test-builds/${folder}/"
  }
  // As the freestyle upload: three tries, 30 seconds apart, and a failed upload doesn't fail the build
  int attempt = 0
  try {
    retry(3) {
      if (attempt++ > 0) {
        sleep time: 30, unit: 'SECONDS'
      }
      sshPublisher(failOnError: true, publishers: [
        sshPublisherDesc(configName: 'Mirrors', verbose: false, transfers: [
          sshTransfer(sourceFiles: packages, remoteDirectory: 'upload', flatten: true, execTimeout: 120000,
              execCommand: command),
        ]),
      ])
    }
  } catch (InterruptedException e) {
    throw e
  } catch (Exception e) {
    echo "Upload failed: ${e.message}"
  }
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
void addThrottleCategory(String name) {
  ThrottleJobProperty.DescriptorImpl descriptor = ThrottleJobProperty.fetchDescriptor()
  if (descriptor.getCategories().every { it.getCategoryName() != name }) {
    descriptor.getCategories().add(new ThrottleJobProperty.ThrottleCategory(name, 1, 0, null))
    descriptor.save()
  }
}
