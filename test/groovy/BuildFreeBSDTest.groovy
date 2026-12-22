import com.lesfurets.jenkins.unit.declarative.AgentDeclaration
import com.lesfurets.jenkins.unit.declarative.DeclarativePipelineTest
import com.lesfurets.jenkins.unit.declarative.ParametersDeclaration
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class BuildFreeBSDTest extends DeclarativePipelineTest {
    def script
    def common
    Map params = [:]
    List scripts = []
    int oneAtATime = 0
    List checkouts = []
    List workspaces = []
    List junit = []
    int failures = 0
    List issues = []
    Map discarder
    List definitions = []
    boolean testResults = false
    List stagesRun = []
    String failOn

    @BeforeEach
    void setUp() {
        super.setUp()
        helper.registerAllowedMethod('releaseBranch', [String, String]) { String repo, String revision -> null }
        TrackedBuild.install(binding)
        helper.registerAllowedMethod('stage', [String, Closure]) { String n, Closure c -> stagesRun << n; c() }
        common = loadScript('vars/platformCommon.groovy')
        binding.setVariable('platformCommon', common)
        binding.getVariable('env').putAll([JOB_BASE_NAME: 'FreeBSD-pipeline', BUILD_NUMBER: '7', WORKSPACE: '/ws'])
        binding.setVariable('params', params)

        // The library's declarative pipeline doesn't call these for us: record what it declares
        ParametersDeclaration.metaClass.choice = { Map m -> definitions << m + [type: 'choice'] }
        ParametersDeclaration.metaClass.string = { Map m -> definitions << m + [type: 'string'] }
        ParametersDeclaration.metaClass.booleanParam = { Map m -> definitions << m + [type: 'boolean'] }
        AgentDeclaration.metaClass.customWorkspace = { String w -> workspaces << w }

        helper.registerAllowedMethod('buildDiscarder', [Object], null)
        helper.registerAllowedMethod('disableConcurrentBuilds', [], { -> oneAtATime++ })
        helper.registerAllowedMethod('logRotator', [Map]) { Map m -> discarder = m }
        helper.registerAllowedMethod('retry', [Integer, Closure]) { Integer n, Closure body -> body() }
        helper.registerAllowedMethod('checkout', [Map]) { Map m -> checkouts << m; [GIT_COMMIT: '0123456789abcdef'] }
        helper.registerAllowedMethod('sh', [String]) { String s ->
            scripts << s
            if (failOn && s.contains(failOn)) {
                throw new Exception("script returned exit code 2")
            }
        }
        helper.registerAllowedMethod('fileExists', [String]) { String f -> f == 'gtestresults.xml' && testResults }
        helper.registerAllowedMethod('junit', [Map]) { Map m -> junit << m; [failCount: failures] }
        helper.registerAllowedMethod('archiveArtifacts', [Map], null)
        helper.registerAllowedMethod('clang', [], { -> 'clang' })
        helper.registerAllowedMethod('includeFile', [String]) { String f -> "include:${f}".toString() }
        helper.registerAllowedMethod('excludeFile', [String]) { String f -> "exclude:${f}".toString() }
        helper.registerAllowedMethod('recordIssues', [Map]) { Map m -> issues << m }

        script = loadScript('vars/buildFreeBSD.groovy')
    }

    @AfterEach
    void restoreDeclarations() {
        GroovySystem.metaClassRegistry.removeMetaClass(ParametersDeclaration)
        GroovySystem.metaClassRegistry.removeMetaClass(AgentDeclaration)
    }

    @Test
    void runsTheFreestyleJobsStepsWithBash() {
        params.RUN_TESTS = true
        script.call()
        assert scripts.every { it.startsWith('#!/usr/local/bin/bash\n') }
        assert scripts.collect { (it =~ /buildsteps\/freebsd\/([\w-]+)/)[0][1] } ==
            ['prepare-depends', 'configure-depends', 'make-depends', 'prepare-xbmc', 'configure-xbmc', 'make-xbmc',
             'run-tests']
        assert scripts[4].contains('if [ "${RUN_TESTS}" == "true" ]')
    }

    @Test
    void declaresTheFreestyleJobsParameters() {
        script.call()
        assert definitions.collect { [it.name, it.type, it.defaultValue] } == [
            ['Configuration', 'choice', null], ['Revision', 'string', 'master'], ['GITHUB_REPO', 'string', 'xbmc'],
            ['BUILD_BINARY_ADDONS', 'boolean', false], ['ADDONS', 'string', 'all'], ['RUN_TESTS', 'boolean', true],
            ['UPLOAD_RESULT', 'boolean', false]]
        assert discarder == [daysToKeepStr: '7', numToKeepStr: '35', artifactNumToKeepStr: '20']
    }

    @Test
    void checksOutTheRevisionFromTheRepository() {
        params.putAll([GITHUB_REPO: 'lrusak', Revision: 'my-branch'])
        script.call()
        assert checkouts[0].branches == [[name: 'my-branch']]
        assert checkouts[0].userRemoteConfigs[0].url == 'https://github.com/lrusak/xbmc.git'
        assert binding.getVariable('currentBuild').displayName == 'lrusak-my-branch-0123456-#7'
        assert checkouts[0].extensions[0].subMap(['reference', 'timeout', 'honorRefspec']) ==
            [reference: '/ws/../kodi', timeout: 60, honorRefspec: true]
        // An empty custom workspace leaves the node's own workspace in use
        assert workspaces == ['']
    }

    @Test
    void buildsReleaseBranchesInTheirOwnWorkspace() {
        params.putAll([GITHUB_REPO: 'xbmc', Revision: 'Omega'])
        script.call()
        assert workspaces == ['workspace/FreeBSD-pipeline_Omega']
        assert common.workspaceSuffix('lrusak', 'Omega', null, null) == ''
        assert common.workspaceSuffix('xbmc', 'PR1', 'xbmc/xbmc', 'Piers') == '_Piers'
        assert common.workspaceSuffix('xbmc', 'PR1', 'xbmc/xbmc', 'master') == ''
    }

    @Test
    void publishesTestResultsAndGatesWarnings() {
        testResults = true
        params.RUN_TESTS = true
        script.call()
        assert junit == [[testResults: 'gtestresults.xml', checksName: 'Tests']]
        assert issues.size() == 1
        assert issues[0].filters == ['include:xbmc/.*', 'exclude:.*/tools/depends/.*']
        assert issues[0].qualityGates == [[threshold: 2, type: 'TOTAL', criticality: 'FAILURE']]
    }

    @Test
    void failsTheBuildWithoutWarningsWhenATestFailed() {
        testResults = true
        failures = 3
        params.RUN_TESTS = true
        script.call()
        assert binding.getVariable('currentBuild').result == 'FAILURE'
        assert issues.isEmpty()
    }

    @Test
    void doesNotGateWarningsWhenTheBuildFailed() {
        binding.getVariable('currentBuild').currentResult = 'FAILURE'
        script.publishResults()
        assert issues.isEmpty()
    }

    @Test
    void publishesNoTestResultsWhenTheTestsAreNotRun() {
        testResults = true
        script.call()
        assert junit.isEmpty()
    }

    @Test
    void runsTheStagesInTheUnifiedOrderAndSkipsTheTestsWhenNotAsked() {
        script.call()
        assert stagesRun == ['Checkout', 'Prepare', 'Depends', 'Build']
        stagesRun.clear()
        params.RUN_TESTS = true
        script.call()
        assert stagesRun == ['Checkout', 'Prepare', 'Depends', 'Build', 'Tests']
    }

    @Test
    void readsRunTestsAsAStringWhenTheJobHasNoParametersYet() {
        params.RUN_TESTS = 'false'
        script.call()
        assert stagesRun == ['Checkout', 'Prepare', 'Depends', 'Build']
        stagesRun.clear()
        params.RUN_TESTS = 'true'
        script.call()
        assert stagesRun == ['Checkout', 'Prepare', 'Depends', 'Build', 'Tests']
    }

    @Test
    void buildsOneAtATime() {
        script.call()
        assert oneAtATime == 1
    }

    @Test
    void stopsAtTheFirstFailedStep() {
        params.RUN_TESTS = true
        failOn = 'make-xbmc'
        try {
            script.call()
        } catch (Exception e) {
        }
        assert !scripts.any { it.contains('run-tests') }
        assert junit.isEmpty()
    }
}
