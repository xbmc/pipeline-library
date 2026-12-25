/**
 * Builds the Kore Android remote in the Kore build container. Pull requests are built unsigned and are not
 * uploaded. Other builds are signed and go to the mirrors: tags to the releases, timer builds to the nightlies and
 * everything else to the test builds.
 */
def call()
{
	final String IMAGE = 'kodi/jenkins/kore-build:latest'
	final String SIGNING_DIR = '/home/jenkins/android-tools/signing'

	properties([
		buildDiscarder(logRotator(artifactDaysToKeepStr: '5', artifactNumToKeepStr: '5', daysToKeepStr: '7', numToKeepStr: '15')),
		disableConcurrentBuilds(),
		disableResume(),
		durabilityHint('PERFORMANCE_OPTIMIZED'),
		pipelineTriggers(env.BRANCH_NAME == 'master' ? [cron('H 4 * * */2')] : null),
	])

	boolean pullRequest = env.CHANGE_ID != null

	node('docker-android || docker-linux')
	{
		// A pull request runs its own Gradle scripts, so it gets a workspace, and GRADLE_USER_HOME in it, apart
		// from the signed builds.
		ws(pullRequest ? 'workspace/kore-pr' : 'workspace/kore')
		{
			stage('checkout')
			{
				checkout(scm)
				// Kore's version name is git describe --tags, and the multibranch checkout fetches no tags.
				sh 'git fetch --tags --force origin'
			}

			def mounts = pullRequest ? '' : " -v ${SIGNING_DIR}:${SIGNING_DIR}:ro"
			docker.image(IMAGE).inside("--init --userns=keep-id${mounts}")
			{
				withEnv(["GRADLE_USER_HOME=${pwd()}/.gradle"])
				{
					stage('build')
					{
						if (pullRequest)
						{
							sh 'bash gradlew assembleRelease'
						}
						else
						{
							withCredentials([string(credentialsId: 'androidSigningKeyPassword', variable: 'SIGNING_KEY')])
							{
								sh """
									export KODI_ANDROID_KEY_ALIAS=kodirelease KODI_ANDROID_KEY_PASSWORD=\$SIGNING_KEY
									export KODI_ANDROID_STORE_PASSWORD=\$SIGNING_KEY KODI_ANDROID_STORE_FILE=${SIGNING_DIR}/kodi-release.keystore
									bash gradlew assembleRelease
								"""
							}
						}
					}
				}
			}

			if (!pullRequest)
			{
				stage('upload')
				{
					upload()
				}
			}
		}
	}
}

/** Renames the APK to kore-<date>-<revision>-<branch>.apk and sends it to the mirrors. */
def upload()
{
	List revision = sh(returnStdout: true, script: 'git show -s --abbrev=7 --pretty=format:"%cs %h"').trim().tokenize(' ')
	String branch = (env.TAG_NAME ?: env.BRANCH_NAME).replaceAll('[^A-Za-z0-9._-]', '-')
	String name = "kore-${revision[0].replace('-', '')}-${revision[1]}-${branch}.apk"
	sh "mv app/build/outputs/apk/release/app-release.apk '${name}'"

	String folder = env.TAG_NAME ? 'releases' : isTimerBuild() ? 'nightlies' : 'test-builds'
	platformCommon.uploadToMirrors([
		sshTransfer(sourceFiles: name, remoteDirectory: 'upload', execTimeout: 120000,
			execCommand: "mv upload/${name} /var/www/downloads/tools/kore/${folder}/"),
	])
}

boolean isTimerBuild()
{
	return !currentBuild.getBuildCauses('hudson.triggers.TimerTrigger$TimerTriggerCause').isEmpty()
}
