package crowdwatch.net;

import crowdwatch.util.OwnAddress;
import crowdwatch.util.Json;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.Executors;
import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.Result;
import crowdwatch.ds.AVLTree;
import crowdwatch.ds.LinkedList;
import crowdwatch.model.*;
import crowdwatch.model.Enums.Source;
import crowdwatch.util.Log;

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
 * key are limited per address ({@link RateLimiter}), or per browser if a right key was used in it before
 * ({@link Passes}); too many get 429. A server with neither users nor a control key listens to its own computer
 * only, unless it was opened on purpose ({@link #openToAll}).
 */
public final class ApiServer {
    private final CrowdMonitor m;
    // null means no key is required
    private final String apiKey;
    // optional key for scout devices, null if none
    private final String scoutKey;
    private final RateLimiter limiter;
    private volatile Passes passes = new Passes(null);
    private final ReplyCache cache = new ReplyCache();
    // personal logins, device codes and the audit log; null = keys only (as in earlier versions)
    private volatile Accounts accounts;
    // the venue's database (reports, replay, data-protection search) and the data folder (photos, sites, venue edits)
    private volatile crowdwatch.db.Database database;
    private volatile java.nio.file.Path dataFolder;
    // the standby, the term and whether this server takes changes (main, paused, handing over, stepped down)
    private final StandbyLink link;
    // who is calling, what they may do, signing in and the audit log
    private final SignIn signIn;

    /** Milliseconds from a change to the save that sends it to the standby (property crowdwatch.standbySaveMillis, 0 to 5000; default 200). */
    public static final long STANDBY_SAVE_MILLIS = StandbyLink.SAVE_MILLIS;
    // true when this server runs a drill (training, nothing saved)
    private volatile boolean drill;
    private final ApiExtras extras;
    private final VisitorReports visitors;
    private final ApiViews views;
    private final AccountsApi accountsApi;
    final Health health;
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
     * Content-Security-Policy of every reply: scripts only from this server's own files, and in a page itself only the one
     * that watches over its loading ({@link WatchedPage}), known by its hash (no other inline script or event handler, nothing
     * from other sites), so text that slips into a page cannot run and read the session token; data only from this server; no
     * framing.
     */
    public static final String CSP =
            "default-src 'self'; script-src 'self' " + WatchedPage.SOURCE + "; style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; connect-src 'self'; "
                    + "object-src 'none'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'";
    /** Header the consoles send with "1" on their own background refresh, which does not keep a session open. */
    public static final String BACKGROUND = "X-Background";
    private static final int WRONG_KEY_COST = 10;
    // pages that hold no data and may be loaded without a key
    private static final String[] PUBLIC = {
        "GET /",
        "GET /favicon.ico",
        "GET /favicon.svg",
        "GET /console",
        "GET /console.css",
        "GET /console.js",
        "GET /i18n.js",
        "GET /i18n-server.js",
        "GET /net.js",
        "GET /classic.js",
        "GET /scout.js",
        "GET /scout-offline.js",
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
    // all that a console may still ask after it was signed out because nobody touched it
    static final String WATCH = "GET /api/watch";
    // an officer decides that this server takes changes although it can reach neither the witness nor the standby
    private static final String GO_ON = "POST /api/goon";
    // changes still allowed while this server is paused or stepped down
    private static final String[] WHILE_PAUSED = {
        "POST /api/login", "POST /api/logout", "POST /classic/login", "POST /classic/logout", GO_ON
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
        "GET /api/unit"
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
        HttpDefaults.apply(); // before the first HTTP server of the process is created
    }

    // true if s is one of the values
    static boolean in(String s, String[] values) {
        for (String v : values) if (v.equals(s)) return true;
        return false;
    }
    /** Largest request body accepted (64 KB). Bigger requests get 413, so a client cannot exhaust memory. */
    static final int MAX_BODY = 64 * 1024;
    // null while stopped; volatile because running() reads it without the lock start() and stop() hold
    private volatile HttpServer server;
    // the threads that answer its requests
    private java.util.concurrent.ExecutorService workers;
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
        this.link = new StandbyLink(monitor, this);
        this.signIn = new SignIn(monitor, this, this.apiKey, this.scoutKey);
        this.extras = new ApiExtras(monitor, this);
        this.visitors = new VisitorReports(monitor);
        this.views = new ApiViews(monitor, this);
        this.accountsApi = new AccountsApi(monitor, this);
        this.health = new Health(monitor, this, link);
    }

    /** Gives the server the venue's database, for reports, replay and data-protection requests. */
    public void setDatabase(crowdwatch.db.Database db) {
        database = db;
        if (db != null)
            try {
                passes = new Passes(db.passKey());
            } catch (RuntimeException e) {
                // without the data key the passes of this run are good until it ends; saving says what is wrong with the key
                Log.warn("browser passes are not kept after a restart: " + e.getMessage());
            }
        follow();
    }

    crowdwatch.db.Database database() {
        return database;
    }

    /** Tells the control room something about this server itself. */
    void tellControlRoom(String what) {
        m.systemAlert(what);
    }

    // saves for whoever waits for it; null if nothing does (some tests, and a server without a database)
    private volatile crowdwatch.db.Autosave saver;

    /** From now on a change is answered only when this has saved it (see {@link #keep}). */
    public void setSaver(crowdwatch.db.Autosave saver) {
        this.saver = saver;
    }

    /** Saves what is not saved yet, for the standby. @return true if everything is in the database */
    boolean store(crowdwatch.db.Database db) throws java.sql.SQLException {
        crowdwatch.db.Autosave s = saver;
        if (s != null) return s.upToDate() || s.saved(30_000);
        db.save(m);
        return true;
    }

    /** The longest time an answer waits for the database, and after that for the standby, in milliseconds. */
    static final long SAVE_WAIT = 1500, STANDBY_WAIT = 1000;

    /**
     * Whoever reads "OK" can rely on it, also if this server is cut off the next moment: a change is answered when it is in
     * the database, and when the standby that follows this server has it as well. If that fails or takes too long the
     * answer goes out all the same, because the change is in force and people act on it; the control room is told that
     * nothing is saved. Counts from sensors do not wait: many come every second, and the next one replaces them.
     */
    private void keep(Call c) {
        crowdwatch.db.Autosave s = saver;
        if (s == null || c.control && (c.endpoint.equals("POST /api/occupancy") || c.endpoint.equals("POST /api/move"))) return;
        if (s.saved(SAVE_WAIT)) link.awaitStandby(STANDBY_WAIT);
    }

    /** Sets the data folder (crowdwatch-data): photos, the head office's sites.txt, saved venue edits. */
    public void setDataFolder(java.nio.file.Path folder) {
        dataFolder = folder;
    }

    java.nio.file.Path dataFolder() {
        return dataFolder;
    }

    /** @return where the photos sent from this venue's phones are kept, or null without a data folder */
    java.nio.file.Path photoFolder() {
        java.nio.file.Path base = dataFolder;
        String code = m.venue() == null ? "venue" : crowdwatch.db.Database.safeName(m.venue().code);
        return base == null ? null : base.resolve("photos").resolve(code);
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
        link.set(key, accountsFile, term);
        follow();
    }

    // once the server runs with a standby key and a database: keep a journal and save soon after each change
    private synchronized void follow() {
        if (server != null) link.follow(database);
    }

    // a change the standby must hear about (signed-in users' changes go through here)
    void changedIfFollowed() {
        if (link.on()) link.changed();
    }

    StandbyLink link() {
        return link;
    }

    /** @return the term this server is in charge with */
    public long term() {
        return link.term();
    }

    /** @return true while changes are refused (paused, handing over or stepped down) */
    public boolean paused() {
        return link.paused();
    }

    /** @return true after a handover was asked for */
    public boolean handingOver() {
        return link.handingOver();
    }

    /** @return true after this server stepped down */
    public boolean steppedDown() {
        return link.steppedDown();
    }

    /** @return which keys this server was started with ({@link Standby#keysMark}) */
    String keysMark(String standbyKey) {
        return Standby.keysMark(standbyKey, apiKey, scoutKey, openToAll);
    }

    boolean hasUsers() {
        Accounts a = accounts;
        return a != null && a.hasUsers();
    }

    /** @return the address of the standby or of the server this one stepped down to, or null */
    public String standbyPeer() {
        return link.peer();
    }

    /** Refuses changes until {@link #resume}; signing in and reading go on. */
    public void pause(String why) {
        link.pause(why);
    }

    /** Takes changes again after {@link #pause}. */
    public void resume() {
        link.resume();
    }

    /** Refuses changes for good: another server is in charge. */
    public void stepDown(String why, String to) {
        link.stepDown(why, to);
    }

    // "main", "changes paused", "handing over" or "stepped down"
    private String role() {
        return link.role();
    }

    /** @return the port it listens on, or 0 while stopped */
    public synchronized int port() {
        return server == null ? 0 : server.getAddress().getPort();
    }

    /** @return why this server takes no changes, for the consoles, or null while it does */
    String pausedWhy() {
        return link.paused() ? link.why() + (link.peer() != null && link.steppedDown() ? "; use " + link.peer() : "") : null;
    }

    /** @return true if an officer may decide to go on */
    boolean mayGoOn() {
        return link.paused() && !link.steppedDown() && !link.handingOver();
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

    // true if the server may be open to the whole network without any users or key
    private volatile boolean openToAll;

    /**
     * Lets anybody on the network use a server that has neither users nor a control key. Without this such a server
     * listens to its own computer only. For a demonstration, never for a real venue.
     */
    public void openToAll() {
        openToAll = true;
    }

    /** @return true if nobody has to sign in or give a key, so the server listens to its own computer only */
    public boolean onlyThisComputer() {
        Accounts a = accounts;
        return apiKey == null && !openToAll && (a == null || !a.hasUsers());
    }

    private InetSocketAddress where(int port) {
        return onlyThisComputer()
                ? new InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), port)
                : new InetSocketAddress(port);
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
                    com.sun.net.httpserver.HttpsServer.create(where(port), BACKLOG);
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
            server = HttpServer.create(where(port), BACKLOG);
        }
        secure = tls != null;
        workers = Executors.newFixedThreadPool(THREADS, r -> {
            Thread t = new Thread(r, "api");
            t.setDaemon(true);
            return t;
        });
        server.setExecutor(workers);
        server.createContext("/", this::handle);
        server.start();
        follow();
        return server.getAddress().getPort();
    }

    /** Stops the server at once. */
    public synchronized void stop() {
        if (server != null) server.stop(0);
        server = null;
        if (workers != null) workers.shutdown(); // the JDK's server does not end threads it was given
        workers = null;
        link.stopSaving();
    }

    /** @return true while the server is listening */
    public boolean running() {
        return server != null;
    }

    static final String JSON = "application/json";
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
        boolean open; // there are neither users nor a control key
        Accounts.Who who;
        String pass; // the number of the browser's pass, or null (see Passes)
        String once; // the change this one makes, if it may be sent again (Repeats); null when it is answered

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

        /** @return the caller's address: the limits on guessing and flooding count for it */
        String address() {
            String direct = ex.getRemoteAddress().getAddress().getHostAddress();
            return behindProxy(direct, ex.getRequestHeaders().get("X-Forwarded-For"));
        }

        /** @return whose requests this one is counted with: a browser with a pass counts for itself, not for its address */
        String countedWith() {
            return pass != null ? pass : address();
        }
    }

    /** The addresses of the venue's own reverse proxies (property crowdwatch.proxy or CROWDWATCH_PROXY, with commas). */
    private static final String PROXIES =
            "," + setting("crowdwatch.proxy", "CROWDWATCH_PROXY").replaceAll("\\s", "") + ",";

    private static String setting(String property, String variable) {
        String v = System.getProperty(property, System.getenv(variable));
        return v == null ? "" : v;
    }

    /**
     * Behind a reverse proxy every request comes from the proxy's address. Only if that address was named in the
     * settings is the address it reports believed (the last one, which the proxy added itself): anybody can send the
     * header.
     */
    static String behindProxy(String direct, java.util.List<String> forwarded) {
        return behindProxy(direct, forwarded, PROXIES);
    }

    static String behindProxy(String direct, java.util.List<String> forwarded, String proxies) {
        if (forwarded == null || forwarded.isEmpty() || !proxies.contains("," + direct + ",")) return direct;
        String all = forwarded.get(forwarded.size() - 1), last = all.substring(all.lastIndexOf(',') + 1).trim();
        return last.matches("[0-9a-fA-F.:]{3,45}") ? last : direct;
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
        Call c = null;
        try {
            ex.getResponseHeaders().set("X-Frame-Options", "DENY");
            ex.getResponseHeaders().set("Content-Security-Policy", CSP);
            c = readRequest(ex);
            if (c == null || refusedBeforeSignIn(c)) return;
            c.who = c.control ? SignIn.SYSTEM : signIn.identify(c.acc, ex, c.given);
            // a wrong key counts like ten requests, so nobody can try many
            if (c.who == null && c.given != null && !c.given.isBlank()) limiter.charge(c.countedWith(), WRONG_KEY_COST);
            if (c.who != null && !c.control && c.pass == null)
                ex.getResponseHeaders()
                        .add("Set-Cookie", Passes.COOKIE + "=" + passes.issue() + "; Path=/; Max-Age=" + Passes.DAYS * 86400
                                + "; HttpOnly; SameSite=Strict"
                                + (ex instanceof com.sun.net.httpserver.HttpsExchange ? "; Secure" : ""));
            extras.requests.incrementAndGet();
            if (refusedAccess(c) || sentBefore(c) || servedOutsideMonitor(c)) return;
            answerFromMonitor(c);
        } catch (IllegalArgumentException | java.time.DateTimeException e) { // a mistake in the request
            send(ex, 400, JSON, err(String.valueOf(e.getMessage())));
        } catch (RuntimeException | Error e) { // a mistake in the program
            fault(ex, e, "something went wrong in the server");
        } catch (IOException e) {
            // whoever asked has gone, or never sent it all
            if (c == null || ex.getResponseCode() != -1) throw e;
            fault(ex, e, "NOT DONE: the server could not store it" + (noRoom() ? ", its disk is full" : ""));
        } finally {
            if (ex.getRequestMethod().equals("POST")) cache.clear(); // also after a fault: part of it may be done
            if (c != null && c.once != null) repeats.end(c.once, null); // not answered: the next one tries again
        }
    }

    /** @return true if the disk with this server's data is full */
    boolean noRoom() {
        return dataFolder != null && crowdwatch.util.SafeFile.noRoom(dataFolder);
    }

    // counts it, writes it down and says so: a request that gets no answer looks like a cable that was pulled
    private void fault(HttpExchange ex, Throwable e, String what) throws IOException {
        long n;
        synchronized (faultTimes) {
            n = ++faults;
            faultTimes.add(System.nanoTime());
        }
        Log.error("request " + ex.getRequestMethod() + " " + ex.getRequestURI().getPath() + " failed (fault " + n + ")", e);
        send(
                ex,
                500,
                JSON,
                err(what + " (fault " + n + ", written to its log). The others are not "
                        + "affected; check whether your change was made before you repeat it"));
    }

    private final Repeats repeats = new Repeats();

    /** A change that was made before and only its answer was lost: the same answer again. */
    private boolean sentBefore(Call c) throws IOException {
        String once = c.q.search("once");
        c.q.delete("once");
        if (!c.post() || once == null || !once.matches("[0-9A-Za-z-]{8,64}")) return false;
        String id = (c.who == null ? c.address() : c.who.name) + " " + c.endpoint + " " + once;
        Repeats.Reply before = repeats.begin(id);
        if (before == null) {
            c.once = id;
            if (!m.saved().wasMade(Repeats.mark(id))) return false;
            byte[] b = answer(true, MADE_BEFORE).getBytes(StandardCharsets.UTF_8);
            answered(c, 200, JSON, b);
            before = new Repeats.Reply(200, JSON, b);
        }
        sendBytes(c.ex, before.code(), before.type(), before.body());
        return true;
    }

    // to a change that was saved just before the server was cut off, when it is sent again because its answer never came
    static final String MADE_BEFORE = "Done already: it had arrived before the server was started again or another one took over.";

    // a change was made: if only its answer gets lost, it is not made again, also not after a restart
    private void made(Call c) {
        if (c.once != null) m.saved().made(Repeats.mark(c.once));
    }

    // notes the answer to a change before it is sent: it may get lost on the way
    private void answered(Call c, int code, String type, byte[] body) {
        if (c.once != null) repeats.end(c.once, new Repeats.Reply(code, type, body));
        c.once = null;
    }

    // faults of the program while answering requests, and when the last hundred were (for the health check)
    private long faults;
    private final crowdwatch.ds.CircularBuffer<Long> faultTimes = new crowdwatch.ds.CircularBuffer<>(100);

    /** @return faults in the last hour (at most 100) */
    int recentFaults() {
        int n = 0;
        synchronized (faultTimes) {
            for (int k = 0; k < faultTimes.size(); k++)
                if (System.nanoTime() - faultTimes.get(k) < 3_600_000_000_000L) n++;
        }
        return n;
    }

    /** @return areas with stale or suspect sensor data (called under the monitor's lock) */
    int staleCount() {
        return views.staleCount();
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
        c.open = apiKey == null && (c.acc == null || !c.acc.hasUsers());
        c.control = c.open || (apiKey != null && sameKey(apiKey, c.given));
        c.pass = passes.number(SignIn.cookie(ex, Passes.COOKIE));
        return c;
    }

    /** Rate limit, the standby's own endpoints, and changes while this server is paused. */
    private boolean refusedBeforeSignIn(Call c) throws IOException {
        if (!c.control && limiter.tooMany(c.countedWith())) {
            send(c.ex, 429, JSON, err("too many requests, slow down"));
            return true;
        }
        // the browser says so when a page of another website sends a form here, with whatever rights this browser has
        String from = header(c.ex, "Sec-Fetch-Site");
        if (c.post() && from != null && !from.equals("same-origin") && !from.equals("none")) {
            send(c.ex, 403, JSON, err("this was sent by a page of another website"));
            return true;
        }
        // a website can give its own name the address of this computer; a server that asks nobody to sign in would then
        // answer it
        if (c.open && !ownName(header(c.ex, "Host"))) {
            send(c.ex, 403, JSON, err("open this server as localhost, by its address or by this computer's name"));
            return true;
        }
        if (c.path.startsWith("/api/standby/")) {
            link.endpoint(c.ex, c.endpoint, c.q);
            return true;
        }
        if (c.post() && refusedWhilePaused(c)) {
            answerPaused(c);
            return true;
        }
        return false;
    }

    private boolean refusedWhilePaused(Call c) {
        return paused() && !in(c.endpoint, WHILE_PAUSED);
    }

    private void answerPaused(Call c) throws IOException {
        String to = link.peer();
        send(
                c.ex,
                503,
                JSON,
                err("this server is not taking changes (" + link.why() + ")"
                        + (link.steppedDown() && to != null ? "; use " + to : "")));
    }

    // null (no browser), an address, localhost, or the name of this computer
    static boolean ownName(String host) {
        if (host == null || host.isBlank()) return true;
        String h = host.trim().toLowerCase(java.util.Locale.ROOT).replaceFirst(":\\d+$", "");
        if (h.equals("localhost") || h.matches("[0-9.]+") || h.matches("\\[[0-9a-f:.%a-z]+]")) return true;
        String own = THIS_COMPUTER;
        return own != null && (h.equals(own) || h.startsWith(own + ".") || own.startsWith(h + "."));
    }

    private static final String THIS_COMPUTER = computerName();

    private static String computerName() {
        try {
            return java.net.InetAddress.getLocalHost().getHostName().toLowerCase(java.util.Locale.ROOT);
        } catch (IOException e) {
            return null;
        }
    }

    /** The metrics key, signing in, and whether this person may call this endpoint at all. */
    private boolean refusedAccess(Call c) throws IOException {
        if (c.endpoint.equals("GET /metrics") && !mayMonitor(c)) {
            send(c.ex, 401, JSON, err("metrics need the control key or the metrics key (bearer)"));
            return true;
        }
        if (c.endpoint.equals("GET /health")) {
            Health.Report r = health.check(mayMonitor(c) || (c.who != null && c.who.role != null));
            send(c.ex, r.fail() ? 503 : 200, JSON, r.json());
            return true;
        }
        if (c.endpoint.equals("POST /api/login")) {
            signIn.login(c.ex, c.acc, c.q, c.address());
            return true;
        }
        if (c.endpoint.equals("GET /api/me")) {
            send(c.ex, 200, JSON, signIn.me(c.who, c.acc));
            return true;
        }
        if (in(c.endpoint, PUBLIC)) return false;
        if (c.endpoint.equals(WATCH) && mayWatch(c)) {
            String watch;
            try (var lockHeld = m.read()) {
                watch = views.watch();
            }
            send(c.ex, 200, JSON, watch);
            return true;
        }
        if (c.who == null) {
            send(
                    c.ex,
                    401,
                    JSON,
                    err(c.acc != null && c.acc.hasUsers() ? "please sign in" : "missing or wrong API key"));
            return true;
        }
        String refused = signIn.permit(c.who, c.endpoint, c.q);
        if (refused == null) return false;
        if (c.post()) audit(c.who, c.endpoint, c.q, false, refused);
        send(c.ex, 403, JSON, err(refused));
        return true;
    }

    // whoever is signed in, and a console that was signed out because nobody touched it
    private boolean mayWatch(Call c) {
        if (c.who != null) return c.who.role != null;
        return c.acc != null
                && (c.acc.watcher(SignIn.bearer(c.ex), m.now()) != null
                        || c.acc.watcher(SignIn.cookie(c.ex, SignIn.COOKIE), m.now()) != null);
    }

    // the control key, or the key for monitoring tools
    private static boolean mayMonitor(Call c) {
        String mk = System.getProperty("crowdwatch.metricsKey", System.getenv("CROWDWATCH_METRICS_KEY"));
        return c.control || (mk != null && !mk.isBlank() && sameKey(mk, SignIn.bearer(c.ex)));
    }

    /** Everything answered without the monitor's lock: sign-out, the extras, accounts, the map, pages, the cache. */
    private boolean servedOutsideMonitor(Call c) throws IOException {
        HttpExchange ex = c.ex;
        String endpoint = c.endpoint;
        if (endpoint.equals("POST /api/logout")) {
            if (c.acc != null) c.acc.logout(SignIn.bearer(ex));
            send(ex, 200, JSON, "{\"ok\":true,\"message\":\"signed out\"}");
            return true;
        }
        if (endpoint.equals("POST /classic/login") || endpoint.equals("POST /classic/logout")) {
            signIn.classicSign(ex, c.acc, endpoint, c.q, c.address());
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
                    Dashboard.loginPage(
                            c.who == null ? c.q.search("msg") : SignIn.SET_UP_FIRST + " (in the web console)",
                            plain(ex)));
            return true;
        }
        if (endpoint.equals(GO_ON)) {
            goOn(c);
            return true;
        }
        if (endpoint.equals("POST /api/public/report")) {
            ApiExtras.Reply rp;
            try (var lockHeld = m.write()) {
                rp = visitors.report(c.q, SignIn.cookie(ex, VisitorReports.COOKIE), c.address());
                if (rp.code < 300) made(c);
            }
            cache.clear();
            audit(
                    new Accounts.Who("visitor " + c.address(), null, null),
                    endpoint,
                    c.q,
                    rp.code < 300,
                    "visitor report");
            if (rp.code < 300) keep(c);
            answered(c, rp.code, rp.type, rp.body);
            sendBytes(ex, rp.code, rp.type, rp.body);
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
            String[] reply = accountsApi.handle(c.acc, c.who, endpoint, c.q, c.address());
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
        return servedPage(c);
    }

    // whether what is typed would travel through a network for everybody in it to read
    private static boolean plain(HttpExchange ex) {
        String set = OwnAddress.set();
        return !(ex instanceof com.sun.net.httpserver.HttpsExchange)
                && !OwnAddress.onlyHere(header(ex, "Host"))
                && (set == null || set.startsWith("http://"));
    }

    private static String cacheKey(Call c) {
        return c.endpoint + "?" + c.ex.getRequestURI().getRawQuery();
    }

    /** An officer decides to go on without the witness and the standby ({@link StandbyLink#goOnAnyway}). */
    private void goOn(Call c) throws IOException {
        String by = c.q.search("officer") == null ? c.who.name : c.q.search("officer"), no = link.goOnAnyway();
        String done = "This server takes changes again. Make sure that the other server is not in charge as well";
        if (no == null)
            m.systemAlert(by + " decided to go on although neither the witness nor the standby can be reached. If the other "
                    + "server is in charge too, there are two versions of the venue: switch one of them off");
        audit(c.who, c.endpoint, c.q, no == null, no == null ? done : no);
        send(c.ex, no == null ? 200 : 422, JSON, answer(no == null, no == null ? done : no));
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
        if (c.post()) cache.clear();
        if (c.post() && rp.code < 300) made(c);
        // a search for personal data is on record as well as a change
        if ((c.post() && !endpoint.equals("POST /api/password/reset")) || endpoint.startsWith("GET /api/privacy"))
            audit(c.who, endpoint, c.q, rp.code < 300, rp.message);
        if (endpoint.equals("GET /help") && SignIn.cookie(ex, VisitorReports.COOKIE) == null)
            ex.getResponseHeaders()
                    .add(
                            "Set-Cookie",
                            VisitorReports.COOKIE + "=" + visitors.newPhone()
                                    + "; Path=/; Max-Age=86400; HttpOnly; SameSite=Strict"
                                    + (ex instanceof com.sun.net.httpserver.HttpsExchange ? "; Secure" : ""));
        if (rp.file != null)
            ex.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"" + rp.file + "\"");
        if (endpoint.equals("GET /api/photo")) ex.getResponseHeaders().set("Cache-Control", "private, max-age=600");
        if (c.post() && rp.code < 300) keep(c);
        answered(c, rp.code, rp.type, rp.body);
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
            case "GET /", "GET /console" -> send(c.ex, 200, HTML, WatchedPage.of(resource("console.html")));
            case "GET /favicon.ico", "GET /favicon.svg" -> send(c.ex, 200, "image/svg+xml", resource("favicon.svg"));
            case "GET /console.css" -> send(c.ex, 200, "text/css; charset=utf-8", resource("console.css"));
            case "GET /console.js" -> send(c.ex, 200, SCRIPT, resource("console.js"));
            case "GET /i18n.js", "GET /i18n-server.js", "GET /net.js", "GET /classic.js", "GET /scout.js", "GET /scout-offline.js", "GET /help.js" ->
                send(c.ex, 200, SCRIPT, resource(c.path.substring(1)));
            case "GET /scout" ->
                send(c.ex, 200, HTML, WatchedPage.of(ScoutPage.page(apiKey != null || (accounts != null && accounts.hasUsers()))));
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
        long begun = cache.generation();
        turns.acquireUninterruptibly();
        try (var lockHeld = reading ? m.read() : m.write()) {
            // asked again now that it is this change's turn: it may have waited while the time ran out
            a = c.post() && refusedWhilePaused(c) ? null : callMonitor(c);
            if (a != null && a.result != null && a.result.ok) made(c); // in the same save as the change
        } finally {
            turns.release();
        }
        if (a == null) {
            answerPaused(c);
            return;
        }
        if (c.post()) cache.clear(); // after the change and before its answer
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
        if (r == null && code == 200 && in(c.endpoint, CACHED)) cache.put(cacheKey(c), type, body, begun);
        if (r != null) audit(c.who, c.endpoint, c.q, r.ok, r.message);
        if (r != null && r.ok) keep(c);
        if (r != null && code != 303) answered(c, code, type, body.getBytes(StandardCharsets.UTF_8));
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
                        WatchedPage.of(Dashboard.page(
                                m,
                                apiKey != null && (c.who == null || c.who == SignIn.SYSTEM),
                                c.who != null && c.who != SignIn.SYSTEM)),
                        null);
            case "GET /api/overview" -> Answer.of(views.overview());
            case "GET /api/units" -> Answer.of(views.units());
            case "GET /api/incident" -> Answer.of(views.incident(num(q.search("id"))));
            case "GET /api/venue" -> Answer.of(views.venue());
            case "GET /api/readings" -> Answer.of(views.readings(q.search("area")));
            case "GET /api/evacuation" -> Answer.of(views.evacuation(q.search("zone")));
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
            case "POST /api/stopped" -> {
                int id = num(q.search("id"));
                Incident i = m.findIncident(id);
                yield m.ifStill(
                        q.search("seen"),
                        () -> i == null ? null : m.stopped(i),
                        () -> m.decideStopped(id, "go".equals(q.search("decision"))));
            }
            case "POST /api/escalate" -> m.escalate(num(q.search("id")));
            case "POST /api/found" -> m.found(num(q.search("id")), q.search("area"), by(q));
            case "POST /api/foundperson" ->
                m.foundPerson(q.search("area"), q.search("details"), q.search("contact"), by(q));
            case "POST /api/move" -> m.movePeople(q.search("from"), q.search("to"), num(q.search("count")), source(q));
            case "POST /api/countcheck/reset" -> m.resetCountCheck(q.search("officer"));
            case "POST /api/alarm" -> m.alarm(q.search("area"), q.search("text"));
            case "POST /api/blocked" ->
                m.block(q.search("area"), q.search("to"), q.search("why"), "1".equals(q.search("danger")), by(q));
            case "POST /api/blocked/end" -> m.ifStill(
                    q.search("seen"), m::dangerState, () -> m.unblock(q.search("area"), q.search("to"), by(q)));
            case "POST /api/proposal" -> m.ifStill(
                    q.search("seen"),
                    m::dangerState,
                    () -> m.decideProposal("start".equals(q.search("decision")), q.search("officer"), q.search("zone")));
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
            case "POST /api/onscene" -> m.confirmOnScene(num(q.search("id")), "1".equals(q.search("inside")));
            case "POST /api/ack" -> m.acknowledge(q.search("unit"), q.search("read"));
            case "POST /api/sos" -> "1".equals(q.search("radio"))
                    ? m.sosByRadio(q.search("area"), q.search("unit"), q.search("text"))
                    : m.sos(q.search("area"), q.search("unit"), q.search("text"));
            case "POST /api/sos/caller" -> m.sosCaller(num(q.search("id")), q.search("unit"));
            case "POST /api/checkin" -> m.officerCheckIn(q.search("officer"));
            case "POST /api/review" ->
                m.review(
                        num(q.search("id")),
                        q.search("officer"),
                        !"false".equals(q.search("decision")),
                        q.search("note"));
            case "POST /api/evacuate" -> m.evacuate(q.search("zone"), q.search("officer"), q.search("danger"));
            case "POST /api/evacuate/end" -> m.ifStill(
                    q.search("seen"), m::dangerState, () -> m.endEvacuation(q.search("officer"), q.search("zone")));
            case "POST /api/broadcast" -> m.broadcast(q.search("text"), q.search("officer"));
            case "POST /api/automation" -> automation(q);
            default -> null;
        };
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
        return Json.list(l);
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
        if (s == null) return Source.SENSOR;
        try {
            return Source.valueOf(s.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "unknown source " + s.trim() + " (one of " + java.util.Arrays.toString(Source.values()) + ")", e);
        }
    }

    /**
     * Parses a number parameter. A leading letter is dropped so "I1001" works as an incident ID.
     *
     * @throws IllegalArgumentException if the parameter is missing or not a number (reply 400)
     */
    static int num(String s) {
        if (s == null) throw new IllegalArgumentException("missing number");
        try {
            return Integer.parseInt(s.trim().replaceAll("^[A-Za-z]", ""));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("not a number: " + s.trim(), e);
        }
    }

    /** Switches on personal logins, device codes and the audit log (null switches them off). */
    public void setAccounts(Accounts a) {
        accounts = a;
    }

    /** @return the accounts in use, or null */
    public Accounts accounts() {
        return accounts;
    }

    /** Writes one change to the audit log: who, which endpoint, its parameters, the result. */
    void audit(Accounts.Who who, String endpoint, AVLTree<String, String> q, boolean ok, String result) {
        signIn.audit(who, endpoint, q, ok, result);
    }

    /** @return the first value of a request header, or null */
    static String header(HttpExchange ex, String name) {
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

    /** @return the string as a JSON string (see {@link Json#str}) */
    static String str(String s) {
        return Json.str(s);
    }

    /** @return a JSON error object */
    static String err(String msg) {
        return answer(false, msg);
    }

    /** @return the JSON answer to a command: {"ok":..., "message":...} */
    static String answer(boolean ok, String message) {
        return new Json().object().put("ok", ok).put("message", message).end().toString();
    }

    /**
     * Before an answer is sent: Java closes the connection of a thread that was interrupted, and whoever asked never gets an
     * answer. Derby does that to whoever reads in it when it closes itself after an error (see {@link AuditTrail}). Nobody
     * else interrupts these threads.
     */
    static void answerAllTheSame() {
        Thread.interrupted();
    }

    /**
     * Sends the response. A 303 redirect has no body. CORS is open so other web pages can call the API.
     */
    private static void sendBytes(HttpExchange ex, int code, String type, byte[] b) throws IOException {
        answerAllTheSame();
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

    static void send(HttpExchange ex, int code, String type, String body) throws IOException {
        answerAllTheSame();
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        if (ex instanceof com.sun.net.httpserver.HttpsExchange)
            ex.getResponseHeaders().set("Strict-Transport-Security", "max-age=31536000");
        ex.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        ex.getResponseHeaders().set("Content-Type", type);
        ex.sendResponseHeaders(code, code == 303 ? -1 : b.length);
        if (code != 303)
            try (OutputStream o = ex.getResponseBody()) {
                o.write(b);
            }
        ex.close();
    }

}
