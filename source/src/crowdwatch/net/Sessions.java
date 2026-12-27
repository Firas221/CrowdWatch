package crowdwatch.net;

import crowdwatch.ds.AVLTree;
import crowdwatch.util.WallTime;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Base64;

/**
 * Who is signed in: the open sessions, by the SHA-256 of their tokens, so neither the memory nor the accounts file holds one
 * that can be used. Everything here is guarded by the lock of the {@link Accounts}: {@link #logout} and {@link #who} take
 * it themselves, whoever calls the others holds it.
 */
final class Sessions {
    private final Accounts accounts;

    Sessions(Accounts accounts) {
        this.accounts = accounts;
    }

    static final class Session {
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

    // by the SHA-256 of their token
    AVLTree<String, Session> open = new AVLTree<>();
    // the latest time a sign-in or session check was given: the server's clock, which a drill may set,
    // so saving judges old sessions by the same clock that opened them (null until the first one)
    LocalDateTime lastNow;
    // minutes without activity after which a session ends (0 = never)
    final int idleMinutes = Math.max(0, Integer.getInteger(Accounts.IDLE_PROPERTY, Accounts.IDLE_MINUTES));

    /** Ends one session (sign out). */
    void logout(String token) {
        boolean ended;
        synchronized (accounts) {
            ended = token != null && open.delete(Accounts.digest(token));
        }
        if (ended) accounts.saved.saveQuietly();
    }

    private String token() {
        byte[] b = new byte[32];
        accounts.random.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    /** Ends every session of a user. */
    void end(String name) {
        for (String t : open.keysInOrder()) if (open.search(t).user.equalsIgnoreCase(name)) open.delete(t);
    }

    /**
     * @param active false for a request the console sends by itself (a background refresh): it does
     *               not keep the session open
     * @return the signed-in user of a token, or null if the token is unknown, expired, unused for
     *         longer than the idle limit, or the user has been switched off
     */
    Accounts.Who who(String token, LocalDateTime now, boolean active) {
        if (token == null) return null;
        String k = Accounts.digest(token);
        Accounts.User idle;
        accounts.saved.lookForChanges();
        synchronized (accounts) {
            if (now != null) lastNow = now;
            Session s = open.search(k);
            if (s == null) return null;
            Accounts.User u = accounts.user(s.user);
            if (WallTime.after(now, s.expires) || u == null || !u.active) {
                open.delete(k);
                return null;
            }
            if (s.locked) return null;
            if (idleMinutes == 0
                    || s.lastSeen == null
                    || WallTime.between(s.lastSeen, now).toMinutes() < idleMinutes) {
                if (active || s.lastSeen == null) s.lastSeen = now;
                return new Accounts.Who(u.name, u.role, null, accounts.twoStep.mustSetUp(u));
            }
            s.locked = true;
            idle = u;
        }
        accounts.record(
                now,
                idle.name,
                idle.role.name(),
                "logout",
                "signed out after " + idleMinutes + " minutes without activity",
                true);
        accounts.saved.saveQuietly();
        return null;
    }

    /**
     * Whether a console may be told that there is an SOS: while somebody is signed in to it, and also after the session has
     * ended because nobody touched it, until {@link Accounts#SESSION_HOURS} hours after the sign-in. Signing out ends that as well.
     *
     * @return whose session it is, or null if the token is unknown or expired or the user has been switched off
     */
    String watcher(String token, LocalDateTime now) {
        Session s = token == null ? null : open.search(Accounts.digest(token));
        Accounts.User u = s == null ? null : accounts.user(s.user);
        return u == null || !u.active || WallTime.after(now, s.expires) ? null : u.name;
    }

    /** Opens a session. @return its token */
    String open(Accounts.User u, LocalDateTime now) {
        String token = token();
        lastNow = now;
        open.insert(
                Accounts.digest(token),
                new Session(u.name, WallTime.plus(now, Duration.ofHours(Accounts.SESSION_HOURS)), now));
        return token;
    }
}
