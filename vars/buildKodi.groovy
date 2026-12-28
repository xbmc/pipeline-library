def call(Map buildParams = [:]) {
    def validParams = [
        'platform', 'rendersystem', 'toolchain_path', 'ndk_version', 'sdk_path',
        'ndk_path', 'image', 'binary_addons', 'buildthreads', 'addons',
        'RUN_TESTS', 'qualityGateThreshold', 'FILTER_TESTS', 'cli_path'
    ]
    kodiCommon.validateParams('buildKodi', buildParams, validParams)

    String platform = buildParams.platform
    if (platform?.startsWith('Android_')) {
        return buildAndroid([arch: platform - 'Android_'] +
            buildParams.subMap(['image', 'binary_addons', 'buildthreads', 'addons', 'qualityGateThreshold', 'ndk_version',
                                'sdk_path', 'ndk_path']))
    }
    if (platform == 'Linux_webos') {
        return buildWebos(buildParams.subMap(['image', 'binary_addons', 'buildthreads', 'addons', 'qualityGateThreshold',
                                              'toolchain_path', 'cli_path']))
    }
    if (platform == 'Wasm_wasm32') {
        return buildWasm(buildParams.subMap(['image', 'binary_addons', 'buildthreads', 'addons', 'qualityGateThreshold']))
    }
    if (platform in ['Linux_x86_64', 'Linux_arm', 'Linux_arm64']) {
        return buildLinux([arch: platform - 'Linux_'] +
            buildParams.subMap(['rendersystem', 'toolchain_path', 'image', 'binary_addons', 'buildthreads', 'addons',
                                'RUN_TESTS', 'qualityGateThreshold', 'FILTER_TESTS']))
    }
    error "buildKodi: unknown platform '${platform}'. Valid platforms: Android_arm, Android_arm64, Android_x86, Android_x86_64, " +
        'Linux_x86_64, Linux_arm, Linux_arm64, Linux_webos, Wasm_wasm32'
}
