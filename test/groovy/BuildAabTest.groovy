import com.lesfurets.jenkins.unit.declarative.DeclarativePipelineTest
import com.lesfurets.jenkins.unit.declarative.ParametersDeclaration
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class BuildAabTest extends DeclarativePipelineTest {
    def script
    Map params = [VERSION: '22.0-Piers']
    List scripts = []
    List environment = []
    List archived = []
    List errors = []
    List credentials = []

    @BeforeEach
    void setUp() {
        super.setUp()
        binding.setVariable('kodiCommon', loadScript('vars/kodiCommon.groovy'))
        binding.setVariable('params', params)
        binding.getVariable('env').putAll([BUILD_NUMBER: '7'])
        ParametersDeclaration.metaClass.string = { Map m -> }

        helper.registerAllowedMethod('disableConcurrentBuilds', [], null)
        helper.registerAllowedMethod('buildDiscarder', [Object], null)
        helper.registerAllowedMethod('logRotator', [Map], { Map m -> m })
        helper.registerAllowedMethod('deleteDir', [], null)
        helper.registerAllowedMethod('libraryResource', [String]) { String name -> new File("resources/${name}").text }
        helper.registerAllowedMethod('writeFile', [Map], null)
        helper.registerAllowedMethod('sh', [String]) { String s -> scripts << s }
        helper.registerAllowedMethod('withEnv', [List, Closure]) { List vars, Closure body ->
            environment.addAll(vars*.toString())
            body()
        }
        helper.registerAllowedMethod('string', [Map]) { Map m -> m }
        helper.registerAllowedMethod('withCredentials', [List, Closure]) { List bindings, Closure body ->
            credentials.addAll(bindings*.credentialsId)
            body()
        }
        helper.registerAllowedMethod('archiveArtifacts', [Map]) { Map m -> archived << m.artifacts.toString() }
        helper.registerAllowedMethod('error', [String]) { String message ->
            errors << message
            throw new IllegalStateException(message)
        }

        script = loadScript('vars/buildAab.groovy')
    }

    @AfterEach
    void restoreDeclarations() {
        GroovySystem.metaClassRegistry.removeMetaClass(ParametersDeclaration)
    }

    void run(Map config = [:]) {
        try {
            script.call(config)
        } catch (IllegalStateException e) {
            assert errors
        }
    }

    @Test
    void bundlesAReleaseFromTheReleasesFolder() {
        run()
        assert errors == []
        assert environment.containsAll(['VERSION=22.0-Piers', 'FOLDER=releases', 'AAB=kodi-22.0-Piers.aab',
                                        'KEY_ALIAS=kodirelease'])
        assert credentials == ['androidSigningKeyPassword']
        assert archived == ['kodi-22.0-Piers.aab']
    }

    @Test
    void takesAnAlphaFromSnapshots() {
        params.VERSION = '22.0-Piers_alpha1'
        run()
        assert environment.contains('FOLDER=snapshots')
    }

    @Test
    void takesAReleaseCandidateFromReleases() {
        params.VERSION = '22.0-Piers_rc1'
        run()
        assert environment.contains('FOLDER=releases')
    }

    @Test
    void rejectsAVersionWithoutACodename() {
        params.VERSION = '22.0'
        run()
        assert errors
        assert scripts == []
        assert archived == []
    }

    @Test
    void rejectsAVersionThatCouldRunACommand() {
        params.VERSION = '22.0-Piers; reboot'
        run()
        assert errors
        assert scripts == []
        assert archived == []
    }

    @Test
    void checksEachDownloadAgainstOurServer() {
        run()
        assert scripts[0].contains('digest=$(curl -fsS "$MIRRORS/$path?sha256"')
        assert scripts[0].contains('sha256sum -c -')
        assert environment.contains('MIRRORS=https://mirrors.kodi.tv')
    }

    @Test
    void signsWithTheConfiguredKeyWithoutNamingThePassword() {
        run(keystore: '/keys/upload.keystore', key_alias: 'upload', credentials_id: 'uploadKeyPassword')
        assert environment.containsAll(['KEYSTORE=/keys/upload.keystore', 'KEY_ALIAS=upload'])
        assert credentials == ['uploadKeyPassword']
        assert scripts[2].contains('-storepass:env SIGNING_KEY -keypass:env SIGNING_KEY')
    }
}
