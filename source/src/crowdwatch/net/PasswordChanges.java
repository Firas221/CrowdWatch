package crowdwatch.net;

import crowdwatch.ds.AVLTree;
import crowdwatch.util.WallTime;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Locale;

/**
 * How a user gets another password: with the one they have, or with a code an administrator gave them. Wrong attempts
 * count as at a sign-in. Working out a hash is slow and is done without the lock of the {@link Accounts}; whoever calls
 * {@link #issueReset} holds it.
 */
final class PasswordChanges {
    private final Accounts accounts;

    PasswordChanges(Accounts accounts) {
        this.accounts = accounts;
    }

    // {salt, hash} of a new password
    String[] hashed(String password) {
        String salt = Passwords.salt(accounts.random);
        return new String[] {salt, Passwords.hash(password, salt)};
    }
    // user key -> { SHA-256 of the reset code, expiry }
    private final AVLTree<String, Object[]> resets = new AVLTree<>();

    /**
     * A signed-in user changes their own password. The current one is checked first, with the same limit on wrong
     * attempts as a sign-in: an unattended screen must not become a place to guess at a password.
     *
     * @param device where the request comes from
     * @return null if done, otherwise why not
     */
    String change(String name, String current, String next, LocalDateTime now, String device) {
        if (name == null) return "no user " + name;
        AuditNotes notes = new AuditNotes(accounts);
        try {
            String salt, hash;
            synchronized (accounts) {
                Accounts.User u = accounts.user(name);
                if (u == null) return "no user " + name;
                if (Accounts.LDAP.equals(u.hash))
                    return "this user signs in with the company directory: change the password there";
                SignInGuard.Lock lock = accounts.guard.check(Accounts.key(name), device, now);
                if (lock != null) return lock.text();
                salt = u.salt;
                hash = u.hash;
            }
            String weak = Passwords.weak(name.trim(), next == null ? "" : next);
            boolean right = Passwords.matches(current, salt, hash);
            String[] secret = right && weak == null ? hashed(next) : null;
            synchronized (accounts) {
                Accounts.User u = accounts.user(name);
                if (u == null || !hash.equals(u.hash)) return "the password was changed meanwhile: sign in again";
                if (!right) {
                    accounts.signingIn.wrong(u.name, u.role.name(), "wrong current password", "password", device, now, notes);
                    return "the current password is wrong";
                }
                if (weak != null) return weak;
                String refused = accounts.keep(u.name, u.role, secret);
                if (refused != null) return refused;
                notes.add(now, u, "password", "password changed", true);
            }
            return accounts.saved.saveQuietly();
        } catch (Passwords.Busy e) {
            return e.getMessage();
        } finally {
            notes.write();
        }
    }

    /**
     * An administrator issues a one-time reset code for a user who forgot their password; it is
     * valid for {@link Accounts#RESET_MINUTES} minutes and only its hash is kept.
     *
     * @return the code, or null if there is no such user (or it uses the company directory)
     */
    String issueReset(String name, LocalDateTime now) {
        Accounts.User u = accounts.user(name);
        if (u == null || Accounts.LDAP.equals(u.hash)) return null;
        String code = accounts.devices.readableCode();
        resets.insert(Accounts.key(name), new Object[] {Accounts.digest(code), WallTime.plus(now, Duration.ofMinutes(Accounts.RESET_MINUTES))});
        return code;
    }

    /**
     * Sets a new password with a reset code. A wrong code counts as a wrong password (lock).
     *
     * @param device where the request comes from
     * @return null if done, otherwise why not
     */
    String reset(String name, String code, String next, LocalDateTime now, String device) {
        AuditNotes notes = new AuditNotes(accounts);
        try {
            String weak = Passwords.weak(Accounts.key(name), next == null ? "" : next);
            String[] secret = weak == null ? hashed(next) : null;
            synchronized (accounts) {
                Accounts.User u = accounts.user(name);
                Object[] r = resets.search(Accounts.key(name));
                SignInGuard.Lock lock = accounts.guard.check(Accounts.key(name), device, now);
                if (lock != null) return lock.text();
                if (u == null || r == null || code == null) {
                    accounts.signingIn.wrong(name, "-", "no reset code issued", "password reset", device, now, notes);
                    return "no valid reset code for this user: ask an administrator";
                }
                if (WallTime.after(now, (LocalDateTime) r[1])) {
                    resets.delete(Accounts.key(name));
                    return "the reset code has expired: ask an administrator for a new one";
                }
                if (!same(Accounts.digest(code.trim().toUpperCase(Locale.ROOT)), (String) r[0])) {
                    accounts.signingIn.wrong(u.name, u.role.name(), "wrong reset code", "password reset", device, now, notes);
                    return "wrong reset code";
                }
                if (weak != null) return weak;
                String refused = accounts.keep(u.name, u.role, secret);
                if (refused != null) return refused;
                resets.delete(Accounts.key(name));
                notes.add(now, u, "password reset", "new password set with a reset code", true);
            }
            return accounts.saved.saveQuietly();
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
        synchronized (accounts) {
            Accounts.User u = accounts.user(name);
            if (u == null || u.hash == null || Accounts.LDAP.equals(u.hash) || password.isEmpty()) return false;
            salt = u.salt;
            hash = u.hash;
        }
        return Passwords.matches(password, salt, hash);
    }
}
