/*
 * Builds Kodi for the web (emscripten) in the wasm docker image. `buildKodi(platform: 'Wasm_wasm32')`
 * calls it too. Options: image, binary_addons, buildthreads, addons and qualityGateThreshold, as
 * buildKodi has them.
 */

def call(Map config = [:]) {
    kodiCommon.validateParams('buildWasm', config,
        ['image', 'binary_addons', 'buildthreads', 'addons', 'qualityGateThreshold'])

    String buildImage = config.image ?: 'localhost/kodi/jenkins/wasm:latest'
    String defaultAddons = config.binary_addons ?: 'peripheral.joystick'
    def qualityGateThreshold = config.containsKey('qualityGateThreshold') ? config.qualityGateThreshold : 1
    def uploadArtifact = (env.UPLOAD_RESULT == true || env.UPLOAD_RESULT == 'true' || env.UPLOAD_RESULT == 'True') ? true : params.UPLOAD_RESULT
    String uploadFolder = platformCommon.isNightly() ? 'nightlies' : 'test-builds'

    env.BUILDTHREADS = config.containsKey('buildthreads') && config.buildthreads <= 64 ? config.buildthreads : 64
    // A workspace of its own: without a suffix the container gets '<job>@2', and emscripten reads the '@'
    // in its preload paths as a separator.
    env.WORKSPACESUFFIX = 'wasm_wasm32' + kodiCommon.branchSuffix(env.ghprbTargetBranch ?: params.Revision)
    env.TARBALLS_DIR = '$WORKSPACE/../xbmc-tarballs'
    env.CONFIGURATION = params.Configuration == 'Release' ? 'Release' : 'Debug'
    env.BUILD_CAUSE = env.BUILD_CAUSE ?: 'manual'
    env.UPSTREAM_BUILD_CAUSE = env.UPSTREAM_BUILD_CAUSE ?: 'none'
    env.ADDONS = config.addons ?: params.ADDONS
    env.BUILD_BINARY_ADDONS = params.BUILD_BINARY_ADDONS
    env.PULLID = ''
    env.PULLREFSPEC = ''

    String verifyHash = ''
    String uploadSubDir = ''
    String publishPattern = ''

    pipeline {
        options {
            skipDefaultCheckout()
            disableConcurrentBuilds()
            buildDiscarder(logRotator(daysToKeepStr: '7', numToKeepStr: '35', artifactNumToKeepStr: '20'))
        }

        parameters {
            choice(name: 'Configuration', choices: ['Default', 'Debug', 'Release'], description: 'build type')
            string(name: 'Revision', defaultValue: 'master', description: 'master')
            string(name: 'GITHUB_REPO', defaultValue: 'xbmc', description: 'The repository/fork to build from. (e.x. the name of the github user).')
            booleanParam(name: 'BUILD_BINARY_ADDONS', defaultValue: true, description: 'Whether binary addons should be built during or not.')
            string(name: 'ADDONS', defaultValue: defaultAddons, description: 'Which binary addons should be built.')
            booleanParam(name: 'UPLOAD_RESULT', defaultValue: false, description: 'Whether the resulting builds should be uploaded to test-builds')
            string(name: 'PR', defaultValue: null, description: 'Pull Request to build. Overrides Revision, empty for normal build')
        }

        agent {
            docker {
                image buildImage
                label 'docker-android || docker-linux'
                args '--init ' +
                    '--userns=keep-id ' +
                    '-v /home/jenkins/jenkins-root/workspace/.ccacheWasm_wasm32:/home/jenkins/.ccache:rw ' +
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
                        env.BUILD_HOST = 'wasm32-unknown-emscripten'
                        env.CONFIGURATION = params.Configuration == 'Default' ? 'Release' : params.Configuration
                        env.Configuration = env.CONFIGURATION
                        env.CONFIGEXTRA = '--with-platform=wasm --with-toolchain=${EMSDK}'
                        env.filename = 'wasm_packaging/**'
                        uploadSubDir = uploadFolder == 'nightlies' ? "wasm/${env.Revision}" : 'wasm'
                        String emccVersion = sh(returnStdout: true, script: '$EMSDK/upstream/emscripten/emcc -dumpversion').trim()
                        verifyHash = "_${env.CONFIGURATION}_${emccVersion}"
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
                when { expression { return env.BUILD_DEPENDS == 'yes' } }
                steps {
                    script {
                        kodiCommon.buildDepends(verifyHash)
                    }
                }
            }

            stage('Build binary addons') {
                when { expression { return params.BUILD_BINARY_ADDONS } }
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

            stage('Package wasm') {
                steps {
                    script {
                        sh '''
                            cd $WORKSPACE/build
                            make -j$BUILDTHREADS package
                        '''
                        String buildRev = sh(returnStdout: true, script: 'git show -s --abbrev=8  --pretty=format:"%cs_%h"').replace('-', '').replace('_', '-')
                        String tag = env.PULLID ? 'PR' + env.PULLID : env.Revision
                        String buildTag = "${buildRev}-${tag}".replace('/', '')
                        archiveArtifacts artifacts: env.filename.split(',').collect { "build/${it}" }.join(','), followSymlinks: false
                        env.uploadFile = "kodi-${buildTag}-wasm"
                        sh "tar -C build --transform 's,^wasm_packaging,${env.uploadFile},' -czf ${env.uploadFile}.tar.gz wasm_packaging"
                        publishPattern = "${env.uploadFile}.tar.gz"
                    }
                }
            }

            stage('Upload') {
                when { expression { return uploadArtifact } }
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
                    if (params.BUILD_BINARY_ADDONS) {
                        buildKodi.addonStatusBadge(env.WORKSPACE + '/cmake/addons/.success', env.WORKSPACE + '/cmake/addons/.failure')
                    }
                }
                recordIssues filters: [includeFile('xbmc/.*'), excludeFile('tools/depends/.*')], qualityGates: [[threshold: qualityGateThreshold, type: 'TOTAL', unstable: false]], tools: [clang()]
                addEmbeddableBadgeConfiguration(id: '$BUILD_TAG')
            }
        }
    }
}
