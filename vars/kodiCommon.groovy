/*
 * The stage bodies the Kodi build pipelines (buildKodi and the per-family ones) share.
 */

/** Names the pull request to build, if a trigger passed one, and checks the revision out. */
void checkoutScm() {
  env.GITHUB_REPO = params.GITHUB_REPO.trim()
  if (env.ghprbPullId && env.ghprbPullId != 'null') {
    env.PULLID = env.ghprbPullId.trim()
  }
  platformCommon.checkoutRevision(env.GITHUB_REPO, env.Revision, env.PULLID ?: null)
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

/**
 * Sends the files `uploadFile` names to the mirrors and has them moved into `folder`/`subDir`. Three tries,
 * 30 seconds apart, and the build fails if the last one does.
 */
void upload(String uploadFile, String publishPattern, String folder, String subDir) {
  echo "uploading ${uploadFile}.*"
  echo "calling /usr/local/bin/jenkins-move-kodi.sh ${publishPattern} ${folder}/${subDir}"
  int attempt = 0
  retry(3) {
    if (attempt++ > 0) {
      sleep time: 30, unit: 'SECONDS'
    }
    sshPublisher(
      failOnError: true,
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
}

/**
 * Rejects the keys of `given` that `validParams` doesn't list, naming the closest valid one.
 */
void validateParams(String caller, Map given, List validParams) {
  // Named arguments are read by exact key with a per-key default, so a
  // misspelled key is indistinguishable from an omitted one and silently
  // falls back. Reject anything this step does not consume instead.
  def unusedParams = given.keySet().findAll { !validParams.contains(it) }
  if (unusedParams) {
    // Suggest a near-miss by edit distance, so a dropped/transposed letter
    // is caught too. Only suggest when one candidate is uniquely closest.
    def editDistance = { String a, String b ->
      if (a.isEmpty()) {
        return b.length()
      }
      def prev = (0..b.length()).toList()
      (1..a.length()).each { i ->
        def cur = [i]
        (1..b.length()).each { j ->
          cur[j] = [prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + (a[i - 1] == b[j - 1] ? 0 : 1)].min()
        }
        prev = cur
      }
      prev[b.length()]
    }
    def messages = unusedParams.collect { key ->
      // Stringify first: a non-String key (Integer, GString) would otherwise
      // throw out of the closure and lose the message this whole check exists
      // to produce. String.valueOf also tolerates a null key.
      def name = String.valueOf(key)
      // Compare case-insensitively so a lowercased key still gets the hint.
      def ranked = validParams.collect { [candidate: it, distance: editDistance.call(name.toLowerCase(), it.toLowerCase())] }
      def closest = ranked.min { it.distance }
      def unique = closest.distance <= 2 && ranked.count { it.distance == closest.distance } == 1
      // Suppress the hint when the key is already spelled correctly — a GString
      // that spells a valid key reads "'platform' (did you mean 'platform'?)".
      unique && closest.candidate != name ? "'${name}' (did you mean '${closest.candidate}'?)" : "'${name}'"
    }
    error "${caller}: unknown parameter ${messages.join(', ')}. Valid parameters: ${validParams.join(', ')}"
  }
}

/**
 * Sets BUILDTHREADS to the pipeline's `buildthreads` argument (at most 64), else to the node's own
 * BUILDTHREADS, else 64. Run it on the agent, where the node's environment is visible.
 */
void setBuildThreads(Map config) {
  env.BUILDTHREADS = config.containsKey('buildthreads') ? (config.buildthreads <= 64 ? config.buildthreads : 64) :
      (env.BUILDTHREADS ?: 64)
}

/**
 * Sets the environment every Kodi pipeline starts with. `config` is the pipeline's named arguments
 * (addons).
 */
void setEnvironment(Map config) {
  // The node has the workspace of the job already, and asking for that name again gives '<job>@2'.
  String suffix = platformCommon.workspaceSuffix(params.GITHUB_REPO ?: 'xbmc', params.Revision ?: 'master',
      env.ghprbGhRepository, env.ghprbTargetBranch)
  env.CUSTOM_WORKSPACE = suffix ? "workspace/${env.JOB_BASE_NAME}${suffix}" : ''
  env.TARBALLS_DIR = '$WORKSPACE/../xbmc-tarballs'
  env.CONFIGURATION = params.Configuration == 'Release' ? 'Release' : 'Debug'
  env.BUILD_CAUSE = env.BUILD_CAUSE ?: 'manual'
  env.UPSTREAM_BUILD_CAUSE = env.UPSTREAM_BUILD_CAUSE ?: 'none'
  env.ADDONS = config.addons ?: params.ADDONS
  env.BUILD_BINARY_ADDONS = params.BUILD_BINARY_ADDONS
  env.PULLID = ''
}

/** A parameter's value as a boolean: a calling job passes booleans as strings, and 'false' is true in Groovy. */
boolean isTrue(def value) {
  return value == true || value?.toString()?.toLowerCase() == 'true'
}

/** Whether the build is to be uploaded: UPLOAD_RESULT, which a calling job may pass as an environment variable. */
boolean uploadRequested() {
  return isTrue(env.UPLOAD_RESULT) || isTrue(params.UPLOAD_RESULT)
}

/** What every Kodi pipeline does after it: the add-on status, the warnings and the badge. */
void publishResults(def qualityGateThreshold) {
  if (isTrue(params.BUILD_BINARY_ADDONS)) {
    platformCommon.addonStatusBadge(env.WORKSPACE + '/cmake/addons/.success', env.WORKSPACE + '/cmake/addons/.failure')
  }
  recordIssues tools: [clang()], filters: [includeFile('xbmc/.*'), excludeFile('.*/tools/depends/.*')],
      qualityGates: [[threshold: qualityGateThreshold, type: 'TOTAL', criticality: 'FAILURE']]
  addEmbeddableBadgeConfiguration(id: '$BUILD_TAG')
}
