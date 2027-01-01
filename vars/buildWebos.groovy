/*
 * Builds the Kodi webOS package in the webOS docker image. `buildKodi(platform: 'Linux_webos')` calls
 * it too. Options: image, binary_addons, buildthreads, addons, qualityGateThreshold, toolchain_path
 * and cli_path, as buildKodi has them.
 */

def call(Map config = [:]) {
    kodiCommon.validateParams('buildWebos', config,
        ['image', 'binary_addons', 'buildthreads', 'addons', 'qualityGateThreshold', 'toolchain_path', 'cli_path'])

    String buildImage = config.image ?: 'localhost/kodi/jenkins/webos-arm:1.4'
    String defaultAddons = config.binary_addons ?: 'peripheral.joystick'
    def qualityGateThreshold = config.containsKey('qualityGateThreshold') ? config.qualityGateThreshold : 1
    def uploadArtifact = kodiCommon.uploadRequested()
    String uploadFolder = platformCommon.isNightly() ? 'nightlies' : 'test-builds'

    kodiCommon.setWorkspace()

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
            string(name: 'Revision', defaultValue: 'master', trim: true, description: 'Revision (Branch/Tag/Commit)')
            string(name: 'GITHUB_REPO', defaultValue: 'xbmc', description: 'The repository/fork to build from. (e.g. the name of the github user).')
            booleanParam(name: 'BUILD_BINARY_ADDONS', defaultValue: true, description: 'Whether binary addons should be built or not.')
            string(name: 'ADDONS', defaultValue: defaultAddons, trim: true, description: 'Which binary addons should be built.')
            booleanParam(name: 'UPLOAD_RESULT', defaultValue: false, description: 'Whether the resulting builds should be uploaded to test-builds')
        }

        agent {
            node {
                label 'docker-android || docker-linux'
                customWorkspace "${CUSTOM_WORKSPACE}"
            }
        }

        stages {
            stage('Container') {
                agent {
                    docker {
                        image buildImage
                        args '--init ' +
                            '--userns=keep-id ' +
                            '-v /home/jenkins/jenkins-root/workspace/.ccacheLinux_webos:/home/jenkins/.ccache:rw ' +
                            '-v /home/jenkins/jenkins-root/workspace/xbmc-tarballs:/home/jenkins/jenkins-root/workspace/xbmc-tarballs:rw '
                        reuseNode true
                    }
                }
                stages {
                    stage('Checkout') {
                        steps {
                            script {
                                kodiCommon.checkoutScm()
                            }
                        }
                    }

                    stage('Prepare') {
                        steps {
                            script {
                                kodiCommon.prepare(config)
                                env.BUILD_HOST = 'arm-webos-linux-gnueabi'
                                env.CONFIGURATION = params.Configuration == 'Default' ? 'Release' : params.Configuration
                                String toolchain = config.containsKey('toolchain_path') ? config.toolchain_path : '/usr'
                                if (toolchain == '/usr') {
                                    toolchain = '/home/jenkins/webos-tools/arm-webos-linux-gnueabi_sdk-buildroot'
                                }
                                env.CLITOOL = config.containsKey('cli_path') ? config.cli_path : '/home/jenkins/webos-tools/CLI/bin'
                                env.CONFIGEXTRA = "--with-toolchain=${toolchain}"
                                env.filename = 'org.xbmc.kodi_*_arm.ipk'
                                uploadSubDir = uploadFolder == 'nightlies' ? "webos/${env.Revision}" : 'webos'
                                verifyHash = "_${env.CONFIGURATION}_"
                                kodiCommon.checkDepends(verifyHash)
                            }
                        }
                    }

                    stage('Depends') {
                        when { expression { return env.BUILD_DEPENDS == 'yes' } }
                        steps {
                            script {
                                kodiCommon.buildDepends(verifyHash)
                            }
                        }
                    }

                    stage('Binary addons') {
                        when { expression { return kodiCommon.isTrue(params.BUILD_BINARY_ADDONS) } }
                        steps {
                            script {
                                kodiCommon.buildBinaryAddons()
                            }
                        }
                    }

                    stage('Build') {
                        steps {
                            script {
                                kodiCommon.compileKodi()
                            }
                        }
                    }

                    stage('Package') {
                        steps {
                            script {
                                sh '''
                                    export PATH=$PATH:$CLITOOL
                                    cd $WORKSPACE/build
                                    make -j$BUILDTHREADS ipk
                                '''
                                String commit = sh(returnStdout: true, script: 'git show -s --abbrev=8  --pretty=format:"%h"')
                                // Dated by the day of the build, as the macOS, iOS and tvOS packages are
                                String buildRev = "${env.BUILD_TIMESTAMP}-${commit}"
                                String tag = env.PULLID ? 'PR' + env.PULLID : env.Revision
                                String buildTag = "${buildRev}-${tag}"
                                env.uploadFile = "org.xbmc.kodi_${buildTag.replace('/', '')}-${env.BUILD_NUMBER}_arm.ipk"
                                sh '[ -f $WORKSPACE/build/${filename} ] && mv $WORKSPACE/build/${filename} $WORKSPACE/${uploadFile} || echo "Kodi IPK not found!"'
                                publishPattern = env.uploadFile
                                archiveArtifacts artifacts: publishPattern, followSymlinks: false
                            }
                        }
                    }

                    stage('Upload') {
                        when { expression { return uploadArtifact } }
                        steps {
                            script {
                                platformCommon.upload("${env.uploadFile}*", publishPattern, "${uploadFolder}/${uploadSubDir}")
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
