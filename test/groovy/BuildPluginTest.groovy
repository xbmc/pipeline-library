import com.lesfurets.jenkins.unit.BasePipelineTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class BuildPluginTest extends BasePipelineTest {
    static final List ALL_PLATFORMS = ['android-armv7', 'android-aarch64', 'ios-aarch64', 'osx-x86_64', 'osx-arm64',
        'tvos-aarch64', 'windows-arm64', 'windows-i686', 'windows-x86_64']

    // Looked up at run time: compiling against it needs workflow-api's classes
    static final Class THROTTLE_JOB_PROPERTY = Class.forName('hudson.plugins.throttleconcurrents.ThrottleJobProperty')

    def script
    List tasks
    List categories
    def triggers
    List slack
    List parameterDefinitions

    @BeforeEach
    void setUp() {
        super.setUp()
        binding.getVariable('env').putAll([JOB_NAME: 'binary-addons/audiodecoder.example/Q', BUILD_NUMBER: '3',
            BUILD_URL: 'https://jenkins/addon/3/'])
        binding.setVariable('params', [:])

        tasks = null
        categories = []
        triggers = null
        slack = []
        parameterDefinitions = null
        helper.registerAllowedMethod('disableResume', [], null)
        helper.registerAllowedMethod('durabilityHint', [String], null)
        helper.registerAllowedMethod('cron', [String]) { String spec -> [cron: spec] }
        helper.registerAllowedMethod('pipelineTriggers', [List]) { t -> triggers = t }
        helper.registerAllowedMethod('pipelineTriggers', [Object]) { t -> triggers = t }
        helper.registerAllowedMethod('parameters', [List]) { List d -> parameterDefinitions = d }
        helper.registerAllowedMethod('booleanParam', [Map]) { Map m -> m }
        helper.registerAllowedMethod('parallel', [Map]) { Map t -> tasks = t.keySet().findAll { it != 'failFast' } as List }
        helper.registerAllowedMethod('slackSend', [Map]) { Map m -> slack << m }

        def descriptor = [getCategories: { categories }, save: {}]
        THROTTLE_JOB_PROPERTY.metaClass.static.fetchDescriptor = { -> descriptor }

        script = loadScript('vars/buildPlugin.groovy')
    }

    @AfterEach
    void tearDown() {
        GroovySystem.metaClassRegistry.removeMetaClass(THROTTLE_JOB_PROPERTY)
    }

    @Test
    void buildsEveryPlatformForTheDevelopmentVersion() {
        script.call(version: 'Q')
        assert tasks == ALL_PLATFORMS
    }

    @Test
    void buildsOnlyThePlatformsAVersionSupports() {
        script.call(version: 'Piers')
        assert tasks == ALL_PLATFORMS
        script.call(version: 'Nexus')
        assert tasks == ALL_PLATFORMS - 'windows-arm64'
        script.call(version: 'Matrix')
        assert tasks == ALL_PLATFORMS - ['osx-arm64', 'windows-arm64']
    }

    @Test
    void defaultsToTheOldestVersion() {
        script.call()
        assert tasks == ALL_PLATFORMS - ['osx-arm64', 'windows-arm64']
    }

    @Test
    void buildsTheGivenPlatforms() {
        script.call(version: 'Q', platforms: ['android-aarch64', 'osx-arm64'])
        assert tasks == ['android-aarch64', 'osx-arm64']
    }

    @Test
    void buildsEveryPlatformWhenOneIsUnknown() {
        script.call(version: 'Q', platforms: ['android-aarch64', 'amiga-m68k'])
        assert tasks == ALL_PLATFORMS
    }

    @Test
    void addsAThrottleCategoryPerPlatformAndVersion() {
        script.call(version: 'Q', platforms: ['android-aarch64', 'osx-arm64'])
        assert categories*.categoryName == ['binary-addons/android-aarch64-Q', 'binary-addons/osx-arm64-Q']
        script.call(version: 'Q', platforms: ['android-aarch64'])
        assert categories.size() == 2
    }

    @Test
    void buildsAndroidInTheAndroidContainer() {
        List nodes = []
        List images = []
        List env = []
        binding.setVariable('docker', [image: { String i -> images << i; [inside: { String a, Closure c -> c() }] }])
        helper.registerAllowedMethod('node', [String, Closure]) { String l, Closure c -> nodes << l; c() }
        helper.registerAllowedMethod('ws', [String, Closure]) { String d, Closure c -> c() }
        helper.registerAllowedMethod('throttle', [List, Closure]) { List c, Closure b -> b() }
        helper.registerAllowedMethod('withEnv', [List, Closure]) { List e, Closure c -> env << e; c() }
        helper.registerAllowedMethod('stage', [String, Closure]) { String n, Closure c -> if (n.startsWith('prepare')) { throw new RuntimeException('stop') }; c() }
        helper.registerAllowedMethod('parallel', [Map]) { Map t -> t.findAll { k, v -> k != 'failFast' }.each { k, v -> v() } }

        script.call(version: 'Q', platforms: ['android-armv7', 'osx-x86_64'])

        assert nodes == ['docker-android || docker-linux', 'osx-x86_64']
        assert images == ['kodi/jenkins/android-build:latest']
        assert env.size() == 1 && 'BUILDTHREADS=6' in env[0] && 'NDK_VERSION=Default' in env[0]
    }

    @Test
    void offersACheckboxPerDeployPlatform() {
        script.call(version: 'Q')
        assert parameterDefinitions*.name == ['DEPLOY_ANDROID_ARMV7', 'DEPLOY_ANDROID_AARCH64', 'DEPLOY_OSX_X86_64',
            'DEPLOY_OSX_ARM64', 'DEPLOY_WINDOWS_ARM64', 'DEPLOY_WINDOWS_I686', 'DEPLOY_WINDOWS_X86_64']
        assert parameterDefinitions.every { it.defaultValue == true }
    }

    private List deployedPlatforms(Map addonParams, Map deployParams = [:]) {
        List stages = []
        binding.setVariable('params', deployParams)
        binding.getVariable('env').putAll([TAG_NAME: '1.0.0-Q', BRANCH_NAME: '1.0.0-Q'])
        binding.setVariable('scm', [:])
        binding.setVariable('BUILDTHREADS', '6')
        binding.setVariable('docker', [image: { String i -> [inside: { String a, Closure c -> c() }] }])
        helper.registerAllowedMethod('parallel', [Map]) { Map t -> t.findAll { k, v -> k != 'failFast' }.each { k, v -> v() } }
        helper.registerAllowedMethod('throttle', [List, Closure]) { List c, Closure b -> b() }
        helper.registerAllowedMethod('node', [String, Closure]) { String l, Closure c -> c() }
        helper.registerAllowedMethod('ws', [String, Closure]) { String d, Closure c -> c() }
        helper.registerAllowedMethod('withEnv', [List, Closure]) { List e, Closure c -> c() }
        helper.registerAllowedMethod('dir', [String, Closure]) { String d, Closure c -> c() }
        helper.registerAllowedMethod('stage', [String, Closure]) { String n, Closure c -> stages << n; c() }
        helper.registerAllowedMethod('checkout', [Map]) { Map m -> [GIT_BRANCH: 'origin/Q', GIT_COMMIT: '0123456789abcdef'] }
        helper.registerAllowedMethod('checkout', [Object]) { o -> [GIT_BRANCH: 'origin/Q', GIT_COMMIT: '0123456789abcdef'] }
        helper.registerAllowedMethod('pwd', []) { '/ws' }
        helper.registerAllowedMethod('isUnix', []) { true }
        helper.registerAllowedMethod('sh', [String]) { }
        helper.registerAllowedMethod('writeFile', [Map]) { }
        helper.registerAllowedMethod('fileExists', [String]) { true }
        helper.registerAllowedMethod('archiveArtifacts', [Map]) { }
        helper.registerAllowedMethod('sshPublisher', [Map]) { }
        helper.registerAllowedMethod('sshPublisherDesc', [Map]) { Map m -> m }
        helper.registerAllowedMethod('sshTransfer', [Map]) { Map m -> m }
        script.call(addonParams)
        return stages.findAll { it.startsWith('deploy (') }.collect { it.substring(8, it.length() - 1) }
    }

    @Test
    void deploysEveryBuiltPlatformWhenTheJenkinsfileHasNoDeployList() {
        assert deployedPlatforms([version: 'Q', platforms: ['android-armv7', 'osx-arm64', 'ios-aarch64']]) ==
            ['android-armv7', 'osx-arm64']
    }

    @Test
    void skipsUntickedPlatformsWhenTheJenkinsfileHasNoDeployList() {
        assert deployedPlatforms([version: 'Q', platforms: ['android-armv7', 'osx-arm64']], [DEPLOY_OSX_ARM64: false]) ==
            ['android-armv7']
    }

    @Test
    void skipsUntickedPlatformsWhenTheJenkinsfileHasADeployList() {
        assert deployedPlatforms([version: 'Q', platforms: ['android-armv7', 'osx-arm64'], deploy: ['android-armv7', 'osx-arm64']],
            [DEPLOY_ANDROID_ARMV7: false]) == ['osx-arm64']
    }

    @Test
    void runsWeeklyOnlyForTheDevelopmentVersionBranch() {
        binding.getVariable('env').BRANCH_NAME = 'Q'
        script.call(version: 'Q')
        assert triggers == [[cron: '@weekly']]
        binding.getVariable('env').BRANCH_NAME = 'Piers'
        script.call(version: 'Q')
        assert triggers == null
    }

    @Test
    void notifiesSlackPerPlatform() {
        script.slackNotifier('FAILURE', 'osx-arm64')
        script.slackNotifier(null, 'windows-x86_64')
        assert slack == [
            [channel: '#buildserver-addons', color: 'danger',
             message: 'binary-addons/audiodecoder.example/Q #3 for osx-arm64 FAILURE (<https://jenkins/addon/3/|Open>)'],
            [channel: '#buildserver-addons', color: 'danger',
             message: 'binary-addons/audiodecoder.example/Q #3 for windows-x86_64 UNKNOWN (<https://jenkins/addon/3/|Open>)'],
        ]
    }
}
