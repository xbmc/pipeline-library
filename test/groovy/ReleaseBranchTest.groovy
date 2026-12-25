import com.lesfurets.jenkins.unit.BasePipelineTest
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class ReleaseBranchTest extends BasePipelineTest {
    def script
    // Commits on top of each branch, by the head compared
    Map<String, Map> ahead = [:]
    List<String> heads = []

    @BeforeEach
    void setUp() {
        super.setUp()
        binding.getVariable('currentBuild').putAll([rawBuild: null])
        script = loadScript('vars/releaseBranch.groovy')
        script.metaClass.aheadBy = { Object build, String base, String head ->
            heads << head
            Map counts = ahead[head]
            if (counts == null) {
                throw new IOException('Not Found')
            }
            counts[base]
        }
    }

    @Test
    void namesTheReleaseBranchWithTheFewestCommitsOnTopOfIt() {
        ahead['ksooo:shield.p'] = [master: 1036, Piers: 51, Omega: 8746, Nexus: 12485]
        assert script.call('ksooo', 'shield.p') == 'Piers'
    }

    @Test
    void namesNoBranchForOneBasedOnMaster() {
        ahead['lrusak:fix'] = [master: 3, Piers: 700, Omega: 8000, Nexus: 12000]
        assert script.call('lrusak', 'fix') == ''
    }

    @Test
    void prefersMasterOnATie() {
        ahead['lrusak:old'] = [master: 40, Piers: 40, Omega: 9000, Nexus: 12000]
        assert script.call('lrusak', 'old') == ''
    }

    @Test
    void comparesARevisionOfXbmcWithoutAnOwner() {
        ahead['some-branch'] = [master: 9, Piers: 3, Omega: 8000, Nexus: 12000]
        assert script.call('xbmc', 'some-branch') == 'Piers'
        assert heads.unique() == ['some-branch']
    }

    @Test
    void asksNothingForTheBranchesThemselves() {
        assert script.call('xbmc', 'Piers') == 'Piers'
        assert script.call('xbmc', 'master') == ''
        assert heads.isEmpty()
    }

    @Test
    void givesNullWhenTheBaseCantBeTold() {
        assert script.call('lrusak', 'gone') == null
    }
}
