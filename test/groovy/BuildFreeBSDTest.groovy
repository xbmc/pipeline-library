import com.lesfurets.jenkins.unit.BasePipelineTest
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class BuildFreeBSDTest extends BasePipelineTest {
    def script
    Map params = [:]
    List scripts = []
    List checkouts = []
    List workspaces = []
    List junit = []
    List issues = []
    Map discarder
    List definitions
    boolean testResults = false
    String failOn

    @BeforeEach
    void setUp() {
        super.setUp()
        binding.getVariable('env').putAll([JOB_BASE_NAME: 'FreeBSD-pipeline', BUILD_NUMBER: '7'])
        binding.setVariable('params', params)

        helper.registerAllowedMethod('properties', [List], null)
        helper.registerAllowedMethod('buildDiscarder', [Object], null)
        helper.registerAllowedMethod('logRotator', [Map]) { Map m -> discarder = m }
        helper.registerAllowedMethod('parameters', [List]) { List d -> definitions = d }
        helper.registerAllowedMethod('choice', [Map]) { Map m -> m + [type: 'choice'] }
        helper.registerAllowedMethod('string', [Map]) { Map m -> m + [type: 'string'] }
        helper.registerAllowedMethod('booleanParam', [Map]) { Map m -> m + [type: 'boolean'] }
        helper.registerAllowedMethod('ws', [String, Closure]) { String d, Closure body -> workspaces << d; body() }
        helper.registerAllowedMethod('retry', [Integer, Closure]) { Integer n, Closure body -> body() }
        helper.registerAllowedMethod('checkout', [Map]) { Map m -> checkouts << m; [GIT_COMMIT: '0123456789abcdef'] }
        helper.registerAllowedMethod('sh', [String]) { String s ->
            scripts << s
            if (failOn && s.contains(failOn)) {
                throw new Exception("script returned exit code 2")
            }
        }
        helper.registerAllowedMethod('fileExists', [String]) { String f -> f == 'gtestresults.xml' && testResults }
        helper.registerAllowedMethod('junit', [Map]) { Map m -> junit << m }
        helper.registerAllowedMethod('archiveArtifacts', [Map], null)
        helper.registerAllowedMethod('clang', [], { -> 'clang' })
        helper.registerAllowedMethod('includeFile', [String]) { String f -> "include:${f}".toString() }
        helper.registerAllowedMethod('recordIssues', [Map]) { Map m -> issues << m }

        script = loadScript('vars/buildFreeBSD.groovy')
    }

    @Test
    void runsTheFreestyleJobsStepsWithBash() {
        script.call()
        assert scripts.every { it.startsWith('#!/usr/local/bin/bash\n') }
        assert scripts.collect { (it =~ /buildsteps\/freebsd\/([\w-]+)/)[0][1] } ==
            ['prepare-depends', 'configure-depends', 'make-depends', 'prepare-xbmc', 'configure-xbmc', 'make-xbmc',
             'run-tests']
        assert scripts[6].contains('if [ "${RUN_TESTS}" == "true" ]')
    }

    @Test
    void declaresTheFreestyleJobsParameters() {
        script.call()
        assert definitions.collect { [it.name, it.type, it.defaultValue] } == [
            ['Configuration', 'choice', null], ['Revision', 'string', 'master'], ['UPLOAD_RESULT', 'boolean', false],
            ['GITHUB_REPO', 'string', 'xbmc'], ['RUN_TESTS', 'boolean', true], ['BUILD_BINARY_ADDONS', 'boolean', false],
            ['ADDONS', 'string', 'all']]
        assert discarder == [numToKeepStr: '10', artifactNumToKeepStr: '15']
    }

    @Test
    void checksOutTheRevisionFromTheRepository() {
        params.putAll([GITHUB_REPO: 'lrusak', Revision: 'my-branch'])
        script.call()
        assert checkouts[0].branches == [[name: 'my-branch']]
        assert checkouts[0].userRemoteConfigs[0].url == 'https://github.com/lrusak/xbmc.git'
        assert binding.getVariable('currentBuild').displayName == 'lrusak-my-branch-0123456-#7'
        assert workspaces == []
    }

    @Test
    void buildsReleaseBranchesInTheirOwnWorkspace() {
        params.putAll([GITHUB_REPO: 'xbmc', Revision: 'Omega'])
        script.call()
        assert workspaces == ['workspace/FreeBSD-pipeline-Omega']
        assert script.workspaceSuffix('lrusak', 'Omega') == ''
    }

    @Test
    void publishesTestResultsAndGatesWarnings() {
        testResults = true
        script.call()
        assert junit == [[testResults: 'gtestresults.xml', checksName: 'Tests']]
        assert issues.size() == 1
        assert issues[0].filters == ['include:xbmc/.*']
        assert issues[0].qualityGates == [[threshold: 2, type: 'TOTAL', criticality: 'FAILURE']]
    }

    @Test
    void publishesTestResultsButNotWarningsWhenAStepFails() {
        testResults = true
        failOn = 'run-tests'
        try {
            script.call()
            assert false
        } catch (Exception e) {
            assert e.message == 'script returned exit code 2'
        }
        assert junit.size() == 1
        assert issues.isEmpty()
    }

    @Test
    void stopsAtTheFirstFailedStep() {
        failOn = 'make-xbmc'
        try {
            script.call()
        } catch (Exception e) {
        }
        assert !scripts.any { it.contains('run-tests') }
        assert junit.isEmpty()
    }
}
