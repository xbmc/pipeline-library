import com.lesfurets.jenkins.unit.declarative.DeclarativePipelineTest
import com.lesfurets.jenkins.unit.declarative.ParametersDeclaration
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class ConflictCheckerTest extends DeclarativePipelineTest {
    def script
    Map params = [:]
    List checkouts = []
    List triggered = []
    List messages = []
    // What was changed on GitHub, in order
    List changes = []
    List prs = []
    // The answers GitHub gives about each pull request, the last one for good
    Map<Integer, List> answers = [:]
    Map<Integer, Integer> asked = [:]
    int waits = 0

    @BeforeEach
    void setUp() {
        super.setUp()
        binding.setVariable('params', params)
        ParametersDeclaration.metaClass.booleanParam = { Map m -> }

        helper.registerAllowedMethod('buildDiscarder', [Object], null)
        helper.registerAllowedMethod('disableConcurrentBuilds', [], null)
        helper.registerAllowedMethod('logRotator', [Map], null)
        helper.registerAllowedMethod('skipDefaultCheckout', [], null)
        helper.registerAllowedMethod('timeout', [Map], null)
        helper.registerAllowedMethod('githubPush', []) { triggered << 'githubPush' }
        helper.registerAllowedMethod('checkout', [Map]) { Map m -> checkouts << m }
        helper.registerAllowedMethod('echo', [String]) { String m -> messages << m }
        helper.registerAllowedMethod('sleep', [Map]) { Map m -> if (m.time == 4) { waits++ } }
        binding.getVariable('currentBuild').putAll([rawBuild: null])
        script = loadScript('vars/conflictChecker.groovy')
        script.metaClass.openPullRequests = { Object build -> prs }
        script.metaClass.mergeable = { Object build, int number ->
            int n = asked.get(number, 0)
            asked[number] = n + 1
            List said = answers[number]
            said[Math.min(n, said.size() - 1)]
        }
        script.metaClass.addLabel = { Object build, int number, String label -> changes << "label ${number} ${label}".toString() }
        script.metaClass.comment = { Object build, int number, String text -> changes << "comment ${number} ${text}".toString() }
    }

    @AfterEach
    void restoreDeclarations() {
        GroovySystem.metaClassRegistry.removeMetaClass(ParametersDeclaration)
    }

    void pr(int number, Object mergeable, List labels = []) {
        prs << [number: number, title: "Change ${number}".toString(), author: 'author', labels: labels]
        answers[number] = mergeable instanceof List ? mergeable : [mergeable]
    }

    @Test
    void runsOnAPushToXbmc() {
        script.call()
        assert triggered == ['githubPush']
        assert checkouts.size() == 1
        assert checkouts[0].userRemoteConfigs*.url == ['https://github.com/xbmc/xbmc.git']
        assert checkouts[0].branches*.name == ['*/master']
    }

    @Test
    void takesAnyExecutorForTheCheckoutOnly() {
        script.call()
        List agents = helper.callStack.findAll { it.methodName == 'echo' }
            .collect { it.args[0].toString() }.findAll { it.startsWith('Executing on') }
        assert agents == ['Executing on agent [label:none]', 'Executing on agent [label:any]']
    }

    @Test
    void labelsAndCommentsOnAPullRequestThatDoesNotMerge() {
        pr(1, false)
        pr(2, true)
        script.call()
        assert changes == ['label 1 Rebase needed', 'comment 1 @author this needs a rebase']
    }

    @Test
    void asksNothingAboutAPullRequestAlreadyLabelled() {
        pr(1, false, ['Type: Fix', 'Rebase needed'])
        script.call()
        assert asked.isEmpty()
        assert changes.isEmpty()
    }

    @Test
    void asksAgainUntilGitHubKnows() {
        pr(1, [null, null, false])
        script.call()
        assert asked[1] == 3
        assert waits == 2
        assert changes[0] == 'label 1 Rebase needed'
    }

    @Test
    void leavesAPullRequestGitHubNeverAnswersFor() {
        pr(1, null)
        pr(2, false)
        script.call()
        assert asked[1] == 16
        assert changes == ['label 2 Rebase needed', 'comment 2 @author this needs a rebase']
    }

    @Test
    void changesNothingOnADryRun() {
        params.DRY_RUN = 'true'
        pr(1, false)
        script.call()
        assert changes.isEmpty()
        assert 'Would label PR#1 and comment: @author this needs a rebase' in messages
    }
}
