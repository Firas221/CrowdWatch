package crowdwatch.net;

import com.sun.net.httpserver.HttpExchange;
import crowdwatch.core.CrowdMonitor;
import crowdwatch.ds.AVLTree;
import crowdwatch.model.Incident;
import crowdwatch.util.Json;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Who is calling and what they may do: a signed-in user (session token or the plain dashboard's cookie), a scout
 * device code or the scout key; the rights of each role per endpoint; signing in and out; "who am I"; and the
 * audit log of changes. {@link ApiServer} asks here before it serves a request.
 */
final class SignIn {
    private final CrowdMonitor m;
    private final ApiServer server;
    private final String apiKey, scoutKey;

    SignIn(CrowdMonitor m, ApiServer server, String apiKey, String scoutKey) {
        this.m = m;
        this.server = server;
        this.apiKey = apiKey;
        this.scoutKey = scoutKey;
    }

    // the caller when the control key is used (or the server is open): full rights
    static final Accounts.Who SYSTEM = accountsWho("control key", Accounts.Role.ADMIN, null);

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

    // all a user may do before setting up the two-step sign-in their role requires
    private static final String[] SET_UP = {"POST /api/twostep/start", "POST /api/twostep/confirm", "POST /api/password"
    };

    static final String SET_UP_FIRST =
            "set up two-step sign-in first: your role needs a code from an authenticator app";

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

    // parameters the audit log keeps as they are: numbers, choices, and names of places, units and accounts. Of any
    // other only the length is written, so what people type (names, phone numbers, passwords) is never in the log
    private static final String[] AUDITED = {
        "id", "ids", "unit", "area", "from", "to", "count", "delta", "source", "category", "language", "incident", "temp",
        "humidity", "battery", "on", "decision", "zone", "name", "role", "active", "twostep", "directory", "kind", "user",
        "officer", "format"
    };
    // parameters it does not even mention
    private static final String[] SECRET = {"password", "current", "code", "key", "token", "back"};
    // parameters with text about a person; the answer to such a request may repeat it
    private static final String[] PERSONAL = {"details", "contact", "text"};

    // name of the session cookie of the plain dashboard
    static final String COOKIE = "cw_session";

    private static Accounts.Who accountsWho(String name, Accounts.Role role, String unit) {
        // Who has a package-private constructor; this keeps SYSTEM a constant
        return new Accounts.Who(name, role, unit);
    }

    /** @return the token of an {@code Authorization: Bearer} header, or null */
    static String bearer(HttpExchange ex) {
        String a = ApiServer.header(ex, "Authorization");
        return a != null && a.regionMatches(true, 0, "Bearer ", 0, 7)
                ? a.substring(7).trim()
                : null;
    }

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
    void classicSign(HttpExchange ex, Accounts acc, String endpoint, AVLTree<String, String> q) throws IOException {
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
        ApiServer.send(ex, 303, "text/plain", "");
    }

    /** @return who is calling: a signed-in user, a scout device code, the scout key, or null */
    Accounts.Who identify(Accounts acc, HttpExchange ex, String given) {
        if (acc != null) {
            boolean active = !"1".equals(ex.getRequestHeaders().getFirst(ApiServer.BACKGROUND));
            Accounts.Who w = acc.session(bearer(ex), m.now(), active);
            if (w != null) return w;
            w = acc.session(cookie(ex, COOKIE), m.now(), active); // the plain dashboard signs in with a cookie
            if (w != null) return w;
            w = acc.device(given);
            if (w != null) return w;
        }
        if (scoutKey != null && ApiServer.sameKey(scoutKey, given)) return new Accounts.Who("scout key", null, null);
        return null;
    }

    /**
     * Checks the caller's rights for an endpoint. For a signed-in user the officer name is
     * always the user's own (a typed name is ignored), so nobody can act in someone else's
     * name. A device code may act only for its own unit.
     *
     * @return null if allowed, otherwise the reason for 403
     */
    String permit(Accounts.Who who, String endpoint, AVLTree<String, String> q) {
        if (who.role == null) { // scout key or device code
            if (!ApiServer.in(endpoint, SCOUT)) return "a scout device cannot use " + endpoint;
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
                        i = m.findIncident(ApiServer.num(q.search("id")));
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
        if (who.setUpOnly && !ApiServer.in(endpoint, SET_UP)) return SET_UP_FIRST;
        if (who != SYSTEM) q.insert("officer", who.name);
        Accounts.Role need;
        if (ApiServer.in(endpoint, ADMIN_ONLY)) need = Accounts.Role.ADMIN;
        else if (ApiServer.in(endpoint, OFFICER_GETS)) need = Accounts.Role.OFFICER;
        else if (endpoint.startsWith("GET ")) need = Accounts.Role.OPERATOR;
        else if (ApiServer.in(endpoint, OPERATOR_POSTS)) need = Accounts.Role.OPERATOR;
        else need = Accounts.Role.OFFICER;
        return who.atLeast(need) ? null : "your role " + who.role + " cannot use " + endpoint + " (needs " + need + ")";
    }

    /** Writes one change to the audit log: who, which endpoint, its parameters, the result. */
    void audit(Accounts.Who who, String endpoint, AVLTree<String, String> q, boolean ok, String result) {
        Accounts acc = server.accounts();
        if (ok) server.changedIfFollowed();
        if (acc == null) return;
        StringBuilder sb = new StringBuilder();
        for (String k : q.keysInOrder()) {
            if (ApiServer.in(k, SECRET)) continue;
            String v = q.search(k);
            if (ApiServer.in(k, PERSONAL)) result = m.hidePersonal(result);
            sb.append(clip(k, 20)).append('=');
            if (ApiServer.in(k, AUDITED)) sb.append(clip(v, 60));
            else sb.append('(').append(v.length()).append(" characters)");
            sb.append(' ');
        }
        String role = who == null ? "-" : who.role != null ? who.role.name() : who.unit != null ? "DEVICE" : "SCOUT";
        acc.record(
                m.now(),
                who == null ? "?" : who.name,
                role,
                endpoint.substring(endpoint.indexOf(' ') + 1).replaceFirst("^/api/", ""),
                sb.toString().trim() + " -> " + result,
                ok);
    }

    private static String clip(String s, int max) {
        return s.length() > max ? s.substring(0, max) + "..." : s;
    }

    /** POST /api/login: user and password; replies with a session token, or 401. */
    void login(HttpExchange ex, Accounts acc, AVLTree<String, String> q) throws IOException {
        String type = "application/json";
        if (acc == null || !acc.hasUsers()) {
            ApiServer.send(ex, 404, type, ApiServer.err("personal logins are not switched on for this server"));
            return;
        }
        Accounts.Login in = acc.login(q.search("user"), q.search("password"), q.search("code"), m.now());
        if (in.needCode) {
            ApiServer.send(
                    ex,
                    401,
                    type,
                    new Json()
                            .object()
                            .put("ok", false)
                            .put("needCode", true)
                            .put(
                                    "message",
                                    q.search("code") == null
                                            ? "enter the 6-digit code from your authenticator app"
                                            : "wrong code from the authenticator app")
                            .end()
                            .toString());
            return;
        }
        String token = in.token;
        if (token == null) {
            ApiServer.send(
                    ex,
                    401,
                    type,
                    ApiServer.err("wrong user name or password, or the account is locked or switched off"));
            return;
        }
        Accounts.Who w = acc.session(token, m.now());
        ApiServer.send(
                ex,
                200,
                type,
                new Json()
                        .object()
                        .put("ok", true)
                        .put("token", token)
                        .put("name", w.name)
                        .put("role", w.role.name())
                        .put("hours", Accounts.SESSION_HOURS)
                        .put("idleMinutes", acc.idleMinutes())
                        .put("twoStepSetUp", in.setUpOnly)
                        .end()
                        .toString());
    }

    /** GET /api/me: who the caller is, and whether the server asks for a login. */
    String me(Accounts.Who who, Accounts acc) {
        boolean logins = acc != null && acc.hasUsers();
        if (who == null)
            return new Json()
                    .object()
                    .put("signedIn", false)
                    .put("logins", logins)
                    .put("keyRequired", apiKey != null)
                    .end()
                    .toString();
        String role = who.role != null ? who.role.name() : who.unit != null ? "DEVICE" : "SCOUT";
        return new Json()
                .object()
                .put("signedIn", true)
                .put("logins", logins)
                .put("name", who.name)
                .put("role", role)
                .put("unit", who.unit)
                .put("system", who == SYSTEM)
                .put(
                        "twoStep",
                        acc != null
                                && acc.user(who.name) != null
                                && acc.user(who.name).twoStep())
                .put("twoStepRequired", acc != null && acc.twoStepRequired(who.name))
                .put("twoStepSetUp", who.setUpOnly)
                .end()
                .toString();
    }
}
