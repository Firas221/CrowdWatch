package crowdwatch.net;

import crowdwatch.ds.AVLTree;
import crowdwatch.util.Json;
import crowdwatch.util.SafeFile;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * The witness: a small third program that decides which server is in charge of a venue, so a
 * main server and its standby never both take changes when the network between them breaks.
 * <p>
 * The server in charge renews a lease on its venue every few seconds (POST /witness/lease with the
 * standby key). Another server is granted the venue only after that lease has run out, and only
 * with a higher term. A server whose term is lower than the one granted learns it here and steps
 * down. Leases are kept in a file, so a restart of the witness keeps them. GET /health answers
 * without a key.
 */
public final class Witness {
    /** Longest lease a server may ask for. */
    public static final long MAX_LEASE_MILLIS = 5 * 60_000L;

    /**
     * A venue's lease. How long it still runs is measured with the timer of the running program: setting the computer's
     * clock must not end a lease the main server still counts on. The file keeps the time of day it ends.
     */
    private static final class Lease {
        final String holder;
        final long term;
        private final long granted = System.nanoTime(), millis;
        final long until;

        Lease(String holder, long term, long millis) {
            this.holder = holder;
            this.term = term;
            this.millis = millis;
            this.until = millis <= 0 ? 0 : System.currentTimeMillis() + millis;
        }

        boolean runs() {
            return System.nanoTime() - granted < millis * 1_000_000;
        }
    }

    private final String key;
    private final Path file;
    private final AVLTree<String, Lease> leases = new AVLTree<>();
    private SmallServer server;

    /**
     * @param key  the standby key of the venues it decides for
     * @param file where the leases are kept
     */
    public Witness(String key, Path file) throws IOException {
        this.key = key;
        this.file = file;
        if (Files.exists(file))
            for (String line : Files.readAllLines(file)) {
                String[] f = line.split("\\|");
                if (f.length != 4) continue;
                long left = Long.parseLong(f[3]) - System.currentTimeMillis();
                leases.insert(
                        f[0],
                        new Lease(f[1], Long.parseLong(f[2]), Math.min(MAX_LEASE_MILLIS, Math.max(0, left))));
            }
    }

    /** @return the port it listens on (0 picks a free one) */
    public synchronized int start(int port) throws IOException {
        server = new SmallServer("witness", port, this::answer);
        return server.port();
    }

    /** Stops listening. It does not hold the lock meanwhile: whoever is just being answered may need it. */
    public void stop() {
        SmallServer was;
        synchronized (this) {
            was = server;
            server = null;
        }
        if (was != null) was.stop();
    }

    private SmallServer.Reply answer(SmallServer.Request r) throws IOException {
        String endpoint = r.method() + " " + r.path();
        if (endpoint.equals("GET /health")) return new SmallServer.Reply(200, "{\"status\":\"ok\",\"role\":\"witness\"}");
        if (!endpoint.equals("POST /witness/lease")) return no(404, "not found");
        if (!ApiServer.sameKey(key, r.headers().search(Standby.HEADER.toLowerCase(Locale.ROOT))))
            return no(401, "missing or wrong standby key");
        String venue, holder;
        long term, millis;
        AVLTree<String, String> q;
        try {
            q = ApiServer.params(r.content());
            venue = q.search("venue");
            holder = q.search("holder");
            term = Long.parseLong(q.search("term"));
            millis = Math.min(MAX_LEASE_MILLIS, Long.parseLong(q.search("millis")));
        } catch (RuntimeException e) {
            return no(400, "venue, holder, term and millis are needed");
        }
        if (venue == null || holder == null || venue.contains("|") || holder.contains("|"))
            return no(400, "venue, holder, term and millis are needed");
        String[] d = decide(venue, holder, term, millis, "1".equals(q.search("release")));
        return new SmallServer.Reply(Integer.parseInt(d[0]), d[1]);
    }

    private static SmallServer.Reply no(int status, String why) {
        return new SmallServer.Reply(status, ApiServer.answer(false, why));
    }

    /**
     * Grants, renews or releases a lease.
     *
     * @return the HTTP status (200 granted, 409 held by another or a higher term) and the JSON reply
     */
    synchronized String[] decide(String venue, String holder, long term, long millis, boolean release)
            throws IOException {
        Lease cur = leases.search(venue);
        boolean mine = cur != null && cur.holder.equals(holder) && cur.term == term;
        if (release) {
            if (mine) {
                leases.insert(venue, new Lease(holder, term, 0));
                save();
            }
            return new String[] {"200", answer(true, cur == null ? term : cur.term, "released")};
        }
        if (cur != null && (term < cur.term || (!mine && cur.runs())))
            return new String[] {
                "409",
                answer(
                        false,
                        cur.term,
                        term < cur.term ? "a higher term was granted" : "another server holds the venue")
            };
        leases.insert(venue, new Lease(holder, term, millis));
        save();
        return new String[] {"200", answer(true, term, "granted")};
    }

    /** @return the witness's answer: {"ok":..., "term":..., "message":...} */
    private static String answer(boolean ok, long term, String message) {
        return new Json()
                .object()
                .put("ok", ok)
                .put("term", term)
                .put("message", message)
                .end()
                .toString();
    }

    private void save() throws IOException {
        StringBuilder sb = new StringBuilder();
        for (String v : leases.keysInOrder()) {
            Lease l = leases.search(v);
            sb.append(v)
                    .append('|')
                    .append(l.holder)
                    .append('|')
                    .append(l.term)
                    .append('|')
                    .append(l.until)
                    .append('\n');
        }
        SafeFile.write(file, sb.toString());
    }
}
