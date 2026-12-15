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
public final class ApiServer {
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
    private final ApiViews views;
    private final AccountsApi accountsApi;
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
        "GET /favicon.ico",
        "GET /favicon.svg",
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
        this.views = new ApiViews(monitor, this);
        this.accountsApi = new AccountsApi(monitor, this);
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

    /** @return true when this server runs a drill */
    boolean drill() {
        return drill;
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
            String contentType = header(ex, "Content-Type");
            if (contentType != null
                    && contentType.toLowerCase(java.util.Locale.ROOT).startsWith("application/json")) {
                send(ex, 415, JSON, err("send form fields (application/x-www-form-urlencoded), not JSON"));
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
            String[] reply = accountsApi.handle(c.acc, c.who, endpoint, c.q);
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
            case "GET /favicon.ico", "GET /favicon.svg" -> send(c.ex, 200, "image/svg+xml", resource("favicon.svg"));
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
            body = answer(r.ok, r.message);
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
            case "GET /api/overview" -> Answer.of(views.overview());
            case "GET /api/units" -> Answer.of(views.units());
            case "GET /api/incident" -> Answer.of(views.incident(num(q.search("id"))));
            case "GET /api/venue" -> Answer.of(views.venue());
            case "GET /api/readings" -> Answer.of(views.readings(q.search("area")));
            case "GET /api/evacuation" -> Answer.of(views.evacuation(q.search("zone")));
            case "GET /health" -> {
                String body = health();
                yield new Answer(body.contains("\"status\":\"fail\"") ? 503 : 200, JSON, body, null);
            }
            case "GET /api/lost" -> Answer.of(views.lost());
            case "GET /api/layout" -> Answer.of(views.layout());
            case "GET /api/announcements" -> Answer.of(views.announcements());
            case "GET /api/handover" -> Answer.text(m.handoverReport());
            case "GET /api/summary" -> Answer.text(m.summary());
            case "GET /api/areas" -> Answer.of(views.areas());
            case "GET /api/incidents" -> Answer.of(views.incidents());
            case "GET /api/alerts" -> Answer.of(views.alerts());
            case "GET /api/route" -> Answer.of(views.route(q));
            case "GET /api/unit" -> {
                String battery = q.search("battery");
                if (battery != null && battery.matches("\\d{1,3}"))
                    m.battery(q.search("id"), Integer.parseInt(battery));
                yield Answer.of(views.unit(q.search("id")));
            }
            case "GET /api/status" -> Answer.of(views.status());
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

    /** @return what the assigned unit's device has done with an incident, in words */
    static String deviceText(Incident i) {
        if (!i.open()) return "closed";
        if (i.unitId == null) return "waiting in the " + i.priority + " queue";
        if (i.status == IncidentStatus.ON_SCENE) return "on scene";
        if (i.acknowledged != null) return "acknowledged";
        return i.reminders > 0 ? "not acknowledged - reminder sent" : "sent, not yet acknowledged";
    }

    static LinkedList<String> toList(String[] a) {
        LinkedList<String> l = new LinkedList<>();
        for (String x : a) l.addLast(x);
        return l;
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

    /** @return who did something: the officer, or the unit (scout devices send their unit ID) */
    private static String by(AVLTree<String, String> q) {
        String o = q.search("officer");
        return o != null && !o.isBlank() ? o : q.search("unit");
    }

    /** @return a JSON array of strings */
    static String list(crowdwatch.ds.LinkedList<String> l) {
        StringBuilder sb = new StringBuilder("[");
        for (String s : l) sb.append(sb.length() > 1 ? "," : "").append(str(s));
        return sb.append(']').toString();
    }

    /**
     * The standby's requests, all with the standby key: GET copy, GET changes (the long poll),
     * POST handover and POST stepdown. 404 if no standby key is set, 401 for a wrong key.
     */
    private void standbyEndpoint(HttpExchange ex, String endpoint, AVLTree<String, String> q) throws IOException {
        byte[] k = standbyKey;
        if (k == null || database == null || dataFolder == null) {
            send(ex, 404, JSON, err("no standby is set up on this server"));
            return;
        }
        String given = header(ex, Standby.HEADER);
        if (!sameKey(new String(k, StandardCharsets.UTF_8), given)) {
            send(ex, 401, JSON, err("missing or wrong standby key"));
            return;
        }
        String caller = ex.getRemoteAddress().getAddress().getHostAddress();
        switch (endpoint) {
            case "GET /api/standby/copy" -> standbyCopy(ex);
            case "GET /api/standby/changes" -> standbyChanges(ex, q, caller);
            case "POST /api/standby/handover" -> standbyHandover(ex);
            case "POST /api/standby/stepdown" -> standbyStepDown(ex, q, caller);
            default -> send(ex, 404, JSON, err("unknown standby request"));
        }
    }

    /** @return the address of the standby that called, from its port and https flag; null without a valid port */
    private static String peerAddress(AVLTree<String, String> q, String caller, long port) {
        return port > 0 && port < 65536
                ? ("1".equals(q.search("https")) ? "https://" : "http://") + host(caller) + ":" + port
                : null;
    }

    /**
     * The standby asks for the changes after the ones it has, and waits up to 30 s for one (long poll).
     * The answer carries the change counter, the term and role, and the journal entries it has not seen.
     */
    private void standbyChanges(HttpExchange ex, AVLTree<String, String> q, String caller) throws IOException {
        long since = parseLong(q.search("since"), -1),
                wait = Math.min(30_000, Math.max(0, parseLong(q.search("wait"), 0)));
        String peer = peerAddress(q, caller, parseLong(q.search("port"), 0));
        if (peer != null && !steppedDown) standbyPeer = peer;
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
        if (follows) appendEntries(sb, j.from(epoch, from, ENTRY_CHARS));
        send(ex, 200, JSON, sb.append('}').toString());
    }

    /** Adds journal entries (Base64) to a changes answer, or "gone" when they are no longer kept. */
    private static void appendEntries(StringBuilder sb, crowdwatch.ds.LinkedList<crowdwatch.db.Journal.Entry> es) {
        if (es == null) {
            sb.append(",\"gone\":true");
            return;
        }
        if (es.isEmpty()) return;
        sb.append(",\"next\":").append(es.getFirst().seq()).append(",\"entries\":[");
        int n = 0;
        for (crowdwatch.db.Journal.Entry e : es)
            sb.append(n++ > 0 ? ",\"" : "\"")
                    .append(java.util.Base64.getEncoder()
                            .encodeToString(e.text().getBytes(StandardCharsets.UTF_8)))
                    .append('"');
        sb.append(']');
    }

    /** Hands over to the connected standby: pauses changes and saves, so the standby has everything. */
    private void standbyHandover(HttpExchange ex) throws IOException {
        if (steppedDown) {
            send(ex, 409, JSON, err("this server already stepped down"));
            return;
        }
        if (standbyPeer == null) {
            send(ex, 409, JSON, err("no standby is connected to take over"));
            return;
        }
        handingOver = true;
        sync();
        try {
            database.save(m);
        } catch (Exception e) {
            handingOver = false;
            sync();
            send(ex, 503, JSON, err("save failed, not handing over: " + crowdwatch.db.Database.explain(e)));
            return;
        }
        changed();
        send(
                ex,
                200,
                JSON,
                "{\"ok\":true,\"message\":"
                        + str("changes paused; the standby at " + standbyPeer + " takes over with term " + (term + 1))
                        + "}");
    }

    /** A server with a higher term is in charge: this one steps down and remembers where that server is. */
    private void standbyStepDown(HttpExchange ex, AVLTree<String, String> q, String caller) throws IOException {
        long t = parseLong(q.search("term"), 0);
        if (t <= term) {
            send(ex, 409, JSON, err("this server's term is " + term));
            return;
        }
        String to = peerAddress(q, caller, parseLong(q.search("port"), 0));
        stepDown("the server at " + (to == null ? caller : to) + " is in charge with term " + t, to);
        send(ex, 200, JSON, "{\"ok\":true,\"message\":\"stepped down\"}");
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

    /** POST /api/automation: on=1 or on=0, with the officer's name (counts as a check-in). */
    private Result automation(AVLTree<String, String> q) {
        Result in = m.officerCheckIn(q.search("officer"));
        if (!in.ok) return in;
        boolean on = !"0".equals(q.search("on"));
        m.setAutomation(on);
        return Result.ok("Automatic dispatch switched " + (on ? "ON" : "OFF") + " by " + m.officer() + ".");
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
    void audit(Accounts.Who who, String endpoint, AVLTree<String, String> q, boolean ok, String result) {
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
    static String err(String msg) {
        return answer(false, msg);
    }

    /** @return the JSON answer to a command: {"ok":..., "message":...} */
    static String answer(boolean ok, String message) {
        return "{\"ok\":" + ok + ",\"message\":" + str(message) + "}";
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
            int stale = views.staleCount();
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
}
