package crowdwatch.net;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.VenueProfile;
import crowdwatch.ds.AVLTree;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;

/** What each kind of caller may do: the rights table of the API at its edges, one rule a test. */
class SignInTest {
    private final CrowdMonitor m = monitor();
    private final SignIn signIn = new SignIn(m, new ApiServer(m, "control"), "control", "scout");

    private static CrowdMonitor monitor() {
        LocalDateTime t = LocalDateTime.of(2026, 12, 16, 10, 0);
        CrowdMonitor m = new CrowdMonitor(() -> t);
        m.setAutomation(false);
        m.loadVenue(VenueProfile.builtIn("airport"), true);
        return m;
    }

    private static Accounts.Who user(String name, Accounts.Role role) {
        return new Accounts.Who(name, role, null);
    }

    private String permit(Accounts.Who who, String endpoint) {
        return signIn.permit(who, endpoint, new AVLTree<>());
    }

    @Test
    void anOperatorReadsEverythingButTheAuditLogAndReports() {
        Accounts.Who op = user("olga", Accounts.Role.OPERATOR);
        assertNull(permit(op, "GET /api/areas"));
        assertNull(permit(op, "GET /api/incidents"));
        assertNotNull(permit(op, "GET /api/audit"), "the audit log needs an officer");
        assertNotNull(permit(op, "GET /api/report"));
    }

    @Test
    void anOperatorChangesCountsAndIncidentsButNotTheVenueSettings() {
        Accounts.Who op = user("olga", Accounts.Role.OPERATOR);
        assertNull(permit(op, "POST /api/occupancy"));
        assertNull(permit(op, "POST /api/incidents"));
        assertNull(permit(op, "POST /api/escalate"));
        String refused = permit(op, "POST /api/evacuate");
        assertEquals("your role OPERATOR cannot use POST /api/evacuate (needs OFFICER)", refused);
    }

    @Test
    void anOfficerHasTheOperatorsRightsAndTheAuditLogButNotTheAdministrators() {
        Accounts.Who officer = user("omar", Accounts.Role.OFFICER);
        assertNull(permit(officer, "POST /api/occupancy"));
        assertNull(permit(officer, "POST /api/evacuate"));
        assertNull(permit(officer, "GET /api/audit"));
        assertEquals("your role OFFICER cannot use GET /api/users (needs ADMIN)", permit(officer, "GET /api/users"));
        assertNotNull(permit(officer, "POST /api/privacy/erase"));
        assertNull(permit(user("ada", Accounts.Role.ADMIN), "POST /api/privacy/erase"));
    }

    @Test
    void aSignedInUserAlwaysActsInTheirOwnName() {
        AVLTree<String, String> q = new AVLTree<>();
        q.insert("officer", "Someone Else");
        assertNull(signIn.permit(user("omar", Accounts.Role.OFFICER), "POST /api/checkin", q));
        assertEquals("omar", q.search("officer"), "a typed name is replaced by the user's own");
    }

    @Test
    void aUserWhoMustSetUpTwoStepSignInCanDoOnlyThat() {
        Accounts.Who first = new Accounts.Who("newbie", Accounts.Role.OFFICER, null, true);
        assertEquals(SignIn.SET_UP_FIRST, permit(first, "GET /api/areas"));
        assertNull(permit(first, "POST /api/twostep/start"));
        assertNull(permit(first, "POST /api/password"));
    }

    @Test
    void theScoutKeyReachesOnlyWhatAScoutDeviceNeeds() {
        Accounts.Who scout = new Accounts.Who("scout key", null, null);
        assertNull(permit(scout, "GET /api/unit"));
        assertNull(permit(scout, "POST /api/sos"));
        assertEquals("a scout device cannot use GET /api/areas", permit(scout, "GET /api/areas"));
        assertNotNull(permit(scout, "POST /api/evacuate"));
    }

    @Test
    void aDeviceCodeActsOnlyForItsOwnUnitAndItsOwnTasks() {
        Accounts.Who a01 = new Accounts.Who("A01 phone", null, "A01");
        AVLTree<String, String> q = new AVLTree<>();
        q.insert("unit", "A05");
        q.insert("officer", "Someone");
        assertNull(signIn.permit(a01, "POST /api/sos", q));
        assertEquals("A01", q.search("unit"), "the device's own unit, whatever it sent");
        assertNull(q.search("officer"));

        assertTrue(m.reportIncident("MEDICAL", "DUTYFREE-1", "fell", "", null).ok);
        int id = m.nextIncidentId() - 1;
        String unit = m.findIncident(id).unitId;
        assertNotEquals("A01", unit, "the nearest medic is not A01");
        AVLTree<String, String> other = new AVLTree<>();
        other.insert("id", String.valueOf(id));
        String refused = signIn.permit(a01, "POST /api/resolve", other);
        assertEquals("this device belongs to A01 and can only act on its own tasks", refused);
        AVLTree<String, String> own = new AVLTree<>();
        own.insert("id", String.valueOf(id));
        assertNull(signIn.permit(new Accounts.Who(unit + " phone", null, unit), "POST /api/resolve", own));
    }

    @Test
    void theControlKeyCallerIsAnAdministrator() {
        assertTrue(SignIn.SYSTEM.atLeast(Accounts.Role.ADMIN));
        AVLTree<String, String> q = new AVLTree<>();
        q.insert("officer", "Typed Name");
        assertNull(signIn.permit(SignIn.SYSTEM, "POST /api/evacuate", q));
        assertEquals("Typed Name", q.search("officer"), "with the control key the typed name stands");
    }
}
