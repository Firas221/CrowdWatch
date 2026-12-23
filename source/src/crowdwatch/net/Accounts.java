package crowdwatch.net;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Base64;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import crowdwatch.ds.AVLTree;
import crowdwatch.ds.CircularBuffer;
import crowdwatch.ds.LinkedList;
import crowdwatch.util.WallTime;

/**
 * Personal logins, roles, scout device codes and the audit log of the network server.
 * <p>
 * <b>Users.</b> Each person has a user name, a password and one role. Passwords are never
 * stored: only a random salt and a PBKDF2-SHA256 hash ({@link #ITERATIONS} rounds). After
 * {@link #MAX_FAILURES} wrong passwords in a row a name is locked for {@link #LOCK_MINUTES} minutes.
 * A successful login gives a random session token, valid for {@link #SESSION_HOURS} hours, that
 * the console sends as {@code Authorization: Bearer <token>}. A session also ends after
 * {@link #IDLE_MINUTES} minutes without activity (property {@value #IDLE_PROPERTY}, 0 = never):
 * requests marked as the console's own background refresh do not count as activity.
 * <p>
 * <b>Roles</b> (each includes the ones before it):
 * <ul>
 * <li>OPERATOR - reads everything; enters counts and incidents, resolves, reassigns, raises alarms;</li>
 * <li>OFFICER - decisions: reviews, evacuation, public messages, automation, device codes, audit log;</li>
 * <li>ADMIN - also manages the user accounts.</li>
 * </ul>
 * <b>Device codes.</b> An officer issues a code for one unit; the scout phone that uses it can
 * only see and act on that unit's own tasks. Issuing a new code for the unit cancels the old one,
 * so a lost phone is shut out at once.
 * <p>
 * <b>Audit log.</b> Every change made through the server (and every login, failed login and
 * account change) is written with time, user, role, action, summary and result. The newest
 * {@link #AUDIT_KEPT} entries are kept in memory for the console; every entry also goes to the
 * {@link Sink} (the venue's database and a daily text file) so the trail survives a restart.
 * Each entry is numbered and linked to the one before it ({@link AuditChain}), so an entry
 * changed, removed or added later shows up when the log is checked.
 * <p>
 * Users, device codes and open sessions are saved in a small text file (password hashes and the
 * SHA-256 of each session token only), readable by its owner only, that is replaced atomically, so a
 * crash during a save never leaves a half-written file and users stay signed in after a restart.
 * <p>
 * <b>Two-step sign-in.</b> A user can add CrowdWatch to an authenticator app; from then on a
 * sign-in needs the app's 6-digit code as well as the password ({@link Totp}, RFC 6238).
 */
public class Accounts {
    /** Roles, lowest first. */
    public enum Role {
        OPERATOR,
        OFFICER,
        ADMIN
    }

    /** PBKDF2 rounds per password check. */
    public static final int ITERATIONS = 100_000;
    /** Wrong passwords in a row before a name is locked. */
    public static final int MAX_FAILURES = 5;
    /** Minutes a name stays locked after too many wrong passwords. */
    public static final int LOCK_MINUTES = 5;
    /** Hours a session token is valid. */
    public static final int SESSION_HOURS = 12;
    /** Audit entries kept in memory for the console. */
    public static final int AUDIT_KEPT = 500;
    /** Shortest password accepted. */
    public static final int MIN_PASSWORD = 8;
    /** System property: the roles that must use two-step sign-in, e.g. "ADMIN,OFFICER" (the default) or "none". */
    public static final String TWO_STEP_ROLES = "crowdwatch.twoStepRoles";
    /** Minutes without activity after which a session ends, unless {@value #IDLE_PROPERTY} says otherwise. */
    public static final int IDLE_MINUTES = 30;
    /** Property with the minutes without activity after which a session ends (0 = never). */
    public static final String IDLE_PROPERTY = "crowdwatch.sessionIdleMinutes";

    /** One person's account. */
    public static final class User {
        public final String name;
        public Role role;
        public boolean active = true;
        String salt, hash;
        // two-step sign-in: Base32 secret of the authenticator app (null = off), and one being set up
        String totp, pendingTotp;
        int failures;
        LocalDateTime lockedUntil;
        /** @return true if this user signs in with a code from an authenticator app as well */
        public boolean twoStep() {
            return totp != null;
        }

        User(String name, Role role) {
            this.name = name;
            this.role = role;
        }
    }

    /** Who is making a request: a user, the control key (system), a scout key or a device code. */
    public static final class Who {
        /** Name written in the audit log and used as the officer's name. */
        public final String name;
        /** Role, or null for a scout device. */
        public final Role role;
        /** For a device code: the only unit it may act for; null otherwise. */
        public final String unit;
        /** True if the user must set up two-step sign-in before doing anything else. */
        public final boolean setUpOnly;

        Who(String name, Role role, String unit) {
            this(name, role, unit, false);
        }

        Who(String name, Role role, String unit, boolean setUpOnly) {
            this.name = name;
            this.role = role;
            this.unit = unit;
            this.setUpOnly = setUpOnly;
        }
        /** @return true if this caller has at least the role */
        public boolean atLeast(Role r) {
            return role != null && role.ordinal() >= r.ordinal();
        }
    }

    /** One line of the audit log. */
    public static final class Entry {
        /** Number of the entry: one more than the entry before it ({@link AuditChain}). */
        public final long seq;

        public final LocalDateTime at;
        public final String user, role, action, summary;
        public final boolean ok;
        /** Hash of the entry before (null if not known) and of this one. */
        public final String prev, hash;

        public Entry(
                long seq,
                LocalDateTime at,
                String user,
                String role,
                String action,
                String summary,
                boolean ok,
                String prev,
                String hash) {
            this.seq = seq;
            this.at = at;
            this.user = user;
            this.role = role;
            this.action = action;
            this.summary = summary;
            this.ok = ok;
            this.prev = prev;
            this.hash = hash;
        }

        @Override
        public String toString() {
            return at.withNano(0) + "  " + user + " (" + role + ")  " + action + "  " + (ok ? "OK" : "REFUSED") + "  "
                    + summary;
        }
    }

    /** Where audit entries are kept for good (database, file). */
    public interface Sink {
        void write(Entry e);
    }

    private static final class Session {
        final String user;
        final LocalDateTime expires;
        // last activity, or null for a session read from the file (its idle time starts at its next use)
        LocalDateTime lastSeen;

        Session(String u, LocalDateTime e, LocalDateTime seen) {
            user = u;
            expires = e;
            lastSeen = seen;
        }
    }

    private final AVLTree<String, User> users = new AVLTree<>();
    private final AVLTree<String, Session> sessions = new AVLTree<>();
    // the latest time a sign-in or session check was given: the server's clock, which a drill may set,
    // so saving judges old sessions by the same clock that opened them (null until the first one)
    private LocalDateTime lastNow;
    // SHA-256 of the device code -> unit id (the codes themselves are never stored)
    private final AVLTree<String, String> devices = new AVLTree<>();
    private final CircularBuffer<Entry> audit = new CircularBuffer<>(AUDIT_KEPT);
    private final LinkedList<Sink> sinks = new LinkedList<>();
    // entries are numbered under this object's lock and queued; the sinks then take them in order,
    // one writer at a time, without this object's lock, so a caller holding it never waits on a
    // writer that waits for it
    private final Object chainLock = new Object();
    private final Object queueLock = new Object();
    private final LinkedList<Object[]> queued = new LinkedList<>();
    private byte[] chainKey;
    private long chainSeq = -1;
    private String chainHash = AuditChain.START;
    private java.util.function.Supplier<AuditChain.Result> checker;
    private final SecureRandom random = new SecureRandom();
    // null = memory only
    private final Path file;
    private final boolean[] twoStepNeeded = new boolean[Role.values().length];
    // minutes without activity after which a session ends (0 = never)
    private final int idleMinutes = Math.max(0, Integer.getInteger(IDLE_PROPERTY, IDLE_MINUTES));

    /**
     * @param file the accounts file, or null to keep accounts in memory only (tests)
     * @throws IOException if the file exists but cannot be read
     */
    public Accounts(Path file) throws IOException {
        this.file = file;
        String roles = System.getProperty(TWO_STEP_ROLES, "ADMIN,OFFICER");
        for (String r : roles.split(",")) {
            r = r.trim().toUpperCase(java.util.Locale.ROOT);
            for (Role role : Role.values()) if (role.name().equals(r)) twoStepNeeded[role.ordinal()] = true;
        }
        if (file != null && Files.exists(file)) load();
    }

    /** Adds a place where audit entries are kept for good. */
    public synchronized void addSink(Sink s) {
        sinks.addLast(s);
    }

    /** @return true if at least one active user exists (then the console asks for a login) */
    public synchronized boolean hasUsers() {
        for (User u : users.inOrder()) if (u.active) return true;
        return false;
    }

    /** @return the users in name order */
    public synchronized User[] users() {
        return users.inOrder().toArray(new User[0]);
    }

    /** @return the user, or null */
    public synchronized User user(String name) {
        return name == null ? null : users.search(key(name));
    }

    // user names are not case sensitive
    private static String key(String name) {
        return name.trim().toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * Adds a user or changes an existing user's role and password.
     *
     * @param password new password, or null to keep the current one (existing users only)
     * @return null if done, otherwise why it was refused
     */
    public synchronized String setUser(String name, Role role, String password) {
        if (name == null || !name.trim().matches("[A-Za-z0-9._-]{2,40}"))
            return "user name must be 2 to 40 letters, digits, dots, dashes or underscores";
        if (role == null) return "role must be OPERATOR, OFFICER or ADMIN";
        User u = users.search(key(name));
        if (u == null && password == null) return "a new user needs a password";
        if (password != null && password.length() < MIN_PASSWORD)
            return "password must have at least " + MIN_PASSWORD + " characters";
        if (u != null && u.role == Role.ADMIN && role != Role.ADMIN && activeAdmins() == 1 && u.active)
            return "the last administrator cannot lose the ADMIN role";
        if (u == null) {
            u = new User(name.trim(), role);
            users.insert(key(name), u);
        }
        u.role = role;
        if (password != null) {
            u.salt = Base64.getEncoder().encodeToString(bytes(16));
            u.hash = hash(password, u.salt);
            u.failures = 0;
            u.lockedUntil = null;
            endSessions(u.name); // a new password signs the user out everywhere
        }
        return saveQuietly();
    }

    /**
     * Switches a user on or off. A user who is switched off cannot log in and is signed out.
     *
     * @return null if done, otherwise why it was refused
     */
    public synchronized String setActive(String name, boolean active) {
        User u = user(name);
        if (u == null) return "no user " + name;
        if (!active && u.role == Role.ADMIN && u.active && activeAdmins() == 1)
            return "the last administrator cannot be switched off";
        u.active = active;
        if (!active) endSessions(u.name);
        return saveQuietly();
    }

    private int activeAdmins() {
        int n = 0;
        for (User u : users.inOrder()) if (u.active && u.role == Role.ADMIN) n++;
        return n;
    }

    /** Password field of a user whose password is checked by the company directory (LDAP or Active Directory). */
    public static final String LDAP = "LDAP";
    /** Minutes a password reset code is valid. */
    public static final int RESET_MINUTES = 30;
    // user key -> { SHA-256 of the reset code, expiry }
    private final AVLTree<String, Object[]> resets = new AVLTree<>();

    /**
     * Makes a user sign in with the company directory instead of a CrowdWatch password: the
     * name and password are checked against LDAP or Active Directory ({@link Directory}). The role
     * stays in CrowdWatch, unless groups are set for the roles: then it follows the user's groups
     * at each sign-in.
     *
     * @return null if done, otherwise why not
     */
    public synchronized String setDirectoryUser(String name, Role role) {
        String done = setUser(name, role, "directory-placeholder-" + token());
        if (done != null && !done.startsWith("saved in memory")) return done;
        User u = user(name);
        u.salt = "-";
        u.hash = LDAP;
        endSessions(u.name);
        return saveQuietly();
    }

    /** @return true if the user signs in with the company directory */
    public synchronized boolean isDirectoryUser(String name) {
        User u = user(name);
        return u != null && LDAP.equals(u.hash);
    }

    /**
     * A signed-in user changes their own password (the current one is checked first).
     *
     * @return null if done, otherwise why not
     */
    public synchronized String changePassword(String name, String current, String next, LocalDateTime now) {
        User u = user(name);
        if (u == null) return "no user " + name;
        if (LDAP.equals(u.hash)) return "this user signs in with the company directory: change the password there";
        if (current == null || !slowEquals(hash(current, u.salt), u.hash)) {
            fail(u, now, "wrong current password", "password");
            return "the current password is wrong";
        }
        String done = setUser(u.name, u.role, next);
        if (done == null) record(now, u.name, u.role.name(), "password", "password changed", true);
        return done;
    }

    /**
     * An administrator issues a one-time reset code for a user who forgot their password; it is
     * valid for {@link #RESET_MINUTES} minutes and only its hash is kept.
     *
     * @return the code, or null if there is no such user (or it uses the company directory)
     */
    public synchronized String issueReset(String name, LocalDateTime now) {
        User u = user(name);
        if (u == null || LDAP.equals(u.hash)) return null;
        String alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
        StringBuilder code = new StringBuilder();
        for (int k = 0; k < 10; k++) code.append(alphabet.charAt(random.nextInt(alphabet.length())));
        resets.insert(key(name), new Object[] {tokenKey(code.toString()), WallTime.plus(now, Duration.ofMinutes(RESET_MINUTES))});
        return code.toString();
    }

    /**
     * Sets a new password with a reset code. A wrong code counts as a wrong password (lock).
     *
     * @return null if done, otherwise why not
     */
    public synchronized String resetPassword(String name, String code, String next, LocalDateTime now) {
        User u = user(name);
        Object[] r = name == null ? null : resets.search(key(name));
        if (u == null || r == null || code == null) {
            record(now, name == null ? "?" : name, "-", "password reset", "no reset code issued", false);
            return "no valid reset code for this user: ask an administrator";
        }
        if (u.lockedUntil != null && WallTime.after(u.lockedUntil, now))
            return "locked after " + MAX_FAILURES + " wrong attempts: try again later";
        if (WallTime.after(now, (LocalDateTime) r[1])) {
            resets.delete(key(name));
            return "the reset code has expired: ask an administrator for a new one";
        }
        if (!slowEquals(tokenKey(code.trim().toUpperCase(java.util.Locale.ROOT)), (String) r[0])) {
            fail(u, now, "wrong reset code", "password reset");
            return "wrong reset code";
        }
        String done = setUser(u.name, u.role, next);
        if (done == null) {
            resets.delete(key(name));
            record(now, u.name, u.role.name(), "password reset", "new password set with a reset code", true);
        }
        return done;
    }

    /** Why a sign-in was refused, or the new session. */
    public static final class Login {
        /** The session token, or null if refused. */
        public final String token;
        /** True if the password was right but the authenticator code is missing or wrong. */
        public final boolean needCode;
        /** True if the session may only set up two-step sign-in, which the user's role requires. */
        public final boolean setUpOnly;

        Login(String token, boolean needCode) {
            this(token, needCode, false);
        }

        Login(String token, boolean needCode, boolean setUpOnly) {
            this.token = token;
            this.needCode = needCode;
            this.setUpOnly = setUpOnly;
        }
    }

    /**
     * Checks a password and opens a session.
     *
     * @return the session token, or null if the name or password is wrong, the user is switched
     *         off or the name is locked (the reason is in the audit log)
     */
    public String login(String name, String password, LocalDateTime now) {
        return login(name, password, null, now).token;
    }

    /**
     * Checks a password and, for users with two-step sign-in, the 6-digit code of their
     * authenticator app, and opens a session. A wrong code counts as a wrong password. A user whose
     * role requires two-step sign-in and who has not set it up gets a session that can only set it up.
     */
    public synchronized Login login(String name, String password, String code, LocalDateTime now) {
        lastNow = now;
        Login c = check(name, password, code, now, "login");
        if (c.token == null) return c;
        User u = user(name);
        String token = token();
        sessions.insert(tokenKey(token), new Session(u.name, WallTime.plus(now, Duration.ofHours(SESSION_HOURS)), now));
        boolean setUp = mustSetUpTwoStep(u);
        record(
                now,
                u.name,
                u.role.name(),
                "login",
                u.totp != null
                        ? "signed in (two-step)"
                        : setUp ? "signed in to set up two-step sign-in only" : "signed in",
                true);
        saveQuietly(); // the session survives a restart of the server
        return new Login(token, false, setUp);
    }

    /**
     * Checks a user's password (and code) without opening a session: for a desktop window and for
     * an officer approving something at an operator's desk. Wrong answers count towards the lock.
     *
     * @return the user, or null if refused (the reason is in the audit log); a user who must first
     *         set up two-step sign-in comes back with {@link Who#setUpOnly}
     */
    public synchronized Who verify(String name, String password, String code, LocalDateTime now, String action) {
        Login c = check(name, password, code, now, action);
        if (c.token == null) return null;
        User u = user(name);
        boolean setUp = mustSetUpTwoStep(u);
        record(
                now,
                u.name,
                u.role.name(),
                action,
                setUp ? "password checked, two-step sign-in must be set up first" : "password checked",
                !setUp);
        return new Who(u.name, u.role, null, setUp);
    }

    /** @return true if the role of this user requires two-step sign-in */
    public synchronized boolean twoStepRequired(String name) {
        User u = user(name);
        return u != null && twoStepNeeded[u.role.ordinal()];
    }

    private boolean mustSetUpTwoStep(User u) {
        return twoStepNeeded[u.role.ordinal()] && u.totp == null;
    }

    /** @return {@link Login} with a non-null token placeholder if the password and code are right */
    private Login check(String name, String password, String code, LocalDateTime now, String action) {
        User u = user(name);
        Directory.Check dir = u == null ? fromDirectory(name, password, now, action) : null;
        if (dir != null) u = user(name);
        if (u == null || !u.active || u.hash == null) {
            record(now, name == null ? "?" : name, "-", action, "unknown or switched-off user", false);
            return new Login(null, false);
        }
        if (u.lockedUntil != null && WallTime.after(u.lockedUntil, now)) {
            record(now, u.name, u.role.name(), action, "locked after " + MAX_FAILURES + " wrong passwords", false);
            return new Login(null, false);
        }
        if (LDAP.equals(u.hash) && password != null) {
            if (dir == null) dir = Directory.check(u.name, password);
            if (dir.passwordRight() && dir.refused() != null) {
                record(now, u.name, u.role.name(), action, dir.refused(), false);
                return new Login(null, false);
            }
            followDirectoryRole(u, dir, now, action);
        }
        if (password == null
                || !(LDAP.equals(u.hash) ? dir.passwordRight() : slowEquals(hash(password, u.salt), u.hash))) {
            fail(u, now, "wrong password", action);
            return new Login(null, false);
        }
        if (u.totp != null && (code == null || code.isBlank())) {
            record(now, u.name, u.role.name(), action, "password right, code from the authenticator app needed", false);
            return new Login(null, true);
        }
        if (u.totp != null && !Totp.verify(u.totp, code, now)) {
            fail(u, now, "wrong authenticator code", action);
            return new Login(null, true);
        }
        u.failures = 0;
        u.lockedUntil = null;
        return new Login("ok", false);
    }

    /**
     * A name the company directory knows, in a CrowdWatch group: the account is made on its first sign-in.
     *
     * @return the directory's answer, or null if the name is not one to look up
     */
    private Directory.Check fromDirectory(String name, String password, LocalDateTime now, String action) {
        if (name == null || !name.trim().matches("[A-Za-z0-9._-]{2,40}") || !Directory.groupsSet()) return null;
        Directory.Check dir = Directory.check(name.trim(), password);
        if (dir.ok() && setDirectoryUser(name.trim(), dir.role()) == null) {
            User u = user(name);
            record(
                    now,
                    u.name,
                    u.role.name(),
                    action,
                    "account made from the company directory (group for " + u.role + ")",
                    true);
        }
        return dir;
    }

    // a directory user's role follows their directory group; sessions opened with the old role end
    private void followDirectoryRole(User u, Directory.Check dir, LocalDateTime now, String action) {
        if (!dir.ok() || dir.role() == null || dir.role() == u.role) return;
        record(
                now,
                u.name,
                dir.role().name(),
                action,
                "role from the company directory: " + dir.role() + " (was " + u.role + ")",
                true);
        u.role = dir.role();
        endSessions(u.name);
        saveQuietly();
    }

    private void fail(User u, LocalDateTime now, String why, String action) {
        u.failures++;
        if (u.failures >= MAX_FAILURES) {
            u.lockedUntil = WallTime.plus(now, Duration.ofMinutes(LOCK_MINUTES));
            u.failures = 0;
        }
        record(now, u.name, u.role.name(), action, why, false);
    }

    /**
     * Starts setting up two-step sign-in for a user: makes a new secret that the user adds to an
     * authenticator app (Google Authenticator, Microsoft Authenticator, Aegis ...). It is used only
     * after {@link #confirmTwoStep} with a code from the app, so a mistake cannot lock anyone out.
     *
     * @return the secret in Base32, or null if there is no such user
     */
    public synchronized String startTwoStep(String name) {
        User u = user(name);
        if (u == null) return null;
        u.pendingTotp = Totp.newSecret(random);
        return u.pendingTotp;
    }

    /** @return the otpauth:// link for an authenticator app (it can be opened on the phone) */
    public static String twoStepLink(String name, String secret) {
        return "otpauth://totp/CrowdWatch:"
                + java.net.URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20") + "?secret=" + secret
                + "&issuer=CrowdWatch&digits=6&period=30";
    }

    /** Switches two-step sign-in on with the code the app shows. @return null if done, otherwise why not */
    public synchronized String confirmTwoStep(String name, String code, LocalDateTime now) {
        User u = user(name);
        if (u == null) return "no user " + name;
        if (u.pendingTotp == null) return "start the set-up first";
        if (!Totp.verify(u.pendingTotp, code, now))
            return "the code does not match: check the phone's clock and try the newest code";
        u.totp = u.pendingTotp;
        u.pendingTotp = null;
        return saveQuietly();
    }

    /** Switches two-step sign-in off for a user (by an administrator, or the user with a current code). */
    public synchronized String stopTwoStep(String name) {
        User u = user(name);
        if (u == null) return "no user " + name;
        u.totp = null;
        u.pendingTotp = null;
        return saveQuietly();
    }

    /** Ends one session (sign out). */
    public synchronized void logout(String token) {
        if (token != null && sessions.delete(tokenKey(token))) saveQuietly();
    }

    // sessions are kept by the SHA-256 of their token, so the accounts file never holds a usable token
    private static String tokenKey(String token) {
        try {
            byte[] d =
                    java.security.MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private void endSessions(String name) {
        for (String t : sessions.keysInOrder()) if (sessions.search(t).user.equalsIgnoreCase(name)) sessions.delete(t);
    }

    /**
     * @return the signed-in user of a token, or null if the token is unknown or expired, or the
     *         user has been switched off
     */
    public Who session(String token, LocalDateTime now) {
        return session(token, now, true);
    }

    /**
     * @param active false for a request the console sends by itself (a background refresh): it does
     *               not keep the session open
     * @return the signed-in user of a token, or null if the token is unknown, expired, unused for
     *         longer than the idle limit, or the user has been switched off
     */
    public synchronized Who session(String token, LocalDateTime now, boolean active) {
        if (now != null) lastNow = now;
        if (token == null) return null;
        String k = tokenKey(token);
        Session s = sessions.search(k);
        if (s == null) return null;
        if (WallTime.after(now, s.expires)) {
            sessions.delete(k);
            return null;
        }
        User u = user(s.user);
        if (u == null || !u.active) {
            sessions.delete(k);
            return null;
        }
        if (idleMinutes > 0
                && s.lastSeen != null
                && WallTime.between(s.lastSeen, now).toMinutes() >= idleMinutes) {
            sessions.delete(k);
            record(
                    now,
                    u.name,
                    u.role.name(),
                    "logout",
                    "signed out after " + idleMinutes + " minutes without activity",
                    true);
            saveQuietly();
            return null;
        }
        if (active || s.lastSeen == null) s.lastSeen = now;
        return new Who(u.name, u.role, null, mustSetUpTwoStep(u));
    }

    /** @return the minutes without activity after which a session ends (0 = never) */
    public int idleMinutes() {
        return idleMinutes;
    }

    /**
     * Issues a new device code for a unit; the unit's previous code stops working.
     *
     * @return the code: 10 letters and digits, easy to type on a phone
     */
    public synchronized String issueDevice(String unit) {
        revokeDevice(unit);
        String alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"; // no 0/O or 1/I
        StringBuilder sb = new StringBuilder();
        for (int k = 0; k < 10; k++) sb.append(alphabet.charAt(random.nextInt(alphabet.length())));
        devices.insert(tokenKey(sb.toString()), unit);
        saveQuietly();
        return sb.toString();
    }

    /** Cancels the device code of a unit. @return true if it had one */
    public synchronized boolean revokeDevice(String unit) {
        boolean had = false;
        for (String c : devices.keysInOrder())
            if (devices.search(c).equalsIgnoreCase(unit)) {
                devices.delete(c);
                had = true;
            }
        if (had) saveQuietly();
        return had;
    }

    /** @return the caller for a device code, or null if the code is unknown */
    public synchronized Who device(String code) {
        String unit = code == null ? null : devices.search(tokenKey(code.trim().toUpperCase(java.util.Locale.ROOT)));
        return unit == null ? null : new Who("device " + unit, null, unit);
    }

    /** @return true if the unit has a device code */
    public synchronized boolean hasDevice(String unit) {
        for (String u : devices.inOrder()) if (u.equalsIgnoreCase(unit)) return true;
        return false;
    }

    /**
     * Writes one entry to the audit log (memory, then every sink). A failing sink never stops
     * the request it records.
     */
    public void record(LocalDateTime at, String user, String role, String action, String summary, boolean ok) {
        at = at.truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        user = clip(user, 40);
        role = clip(role, 12);
        action = clip(action, 40);
        summary = clip(summary, 400);
        synchronized (this) {
            long seq = chainSeq + 1;
            Entry e = new Entry(
                    seq,
                    at,
                    user,
                    role,
                    action,
                    summary,
                    ok,
                    chainHash,
                    AuditChain.hash(chainKey, chainHash, seq, at, user, role, action, summary, ok));
            chainSeq = seq;
            chainHash = e.hash;
            audit.add(e);
            Sink[] to = sinks.toArray(new Sink[0]);
            synchronized (queueLock) {
                queued.addLast(new Object[] {e, to});
            }
        }
        synchronized (chainLock) {
            for (; ; ) {
                Object[] next;
                synchronized (queueLock) {
                    if (queued.isEmpty()) break;
                    next = queued.removeFirst();
                }
                for (Sink s : (Sink[]) next[1]) {
                    try {
                        s.write((Entry) next[0]);
                    } catch (RuntimeException ignored) {
                    }
                }
            }
        }
    }

    /**
     * Sets the key that links audit entries and the newest entry already kept, so numbering and
     * linking go on from there after a restart.
     *
     * @param key  the chain key (null = plain SHA-256)
     * @param seq  number of the newest entry kept (-1 = none)
     * @param hash its hash (ignored if seq is -1)
     */
    public synchronized void continueChain(byte[] key, long seq, String hash) {
        chainKey = key == null ? null : key.clone();
        chainSeq = seq;
        chainHash = seq < 0 ? AuditChain.START : hash;
    }

    /** @return the chain key (null = plain SHA-256) */
    public synchronized byte[] chainKey() {
        return chainKey == null ? null : chainKey.clone();
    }

    /** Sets how {@link #checkAudit()} reads the kept copies of the log. */
    public synchronized void auditCheck(java.util.function.Supplier<AuditChain.Result> how) {
        checker = how;
    }

    /** @return what a check of the kept copies of the audit log found (memory only if none is set) */
    public AuditChain.Result checkAudit() {
        java.util.function.Supplier<AuditChain.Result> how;
        LinkedList<Entry> kept = new LinkedList<>();
        synchronized (this) {
            how = checker;
            for (int k = 0; k < audit.size(); k++) kept.addLast(audit.get(k));
        }
        return how != null ? how.get() : AuditChain.check(chainKey(), kept, null, chainHead());
    }

    /** @return the number of the newest audit entry written (-1 = none) */
    public synchronized long chainHead() {
        return chainSeq;
    }

    private static String clip(String s, int max) {
        s = s == null ? "" : s.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ');
        return s.length() > max ? s.substring(0, max) : s;
    }

    /** @return the newest audit entries, newest first, at most {@code max} */
    public synchronized Entry[] recentAudit(int max) {
        int n = Math.min(max, audit.size());
        Entry[] out = new Entry[n];
        for (int k = 0; k < n; k++) out[k] = audit.get(audit.size() - 1 - k);
        return out;
    }

    // ---------------------------------------------------------------- passwords

    private byte[] bytes(int n) {
        byte[] b = new byte[n];
        random.nextBytes(b);
        return b;
    }

    private String token() {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes(32));
    }

    /** @return the PBKDF2-SHA256 hash of the password with the salt, Base64 */
    static String hash(String password, String salt) {
        try {
            PBEKeySpec spec =
                    new PBEKeySpec(password.toCharArray(), Base64.getDecoder().decode(salt), ITERATIONS, 256);
            return Base64.getEncoder()
                    .encodeToString(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                            .generateSecret(spec)
                            .getEncoded());
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("PBKDF2 not available", e);
        }
    }

    // compares in constant time, so the time taken does not tell how much of a hash matched
    private static boolean slowEquals(String a, String b) {
        return java.security.MessageDigest.isEqual(
                a.getBytes(StandardCharsets.US_ASCII), b.getBytes(StandardCharsets.US_ASCII));
    }

    // ---------------------------------------------------------------- file

    /*
     * File format, one record a line, fields separated by '|':
     *   user|name|ROLE|active(1/0)|salt|hash[|two-step secret]
     *   device|SHA-256 of the code|unit   (a plain code from an earlier version is hashed when read)
     *   session|SHA-256 of the token|user|expiry   (signed-in users stay signed in after a restart)
     */
    private void load() throws IOException {
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            String[] f = line.split("\\|", -1);
            if ((f.length == 6 || f.length == 7) && f[0].equals("user")) {
                // the VIEWER role of earlier versions was removed: such a user is kept, but switched off
                // until an administrator gives them a role, so nobody gains rights by the upgrade
                boolean oldViewer = f[2].equals("VIEWER");
                User u = new User(f[1], oldViewer ? Role.OPERATOR : Role.valueOf(f[2]));
                u.active = f[3].equals("1") && !oldViewer;
                u.salt = f[4];
                u.hash = f[5];
                if (f.length == 7 && !f[6].isEmpty()) u.totp = f[6];
                users.insert(key(f[1]), u);
            } else if (f.length == 3 && f[0].equals("device")) {
                devices.insert(
                        f[1].matches("[0-9a-f]{64}") ? f[1] : tokenKey(f[1].toUpperCase(java.util.Locale.ROOT)), f[2]);
            } else if (f.length == 4 && f[0].equals("session")) {
                try {
                    sessions.insert(f[1], new Session(f[2], LocalDateTime.parse(f[3]), null));
                } catch (java.time.format.DateTimeParseException ignored) {
                }
            }
        }
    }

    /** Writes the file (to a temporary file first, then moved over the old one). */
    public synchronized void save() throws IOException {
        if (file == null) return;
        StringBuilder sb = new StringBuilder(
                "# CrowdWatch accounts: password hashes only (PBKDF2-SHA256). Do not edit by hand.\n");
        for (User u : users.inOrder())
            sb.append("user|")
                    .append(u.name)
                    .append('|')
                    .append(u.role)
                    .append('|')
                    .append(u.active ? 1 : 0)
                    .append('|')
                    .append(u.salt)
                    .append('|')
                    .append(u.hash)
                    .append(u.totp == null ? "" : "|" + u.totp)
                    .append('\n');
        for (String c : devices.keysInOrder())
            sb.append("device|").append(c).append('|').append(devices.search(c)).append('\n');
        // sessions that expired over a day ago are left out; with no time given yet, all are kept
        LocalDateTime now = lastNow;
        for (String k : sessions.keysInOrder()) {
            Session ss = sessions.search(k);
            if (now == null || ss.expires.isAfter(now.minusDays(1)))
                sb.append("session|")
                        .append(k)
                        .append('|')
                        .append(ss.user)
                        .append('|')
                        .append(ss.expires)
                        .append('\n');
        }
        if (file.getParent() != null) Files.createDirectories(file.getParent());
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(tmp, sb.toString(), StandardCharsets.UTF_8);
        ownerOnly(tmp);
        try {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    // the accounts file is readable by its owner only
    static void ownerOnly(Path f) {
        ownerOnlyFile(f);
    }

    /** Makes a file readable and writable by its owner only, where the file system supports it. */
    public static void ownerOnlyFile(Path f) {
        try {
            Files.setPosixFilePermissions(f, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException | IOException e) {
            java.io.File x = f.toFile();
            x.setReadable(false, false);
            x.setReadable(true, true);
            x.setWritable(false, false);
            x.setWritable(true, true);
        }
    }

    private String saveQuietly() {
        try {
            save();
            return null;
        } catch (IOException e) {
            return "saved in memory, but the accounts file could not be written: " + e.getMessage();
        }
    }

    /**
     * A sink that appends every entry to a daily text file in a folder (audit-YYYY-MM-DD.log).
     */
    public static Sink dailyFile(Path folder) {
        return e -> {
            try {
                Files.createDirectories(folder);
                Files.writeString(
                        folder.resolve("audit-" + e.at.toLocalDate() + ".log"),
                        AuditChain.line(e) + System.lineSeparator(),
                        StandardCharsets.UTF_8,
                        java.nio.file.StandardOpenOption.CREATE,
                        java.nio.file.StandardOpenOption.APPEND);
            } catch (IOException ex) {
                throw new java.io.UncheckedIOException(ex);
            }
        };
    }
}
