import com.lesfurets.jenkins.unit.declarative.DeclarativePipelineTest
import com.lesfurets.jenkins.unit.declarative.ParametersDeclaration
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class BuildReleaseTest extends DeclarativePipelineTest {
    def script
    Map params = [:]
    List definitions = []
    List publishers = []
    List refs = []
    String lsRemote = ''

    @BeforeEach
    void setUp() {
        super.setUp()
        TrackedBuild.install(binding)
        binding.getVariable('env').putAll([BUILD_NUMBER: '7'])
        binding.setVariable('params', params)

        ParametersDeclaration.metaClass.choice = { Map m -> definitions << m + [type: 'choice'] }
        ParametersDeclaration.metaClass.string = { Map m -> definitions << m + [type: 'string'] }
        ParametersDeclaration.metaClass.booleanParam = { Map m -> definitions << m + [type: 'boolean'] }

        helper.registerAllowedMethod('buildDiscarder', [Object], null)
        helper.registerAllowedMethod('disableConcurrentBuilds', [], null)
        helper.registerAllowedMethod('logRotator', [Map], null)
        helper.registerAllowedMethod('error', [String]) { String m -> throw new Exception(m) }
        helper.registerAllowedMethod('sh', [Map]) { Map m -> refs << m.script; lsRemote }
        helper.registerAllowedMethod('sshTransfer', [Map]) { Map m -> m }
        helper.registerAllowedMethod('sshPublisherDesc', [Map]) { Map m -> m }
        helper.registerAllowedMethod('sshPublisher', [Map]) { Map m -> publishers << m }

        script = loadScript('vars/buildRelease.groovy')
        params.putAll([RELEASE_TYPE: 'final', VERSION_NUMBER: '22.0', CODENAME: 'Piers', GIT_HASH: 'C045261AbcdEF12',
                       SOURCE: 'test-builds', COPY_ANDROID_ARM64: 'true'])
    }

    @AfterEach
    void restoreDeclarations() {
        GroovySystem.metaClassRegistry.removeMetaClass(ParametersDeclaration)
    }

    String commands() {
        return publishers[0].publishers[0].transfers[0].execCommand
    }

    void fails(String message) {
        try {
            script.call()
        } catch (Throwable e) {
            List messages = []
            for (Throwable t = e; t != null; t = t.cause) {
                messages << t.message
            }
            assert messages.any { it?.contains(message) }: "got: ${messages}"
            assert publishers.isEmpty()
            return
        }
        assert false: "expected: ${message}"
    }

    @Test
    void runsOnTheLeaseweb() {
        script.call()
        assert helper.callStack.findAll { it.methodName == 'echo' }
            .any { it.args[0].toString().contains('Executing on agent [label:Linux-VM-1-Leaseweb]') }
    }

    @Test
    void declaresTheParametersOfBothFreestyleJobs() {
        script.call()
        assert definitions.collect { it.name } == [
            'RELEASE_TYPE', 'VERSION_NUMBER', 'CODENAME', 'PRERELEASE_NUMBER', 'GIT_HASH', 'TAG', 'SOURCE',
            'DRY_RUN', 'OVERWRITE', 'COPY_ANDROID_ARM', 'COPY_ANDROID_ARM64', 'COPY_ANDROID_X86', 'COPY_WIN32', 'COPY_WIN64',
            'COPY_WINARM64', 'COPY_WIN_UWP', 'COPY_OSX64', 'COPY_OSXARM64', 'COPY_IOS64', 'COPY_TVOS', 'COPY_WEBOS']
        assert definitions.findAll { it.type == 'boolean' }.every { it.defaultValue == false }
        assert definitions.find { it.name == 'RELEASE_TYPE' }.choices == ['final', 'alpha', 'beta', 'rc']
        assert definitions.find { it.name == 'SOURCE' }.choices == ['test-builds', 'nightlies']
    }

    @Test
    void linksAFinalAndroidBuildUnderItsReleaseName() {
        script.call()
        String c = commands()
        assert c.contains("SRC='/var/www/downloads/test-builds'")
        assert c.contains("DEST='/var/www/downloads/releases'")
        // The first 7 digits, in lower case, as the file names have them
        assert c.contains("HASH='c045261'")
        assert c.contains("check 'android/arm64-v8a' 'arm64-v8a.apk' 'android/arm64-v8a/kodi-22.0-Piers-arm64-v8a.apk'")
        assert c.contains('-maxdepth 1')
        assert c.contains('OVERWRITE=false')
        assert publishers[0].failOnError
        assert publishers[0].publishers[0].configName == 'Mirrors'
        assert binding.getVariable('currentBuild').displayName == '22.0-Piers-#7'
    }

    @Test
    void checksEveryFileBeforeLinkingAnyOfThem() {
        params.putAll([COPY_WIN64: 'true', COPY_ANDROID_X86: 'true'])
        script.call()
        String c = commands()
        assert c.indexOf("check 'windows/win64' '.pdb'") < c.indexOf('Nothing was published')
        assert c.indexOf('Nothing was published') < c.indexOf('ln $force "${from[$i]}"')
        assert c.count("check '") == 4
        assert !c.contains('symbols')
    }

    @Test
    void namesTheReleaseFilesOfEveryPlatform() {
        params.keySet().findAll { it.startsWith('COPY_') }.each { params[it] = 'true' }
        ['COPY_ANDROID_ARM', 'COPY_ANDROID_X86', 'COPY_WIN32', 'COPY_WIN64', 'COPY_WINARM64', 'COPY_WIN_UWP', 'COPY_OSX64',
         'COPY_OSXARM64', 'COPY_IOS64', 'COPY_TVOS', 'COPY_WEBOS'].each { params[it] = 'true' }
        script.call()
        List dests = commands().readLines().findAll { it.startsWith('check ') }.collect { it.split("' '")[2] - "'" }
        assert dests == [
            'android/arm/kodi-22.0-Piers-armeabi-v7a.apk',
            'android/arm64-v8a/kodi-22.0-Piers-arm64-v8a.apk',
            'android/x86/kodi-22.0-Piers-x86.apk',
            'windows/win32/kodi-22.0-Piers-x86.exe', 'windows/win32/kodi-22.0-Piers-x86.pdb',
            'windows/win64/kodi-22.0-Piers-x64.exe', 'windows/win64/kodi-22.0-Piers-x64.pdb',
            'windows/winarm64/kodi-22.0-Piers-arm64.exe', 'windows/winarm64/kodi-22.0-Piers-arm64.pdb',
            'windows/UWP/kodi-22.0-Piers_22.0.0.0-x64.msix', 'windows/UWP/kodi-22.0-Piers_22.0.0.0-x64.appxsym',
            'osx/x86_64/kodi-22.0-Piers-x86_64.dmg', 'osx/arm64/kodi-22.0-Piers-arm64.dmg',
            'darwin/ios-arm64/org.xbmc.kodi-ios_22.0_iphoneos-arm64.deb',
            'darwin/tvos/org.xbmc.kodi-tvos_22.0-tvos.deb', 'webos/org.xbmc.kodi-webos_22.0.ipk']
    }

    @Test
    void namesAPreReleaseWithItsNumberAndSendsAnAlphaToSnapshots() {
        params.putAll([RELEASE_TYPE: 'rc', PRERELEASE_NUMBER: '2', COPY_WEBOS: 'true', COPY_WIN_UWP: 'true'])
        script.call()
        String c = commands()
        assert c.contains("DEST='/var/www/downloads/releases'")
        assert c.contains("'android/arm64-v8a/kodi-22.0-Piers_rc2-arm64-v8a.apk'")
        assert c.contains("'webos/org.xbmc.kodi-webos_22.0~rc2.ipk'")
        assert c.contains("'windows/UWP/kodi-22.0-Piers_rc2-x64.msix'")
        assert binding.getVariable('currentBuild').displayName == '22.0-Piers_rc2-#7'

        publishers.clear()
        params.putAll([RELEASE_TYPE: 'alpha', PRERELEASE_NUMBER: '1', COPY_IOS64: 'true'])
        script.call()
        c = commands()
        assert c.contains("DEST='/var/www/downloads/snapshots'")
        assert c.contains("'webos/org.xbmc.kodi-webos_22.0~a1.ipk'")
        assert c.contains("'darwin/ios-arm64/org.xbmc.kodi-ios_22.0~a1_iphoneos-arm64.deb'")
    }

    @Test
    void looksOneFolderDeeperInNightliesAndCanReplaceAFile() {
        params.putAll([SOURCE: 'nightlies', OVERWRITE: 'true'])
        script.call()
        String c = commands()
        assert c.contains("SRC='/var/www/downloads/nightlies'")
        assert c.contains('-maxdepth 2')
        assert c.contains('OVERWRITE=true')
    }

    @Test
    void publishesWindowsNightliesWithoutTheirSymbols() {
        params.putAll([SOURCE: 'nightlies', COPY_WIN64: 'true'])
        script.call()
        List checks = commands().readLines().findAll { it.startsWith("check 'windows") }
        assert checks.find { it.contains("'.exe'") }.endsWith(".exe'")
        assert checks.find { it.contains("'.pdb'") }.endsWith(" optional")
    }

    @Test
    void requiresTheSymbolsOfAWindowsTestBuild() {
        params.COPY_WIN64 = 'true'
        script.call()
        assert !commands().contains("' optional")
    }

    @Test
    void marksADryRun() {
        params.DRY_RUN = 'true'
        script.call()
        assert commands().contains('DRY_RUN=true')
        assert binding.getVariable('currentBuild').displayName == '22.0-Piers-#7 (dry run)'
    }

    @Test
    void publishesUnlessADryRunIsAsked() {
        script.call()
        assert commands().contains('DRY_RUN=false')
        assert !binding.getVariable('currentBuild').displayName.contains('dry run')
    }

    @Test
    void takesTheCommitOfATag() {
        params.remove('GIT_HASH')
        params.TAG = '22.0-Piers_rc1'
        lsRemote = "1111111aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\trefs/tags/22.0-Piers_rc1\n" +
            "2222222bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb\trefs/tags/22.0-Piers_rc1^{}\n"
        script.call()
        assert commands().contains("HASH='2222222'")
        assert refs[0].contains("'refs/tags/22.0-Piers_rc1' 'refs/tags/22.0-Piers_rc1^{}'")

        publishers.clear()
        lsRemote = "3333333ccccccccccccccccccccccccccccccccc\trefs/tags/22.0-Piers_rc1\n"
        script.call()
        assert commands().contains("HASH='3333333'")
    }

    @Test
    void failsWhenTheTagIsNotFound() {
        params.remove('GIT_HASH')
        params.TAG = 'nothing-here'
        fails('Tag nothing-here was not found')
    }

    @Test
    void refusesWhatCouldNotBeRightBeforeTouchingTheMirrors() {
        params.GIT_HASH = 'abc'
        fails('GIT_HASH must be 7 to 40 hex digits')
        params.GIT_HASH = 'c045261; rm -rf /'
        fails('GIT_HASH must be 7 to 40 hex digits')
        params.GIT_HASH = 'c045261'
        params.TAG = '22.0'
        fails('not both')
        params.remove('TAG')
        params.CODENAME = "Piers'; x"
        fails('CODENAME')
        params.CODENAME = 'Piers'
        params.VERSION_NUMBER = '22.0$(x)'
        fails('VERSION_NUMBER')
        params.VERSION_NUMBER = '22.0'
        params.PRERELEASE_NUMBER = '1'
        fails('must be empty for a final release')
        params.putAll([RELEASE_TYPE: 'beta', PRERELEASE_NUMBER: ''])
        fails('PRERELEASE_NUMBER')
        params.putAll([RELEASE_TYPE: 'final', PRERELEASE_NUMBER: ''])
        params.COPY_ANDROID_ARM64 = 'false'
        fails('Select at least one platform')
        params.COPY_ANDROID_ARM64 = 'true'
        params.GIT_HASH = ''
        fails('Give the GIT_HASH or the TAG')
    }

    /** Runs the dry run's commands on a mirror holding `files` in test-builds, and returns what it says. */
    List dryRun(List<String> files) {
        File root = java.nio.file.Files.createTempDirectory('mirror').toFile()
        File source = new File(root, 'test-builds/android/arm64-v8a')
        source.mkdirs()
        new File(root, 'releases/android/arm64-v8a').mkdirs()
        files.each { new File(source, it).text = '' }
        params.DRY_RUN = 'true'
        script.call()
        Process p = new ProcessBuilder('bash', '-c', commands().replace('/var/www/downloads', root.path))
            .redirectErrorStream(true).start()
        String output = p.inputStream.text
        int status = p.waitFor()
        root.deleteDir()
        return [status, output]
    }

    @Test
    void takesTheHighestBuildNumberOfTheUploadsOfOneBuild() {
        def (status, output) = dryRun(['kodi-20261222-c045261a-Piers-459-arm64-v8a.apk',
                                       'kodi-20261224-c045261a-Piers-1001-arm64-v8a.apk',
                                       'kodi-20261221-c045261a-Piers-arm64-v8a.apk'])
        assert status == 0
        assert output =~ /would link \S+Piers-1001-arm64-v8a\.apk -> /
    }

    @Test
    void takesNeitherOfTwoDifferentBuildsOfACommit() {
        def (status, output) = dryRun(['kodi-20261222-c045261a-Piers-459-arm64-v8a.apk',
                                       'kodi-20261222-c045261a-my-branch-460-arm64-v8a.apk'])
        assert status == 1
        assert output.contains('ERROR: 2 files named')
        assert output.contains('my-branch-460')
    }
}
