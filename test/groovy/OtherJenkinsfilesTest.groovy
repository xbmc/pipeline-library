import com.lesfurets.jenkins.unit.BasePipelineTest
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class OtherJenkinsfilesTest extends BasePipelineTest {
    Map args

    @BeforeEach
    void setUp() {
        super.setUp()
        helper.registerAllowedMethod('library', [String], null)
        ['buildWasm', 'buildWebos', 'buildAndroid'].each { name ->
            helper.registerAllowedMethod(name, [Map]) { Map m -> args = m }
            helper.registerAllowedMethod(name, []) { args = [:] }
        }
    }

    List validParams(String library) {
        Eval.me(new File("vars/${library}.groovy").text.find(/(?s)validateParams\('${library}', config,\s*(\[.*?\])\)/) { it[1] })
    }

    @Test
    void buildsWasmWithItsDefaults() {
        runScript('wasm/Jenkinsfile')
        assert args == [:]
    }

    @Test
    void keepsTheWebosJobsSettings() {
        runScript('webos/Jenkinsfile')
        assert validParams('buildWebos').containsAll(args.keySet())
        assert args == [image: 'localhost/kodi/jenkins/webos-arm:1.4', binary_addons: 'peripheral.joystick inputstream.* pvr.*',
                        qualityGateThreshold: 50]
    }

    @Test
    void buildsEachAndroidArchitectureInItsOwnJob() {
        ['arm', 'arm64', 'x86', 'x86_64'].each { arch ->
            runScript("android-${arch}/Jenkinsfile")
            assert validParams('buildAndroid').containsAll(args.keySet())
            assert args == [arch: arch, buildthreads: 64, qualityGateThreshold: 6]
        }
    }
}
