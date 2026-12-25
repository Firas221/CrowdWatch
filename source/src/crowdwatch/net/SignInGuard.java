package crowdwatch.net;

import crowdwatch.ds.AVLTree;
import crowdwatch.util.WallTime;
import java.time.Duration;
import java.time.LocalDateTime;

/**
 * Limits guessing at passwords and codes without giving a stranger a way to lock anybody out.
 * <ul>
 * <li>{@link #PER_DEVICE} wrong attempts at one name from one device lock that name <i>for that device</i>. Whoever
 *     guesses at the administrator's name locks themselves out; the administrator's own computer still signs in.</li>
 * <li>{@link #PER_ADDRESS} wrong attempts from one device, at whatever names, lock the device for names that never signed
 *     in from it (colleagues who share it, or a proxy, go on).</li>
 * <li>{@link #PER_NAME} wrong attempts at one name from many devices lock it for devices it never signed in from.</li>
 * </ul>
 * Names that do not exist are counted like the others, so a lock does not tell which exist. {@link Accounts} holds its lock
 * around every call.
 */
final class SignInGuard {
    static final int PER_DEVICE = Accounts.MAX_FAILURES, DEVICE_MINUTES = Accounts.LOCK_MINUTES;
    static final int PER_ADDRESS = 30, ADDRESS_MINUTES = 10;
    static final int PER_NAME = 50, NAME_MINUTES = 15;
    // wrong attempts older than this are forgotten
    private static final int FORGET_MINUTES = 60;
    private static final int MOST = 10_000;

    private static final class Count {
        int wrong;
        LocalDateTime last, until;
        // the lock was written to the audit log; the attempts it turns away are not, or they would fill it
        boolean said;
    }

    /**
     * Why an attempt is turned away before the password is even looked at.
     *
     * @param minutes until it may be tried again
     * @param first   true the first time since the lock, to write it down once
     */
    record Lock(int minutes, boolean first) {
        String text() {
            return "too many wrong attempts from this device: try again in " + minutes + " min";
        }
    }

    // "name|device", "device" and "name" -> wrong attempts
    private final AVLTree<String, Count> pairs = new AVLTree<>(), devices = new AVLTree<>(), names = new AVLTree<>();
    // "name|device" -> last time this name signed in from there
    private final AVLTree<String, LocalDateTime> known = new AVLTree<>();

    private static String pair(String name, String device) {
        return name + "|" + device;
    }

    /** @return the lock that stops this attempt, or null if it may go on */
    Lock check(String name, String device, LocalDateTime now) {
        Lock l = locked(pairs.search(pair(name, device)), now);
        if (l != null || known.search(pair(name, device)) != null) return l;
        l = locked(devices.search(device), now);
        return l != null ? l : locked(names.search(name), now);
    }

    private static Lock locked(Count c, LocalDateTime now) {
        if (c == null || c.until == null || !WallTime.after(c.until, now)) return null;
        boolean first = !c.said;
        c.said = true;
        return new Lock((int) (WallTime.between(now, c.until).getSeconds() + 59) / 60, first);
    }

    /** Counts a wrong attempt. @return true if it locked the name for this device */
    boolean wrong(String name, String device, LocalDateTime now) {
        boolean stranger = known.search(pair(name, device)) == null;
        if (stranger) {
            count(devices, device, PER_ADDRESS, ADDRESS_MINUTES, now);
            count(names, name, PER_NAME, NAME_MINUTES, now);
        }
        return count(pairs, pair(name, device), PER_DEVICE, DEVICE_MINUTES, now);
    }

    private static boolean count(
            AVLTree<String, Count> in, String key, int max, int minutes, LocalDateTime now) {
        Count c = in.search(key);
        if (c == null) {
            if (in.size() >= MOST) tidy(in, now);
            in.insert(key, c = new Count());
        } else if (WallTime.between(c.last, now).toMinutes() >= FORGET_MINUTES) c.wrong = 0;
        c.last = now;
        if (++c.wrong < max) return false;
        c.wrong = 0;
        c.until = WallTime.plus(now, Duration.ofMinutes(minutes));
        c.said = false;
        return true;
    }

    private static void tidy(AVLTree<String, Count> in, LocalDateTime now) {
        for (String k : in.keysInOrder()) {
            Count c = in.search(k);
            boolean over = c.until == null || !WallTime.after(c.until, now);
            if (over && WallTime.between(c.last, now).toMinutes() >= DEVICE_MINUTES) in.delete(k);
        }
        if (in.size() >= MOST) in.clear();
    }

    /** The right password (and code): the name is known on this device from now on. */
    void right(String name, String device, LocalDateTime now) {
        pairs.delete(pair(name, device));
        if (known.size() >= MOST) known.clear();
        known.insert(pair(name, device), now);
    }

    /** The user's password was set by an administrator: every lock on the name is lifted. */
    void forget(String name) {
        names.delete(name);
        for (String k : pairs.keysInOrder()) if (k.startsWith(name + "|")) pairs.delete(k);
    }
}
