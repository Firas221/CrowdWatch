package crowdwatch.net;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.VenueProfile;
import crowdwatch.ds.AVLTree;
import java.nio.file.Path;
import java.time.LocalDateTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** What an administrator does with users, device codes and two-step sign-in, and what the audit log says about it. */
class AccountsApiTest {
    static final String PW = "correct-horse-battery";

    @TempDir Path dir;
    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    CrowdMonitor m;
    Accounts acc;
    AccountsApi api;
    final Accounts.Who admin = new Accounts.Who("amal", Accounts.Role.ADMIN, null),
            olga = new Accounts.Who("olga", Accounts.Role.OPERATOR, null);

    @BeforeEach void setUp() throws Exception {
        m = new CrowdMonitor(() -> time);
        m.setAutomation(false);
        m.loadVenue(VenueProfile.builtIn("airport"), true);
        acc = new Accounts(dir.resolve("accounts.txt"));
        assertNull(acc.setUser("amal", Accounts.Role.ADMIN, PW));
        ApiServer server = new ApiServer(m, "control");
        server.setAccounts(acc);
        api = new AccountsApi(m, server);
    }

    private String[] call(Accounts.Who who, String endpoint, String... form) {
        AVLTree<String, String> q = new AVLTree<>();
        for (int k = 0; k < form.length; k += 2) q.insert(form[k], form[k + 1]);
        return api.handle(acc, who, endpoint, q, "10.0.0.7");
    }

    private void done(String message, String[] answer) {
        assertEquals("200 {\"ok\":true,\"message\":\"" + message + "\"}", answer[0] + " " + answer[1]);
        assertEquals("true OK: " + message, last());
    }

    private void refused(String message, String[] answer) {
        assertEquals("422 {\"ok\":false,\"message\":\"" + message + "\"}", answer[0] + " " + answer[1]);
        assertEquals("false REFUSED: " + message, last());
    }

    /** The newest audit entry: whether it was done, and what it says. */
    private String last() {
        Accounts.Entry e = acc.recentAudit(1)[0];
        return e.ok + " " + e.summary.substring(Math.max(0, Math.max(e.summary.indexOf("OK: "), e.summary.indexOf("REFUSED: "))));
    }

    @Test void usersAreAddedChangedAndSwitchedOff() {
        done("user olga saved as OPERATOR", call(admin, "POST /api/users", "name", "olga", "role", "operator", "password", PW));
        done("user olga saved as OFFICER", call(admin, "POST /api/users", "name", "olga", "role", "OFFICER"));
        done("user olga saved as OFFICER (switched off)", call(admin, "POST /api/users", "name", "olga", "active", "0"));
        refused("the last administrator cannot be switched off", call(admin, "POST /api/users", "name", "amal", "active", "false"));
        refused("role must be OPERATOR, OFFICER or ADMIN", call(admin, "POST /api/users", "name", "nadia", "role", "BOSS", "password", PW));
        done("user nadia saved as OPERATOR", call(admin, "POST /api/users", "name", "nadia", "role", "OPERATOR", "directory", "1"));
        String all = call(admin, "GET /api/users")[1];
        assertTrue(all.contains("{\"name\":\"olga\",\"role\":\"OFFICER\",\"active\":false,\"twoStep\":false,\"directory\":false}"), all);
        assertTrue(all.contains("{\"name\":\"nadia\",\"role\":\"OPERATOR\",\"active\":true,\"twoStep\":false,\"directory\":true}"), all);
        assertFalse(all.contains(PW) || all.contains("pbkdf2"), "no passwords and no hashes");
    }

    @Test void aPhoneGetsACodeForOneUnit() {
        String[] r = call(admin, "POST /api/devices/code", "unit", "a01");
        assertEquals("200", r[0]);
        String code = r[1].replaceAll(".*\"code\":\"([^\"]+)\".*", "$1");
        assertTrue(r[1].startsWith("{\"ok\":true,\"unit\":\"A01\",\"code\":"), r[1]);
        assertEquals("A01", acc.device(code).unit);
        assertFalse(last().contains(code), "the audit log names the unit, not the code: " + last());
        done("the device code of A01 was cancelled", call(admin, "POST /api/devices/revoke", "unit", "A01"));
        assertNull(acc.device(code), "the phone's code stops working");
        refused("unit A01 has no device code", call(admin, "POST /api/devices/revoke", "unit", "A01"));
        refused("unknown unit X9", call(admin, "POST /api/devices/code", "unit", "X9"));
    }

    @Test void twoStepSignInIsSwitchedOnAndOff() {
        done("user olga saved as OPERATOR", call(admin, "POST /api/users", "name", "olga", "role", "OPERATOR", "password", PW));
        refused("two-step sign-in is not on", call(olga, "POST /api/twostep/off", "code", "123456"));
        String[] r = call(olga, "POST /api/twostep/start");
        String secret = r[1].replaceAll(".*\"secret\":\"([^\"]+)\".*", "$1");
        assertTrue(r[1].contains("otpauth://totp/"), r[1]);
        assertEquals("422", call(olga, "POST /api/twostep/confirm", "code", "000000")[0]);
        done("two-step sign-in is on for olga; from now on a sign-in also needs the app's code",
                call(olga, "POST /api/twostep/confirm", "code", Totp.code(secret, time)));
        assertTrue(call(admin, "GET /api/users")[1].contains("\"name\":\"olga\",\"role\":\"OPERATOR\",\"active\":true,\"twoStep\":true"));
        refused("enter the current code from your app to switch it off", call(olga, "POST /api/twostep/off"));
        time = time.plusMinutes(1); // a code works once
        done("two-step sign-in switched off for olga",
                call(olga, "POST /api/twostep/off", "code", Totp.code(secret, time)));
        assertEquals("422", call(new Accounts.Who("control key", Accounts.Role.ADMIN, null), "POST /api/twostep/start")[0], "for personal users only");
    }

    @Test void aForgottenPasswordGetsACodeThatIsNotLogged() {
        String[] r = call(admin, "POST /api/users/reset", "name", "amal");
        assertEquals("200", r[0]);
        String code = r[1].replaceAll(".*\"code\":\"([^\"]+)\".*", "$1");
        assertTrue(r[1].contains("\"minutes\":" + Accounts.RESET_MINUTES), r[1]);
        String log = call(admin, "GET /api/audit")[1];
        assertTrue(log.contains("reset code issued for amal"), log);
        assertFalse(log.contains(code), "the code itself is a password");
        refused("no such user, or the user signs in with the company directory", call(admin, "POST /api/users/reset", "name", "nobody"));
        String check = call(admin, "GET /api/audit/check")[1];
        assertTrue(check.startsWith("{\"intact\":true,") && check.contains("linked entries checked."), check);
        assertEquals("404", call(admin, "GET /api/users/secrets")[0]);
    }
}
