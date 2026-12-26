package crowdwatch.net;

import crowdwatch.ds.AVLTree;
import crowdwatch.ds.LinkedList;
import crowdwatch.util.Log;
import crowdwatch.util.SafeFile;
import crowdwatch.util.WallTime;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Personal logins, roles, scout device codes and the audit log of the network server.
 * <p>
 * <b>Users.</b> Each person has a user name, a password and one role. Passwords are never
 * stored, only a salted hash ({@link Passwords}). After {@link #MAX_FAILURES} wrong passwords from
 * one device the name is locked for that device for {@link #LOCK_MINUTES} minutes, so guessing gets
 * nowhere and a stranger cannot lock anybody else out ({@link SignInGuard}).
 * A successful login gives a random session token, valid for {@link #SESSION_HOURS} hours, that
 * the console sends as {@code Authorization: Bearer <token>}. A session also ends after
 * {@link #IDLE_MINUTES} minutes without activity (property {@value #IDLE_PROPERTY}, 0 = never):
 * requests marked as the console's own background refresh do not count as activity. The console it was opened on stands in
 * a control room, though, so until the session would have expired it may still ask whether there is an SOS, and for
 * nothing else ({@link #watcher}).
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
 * account change) is written with time, user, role, action, summary and result ({@link AuditTrail}). The newest
 * {@link #AUDIT_KEPT} entries are kept in memory for the console; every entry also goes to the
 * {@link Sink} (the venue's database and a daily text file) so the trail survives a restart.
 * Each entry is numbered and linked to the one before it ({@link AuditChain}), so an entry
 * changed, removed or added later shows up when the log is checked.
 * <p>
 * Users, device codes and open sessions are saved in a small text file (password hashes and the
 * SHA-256 of each session token only), readable by its owner only ({@link AccountsFile}), so users stay signed in
 * after a restart. Once there are users the server never opens itself to people who do not sign in, whatever happens to
 * the file.
 * <p>
 * <b>Two-step sign-in.</b> A user can add CrowdWatch to an authenticator app; from then on a
 * sign-in needs the app's 6-digit code as well as the password ({@link Totp}, RFC 6238). Each code works once.
 * <p>
 * <b>Locking.</b> Every request looks its session up under this object's lock. Nothing slow is done while it is held:
 * checking a password, asking the company directory, writing the file and the audit log all happen outside.
 */
public class Accounts {
    /** Roles, lowest first. */
    public enum Role {
        OPERATOR,
        OFFICER,
        ADMIN
    }

    /** Wrong passwords from one device before a name is locked for it. */
    public static final int MAX_FAILURES = 5;
    /** Minutes a name stays locked for that device. */
    public static final int LOCK_MINUTES = 5;
    /** Hours a session token is valid. */
    public static final int SESSION_HOURS = 12;
    /** Audit entries kept in memory for the console. */
    public static final int AUDIT_KEPT = 500;
    /** Entries that wait for a place that cannot be written, at most (some 10 MB); then the oldest are given up. */
    public static final int AUDIT_WAITING = 20_000;
    /** Shortest password accepted. */
    public static final int MIN_PASSWORD = Passwords.MIN;
    /** The device of a sign-in at this computer's own desktop console. */
    public static final String HERE = "this computer";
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
        // the 30-second step of the last code used: that code and older ones do not work any more
        long usedStep;
        // changed here and not saved yet: if another program changed the file meanwhile, this user is kept as here
        boolean unsaved;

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
        /** Vouches for the content of an entry that was cleaned later ({@link AuditCleaner}), or null. */
        public final String seal;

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
            this(seq, at, user, role, action, summary, ok, prev, hash, null);
        }

        public Entry(
                long seq,
                LocalDateTime at,
                String user,
                String role,
                String action,
                String summary,
                boolean ok,
                String prev,
                String hash,
                String seal) {
            this.seq = seq;
            this.at = at;
            this.user = user;
            this.role = role;
            this.action = action;
            this.summary = summary;
            this.ok = ok;
            this.prev = prev;
            this.hash = hash;
            this.seal = seal;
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
        // ended because nobody used it: it opens nothing any more, but see watcher()
        boolean locked;

        Session(String u, LocalDateTime e, LocalDateTime seen) {
            user = u;
            expires = e;
            lastSeen = seen;
        }
    }

    // Everything below up to "random" is guarded by this object.
    private AVLTree<String, User> users = new AVLTree<>();
    private AVLTree<String, Session> sessions = new AVLTree<>();
    // the latest time a sign-in or session check was given: the server's clock, which a drill may set,
    // so saving judges old sessions by the same clock that opened them (null until the first one)
    private LocalDateTime lastNow;
    // SHA-256 of the device code -> unit id (the codes themselves are never stored)
    private AVLTree<String, String> devices = new AVLTree<>();
    private boolean devicesUnsaved;
    private final SignInGuard guard = new SignInGuard();
    private final SecureRandom random = new SecureRandom();
    private final AuditTrail trail = new AuditTrail(5000, text -> this.warn.accept(text));
    // null = memory only
    private final AccountsFile file;
    // one save at a time; taken before this object's lock, never while it is held
    private final Object saving = new Object();
    // when the file was last looked at for changes made by another program, and how often that is done
    private volatile long lookedAt = System.nanoTime();
    volatile long lookEvery = 2_000_000_000L; // nanoseconds; the tests do not wait
    private volatile Consumer<String> warn = text -> {};
    private final boolean[] twoStepNeeded = new boolean[Role.values().length];
    // minutes without activity after which a session ends (0 = never)
    private final int idleMinutes = Math.max(0, Integer.getInteger(IDLE_PROPERTY, IDLE_MINUTES));

    /**
     * @param file the accounts file, or null to keep accounts in memory only (tests)
     * @throws IOException if there were accounts and they cannot be read, not even from the copy
     */
    public Accounts(Path file) throws IOException {
        String roles = System.getProperty(TWO_STEP_ROLES, "ADMIN,OFFICER");
        for (String r : roles.split(","))
            for (Role role : Role.values())
                if (role.name().equals(r.trim().toUpperCase(Locale.ROOT))) twoStepNeeded[role.ordinal()] = true;
        this.file = file == null ? null : new AccountsFile(file);
        if (this.file != null) this.file.read(this::load);
    }

    /** Adds a place where audit entries are kept for good. */
    public void addSink(Sink s) {
        addSink(s, new LinkedList<>());
    }

    /**
     * Adds a place where audit entries are kept for good.
     *
     * @param missing earlier entries it does not have yet: they are written before the next one
     */
    public void addSink(Sink s, LinkedList<Entry> missing) {
        trail.addSink(s, missing);
    }

    /** Sets who is told about things the control room should know, such as somebody guessing at an authenticator code. */
    public void onWarning(Consumer<String> to) {
        warn = to;
        if (file != null && file.problem() != null) to.accept(file.problem());
    }

    /** @return true if there are users (then everybody must sign in, also if all of them are switched off) */
    public synchronized boolean hasUsers() {
        return !users.isEmpty();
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
        return name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
    }

    /** Audit entries collected while this object's lock is held, written once it is released. */
    private final class Notes {
        private final LinkedList<Runnable> list = new LinkedList<>();

        void add(LocalDateTime at, String user, String role, String action, String summary, boolean ok) {
            list.addLast(() -> record(at, user, role, action, summary, ok));
        }

        void add(LocalDateTime at, User u, String action, String summary, boolean ok) {
            add(at, u.name, u.role.name(), action, summary, ok);
        }

        void write() {
            while (!list.isEmpty()) list.removeFirst().run();
        }
    }

    // ---------------------------------------------------------------- users

    /**
     * Adds a user or changes an existing user's role and password.
     *
     * @param password new password, or null to keep the current one (existing users only)
     * @return null if done, otherwise why it was refused
     */
    public String setUser(String name, Role role, String password) {
        if (name == null || !name.trim().matches("[A-Za-z0-9._-]{2,40}"))
            return "user name must be 2 to 40 letters, digits, dots, dashes or underscores";
        if (role == null) return "role must be OPERATOR, OFFICER or ADMIN";
        if (password != null) {
            String weak = Passwords.weak(name.trim(), password);
            if (weak != null) return weak;
        }
        String[] secret = password == null ? null : hashed(password);
        String refused = keep(name.trim(), role, secret);
        return refused != null ? refused : saveQuietly();
    }

    // {salt, hash} of a new password
    private String[] hashed(String password) {
        String salt = Passwords.salt(random);
        return new String[] {salt, Passwords.hash(password, salt)};
    }

    /** Stores a user in memory. @param secret salt and hash, or null to keep them. @return why not, or null */
    private synchronized String keep(String name, Role role, String[] secret) {
        User u = users.search(key(name));
        if (u == null && secret == null) return "a new user needs a password";
        if (u != null && u.role == Role.ADMIN && role != Role.ADMIN && activeAdmins() == 1 && u.active)
            return "the last administrator cannot lose the ADMIN role";
        if (u == null) users.insert(key(name), u = new User(name, role));
        u.unsaved = true;
        u.role = role;
        if (secret == null) return null;
        u.salt = secret[0];
        u.hash = secret[1];
        guard.forget(key(name));
        endSessions(u.name); // a new password signs the user out everywhere
        return null;
    }

    /**
     * Switches a user on or off. A user who is switched off cannot log in and is signed out.
     *
     * @return null if done, otherwise why it was refused
     */
    public String setActive(String name, boolean active) {
        synchronized (this) {
            User u = user(name);
            if (u == null) return "no user " + name;
            if (!active && u.role == Role.ADMIN && u.active && activeAdmins() == 1)
                return "the last administrator cannot be switched off";
            u.active = active;
            u.unsaved = true;
            if (!active) endSessions(u.name);
        }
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
    public String setDirectoryUser(String name, Role role) {
        if (name == null || !name.trim().matches("[A-Za-z0-9._-]{2,40}"))
            return "user name must be 2 to 40 letters, digits, dots, dashes or underscores";
        if (role == null) return "role must be OPERATOR, OFFICER or ADMIN";
        String refused = keep(name.trim(), role, new String[] {"-", LDAP});
        return refused != null ? refused : saveQuietly();
    }

    /** @return true if the user signs in with the company directory */
    public synchronized boolean isDirectoryUser(String name) {
        User u = user(name);
        return u != null && LDAP.equals(u.hash);
    }

    // ---------------------------------------------------------------- passwords

    /**
     * A signed-in user changes their own password. The current one is checked first, with the same limit on wrong
     * attempts as a sign-in: an unattended screen must not become a place to guess at a password.
     *
     * @param device where the request comes from
     * @return null if done, otherwise why not
     */
    public String changePassword(String name, String current, String next, LocalDateTime now, String device) {
        if (name == null) return "no user " + name;
        Notes notes = new Notes();
        try {
            String salt, hash;
            synchronized (this) {
                User u = user(name);
                if (u == null) return "no user " + name;
                if (LDAP.equals(u.hash))
                    return "this user signs in with the company directory: change the password there";
                SignInGuard.Lock lock = guard.check(key(name), device, now);
                if (lock != null) return lock.text();
                salt = u.salt;
                hash = u.hash;
            }
            String weak = Passwords.weak(name.trim(), next == null ? "" : next);
            boolean right = Passwords.matches(current, salt, hash);
            String[] secret = right && weak == null ? hashed(next) : null;
            synchronized (this) {
                User u = user(name);
                if (u == null || !hash.equals(u.hash)) return "the password was changed meanwhile: sign in again";
                if (!right) {
                    wrong(u.name, u.role.name(), "wrong current password", "password", device, now, notes);
                    return "the current password is wrong";
                }
                if (weak != null) return weak;
                String refused = keep(u.name, u.role, secret);
                if (refused != null) return refused;
                notes.add(now, u, "password", "password changed", true);
            }
            return saveQuietly();
        } catch (Passwords.Busy e) {
            return e.getMessage();
        } finally {
            notes.write();
        }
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
        String code = readableCode();
        resets.insert(key(name), new Object[] {tokenKey(code), WallTime.plus(now, Duration.ofMinutes(RESET_MINUTES))});
        return code;
    }

    // 10 letters and digits that are easy to read out and to type: no 0/O and no 1/I
    private String readableCode() {
        String alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
        StringBuilder sb = new StringBuilder();
        for (int k = 0; k < 10; k++) sb.append(alphabet.charAt(random.nextInt(alphabet.length())));
        return sb.toString();
    }

    /**
     * Sets a new password with a reset code. A wrong code counts as a wrong password (lock).
     *
     * @param device where the request comes from
     * @return null if done, otherwise why not
     */
    public String resetPassword(String name, String code, String next, LocalDateTime now, String device) {
        Notes notes = new Notes();
        try {
            String weak = Passwords.weak(key(name), next == null ? "" : next);
            String[] secret = weak == null ? hashed(next) : null;
            synchronized (this) {
                User u = user(name);
                Object[] r = resets.search(key(name));
                SignInGuard.Lock lock = guard.check(key(name), device, now);
                if (lock != null) return lock.text();
                if (u == null || r == null || code == null) {
                    wrong(name, "-", "no reset code issued", "password reset", device, now, notes);
                    return "no valid reset code for this user: ask an administrator";
                }
                if (WallTime.after(now, (LocalDateTime) r[1])) {
                    resets.delete(key(name));
                    return "the reset code has expired: ask an administrator for a new one";
                }
                if (!same(tokenKey(code.trim().toUpperCase(Locale.ROOT)), (String) r[0])) {
                    wrong(u.name, u.role.name(), "wrong reset code", "password reset", device, now, notes);
                    return "wrong reset code";
                }
                if (weak != null) return weak;
                String refused = keep(u.name, u.role, secret);
                if (refused != null) return refused;
                resets.delete(key(name));
                notes.add(now, u, "password reset", "new password set with a reset code", true);
            }
            return saveQuietly();
        } catch (Passwords.Busy e) {
            return e.getMessage();
        } finally {
            notes.write();
        }
    }

    // compares in constant time, so the time taken does not tell how much of a hash matched
    private static boolean same(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.US_ASCII), b.getBytes(StandardCharsets.US_ASCII));
    }

    /** @return true if this is the user's password now (nothing is counted or logged) */
    boolean isPassword(String name, String password) {
        String salt, hash;
        synchronized (this) {
            User u = user(name);
            if (u == null || u.hash == null || LDAP.equals(u.hash) || password.isEmpty()) return false;
            salt = u.salt;
            hash = u.hash;
        }
        return Passwords.matches(password, salt, hash);
    }

    // ---------------------------------------------------------------- signing in

    /** Changes a password at this computer. */
    public String changePassword(String name, String current, String next, LocalDateTime now) {
        return changePassword(name, current, next, now, HERE);
    }

    /** Sets a new password with a reset code at this computer. */
    public String resetPassword(String name, String code, String next, LocalDateTime now) {
        return resetPassword(name, code, next, now, HERE);
    }

    /** Why a sign-in was refused, or the new session. */
    public static final class Login {
        /** The session token, or null if refused. */
        public final String token;
        /** True if the password was right but the authenticator code is missing or wrong. */
        public final boolean needCode;
        /** True if the session may only set up two-step sign-in, which the user's role requires. */
        public final boolean setUpOnly;
        /** Why it was refused, for the person signing in; null if they are signed in. */
        public final String refused;
        /** The web answer that fits: 200, 401 (wrong), 429 (too many attempts) or 503 (try again later). */
        public final int status;

        private Login(String token, boolean needCode, boolean setUpOnly, String refused, int status) {
            this.token = token;
            this.needCode = needCode;
            this.setUpOnly = setUpOnly;
            this.refused = refused;
            this.status = status;
        }

        static Login no(int status, String why) {
            return new Login(null, false, false, why, status);
        }

        static Login code(String why) {
            return new Login(null, true, false, why, 401);
        }
    }

    private static final String WRONG = "wrong user name or password, or the account is switched off";

    /**
     * Checks a password and opens a session, for a sign-in at this computer.
     *
     * @return the session token, or null if it was refused (the reason is in the audit log)
     */
    public String login(String name, String password, LocalDateTime now) {
        return login(name, password, null, now, HERE).token;
    }

    /** Checks a password and code and opens a session, for a sign-in at this computer. */
    public Login login(String name, String password, String code, LocalDateTime now) {
        return login(name, password, code, now, HERE);
    }

    /**
     * Checks a password and, for users with two-step sign-in, the 6-digit code of their
     * authenticator app, and opens a session. A wrong code counts as a wrong password. A user whose
     * role requires two-step sign-in and who has not set it up gets a session that can only set it up.
     *
     * @param device where the request comes from (an address): wrong attempts count for that device
     */
    public Login login(String name, String password, String code, LocalDateTime now, String device) {
        Notes notes = new Notes();
        Login done;
        try {
            done = check(name, password, code, now, "login", device, notes, u -> {
                String token = token();
                lastNow = now;
                sessions.insert(
                        tokenKey(token),
                        new Session(u.name, WallTime.plus(now, Duration.ofHours(SESSION_HOURS)), now));
                boolean setUp = mustSetUpTwoStep(u);
                notes.add(
                        now,
                        u,
                        "login",
                        u.totp != null
                                ? "signed in (two-step)"
                                : setUp ? "signed in to set up two-step sign-in only" : "signed in",
                        true);
                return new Login(token, false, setUp, null, 200);
            });
        } finally {
            notes.write();
        }
        if (done.token != null) saveQuietly(); // the session survives a restart of the server
        return done;
    }

    /**
     * What came of checking somebody at this computer.
     *
     * @param who      the person, or null if refused; one who must first set up two-step sign-in has {@link Who#setUpOnly}
     * @param refused  why not, for the person, or null
     * @param needCode true if the password was right but the authenticator code is missing or wrong
     */
    public record Approval(Who who, String refused, boolean needCode) {}

    /**
     * Checks a user's password (and code) without opening a session: for a desktop window and for
     * an officer approving something at an operator's desk. Wrong answers count towards the lock.
     *
     * @return the user, or null if refused (the reason is in the audit log); a user who must first
     *         set up two-step sign-in comes back with {@link Who#setUpOnly}
     */
    public Who verify(String name, String password, String code, LocalDateTime now, String action) {
        return approve(name, password, code, now, action).who();
    }

    /** Finishes the set-up of two-step sign-in for somebody {@link #approve} let in only for that. */
    public Approval finishSetUp(Who w, String code, LocalDateTime now) {
        String refused = confirmTwoStep(w.name, code, now);
        return refused == null
                ? new Approval(new Who(w.name, w.role, null), null, false)
                : new Approval(null, refused, true);
    }

    /** Like {@link #verify}, and says why somebody was refused. */
    public Approval approve(String name, String password, String code, LocalDateTime now, String action) {
        Who[] who = {null};
        Notes notes = new Notes();
        Login done;
        try {
            done = check(name, password, code, now, action, HERE, notes, u -> {
                boolean setUp = mustSetUpTwoStep(u);
                notes.add(
                        now,
                        u,
                        action,
                        setUp ? "password checked, two-step sign-in must be set up first" : "password checked",
                        !setUp);
                who[0] = new Who(u.name, u.role, null, setUp);
                return new Login("checked", false, setUp, null, 200);
            });
        } finally {
            notes.write();
        }
        if (done.token != null) saveQuietly(); // the code that was used does not work again after a restart
        return new Approval(who[0], done.refused, done.needCode);
    }

    /** What to do, still under the lock, once name, password and code are right. */
    private interface Accepted {
        Login with(User u);
    }

    /**
     * Checks name, password and code. The slow part, working out the hash or asking the company directory, is done
     * without the lock; what is decided afterwards is decided about the user as they are then.
     */
    private Login check(
            String name,
            String password,
            String code,
            LocalDateTime now,
            String action,
            String device,
            Notes notes,
            Accepted accepted) {
        String salt = null, hash = null;
        lookForChanges();
        synchronized (this) {
            SignInGuard.Lock lock = guard.check(key(name), device, now);
            if (lock != null) {
                if (lock.first()) notes.add(now, shown(name), "-", action, lock.text() + " (" + device + ")", false);
                return Login.no(429, lock.text());
            }
            User u = user(name);
            if (u != null && u.active) {
                salt = u.salt;
                hash = u.hash;
            }
        }
        boolean right = false, unknown = hash == null;
        Directory.Check dir = null;
        String[] better = null;
        try {
            if (LDAP.equals(hash)) dir = Directory.check(key(name), password);
            else if (unknown && user(name) == null && Directory.mayMakeAccount(name))
                dir = Directory.check(name.trim(), password);
            else if (unknown) Passwords.pretend(password);
            else {
                right = Passwords.matches(password, salt, hash);
                if (right && Passwords.outdated(hash)) better = hashed(password);
            }
        } catch (Passwords.Busy e) {
            return Login.no(503, e.getMessage());
        }
        if (dir != null && dir.problem() != null) {
            // the directory's fault, not the person's: it does not count towards a lock
            notes.add(now, shown(name), "-", action, "the company directory did not answer: " + dir.problem(), false);
            warnDirectory(now, dir.problem());
            return Login.no(
                    503,
                    "the company directory cannot be asked at the moment: try again shortly, or sign in with an account "
                            + "that has its own CrowdWatch password");
        }
        synchronized (this) {
            if (dir != null) {
                right = dir.passwordRight();
                if (right && dir.refused() != null) {
                    notes.add(now, shown(name), "-", action, dir.refused(), false);
                    return Login.no(401, WRONG);
                }
                if (right && user(name) == null) {
                    keep(name.trim(), dir.role(), new String[] {"-", LDAP});
                    notes.add(
                            now,
                            user(name),
                            action,
                            "account made from the company directory (group for " + dir.role() + ")",
                            true);
                }
            }
            User u = user(name);
            if (u == null || !u.active || (hash != null && !hash.equals(u.hash))) {
                String why = "unknown or switched-off user";
                wrong(name, "-", why, action, device, now, notes);
                return Login.no(401, WRONG);
            }
            if (!right) {
                wrong(u.name, u.role.name(), "wrong password", action, device, now, notes);
                return Login.no(401, WRONG);
            }
            if (dir != null) followDirectoryRole(u, dir, now, action, notes);
            if (u.totp != null) {
                Login no = checkCode(u, code, now, action, device, notes);
                if (no != null) return no;
            }
            guard.right(key(name), device, now);
            if (better != null) {
                u.salt = better[0];
                u.hash = better[1];
                u.unsaved = true;
            }
            return accepted.with(u);
        }
    }

    /** @return why the authenticator code is not accepted, or null; an accepted code is used up */
    private Login checkCode(User u, String code, LocalDateTime now, String action, String device, Notes notes) {
        if (code == null || code.isBlank()) {
            notes.add(now, u, action, "password right, code from the authenticator app needed", false);
            return Login.code("enter the 6-digit code from your authenticator app");
        }
        long step = Totp.step(u.totp, code, now);
        if (step > u.usedStep) {
            u.usedStep = step;
            u.unsaved = true;
            return null;
        }
        if (step > 0) {
            notes.add(now, u, action, "authenticator code used a second time", false);
            return Login.code("this code was used already: wait for the next one in your app");
        }
        if (wrong(u.name, u.role.name(), "wrong authenticator code", action, device, now, notes))
            warn.accept("Somebody at " + device + " knows the password of " + u.name + " and has entered " + MAX_FAILURES
                    + " wrong authenticator codes. If it was not " + u.name + ", change the password now");
        return Login.code("wrong code from the authenticator app");
    }

    /** Counts a wrong attempt and writes it down. @return true if it locked the name for this device */
    private boolean wrong(
            String name, String role, String why, String action, String device, LocalDateTime now, Notes notes) {
        boolean locked = guard.wrong(key(name), device, now);
        notes.add(
                now,
                shown(name),
                role,
                action,
                why + " (" + device + ")" + (locked ? ": locked there for " + LOCK_MINUTES + " min" : ""),
                false);
        return locked;
    }

    // a name as typed by somebody who is not signed in: it may be a password typed in the wrong box
    private String shown(String name) {
        if (name == null || name.isBlank()) return "?";
        User u = user(name);
        return u != null ? u.name : "unknown (" + name.trim().length() + " characters)";
    }

    private LocalDateTime directorySaid;

    private void warnDirectory(LocalDateTime now, String problem) {
        synchronized (this) {
            if (directorySaid != null && WallTime.between(directorySaid, now).toMinutes() < 10) return;
            directorySaid = now;
        }
        warn.accept("The company directory does not answer (" + problem
                + "): people who sign in with it cannot. Accounts with their own CrowdWatch password still can");
    }

    /** @return true if the role of this user requires two-step sign-in */
    public synchronized boolean twoStepRequired(String name) {
        User u = user(name);
        return u != null && twoStepNeeded[u.role.ordinal()];
    }

    private boolean mustSetUpTwoStep(User u) {
        return twoStepNeeded[u.role.ordinal()] && u.totp == null;
    }

    // a directory user's role follows their directory group; sessions opened with the old role end
    private void followDirectoryRole(User u, Directory.Check dir, LocalDateTime now, String action, Notes notes) {
        if (dir.role() == null || dir.role() == u.role) return;
        notes.add(
                now,
                u.name,
                dir.role().name(),
                action,
                "role from the company directory: " + dir.role() + " (was " + u.role + ")",
                true);
        u.role = dir.role();
        u.unsaved = true;
        endSessions(u.name);
    }

    // ---------------------------------------------------------------- two-step sign-in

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
    public String confirmTwoStep(String name, String code, LocalDateTime now) {
        synchronized (this) {
            User u = user(name);
            if (u == null) return "no user " + name;
            if (u.pendingTotp == null) return "start the set-up first";
            long step = Totp.step(u.pendingTotp, code, now);
            if (step <= 0) return "the code does not match: check the phone's clock and try the newest code";
            u.totp = u.pendingTotp;
            u.unsaved = true;
            u.usedStep = step;
            u.pendingTotp = null;
        }
        return saveQuietly();
    }

    /** Switches two-step sign-in off for a user (by an administrator, who has checked who is asking). */
    public String stopTwoStep(String name) {
        synchronized (this) {
            User u = user(name);
            if (u == null) return "no user " + name;
            u.totp = null;
            u.unsaved = true;
            u.pendingTotp = null;
        }
        return saveQuietly();
    }

    /**
     * A signed-in user switches their own two-step sign-in off with a current code. Wrong codes count as at a sign-in.
     *
     * @return null if done, otherwise why not
     */
    public String stopTwoStep(String name, String code, LocalDateTime now, String device) {
        Notes notes = new Notes();
        try {
            synchronized (this) {
                User u = user(name);
                if (u == null || u.totp == null) return "two-step sign-in is not on";
                SignInGuard.Lock lock = guard.check(key(name), device, now);
                if (lock != null) return lock.text();
                if (code == null || code.isBlank()) return "enter the current code from your app to switch it off";
                Login no = checkCode(u, code, now, "two-step off", device, notes);
                if (no != null) return no.refused;
            }
            return stopTwoStep(name);
        } finally {
            notes.write();
        }
    }

    // ---------------------------------------------------------------- sessions

    /** Ends one session (sign out). */
    public void logout(String token) {
        boolean ended;
        synchronized (this) {
            ended = token != null && sessions.delete(tokenKey(token));
        }
        if (ended) saveQuietly();
    }

    private String token() {
        byte[] b = new byte[32];
        random.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    // sessions are kept by the SHA-256 of their token, so the accounts file never holds a usable token
    private static String tokenKey(String token) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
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
    public Who session(String token, LocalDateTime now, boolean active) {
        if (token == null) return null;
        String k = tokenKey(token);
        User idle;
        lookForChanges();
        synchronized (this) {
            if (now != null) lastNow = now;
            Session s = sessions.search(k);
            if (s == null) return null;
            User u = user(s.user);
            if (WallTime.after(now, s.expires) || u == null || !u.active) {
                sessions.delete(k);
                return null;
            }
            if (s.locked) return null;
            if (idleMinutes == 0
                    || s.lastSeen == null
                    || WallTime.between(s.lastSeen, now).toMinutes() < idleMinutes) {
                if (active || s.lastSeen == null) s.lastSeen = now;
                return new Who(u.name, u.role, null, mustSetUpTwoStep(u));
            }
            s.locked = true;
            idle = u;
        }
        record(
                now,
                idle.name,
                idle.role.name(),
                "logout",
                "signed out after " + idleMinutes + " minutes without activity",
                true);
        saveQuietly();
        return null;
    }

    /**
     * Whether a console may be told that there is an SOS: while somebody is signed in to it, and also after the session has
     * ended because nobody touched it, until {@link #SESSION_HOURS} hours after the sign-in. Signing out ends that as well.
     *
     * @return whose session it is, or null if the token is unknown or expired or the user has been switched off
     */
    public synchronized String watcher(String token, LocalDateTime now) {
        Session s = token == null ? null : sessions.search(tokenKey(token));
        User u = s == null ? null : user(s.user);
        return u == null || !u.active || WallTime.after(now, s.expires) ? null : u.name;
    }

    /** @return the minutes without activity after which a session ends (0 = never) */
    public int idleMinutes() {
        return idleMinutes;
    }

    // ---------------------------------------------------------------- scout devices

    /**
     * Issues a new device code for a unit; the unit's previous code stops working.
     *
     * @return the code: 10 letters and digits, easy to type on a phone
     */
    public String issueDevice(String unit) {
        String code;
        synchronized (this) {
            dropDevice(unit);
            code = readableCode();
            devices.insert(tokenKey(code), unit);
            devicesUnsaved = true;
        }
        saveQuietly();
        return code;
    }

    private boolean dropDevice(String unit) {
        boolean had = false;
        for (String c : devices.keysInOrder())
            if (devices.search(c).equalsIgnoreCase(unit)) {
                devices.delete(c);
                devicesUnsaved = had = true;
            }
        return had;
    }

    /** Cancels the device code of a unit. @return true if it had one */
    public boolean revokeDevice(String unit) {
        boolean had;
        synchronized (this) {
            had = dropDevice(unit);
        }
        if (had) saveQuietly();
        return had;
    }

    /** @return the caller for a device code, or null if the code is unknown */
    public Who device(String code) {
        if (code == null) return null;
        String k = tokenKey(code.trim().toUpperCase(Locale.ROOT));
        synchronized (this) {
            String unit = devices.search(k);
            return unit == null ? null : new Who("device " + unit, null, unit);
        }
    }

    /** @return true if the unit has a device code */
    public synchronized boolean hasDevice(String unit) {
        for (String u : devices.inOrder()) if (u.equalsIgnoreCase(unit)) return true;
        return false;
    }

    // ---------------------------------------------------------------- the audit log

    /**
     * Writes one entry to the audit log (memory, then every sink). A failing sink never stops
     * the request it records: the entry is written when it works again.
     */
    public void record(LocalDateTime at, String user, String role, String action, String summary, boolean ok) {
        trail.record(at, user, role, action, summary, ok);
    }

    /** Before the program stops: tries once more to write the entries a sink could not take. */
    public void finishAudit() {
        trail.writeWaiting();
    }

    /**
     * Sets the key that links audit entries and the newest entry already kept, so numbering and
     * linking go on from there after a restart.
     *
     * @param key  the chain key (null = plain SHA-256)
     * @param seq  number of the newest entry kept (-1 = none)
     * @param hash its hash (ignored if seq is -1)
     */
    public void continueChain(byte[] key, long seq, String hash) {
        trail.continueFrom(key, seq, hash);
    }

    /** @return the chain key (null = plain SHA-256) */
    public byte[] chainKey() {
        return trail.key();
    }

    /** Sets how {@link #checkAudit()} reads the kept copies of the log. */
    public void auditCheck(Supplier<AuditChain.Result> how) {
        trail.checkWith(how);
    }

    /** @return what a check of the kept copies of the audit log found (memory only if none is set) */
    public AuditChain.Result checkAudit() {
        return trail.check();
    }

    /** @return the number of the newest audit entry written (-1 = none) */
    public long chainHead() {
        return trail.head();
    }

    /** @return the newest audit entries, newest first, at most {@code max} */
    public Entry[] recentAudit(int max) {
        return trail.recent(max);
    }

    // ---------------------------------------------------------------- file

    /*
     * File format, one record a line, fields separated by '|':
     *   user|name|ROLE|active(1/0)|salt|hash[|two-step secret]
     *   step|name|number   (the last authenticator code used, as the number of its 30-second step)
     *   device|SHA-256 of the code|unit   (a plain code from an earlier version is hashed when read)
     *   session|SHA-256 of the token|user|expiry   (signed-in users stay signed in after a restart)
     *   locked|SHA-256 of the token|user|expiry   (one that ended because nobody used it, see watcher)
     * Never add a field to the user line: a version that does not know it would leave the user out.
     */
    private void load(String[] lines, boolean sealed) {
        AVLTree<String, User> us = new AVLTree<>();
        AVLTree<String, String> ds = new AVLTree<>();
        AVLTree<String, Session> ss = new AVLTree<>();
        for (String line : lines) {
            String[] f = line.split("\\|", -1);
            switch (f[0]) {
                case "user" -> us.insert(key(field(f, 1)), readUser(f));
                case "step" -> {
                    User u = us.search(key(field(f, 1)));
                    if (u != null) u.usedStep = Long.parseLong(field(f, 2));
                }
                case "device" -> {
                    String c = field(f, 1);
                    ds.insert(c.matches("[0-9a-f]{64}") ? c : tokenKey(c.toUpperCase(Locale.ROOT)), field(f, 2));
                }
                case "session", "locked" -> {
                    try {
                        Session s = new Session(field(f, 2), LocalDateTime.parse(field(f, 3)), null);
                        s.locked = f[0].equals("locked");
                        ss.insert(field(f, 1), s);
                    } catch (DateTimeParseException e) {
                        Log.warn("a saved session could not be read: that person signs in again");
                    }
                }
                default -> {} // notes, the checksum, and what a later version may add
            }
        }
        if (us.isEmpty() && ds.isEmpty() && !sealed) throw new IllegalArgumentException("there are no users in it");
        synchronized (this) {
            merge(us, ds, ss);
        }
    }

    /**
     * Takes over what was read. At the start that is everything. Later it is what another program wrote: what was changed
     * here and is not saved yet stays as it is here, and whoever is signed in stays so unless their account changed.
     */
    private void merge(AVLTree<String, User> us, AVLTree<String, String> ds, AVLTree<String, Session> ss) {
        for (User here : users.inOrder()) {
            User there = us.search(key(here.name));
            if (here.unsaved || there == null) us.insert(key(here.name), here);
            else {
                there.usedStep = Math.max(there.usedStep, here.usedStep);
                there.pendingTotp = here.pendingTotp;
            }
        }
        for (String k : sessions.keysInOrder()) {
            Session s = sessions.search(k);
            User before = users.search(key(s.user)), now = us.search(key(s.user));
            if (now != null && now.active && now.role == before.role && now.hash.equals(before.hash)) ss.insert(k, s);
            else ss.delete(k);
        }
        users = us;
        if (!devicesUnsaved) devices = ds;
        sessions = ss;
    }

    /** Notices a user added or switched off on the command line while this server runs. */
    private void lookForChanges() {
        if (file == null || System.nanoTime() - lookedAt < lookEvery) return;
        lookedAt = System.nanoTime();
        if (!file.changedOutside()) return;
        synchronized (saving) {
            if (file.changedOutside()) file.readAgain(this::load);
        }
    }

    private static String field(String[] f, int k) {
        if (k >= f.length) throw new IllegalArgumentException("a line for a " + f[0] + " is cut off");
        return f[k];
    }

    private static User readUser(String[] f) {
        // the VIEWER role of earlier versions was removed: such a user is kept, but switched off
        // until an administrator gives them a role, so nobody gains rights by the upgrade
        boolean oldViewer = field(f, 2).equals("VIEWER");
        User u = new User(field(f, 1), oldViewer ? Role.OPERATOR : Role.valueOf(f[2]));
        u.active = field(f, 3).equals("1") && !oldViewer;
        u.salt = field(f, 4);
        u.hash = field(f, 5);
        if (u.name.isBlank() || !(u.hash.equals(LDAP) || Passwords.complete(u.hash)))
            throw new IllegalArgumentException("a line for a user is cut off");
        if (f.length > 6 && !f[6].isEmpty()) u.totp = f[6];
        return u;
    }

    private synchronized String content() {
        StringBuilder sb = new StringBuilder();
        devicesUnsaved = false;
        for (User u : users.inOrder()) {
            u.unsaved = false;
            sb.append(line("user", u.name, u.role, u.active ? 1 : 0, u.salt, u.hash));
            if (u.totp != null) sb.insert(sb.length() - 1, "|" + u.totp);
        }
        for (User u : users.inOrder()) if (u.usedStep > 0) sb.append(line("step", u.name, u.usedStep));
        for (String c : devices.keysInOrder()) sb.append(line("device", c, devices.search(c)));
        // sessions that expired over a day ago are left out; with no time given yet, all are kept
        for (String k : sessions.keysInOrder()) {
            Session s = sessions.search(k);
            if (lastNow == null || s.expires.isAfter(lastNow.minusDays(1)))
                sb.append(line(s.locked ? "locked" : "session", k, s.user, s.expires));
        }
        return sb.toString();
    }

    private static String line(Object... fields) {
        StringBuilder sb = new StringBuilder();
        for (Object f : fields) sb.append(sb.length() == 0 ? "" : "|").append(f);
        return sb.append('\n').toString();
    }

    /** Writes the file. Do not call it while holding this object's lock: a disk can be slow. */
    public void save() throws IOException {
        if (file == null) return;
        synchronized (saving) {
            if (file.changedOutside()) file.readAgain(this::load);
            file.write(content()); // read when it is this save's turn, so the last one writes the newest
        }
    }

    private String saveQuietly() {
        try {
            save();
            return null;
        } catch (IOException e) {
            Log.error("the accounts file could not be written", e);
            return "saved in memory, but the accounts file could not be written: " + e.getMessage();
        }
    }

    /**
     * A sink that appends every entry to a daily text file in a folder (audit-YYYY-MM-DD.log).
     */
    public static Sink dailyFile(Path folder) {
        return e -> {
            try {
                SafeFile.append(
                        folder.resolve("audit-" + e.at.toLocalDate() + ".log"),
                        AuditChain.line(e) + System.lineSeparator());
            } catch (IOException ex) {
                throw new java.io.UncheckedIOException(ex);
            }
        };
    }
}
