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
    error "buildKodi: unknown platform '${platform}'. Valid platforms: Android_arm, Android_arm64, Android_x86, " +
        'Linux_x86_64, Linux_arm, Linux_arm64, Linux_webos, Wasm_wasm32'
}

def addonStatusBadge(pathesSuccess, pathesFailure) {

    println '#------------- BINARY ADDON STATUS ----------------#'
    if (fileExists(pathesSuccess)) {
        addonsOk = readFile file: pathesSuccess
        println 'addonsSucceeded: ' + addonsOk
        manager.listener.logger.println 'GROOVY: binary addons succeeded marker exists!'
        summary = manager.createSummary('accept.png')
        summary.appendText('<h1>The following binary addons were built successfully:</h1><ul>', false)
        addonsOk.split('\n').each {
            line -> summary.appendText('<li><b>' + line + '</b></li>', false)
        }
        summary.appendText('</ul>', false)
    } else {
        println "addon status file ${pathesSuccess} not found"
    }

    if (fileExists(pathesFailure)) {
        addonsFailed = readFile file: pathesFailure
        println 'addonsFailed: ' + addonsFailed
        manager.listener.logger.println 'GROOVY: binary addons failed marker exists!'
        manager.addWarningBadge('Build of binary addons failed.')
        summary = manager.createSummary('warning.gif')
        summary.appendText('<h1>Build of binary addons failed. This is treated as non-fatal. Following addons failed to build:</h1><ul>', false, false, false, 'red')
        addonsFailed.split('\n').each {
            line -> summary.appendText('<li><b>' + line + '</b></li>', false)
        }
        summary.appendText('</ul>', false)
        manager.buildUnstable()
    } else {
        println 'addonsFailed: none'
    }
    println '#--------------------------------------------------#'
}

@NonCPS
def isNdk21(defenv) {
    try {
        def ndk_matcher = defenv =~ /DEFAULT_NDK_VERSION="(\S\S)\S"/
        def default_ndk = ndk_matcher[0][1]
        println "default_ndk: ${default_ndk}"
        if (env.NDK_VERSION != "" && default_ndk == '21') {
            println 'Detected NDK 21 branch'
            return true
        }
    }
    catch (error) {
        println "Error reading default NDK from tools/buildsteps/defaultenv: ${error}"
    }
    return false
}
