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
        helper.registerAllowedMethod('buildLinux', [Map]) { Map m -> args = m }
        // buildLinux's own list, so a Jenkinsfile can't pass a key buildLinux would reject
        validParams = Eval.me(new File('vars/buildLinux.groovy').text.find(/(?s)validateParams\('buildLinux', config, (\[.*?\])\)/) { it[1] })
    }

    Map load(String job) {
        args = null
        runScript("${job}/Jenkinsfile")
        assert validParams.containsAll(args.keySet())
        return args
    }

    @Test
    void buildsEachLinuxVariantInItsOwnJob() {
        assert load('linux-x86_64-gl').subMap(['arch', 'rendersystem']) == [arch: 'x86_64', rendersystem: 'gl']
        assert load('linux-x86_64-gles').subMap(['arch', 'rendersystem']) == [arch: 'x86_64', rendersystem: 'gles']
        assert load('linux-arm64-gles').subMap(['arch', 'rendersystem']) == [arch: 'arm64', rendersystem: 'gles']
        assert load('linux-arm-gles').subMap(['arch', 'rendersystem']) == [arch: 'arm', rendersystem: 'gles']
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
