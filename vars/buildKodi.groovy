def call(Map buildParams = [:]) {
    def validParams = [
        'platform', 'rendersystem', 'toolchain_path', 'ndk_version', 'sdk_path',
        'ndk_path', 'image', 'binary_addons', 'buildthreads', 'addons',
        'RUN_TESTS', 'qualityGateThreshold', 'FILTER_TESTS', 'cli_path'
    ]
    kodiCommon.validateParams('buildKodi', buildParams, validParams)
    if (buildParams.platform?.startsWith('Android_')) {
        return buildAndroid([arch: buildParams.platform - 'Android_'] +
            buildParams.subMap(['image', 'binary_addons', 'buildthreads', 'addons', 'qualityGateThreshold', 'ndk_version',
                                'sdk_path', 'ndk_path']))
    }
    if (buildParams.platform == 'Linux_webos') {
        return buildWebos(buildParams.subMap(['image', 'binary_addons', 'buildthreads', 'addons', 'qualityGateThreshold',
                                              'toolchain_path', 'cli_path']))
    }
    if (buildParams.platform == 'Wasm_wasm32') {
        return buildWasm(buildParams.subMap(['image', 'binary_addons', 'buildthreads', 'addons', 'qualityGateThreshold']))
    }

    // Platforms
    def platformsValid = [
        'Linux_arm': 'arm-linux-gnueabihf',
        'Linux_arm64': 'aarch64-linux-gnu',
        'Linux_x86_64': 'x86_64-linux-gnu',
        'Ubuntu-ppa': 'linux-native',
    ]

    // make sure Jenkins job name starts with the platform name, e.g. Android, Linux
    def defaultPlatformChoices = platformsValid.keySet().findAll{ p -> p.toLowerCase() =~ env.JOB_BASE_NAME.toLowerCase().split('-')[0] }.asList()
    def platformChoices = buildParams.containsKey('platform') && platformsValid.containsKey(buildParams.platform) ? buildParams.platform : defaultPlatformChoices
    def platform = buildParams.containsKey('platform') && platformsValid.containsKey(buildParams.platform) ? buildParams.platform : params.PLATFORM

    // Linux
    def renderSystemsValid = ['gles', 'gl']
    def renderSystemChoices = buildParams.containsKey('rendersystem') && renderSystemsValid.contains(buildParams.rendersystem) ? buildParams.rendersystem :
        platform =~ /Linux/ ? renderSystemsValid : 'ignored'
    def toolChain = buildParams.containsKey('toolchain_path') ? buildParams.toolchain_path : '/usr'

    // Docker vars
    def defaultImage = 'kodi/jenkins/linux-arm:latest'
    def buildImage = buildParams.containsKey('image') ? buildParams.image : defaultImage
    def renderSystem = buildParams.containsKey('rendersystem') && renderSystemsValid.contains(buildParams.rendersystem) ? buildParams.rendersystem : params.RENDERSYSTEM
    def ccacheDir = '.ccache' + platform

    def uploadArtifact = (env.UPLOAD_RESULT == true || env.UPLOAD_RESULT == 'true' || env.UPLOAD_RESULT == 'True') ? true : params.UPLOAD_RESULT
    def uploadFolder = env.BUILD_CAUSE == 'TIMERTRIGGER' || env.UPSTREAM_BUILD_CAUSE == 'TIMERTRIGGER' ? 'nightlies' : 'test-builds'

    def defaultAddons = buildParams.containsKey('binary_addons') ? buildParams.binary_addons : 'peripheral.joystick'

    // Build Job vars
    env.BUILDTHREADS = buildParams.containsKey('buildthreads') && buildParams.buildthreads <= 64 ? buildParams.buildthreads : 64
    // One workspace per release branch, as the freestyle jobs have, so a build for one
    // branch does not replace the depends build of another.
    def targetBranch = env.ghprbTargetBranch ?: params.Revision
    def branchSuffix = kodiCommon.branchSuffix(targetBranch)
    def platformSuffix = platform =~ /Linux/ ? platform.toLowerCase() + renderSystem : ''
    env.WORKSPACESUFFIX = platformSuffix + branchSuffix
    env.TARBALLS_DIR = '$WORKSPACE/../xbmc-tarballs'
    env.CONFIGURATION = params.Configuration == 'Release' ? 'Release' : 'Debug'
    env.BUILD_CAUSE = env.BUILD_CAUSE ?: 'manual'
    env.UPSTREAM_BUILD_CAUSE = env.UPSTREAM_BUILD_CAUSE ?: 'none'
    env.ADDONS = buildParams.containsKey('addons') ? buildParams.addons : params.ADDONS
    env.BUILD_BINARY_ADDONS = params.BUILD_BINARY_ADDONS
    env.RUN_TESTS = buildParams.containsKey('RUN_TESTS') ? buildParams.RUN_TESTS : params.RUN_TESTS
    def qualityGateThreshold = buildParams.containsKey('qualityGateThreshold') ? buildParams.qualityGateThreshold : 1

    // Testing execution
    def testablePlatforms = [
        'Linux_x86_64'
    ]
    boolean allowTests = testablePlatforms.contains(platform) ? true : false
    env.FILTER_TESTS = buildParams.containsKey('FILTER_TESTS') ? '--gtest_filter=' + buildParams.FILTER_TESTS : ''

    // Globals
    def verifyHash = ''
    def os = ''
    def uploadFileName = ''
    def publishPattern = ''
    def canUpload = true
    def uploadSubDir = ''
    env.BUILD_HOST = ''
    env.PULLID = ''
    env.PULLREFSPEC = ''
    env.CONFIGEXTRA = ''
    env.filename = ''
    env.uploadFile = ''


    pipeline {
        options {
            skipDefaultCheckout true
            disableConcurrentBuilds()
            buildDiscarder(logRotator(daysToKeepStr: '7', numToKeepStr: '35', artifactNumToKeepStr: '20'))
        }

        parameters {
            choice(name: 'Configuration', choices: ['Default', 'Debug', 'Release'], description: 'build type')
            string(name: 'Revision', defaultValue: 'master', description: 'master')
            string(name: 'GITHUB_REPO', defaultValue: 'xbmc', description: 'The repository/fork to build from. (e.x. the name of the github user).')
            choice(name: 'PLATFORM', choices: platformChoices, description: 'Platform to build for')
            choice(name: 'RENDERSYSTEM', choices: renderSystemChoices, description: 'Linux only: Render system to build for')
            booleanParam(name: 'BUILD_BINARY_ADDONS', defaultValue: true, description: 'Whether binary addons should be built during or not.')
            string(name: 'ADDONS', defaultValue: defaultAddons, description: 'Which binary addons should be built.')
            booleanParam(name: 'RUN_TESTS', defaultValue: false, description: 'Turn this on if you want to build and run the xbmc unit tests based on  gtest.')
            booleanParam(name: 'UPLOAD_RESULT', defaultValue: false, description: 'Whether the resulting builds should be uploaded to test-builds')
            string(name: 'PR', defaultValue: null, description: 'Pull Request to build. Overrides Revision, empty for normal build')
        }

        agent {
            docker {
                image buildImage
                label 'docker-android || docker-linux'
                args '--init ' +
                    '--userns=keep-id ' +
                    '-v /home/jenkins/jenkins-root/workspace/' + ccacheDir + ':/home/jenkins/.ccache:rw ' +
                    '-v /home/jenkins/jenkins-root/workspace/xbmc-tarballs:/home/jenkins/jenkins-root/workspace/xbmc-tarballs:rw '
                customWorkspace "workspace/${JOB_BASE_NAME}${WORKSPACESUFFIX}"
            }
        }

        stages {
            stage('Checkout Scm') {
                steps {
                    script {
                        kodiCommon.checkoutScm()
                    }
                }
            }

            stage('Environment setup') {
                steps {
                    script {
                        env.BUILD_HOST = platformsValid[platform]
                        switch (platform) {
                            case 'Linux_x86_64':
                                os = 'linux'
                                env.CONFIGEXTRA = "--with-toolchain=${toolChain} --with-rendersystem=${renderSystem}"
                                verifyHash = "_${CONFIGURATION}_${renderSystem}"
                                canUpload = false
                                break
                            case 'Linux_arm':
                                os = 'linux'
                                env.CONFIGEXTRA = "--with-toolchain=${toolChain} --with-rendersystem=${renderSystem}"
                                verifyHash = "_${CONFIGURATION}_${renderSystem}"
                                canUpload = false
                                break
                            case 'Linux_arm64':
                                os = 'linux'
                                env.BUILD_HOST = 'aarch64-linux-gnu'
                                env.CONFIGEXTRA = "--with-toolchain=${toolChain} --with-rendersystem=${renderSystem}"
                                verifyHash = "_${CONFIGURATION}_${renderSystem}"
                                canUpload = false
                                break
                        }
                    }
                }
            }

            stage('Check depends') {
                steps {
                    script {
                        kodiCommon.checkDepends(verifyHash)
                    }
                }
            }

            stage('Build depends') {
                when { equals expected: 'yes', actual: env.BUILD_DEPENDS  }
                steps {
                    script {
                        kodiCommon.buildDepends(verifyHash)
                    }
                }
            }

            stage('Build binary addons') {
                when { equals expected: true, actual: params.BUILD_BINARY_ADDONS }
                steps {
                    script {
                        kodiCommon.buildBinaryAddons()
                    }
                }
            }

            stage('Build kodi') {
                steps {
                    script {
                        kodiCommon.compileKodi()
                    }
                }
            }

            stage('Run tests') {
                when {
                  equals expected: 'true', actual: env.RUN_TESTS
                  expression { return allowTests }
                }
                steps {
                    sh '''
                      cd $WORKSPACE/build
                      make -j$BUILDTHREADS VERBOSE=1 kodi-test
                      if [ "$Configuration" != "Coverage" ]; then
                        cd $WORKSPACE;build/kodi-test --gtest_output=xml:gtestresults.xml $FILTER_TESTS
                      else
                        cd $WORKSPACE/build;GTEST_OUTPUT="xml:$WORKSPACE/gtestresults.xml" make coverage
                      fi
                    '''
                }
            }

            stage('Upload') {
                when {
                    allOf {
                        equals expected: true, actual: uploadArtifact
                        equals expected: true, actual: canUpload
                    }
                }
                steps {
                    script {
                        kodiCommon.upload(env.uploadFile, publishPattern, uploadFolder, uploadSubDir)
                    }
                }
            }
        }
        post {
            always {
                script {
                    if(env.BUILD_BINARY_ADDONS == 'true') {
                      addonStatusBadge(env.WORKSPACE + '/cmake/addons/.success', env.WORKSPACE + '/cmake/addons/.failure')
                    }
                }
                recordIssues filters: [includeFile('xbmc/.*'), excludeFile('tools/depends/.*')], qualityGates: [[threshold: qualityGateThreshold, type: 'TOTAL', unstable: false]], tools: [clang()]
                addEmbeddableBadgeConfiguration(id: '$BUILD_TAG')
            }
        }
    }
}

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

@NonCPS
def isNdk21(defenv) {
    try {
        def ndk_matcher = defenv =~ /DEFAULT_NDK_VERSION="(\S\S)\S"/
        def default_ndk = ndk_matcher[0][1]
        println "default_ndk: ${default_ndk}"
        if (env.NDK_VERSION != "" && default_ndk == '21') {
            println 'Detected NDK 21 branch'
            return true
        }
    }
    catch (error) {
        println "Error reading default NDK from tools/buildsteps/defaultenv: ${error}"
    }
    return false
}
