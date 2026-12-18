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
    def uploadArtifact = kodiCommon.uploadRequested()
    String uploadFolder = platformCommon.isNightly() ? 'nightlies' : 'test-builds'

    kodiCommon.setEnvironment(config)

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
            node {
                label 'docker-android || docker-linux'
                customWorkspace "workspace/${JOB_BASE_NAME}${WORKSPACESUFFIX}"
            }
        }

        stages {
            stage('Container') {
                agent {
                    docker {
                        image buildImage
                        args '--init ' +
                            '--userns=keep-id ' +
                            '-v /home/jenkins/jenkins-root/workspace/.ccacheWasm_wasm32:/home/jenkins/.ccache:rw ' +
                            '-v /home/jenkins/jenkins-root/workspace/xbmc-tarballs:/home/jenkins/jenkins-root/workspace/xbmc-tarballs:rw '
                        reuseNode true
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
                        when { expression { return kodiCommon.isTrue(params.BUILD_BINARY_ADDONS) } }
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
            }
        }
        post {
            always {
                script {
                    kodiCommon.publishResults(qualityGateThreshold)
                }
            }
        }
    }
}
