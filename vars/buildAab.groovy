/*
 * Makes the Android App Bundle for the Play Store from the published ARM and ARM64 APKs of a release,
 * without rebuilding. The bundle is archived by the build; nothing is uploaded.
 * Options: image, keystore, key_alias, credentials_id.
 */

import groovy.transform.Field

@Field final String MIRRORS = 'https://mirrors.kodi.tv'
@Field final String BUNDLETOOL = 'https://github.com/google/bundletool/releases/download/1.18.3/bundletool-all-1.18.3.jar'
@Field final String BUNDLETOOL_SHA256 = 'a099cfa1543f55593bc2ed16a70a7c67fe54b1747bb7301f37fdfd6d91028e29'

def call(Map config = [:]) {
  kodiCommon.validateParams('buildAab', config, ['image', 'keystore', 'key_alias', 'credentials_id'])
  String signing = '/home/jenkins/android-tools/signing'
  String keystore = config.keystore ?: "${signing}/kodi-release.keystore"
  String keyAlias = config.key_alias ?: 'kodirelease'
  String credentials = config.credentials_id ?: 'androidSigningKeyPassword'

  pipeline {
    agent {
      docker {
        label 'docker-android || docker-linux'
        image config.image ?: 'kodi/jenkins/android-build:latest'
        args "--init --userns=keep-id -v ${signing}:${signing}:ro"
      }
    }

    options {
      skipDefaultCheckout()
      disableConcurrentBuilds()
      timeout(time: 30, unit: 'MINUTES')
      buildDiscarder(logRotator(numToKeepStr: '20'))
    }

    parameters {
      string(name: 'VERSION', defaultValue: '', trim: true,
          description: 'The release as in its file names, e.g. 22.0-Piers, 22.0-Piers_rc1 or 22.0-Piers_alpha1.')
    }

    stages {
      stage('Download') {
        steps {
          script {
            String version = params.VERSION ?: ''
            // The value goes into file names and URLs
            if (!(version ==~ /[0-9]+(\.[0-9]+)*-[A-Za-z][A-Za-z0-9]*(_(alpha|beta|rc)[0-9]+)?/)) {
              error('VERSION must be a release such as 22.0-Piers or 22.0-Piers_alpha1')
            }
            currentBuild.displayName = "${version} (#${env.BUILD_NUMBER})"
            // Alphas are published to snapshots, everything else to releases
            String folder = version.contains('_alpha') ? 'snapshots' : 'releases'
            deleteDir()
            writeFile file: 'apks2aab.py', text: libraryResource('apks2aab.py')
            withEnv(["VERSION=${version}", "FOLDER=${folder}", "MIRRORS=${MIRRORS}",
                     "BUNDLETOOL=${BUNDLETOOL}", "BUNDLETOOL_SHA256=${BUNDLETOOL_SHA256}"]) {
              sh '''
                set -eu
                for tool in java jarsigner python3 curl sha256sum unzip; do
                  command -v "$tool" > /dev/null || { echo "ERROR: $tool is not in the image"; exit 1; }
                done
                curl -fsSL -o bundletool.jar "$BUNDLETOOL"
                echo "$BUNDLETOOL_SHA256  bundletool.jar" | sha256sum -c -
                for build in arm:armeabi-v7a arm64-v8a:arm64-v8a; do
                  path="$FOLDER/android/${build%:*}/kodi-$VERSION-${build#*:}.apk"
                  curl -fsSL -o "${build#*:}.apk" "$MIRRORS/$path"
                  # The download comes from a third party mirror, the digest from our server
                  digest=$(curl -fsS "$MIRRORS/$path?sha256" | cut -d' ' -f1)
                  echo "$digest  ${build#*:}.apk" | sha256sum -c -
                done
              '''
            }
          }
        }
      }

      stage('Bundle') {
        steps {
          sh '''
            set -eu
            unzip -o -q -j bundletool.jar linux/aapt2
            chmod +x aapt2
            python3 -I apks2aab.py ./aapt2 bundletool.jar unsigned.aab arm64-v8a.apk armeabi-v7a.apk
          '''
        }
      }

      stage('Sign') {
        steps {
          script {
            withEnv(["AAB=kodi-${params.VERSION}.aab", "KEYSTORE=${keystore}", "KEY_ALIAS=${keyAlias}"]) {
              withCredentials([string(credentialsId: credentials, variable: 'SIGNING_KEY')]) {
                sh '''
                  set -eu
                  jarsigner -keystore "$KEYSTORE" -storepass:env SIGNING_KEY -keypass:env SIGNING_KEY \\
                    -sigalg SHA256withRSA -digestalg SHA-256 -signedjar "$AAB" unsigned.aab "$KEY_ALIAS"
                  jarsigner -verify "$AAB" | grep -q 'jar verified'
                  java -jar bundletool.jar validate --bundle="$AAB" > /dev/null
                '''
              }
            }
            archiveArtifacts artifacts: "kodi-${params.VERSION}.aab", fingerprint: true
          }
        }
      }
    }
  }
}
