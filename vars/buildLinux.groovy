/*
 * Builds Kodi for Linux in a docker image. `arch` is x86_64, arm or arm64. `buildKodi(platform:
 * 'Linux_<arch>')` calls it too. Options: arch, rendersystem, toolchain_path, image, binary_addons,
 * buildthreads, addons, RUN_TESTS, qualityGateThreshold and FILTER_TESTS, as buildKodi has them. Only
 * x86_64 runs the tests, and nothing is uploaded. The TARGET_PLATFORM_* parameters choose the windowing
 * platforms. With none ticked, depends takes the host's default.
 */

import groovy.transform.Field

@Field final Map ARCHES = [
    'x86_64': 'x86_64-linux-gnu',
    'arm': 'arm-linux-gnueabihf',
    'arm64': 'aarch64-linux-gnu',
]
@Field final List RENDER_SYSTEMS = ['gles', 'gl']
@Field final List TARGET_PLATFORMS = ['x11', 'wayland', 'gbm']

def call(Map config) {
    kodiCommon.validateParams('buildLinux', config, ['arch', 'rendersystem', 'toolchain_path', 'image', 'binary_addons',
        'buildthreads', 'addons', 'RUN_TESTS', 'qualityGateThreshold', 'FILTER_TESTS'])
    String host = ARCHES[config.arch]
    if (host == null) {
        error "buildLinux: unknown arch '${config.arch}'. Valid architectures: ${ARCHES.keySet().join(', ')}"
    }
    String platform = "Linux_${config.arch}"

    boolean fixedRenderSystem = config.containsKey('rendersystem') && RENDER_SYSTEMS.contains(config.rendersystem)
    def renderSystemChoices = fixedRenderSystem ? config.rendersystem : RENDER_SYSTEMS
    String renderSystem = fixedRenderSystem ? config.rendersystem : params.RENDERSYSTEM
    String toolChain = config.containsKey('toolchain_path') ? config.toolchain_path : '/usr'
    String buildImage = config.containsKey('image') ? config.image : 'kodi/jenkins/linux-arm:latest'
    String defaultAddons = config.containsKey('binary_addons') ? config.binary_addons : 'peripheral.joystick'
    def qualityGateThreshold = config.containsKey('qualityGateThreshold') ? config.qualityGateThreshold : 1
    boolean allowTests = config.arch == 'x86_64'

    kodiCommon.setEnvironment(config)
    env.RUN_TESTS = config.containsKey('RUN_TESTS') ? config.RUN_TESTS : params.RUN_TESTS
    env.FILTER_TESTS = config.containsKey('FILTER_TESTS') ? '--gtest_filter=' + config.FILTER_TESTS : ''

    String verifyHash = ''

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
            choice(name: 'RENDERSYSTEM', choices: renderSystemChoices, description: 'Render system to build for')
            booleanParam(name: 'TARGET_PLATFORM_X11', defaultValue: false, description: 'Build for X11. Tick none for the default of the architecture.')
            booleanParam(name: 'TARGET_PLATFORM_WAYLAND', defaultValue: false, description: 'Build for Wayland.')
            booleanParam(name: 'TARGET_PLATFORM_GBM', defaultValue: false, description: 'Build for GBM.')
            booleanParam(name: 'BUILD_BINARY_ADDONS', defaultValue: true, description: 'Whether binary addons should be built or not.')
            string(name: 'ADDONS', defaultValue: defaultAddons, trim: true, description: 'Which binary addons should be built.')
            booleanParam(name: 'RUN_TESTS', defaultValue: false, description: 'Turn this on if you want to build and run the xbmc unit tests based on gtest. Only x86_64 runs them.')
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

                    stage('Environment setup') {
                        steps {
                            script {
                                env.BUILD_HOST = host
                                env.CONFIGEXTRA = "--with-toolchain=${toolChain} --with-rendersystem=${renderSystem}"
                                verifyHash = "_${env.CONFIGURATION}_${renderSystem}"
                                List targetPlatforms = TARGET_PLATFORMS.findAll {
                                    kodiCommon.isTrue(params["TARGET_PLATFORM_${it.toUpperCase()}"])
                                }
                                if (targetPlatforms) {
                                    env.CONFIGEXTRA += " --with-target-platform='${targetPlatforms.join(' ')}'"
                                    verifyHash += "_${targetPlatforms.join('-')}"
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

                    stage('Run tests') {
                        when { expression { return env.RUN_TESTS == 'true' && allowTests } }
                        steps {
                            sh '''
                              rm -f $WORKSPACE/gtestresults.xml
                              cd $WORKSPACE/build
                              make -j$BUILDTHREADS VERBOSE=1 kodi-test
                              cd $WORKSPACE
                              build/kodi-test --gtest_output=xml:gtestresults.xml $FILTER_TESTS
                            '''
                        }
                        post {
                            always {
                                script {
                                    platformCommon.publishTests('gtestresults.xml')
                                }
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
