/*
 * Builds Kodi for Android in the android-build docker image. `arch` is arm, arm64, x86 or x86_64.
 * `buildKodi(platform: 'Android_<arch>')` calls it too. Options: arch, image, binary_addons, buildthreads,
 * addons, qualityGateThreshold, ndk_version, sdk_path and ndk_path, as buildKodi has them.
 */

import groovy.transform.Field

@Field final Map ARCHES = [
    'arm': [host: 'arm-linux-androideabi', abi: 'armeabi-v7a', folder: 'arm'],
    'arm64': [host: 'aarch64-linux-android', abi: 'arm64-v8a', folder: 'arm64-v8a'],
    'x86': [host: 'i686-linux-android', abi: 'x86', folder: 'x86'],
    'x86_64': [host: 'x86_64-linux-android', abi: 'x86_64', folder: 'x86_64'],
]
@Field final List NDKS = ['28.2.13676358', '27.2.12479018', '26.2.11394342', '21.4.7075529']

def call(Map config) {
    kodiCommon.validateParams('buildAndroid', config,
        ['arch', 'image', 'binary_addons', 'buildthreads', 'addons', 'qualityGateThreshold', 'ndk_version', 'sdk_path', 'ndk_path'])
    Map arch = ARCHES[config.arch]
    if (arch == null) {
        error "buildAndroid: unknown arch '${config.arch}'. Valid architectures: ${ARCHES.keySet().join(', ')}"
    }
    String platform = "Android_${config.arch}"

    String buildImage = config.image ?: 'kodi/jenkins/android-build:latest'
    String defaultAddons = config.binary_addons ?: 'peripheral.joystick'
    def qualityGateThreshold = config.containsKey('qualityGateThreshold') ? config.qualityGateThreshold : 1
    def uploadArtifact = kodiCommon.uploadRequested()
    String uploadFolder = platformCommon.isNightly() ? 'nightlies' : 'test-builds'
    String ndkVer = env.NDK_VERSION ?: (config.containsKey('ndk_version') ? config.ndk_version : params.NDK)
    String sdkPath = config.containsKey('sdk_path') ? config.sdk_path : '/home/jenkins/android-tools/android-sdk-linux'
    String ndkPath = config.containsKey('ndk_path') ? config.ndk_path : "${sdkPath}/ndk"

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
            choice(name: 'NDK', choices: NDKS, description: 'Android only: android NDK')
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
                            "-v /home/jenkins/jenkins-root/workspace/.ccache${platform}:/home/jenkins/.ccache:rw " +
                            '-v /home/jenkins/jenkins-root/workspace/xbmc-tarballs:/home/jenkins/jenkins-root/workspace/xbmc-tarballs:rw ' +
                            "-v /home/jenkins/android-tools/signing:/home/jenkins/android-tools/signing:ro -v /home/jenkins/jenkins-root/workspace/${platform}/.gradle:/home/jenkins/.gradle:rw"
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
                                env.BUILD_HOST = arch.host
                                if (isNdk21(readFile(file: "${env.WORKSPACE}/tools/buildsteps/defaultenv"))) {
                                    ndkVer = '21.4.7075529'
                                }
                                env.CONFIGURATION = params.Configuration == 'Default' ? 'Release' : params.Configuration
                                env.CONFIGEXTRA = "-with-sdk-path=${sdkPath} --with-ndk-path=${ndkPath}/${ndkVer}"
                                env.filename = "kodiapp-${arch.abi}-" + env.CONFIGURATION.toLowerCase()
                                uploadSubDir = uploadFolder == 'nightlies' ? "android/${arch.folder}/${env.Revision}" : "android/${arch.folder}"
                                verifyHash = "_${env.CONFIGURATION}_${sdkPath}_${ndkVer}"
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
                            withCredentials([string(credentialsId: 'androidSigningKeyPassword', variable: 'SIGNING_KEY')]) {
                                sh '''
                                  cd $WORKSPACE/build
                                  export KODI_ANDROID_KEY_ALIAS=kodirelease KODI_ANDROID_KEY_PASSWORD=$SIGNING_KEY
                                  export KODI_ANDROID_STORE_PASSWORD=$SIGNING_KEY KODI_ANDROID_STORE_FILE=/home/jenkins/android-tools/signing/kodi-release.keystore
                                  export GRADLE_OPTS="-Dorg.gradle.daemon=false"
                                  make -j$BUILDTHREADS apk
                                '''
                            }
                            script {
                                String commit = sh(returnStdout: true, script: 'git show -s --abbrev=8  --pretty=format:"%h"')
                                // Dated by the day of the build, as the macOS, iOS and tvOS packages are
                                String buildRev = "${env.BUILD_TIMESTAMP}-${commit}"
                                String tag = env.PULLID ? 'PR' + env.PULLID : env.Revision
                                env.uploadFile = "kodi-${buildRev}-${tag}-${env.BUILD_NUMBER}-${arch.abi}"
                                sh '[ -f $WORKSPACE/${filename}.apk ] && mv $WORKSPACE/${filename}.apk $WORKSPACE/${uploadFile}.apk || echo "Kodi APK not found!"'
                                sh '[ -f $WORKSPACE/${filename}.aab ] && mv $WORKSPACE/${filename}.aab $WORKSPACE/${uploadFile}.aab || :'
                                publishPattern = "${env.uploadFile}.apk,${env.uploadFile}.aab"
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
