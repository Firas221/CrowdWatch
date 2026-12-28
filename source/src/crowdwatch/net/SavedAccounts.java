package crowdwatch.net;

import crowdwatch.ds.AVLTree;
import crowdwatch.util.Log;
import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.Locale;

/**
 * Users, device codes and open sessions as they are in the accounts file ({@link AccountsFile}): written after every change,
 * and read again when another program has changed the file, for example a user added on the command line.
 */
final class SavedAccounts {
    private final Accounts accounts;

    /** @param path the accounts file, or null to keep everything in memory only */
    SavedAccounts(Accounts accounts, Path path) {
        this.accounts = accounts;
        this.file = path == null ? null : new AccountsFile(path);
    }

    /** Reads the file when the program starts. */
    void read() throws IOException {
        if (file != null) file.read(this::load);
    }

    /** @return what was wrong with the file when it was read, or null */
    String problem() {
        return file == null ? null : file.problem();
    }

    // null = memory only
    private final AccountsFile file;
    // one save at a time; taken before the lock of the accounts, never while that is held
    private final Object saving = new Object();
    // when the file was last looked at for changes made by another program, and how often that is done
    private volatile long lookedAt = System.nanoTime();
    volatile long lookEvery = 2_000_000_000L; // nanoseconds; the tests do not wait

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
        AVLTree<String, Accounts.User> us = new AVLTree<>();
        AVLTree<String, String> ds = new AVLTree<>();
        AVLTree<String, Sessions.Session> ss = new AVLTree<>();
        for (String line : lines) {
            String[] f = line.split("\\|", -1);
            switch (f[0]) {
                case "user" -> us.insert(Accounts.key(field(f, 1)), readUser(f));
                case "step" -> {
                    Accounts.User u = us.search(Accounts.key(field(f, 1)));
                    if (u != null) u.usedStep = Long.parseLong(field(f, 2));
                }
                case "device" -> {
                    String c = field(f, 1);
                    ds.insert(c.matches("[0-9a-f]{64}") ? c : Accounts.digest(c.toUpperCase(Locale.ROOT)), field(f, 2));
                }
                case "session", "locked" -> {
                    try {
                        Sessions.Session s = new Sessions.Session(field(f, 2), LocalDateTime.parse(field(f, 3)), null);
                        s.locked = f[0].equals("locked");
                        ss.insert(field(f, 1), s);
                    } catch (DateTimeParseException e) {
                        Log.warn("a saved session could not be read: that person signs in again");
                    }
                }
                default -> {} // notes, the checksum, and what a later version may add
            }
        }
        if (us.isEmpty() && ds.isEmpty() && !sealed) throw new IllegalArgumentException("there are no accounts.users in it");
        synchronized (accounts) {
            merge(us, ds, ss);
        }
    }

    /**
     * Takes over what was read. At the start that is everything. Later it is what another program wrote: what was changed
     * here and is not saved yet stays as it is here, and whoever is signed in stays so unless their account changed.
     */
    private void merge(AVLTree<String, Accounts.User> us, AVLTree<String, String> ds, AVLTree<String, Sessions.Session> ss) {
        for (Accounts.User here : accounts.users.inOrder()) {
            Accounts.User there = us.search(Accounts.key(here.name));
            if (here.unsaved || there == null) us.insert(Accounts.key(here.name), here);
            else {
                there.usedStep = Math.max(there.usedStep, here.usedStep);
                there.pendingTotp = here.pendingTotp;
            }
        }
        for (String k : accounts.sessions.open.keysInOrder()) {
            Sessions.Session s = accounts.sessions.open.search(k);
            Accounts.User before = accounts.users.search(Accounts.key(s.user)), now = us.search(Accounts.key(s.user));
            if (now != null && now.active && now.role == before.role && now.hash.equals(before.hash)) ss.insert(k, s);
            else ss.delete(k);
        }
        accounts.users = us;
        if (!accounts.devices.unsaved) accounts.devices.units = ds;
        accounts.sessions.open = ss;
    }

    /** Notices a user added or switched off on the command line while this server runs, and saves what could not be saved before. */
    void lookForChanges() {
        if (file == null || System.nanoTime() - lookedAt < lookEvery) return;
        lookedAt = System.nanoTime();
        if (problem != null) saveQuietly();
        if (!file.changedOutside()) return;
        synchronized (saving) {
            if (file.changedOutside()) file.readAgain(this::load);
        }
    }

    private static String field(String[] f, int k) {
        if (k >= f.length) throw new IllegalArgumentException("a line for a " + f[0] + " is cut off");
        return f[k];
    }

    private static Accounts.User readUser(String[] f) {
        // the VIEWER role of earlier versions was removed: such a user is kept, but switched off
        // until an administrator gives them a role, so nobody gains rights by the upgrade
        boolean oldViewer = field(f, 2).equals("VIEWER");
        Accounts.User u = new Accounts.User(field(f, 1), oldViewer ? Accounts.Role.OPERATOR : Accounts.Role.valueOf(f[2]));
        u.active = field(f, 3).equals("1") && !oldViewer;
        u.salt = field(f, 4);
        u.hash = field(f, 5);
        if (u.name.isBlank() || !(u.hash.equals(Accounts.LDAP) || Passwords.complete(u.hash)))
            throw new IllegalArgumentException("a line for a user is cut off");
        if (f.length > 6 && !f[6].isEmpty()) u.totp = f[6];
        return u;
    }

    private String content() {
        synchronized (accounts) {
            StringBuilder sb = new StringBuilder();
            accounts.devices.unsaved = false;
            for (Accounts.User u : accounts.users.inOrder()) {
                u.unsaved = false;
                sb.append(line("user", u.name, u.role, u.active ? 1 : 0, u.salt, u.hash));
                if (u.totp != null) sb.insert(sb.length() - 1, "|" + u.totp);
            }
            for (Accounts.User u : accounts.users.inOrder()) if (u.usedStep > 0) sb.append(line("step", u.name, u.usedStep));
            for (String c : accounts.devices.units.keysInOrder()) sb.append(line("device", c, accounts.devices.units.search(c)));
            // sessions that expired over a day ago are left out; with no time given yet, all are kept
            for (String k : accounts.sessions.open.keysInOrder()) {
                Sessions.Session s = accounts.sessions.open.search(k);
                if (accounts.sessions.lastNow == null || s.expires.isAfter(accounts.sessions.lastNow.minusDays(1)))
                    sb.append(line(s.locked ? "locked" : "session", k, s.user, s.expires));
            }
            return sb.toString();
        }
    }

    private static String line(Object... fields) {
        StringBuilder sb = new StringBuilder();
        for (Object f : fields) sb.append(sb.length() == 0 ? "" : "|").append(f);
        return sb.append('\n').toString();
    }

    /** Writes the file. Do not call it while holding the lock of the accounts: a disk can be slow. */
    void save() throws IOException {
        if (file == null) return;
        synchronized (saving) {
            if (file.changedOutside()) file.readAgain(this::load);
            try {
                file.write(content()); // read when it is this save's turn, so the last one writes the newest
                problem = null;
            } catch (IOException e) {
                stillUnsaved();
                String why = file.noRoom() ? "the disk is full" : String.valueOf(e.getMessage());
                if (!why.equals(problem)) Log.error("the accounts file could not be written", e);
                problem = why;
                throw e;
            }
        }
    }

    // why the last save failed, or null
    private volatile String problem;

    // or what stands in the file would come back when another program has written it
    private void stillUnsaved() {
        synchronized (accounts) {
            accounts.devices.unsaved = true;
            for (Accounts.User u : accounts.users.inOrder()) u.unsaved = true;
        }
    }

    String saveQuietly() {
        try {
            save();
            return null;
        } catch (IOException e) {
            return "saved in memory, but the accounts file could not be written: " + problem;
        }
    }

    /**
     * @return what whoever has just changed something must know besides, or "". A code that was cancelled because a phone is lost
     *     works again after a restart if the disk was full
     */
    String notSavedYet() {
        String why = problem;
        return why == null
                ? ""
                : " NOT SAVED YET: the accounts file could not be written (" + why + "). The server goes on trying; if it is started again "
                        + "before that, this change is lost.";
    }
}
