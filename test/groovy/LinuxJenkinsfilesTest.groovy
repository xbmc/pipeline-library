import com.lesfurets.jenkins.unit.BasePipelineTest
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class LinuxJenkinsfilesTest extends BasePipelineTest {
    Map args
    List validParams

    @BeforeEach
    void setUp() {
        super.setUp()
        helper.registerAllowedMethod('library', [String], null)
        helper.registerAllowedMethod('buildKodi', [Map]) { Map m -> args = m }
        // buildKodi's own list, so a Jenkinsfile can't pass a key buildKodi would reject
        validParams = Eval.me(new File('vars/buildKodi.groovy').text.find(/(?s)def validParams = (\[.*?\])/) { it[1] })
    }

    Map load(String job) {
        args = null
        runScript("${job}/Jenkinsfile")
        assert validParams.containsAll(args.keySet())
        return args
    }

    @Test
    void buildsEachLinuxVariantInItsOwnJob() {
        assert load('linux-x86_64-gl').subMap(['platform', 'rendersystem']) == [platform: 'Linux_x86_64', rendersystem: 'gl']
        assert load('linux-x86_64-gles').subMap(['platform', 'rendersystem']) == [platform: 'Linux_x86_64', rendersystem: 'gles']
        assert load('linux-arm64-gles').subMap(['platform', 'rendersystem']) == [platform: 'Linux_arm64', rendersystem: 'gles']
        assert load('linux-arm-gles').subMap(['platform', 'rendersystem']) == [platform: 'Linux_arm', rendersystem: 'gles']
    }

    @Test
    void keepsLinuxDockersSettings() {
        ['linux-x86_64-gl', 'linux-x86_64-gles', 'linux-arm64-gles', 'linux-arm-gles'].each { job ->
            Map a = load(job)
            assert a.image == 'kodi/jenkins/linux:latest'
            assert a.qualityGateThreshold == 5
        }
        assert load('linux-x86_64-gl').FILTER_TESTS == '-TestNetwork.PingHost'
        assert load('linux-x86_64-gles').FILTER_TESTS == '-TestNetwork.PingHost'
        assert load('linux-arm-gles').binary_addons == 'all'
    }
}
