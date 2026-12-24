package crowdwatch.net;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import crowdwatch.ds.AVLTree;
import crowdwatch.ds.LinkedList;

/**
 * Links every audit entry to the one before it, so an entry that is changed, removed or slipped
 * in later shows up when the log is checked.
 * <p>
 * Each entry gets a number (one more than the entry before) and a hash: HMAC-SHA256 over the
 * previous entry's hash and the entry's own fields, keyed with a key made from the venue's data
 * key. Someone who can edit the database or the daily files but does not have the data key cannot
 * make a matching hash. Without a database the hash is a plain SHA-256.
 * <p>
 * The log is kept twice, in the database and in the daily text files, and {@link #check} compares
 * both: an entry missing from one of them, or different in the two, is reported as well.
 */
public final class AuditChain {
    /** Hash before the first entry. */
    public static final String START = "0".repeat(64);

    private AuditChain() {}

    /** @return the hash of an entry after the entry whose hash is {@code prev} */
    public static String hash(
            byte[] key,
            String prev,
            long seq,
            LocalDateTime at,
            String user,
            String role,
            String action,
            String summary,
            boolean ok) {
        String text = prev
                + '\n'
                + seq
                + '\t'
                + at
                + '\t'
                + user
                + '\t'
                + role
                + '\t'
                + action
                + '\t'
                + (ok ? 1 : 0)
                + '\t'
                + summary;
        try {
            byte[] h;
            if (key == null)
                h = java.security.MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            else {
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(key, "HmacSHA256"));
                h = mac.doFinal(text.getBytes(StandardCharsets.UTF_8));
            }
            StringBuilder sb = new StringBuilder(64);
            for (byte b : h) sb.append(Character.forDigit((b >> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
            return sb.toString();
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** @return the entry's hash recomputed */
    public static String hash(byte[] key, String prev, Accounts.Entry e) {
        return hash(key, prev, e.seq, e.at, e.user, e.role, e.action, e.summary, e.ok);
    }

    /** @return the seal of an entry cleaned later: a hash over its new content and its old hash */
    static String seal(byte[] key, Accounts.Entry e) {
        return hash(key, "cleaned " + e.hash, e);
    }

    /**
     * @return the entry as one line of a daily file: number, time, user, role, action, result, summary, hash and, if it
     *         was cleaned, its seal (tab-separated)
     */
    public static String line(Accounts.Entry e) {
        return "#" + e.seq + '\t' + e.at + '\t' + e.user + '\t' + e.role + '\t' + e.action + '\t'
                + (e.ok ? "OK" : "REFUSED") + '\t' + e.summary + '\t' + e.hash + (e.seal == null ? "" : '\t' + e.seal);
    }

    /** @return the entry read from a daily-file line, or null for a line written before entries were linked */
    public static Accounts.Entry parse(String line) {
        if (!line.startsWith("#")) return null;
        String[] f = line.split("\t", -1);
        if (f.length != 8 && f.length != 9) return null;
        try {
            return new Accounts.Entry(
                    Long.parseLong(f[0].substring(1)),
                    LocalDateTime.parse(f[1]),
                    f[2],
                    f[3],
                    f[4],
                    f[6],
                    f[5].equals("OK"),
                    null,
                    f[7],
                    f.length == 9 ? f[8] : null);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /** @return the newest linked entry of the daily files, or null; reads only as many files as it needs */
    public static Accounts.Entry newest(Path folder) throws IOException {
        Path[] all = files(folder);
        for (int k = all.length - 1; k >= 0; k--) {
            Accounts.Entry last = null;
            for (String l : lines(all[k])) {
                Accounts.Entry e = parse(l);
                if (e != null) last = e;
            }
            if (last != null) return last;
        }
        return null;
    }

    // the daily files in a folder, oldest first
    private static Path[] files(Path folder) throws IOException {
        AVLTree<String, Path> files = new AVLTree<>();
        if (folder != null && Files.isDirectory(folder))
            try (var s = Files.list(folder)) {
                s.filter(p -> p.getFileName().toString().matches("audit-\\d{4}-\\d{2}-\\d{2}\\.log"))
                        .forEach(p -> files.insert(p.getFileName().toString(), p));
            }
        return files.inOrder().toArray(new Path[0]);
    }

    /** @return the linked entries of every daily file in the folder, oldest file first */
    public static LinkedList<Accounts.Entry> readFiles(Path folder) throws IOException {
        LinkedList<Accounts.Entry> out = new LinkedList<>();
        for (Path p : files(folder)) {
            for (String l : lines(p)) {
                Accounts.Entry e = parse(l);
                if (e != null) out.addLast(e);
            }
        }
        return out;
    }

    /**
     * The entries of the daily files that follow on the database's newest one. There are some if the database could not be
     * written when the program stopped, or was put back from a backup.
     *
     * @param seq  the number of the database's newest entry (-1 = none)
     * @param hash its hash
     * @param max  none are given if more than this are missing
     * @return those that genuinely follow, in order: none that somebody made up, and none after a gap
     */
    public static LinkedList<Accounts.Entry> after(Path folder, byte[] key, long seq, String hash, int max)
            throws IOException {
        LinkedList<Accounts.Entry> out = new LinkedList<>();
        Path[] all = files(folder);
        int from = all.length;
        long oldest = Long.MAX_VALUE;
        while (from > 0 && oldest > seq + 1)
            for (String l : lines(all[--from])) {
                Accounts.Entry e = parse(l);
                if (e == null) continue;
                if (e.seq - seq > max) return out;
                oldest = Math.min(oldest, e.seq);
            }
        String prev = seq < 0 ? START : hash;
        for (; from < all.length; from++)
            for (String l : lines(all[from])) {
                Accounts.Entry e = parse(l);
                if (e == null || e.seq != seq + 1) continue;
                if (!(e.seal != null ? e.seal.equals(seal(key, e)) : hash(key, prev, e).equals(e.hash))) return out;
                out.addLast(new Accounts.Entry(
                        e.seq, e.at, e.user, e.role, e.action, e.summary, e.ok, prev, e.hash, e.seal));
                seq = e.seq;
                prev = e.hash;
            }
        return out;
    }

    // a damaged line must not keep the server from starting: the check says what is wrong with it
    private static String[] lines(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8).split("\r?\n");
    }

    /** What a check found. */
    public static final class Result {
        /** Linked entries checked. */
        public int checked;
        /** Problems found, oldest first (empty = the log is intact). */
        public final LinkedList<String> problems = new LinkedList<>();
        /** @return true if nothing was found */
        public boolean intact() {
            return problems.isEmpty();
        }

        @Override
        public String toString() {
            if (intact()) return "Audit log intact: " + checked + " linked entries checked.";
            StringBuilder sb = new StringBuilder(
                    "Audit log CHANGED: " + problems.size() + " problem(s) in " + checked + " linked entries");
            for (String p : problems)
                sb.append(System.lineSeparator()).append("  ").append(p);
            return sb.toString();
        }
    }

    /**
     * Checks the log kept in the database and in the daily files.
     *
     * @param key       the chain key (null = plain SHA-256)
     * @param database  linked entries from the database, oldest first (null = no database)
     * @param files     linked entries from the daily files, oldest first (null = no files)
     * @param head      the number of the newest entry the running server wrote (-1 = unknown);
     *                  entries cut off the end of both copies show up against it
     */
    public static Result check(
            byte[] key, LinkedList<Accounts.Entry> database, LinkedList<Accounts.Entry> files, long head) {
        Result r = new Result();
        AVLTree<Long, Accounts.Entry> inDb = new AVLTree<>();
        if (database != null) for (Accounts.Entry e : database) inDb.insert(e.seq, e);
        walk(key, database, "database", true, null, r);
        walk(key, files, "daily files", database == null, inDb, r);
        if (database != null && files != null) {
            long lastDb = database.isEmpty() ? -1 : database.getLast().seq;
            for (Accounts.Entry f : files) {
                Accounts.Entry d = inDb.search(f.seq);
                if (d == null) {
                    if (f.seq <= lastDb)
                        r.problems.addLast("entry " + f.seq + " is in the daily files but not in the database");
                } else if (!d.hash.equals(f.hash))
                    r.problems.addLast("entry " + f.seq + " differs between the database and the daily files");
            }
        }
        long newest = -1;
        if (database != null && !database.isEmpty()) newest = database.getLast().seq;
        if (files != null && !files.isEmpty()) newest = Math.max(newest, files.getLast().seq);
        if (head > newest)
            r.problems.addLast("entries " + (newest + 1) + " to " + head + " are missing from both copies");
        return r;
    }

    /*
     * Checks each entry's hash against the entry before it. A server writes daily files only while
     * it is in charge, so after a handover its files have gaps: there the entry before comes from
     * the database, and the gap itself counts only when there is no database.
     */
    private static void walk(
            byte[] key,
            LinkedList<Accounts.Entry> list,
            String where,
            boolean gapsMatter,
            AVLTree<Long, Accounts.Entry> other,
            Result r) {
        if (list == null) return;
        Accounts.Entry before = null;
        for (Accounts.Entry e : list) {
            r.checked++;
            String prev = e.prev;
            if (before != null && e.seq == before.seq + 1) prev = before.hash;
            else if (before != null && e.seq <= before.seq)
                r.problems.addLast(where + ": entry " + e.seq + " is out of order");
            else {
                if (before != null && gapsMatter)
                    r.problems.addLast(where + ": entries " + (before.seq + 1) + " to " + (e.seq - 1) + " are missing");
                Accounts.Entry o = other == null ? null : other.search(e.seq - 1);
                if (o != null) prev = o.hash;
                else if (e.seq == 0) prev = START;
            }
            // a cleaned entry has its old hash, which the next entry vouches for, and a seal for its new content
            boolean genuine = e.seal != null
                    ? e.seal.equals(seal(key, e))
                    : prev == null || hash(key, prev, e).equals(e.hash);
            if (!genuine)
                r.problems.addLast(
                        where + ": entry " + e.seq + " (" + e.at.withNano(0) + ", " + e.user + ") was changed");
            before = e;
        }
    }
}
