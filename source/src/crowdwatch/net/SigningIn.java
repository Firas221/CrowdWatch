package crowdwatch.net;

import crowdwatch.util.WallTime;
import java.time.LocalDateTime;

/**
 * Checks a name, a password and the code of an authenticator app, for a sign-in or for somebody who approves something at
 * another person's desk. The slow part, working out a hash or asking the company directory, is done without the lock of
 * the {@link Accounts}; whoever calls {@link #checkCode} or {@link #wrong} holds it.
 */
final class SigningIn {
    private final Accounts accounts;

    SigningIn(Accounts accounts) {
        this.accounts = accounts;
    }

    private static final String WRONG = "wrong user name or password, or the account is switched off";

    /**
     * Checks a password and, for users with two-step sign-in, the 6-digit code of their
     * authenticator app, and opens a session. A wrong code counts as a wrong password. A user whose
     * role requires two-step sign-in and who has not set it up gets a session that can only set it up.
     *
     * @param device where the request comes from (an address): wrong attempts count for that device
     */
    Accounts.Login login(String name, String password, String code, LocalDateTime now, String device) {
        AuditNotes notes = new AuditNotes(accounts);
        Accounts.Login done;
        try {
            done = check(name, password, code, now, "login", device, notes, u -> {
                String token = accounts.sessions.open(u, now);
                boolean setUp = accounts.twoStep.mustSetUp(u);
                notes.add(
                        now,
                        u,
                        "login",
                        u.totp != null
                                ? "signed in (two-step)"
                                : setUp ? "signed in to set up two-step sign-in only" : "signed in",
                        true);
                return new Accounts.Login(token, false, setUp, null, 200);
            });
        } finally {
            notes.write();
        }
        if (done.token != null) accounts.saved.saveQuietly(); // the session survives a restart of the server
        return done;
    }

    /** Like {@link Accounts#verify}, and says why somebody was refused. */
    Accounts.Approval approve(String name, String password, String code, LocalDateTime now, String action) {
        Accounts.Who[] who = {null};
        AuditNotes notes = new AuditNotes(accounts);
        Accounts.Login done;
        try {
            done = check(name, password, code, now, action, Accounts.HERE, notes, u -> {
                boolean setUp = accounts.twoStep.mustSetUp(u);
                notes.add(
                        now,
                        u,
                        action,
                        setUp ? "password checked, two-step sign-in must be set up first" : "password checked",
                        !setUp);
                who[0] = new Accounts.Who(u.name, u.role, null, setUp);
                return new Accounts.Login("checked", false, setUp, null, 200);
            });
        } finally {
            notes.write();
        }
        if (done.token != null) accounts.saved.saveQuietly(); // the code that was used does not work again after a restart
        return new Accounts.Approval(who[0], done.refused, done.needCode);
    }

    /** What to do, still under the lock, once name, password and code are right. */
    private interface Accepted {
        Accounts.Login with(Accounts.User u);
    }

    /**
     * Checks name, password and code. The slow part, working out the hash or asking the company directory, is done
     * without the lock; what is decided afterwards is decided about the user as they are then.
     */
    private Accounts.Login check(
            String name,
            String password,
            String code,
            LocalDateTime now,
            String action,
            String device,
            AuditNotes notes,
            Accepted accepted) {
        String salt = null, hash = null;
        accounts.saved.lookForChanges();
        synchronized (accounts) {
            SignInGuard.Lock lock = accounts.guard.check(Accounts.key(name), device, now);
            if (lock != null) {
                if (lock.first()) notes.add(now, shown(name), "-", action, lock.text() + " (" + device + ")", false);
                return Accounts.Login.no(429, lock.text());
            }
            Accounts.User u = accounts.user(name);
            if (u != null && u.active) {
                salt = u.salt;
                hash = u.hash;
            }
        }
        boolean right = false, unknown = hash == null;
        Directory.Check dir = null;
        String[] better = null;
        try {
            if (Accounts.LDAP.equals(hash)) dir = Directory.check(Accounts.key(name), password);
            else if (unknown && accounts.user(name) == null && Directory.mayMakeAccount(name))
                dir = Directory.check(name.trim(), password);
            else if (unknown) Passwords.pretend(password);
            else {
                right = Passwords.matches(password, salt, hash);
                if (right && Passwords.outdated(hash)) better = accounts.passwords.hashed(password);
            }
        } catch (Passwords.Busy e) {
            return Accounts.Login.no(503, e.getMessage());
        }
        if (dir != null && dir.problem() != null) {
            // the directory's fault, not the person's: it does not count towards a lock
            notes.add(now, shown(name), "-", action, "the company directory did not answer: " + dir.problem(), false);
            warnDirectory(now, dir.problem());
            return Accounts.Login.no(
                    503,
                    "the company directory cannot be asked at the moment: try again shortly, or sign in with an account "
                            + "that has its own CrowdWatch password");
        }
        synchronized (accounts) {
            if (dir != null) {
                right = dir.passwordRight();
                if (right && dir.refused() != null) {
                    notes.add(now, shown(name), "-", action, dir.refused(), false);
                    return Accounts.Login.no(401, WRONG);
                }
                if (right && accounts.user(name) == null) {
                    accounts.keep(name.trim(), dir.role(), new String[] {"-", Accounts.LDAP});
                    notes.add(
                            now,
                            accounts.user(name),
                            action,
                            "account made from the company directory (group for " + dir.role() + ")",
                            true);
                }
            }
            Accounts.User u = accounts.user(name);
            if (u == null || !u.active || (hash != null && !hash.equals(u.hash))) {
                String why = "unknown or switched-off user";
                wrong(name, "-", why, action, device, now, notes);
                return Accounts.Login.no(401, WRONG);
            }
            if (!right) {
                wrong(u.name, u.role.name(), "wrong password", action, device, now, notes);
                return Accounts.Login.no(401, WRONG);
            }
            if (dir != null) followDirectoryRole(u, dir, now, action, notes);
            if (u.totp != null) {
                Accounts.Login no = checkCode(u, code, now, action, device, notes);
                if (no != null) return no;
            }
            accounts.guard.right(Accounts.key(name), device, now);
            if (better != null) {
                u.salt = better[0];
                u.hash = better[1];
                u.unsaved = true;
            }
            return accepted.with(u);
        }
    }

    /** @return why the authenticator code is not accepted, or null; an accepted code is used up */
    Accounts.Login checkCode(Accounts.User u, String code, LocalDateTime now, String action, String device, AuditNotes notes) {
        if (code == null || code.isBlank()) {
            notes.add(now, u, action, "password right, code from the authenticator app needed", false);
            return Accounts.Login.code("enter the 6-digit code from your authenticator app");
        }
        long step = Totp.step(u.totp, code, now);
        if (step > u.usedStep) {
            u.usedStep = step;
            u.unsaved = true;
            return null;
        }
        if (step > 0) {
            notes.add(now, u, action, "authenticator code used a second time", false);
            return Accounts.Login.code("this code was used already: wait for the next one in your app");
        }
        if (wrong(u.name, u.role.name(), "wrong authenticator code", action, device, now, notes))
            accounts.warn("Somebody at " + device + " knows the password of " + u.name + " and has entered " + Accounts.MAX_FAILURES
                    + " wrong authenticator codes. If it was not " + u.name + ", change the password now");
        return Accounts.Login.code("wrong code from the authenticator app");
    }

    /** Counts a wrong attempt and writes it down. @return true if it locked the name for this device */
    boolean wrong(
            String name, String role, String why, String action, String device, LocalDateTime now, AuditNotes notes) {
        boolean locked = accounts.guard.wrong(Accounts.key(name), device, now);
        notes.add(
                now,
                shown(name),
                role,
                action,
                why + " (" + device + ")" + (locked ? ": locked there for " + Accounts.LOCK_MINUTES + " min" : ""),
                false);
        return locked;
    }

    // a name as typed by somebody who is not signed in: it may be a password typed in the wrong box
    private String shown(String name) {
        if (name == null || name.isBlank()) return "?";
        Accounts.User u = accounts.user(name);
        return u != null ? u.name : "unknown (" + name.trim().length() + " characters)";
    }

    private LocalDateTime directorySaid;

    private void warnDirectory(LocalDateTime now, String problem) {
        synchronized (accounts) {
            if (directorySaid != null && WallTime.between(directorySaid, now).toMinutes() < 10) return;
            directorySaid = now;
        }
        accounts.warn("The company directory does not answer (" + problem
                + "): people who sign in with it cannot. Accounts with their own CrowdWatch password still can");
    }

    // a directory user's role follows their directory group; sessions opened with the old role end
    private void followDirectoryRole(Accounts.User u, Directory.Check dir, LocalDateTime now, String action, AuditNotes notes) {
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
        accounts.sessions.end(u.name);
    }
}
