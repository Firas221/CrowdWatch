package crowdwatch.net;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.VenueProfile;
import crowdwatch.util.WallTime;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Signing in when somebody means harm or something is broken: guessing, codes used twice, a company directory that hangs,
 * a damaged accounts file, a slow disk. Nobody else may be locked out or held up, and the server never opens by itself.
 */
class SignInLimitsTest {
    static final String PW = "correct-horse", DESK = "10.0.0.5", STRANGER = "10.0.0.66";

    @TempDir Path dir;
    Accounts acc;
    LocalDateTime now = LocalDateTime.of(2026, 12, 16, 10, 0);

    @BeforeEach
    void users() throws Exception {
        acc = new Accounts(dir.resolve("accounts.txt"));
        assertNull(acc.setUser("ada", Accounts.Role.ADMIN, PW));
        assertNull(acc.setUser("omar", Accounts.Role.OPERATOR, PW));
    }

    @AfterEach
    void settings() {
        System.clearProperty("crowdwatch.ldapUrl");
    }

    private Accounts.Login login(String name, String password, String device) {
        return acc.login(name, password, null, now, device);
    }

    // ---------------------------------------------------------------- guessing

    // five wrong passwords from anywhere locked the administrator out, again and again
    @Test
    void aStrangerWhoGuessesLocksOnlyThemselvesOut() {
        for (int k = 0; k < Accounts.MAX_FAILURES; k++) assertEquals(401, login("omar", "guess-" + k, STRANGER).status);
        Accounts.Login locked = login("omar", PW, STRANGER);
        assertEquals(429, locked.status);
        assertNull(locked.token);
        assertEquals("too many wrong attempts from this device: try again in 5 min", locked.refused);
        assertNotNull(login("omar", PW, DESK).token, "omar signs in at the desk as always");
        now = now.plusMinutes(Accounts.LOCK_MINUTES);
        assertNotNull(login("omar", PW, STRANGER).token, "the lock ends");
    }

    @Test
    void aNameThatDoesNotExistIsAnsweredLikeOneThatDoes() {
        for (int k = 0; k <= Accounts.MAX_FAILURES; k++) {
            Accounts.Login real = login("omar", "guess-" + k, STRANGER), none = login("nobody", "guess-" + k, STRANGER);
            assertEquals(real.status, none.status);
            assertEquals(real.refused, none.refused);
        }
    }

    // 46 ms for a real name and 13 ms for an unknown one told which names exist
    @Test
    void anUnknownNameTakesAsLongAsAKnownOne() {
        long[] known = new long[5], unknown = new long[5];
        for (int k = 0; k < 5; k++) {
            long t = System.nanoTime();
            login("omar", "guess", "10.1.0." + k);
            known[k] = System.nanoTime() - t;
            t = System.nanoTime();
            login("nobody", "guess", "10.1.0." + k);
            unknown[k] = System.nanoTime() - t;
        }
        java.util.Arrays.sort(known);
        java.util.Arrays.sort(unknown);
        double ratio = (double) unknown[2] / known[2];
        assertTrue(ratio > 0.6 && ratio < 1.7, "unknown / known = " + ratio);
    }

    @Test
    void oneDeviceCannotTryManyNamesAndColleaguesWhoShareItGoOn() {
        assertNotNull(login("omar", PW, STRANGER).token); // omar works behind the same address
        for (int k = 0; k < SignInGuard.PER_ADDRESS; k++) login("name" + k, "Winter-2026", STRANGER);
        assertEquals(429, login("ada", PW, STRANGER).status, "a name that never signed in from there");
        assertNotNull(login("omar", PW, STRANGER).token, "one that did");
        assertNotNull(login("ada", PW, DESK).token);
    }

    @Test
    void manyDevicesCannotGuessAtOneNameAndItsOwnerGoesOn() {
        assertNotNull(login("omar", PW, DESK).token);
        for (int k = 0; k < SignInGuard.PER_NAME; k++) login("omar", "guess-" + k, "10.2.0." + k);
        assertEquals(429, login("omar", PW, "10.3.0.1").status, "a device nobody knows");
        assertNotNull(login("omar", PW, DESK).token, "omar's own desk");
    }

    // 30 guesses in 1.6 seconds at an unattended screen
    @Test
    void changingAPasswordIsNoPlaceToGuessAtIt() {
        for (int k = 0; k < Accounts.MAX_FAILURES; k++)
            assertEquals("the current password is wrong", acc.changePassword("omar", "guess-" + k, "battery-staple", now, DESK));
        assertEquals(
                "too many wrong attempts from this device: try again in 5 min",
                acc.changePassword("omar", PW, "battery-staple", now, DESK));
        assertNotNull(login("omar", PW, "10.0.0.7").token, "the password is still the old one");
    }

    @Test
    void anAdministratorsNewPasswordLiftsTheLock() {
        for (int k = 0; k < Accounts.MAX_FAILURES; k++) login("omar", "guess", DESK);
        assertNull(acc.setUser("omar", Accounts.Role.OPERATOR, "battery-staple"));
        assertNotNull(login("omar", "battery-staple", DESK).token);
    }

    @Test
    void aLockedNameIsWrittenDownOnceNotForEveryTry() {
        for (int k = 0; k < 200; k++) login("omar", "guess-" + k, STRANGER);
        assertEquals(Accounts.MAX_FAILURES + 1, acc.chainHead() + 1, "five wrong ones and one line about the lock");
    }

    // ---------------------------------------------------------------- codes

    private String twoStep(String name) {
        String secret = acc.startTwoStep(name);
        assertNull(acc.confirmTwoStep(name, Totp.code(secret, now), now));
        now = now.plusSeconds(30);
        return secret;
    }

    // the same code opened three sessions
    @Test
    void anAuthenticatorCodeWorksOnce() throws Exception {
        String secret = twoStep("ada"), code = Totp.code(secret, now);
        assertNotNull(acc.login("ada", PW, code, now, DESK).token);
        Accounts.Login again = acc.login("ada", PW, code, now.plusSeconds(5), STRANGER);
        assertNull(again.token);
        assertTrue(again.needCode);
        assertEquals("this code was used already: wait for the next one in your app", again.refused);
        String before = Totp.code(secret, now.minusSeconds(30));
        assertNull(acc.login("ada", PW, before, now, DESK).token, "an older one that nobody used");
        Accounts restarted = new Accounts(dir.resolve("accounts.txt"));
        assertNull(restarted.login("ada", PW, code, now, DESK).token, "nor after a restart");
        now = now.plusSeconds(30);
        assertNotNull(restarted.login("ada", PW, Totp.code(secret, now), now, DESK).token);
    }

    @Test
    void theCodeOfTheSetUpDoesNotOpenASessionEither() {
        String secret = acc.startTwoStep("ada"), code = Totp.code(secret, now);
        assertNull(acc.confirmTwoStep("ada", code, now));
        assertNull(acc.login("ada", PW, code, now, DESK).token);
    }

    @Test
    void whoKnowsThePasswordAndGuessesAtTheCodeIsReported() {
        List<String> warned = new ArrayList<>();
        acc.onWarning(warned::add);
        twoStep("ada");
        for (int k = 0; k < Accounts.MAX_FAILURES; k++) acc.login("ada", PW, "00000" + k, now, STRANGER);
        assertEquals(1, warned.size(), warned.toString());
        assertTrue(warned.get(0).startsWith("Somebody at 10.0.0.66 knows the password of ada"), warned.get(0));
        assertEquals(429, acc.login("ada", PW, "123456", now, STRANGER).status);
    }

    @Test
    void switchingTwoStepOffNeedsACodeAndGuessesAreCounted() {
        twoStep("omar");
        assertEquals("enter the current code from your app to switch it off", acc.stopTwoStep("omar", " ", now, DESK));
        for (int k = 0; k < Accounts.MAX_FAILURES; k++)
            assertEquals("wrong code from the authenticator app", acc.stopTwoStep("omar", "00000" + k, now, DESK));
        assertTrue(acc.stopTwoStep("omar", "000009", now, DESK).startsWith("too many wrong attempts"));
        assertTrue(acc.user("omar").twoStep());
    }

    @Test
    void theDesktopFinishesTheSetUpWithoutAskingForAnotherCode() {
        Accounts.Approval a = acc.approve("ada", PW, null, now, "desktop sign-in");
        assertTrue(a.who().setUpOnly);
        String secret = acc.startTwoStep("ada");
        assertEquals("the code does not match: check the phone's clock and try the newest code",
                acc.finishSetUp(a.who(), "000000", now).refused());
        Accounts.Who w = acc.finishSetUp(a.who(), Totp.code(secret, now), now).who();
        assertFalse(w.setUpOnly);
        assertEquals(Accounts.Role.ADMIN, w.role);
        assertNull(acc.approve("ada", "wrong", null, now, "x").who());
    }

    // ---------------------------------------------------------------- the company directory

    // one sign-in against a directory that hung held up everybody's requests, an SOS too, for 15 seconds
    @Test
    void aDirectoryThatHangsHoldsNobodyUpAndIsNotAWrongPassword() throws Exception {
        List<Socket> held = Collections.synchronizedList(new ArrayList<>());
        try (ServerSocket silent = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            Thread accept = new Thread(() -> {
                try {
                    while (true) held.add(silent.accept()); // and never a word
                } catch (IOException closed) {
                    // the test is over
                }
            });
            accept.setDaemon(true);
            accept.start();
            System.setProperty("crowdwatch.ldapUrl", "ldap://127.0.0.1:" + silent.getLocalPort());
            assertNull(acc.setDirectoryUser("dina", Accounts.Role.OFFICER));
            String token = login("omar", PW, DESK).token;
            List<String> warned = Collections.synchronizedList(new ArrayList<>());
            acc.onWarning(warned::add);
            Accounts.Login[] dina = {null};
            Thread t = new Thread(() -> dina[0] = login("dina", "her password", "10.0.0.8"));
            t.start();
            for (int k = 0; k < 100 && held.isEmpty(); k++) Thread.sleep(20);
            assertFalse(held.isEmpty(), "the directory was asked");
            for (int k = 0; k < 50; k++) assertNotNull(acc.session(token, now));
            assertTrue(t.isAlive(), "the others were served while dina waits");
            t.join(20_000);
            assertEquals(503, dina[0].status);
            assertTrue(dina[0].refused.startsWith("the company directory cannot be asked at the moment"), dina[0].refused);
            assertTrue(warned.get(0).startsWith("The company directory does not answer ("), warned.toString());
        }
        for (Socket s : held) s.close();
    }

    @Test
    void aDirectoryThatIsOffDoesNotLockItsUsersOut() throws Exception {
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        System.setProperty("crowdwatch.ldapUrl", "ldap://127.0.0.1:" + port);
        assertNull(acc.setDirectoryUser("dina", Accounts.Role.OFFICER));
        List<String> warned = new ArrayList<>();
        acc.onWarning(warned::add);
        for (int k = 0; k < 2 * Accounts.MAX_FAILURES; k++) assertEquals(503, login("dina", "her password", DESK).status);
        assertEquals(1, warned.size(), "said once: " + warned);
        assertTrue(acc.recentAudit(1)[0].summary.contains("the company directory did not answer"));
    }

    // ---------------------------------------------------------------- never open by accident

    private String text() throws IOException {
        return Files.readString(dir.resolve("accounts.txt"));
    }

    // an empty accounts file: a stranger could order an evacuation
    @Test
    void aDamagedOrMissingFileIsReplacedByItsLastGoodCopy() throws Exception {
        Path f = dir.resolve("accounts.txt");
        String good = text();
        for (String bad : new String[] {"", good.substring(0, good.length() / 2), good.replace("ADMIN", "OPERATOR"), null}) {
            if (bad == null) Files.delete(f);
            else Files.writeString(f, bad);
            Accounts again = new Accounts(f);
            assertTrue(again.hasUsers());
            assertEquals(Accounts.Role.ADMIN, again.user("ada").role);
            List<String> warned = new ArrayList<>();
            again.onWarning(warned::add);
            assertTrue(warned.toString().contains("Its last good copy is used"), warned.toString());
            assertNotNull(again.login("omar", PW, now));
            assertTrue(Files.exists(f), "the file is written again");
        }
        assertTrue(Files.exists(dir.resolve("accounts.txt.damaged")));
    }

    @Test
    void withoutAGoodCopyTheServerDoesNotStart() throws Exception {
        Files.writeString(dir.resolve("accounts.txt"), "");
        Files.writeString(dir.resolve("accounts.txt.copy"), "user|ada|ADM");
        IOException e = assertThrows(IOException.class, () -> new Accounts(dir.resolve("accounts.txt")));
        assertTrue(e.getMessage().contains("CrowdWatch does not start"), e.getMessage());
        assertFalse(new Accounts(dir.resolve("new/accounts.txt")).hasUsers(), "a new installation has none yet");
    }

    @Test
    void aServerWhoseUsersAreAllSwitchedOffIsClosedNotOpen() throws Exception {
        // as an upgrade makes it: the VIEWER role of earlier versions is gone, so such users are switched off
        String line = text().lines().filter(l -> l.startsWith("user|ada")).findFirst().orElseThrow();
        Path old = dir.resolve("viewers.txt");
        Files.writeString(old, "# CrowdWatch accounts\n" + line.replace("ADMIN", "VIEWER") + "\n");
        Accounts off = new Accounts(old);
        assertNull(off.login("ada", PW, now));
        assertTrue(off.hasUsers());
    }

    @Test
    void aFileOfAnEarlierVersionIsReadAndItsPasswordsAreMadeStrongerOneByOne() throws Exception {
        String salt = "c2FsdHNhbHRzYWx0c2FsdA==";
        javax.crypto.spec.PBEKeySpec spec = new javax.crypto.spec.PBEKeySpec(
                PW.toCharArray(), java.util.Base64.getDecoder().decode(salt), 100_000, 256);
        String hash = java.util.Base64.getEncoder()
                .encodeToString(javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                        .generateSecret(spec)
                        .getEncoded());
        Path f = dir.resolve("old/accounts.txt");
        Files.createDirectories(f.getParent());
        Files.writeString(f, "# CrowdWatch accounts: password hashes only (PBKDF2-SHA256). Do not edit by hand.\nuser|olga|OPERATOR|1|"
                + salt + "|" + hash + "\nuser|omar|OPERATOR|1|" + salt + "|" + hash + "\n");
        Accounts old = new Accounts(f);
        assertNull(old.login("olga", "wrong-horse", now));
        assertNotNull(old.login("olga", PW, now));
        String after = Files.readString(f);
        assertTrue(after.contains("user|olga|OPERATOR|1|") && after.contains("|pbkdf2-600000:"), after);
        assertTrue(after.contains(salt + "|" + hash), "omar has not signed in yet");
        assertNotNull(new Accounts(f).login("olga", PW, now));
    }

    // "--user omar off" while the server ran was ignored by it, and undone at its next save
    @Test
    void whatIsChangedOnTheCommandLineCountsForTheRunningServer() throws Exception {
        acc.saved.lookEvery = 0;
        String omar = login("omar", PW, DESK).token, ada = login("ada", PW, DESK).token;
        Accounts commandLine = new Accounts(dir.resolve("accounts.txt"));
        assertNull(commandLine.setActive("omar", false));
        assertNull(commandLine.setUser("nina", Accounts.Role.OFFICER, PW));
        assertNull(acc.session(omar, now), "signed out at once");
        assertNotNull(acc.session(ada, now), "the others stay signed in");
        assertNull(login("omar", PW, DESK).token);
        assertNotNull(login("nina", PW, DESK).token);
        assertFalse(new Accounts(dir.resolve("accounts.txt")).user("omar").active, "and it stays so");

        commandLine = new Accounts(dir.resolve("accounts.txt"));
        acc.saved.lookEvery = Long.MAX_VALUE; // the server saves before it looks again
        assertNull(commandLine.setActive("nina", false));
        assertNull(acc.setUser("sam", Accounts.Role.OPERATOR, PW));
        Accounts both = new Accounts(dir.resolve("accounts.txt"));
        assertNotNull(both.user("sam"));
        assertFalse(both.user("nina").active);
    }

    // the audit log is kept in the database, which may be busy with a long save
    @Test
    void aSlowAuditLogHoldsNobodyElseUp() throws Exception {
        CountDownLatch busy = new CountDownLatch(1), writing = new CountDownLatch(1);
        String ada = login("ada", PW, DESK).token;
        acc.addSink(e -> {
            writing.countDown();
            try {
                busy.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException x) {
                Thread.currentThread().interrupt();
            }
        });
        Thread t = new Thread(() -> login("omar", PW, DESK));
        t.start();
        assertTrue(writing.await(10, TimeUnit.SECONDS));
        long start = System.nanoTime();
        assertNotNull(acc.session(ada, now));
        assertTrue(System.nanoTime() - start < 10_000_000_000L, "not after the 20 s the log takes");
        busy.countDown();
        t.join(10_000);
    }

    // ---------------------------------------------------------------- over the network

    private static CrowdMonitor venue() {
        CrowdMonitor m = new CrowdMonitor(WallTime::now);
        m.setAutomation(false);
        m.loadVenue(VenueProfile.builtIn("airport"), true);
        return m;
    }

    private static int status(int port, String path, String body, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        for (int k = 0; k < headers.length; k += 2) b.header(headers[k], headers[k + 1]);
        if (body != null) b.header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(body));
        return HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    /** @return true if the port answers on an address of this computer that others can reach (or there is none to try) */
    private static Boolean reachable(int port) throws Exception {
        for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces()))
            for (InetAddress a : Collections.list(n.getInetAddresses())) {
                if (a.isLoopbackAddress() || a.isLinkLocalAddress() || !(a instanceof java.net.Inet4Address)) continue;
                try (Socket s = new Socket(java.net.Proxy.NO_PROXY)) {
                    s.connect(new InetSocketAddress(a, port), 2000);
                    return true;
                } catch (IOException e) {
                    return false;
                }
            }
        return null;
    }

    @Test
    void aServerWithoutUsersAndKeyListensToItsOwnComputerOnly() throws Exception {
        ApiServer open = new ApiServer(venue(), null), opened = new ApiServer(venue(), null), closed = new ApiServer(venue(), "a-long-control-key");
        opened.openToAll();
        try {
            int port = open.start(0);
            assertTrue(open.onlyThisComputer());
            assertEquals(200, status(port, "/api/overview", null));
            Boolean fromOutside = reachable(port);
            assertNotEquals(Boolean.TRUE, fromOutside, "the network cannot reach it");
            if (fromOutside != null) {
                assertTrue(reachable(opened.start(0)));
                assertTrue(reachable(closed.start(0)));
            }
            ApiServer users = new ApiServer(venue(), null);
            users.setAccounts(acc);
            assertFalse(users.onlyThisComputer(), "with users everybody signs in, so it may be reached");
        } finally {
            open.stop();
            opened.stop();
            closed.stop();
        }
    }

    @Test
    void keysCannotBeTriedByTheThousand() throws Exception {
        ApiServer api = new ApiServer(venue(), "a-long-control-key", null, 50);
        int port = api.start(0);
        try {
            int refused = 0, k = 0;
            for (; k < 60 && refused == 0; k++)
                if (status(port, "/api/overview", null, "X-Api-Key", "guess-" + k) == 429) refused = k;
            assertTrue(refused > 5 && refused < 40, "stopped after " + refused + " wrong keys");
            assertEquals(200, status(port, "/api/overview", null, "X-Api-Key", "a-long-control-key"), "the right one works");
        } finally {
            api.stop();
        }
    }

    // one stranger behind the same router who tried keys used up the limit of the address, and every scout's SOS was refused
    @Test
    void aStrangerDoesNotUseUpTheLimitOfThePhonesBehindTheSameRouter() throws Exception {
        ApiServer api = new ApiServer(venue(), "a-long-control-key", "scouts-key", 1); // so slow that nothing comes back during the test
        int port = api.start(0);
        try {
            HttpResponse<String> first = ask(null, port, "GET", "/api/unit?id=A03", "scouts-key");
            String cookie = first.headers().firstValue("Set-Cookie").orElse("");
            assertTrue(cookie.matches("cw_pass=[0-9a-f]{96}; Path=/; Max-Age=7776000; HttpOnly; SameSite=Strict"), cookie);
            String phone = cookie.replaceFirst(";.*", "");
            assertTrue(ask(phone, port, "GET", "/api/unit?id=A03", "scouts-key").headers().firstValue("Set-Cookie").isEmpty(), "one is enough");
            assertTrue(wrongKeysRefused(null, port) > 10);
            assertEquals(429, ask(null, port, "POST", "/api/sos?area=GATE-A", "scouts-key").statusCode(),
                    "nor does the right one get through, so nobody learns that it is right");
            assertEquals(429, ask("cw_pass=" + "0".repeat(96), port, "POST", "/api/sos?area=GATE-A", "scouts-key").statusCode(), "an invented pass");
            assertEquals(200, ask("other=1; " + phone, port, "POST", "/api/sos?area=GATE-B", "scouts-key").statusCode());
            // a pass opens nothing, and nobody can try keys with one
            HttpResponse<String> no = ask(phone, port, "GET", "/api/overview", "guess");
            assertEquals(401, no.statusCode());
            assertTrue(no.headers().firstValue("Set-Cookie").isEmpty());
            assertTrue(wrongKeysRefused(phone, port) > 10);
        } finally {
            api.stop();
        }
    }

    private static int wrongKeysRefused(String cookie, int port) throws Exception {
        int refused = 0;
        for (int k = 0; k < 15; k++) if (ask(cookie, port, "GET", "/api/overview", "guess-" + k).statusCode() == 429) refused++;
        return refused;
    }

    private static HttpResponse<String> ask(String cookie, int port, String method, String path, String key) throws Exception {
        HttpRequest.Builder r = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Api-Key", key)
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (cookie != null) r.header("Cookie", cookie);
        return HTTP.send(r.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @Test
    void aPassIsGoodOnlyWithTheRightSignature() {
        byte[] key = new byte[32];
        Passes main = new Passes(key), standby = new Passes(key.clone()), other = new Passes(null);
        String pass = main.issue(), number = main.number(pass);
        assertEquals(pass.substring(0, 32), number);
        assertEquals(number, standby.number(pass), "after a restart, or on the standby");
        assertNull(other.number(pass), "another venue's");
        assertNotEquals(pass, main.issue());
        for (int k = 0; k < pass.length(); k++) {
            char c = pass.charAt(k) == '0' ? '1' : '0';
            assertNull(main.number(pass.substring(0, k) + c + pass.substring(k + 1)), "changed at " + k);
        }
        for (String s : new String[] {null, "", "x", number, pass + "0", pass.toUpperCase(java.util.Locale.ROOT), " " + pass}) assertNull(main.number(s));
    }

    @Test
    void theAnswersOverHttpSayWhatToDo() throws Exception {
        ApiServer api = new ApiServer(venue(), null, null, 0);
        api.setAccounts(acc);
        int port = api.start(0);
        try {
            for (int k = 0; k < Accounts.MAX_FAILURES; k++)
                assertEquals(401, status(port, "/api/login", "user=omar&password=wrong"));
            assertEquals(429, status(port, "/api/login", "user=omar&password=" + PW));
        } finally {
            api.stop();
        }
    }

    @Test
    void theAddressAProxyReportsIsBelievedOnlyFromTheVenuesOwnProxy() {
        List<String> header = List.of("203.0.113.9, 10.0.0.77");
        assertEquals("10.0.0.77", ApiServer.behindProxy("10.0.0.2", header, ",10.0.0.2,10.0.0.3,"));
        assertEquals("10.0.0.9", ApiServer.behindProxy("10.0.0.9", header, ",10.0.0.2,"), "anybody can send the header");
        assertEquals("10.0.0.9", ApiServer.behindProxy("10.0.0.9", header, ",,"));
        assertEquals("10.0.0.2", ApiServer.behindProxy("10.0.0.2", List.of("<script>"), ",10.0.0.2,"));
        assertEquals("10.0.0.2", ApiServer.behindProxy("10.0.0.2", null, ",10.0.0.2,"));
        assertEquals("fe80::1", ApiServer.behindProxy("::1", List.of("fe80::1"), ",::1,"));
    }
}
