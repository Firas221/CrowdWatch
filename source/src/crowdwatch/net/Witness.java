package crowdwatch.net;

import crowdwatch.util.Json;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import crowdwatch.ds.AVLTree;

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

    private static final class Lease {
        final String holder;
        final long term, until;

        Lease(String holder, long term, long until) {
            this.holder = holder;
            this.term = term;
            this.until = until;
        }
    }

    private final byte[] key;
    private final Path file;
    private final AVLTree<String, Lease> leases = new AVLTree<>();
    private HttpServer server;

    /**
     * @param key  the standby key of the venues it decides for
     * @param file where the leases are kept
     */
    public Witness(String key, Path file) throws IOException {
        this.key = key.getBytes(StandardCharsets.UTF_8);
        this.file = file;
        if (Files.exists(file))
            for (String line : Files.readAllLines(file)) {
                String[] f = line.split("\\|");
                if (f.length == 4) leases.insert(f[0], new Lease(f[1], Long.parseLong(f[2]), Long.parseLong(f[3])));
            }
    }

    /** @return the port it listens on (0 picks a free one) */
    public synchronized int start(int port) throws IOException {
        HttpDefaults.apply();
        server = HttpServer.create(new InetSocketAddress(port), 64);
        server.createContext("/", this::handle);
        server.start();
        return server.getAddress().getPort();
    }

    /** Stops listening. */
    public synchronized void stop() {
        if (server != null) server.stop(0);
        server = null;
    }

    private void handle(HttpExchange ex) throws IOException {
        String endpoint = ex.getRequestMethod() + " " + ex.getRequestURI().getPath();
        if (endpoint.equals("GET /health")) {
            send(ex, 200, "{\"status\":\"ok\",\"role\":\"witness\"}");
            return;
        }
        if (!endpoint.equals("POST /witness/lease")) {
            send(ex, 404, "{\"ok\":false,\"message\":\"not found\"}");
            return;
        }
        String given = ex.getRequestHeaders().getFirst(Standby.HEADER);
        if (!ApiServer.sameKey(new String(key, StandardCharsets.UTF_8), given)) {
            send(ex, 401, "{\"ok\":false,\"message\":\"missing or wrong standby key\"}");
            return;
        }
        AVLTree<String, String> q =
                ApiServer.params(new String(ex.getRequestBody().readNBytes(4096), StandardCharsets.UTF_8));
        String venue = q.search("venue"), holder = q.search("holder");
        long term, millis;
        try {
            term = Long.parseLong(q.search("term"));
            millis = Math.min(MAX_LEASE_MILLIS, Long.parseLong(q.search("millis")));
        } catch (RuntimeException e) {
            send(ex, 400, "{\"ok\":false,\"message\":\"venue, holder, term and millis are needed\"}");
            return;
        }
        if (venue == null || holder == null || venue.contains("|") || holder.contains("|")) {
            send(ex, 400, "{\"ok\":false,\"message\":\"venue, holder, term and millis are needed\"}");
            return;
        }
        String[] r = decide(venue, holder, term, millis, "1".equals(q.search("release")));
        send(ex, Integer.parseInt(r[0]), r[1]);
    }

    /**
     * Grants, renews or releases a lease.
     *
     * @return the HTTP status (200 granted, 409 held by another or a higher term) and the JSON reply
     */
    synchronized String[] decide(String venue, String holder, long term, long millis, boolean release)
            throws IOException {
        long now = System.currentTimeMillis();
        Lease cur = leases.search(venue);
        boolean mine = cur != null && cur.holder.equals(holder) && cur.term == term;
        if (release) {
            if (mine) {
                leases.insert(venue, new Lease(holder, term, 0));
                save();
            }
            return new String[] {"200", answer(true, cur == null ? term : cur.term, "released")};
        }
        if (cur != null && (term < cur.term || (!mine && now < cur.until)))
            return new String[] {
                "409",
                answer(
                        false,
                        cur.term,
                        term < cur.term ? "a higher term was granted" : "another server holds the venue")
            };
        leases.insert(venue, new Lease(holder, term, now + millis));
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
        Files.createDirectories(file.toAbsolutePath().getParent());
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(tmp, sb);
        Files.move(
                tmp,
                file,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    }

    private static void send(HttpExchange ex, int code, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(code, b.length);
        try (OutputStream o = ex.getResponseBody()) {
            o.write(b);
        }
        ex.close();
    }
}
