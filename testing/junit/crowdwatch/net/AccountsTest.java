package crowdwatch.net;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.time.LocalDateTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Personal accounts: passwords, the lock, reset codes, sessions, the last administrator, device codes. */
class AccountsTest {
    static final String PW = "correct-horse", NEW_PW = "battery-staple";

    @TempDir Path dir;
    Accounts acc;
    LocalDateTime now = LocalDateTime.of(2026, 12, 16, 10, 0);

    @BeforeEach
    void users() throws Exception {
        acc = new Accounts(dir.resolve("accounts.txt"));
        assertNull(acc.setUser("ada", Accounts.Role.ADMIN, PW));
        assertNull(acc.setUser("olga", Accounts.Role.OPERATOR, PW));
    }

    // ---------------------------------------------------------------- adding users

    @Test
    void aNameIsTwoToFortySafeCharacters() {
        assertNotNull(acc.setUser("x", Accounts.Role.OPERATOR, PW));
        assertNotNull(acc.setUser("has space", Accounts.Role.OPERATOR, PW));
        assertNotNull(acc.setUser("a".repeat(41), Accounts.Role.OPERATOR, PW));
        assertNull(acc.setUser("o.k_name-1", Accounts.Role.OPERATOR, PW));
    }

    @Test
    void aNewUserNeedsARoleAndAPasswordOfAtLeastEightCharacters() {
        assertNotNull(acc.setUser("sam", null, PW));
        assertNotNull(acc.setUser("sam", Accounts.Role.OPERATOR, null));
        assertNotNull(acc.setUser("sam", Accounts.Role.OPERATOR, "1234567"));
        assertNull(acc.setUser("sam", Accounts.Role.OPERATOR, "1234567x"));
    }

    @Test
    void aPasswordThatAnyoneWouldGuessFirstIsRefused() {
        for (String p : new String[] {"Password", "12345678", "aaaaaaaa", "abababab", "CrowdWatch", "olga-van-dam"})
            assertNotNull(acc.setUser("olga-van-dam", Accounts.Role.OPERATOR, p), p);
        assertNotNull(acc.changePassword("olga", PW, "password1", now));
        assertNotNull(acc.login("olga", PW, now), "nothing changed");
    }

    @Test
    void anExistingUserKeepsTheirPasswordWhenOnlyTheRoleChanges() {
        assertNull(acc.setUser("olga", Accounts.Role.OFFICER, null));
        assertEquals(Accounts.Role.OFFICER, acc.user("OLGA").role);
        assertNotNull(acc.login("olga", PW, now));
    }

    // ---------------------------------------------------------------- signing in

    @Test
    void theRightPasswordOpensASessionForThatUser() {
        String token = acc.login("olga", PW, now);
        assertNotNull(token);
        Accounts.Who who = acc.session(token, now);
        assertEquals("olga", who.name);
        assertEquals(Accounts.Role.OPERATOR, who.role);
    }

    @Test
    void aWrongPasswordOrAnUnknownNameIsRefused() {
        assertNull(acc.login("olga", "wrong-password", now));
        assertNull(acc.login("nobody", PW, now));
        assertNull(acc.login(null, PW, now));
    }

    @Test
    void fiveWrongPasswordsLockTheNameEvenAgainstTheRightOne() {
        for (int k = 0; k < 5; k++) assertNull(acc.login("olga", "wrong-password", now));
        assertNull(acc.login("olga", PW, now.plusMinutes(4)));
        assertNotNull(acc.login("olga", PW, now.plusMinutes(6)), "the lock lifts after 5 minutes");
    }

    @Test
    void fourWrongPasswordsDoNotLock() {
        for (int k = 0; k < 4; k++) acc.login("olga", "wrong-password", now);
        assertNotNull(acc.login("olga", PW, now));
    }

    @Test
    void aSessionInUseStillEndsAfterTwelveHours() {
        String token = acc.login("olga", PW, now);
        LocalDateTime t = now;
        // used every 20 minutes, so it never goes idle
        while (t.isBefore(now.plusHours(12).minusMinutes(20))) {
            t = t.plusMinutes(20);
            assertNotNull(acc.session(token, t), "still open at " + t);
        }
        assertNull(acc.session(token, now.plusHours(12).plusMinutes(1)));
    }

    @Test
    void aSessionUnusedForTheIdleTimeEnds() {
        String token = acc.login("olga", PW, now);
        assertNotNull(acc.session(token, now.plusMinutes(Accounts.IDLE_MINUTES - 1)));
        // a background refresh does not count as use
        assertNotNull(acc.session(token, now.plusMinutes(2 * Accounts.IDLE_MINUTES - 2), false));
        assertNull(acc.session(token, now.plusMinutes(2 * Accounts.IDLE_MINUTES - 1)));
    }

    @Test
    void aSessionEndsAtLogout() {
        String other = acc.login("olga", PW, now);
        acc.logout(other);
        assertNull(acc.session(other, now));
        assertNull(acc.session("made-up-token", now));
        assertNull(acc.session(null, now));
    }

    @Test
    void aSwitchedOffUserIsSignedOutAndCannotSignIn() {
        String token = acc.login("olga", PW, now);
        assertNull(acc.setActive("olga", false));
        assertNull(acc.session(token, now));
        assertNull(acc.login("olga", PW, now));
        assertNull(acc.setActive("olga", true));
        assertNotNull(acc.login("olga", PW, now));
    }

    // ---------------------------------------------------------------- the last administrator

    @Test
    void theLastAdministratorCannotBeDemotedOrSwitchedOff() {
        assertNotNull(acc.setUser("ada", Accounts.Role.OFFICER, null));
        assertNotNull(acc.setActive("ada", false));
        assertEquals(Accounts.Role.ADMIN, acc.user("ada").role);
        assertTrue(acc.user("ada").active);
    }

    @Test
    void withASecondAdministratorTheFirstCanBeDemoted() {
        assertNull(acc.setUser("ben", Accounts.Role.ADMIN, PW));
        assertNull(acc.setUser("ada", Accounts.Role.OFFICER, null));
        assertNotNull(acc.setActive("ben", false), "now ben is the last one");
    }

    @Test
    void aSwitchedOffAdministratorDoesNotCountAsTheLastOne() {
        assertNull(acc.setUser("ben", Accounts.Role.ADMIN, PW));
        assertNull(acc.setActive("ben", false));
        assertNotNull(acc.setUser("ada", Accounts.Role.OPERATOR, null));
    }

    @Test
    void anAdministratorAlreadySwitchedOffCanBeSwitchedOffAgain() {
        assertNull(acc.setUser("ben", Accounts.Role.ADMIN, PW));
        assertNull(acc.setActive("ben", false));
        assertNull(acc.setActive("ben", false), "ada is still active, so ben is not the last");
    }

    @Test
    void switchingOnOrOffAnUnknownUserIsRefused() {
        assertNotNull(acc.setActive("nobody", true));
    }

    // ---------------------------------------------------------------- passwords

    @Test
    void changingThePasswordNeedsTheCurrentOneAndSignsOutEverywhere() {
        String token = acc.login("olga", PW, now);
        assertEquals("the current password is wrong", acc.changePassword("olga", "guess-guess", NEW_PW, now));
        assertNull(acc.changePassword("olga", PW, NEW_PW, now));
        assertNull(acc.session(token, now), "the old session ended");
        assertNull(acc.login("olga", PW, now));
        assertNotNull(acc.login("olga", NEW_PW, now));
    }

    @Test
    void aNewPasswordMustBeLongEnough() {
        assertNotNull(acc.changePassword("olga", PW, "short", now));
        assertNotNull(acc.login("olga", PW, now));
        assertNotNull(acc.changePassword("nobody", PW, NEW_PW, now));
    }

    @Test
    void aResetCodeSetsANewPasswordOnce() {
        String code = acc.issueReset("olga", now);
        assertEquals(10, code.length());
        assertNull(acc.resetPassword("olga", " " + code.toLowerCase() + " ", NEW_PW, now.plusMinutes(5)));
        assertNotNull(acc.login("olga", NEW_PW, now));
        assertNotNull(acc.resetPassword("olga", code, "another-one", now.plusMinutes(6)), "used up");
    }

    @Test
    void aResetCodeExpiresAfterThirtyMinutes() {
        String code = acc.issueReset("olga", now);
        String r = acc.resetPassword("olga", code, NEW_PW, now.plusMinutes(Accounts.RESET_MINUTES + 1));
        assertTrue(r.contains("expired"), r);
    }

    @Test
    void aWrongResetCodeCountsTowardsTheLock() {
        String code = acc.issueReset("olga", now);
        for (int k = 0; k < Accounts.MAX_FAILURES; k++)
            assertEquals("wrong reset code", acc.resetPassword("olga", "AAAAAAAAAA", NEW_PW, now));
        String r = acc.resetPassword("olga", code, NEW_PW, now.plusMinutes(1));
        assertEquals("too many wrong attempts from this device: try again in 4 min", r);
    }

    @Test
    void withoutAnIssuedCodeAResetIsRefused() {
        assertNotNull(acc.resetPassword("olga", "AAAAAAAAAA", NEW_PW, now));
        assertNotNull(acc.resetPassword(null, "AAAAAAAAAA", NEW_PW, now));
        assertNull(acc.issueReset("nobody", now));
    }

    // ---------------------------------------------------------------- device codes

    @Test
    void aDeviceCodeActsForItsUnitAndCanBeTypedInLowerCase() {
        String code = acc.issueDevice("A01");
        Accounts.Who who = acc.device(" " + code.toLowerCase() + " ");
        assertEquals("A01", who.unit);
        assertNull(who.role);
        assertTrue(acc.hasDevice("a01"));
        assertNull(acc.device("NOTACODE00"));
        assertNull(acc.device(null));
    }

    @Test
    void aNewDeviceCodeReplacesTheOldOne() {
        String first = acc.issueDevice("A01");
        String second = acc.issueDevice("A01");
        assertNull(acc.device(first));
        assertNotNull(acc.device(second));
    }

    @Test
    void aRevokedDeviceCodeStopsWorking() {
        String code = acc.issueDevice("A01");
        assertTrue(acc.revokeDevice("a01"));
        assertNull(acc.device(code));
        assertFalse(acc.hasDevice("A01"));
        assertFalse(acc.revokeDevice("A01"), "nothing left to revoke");
    }

    // ---------------------------------------------------------------- the file

    @Test
    void usersSessionsAndDeviceCodesSurviveARestart() throws Exception {
        // the fixed test time is long past by the real clock: saving must judge by the time it was given
        String token = acc.login("olga", PW, now);
        String device = acc.issueDevice("A01");
        Accounts again = new Accounts(dir.resolve("accounts.txt"));
        assertNotNull(again.login("olga", PW, now));
        assertEquals("olga", again.session(token, now).name);
        assertEquals("A01", again.device(device).unit);
        assertTrue(again.hasUsers());
    }

    // a phone is lost, its code is cancelled while the disk is full: the answer was "cancelled", and after a restart the code worked
    @Test
    void whatCannotBeSavedIsSaidAndIsSavedAsSoonAsItCanBe() throws Exception {
        java.nio.file.Path file = dir.resolve("accounts.txt");
        String token = acc.login("olga", PW, now), code = acc.issueDevice("A01");
        assertEquals("", acc.notSavedYet());
        java.nio.file.Files.delete(file);
        java.nio.file.Files.createDirectory(file);
        java.nio.file.Files.writeString(file.resolve("x"), "in the way");
        assertTrue(acc.revokeDevice("A01"));
        assertTrue(acc.notSavedYet().startsWith(" NOT SAVED YET: the accounts file could not be written ("), acc.notSavedYet());
        assertTrue(acc.setUser("sam", Accounts.Role.OPERATOR, PW).startsWith("saved in memory, but the accounts file could not be written: "));
        acc.saved.lookEvery = 0;
        assertEquals("olga", acc.session(token, now).name); // the console asks again, and the server tries again
        assertNotEquals("", acc.notSavedYet());
        // what another program has written meanwhile does not bring back what was changed here
        java.nio.file.Files.delete(file.resolve("x"));
        java.nio.file.Files.delete(file);
        java.nio.file.Files.copy(dir.resolve("accounts.txt.copy"), file);
        assertEquals("olga", acc.session(token, now).name);
        assertEquals("", acc.notSavedYet());
        assertNull(acc.device(code));
        Accounts again = new Accounts(file);
        assertNull(again.device(code), "the lost phone stays shut out");
        assertNotNull(again.login("sam", PW, now));
    }

    @Test
    void savingLeavesOutSessionsExpiredOverADayAgoByTheServersClock() throws Exception {
        String old = acc.login("olga", PW, now); // expires 12 hours later
        String fresh = acc.login("olga", PW, now.plusDays(2)); // saved, by a clock two days on
        Accounts again = new Accounts(dir.resolve("accounts.txt"));
        assertNull(again.session(old, now), "a session that expired over a day ago is not kept");
        assertEquals("olga", again.session(fresh, now.plusDays(2)).name);
    }

    @Test
    void theFileNeverHoldsAPasswordOrAUsableToken() throws Exception {
        String token = acc.login("olga", PW, now);
        String device = acc.issueDevice("A01");
        String text = java.nio.file.Files.readString(dir.resolve("accounts.txt"));
        assertFalse(text.contains(PW));
        assertFalse(text.contains(token));
        assertFalse(text.contains(device));
    }
}
