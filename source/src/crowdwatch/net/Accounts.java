package crowdwatch.net;

import crowdwatch.ds.AVLTree;
import crowdwatch.ds.LinkedList;
import crowdwatch.util.SafeFile;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.LocalDateTime;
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
public final class Accounts {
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

    // The users, and what the parts below keep in memory, are guarded by this object.
    AVLTree<String, User> users = new AVLTree<>();
    final SignInGuard guard = new SignInGuard();
    final Sessions sessions = new Sessions(this);
    final DeviceCodes devices = new DeviceCodes(this);
    final TwoStep twoStep = new TwoStep(this, System.getProperty(TWO_STEP_ROLES, "ADMIN,OFFICER"));
    final PasswordChanges passwords = new PasswordChanges(this);
    final SigningIn signingIn = new SigningIn(this);
    final SavedAccounts saved;
    final SecureRandom random = new SecureRandom();
    private final AuditTrail trail = new AuditTrail(5000, text -> this.warn.accept(text));
    private volatile Consumer<String> warn = text -> {};

    /**
     * @param file the accounts file, or null to keep accounts in memory only (tests)
     * @throws IOException if there were accounts and they cannot be read, not even from the copy
     */
    public Accounts(Path file) throws IOException {
        saved = new SavedAccounts(this, file);
        saved.read();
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
        if (saved.problem() != null) to.accept(saved.problem());
    }

    void warn(String what) {
        warn.accept(what);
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
    static String key(String name) {
        return name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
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
        String[] secret = password == null ? null : passwords.hashed(password);
        String refused = keep(name.trim(), role, secret);
        return refused != null ? refused : saved.saveQuietly();
    }

    /** Stores a user in memory. @param secret salt and hash, or null to keep them. @return why not, or null */
    synchronized String keep(String name, Role role, String[] secret) {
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
        sessions.end(u.name); // a new password signs the user out everywhere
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
            if (!active) sessions.end(u.name);
        }
        return saved.saveQuietly();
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
        return refused != null ? refused : saved.saveQuietly();
    }

    /** @return true if the user signs in with the company directory */
    public synchronized boolean isDirectoryUser(String name) {
        User u = user(name);
        return u != null && LDAP.equals(u.hash);
    }

    // ---------------------------------------------------------------- passwords

    /**
     * A signed-in user changes their own password ({@link PasswordChanges#change}).
     *
     * @param device where the request comes from
     * @return null if done, otherwise why not
     */
    public String changePassword(String name, String current, String next, LocalDateTime now, String device) {
        return passwords.change(name, current, next, now, device);
    }

    /**
     * An administrator issues a one-time reset code, valid for {@link #RESET_MINUTES} minutes.
     *
     * @return the code, or null if there is no such user (or it uses the company directory)
     */
    public synchronized String issueReset(String name, LocalDateTime now) {
        return passwords.issueReset(name, now);
    }

    /**
     * Sets a new password with a reset code. A wrong code counts as a wrong password (lock).
     *
     * @param device where the request comes from
     * @return null if done, otherwise why not
     */
    public String resetPassword(String name, String code, String next, LocalDateTime now, String device) {
        return passwords.reset(name, code, next, now, device);
    }

    /** Changes a password at this computer. */
    public String changePassword(String name, String current, String next, LocalDateTime now) {
        return changePassword(name, current, next, now, HERE);
    }

    /** Sets a new password with a reset code at this computer. */
    public String resetPassword(String name, String code, String next, LocalDateTime now) {
        return resetPassword(name, code, next, now, HERE);
    }

    // ---------------------------------------------------------------- signing in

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

        Login(String token, boolean needCode, boolean setUpOnly, String refused, int status) {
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
        return signingIn.login(name, password, code, now, device);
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
        return signingIn.approve(name, password, code, now, action);
    }

    /** @return the otpauth:// link for an authenticator app (it can be opened on the phone) */
    public static String twoStepLink(String name, String secret) {
        return "otpauth://totp/CrowdWatch:"
                + java.net.URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20") + "?secret=" + secret
                + "&issuer=CrowdWatch&digits=6&period=30";
    }

    /** @return true if the role of this user requires two-step sign-in */
    public synchronized boolean twoStepRequired(String name) {
        return twoStep.required(name);
    }

    /**
     * Starts setting up two-step sign-in ({@link TwoStep#start}).
     *
     * @return the secret for the authenticator app in Base32, or null if there is no such user
     */
    public synchronized String startTwoStep(String name) {
        return twoStep.start(name);
    }

    /** Switches two-step sign-in on with the code the app shows. @return null if done, otherwise why not */
    public String confirmTwoStep(String name, String code, LocalDateTime now) {
        return twoStep.confirm(name, code, now);
    }

    /** Switches two-step sign-in off for a user (by an administrator, who has checked who is asking). */
    public String stopTwoStep(String name) {
        return twoStep.stop(name);
    }

    /** A signed-in user switches their own two-step sign-in off with a current code. @return null if done, otherwise why not */
    public String stopTwoStep(String name, String code, LocalDateTime now, String device) {
        return twoStep.stop(name, code, now, device);
    }

    // ---------------------------------------------------------------- sessions

    /** Ends one session (sign out). */
    public void logout(String token) {
        sessions.logout(token);
    }

    // session tokens, device codes and reset codes are kept by their SHA-256, so the file never holds one that can be used
    static String digest(String secret) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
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
        return sessions.who(token, now, active);
    }

    /**
     * Whether a console may be told that there is an SOS, also after its session has ended because nobody touched it
     * ({@link Sessions#watcher}).
     *
     * @return whose session it is, or null
     */
    public synchronized String watcher(String token, LocalDateTime now) {
        return sessions.watcher(token, now);
    }

    /** @return the minutes without activity after which a session ends (0 = never) */
    public int idleMinutes() {
        return sessions.idleMinutes;
    }

    // ---------------------------------------------------------------- scout devices

    /**
     * Issues a new device code for a unit; the unit's previous code stops working.
     *
     * @return the code: 10 letters and digits, easy to type on a phone
     */
    public String issueDevice(String unit) {
        return devices.issue(unit);
    }

    /** Cancels the device code of a unit. @return true if it had one */
    public boolean revokeDevice(String unit) {
        return devices.revoke(unit);
    }

    /** @return what whoever has just changed something must know if it could not be written to the file yet, or "" */
    public String notSavedYet() {
        return saved.notSavedYet();
    }

    /** @return the caller for a device code, or null if the code is unknown */
    public Who device(String code) {
        return devices.who(code);
    }

    /** @return true if the unit has a device code */
    public synchronized boolean hasDevice(String unit) {
        return devices.has(unit);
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

    /** Writes the file. Do not call it while holding this object's lock: a disk can be slow. */
    public void save() throws IOException {
        saved.save();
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
