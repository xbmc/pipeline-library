/*
 * The stage bodies the Kodi build pipelines (buildKodi and the per-family ones) share.
 */

/** Names the pull request to build, if any, and checks the revision out. */
void checkoutScm() {
  env.GITHUB_REPO = params.GITHUB_REPO.trim()

  if (env.ghprbPullId && env.ghprbPullId != 'null') {
    env.PULLID = env.ghprbPullId.trim()
    echo "setting PULLID to ghprbPullId: ${env.PULLID}"
  } else if (params.PR) {
    env.PULLID = params.PR.trim()
    echo "setting PULLID to params.PR: ${env.PULLID}"
  }
  if (env.PULLID) {
    env.Revision = "refs/remotes/${env.GITHUB_REPO}/pr/${env.PULLID}/merge"
    echo "Building Pull Request: ${env.PULLID}, overriding Revision: ${env.Revision}"
    env.PULLREFSPEC = "+refs/pull/${env.PULLID}/*:refs/remotes/origin/pr/${env.PULLID}/* +refs/pull/${env.PULLID}/*:refs/remotes/${env.GITHUB_REPO}/pr/${env.PULLID}/*"
  }
  echo "Building host: ${env.BUILD_HOST}  config: ${env.CONFIGURATION} revision: ${env.Revision} repo: ${env.GITHUB_REPO}"
  checkout(
    [$class: 'GitSCM', branches: [[name: "${env.Revision}"]],
    browser: [$class: 'GithubWeb', repoUrl: "https://github.com/${env.GITHUB_REPO}/xbmc/"],
      extensions: [[$class: 'CloneOption', noTags: false, reference: '$WORKSPACE/../kodi', shallow: false, timeout: 120],
      [$class: 'CheckoutOption', timeout: 120], [$class: 'PruneStaleBranch']],
      userRemoteConfigs: [[credentialsId: 'github-app-xbmc',
        refspec: "+refs/heads/*:refs/remotes/origin/* +refs/heads/*:refs/remotes/${env.GITHUB_REPO}/* ${env.PULLREFSPEC}",
        url: "https://github.com/${env.GITHUB_REPO}/xbmc.git"]]
    ])
}

/** Sets BUILD_DEPENDS to 'no' if the depends of the last successful build match `verifyHash` and the tree's. */
void checkDepends(String verifyHash) {
  String hashStr = 'none'
  String hashFromTag = 'invalid'
  try {
    String rev = sh(returnStdout: true, script: "git rev-list HEAD --max-count=1 ${env.WORKSPACE}/tools/depends")
    hashStr = rev.trim() + verifyHash
    hashFromTag = readFile(file: "${env.WORKSPACE}/tools/depends/.last_success_revision")
    println 'hashFromTag: ' + hashFromTag
  } catch (error) {
    println 'Error verifying depends hash'
  }

  env.BUILD_DEPENDS = hashFromTag == hashStr ? 'no' : 'yes'
  println 'BUILD_DEPENDS: ' + env.BUILD_DEPENDS
}

/** Builds the depends and records `verifyHash` for the next build. */
void buildDepends(String verifyHash) {
  env.DEBUG_SWITCH = env.CONFIGURATION == 'Release' ? '--disable-debug' : '--enable-debug'
  sh 'bash -c "\
    cd $WORKSPACE/tools/depends \
    && git clean -f -xfd . \
    && ./bootstrap \
    && ./configure \
      --with-tarballs=$TARBALLS_DIR \
      --host=$BUILD_HOST \
      --prefix=$WORKSPACE/tools/depends/xbmc-depends \
      $CONFIGEXTRA \
      $DEBUG_SWITCH \
    && make -j$BUILDTHREADS \
  "'

  String rev = sh(returnStdout: true, script: "git rev-list HEAD --max-count=1 ${env.WORKSPACE}/tools/depends")
  writeFile file: "${env.WORKSPACE}/tools/depends/.last_success_revision", text: "${rev.trim() + verifyHash}"
}

void buildBinaryAddons() {
  env.FAILED_BUILD_FILENAME = '.last_failed_revision'
  sh 'bash -c "\
    echo \\"building binary addons: $ADDONS\\" \
    && cd $WORKSPACE/tools/depends/target/binary-addons \
    && make -j$BUILDTHREADS ADDONS=\\"$ADDONS\\" V=1 VERBOSE=1 \
  "'
}

void compileKodi() {
  sh '''
    cd $WORKSPACE
    rm -rf $WORKSPACE/build
    make -C $WORKSPACE/tools/depends/target/cmakebuildsys
    cd build
    make -j$BUILDTHREADS VERBOSE=1
  '''
}

/** Sends the files `uploadFile` names to the mirrors and has them moved into `folder`/`subDir`. */
void upload(String uploadFile, String publishPattern, String folder, String subDir) {
  echo "uploading ${uploadFile}.*"
  echo "calling /usr/local/bin/jenkins-move-kodi.sh ${publishPattern} ${folder}/${subDir}"
  sshPublisher(
    publishers: [
      sshPublisherDesc(
        configName: 'mirrors-upload',
        transfers: [
          sshTransfer(
            sourceFiles: "${uploadFile}*"
          )
        ]
      ),
      sshPublisherDesc(
        configName: 'jenkins-move-kodi',
        transfers: [
          sshTransfer(
            execCommand: "/usr/local/bin/jenkins-move-kodi.sh ${publishPattern} ${folder}/${subDir}"
          )
        ]
      )
    ]
  )
}
