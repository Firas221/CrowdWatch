package crowdwatch.net;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.Result;
import crowdwatch.ds.AVLTree;
import crowdwatch.ds.LinkedList;
import crowdwatch.model.*;
import crowdwatch.model.Enums.Source;
import crowdwatch.model.Enums.IncidentStatus;
import crowdwatch.core.VenueProfile;

/**
 * Built-in HTTP server that lets other terminals use the same monitor: a live web dashboard
 * for browsers and a small JSON API for other systems.
 * <p>
 * Uses the JDK's own com.sun.net.httpserver, so no extra library is needed.
 * <p>
 * <b>Robustness.</b> Requests are handled by {@link #THREADS} threads, and a client gets
 * {@link #REQUEST_SECONDS} seconds to send its request, so slow or stalled clients (a phone on
 * weak Wi-Fi, or someone holding connections open on purpose) cannot occupy every thread.
 * TCP_NODELAY is switched on, so small replies are not held back by about 40 ms. Up to
 * {@link #BACKLOG} new connections can wait to be accepted. Each reply is built while holding the
 * monitor's lock and sent after it is released. Read-only dashboard data is cached for half a
 * second (see {@link ReplyCache}). Bodies over {@link #MAX_BODY} get 413.
 * <p>
 * <b>Keys.</b> With a control key set, every /api request needs a key in the X-Api-Key header
 * (or a {@code key} field in a POST body; a key in the address gets 400, because addresses are
 * kept in logs and browser history). Keys are compared in constant time. The control key allows everything; the optional scout key allows
 * only what a scout device needs (GET /api/unit and POST /api/ack, /api/onscene, /api/resolve,
 * /api/sos). Missing or wrong key: 401; scout key on a control function: 403. The pages / and
 * /scout are open (they hold no data; their scripts send the key). Requests without the control
 * key are limited per address ({@link RateLimiter}); too many get 429. Without any key the server
 * is open to everyone on the network, which is only acceptable for a demonstration.
 */
public class ApiServer {
    private final CrowdMonitor m;
    // null means no key is required
    private final String apiKey;
    // optional key for scout devices, null if none
    private final String scoutKey;
    private final RateLimiter limiter;
    private final ReplyCache cache = new ReplyCache();
    // personal logins, device codes and the audit log; null = keys only (as in earlier versions)
    private volatile Accounts accounts;
    // the venue's database (reports, replay, data-protection search) and the data folder (photos, sites, venue edits)
    private volatile crowdwatch.db.Database database;
    private volatile java.nio.file.Path dataFolder;
    private volatile byte[] standbyKey;
    private volatile java.nio.file.Path standbyAccounts;
    private volatile java.time.LocalDateTime standbySince, standbyCopied;
    // failover: this server's term, why changes are paused (null: taking changes), whether it hands over or stepped
    // down, and the other server
    private volatile long term = 1;
    private volatile String pausedBy, standbyPeer;
    private volatile boolean handingOver, steppedDown;
    private final java.util.concurrent.atomic.AtomicLong changes = new java.util.concurrent.atomic.AtomicLong();
    private final Object changeSignal = new Object();
    // saves soon after each change while a standby follows, so the change reaches it as it happens
    private volatile Thread saver;

    /** Milliseconds from a change to the save that sends it to the standby (property crowdwatch.standbySaveMillis, 0 to 5000; default 200). */
    public static final long STANDBY_SAVE_MILLIS =
            Math.min(5000, Math.max(0, Long.getLong("crowdwatch.standbySaveMillis", 200)));
    // most characters of journal entries in one answer to the standby
    private static final long ENTRY_CHARS = 4L << 20;
    // true when this server runs a drill (training, nothing saved)
    private volatile boolean drill;
    private final ApiExtras extras;
    // the caller when the control key is used (or the server is open): full rights
    private static final Accounts.Who SYSTEM = accountsWho("control key", Accounts.Role.ADMIN, null);
    // what each role may change (each role also has the rights of the roles below it); every signed-in user may read
    private static final String[] OPERATOR_POSTS = {
        "POST /api/message",
        "POST /api/position",
        "POST /api/duty",
        "POST /api/weather",
        "POST /api/password",
        "POST /api/twostep/start",
        "POST /api/twostep/confirm",
        "POST /api/twostep/off",
        "POST /api/occupancy",
        "POST /api/move",
        "POST /api/incidents",
        "POST /api/resolve",
        "POST /api/onscene",
        "POST /api/ack",
        "POST /api/sos",
        "POST /api/found",
        "POST /api/foundperson",
        "POST /api/reassign",
        "POST /api/escalate",
        "POST /api/alarm"
    };
    private static final String[] ADMIN_ONLY = {
        "GET /api/users",
        "POST /api/users",
        "POST /api/users/reset",
        "GET /api/privacy",
        "GET /api/privacy/export",
        "POST /api/privacy/erase",
        "GET /api/venuefile",
        "POST /api/venuefile"
    };
    private static final String[] OFFICER_GETS = {"GET /api/audit", "GET /api/audit/check", "GET /api/report"};
    // requests that reached the monitor take turns in arrival order (fair), so none waits far longer than the rest
    private final java.util.concurrent.Semaphore turns = new java.util.concurrent.Semaphore(WORKING, true);
    /** Requests allowed to work on the monitor at the same time; the others queue fairly. */
    public static final int WORKING = 16;
    /** Worker threads for requests. */
    public static final int THREADS = 512;
    /** Connections that may wait to be accepted. */
    public static final int BACKLOG = 1024;
    /** Seconds a client has to send its request (and the server to send its reply is 30). */
    public static final int REQUEST_SECONDS = 5;
    /** Requests a second allowed per address for requests without the control key (property crowdwatch.rateLimit, 0 = off). */
    public static final int RATE_LIMIT = Integer.getInteger("crowdwatch.rateLimit", 50);
    /**
     * Content-Security-Policy of every reply: scripts only from this server's own files (no inline
     * script or event handler, nothing from other sites), so text that slips into a page cannot run
     * and read the session token; data only from this server; no framing.
     */
    public static final String CSP =
            "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; connect-src 'self'; "
                    + "object-src 'none'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'";
    /** Header the consoles send with "1" on their own background refresh, which does not keep a session open. */
    public static final String BACKGROUND = "X-Background";
    // pages that hold no data and may be loaded without a key
    private static final String[] PUBLIC = {
        "GET /",
        "GET /console",
        "GET /console.css",
        "GET /console.js",
        "GET /i18n.js",
        "GET /classic.js",
        "GET /scout.js",
        "GET /help.js",
        "GET /classic",
        "GET /scout",
        "GET /health",
        "POST /api/login",
        "GET /api/me",
        "POST /api/logout",
        "POST /classic/login",
        "POST /classic/logout",
        "GET /help",
        "POST /api/public/report",
        "POST /api/password/reset",
        "GET /metrics"
    };
    // changes still allowed while this server is paused or stepped down
    // all a user may do before setting up the two-step sign-in their role requires
    private static final String[] SET_UP = {"POST /api/twostep/start", "POST /api/twostep/confirm", "POST /api/password"
    };
    private static final String SET_UP_FIRST =
            "set up two-step sign-in first: your role needs a code from an authenticator app";
    private static final String[] WHILE_PAUSED = {
        "POST /api/login", "POST /api/logout", "POST /classic/login", "POST /classic/logout"
    };
    // the venue drawing: needs a key (it shows the building), sent as an image
    // what a scout device may do with the scout key
    private static final String[] SCOUT = {
        "GET /api/unit",
        "POST /api/ack",
        "POST /api/onscene",
        "POST /api/resolve",
        "POST /api/sos",
        "POST /api/found",
        "POST /api/foundperson",
        "GET /api/layout",
        "GET /api/map",
        "POST /api/message",
        "GET /api/messages",
        "GET /api/photo",
        "POST /api/position",
        "POST /api/duty"
    };
    // replies built under the shared read lock: they read the monitor and change nothing in it
    private static final String[] READS = {
        "GET /api/summary",
        "GET /api/areas",
        "GET /api/incidents",
        "GET /api/alerts",
        "GET /api/status",
        "GET /api/overview",
        "GET /api/units",
        "GET /api/venue",
        "GET /api/lost",
        "GET /api/announcements",
        "GET /api/layout",
        "GET /api/incident",
        "GET /api/readings",
        "GET /api/route",
        "GET /api/unit",
        "GET /health"
    };
    // read-only replies that may be cached for half a second
    private static final String[] CACHED = {
        "GET /api/summary",
        "GET /api/areas",
        "GET /api/incidents",
        "GET /api/alerts",
        "GET /api/status",
        "GET /api/overview",
        "GET /api/units",
        "GET /api/venue",
        "GET /api/lost",
        "GET /api/announcements",
        "GET /api/layout"
    };

    static {
        // read once by the JDK when the first HTTP server is created; an explicit -D setting wins
        setDefault("sun.net.httpserver.nodelay", "true");
        setDefault("sun.net.httpserver.maxReqTime", String.valueOf(REQUEST_SECONDS));
        setDefault("sun.net.httpserver.maxRspTime", "30");
        // keep more idle keep-alive connections than the JDK default (200), or busy clients get dropped connections
        setDefault("sun.net.httpserver.maxIdleConnections", "4000");
    }

    // sets a system property unless it was given on the command line
    private static void setDefault(String key, String value) {
        if (System.getProperty(key) == null) System.setProperty(key, value);
    }

    // true if s is one of the values
    private static boolean in(String s, String[] values) {
        for (String v : values) if (v.equals(s)) return true;
        return false;
    }
    /** Largest request body accepted (64 KB). Bigger requests get 413, so a client cannot exhaust memory. */
    static final int MAX_BODY = 64 * 1024;
    // null while stopped
    private HttpServer server;
    // true while serving HTTPS
    private volatile boolean secure;

    /** @return true if the server is running with HTTPS */
    public boolean secure() {
        return server != null && secure;
    }

    /**
     * @param monitor the shared monitor
     * @param apiKey  key required for changes, or null/blank for none
     */
    public ApiServer(CrowdMonitor monitor, String apiKey) {
        this(monitor, apiKey, null, RATE_LIMIT);
    }

    /**
     * @param monitor   the shared monitor
     * @param apiKey    control key, or null/blank for an open server
     * @param scoutKey  key for scout devices, or null/blank for none
     * @param perSecond requests a second allowed per address without the control key (0 = no limit)
     */
    public ApiServer(CrowdMonitor monitor, String apiKey, String scoutKey, int perSecond) {
        this.m = monitor;
        this.apiKey = apiKey == null || apiKey.isBlank() ? null : apiKey;
        this.scoutKey = scoutKey == null || scoutKey.isBlank() ? null : scoutKey;
        this.limiter = new RateLimiter(perSecond);
        this.extras = new ApiExtras(monitor, this);
    }

    /** Gives the server the venue's database, for reports, replay and data-protection requests. */
    public void setDatabase(crowdwatch.db.Database db) {
        database = db;
        follow();
    }

    crowdwatch.db.Database database() {
        return database;
    }

    /** Sets the data folder (crowdwatch-data): photos, the head office's sites.txt, saved venue edits. */
    public void setDataFolder(java.nio.file.Path folder) {
        dataFolder = folder;
    }

    java.nio.file.Path dataFolder() {
        return dataFolder;
    }

    /**
     * Lets a standby server fetch copies of the venue with this key (see {@link Standby}); the copy
     * includes the accounts file. Needs the database and the data folder.
     */
    public void setStandby(String key, java.nio.file.Path accountsFile) {
        setStandby(key, accountsFile, 1);
    }

    /**
     * Lets a standby server fetch copies of the venue with this key and wait for changes; this
     * server is in charge with the given term (see {@link Failover}).
     */
    public void setStandby(String key, java.nio.file.Path accountsFile, long term) {
        boolean first = standbyKey == null;
        standbyKey = key == null || key.isBlank() ? null : key.getBytes(StandardCharsets.UTF_8);
        standbyAccounts = accountsFile;
        standbySince = m.now();
        this.term = Math.max(1, term);
        if (first && standbyKey != null)
            m.addListener(new crowdwatch.core.MonitorListener() {
                @Override
                public void onChange() {
                    changed();
                }

                @Override
                public void onAlert(crowdwatch.model.Alert a) {
                    changed();
                }
            });
        follow();
    }

    // once the server runs with a standby key and a database: keep a journal and save soon after each change
    private synchronized void follow() {
        crowdwatch.db.Database db = database;
        if (server == null || standbyKey == null || db == null || saver != null) return;
        db.keepJournal().onAppend(() -> {
            synchronized (changeSignal) {
                changeSignal.notifyAll();
            }
        });
        Thread t = new Thread(() -> saveChanges(db), "standby-save");
        t.setDaemon(true);
        saver = t;
        t.start();
    }

    private void saveChanges(crowdwatch.db.Database db) {
        Thread self = Thread.currentThread();
        long saved = changes.get();
        String seen = accountsStamp();
        try {
            while (saver == self) {
                synchronized (changeSignal) {
                    if (changes.get() == saved && saver == self) changeSignal.wait(5000);
                }
                if (saver != self) return;
                if (changes.get() != saved) {
                    Thread.sleep(STANDBY_SAVE_MILLIS);
                    long at = changes.get();
                    try {
                        db.save(m);
                        saved = at;
                    } catch (Exception e) {
                        Thread.sleep(1000);
                    }
                }
                String now = accountsStamp();
                if (!now.equals(seen) && db.journal() != null) {
                    try {
                        db.journal()
                                .append(crowdwatch.db.Journal.accounts(
                                        java.nio.file.Files.readAllBytes(standbyAccounts)));
                        seen = now;
                    } catch (IOException e) {
                        seen = now;
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // when and how big the accounts file is, "" if there is none
    private String accountsStamp() {
        java.nio.file.Path f = standbyAccounts;
        try {
            return f == null || !java.nio.file.Files.exists(f)
                    ? ""
                    : java.nio.file.Files.getLastModifiedTime(f).toMillis() + ":" + java.nio.file.Files.size(f);
        } catch (IOException e) {
            return "";
        }
    }

    private void changed() {
        changes.incrementAndGet();
        synchronized (changeSignal) {
            changeSignal.notifyAll();
        }
    }

    /** @return the term this server is in charge with */
    public long term() {
        return term;
    }

    /** @return the port it listens on, or 0 while stopped */
    public synchronized int port() {
        return server == null ? 0 : server.getAddress().getPort();
    }

    /** @return true while changes are refused (paused, handing over or stepped down) */
    public boolean paused() {
        return pausedBy != null || handingOver || steppedDown;
    }

    /** @return true after a handover was asked for */
    public boolean handingOver() {
        return handingOver;
    }

    /** @return true after this server stepped down */
    public boolean steppedDown() {
        return steppedDown;
    }

    /** @return the address of the standby or of the server this one stepped down to, or null */
    public String standbyPeer() {
        return standbyPeer;
    }

    /** Refuses changes until {@link #resume}; signing in and reading go on. */
    public void pause(String why) {
        pausedBy = why;
        sync();
    }

    /** Takes changes again after {@link #pause}. */
    public void resume() {
        pausedBy = null;
        sync();
    }

    /** Refuses changes for good: another server is in charge. */
    public void stepDown(String why, String to) {
        pausedBy = why;
        if (to != null) standbyPeer = to;
        steppedDown = true;
        sync();
        changed();
    }

    // the venue's own checks, feeds and outgoing messages run only while this server takes changes
    private void sync() {
        if (paused()) m.standBy(role());
        else m.takeCharge();
    }

    // "main", "changes paused", "handing over" or "stepped down"
    private String role() {
        return steppedDown
                ? "stepped down"
                : handingOver ? "handing over" : pausedBy != null ? "changes paused" : "main";
    }

    /** Marks this server as a drill: every console shows that it is training, not the real venue. */
    public void setDrill(boolean on) {
        drill = on;
    }

    /** @return text escaped for HTML */
    static String html(String s) {
        return s == null
                ? ""
                : s.replace("&", "&amp;")
                        .replace("<", "&lt;")
                        .replace(">", "&gt;")
                        .replace("'", "&#39;")
                        .replace("\"", "&quot;");
    }

    /**
     * Starts listening.
     *
     * @param port TCP port, e.g. 8080 (0 picks a free port, used by the tests)
     * @return the port actually used
     * @throws IOException if the port is already in use
     */
    public synchronized int start(int port) throws IOException {
        return start(port, null);
    }

    /**
     * Starts listening, with HTTPS if a TLS context is given (see {@link Tls}). With HTTPS every
     * reply also carries Strict-Transport-Security, so browsers keep using HTTPS.
     *
     * @param port TCP port (0 picks a free port)
     * @param tls  TLS context with the server's certificate, or null for plain HTTP
     * @return the port actually used
     * @throws IOException if the port is already in use
     */
    public synchronized int start(int port, javax.net.ssl.SSLContext tls) throws IOException {
        if (server != null) return server.getAddress().getPort();
        if (tls != null) {
            com.sun.net.httpserver.HttpsServer https =
                    com.sun.net.httpserver.HttpsServer.create(new InetSocketAddress(port), BACKLOG);
            https.setHttpsConfigurator(new com.sun.net.httpserver.HttpsConfigurator(tls) {
                @Override
                public void configure(com.sun.net.httpserver.HttpsParameters p) {
                    javax.net.ssl.SSLParameters sp = tls.getDefaultSSLParameters();
                    sp.setProtocols(new String[] {"TLSv1.3", "TLSv1.2"});
                    p.setSSLParameters(sp);
                }
            });
            server = https;
        } else {
            server = HttpServer.create(new InetSocketAddress(port), BACKLOG);
        }
        secure = tls != null;
        server.setExecutor(Executors.newFixedThreadPool(THREADS, r -> {
            Thread t = new Thread(r, "api");
            t.setDaemon(true);
            return t;
        }));
        server.createContext("/", this::handle);
        server.start();
        follow();
        return server.getAddress().getPort();
    }

    /** Stops the server at once. */
    public synchronized void stop() {
        if (server != null) server.stop(0);
        server = null;
        Thread t = saver;
        saver = null;
        if (t != null) {
            synchronized (changeSignal) {
                changeSignal.notifyAll();
            }
            try {
                t.join(10_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** @return true while the server is listening */
    public boolean running() {
        return server != null;
    }

    private static final String JSON = "application/json";
    private static final String HTML = "text/html; charset=utf-8";
    private static final String TEXT = "text/plain; charset=utf-8";
    private static final String SCRIPT = "application/javascript; charset=utf-8";

    /** One request as {@link #handle} sees it, built up step by step. */
    private static final class Call {
        final HttpExchange ex;
        final String path, method, endpoint;
        final AVLTree<String, String> q;
        String given; // the key the caller sent, in the header or the form body
        Accounts acc;
        boolean control; // the caller holds the control key, or the server is open
        Accounts.Who who;

        Call(HttpExchange ex, AVLTree<String, String> q) {
            this.ex = ex;
            this.path = ex.getRequestURI().getPath();
            this.method = ex.getRequestMethod();
            this.endpoint = method + " " + path;
            this.q = q;
        }

        boolean post() {
            return method.equals("POST");
        }

        String address() {
            return ex.getRemoteAddress().getAddress().getHostAddress();
        }
    }

    /** The answer of the monitor to a call: a status, a type and a body, or the result of a change. */
    private record Answer(int code, String type, String body, Result result) {
        static Answer of(String body) {
            return new Answer(200, JSON, body, null);
        }

        static Answer text(String body) {
            return new Answer(200, TEXT, body, null);
        }
    }

    /**
     * Handles one request: reads the parameters (query string and, for POST, the form body),
     * checks the API key for POST requests, and dispatches on method and path.
     * <p>
     * A form posted from the dashboard includes a {@code back} field; it gets a redirect back to
     * the dashboard with the result message. Other POST callers get JSON:
     * 200 if the operation succeeded, 422 if a rule refused it. Bad input gives 400 and an
     * unknown path 404, and a body over {@link #MAX_BODY} 413.
     * <p>
     * Each step either answers the request itself (and returns true) or passes it on to the next.
     */
    private void handle(HttpExchange ex) throws IOException {
        try {
            ex.getResponseHeaders().set("X-Frame-Options", "DENY");
            ex.getResponseHeaders().set("Content-Security-Policy", CSP);
            Call c = readRequest(ex);
            if (c == null || refusedBeforeSignIn(c)) return;
            c.who = c.control ? SYSTEM : identify(c.acc, ex, c.given);
            extras.requests.incrementAndGet();
            if (refusedAccess(c) || servedOutsideMonitor(c)) return;
            answerFromMonitor(c);
        } catch (RuntimeException e) {
            send(ex, 400, JSON, err(String.valueOf(e.getMessage())));
        }
    }

    /** Reads the parameters and the form body; answers 400 or 413 itself and returns null. */
    private Call readRequest(HttpExchange ex) throws IOException {
        Call c = new Call(ex, params(ex.getRequestURI().getRawQuery()));
        if (c.q.contains("key")) {
            send(
                    ex,
                    400,
                    JSON,
                    err("send the key in the X-Api-Key header, not in the address: "
                            + "addresses are kept in logs and browser history"));
            return null;
        }
        String formKey = null;
        if (c.post()) {
            int limit = c.path.equals("/api/message") ? ApiExtras.MAX_MESSAGE_BODY : MAX_BODY;
            byte[] raw = ex.getRequestBody().readNBytes(limit + 1);
            if (raw.length > limit) {
                send(ex, 413, JSON, err("request body larger than " + limit + " bytes"));
                return null;
            }
            AVLTree<String, String> form = params(new String(raw, StandardCharsets.UTF_8));
            formKey = form.search("key");
            // merge the form body into the query parameters
            for (String k : form.keysInOrder()) c.q.insert(k, form.search(k));
        }
        c.given = header(ex, "X-Api-Key") != null ? header(ex, "X-Api-Key") : formKey;
        c.acc = accounts;
        boolean open = apiKey == null && (c.acc == null || !c.acc.hasUsers());
        c.control = open || (apiKey != null && sameKey(apiKey, c.given));
        return c;
    }

    /** Rate limit, the standby's own endpoints, and changes while this server is paused. */
    private boolean refusedBeforeSignIn(Call c) throws IOException {
        if (!c.control && limiter.tooMany(c.address())) {
            send(c.ex, 429, JSON, err("too many requests, slow down"));
            return true;
        }
        if (c.path.startsWith("/api/standby/")) {
            standbyEndpoint(c.ex, c.endpoint, c.q);
            return true;
        }
        if (c.post() && paused() && !in(c.endpoint, WHILE_PAUSED)) {
            String to = standbyPeer;
            String why = role() + (pausedBy != null && !handingOver ? ": " + pausedBy : "");
            send(
                    c.ex,
                    503,
                    JSON,
                    err("this server is not taking changes (" + why + ")"
                            + (steppedDown && to != null ? "; use " + to : "")));
            return true;
        }
        return false;
    }

    /** The metrics key, signing in, and whether this person may call this endpoint at all. */
    private boolean refusedAccess(Call c) throws IOException {
        if (c.endpoint.equals("GET /metrics")) {
            String mk = System.getProperty("crowdwatch.metricsKey", System.getenv("CROWDWATCH_METRICS_KEY"));
            boolean ok = c.control || (mk != null && !mk.isBlank() && sameKey(mk, bearer(c.ex)));
            if (!ok) {
                send(c.ex, 401, JSON, err("metrics need the control key or the metrics key (bearer)"));
                return true;
            }
        }
        if (c.endpoint.equals("POST /api/login")) {
            login(c.ex, c.acc, c.q);
            return true;
        }
        if (c.endpoint.equals("GET /api/me")) {
            send(c.ex, 200, JSON, me(c.who, c.acc));
            return true;
        }
        if (in(c.endpoint, PUBLIC)) return false;
        if (c.who == null) {
            send(
                    c.ex,
                    401,
                    JSON,
                    err(c.acc != null && c.acc.hasUsers() ? "please sign in" : "missing or wrong API key"));
            return true;
        }
        String refused = permit(c.who, c.endpoint, c.q);
        if (refused == null) return false;
        if (c.post()) audit(c.who, c.endpoint, c.q, false, refused);
        send(c.ex, 403, JSON, err(refused));
        return true;
    }

    /** Everything answered without the monitor's lock: sign-out, the extras, accounts, the map, pages, the cache. */
    private boolean servedOutsideMonitor(Call c) throws IOException {
        HttpExchange ex = c.ex;
        String endpoint = c.endpoint;
        if (endpoint.equals("POST /api/logout")) {
            if (c.acc != null) c.acc.logout(bearer(ex));
            send(ex, 200, JSON, "{\"ok\":true,\"message\":\"signed out\"}");
            return true;
        }
        if (endpoint.equals("POST /classic/login") || endpoint.equals("POST /classic/logout")) {
            classicSign(ex, c.acc, endpoint, c.q);
            return true;
        }
        if (endpoint.equals("GET /classic")
                && (c.who == null || c.who.setUpOnly)
                && c.acc != null
                && c.acc.hasUsers()) {
            send(
                    ex,
                    200,
                    HTML,
                    Dashboard.loginPage(c.who == null ? c.q.search("msg") : SET_UP_FIRST + " (in the web console)"));
            return true;
        }
        if (ApiExtras.handles(endpoint)) {
            serveExtra(c);
            return true;
        }
        if (c.path.startsWith("/api/users")
                || c.path.startsWith("/api/devices")
                || c.path.startsWith("/api/twostep")
                || endpoint.startsWith("GET /api/audit")) {
            if (c.acc == null) {
                send(ex, 404, JSON, err("personal logins are not switched on for this server"));
                return true;
            }
            String[] reply = accountsEndpoint(c.acc, c.who, endpoint, c.q);
            send(ex, Integer.parseInt(reply[0]), JSON, reply[1]);
            return true;
        }
        if (endpoint.equals("GET /api/map")) {
            sendMap(ex);
            return true;
        }
        if (in(endpoint, CACHED)) {
            String[] hit = cache.get(cacheKey(c));
            if (hit != null) {
                send(ex, 200, hit[0], hit[1]);
                return true;
            }
        }
        if (c.post()) cache.clear();
        return servedPage(c);
    }

    private static String cacheKey(Call c) {
        return c.endpoint + "?" + c.ex.getRequestURI().getRawQuery();
    }

    /** Endpoints of {@link ApiExtras}, with their audit entries and download headers. */
    private void serveExtra(Call c) throws IOException {
        HttpExchange ex = c.ex;
        String endpoint = c.endpoint;
        ApiExtras.Reply rp = extras.handle(
                endpoint,
                c.q,
                c.who,
                header(ex, "Host"),
                ex instanceof com.sun.net.httpserver.HttpsExchange,
                c.address());
        boolean visitor = endpoint.equals("POST /api/public/report");
        if (c.post() && !visitor && !endpoint.equals("POST /api/password/reset")) {
            String message =
                    new String(rp.body, StandardCharsets.UTF_8).replaceAll(".*\"message\":\"([^\"]*)\".*", "$1");
            audit(c.who, endpoint, c.q, rp.code < 300, message);
        }
        if (visitor)
            audit(
                    new Accounts.Who("visitor " + c.address(), null, null),
                    endpoint,
                    c.q,
                    rp.code < 300,
                    "visitor report");
        if (rp.file != null)
            ex.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"" + rp.file + "\"");
        if (endpoint.equals("GET /api/photo")) ex.getResponseHeaders().set("Cache-Control", "private, max-age=600");
        sendBytes(ex, rp.code, rp.type, rp.body);
    }

    /** The venue's map drawing, as the image it was loaded from. */
    private void sendMap(HttpExchange ex) throws IOException {
        byte[] img;
        String imgType;
        try (var lockHeld = m.read()) {
            img = m.venue() == null ? null : m.venue().mapBytes();
            imgType = m.venue() == null ? "" : m.venue().mapType();
        }
        if (img == null) {
            send(ex, 404, JSON, err("this venue has no map drawing"));
            return;
        }
        ex.getResponseHeaders().set("Content-Type", imgType);
        ex.getResponseHeaders().set("Cache-Control", "private, max-age=300");
        ex.sendResponseHeaders(200, img.length);
        try (OutputStream o = ex.getResponseBody()) {
            o.write(img);
        }
        ex.close();
    }

    /** The web console's own files and the scout page. */
    private boolean servedPage(Call c) throws IOException {
        switch (c.endpoint) {
            case "GET /", "GET /console" -> send(c.ex, 200, HTML, resource("console.html"));
            case "GET /console.css" -> send(c.ex, 200, "text/css; charset=utf-8", resource("console.css"));
            case "GET /console.js" -> send(c.ex, 200, SCRIPT, resource("console.js"));
            case "GET /i18n.js", "GET /classic.js", "GET /scout.js", "GET /help.js" ->
                send(c.ex, 200, SCRIPT, resource(c.path.substring(1)));
            case "GET /scout" ->
                send(c.ex, 200, HTML, ScoutPage.page(apiKey != null || (accounts != null && accounts.hasUsers())));
            default -> {
                return false;
            }
        }
        return true;
    }

    /**
     * Builds the answer while holding the monitor's lock (shared for reads, alone for changes), then
     * sends it after releasing the lock, so a slow or stalled client never holds up the monitor.
     */
    private void answerFromMonitor(Call c) throws IOException {
        boolean reading =
                in(c.endpoint, READS) && !(c.endpoint.equals("GET /api/unit") && c.q.search("battery") != null);
        Answer a;
        turns.acquireUninterruptibly();
        try (var lockHeld = reading ? m.read() : m.write()) {
            a = callMonitor(c);
        } finally {
            turns.release();
        }
        int code = a.code;
        String type = a.type, body = a.body;
        Result r = a.result;
        if (r != null && c.q.search("back") != null) {
            String message = (r.ok ? "OK: " : "REFUSED: ") + r.message;
            c.ex.getResponseHeaders()
                    .add("Location", "/classic?msg=" + java.net.URLEncoder.encode(message, StandardCharsets.UTF_8));
            code = 303;
            body = "";
            type = "text/plain";
        } else if (r != null) {
            code = r.ok ? 200 : 422;
            body = "{\"ok\":" + r.ok + ",\"message\":" + str(r.message) + "}";
        }
        if (r == null && code == 200 && in(c.endpoint, CACHED)) cache.put(cacheKey(c), type, body);
        if (r != null) audit(c.who, c.endpoint, c.q, r.ok, r.message);
        send(c.ex, code, type, body);
    }

    /** One call to the monitor; the caller holds its lock. */
    private Answer callMonitor(Call c) {
        Result r = change(c);
        if (r != null) return new Answer(0, JSON, null, r);
        AVLTree<String, String> q = c.q;
        return switch (c.endpoint) {
            case "GET /classic" ->
                new Answer(
                        200,
                        HTML,
                        Dashboard.page(
                                m,
                                apiKey != null && (c.who == null || c.who == SYSTEM),
                                c.who != null && c.who != SYSTEM),
                        null);
            case "GET /api/overview" -> Answer.of(overview());
            case "GET /api/units" -> Answer.of(units());
            case "GET /api/incident" -> Answer.of(incident(num(q.search("id"))));
            case "GET /api/venue" -> Answer.of(venue());
            case "GET /api/readings" -> Answer.of(readings(q.search("area")));
            case "GET /api/evacuation" -> Answer.of(evacuation(q.search("zone")));
            case "GET /health" -> {
                String body = health();
                yield new Answer(body.contains("\"status\":\"fail\"") ? 503 : 200, JSON, body, null);
            }
            case "GET /api/lost" -> Answer.of(lost());
            case "GET /api/layout" -> Answer.of(layout());
            case "GET /api/announcements" -> Answer.of(announcements());
            case "GET /api/handover" -> Answer.text(m.handoverReport());
            case "GET /api/summary" -> Answer.text(m.summary());
            case "GET /api/areas" -> Answer.of(areas());
            case "GET /api/incidents" -> Answer.of(incidents());
            case "GET /api/alerts" -> Answer.of(alerts());
            case "GET /api/route" -> Answer.of(route(q));
            case "GET /api/unit" -> {
                String battery = q.search("battery");
                if (battery != null && battery.matches("\\d{1,3}"))
                    m.battery(q.search("id"), Integer.parseInt(battery));
                yield Answer.of(unit(q.search("id")));
            }
            case "GET /api/status" -> Answer.of(status());
            default -> new Answer(404, JSON, err("unknown endpoint " + c.method + " " + c.path), null);
        };
    }

    /** @return the result of a change to the monitor, or null if the endpoint is not a change */
    private Result change(Call c) {
        AVLTree<String, String> q = c.q;
        return switch (c.endpoint) {
            case "POST /api/reassign" -> m.reassign(num(q.search("id")), q.search("unit"), q.search("reason"));
            case "POST /api/escalate" -> m.escalate(num(q.search("id")));
            case "POST /api/found" -> m.found(num(q.search("id")), q.search("area"), by(q));
            case "POST /api/foundperson" ->
                m.foundPerson(q.search("area"), q.search("details"), q.search("contact"), by(q));
            case "POST /api/move" -> m.movePeople(q.search("from"), q.search("to"), num(q.search("count")), source(q));
            case "POST /api/countcheck/reset" -> m.resetCountCheck(q.search("officer"));
            case "POST /api/alarm" -> m.alarm(q.search("area"), q.search("text"));
            case "POST /api/proposal" -> m.decideProposal("start".equals(q.search("decision")), q.search("officer"));
            case "POST /api/announcement" ->
                m.decideAnnouncement(num(q.search("id")), "approve".equals(q.search("decision")), q.search("officer"));
            case "POST /api/announce" -> m.announce(q.search("text"), q.search("officer"));
            case "POST /api/occupancy" ->
                q.search("delta") != null
                        ? m.adjustOccupancy(q.search("area"), num(q.search("delta")), source(q))
                        : m.updateOccupancy(q.search("area"), num(q.search("count")), source(q));
            case "POST /api/incidents" ->
                m.reportIncident(
                        q.search("category"),
                        q.search("area"),
                        q.search("details"),
                        q.search("contact"),
                        q.search("language"));
            case "POST /api/resolve" -> m.resolve(num(q.search("id")), q.search("note"));
            case "POST /api/onscene" -> m.confirmOnScene(num(q.search("id")));
            case "POST /api/ack" -> m.acknowledge(q.search("unit"));
            case "POST /api/sos" -> m.sos(q.search("area"), q.search("unit"), q.search("text"));
            case "POST /api/checkin" -> m.officerCheckIn(q.search("officer"));
            case "POST /api/review" ->
                m.review(
                        num(q.search("id")),
                        q.search("officer"),
                        !"false".equals(q.search("decision")),
                        q.search("note"));
            case "POST /api/evacuate" -> m.evacuate(q.search("zone"), q.search("officer"));
            case "POST /api/evacuate/end" -> m.endEvacuation(q.search("officer"));
            case "POST /api/broadcast" -> m.broadcast(q.search("text"), q.search("officer"));
            case "POST /api/automation" -> automation(q);
            default -> null;
        };
    }

    /** @return JSON array of areas (busiest first) with level, trend rate and minutes to CRITICAL */
    private String areas() {
        StringBuilder sb = new StringBuilder("[");
        for (Area a : m.areasByLoad()) {
            if (sb.length() > 1) sb.append(',');
            sb.append("{\"id\":")
                    .append(str(a.id))
                    .append(",\"name\":")
                    .append(str(a.name))
                    .append(",\"sector\":")
                    .append(str(a.sector))
                    .append(",\"type\":")
                    .append(str(a.type))
                    .append(",\"occupancy\":")
                    .append(a.occupancy)
                    .append(",\"capacity\":")
                    .append(a.capacity)
                    .append(",\"percent\":")
                    .append(a.percent())
                    .append(",\"level\":")
                    .append(str(a.level.name()))
                    .append(",\"ratePerMinute\":")
                    .append(Math.round(m.ratePerMinute(a)))
                    .append(",\"minutesToCritical\":")
                    .append(m.minutesToCritical(a))
                    .append(",\"restricted\":")
                    .append(a.restricted)
                    .append(",\"evacuating\":")
                    .append(a.evacuating)
                    .append(",\"stale\":")
                    .append(a.staleSince != null)
                    .append(",\"suspect\":")
                    .append(str(a.suspect))
                    .append(",\"flowHeld\":")
                    .append(a.flowHeld)
                    .append(",\"eventOffset\":")
                    .append(a.thresholdOffset)
                    .append(",\"size\":")
                    .append(Math.round(a.sizeM2))
                    .append(",\"density\":")
                    .append(Math.round(a.density() * 10) / 10.0)
                    .append(",\"densityLevel\":")
                    .append(str(m.densityLevel(a).name()))
                    .append(",\"camera\":")
                    .append(str(m.venue() == null ? null : m.venue().cameraOf(a.id)))
                    .append(",\"unitsHere\":")
                    .append(crowdwatch.core.AutoRulesProbe.unitsAt(m, a.id))
                    .append(",\"unitsWanted\":")
                    .append(crowdwatch.core.AutoRulesProbe.target(m, a.id))
                    .append(",\"links\":[");
            int k = 0;
            for (crowdwatch.ds.Graph.Edge e : m.map().neighbours(m.map().indexOf(a.id)))
                sb.append(k++ > 0 ? "," : "").append(str(m.map().name(e.to)));
            sb.append("]}");
        }
        return sb.append(']').toString();
    }

    /** @return JSON array of open incidents by priority */
    private String incidents() {
        StringBuilder sb = new StringBuilder("[");
        for (Incident i : m.openIncidentsByPriority()) {
            if (sb.length() > 1) sb.append(',');
            sb.append("{\"id\":")
                    .append(i.id)
                    .append(",\"category\":")
                    .append(str(i.category.code))
                    .append(",\"priority\":")
                    .append(str(i.priority.name()))
                    .append(",\"area\":")
                    .append(str(i.area.id))
                    .append(",\"status\":")
                    .append(str(i.status.name()))
                    .append(",\"unit\":")
                    .append(i.unitId == null ? "null" : str(i.unitId))
                    .append(",\"minutesOpen\":")
                    .append(i.minutesOpen(m.now()))
                    .append(",\"label\":")
                    .append(str(i.category.label))
                    .append(",\"reported\":")
                    .append(str(i.reported.format(HistoryEntry.FORMAT)))
                    .append(",\"automatic\":")
                    .append(i.automatic)
                    .append(",\"review\":")
                    .append(i.automatic && i.reviewedBy == null)
                    .append(",\"device\":")
                    .append(str(deviceText(i)))
                    .append(",\"acknowledged\":")
                    .append(i.acknowledged != null || i.status == IncidentStatus.ON_SCENE)
                    .append(",\"reminders\":")
                    .append(i.reminders)
                    .append(",\"lost\":")
                    .append(i.lostCase())
                    .append(",\"found\":")
                    .append(str(i.foundWhere))
                    .append('}');
        }
        return sb.append(']').toString();
    }

    /** @return what the assigned unit's device has done with an incident, in words */
    static String deviceText(Incident i) {
        if (!i.open()) return "closed";
        if (i.unitId == null) return "waiting in the " + i.priority + " queue";
        if (i.status == IncidentStatus.ON_SCENE) return "on scene";
        if (i.acknowledged != null) return "acknowledged";
        return i.reminders > 0 ? "not acknowledged - reminder sent" : "sent, not yet acknowledged";
    }

    /** @return true if a unit's device has been in contact within the last 30 seconds */
    private boolean online(Unit u) {
        return u.lastContact != null
                && java.time.Duration.between(u.lastContact, m.now()).getSeconds()
                        < crowdwatch.core.ConsoleRelay.DEVICE_ONLINE_SECONDS;
    }

    /**
     * Everything the console's overview needs in one reply: people and capacity, areas per level,
     * open incidents per priority, units per status and devices online, officer, automation,
     * dispatches awaiting review, evacuation and the archive count.
     */
    private String overview() {
        int people = 0, cap = 0, open = 0, waiting = m.waitingCount(), unack = 0, online = 0;
        int[] lv = new int[4], pr = new int[4], us = new int[4];
        for (Area a : m.areaTree().inOrder()) {
            people += a.occupancy;
            cap += a.capacity;
            lv[a.level.ordinal()]++;
        }
        for (Incident i : m.openIncidentsByPriority()) {
            open++;
            pr[i.priority.ordinal()]++;
            if (i.status == IncidentStatus.ASSIGNED && i.acknowledged == null) unack++;
        }
        for (Unit u : m.unitTree().inOrder()) {
            us[u.status.ordinal()]++;
            if (online(u)) online++;
        }
        VenueProfile v = m.venue();
        String rule = v == null || v.autoCategory == null
                ? null
                : v.autoCategory + " at " + v.autoLevel + (v.autoOnTrend ? " or TREND" : "");
        return "{\"venue\":" + str(m.venueName()) + ",\"code\":" + str(v == null ? "" : v.code) + ",\"now\":"
                + str(m.now().toLocalTime().withNano(0).toString())
                + ",\"people\":" + people + ",\"capacity\":" + cap + ",\"areas\":"
                + m.areaTree().size()
                + ",\"levels\":{\"LOW\":" + lv[0] + ",\"MODERATE\":" + lv[1] + ",\"HIGH\":" + lv[2] + ",\"CRITICAL\":"
                + lv[3] + "}"
                + ",\"incidents\":{\"open\":" + open + ",\"CRITICAL\":" + pr[0] + ",\"HIGH\":" + pr[1] + ",\"NORMAL\":"
                + pr[2] + ",\"LOW\":" + pr[3]
                + ",\"waiting\":" + waiting + ",\"unacknowledged\":" + unack + "}"
                + ",\"units\":{\"total\":" + m.unitTree().size() + ",\"AVAILABLE\":" + us[0] + ",\"BUSY\":" + us[1]
                + ",\"OFF_DUTY\":" + us[2] + ",\"UNREACHABLE\":" + us[3] + ",\"online\":" + online + "}"
                + ",\"review\":" + m.awaitingReview().length + ",\"automation\":" + m.automation() + ",\"autoRule\":"
                + str(rule)
                + ",\"officer\":" + str(m.officer()) + ",\"officerStatus\":" + str(m.officerStatus()) + ",\"overdue\":"
                + (m.officer() == null || m.officerStatus().contains("OVERDUE"))
                + ",\"evacuation\":" + str(m.evacuationZone()) + ",\"archived\":" + m.archivedCount()
                + ",\"proposal\":" + proposalJson() + ",\"signs\":" + m.pendingAnnouncements().length + ",\"stale\":"
                + staleCount()
                + ",\"lost\":" + missingCount() + ",\"events\":" + list(m.activeEvents()) + ",\"countCheck\":"
                + countCheckJson()
                + ",\"drill\":" + drill + ",\"heat\":" + heatJson() + ",\"sites\":"
                + (dataFolder != null && java.nio.file.Files.exists(dataFolder.resolve("sites.txt"))) + "}";
    }

    /** @return the weather and heat stress as JSON, or null without a recent reading */
    private String heatJson() {
        double[] w = m.records.weatherNow(m.now());
        if (w == null) return "null";
        return "{\"temp\":" + Math.round(w[0] * 10) / 10.0 + ",\"humidity\":" + Math.round(w[1]) + ",\"index\":"
                + Math.round(w[2]) + ",\"band\":" + str(m.records.heatBandNow(m.now())) + ",\"outdoor\":"
                + list(toList(m.outdoorAreas())) + "}";
    }

    private static LinkedList<String> toList(String[] a) {
        LinkedList<String> l = new LinkedList<>();
        for (String x : a) l.addLast(x);
        return l;
    }

    /** @return the count check as JSON {expected, counted, difference, ok}, or null if gates are not counted */
    private String countCheckJson() {
        long[] c = m.countCheck();
        if (c == null) return "null";
        long allowed = Math.max(50, Math.abs(c[0]) * Math.max(0, m.venue().reconcilePercent) / 100);
        return "{\"expected\":" + c[0] + ",\"counted\":" + c[1] + ",\"difference\":" + c[2] + ",\"ok\":"
                + (m.venue().reconcilePercent <= 0 || Math.abs(c[2]) <= allowed) + "}";
    }

    /** @return JSON array of units with status, current task and whether the device is online */
    private String units() {
        StringBuilder sb = new StringBuilder("[");
        for (Unit u : m.unitsSorted()) {
            if (sb.length() > 1) sb.append(',');
            Incident t = m.activeIncident(u.id);
            sb.append("{\"id\":")
                    .append(str(u.id))
                    .append(",\"name\":")
                    .append(str(u.name))
                    .append(",\"area\":")
                    .append(str(u.area.id))
                    .append(",\"sector\":")
                    .append(str(u.area.sector))
                    .append(",\"status\":")
                    .append(str(u.status.name()))
                    .append(",\"skills\":")
                    .append(str(u.skillList()))
                    .append(",\"online\":")
                    .append(online(u))
                    .append(",\"battery\":")
                    .append(u.battery)
                    .append(",\"shift\":")
                    .append(str(u.shift))
                    .append(",\"staged\":")
                    .append(str(u.stagedFor))
                    .append(",\"reinforcing\":")
                    .append(str(u.reinforcing))
                    .append(",\"home\":")
                    .append(str(u.home))
                    .append(",\"lastContact\":")
                    .append(u.lastContact == null ? "null" : str(u.lastContact.format(HistoryEntry.FORMAT)))
                    .append(",\"task\":")
                    .append(
                            t == null
                                    ? "null"
                                    : "{\"id\":" + t.id + ",\"label\":" + str(t.category.label) + ",\"area\":"
                                            + str(t.area.id) + ",\"priority\":" + str(t.priority.name())
                                            + ",\"device\":" + str(deviceText(t)) + "}")
                    .append('}');
        }
        return sb.append(']').toString();
    }

    /** @return one incident with its details, unit route and history; {"ok":false} if it is not in memory */
    private String incident(int id) {
        Incident i = m.findIncident(id);
        if (i == null) return err("no incident I" + id + " in memory (it may be archived)");
        Unit u = i.unitId == null ? null : m.findUnit(i.unitId);
        String route = "-";
        if (u != null) {
            CrowdMonitor.Route r = m.responderRoute(u.area.id, i.area.id);
            route = u.area == i.area
                    ? "the unit is there"
                    : r.found() ? r.path + " (" + r.walk + " min)" : "no route - ask the control room";
        }
        StringBuilder h = new StringBuilder("[");
        for (HistoryEntry e : i.history)
            h.append(h.length() > 1 ? "," : "")
                    .append("{\"t\":")
                    .append(str(e.time.format(HistoryEntry.FORMAT)))
                    .append(",\"text\":")
                    .append(str(e.text))
                    .append('}');
        return "{\"ok\":true,\"id\":" + i.id + ",\"category\":" + str(i.category.code) + ",\"label\":"
                + str(i.category.label) + ",\"priority\":" + str(i.priority.name())
                + ",\"area\":" + str(i.area.id) + ",\"areaName\":" + str(i.area.name) + ",\"status\":"
                + str(i.status.name()) + ",\"unit\":" + str(i.unitId)
                + ",\"reported\":" + str(i.reported.format(HistoryEntry.FORMAT)) + ",\"details\":" + str(i.details)
                + ",\"contact\":" + str(i.contact)
                + ",\"language\":" + str(i.language) + ",\"automatic\":" + i.automatic + ",\"reviewedBy\":"
                + str(i.reviewedBy) + ",\"open\":" + i.open()
                + ",\"device\":" + str(deviceText(i)) + ",\"route\":" + str(route)
                + ",\"lost\":" + i.lostCase() + ",\"foundWhere\":" + str(i.foundWhere) + ",\"foundBy\":"
                + str(i.foundBy) + ",\"search\":" + list(m.searchAreas(i))
                + ",\"meeting\":" + str(m.meetingFor(i.area.id)) + ",\"history\":" + h + "]}";
    }

    /** @return the venue's settings, categories, sectors and areas (for forms and the settings view) */
    private String venue() {
        VenueProfile v = m.venue();
        int[] t = m.thresholds();
        StringBuilder cats = new StringBuilder("["),
                sectors = new StringBuilder("["),
                ids = new StringBuilder("["),
                exits = new StringBuilder("[");
        for (Category c : m.categoryTree().inOrder())
            cats.append(cats.length() > 1 ? "," : "")
                    .append("{\"code\":")
                    .append(str(c.code))
                    .append(",\"label\":")
                    .append(str(c.label))
                    .append(",\"priority\":")
                    .append(str(c.priority.name()))
                    .append(",\"skill\":")
                    .append(str(c.skill))
                    .append('}');
        crowdwatch.ds.LinkedList<String> seen = new crowdwatch.ds.LinkedList<>();
        for (Area a : m.areaTree().inOrder()) {
            ids.append(ids.length() > 1 ? "," : "").append(str(a.id));
            if (!seen.contains(a.sector)) {
                seen.addLast(a.sector);
                sectors.append(sectors.length() > 1 ? "," : "").append(str(a.sector));
            }
        }
        for (String e : v.exits) exits.append(exits.length() > 1 ? "," : "").append(str(e));
        return "{\"name\":" + str(v.name) + ",\"code\":" + str(v.code) + ",\"thresholds\":[" + t[0] + "," + t[1] + ","
                + t[2] + "]"
                + ",\"auto\":"
                + (v.autoCategory == null
                        ? "null"
                        : "{\"category\":" + str(v.autoCategory) + ",\"level\":" + str(v.autoLevel) + ",\"trend\":"
                                + v.autoOnTrend + "}")
                + ",\"supervisionMinutes\":" + v.supervisionMinutes + ",\"ackMinutes\":" + v.ackMinutes
                + ",\"archiveMinutes\":" + v.archiveMinutes
                + ",\"gateway\":" + (v.gateway != null) + ",\"automation\":" + m.automation()
                + ",\"exits\":" + exits + "],\"categories\":" + cats + "],\"sectors\":" + sectors + "],\"areas\":" + ids
                + "],\"fireZones\":" + fireZoneList(v)
                + ",\"rules\":{\"stale\":" + v.staleMinutes + ",\"jump\":" + v.jumpPercent + ",\"onscene\":"
                + v.onSceneMinutes + ",\"autoclose\":" + v.autoCloseMinutes
                + ",\"maxwait\":" + v.maxWaitMinutes + ",\"preposition\":" + v.prepositionMinutes + ",\"holdflow\":"
                + v.holdFlow + ",\"cover\":" + v.coverSectors
                + ",\"propose\":" + v.proposeMinutes + ",\"signs\":" + v.signs + ",\"reinforceHigh\":" + v.reinforceHigh
                + ",\"reinforceCritical\":" + v.reinforceCritical
                + ",\"reinforceHold\":" + v.reinforceHold + ",\"reinforceMax\":" + v.reinforceMax
                + ",\"reinforceSkills\":" + list(v.reinforceSkills) + ",\"meeting\":" + str(v.meetingPoint)
                + ",\"lostRadius\":" + v.lostRadius + ",\"lostWiden\":" + v.lostWiden
                + ",\"events\":" + eventsJson(v) + ",\"shifts\":" + list(v.shiftChanges) + "}}";
    }

    /** @return names of the venue's fire zones as a JSON array */
    private static String fireZoneList(VenueProfile v) {
        StringBuilder sb = new StringBuilder("[");
        for (String[] z : v.fireZones) sb.append(sb.length() > 1 ? "," : "").append(str(z[0]));
        return sb.append(']').toString();
    }

    /** @return the venue's scheduled events as JSON */
    private static String eventsJson(VenueProfile v) {
        StringBuilder sb = new StringBuilder("[");
        for (String[] e : v.events)
            sb.append(sb.length() > 1 ? "," : "")
                    .append("{\"time\":")
                    .append(str(e[0]))
                    .append(",\"minutes\":")
                    .append(e[1])
                    .append(",\"zone\":")
                    .append(str(e[2]))
                    .append(",\"name\":")
                    .append(str(e[3]))
                    .append('}');
        return sb.append(']').toString();
    }

    /** @return the sampled readings of one area: seconds ago and people counted */
    private String readings(String id) {
        Area a = m.findArea(id);
        if (a == null) return err("unknown area " + id);
        StringBuilder sb = new StringBuilder(
                "{\"ok\":true,\"area\":" + str(a.id) + ",\"capacity\":" + a.capacity + ",\"readings\":[");
        for (int k = 0; k < a.readings.size(); k++) {
            Reading r = a.readings.get(k);
            sb.append(k > 0 ? "," : "")
                    .append("{\"s\":")
                    .append(java.time.Duration.between(r.time, m.now()).getSeconds())
                    .append(",\"n\":")
                    .append(r.occupancy)
                    .append('}');
        }
        return sb.append("]}").toString();
    }

    /** @return the evacuation in progress with its plan, or a preview of the plan for {@code zone} */
    private String evacuation(String zone) {
        StringBuilder sb = new StringBuilder("{\"active\":" + str(m.evacuationZone()) + ",\"zone\":"
                + str(m.evacuationZone() != null ? m.evacuationZone() : zone) + ",\"rows\":[");
        int k = 0;
        for (String[] r : m.evacuationRows(zone)) {
            sb.append(k++ > 0 ? "," : "")
                    .append("{\"from\":")
                    .append(str(r[0]))
                    .append(",\"exit\":")
                    .append(str(r[1]))
                    .append(",\"path\":")
                    .append(str(r[2]))
                    .append(",\"min\":")
                    .append(str(r[3]))
                    .append(",\"inZone\":")
                    .append("zone".equals(r[4]))
                    .append(",\"people\":")
                    .append(str(r[5]))
                    .append(",\"clear\":")
                    .append(str(r[6]))
                    .append('}');
        }
        return sb.append("],\"clearMinutes\":")
                .append(clearAfter(zone))
                .append('}')
                .toString();
    }

    /** @return estimated minutes to clear for the plan just listed (the live one, or the preview worked out by evacuationRows) */
    private int clearAfter(String zone) {
        int worst = 0;
        for (String[] r : m.evacuationRows(zone))
            if ("zone".equals(r[4]) && r[6] != null && r[6].matches("\\d+") && m.evacuationClearMinutesKnown())
                worst = Math.max(worst, Integer.parseInt(r[6]));
        return worst;
    }

    /**
     * @return the venue layout as JSON: drawing size, each area's position and crowd level, exits with their
     *         flow, links with capacity and lifts, fire zones; "map" is false when the venue has no layout
     */
    private String layout() {
        VenueProfile v = m.venue();
        if (v == null || v.positions.isEmpty()) return "{\"map\":false}";
        StringBuilder sb = new StringBuilder("{\"map\":true,\"image\":")
                .append(v.mapFile != null && v.mapBytes() != null)
                .append(",\"w\":")
                .append(v.mapWidth)
                .append(",\"h\":")
                .append(v.mapHeight)
                .append(",\"scale\":")
                .append(v.scale)
                .append(",\"areas\":[");
        int k = 0;
        for (String[] p : v.positions) {
            Area a = m.findArea(p[0]);
            if (a == null) continue;
            String shape = v.shapeOf(a.id);
            sb.append(k++ > 0 ? "," : "")
                    .append("{\"id\":")
                    .append(str(a.id))
                    .append(shape == null ? "" : ",\"shape\":[" + shape.trim().replace(' ', ',') + "]")
                    .append(",\"x\":")
                    .append(p[1])
                    .append(",\"y\":")
                    .append(p[2])
                    .append(",\"w\":")
                    .append(p[3])
                    .append(",\"h\":")
                    .append(p[4])
                    .append(",\"level\":")
                    .append(str(a.level.name()))
                    .append(",\"pct\":")
                    .append(a.percent())
                    .append(",\"restricted\":")
                    .append(a.restricted)
                    .append(",\"evacuating\":")
                    .append(a.evacuating)
                    .append(",\"exit\":")
                    .append(v.exits.contains(a.id))
                    .append(",\"flow\":")
                    .append(m.exitFlow(a.id))
                    .append(",\"zone\":")
                    .append(str(m.fireZoneOf(a.id)))
                    .append('}');
        }
        sb.append("],\"links\":[");
        k = 0;
        for (String[] l : v.links) {
            sb.append(k++ > 0 ? "," : "")
                    .append("{\"a\":")
                    .append(str(l[0].toUpperCase()))
                    .append(",\"b\":")
                    .append(str(l[1].toUpperCase()))
                    .append(",\"capacity\":")
                    .append(m.linkCapacity(l[0], l[1]))
                    .append(",\"lift\":")
                    .append(m.isLift(l[0], l[1]))
                    .append('}');
        }
        sb.append("],\"zones\":[");
        k = 0;
        for (String[] z : v.fireZones) sb.append(k++ > 0 ? "," : "").append(str(z[0]));
        return sb.append("]}").toString();
    }

    // console page files, loaded once from the jar (crowdwatch/net/web/)
    private static final crowdwatch.ds.AVLTree<String, String> RESOURCES = new crowdwatch.ds.AVLTree<>();

    /** @return a console file from the jar, cached after the first read */
    private static synchronized String resource(String name) {
        String s = RESOURCES.search(name);
        if (s != null) return s;
        try (java.io.InputStream in = ApiServer.class.getResourceAsStream("web/" + name)) {
            s = in == null ? "missing " + name : new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            s = "cannot read " + name;
        }
        RESOURCES.insert(name, s);
        return s;
    }

    /**
     * Everything a unit's device needs: the unit, its current task with the walking route,
     * its newest messages first, and the evacuation zone if one is in progress.
     * Also records that the device is online.
     *
     * @return JSON; {"ok":false,...} if the unit is unknown
     */
    private String unit(String id) {
        Unit u = m.findUnit(id);
        if (u == null) return err("unknown unit " + id);
        m.devicePoll(u.id);
        StringBuilder sb = new StringBuilder("{\"ok\":true,\"id\":")
                .append(str(u.id))
                .append(",\"name\":")
                .append(str(u.name))
                .append(",\"status\":")
                .append(str(u.status.name()))
                .append(",\"area\":")
                .append(str(u.area.id))
                .append(",\"task\":");
        Incident t = m.activeIncident(u.id);
        if (t == null) sb.append("null");
        else {
            CrowdMonitor.Route r = m.responderRoute(u.area.id, t.area.id);
            String way = u.area == t.area
                    ? "you are there"
                    : r.found() ? r.path + " (" + r.walk + " min)" : "ask the control room";
            sb.append("{\"id\":")
                    .append(t.id)
                    .append(",\"category\":")
                    .append(str(t.category.code))
                    .append(",\"label\":")
                    .append(str(t.category.label))
                    .append(",\"priority\":")
                    .append(str(t.priority.name()))
                    .append(",\"status\":")
                    .append(str(t.status.name()))
                    .append(",\"area\":")
                    .append(str(t.area.id))
                    .append(",\"areaName\":")
                    .append(str(t.area.name))
                    .append(",\"details\":")
                    .append(str(t.details))
                    .append(",\"acknowledged\":")
                    .append(t.acknowledged != null)
                    .append(",\"route\":")
                    .append(str(way))
                    .append('}');
        }
        sb.append(",\"messages\":[");
        for (int k = u.inbox.size() - 1; k >= 0; k--) {
            UnitMessage msg = u.inbox.get(k);
            if (k < u.inbox.size() - 1) sb.append(',');
            sb.append("{\"time\":")
                    .append(str(msg.time.toString()))
                    .append(",\"kind\":")
                    .append(str(msg.kind.name()))
                    .append(",\"incident\":")
                    .append(msg.incidentId)
                    .append(",\"text\":")
                    .append(str(msg.text))
                    .append('}');
        }
        sb.append("],\"lookouts\":[");
        int k = 0;
        for (Incident l : m.lostCases()) {
            if (l.foundAt != null) continue;
            sb.append(k++ > 0 ? "," : "")
                    .append("{\"id\":")
                    .append(l.id)
                    .append(",\"details\":")
                    .append(str(l.details))
                    .append(",\"area\":")
                    .append(str(l.area.id))
                    .append(",\"minutes\":")
                    .append(l.minutesOpen(m.now()))
                    .append('}');
        }
        if (t != null) sb.append("],\"lostTask\":").append(t.lostCase() && t.foundAt == null);
        else sb.append("],\"lostTask\":false");
        return sb.append(",\"evacuation\":")
                .append(str(m.evacuationZone()))
                .append('}')
                .toString();
    }

    /** @return who did something: the officer, or the unit (scout devices send their unit ID) */
    private static String by(AVLTree<String, String> q) {
        String o = q.search("officer");
        return o != null && !o.isBlank() ? o : q.search("unit");
    }

    /** @return the evacuation proposal as JSON, or null */
    private String proposalJson() {
        String[] p = m.proposal();
        return p == null
                ? "null"
                : "{\"zone\":" + str(p[0]) + ",\"reason\":" + str(p[1]) + ",\"time\":" + str(p[2]) + "}";
    }

    /** @return number of areas whose sensor data is stale or suspect */
    private int staleCount() {
        int n = 0;
        for (Area a : m.areaTree().inOrder()) if (a.staleSince != null || a.suspect != null) n++;
        return n;
    }

    /** @return open lost-person cases where the person is still missing */
    private int missingCount() {
        int n = 0;
        for (Incident i : m.lostCases()) if (i.foundAt == null) n++;
        return n;
    }

    /** @return a JSON array of strings */
    private static String list(crowdwatch.ds.LinkedList<String> l) {
        StringBuilder sb = new StringBuilder("[");
        for (String s : l) sb.append(sb.length() > 1 ? "," : "").append(str(s));
        return sb.append(']').toString();
    }

    /** @return open lost-person cases with their search areas and found state */
    private String lost() {
        StringBuilder sb = new StringBuilder("[");
        for (Incident i : m.lostCases()) {
            if (sb.length() > 1) sb.append(',');
            sb.append("{\"id\":")
                    .append(i.id)
                    .append(",\"details\":")
                    .append(str(i.details))
                    .append(",\"area\":")
                    .append(str(i.area.id))
                    .append(",\"areaName\":")
                    .append(str(i.area.name))
                    .append(",\"priority\":")
                    .append(str(i.priority.name()))
                    .append(",\"status\":")
                    .append(str(i.status.name()))
                    .append(",\"unit\":")
                    .append(str(i.unitId))
                    .append(",\"minutes\":")
                    .append(i.minutesOpen(m.now()))
                    .append(",\"reported\":")
                    .append(str(i.reported.format(HistoryEntry.FORMAT)))
                    .append(",\"contact\":")
                    .append(str(i.contact))
                    .append(",\"language\":")
                    .append(str(i.language))
                    .append(",\"found\":")
                    .append(i.foundAt != null)
                    .append(",\"foundWhere\":")
                    .append(str(i.foundWhere))
                    .append(",\"foundBy\":")
                    .append(str(i.foundBy))
                    .append(",\"search\":")
                    .append(list(m.searchAreas(i)))
                    .append(",\"radius\":")
                    .append(i.searchMinutes)
                    .append(",\"meeting\":")
                    .append(str(m.meetingFor(i.area.id)))
                    .append('}');
        }
        return sb.append(']').toString();
    }

    /** @return public messages: drafts awaiting a decision first, then the latest decided ones */
    private String announcements() {
        StringBuilder sb = new StringBuilder("[");
        int k = 0;
        for (crowdwatch.core.AutoRules.Announcement a : m.announcements()) {
            if (k++ == 30) break;
            if (sb.length() > 1) sb.append(',');
            sb.append("{\"id\":")
                    .append(a.id)
                    .append(",\"time\":")
                    .append(str(a.time.format(HistoryEntry.FORMAT)))
                    .append(",\"ref\":")
                    .append(str(a.ref))
                    .append(",\"text\":")
                    .append(str(a.text))
                    .append(",\"status\":")
                    .append(str(a.status))
                    .append(",\"by\":")
                    .append(str(a.decidedBy))
                    .append('}');
        }
        return sb.append(']').toString();
    }

    /**
     * Health check for monitoring tools (no key needed, no venue data): "ok", "degraded" with the
     * reasons, or "fail" (HTTP 503) when no venue is loaded or saving has stopped for 5 minutes.
     */
    private String health() {
        crowdwatch.ds.LinkedList<String> problems = new crowdwatch.ds.LinkedList<>();
        boolean fail = m.venue() == null;
        if (fail) problems.addLast("no venue loaded");
        else {
            if (m.officer() == null || m.officerStatus().contains("OVERDUE"))
                problems.addLast("officer check-in overdue");
            int stale = staleCount();
            if (stale > 0) problems.addLast(stale + " area(s) with stale or suspect sensor data");
            int unreachable = 0;
            for (Unit u : m.unitTree().inOrder())
                if (u.status == crowdwatch.model.Enums.UnitStatus.UNREACHABLE) unreachable++;
            if (unreachable > 0) problems.addLast(unreachable + " unit(s) unreachable");
            if (m.evacuationZone() != null) problems.addLast("evacuation in progress");
            java.time.LocalDateTime saved = m.lastSaved();
            if (saved != null && java.time.Duration.between(saved, m.now()).toMinutes() >= 5) {
                fail = true;
                problems.addLast("not saved for "
                        + java.time.Duration.between(saved, m.now()).toMinutes() + " min");
            }
            java.time.LocalDateTime copied = standbyCopied != null ? standbyCopied : standbySince;
            if (standbyKey != null
                    && java.time.Duration.between(copied, m.now()).getSeconds() > 3L * Standby.COPY_SECONDS)
                problems.addLast("standby has no recent copy");
            if (paused()) problems.addLast(role() + (pausedBy != null && !handingOver ? ": " + pausedBy : ""));
        }
        return "{\"status\":" + str(fail ? "fail" : problems.isEmpty() ? "ok" : "degraded") + ",\"problems\":"
                + list(problems)
                + ",\"time\":" + str(m.now().withNano(0).toString()) + ",\"lastSaved\":"
                + str(m.lastSaved() == null ? null : m.lastSaved().withNano(0).toString())
                + (standbyKey == null
                        ? ""
                        : ",\"standbyCopied\":"
                                + str(
                                        standbyCopied == null
                                                ? null
                                                : standbyCopied.withNano(0).toString()) + ",\"role\":" + str(role())
                                + ",\"term\":" + term)
                + "}";
    }

    /**
     * The standby's requests, all with the standby key: GET copy, GET changes (the long poll),
     * POST handover and POST stepdown. 404 if no standby key is set, 401 for a wrong key.
     */
    private void standbyEndpoint(HttpExchange ex, String endpoint, AVLTree<String, String> q) throws IOException {
        byte[] k = standbyKey;
        if (k == null || database == null || dataFolder == null) {
            send(ex, 404, "application/json", err("no standby is set up on this server"));
            return;
        }
        String given = header(ex, Standby.HEADER);
        if (!sameKey(new String(k, StandardCharsets.UTF_8), given)) {
            send(ex, 401, "application/json", err("missing or wrong standby key"));
            return;
        }
        String caller = ex.getRemoteAddress().getAddress().getHostAddress();
        switch (endpoint) {
            case "GET /api/standby/copy" -> standbyCopy(ex);
            case "GET /api/standby/changes" -> {
                long since = parseLong(q.search("since"), -1),
                        wait = Math.min(30_000, Math.max(0, parseLong(q.search("wait"), 0)));
                long port = parseLong(q.search("port"), 0);
                if (port > 0 && port < 65536 && !steppedDown)
                    standbyPeer = ("1".equals(q.search("https")) ? "https://" : "http://") + host(caller) + ":" + port;
                crowdwatch.db.Journal j = database.journal();
                String epoch = q.search("epoch");
                long from = parseLong(q.search("from"), -1);
                boolean follows = j != null && epoch != null && from >= 1;
                long until = System.currentTimeMillis() + wait;
                synchronized (changeSignal) {
                    for (long left = wait;
                            (follows ? !j.ready(epoch, from) : changes.get() <= since)
                                    && !handingOver
                                    && !steppedDown
                                    && left > 0;
                            left = until - System.currentTimeMillis())
                        try {
                            changeSignal.wait(left);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                }
                StringBuilder sb = new StringBuilder("{\"changes\":")
                        .append(changes.get())
                        .append(",\"term\":")
                        .append(term)
                        .append(",\"role\":")
                        .append(str(role()))
                        .append(",\"handover\":")
                        .append(handingOver);
                if (j != null) sb.append(",\"epoch\":").append(str(j.epoch));
                if (follows) {
                    crowdwatch.ds.LinkedList<crowdwatch.db.Journal.Entry> es = j.from(epoch, from, ENTRY_CHARS);
                    if (es == null) sb.append(",\"gone\":true");
                    else if (!es.isEmpty()) {
                        sb.append(",\"next\":").append(es.getFirst().seq()).append(",\"entries\":[");
                        int n = 0;
                        for (crowdwatch.db.Journal.Entry e : es)
                            sb.append(n++ > 0 ? ",\"" : "\"")
                                    .append(java.util.Base64.getEncoder()
                                            .encodeToString(e.text().getBytes(StandardCharsets.UTF_8)))
                                    .append('"');
                        sb.append(']');
                    }
                }
                send(ex, 200, "application/json", sb.append('}').toString());
            }
            case "POST /api/standby/handover" -> {
                if (steppedDown) {
                    send(ex, 409, "application/json", err("this server already stepped down"));
                    return;
                }
                if (standbyPeer == null) {
                    send(ex, 409, "application/json", err("no standby is connected to take over"));
                    return;
                }
                handingOver = true;
                sync();
                try {
                    database.save(m);
                } catch (Exception e) {
                    handingOver = false;
                    sync();
                    send(
                            ex,
                            503,
                            "application/json",
                            err("save failed, not handing over: " + crowdwatch.db.Database.explain(e)));
                    return;
                }
                changed();
                send(
                        ex,
                        200,
                        "application/json",
                        "{\"ok\":true,\"message\":"
                                + str("changes paused; the standby at " + standbyPeer + " takes over with term "
                                        + (term + 1))
                                + "}");
            }
            case "POST /api/standby/stepdown" -> {
                long t = parseLong(q.search("term"), 0), port = parseLong(q.search("port"), 0);
                if (t <= term) {
                    send(ex, 409, "application/json", err("this server's term is " + term));
                    return;
                }
                String to = port > 0 && port < 65536
                        ? ("1".equals(q.search("https")) ? "https://" : "http://") + host(caller) + ":" + port
                        : null;
                stepDown("the server at " + (to == null ? caller : to) + " is in charge with term " + t, to);
                send(ex, 200, "application/json", "{\"ok\":true,\"message\":\"stepped down\"}");
            }
            default -> send(ex, 404, "application/json", err("unknown standby request"));
        }
    }

    /**
     * Compares a key in constant time: both are hashed first, so neither the matching prefix nor
     * the key's length shows in how long the comparison takes.
     */
    public static boolean sameKey(String expected, String given) {
        if (expected == null || given == null) return false;
        try {
            java.security.MessageDigest a = java.security.MessageDigest.getInstance("SHA-256"),
                    b = java.security.MessageDigest.getInstance("SHA-256");
            return java.security.MessageDigest.isEqual(
                    a.digest(expected.getBytes(StandardCharsets.UTF_8)),
                    b.digest(given.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static long parseLong(String s, long otherwise) {
        try {
            return s == null ? otherwise : Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return otherwise;
        }
    }

    private static String host(String address) {
        return address.contains(":") ? "[" + address + "]" : address;
    }

    /**
     * GET /api/standby/copy: saves the venue and sends a copy of its database and accounts as a zip,
     * only to a caller with the standby key. 404 if no standby key is set, 401 for a wrong key, 503
     * if the copy could not be made.
     */
    private void standbyCopy(HttpExchange ex) throws IOException {
        crowdwatch.db.Database db = database;
        java.nio.file.Path tmp = null;
        try {
            long at = changes.get();
            try {
                tmp = Standby.prepare(db, m, dataFolder);
            } catch (Exception e) {
                send(ex, 503, "application/json", err("copy failed: " + crowdwatch.db.Database.explain(e)));
                return;
            }
            ex.getResponseHeaders().set("Content-Type", "application/zip");
            ex.getResponseHeaders().set(Standby.TERM_HEADER, Long.toString(term));
            ex.getResponseHeaders().set(Standby.CHANGES_HEADER, Long.toString(at));
            ex.sendResponseHeaders(200, 0);
            OutputStream o = ex.getResponseBody();
            try {
                Standby.write(tmp, db, standbyAccounts, o);
            } catch (RuntimeException e) {
                throw new IOException(e);
            }
            Standby.delete(tmp);
            tmp = null;
            standbyCopied = m.now();
            o.close();
        } finally {
            Standby.delete(tmp);
            ex.close();
        }
    }

    /** @return JSON for the control room: automation, officer, incidents awaiting review, evacuation and its plan */
    private String status() {
        StringBuilder sb = new StringBuilder("{\"automation\":")
                .append(m.automation())
                .append(",\"officer\":")
                .append(str(m.officerStatus()))
                .append(",\"overdue\":")
                .append(m.officerStatus().contains("OVERDUE") || m.officer() == null)
                .append(",\"review\":[");
        Incident[] rv = m.awaitingReview();
        for (int k = 0; k < rv.length; k++)
            sb.append(k > 0 ? "," : "")
                    .append("{\"id\":")
                    .append(rv[k].id)
                    .append(",\"area\":")
                    .append(str(rv[k].area.id))
                    .append(",\"details\":")
                    .append(str(rv[k].details))
                    .append(",\"unit\":")
                    .append(rv[k].unitId == null ? "null" : str(rv[k].unitId))
                    .append('}');
        sb.append("],\"evacuation\":").append(str(m.evacuationZone())).append(",\"plan\":[");
        int k = 0;
        for (String line : m.evacuationPlan()) sb.append(k++ > 0 ? "," : "").append(str(line));
        return sb.append("]}").toString();
    }

    /** POST /api/automation: on=1 or on=0, with the officer's name (counts as a check-in). */
    private Result automation(AVLTree<String, String> q) {
        Result in = m.officerCheckIn(q.search("officer"));
        if (!in.ok) return in;
        boolean on = !"0".equals(q.search("on"));
        m.setAutomation(on);
        return Result.ok("Automatic dispatch switched " + (on ? "ON" : "OFF") + " by " + m.officer() + ".");
    }

    /** @return JSON array of the 50 newest alerts */
    private String alerts() {
        StringBuilder sb = new StringBuilder("[");
        int n = 0;
        for (Alert a : m.alerts()) {
            if (n++ == 50) break;
            if (sb.length() > 1) sb.append(',');
            sb.append("{\"time\":")
                    .append(str(a.time.toString()))
                    .append(",\"kind\":")
                    .append(str(a.kind.name()))
                    .append(",\"ref\":")
                    .append(str(a.ref))
                    .append(",\"text\":")
                    .append(str(a.text))
                    .append('}');
        }
        return sb.append(']').toString();
    }

    /**
     * @param q parameters from, to and avoid (avoid=0 gives the shortest walk; anything else the crowd-aware route)
     * @return JSON with found, walkMinutes and path
     */
    private String route(AVLTree<String, String> q) {
        CrowdMonitor.Route r = m.route(q.search("from"), q.search("to"), !"0".equals(q.search("avoid")));
        StringBuilder sb = new StringBuilder("{\"found\":")
                .append(r.found())
                .append(",\"walkMinutes\":")
                .append(r.found() ? r.walk : -1)
                .append(",\"path\":[");
        int i = 0;
        for (String s : r.path) sb.append(i++ > 0 ? "," : "").append(str(s));
        return sb.append("]}").toString();
    }

    /** @return the source parameter as an enum, SENSOR if missing */
    private static Source source(AVLTree<String, String> q) {
        String s = q.search("source");
        return s == null ? Source.SENSOR : Source.valueOf(s.trim().toUpperCase());
    }

    /**
     * Parses a number parameter. A leading letter is dropped so "I1001" works as an incident ID.
     *
     * @throws IllegalArgumentException if the parameter is missing or not a number (reply 400)
     */
    static int num(String s) {
        if (s == null) throw new IllegalArgumentException("missing number");
        return Integer.parseInt(s.trim().replaceAll("^[A-Za-z]", ""));
    }

    /** Switches on personal logins, device codes and the audit log (null switches them off). */
    public void setAccounts(Accounts a) {
        accounts = a;
    }

    /** @return the accounts in use, or null */
    public Accounts accounts() {
        return accounts;
    }

    private static Accounts.Who accountsWho(String name, Accounts.Role role, String unit) {
        // Who has a package-private constructor; this keeps SYSTEM a constant
        return new Accounts.Who(name, role, unit);
    }

    /** @return the token of an {@code Authorization: Bearer} header, or null */
    private static String bearer(HttpExchange ex) {
        String a = header(ex, "Authorization");
        return a != null && a.regionMatches(true, 0, "Bearer ", 0, 7)
                ? a.substring(7).trim()
                : null;
    }

    // name of the session cookie of the plain dashboard
    static final String COOKIE = "cw_session";

    /** @return the value of a cookie, or null */
    private static String cookie(HttpExchange ex, String name) {
        for (String h : ex.getRequestHeaders().getOrDefault("Cookie", java.util.List.of()))
            for (String part : h.split(";")) {
                String t = part.trim();
                if (t.startsWith(name + "=")) return t.substring(name.length() + 1);
            }
        return null;
    }

    /**
     * Sign-in and sign-out of the plain dashboard (no JavaScript needed): a form post that sets or
     * clears an HttpOnly, SameSite=Strict session cookie (Secure with HTTPS) and goes back to /classic.
     */
    private void classicSign(HttpExchange ex, Accounts acc, String endpoint, AVLTree<String, String> q)
            throws IOException {
        String flags = "; Path=/; HttpOnly; SameSite=Strict"
                + (ex instanceof com.sun.net.httpserver.HttpsExchange ? "; Secure" : "");
        String back = "/classic";
        if (endpoint.equals("POST /classic/logout")) {
            if (acc != null) acc.logout(cookie(ex, COOKIE));
            ex.getResponseHeaders().add("Set-Cookie", COOKIE + "=; Max-Age=0" + flags);
        } else if (acc != null) {
            Accounts.Login in = acc.login(q.search("user"), q.search("password"), q.search("code"), m.now());
            if (in.setUpOnly) {
                acc.logout(in.token);
                back = "/classic?msg="
                        + java.net.URLEncoder.encode(
                                "Your role needs two-step sign-in: set it up in the web console first",
                                StandardCharsets.UTF_8);
            } else if (in.token != null)
                ex.getResponseHeaders()
                        .add(
                                "Set-Cookie",
                                COOKIE + "=" + in.token + "; Max-Age=" + Accounts.SESSION_HOURS * 3600 + flags);
            else
                back = "/classic?msg="
                        + java.net.URLEncoder.encode(
                                in.needCode
                                        ? "Enter the code from your authenticator app"
                                        : "Wrong user name or password, or the account is locked",
                                StandardCharsets.UTF_8);
        }
        ex.getResponseHeaders().add("Location", back);
        send(ex, 303, "text/plain", "");
    }

    /** @return who is calling: a signed-in user, a scout device code, the scout key, or null */
    private Accounts.Who identify(Accounts acc, HttpExchange ex, String given) {
        if (acc != null) {
            boolean active = !"1".equals(ex.getRequestHeaders().getFirst(BACKGROUND));
            Accounts.Who w = acc.session(bearer(ex), m.now(), active);
            if (w != null) return w;
            w = acc.session(cookie(ex, COOKIE), m.now(), active); // the plain dashboard signs in with a cookie
            if (w != null) return w;
            w = acc.device(given);
            if (w != null) return w;
        }
        if (scoutKey != null && sameKey(scoutKey, given)) return new Accounts.Who("scout key", null, null);
        return null;
    }

    /**
     * Checks the caller's rights for an endpoint. For a signed-in user the officer name is
     * always the user's own (a typed name is ignored), so nobody can act in someone else's
     * name. A device code may act only for its own unit.
     *
     * @return null if allowed, otherwise the reason for 403
     */
    private String permit(Accounts.Who who, String endpoint, AVLTree<String, String> q) {
        if (who.role == null) { // scout key or device code
            if (!in(endpoint, SCOUT)) return "a scout device cannot use " + endpoint;
            if (who.unit == null) return null;
            switch (endpoint) {
                case "GET /api/unit" -> q.insert("id", who.unit);
                case "POST /api/ack",
                        "POST /api/sos",
                        "POST /api/foundperson",
                        "POST /api/message",
                        "POST /api/position",
                        "POST /api/duty" -> {
                    q.insert("unit", who.unit);
                    q.delete("officer");
                }
                case "GET /api/messages" -> q.insert("unit", who.unit);
                case "POST /api/onscene", "POST /api/resolve", "POST /api/found" -> {
                    Incident i;
                    try (var lockHeld = m.read()) {
                        i = m.findIncident(num(q.search("id")));
                    }
                    if (i == null || !who.unit.equalsIgnoreCase(i.unitId))
                        return "this device belongs to " + who.unit + " and can only act on its own tasks";
                    q.insert("unit", who.unit);
                    q.delete("officer");
                }
                default -> {}
            }
            return null;
        }
        if (who.setUpOnly && !in(endpoint, SET_UP)) return SET_UP_FIRST;
        if (who != SYSTEM) q.insert("officer", who.name);
        Accounts.Role need;
        if (in(endpoint, ADMIN_ONLY)) need = Accounts.Role.ADMIN;
        else if (in(endpoint, OFFICER_GETS)) need = Accounts.Role.OFFICER;
        else if (endpoint.startsWith("GET ")) need = Accounts.Role.OPERATOR;
        else if (in(endpoint, OPERATOR_POSTS)) need = Accounts.Role.OPERATOR;
        else need = Accounts.Role.OFFICER;
        return who.atLeast(need) ? null : "your role " + who.role + " cannot use " + endpoint + " (needs " + need + ")";
    }

    // parameters that are never written to the audit log
    private static final String[] SECRET = {"password", "key", "token", "back"};

    /** Writes one change to the audit log: who, which endpoint, its parameters, the result. */
    private void audit(Accounts.Who who, String endpoint, AVLTree<String, String> q, boolean ok, String result) {
        Accounts acc = accounts;
        if (ok && standbyKey != null) changed();
        if (acc == null) return;
        StringBuilder sb = new StringBuilder();
        for (String k : q.keysInOrder())
            if (!in(k, SECRET)) sb.append(k).append('=').append(q.search(k)).append(' ');
        String role = who == null ? "-" : who.role != null ? who.role.name() : who.unit != null ? "DEVICE" : "SCOUT";
        acc.record(
                m.now(),
                who == null ? "?" : who.name,
                role,
                endpoint.substring(endpoint.indexOf(' ') + 1).replaceFirst("^/api/", ""),
                sb.toString().trim() + " -> " + result,
                ok);
    }

    /** POST /api/login: user and password; replies with a session token, or 401. */
    private void login(HttpExchange ex, Accounts acc, AVLTree<String, String> q) throws IOException {
        String type = "application/json";
        if (acc == null || !acc.hasUsers()) {
            send(ex, 404, type, err("personal logins are not switched on for this server"));
            return;
        }
        Accounts.Login in = acc.login(q.search("user"), q.search("password"), q.search("code"), m.now());
        if (in.needCode) {
            send(
                    ex,
                    401,
                    type,
                    "{\"ok\":false,\"needCode\":true,\"message\":"
                            + str(
                                    q.search("code") == null
                                            ? "enter the 6-digit code from your authenticator app"
                                            : "wrong code from the authenticator app")
                            + "}");
            return;
        }
        String token = in.token;
        if (token == null) {
            send(ex, 401, type, err("wrong user name or password, or the account is locked or switched off"));
            return;
        }
        Accounts.Who w = acc.session(token, m.now());
        send(
                ex,
                200,
                type,
                "{\"ok\":true,\"token\":" + str(token) + ",\"name\":" + str(w.name) + ",\"role\":" + str(w.role.name())
                        + ",\"hours\":" + Accounts.SESSION_HOURS + ",\"idleMinutes\":" + acc.idleMinutes()
                        + ",\"twoStepSetUp\":" + in.setUpOnly + "}");
    }

    /** GET /api/me: who the caller is, and whether the server asks for a login. */
    private String me(Accounts.Who who, Accounts acc) {
        boolean logins = acc != null && acc.hasUsers();
        if (who == null)
            return "{\"signedIn\":false,\"logins\":" + logins + ",\"keyRequired\":" + (apiKey != null) + "}";
        String role = who.role != null ? who.role.name() : who.unit != null ? "DEVICE" : "SCOUT";
        return "{\"signedIn\":true,\"logins\":" + logins + ",\"name\":" + str(who.name) + ",\"role\":" + str(role)
                + ",\"unit\":" + str(who.unit)
                + ",\"system\":" + (who == SYSTEM) + ",\"twoStep\":"
                + (acc != null
                        && acc.user(who.name) != null
                        && acc.user(who.name).twoStep())
                + ",\"twoStepRequired\":" + (acc != null && acc.twoStepRequired(who.name)) + ",\"twoStepSetUp\":"
                + who.setUpOnly + "}";
    }

    /**
     * User accounts (admin), device codes (officer) and the audit log (officer).
     *
     * @return { HTTP code, JSON body }
     */
    private String[] accountsEndpoint(Accounts acc, Accounts.Who who, String endpoint, AVLTree<String, String> q) {
        String done;
        switch (endpoint) {
            case "GET /api/users" -> {
                StringBuilder sb = new StringBuilder("[");
                for (Accounts.User u : acc.users()) {
                    if (sb.length() > 1) sb.append(',');
                    sb.append("{\"name\":")
                            .append(str(u.name))
                            .append(",\"role\":")
                            .append(str(u.role.name()))
                            .append(",\"active\":")
                            .append(u.active)
                            .append(",\"twoStep\":")
                            .append(u.twoStep())
                            .append(",\"directory\":")
                            .append(acc.isDirectoryUser(u.name))
                            .append('}');
                }
                return new String[] {"200", sb.append(']').toString()};
            }
            case "POST /api/users" -> {
                String name = q.search("name");
                String pw = q.search("password");
                if (pw != null && pw.isEmpty()) pw = null;
                Accounts.Role role;
                try {
                    role = Accounts.Role.valueOf(
                            String.valueOf(q.search("role")).trim().toUpperCase());
                } catch (IllegalArgumentException e) {
                    role = acc.user(name) == null ? null : acc.user(name).role;
                }
                done = "1".equals(q.search("directory"))
                        ? acc.setDirectoryUser(name, role)
                        : acc.setUser(name, role, pw);
                if (done == null && "off".equals(q.search("twostep"))) done = acc.stopTwoStep(name);
                if (done == null && q.search("active") != null)
                    done = acc.setActive(name, !"0".equals(q.search("active")) && !"false".equals(q.search("active")));
                if (done == null)
                    done = "OK: user " + name + " saved as " + acc.user(name).role
                            + (acc.user(name).active ? "" : " (switched off)");
            }
            case "POST /api/devices/code" -> {
                String unit;
                try (var lockHeld = m.read()) {
                    Unit u = m.findUnit(q.search("unit"));
                    unit = u == null ? null : u.id;
                }
                if (unit == null) done = "unknown unit " + q.search("unit");
                else {
                    String code = acc.issueDevice(unit);
                    audit(who, endpoint, q, true, "new device code issued for " + unit);
                    return new String[] {
                        "200",
                        "{\"ok\":true,\"unit\":" + str(unit) + ",\"code\":" + str(code) + ",\"message\":"
                                + str("Device code for " + unit + ": " + code
                                        + " (the unit's earlier code no longer works)")
                                + "}"
                    };
                }
            }
            case "POST /api/twostep/start" -> {
                String secret = acc.startTwoStep(who.name);
                if (secret == null) return new String[] {"422", err("two-step sign-in is for personal users only")};
                return new String[] {
                    "200",
                    "{\"ok\":true,\"secret\":" + str(secret) + ",\"link\":"
                            + str(Accounts.twoStepLink(who.name, secret)) + ",\"message\":"
                            + str(
                                    "Add CrowdWatch to your authenticator app with this key, then enter the code it shows")
                            + "}"
                };
            }
            case "POST /api/twostep/confirm" -> {
                String r = acc.confirmTwoStep(who.name, q.search("code"), m.now());
                done = r == null
                        ? "OK: two-step sign-in is on for " + who.name
                                + "; from now on a sign-in also needs the app's code"
                        : r;
            }
            case "POST /api/twostep/off" -> {
                Accounts.User u = acc.user(who.name);
                if (u == null || !u.twoStep()) done = "two-step sign-in is not on";
                else if (acc.twoStepRequired(who.name))
                    done = "your role " + u.role
                            + " must keep two-step sign-in; an administrator can reset it if the phone is lost";
                else if (!Totp.verify(u.totp, q.search("code"), m.now()))
                    done = "enter the current code from your app to switch it off";
                else {
                    String r = acc.stopTwoStep(who.name);
                    done = r == null ? "OK: two-step sign-in switched off for " + who.name : r;
                }
            }
            case "POST /api/users/reset" -> {
                String code = acc.issueReset(q.search("name"), m.now());
                if (code == null) done = "no such user, or the user signs in with the company directory";
                else {
                    audit(who, endpoint, q, true, "reset code issued for " + q.search("name"));
                    return new String[] {
                        "200",
                        "{\"ok\":true,\"code\":" + str(code) + ",\"minutes\":" + Accounts.RESET_MINUTES
                                + ",\"message\":"
                                + str(
                                        "Reset code for " + q.search("name") + ": " + code + " - valid "
                                                + Accounts.RESET_MINUTES
                                                + " minutes. Give it to the user in person or by phone; they choose a new password with it on the sign-in page.")
                                + "}"
                    };
                }
            }
            case "POST /api/devices/revoke" ->
                done = acc.revokeDevice(String.valueOf(q.search("unit")))
                        ? "OK: the device code of " + q.search("unit") + " was cancelled"
                        : "unit " + q.search("unit") + " has no device code";
            case "GET /api/audit/check" -> {
                AuditChain.Result r = acc.checkAudit();
                StringBuilder sb =
                        new StringBuilder("{\"intact\":" + r.intact() + ",\"checked\":" + r.checked + ",\"message\":"
                                + str(
                                        r.intact()
                                                ? "Intact: " + r.checked + " linked entries checked."
                                                : r.problems.size() + " problem(s) found")
                                + ",\"problems\":[");
                int n = 0;
                for (String p : r.problems) {
                    if (n++ > 0) sb.append(',');
                    sb.append(str(p));
                }
                return new String[] {"200", sb.append("]}").toString()};
            }
            case "GET /api/audit" -> {
                StringBuilder sb = new StringBuilder("[");
                for (Accounts.Entry e : acc.recentAudit(200)) {
                    if (sb.length() > 1) sb.append(',');
                    sb.append("{\"time\":")
                            .append(str(e.at.withNano(0).toString()))
                            .append(",\"user\":")
                            .append(str(e.user))
                            .append(",\"role\":")
                            .append(str(e.role))
                            .append(",\"action\":")
                            .append(str(e.action))
                            .append(",\"summary\":")
                            .append(str(e.summary))
                            .append(",\"ok\":")
                            .append(e.ok)
                            .append('}');
                }
                return new String[] {"200", sb.append(']').toString()};
            }
            default -> {
                return new String[] {"404", err("unknown endpoint " + endpoint)};
            }
        }
        boolean ok = done.startsWith("OK");
        audit(who, endpoint, q, ok, done);
        return new String[] {
            ok ? "200" : "422", "{\"ok\":" + ok + ",\"message\":" + str(ok ? done.substring(4) : done) + "}"
        };
    }

    /** @return the first value of a request header, or null */
    private static String header(HttpExchange ex, String name) {
        return ex.getRequestHeaders().getFirst(name);
    }

    /**
     * Parses URL-encoded parameters ({@code a=1&b=2}) into an AVL tree. A key without '=' gets an empty value.
     */
    static AVLTree<String, String> params(String raw) {
        AVLTree<String, String> p = new AVLTree<>();
        if (raw == null || raw.isEmpty()) return p;
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            String k = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
            String v = eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            if (!k.isEmpty()) p.insert(k, v);
        }
        return p;
    }

    /**
     * Writes a string as a JSON string literal, escaping quotes, backslashes and control characters.
     * @return the quoted string, or null (unquoted) for a null value
     */
    static String str(String s) {
        if (s == null) return "null";
        StringBuilder sb = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        return sb.append('"').toString();
    }

    /** @return a JSON error object */
    private static String err(String msg) {
        return "{\"ok\":false,\"message\":" + str(msg) + "}";
    }

    /**
     * Sends the response. A 303 redirect has no body. CORS is open so other web pages can call the API.
     */
    private static void sendBytes(HttpExchange ex, int code, String type, byte[] b) throws IOException {
        if (ex instanceof com.sun.net.httpserver.HttpsExchange)
            ex.getResponseHeaders().set("Strict-Transport-Security", "max-age=31536000");
        ex.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        ex.getResponseHeaders().set("Content-Type", type);
        ex.sendResponseHeaders(code, b.length == 0 ? -1 : b.length);
        if (b.length > 0)
            try (OutputStream o = ex.getResponseBody()) {
                o.write(b);
            }
        ex.close();
    }

    private static void send(HttpExchange ex, int code, String type, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        if (ex instanceof com.sun.net.httpserver.HttpsExchange)
            ex.getResponseHeaders().set("Strict-Transport-Security", "max-age=31536000");
        ex.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        ex.getResponseHeaders().set("Content-Type", type);
        ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        ex.sendResponseHeaders(code, code == 303 ? -1 : b.length);
        if (code != 303)
            try (OutputStream o = ex.getResponseBody()) {
                o.write(b);
            }
        ex.close();
    }
}
