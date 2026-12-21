import com.lesfurets.jenkins.unit.BasePipelineTest
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertThrows

class BuildKodiTest extends BasePipelineTest {
    def script

    @BeforeEach
    void setUp() {
        super.setUp()
        helper.registerAllowedMethod('error', [String]) { String message -> throw new IllegalArgumentException(message) }
        binding.setVariable('kodiCommon', loadScript('vars/kodiCommon.groovy'))
        script = loadScript('vars/buildKodi.groovy')
    }

    String unknownParameterError(Map buildParams) {
        assertThrows(IllegalArgumentException) { script.call(buildParams) }.message
    }

    // Unknown parameters

    @Test
    void suggestsTheClosestParameter() {
        assert unknownParameterError([platfrom: 'Linux_x86_64']).startsWith(
            "buildKodi: unknown parameter 'platfrom' (did you mean 'platform'?). Valid parameters: platform, ")
    }

    @Test
    void suggestsIgnoringCase() {
        assert unknownParameterError([run_tests: 'true']).contains("'run_tests' (did you mean 'RUN_TESTS'?)")
    }

    @Test
    void listsEveryUnknownParameter() {
        assert unknownParameterError([image: 'x', rendersytem: 'gl', foo: 1]).startsWith(
            "buildKodi: unknown parameter 'rendersytem' (did you mean 'rendersystem'?), 'foo'. ")
    }

    @Test
    void suggestsNothingForADistantName() {
        assert unknownParameterError([compiler: 'clang']).startsWith("buildKodi: unknown parameter 'compiler'. ")
    }

    @Test
    void suggestsNothingThreeEditsAway() {
        assert unknownParameterError([imagexyz: 'x']).startsWith("buildKodi: unknown parameter 'imagexyz'. ")
    }

    @Test
    void suggestsNothingWhenTwoNamesAreEquallyClose() {
        // sdk_path and ndk_path are both one edit away
        assert unknownParameterError([xdk_path: '/x']).startsWith("buildKodi: unknown parameter 'xdk_path'. ")
    }

    @Test
    void handlesKeysThatAreNotStrings() {
        assert unknownParameterError([(42): 'x']).startsWith("buildKodi: unknown parameter '42'. ")
    }

    // Delegation

    @Test
    void passesWasmToBuildWasmWithTheOptionsItKnows() {
        Map given
        helper.registerAllowedMethod('buildWasm', [Map]) { Map m -> given = m }
        script.call(platform: 'Wasm_wasm32', image: 'wasm:2', binary_addons: 'pvr.*', RUN_TESTS: 'true')
        assert given == [image: 'wasm:2', binary_addons: 'pvr.*']
    }

    @Test
    void passesWebosToBuildWebosWithTheOptionsItKnows() {
        Map given
        helper.registerAllowedMethod('buildWebos', [Map]) { Map m -> given = m }
        script.call(platform: 'Linux_webos', image: 'webos:2', cli_path: '/cli', toolchain_path: '/tc', RUN_TESTS: 'true')
        assert given == [image: 'webos:2', cli_path: '/cli', toolchain_path: '/tc']
    }

    @Test
    void passesAndroidToBuildAndroidWithItsArchitecture() {
        Map given
        helper.registerAllowedMethod('buildAndroid', [Map]) { Map m -> given = m }
        script.call(platform: 'Android_arm64', buildthreads: 64, qualityGateThreshold: 6, ndk_version: '21', RUN_TESTS: 'true')
        assert given == [arch: 'arm64', buildthreads: 64, qualityGateThreshold: 6, ndk_version: '21']
    }

    @Test
    void passesLinuxToBuildLinuxWithItsArchitecture() {
        Map given
        helper.registerAllowedMethod('buildLinux', [Map]) { Map m -> given = m }
        script.call(platform: 'Linux_arm64', rendersystem: 'gles', image: 'linux:1', qualityGateThreshold: 5, cli_path: '/cli')
        assert given == [arch: 'arm64', rendersystem: 'gles', image: 'linux:1', qualityGateThreshold: 5]
    }

    @Test
    void rejectsAPlatformItDoesNotBuild() {
        assert unknownParameterError([platform: 'Ubuntu-ppa']).startsWith("buildKodi: unknown platform 'Ubuntu-ppa'")
    }
}
