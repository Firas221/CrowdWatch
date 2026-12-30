package crowdwatch.net;

import java.time.LocalDateTime;
import java.util.Locale;

/**
 * Two-step sign-in: which roles must use it, and how a user sets it up and switches it off. Guarded by the lock of the
 * {@link Accounts}; whoever calls {@link #required}, {@link #mustSetUp} or {@link #start} holds it.
 */
final class TwoStep {
    private final Accounts accounts;

    /** @param roles the roles that must use it, with commas between them */
    TwoStep(Accounts accounts, String roles) {
        this.accounts = accounts;
        for (String r : roles.split(","))
            for (Accounts.Role role : Accounts.Role.values())
                if (role.name().equals(r.trim().toUpperCase(Locale.ROOT))) needed[role.ordinal()] = true;
    }

    private final boolean[] needed = new boolean[Accounts.Role.values().length];

    /** @return true if the role of this user requires two-step sign-in */
    boolean required(String name) {
        Accounts.User u = accounts.user(name);
        return u != null && needed[u.role.ordinal()];
    }

    boolean mustSetUp(Accounts.User u) {
        return needed[u.role.ordinal()] && u.totp == null;
    }

    /**
     * Starts setting up two-step sign-in for a user: makes a new secret that the user adds to an
     * authenticator app (Google Authenticator, Microsoft Authenticator, Aegis ...). It is used only
     * after {@link #confirm} with a code from the app, so a mistake cannot lock anyone out.
     *
     * @return the secret in Base32, or null if there is no such user
     */
    String start(String name) {
        Accounts.User u = accounts.user(name);
        if (u == null) return null;
        u.pendingTotp = Totp.newSecret(accounts.random);
        return u.pendingTotp;
    }

    /** Switches two-step sign-in on with the code the app shows. @return null if done, otherwise why not */
    String confirm(String name, String code, LocalDateTime now) {
        synchronized (accounts) {
            Accounts.User u = accounts.user(name);
            if (u == null) return "no user " + name;
            if (u.pendingTotp == null) return "start the set-up first";
            long step = Totp.step(u.pendingTotp, code, now);
            if (step <= 0) return "the code does not match: check the phone's clock and try the newest code";
            u.totp = u.pendingTotp;
            u.unsaved = true;
            u.usedStep = step;
            u.pendingTotp = null;
        }
        return accounts.saved.saveQuietly();
    }

    /** Switches two-step sign-in off for a user (by an administrator, who has checked who is asking). */
    String stop(String name) {
        synchronized (accounts) {
            Accounts.User u = accounts.user(name);
            if (u == null) return "no user " + name;
            u.totp = null;
            u.unsaved = true;
            u.pendingTotp = null;
        }
        return accounts.saved.saveQuietly();
    }

    /**
     * A signed-in user switches their own two-step sign-in off with a current code. Wrong codes count as at a sign-in.
     *
     * @return null if done, otherwise why not
     */
    String stop(String name, String code, LocalDateTime now, String device) {
        AuditNotes notes = new AuditNotes(accounts);
        try {
            synchronized (accounts) {
                Accounts.User u = accounts.user(name);
                if (u == null || u.totp == null) return "two-step sign-in is not on";
                SignInGuard.Lock lock = accounts.guard.check(Accounts.key(name), device, now);
                if (lock != null) return lock.text();
                if (code == null || code.isBlank()) return "enter the current code from your app to switch it off";
                Accounts.Login no = accounts.signingIn.checkCode(u, code, now, "two-step off", device, notes);
                if (no != null) return no.refused;
            }
            return stop(name);
        } finally {
            notes.write();
        }
    }
}
