package crowdwatch.net;

import static crowdwatch.net.ApiServer.err;
import static crowdwatch.net.ApiServer.str;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.ds.AVLTree;
import crowdwatch.model.Unit;

/**
 * The endpoints for personal logins: users, device codes, two-step sign-in, password reset codes
 * and the audit log. Each answer is a status code and a JSON body.
 * <p>
 * Changes answer {@code {"ok":..., "message":...}}: 200 when the message starts with "OK: ",
 * 422 with the reason otherwise, and every change is written to the audit log.
 */
final class AccountsApi {
    private final CrowdMonitor m;
    private final ApiServer server;

    AccountsApi(CrowdMonitor m, ApiServer server) {
        this.m = m;
        this.server = server;
    }

    /** One request to an accounts endpoint, as the server passes it on. */
    private record Call(Accounts acc, Accounts.Who who, String endpoint, AVLTree<String, String> q) {}

    /** @return {status, JSON body} for an accounts endpoint */
    String[] handle(Accounts acc, Accounts.Who who, String endpoint, AVLTree<String, String> q) {
        Call c = new Call(acc, who, endpoint, q);
        return switch (endpoint) {
            case "GET /api/users" -> ok(users(acc));
            case "POST /api/users" -> change(c, saveUser(acc, q));
            case "POST /api/devices/code" -> deviceCode(c);
            case "POST /api/devices/revoke" -> change(c, revokeDevice(acc, q.search("unit")));
            case "POST /api/twostep/start" -> startTwoStep(acc, who);
            case "POST /api/twostep/confirm" -> change(c, confirmTwoStep(acc, who, q.search("code")));
            case "POST /api/twostep/off" -> change(c, stopTwoStep(acc, who, q.search("code")));
            case "POST /api/users/reset" -> resetCode(c);
            case "GET /api/audit/check" -> ok(auditCheck(acc));
            case "GET /api/audit" -> ok(audit(acc));
            default -> new String[] {"404", err("unknown endpoint " + endpoint)};
        };
    }

    private static String[] ok(String json) {
        return new String[] {"200", json};
    }

    /** The answer to a change: "OK: ..." is 200, anything else is the reason it was refused (422). */
    private String[] change(Call c, String done) {
        boolean ok = done.startsWith("OK");
        server.audit(c.who, c.endpoint, c.q, ok, done);
        return new String[] {
            ok ? "200" : "422", "{\"ok\":" + ok + ",\"message\":" + str(ok ? done.substring(4) : done) + "}"
        };
    }

    private static String users(Accounts acc) {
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
        return sb.append(']').toString();
    }

    /** Adds or changes a user: role, password or directory sign-in, two-step off, switched on or off. */
    private static String saveUser(Accounts acc, AVLTree<String, String> q) {
        String name = q.search("name");
        String pw = q.search("password");
        if (pw != null && pw.isEmpty()) pw = null;
        Accounts.Role role;
        try {
            role = Accounts.Role.valueOf(String.valueOf(q.search("role")).trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            role = acc.user(name) == null ? null : acc.user(name).role;
        }
        String done =
                "1".equals(q.search("directory")) ? acc.setDirectoryUser(name, role) : acc.setUser(name, role, pw);
        if (done == null && "off".equals(q.search("twostep"))) done = acc.stopTwoStep(name);
        if (done == null && q.search("active") != null)
            done = acc.setActive(name, !"0".equals(q.search("active")) && !"false".equals(q.search("active")));
        if (done == null)
            done = "OK: user " + name + " saved as " + acc.user(name).role
                    + (acc.user(name).active ? "" : " (switched off)");
        return done;
    }

    /** A new device code for a unit's phone; the unit's earlier code stops working. */
    private String[] deviceCode(Call c) {
        String unit;
        try (var lockHeld = m.read()) {
            Unit u = m.findUnit(c.q.search("unit"));
            unit = u == null ? null : u.id;
        }
        if (unit == null) return change(c, "unknown unit " + c.q.search("unit"));
        String code = c.acc.issueDevice(unit);
        server.audit(c.who, c.endpoint, c.q, true, "new device code issued for " + unit);
        return ok("{\"ok\":true,\"unit\":" + str(unit) + ",\"code\":" + str(code) + ",\"message\":"
                + str("Device code for " + unit + ": " + code + " (the unit's earlier code no longer works)") + "}");
    }

    private static String revokeDevice(Accounts acc, String unit) {
        return acc.revokeDevice(String.valueOf(unit))
                ? "OK: the device code of " + unit + " was cancelled"
                : "unit " + unit + " has no device code";
    }

    /** The secret for the user's authenticator app; two-step sign-in is on once a code is confirmed. */
    private static String[] startTwoStep(Accounts acc, Accounts.Who who) {
        String secret = acc.startTwoStep(who.name);
        if (secret == null) return new String[] {"422", err("two-step sign-in is for personal users only")};
        return ok("{\"ok\":true,\"secret\":" + str(secret) + ",\"link\":"
                + str(Accounts.twoStepLink(who.name, secret)) + ",\"message\":"
                + str("Add CrowdWatch to your authenticator app with this key, then enter the code it shows") + "}");
    }

    private String confirmTwoStep(Accounts acc, Accounts.Who who, String code) {
        String r = acc.confirmTwoStep(who.name, code, m.now());
        return r == null
                ? "OK: two-step sign-in is on for " + who.name + "; from now on a sign-in also needs the app's code"
                : r;
    }

    /** Switches two-step sign-in off with a current code, unless the user's role must keep it. */
    private String stopTwoStep(Accounts acc, Accounts.Who who, String code) {
        Accounts.User u = acc.user(who.name);
        if (u == null || !u.twoStep()) return "two-step sign-in is not on";
        if (acc.twoStepRequired(who.name))
            return "your role " + u.role
                    + " must keep two-step sign-in; an administrator can reset it if the phone is lost";
        if (!Totp.verify(u.totp, code, m.now())) return "enter the current code from your app to switch it off";
        String r = acc.stopTwoStep(who.name);
        return r == null ? "OK: two-step sign-in switched off for " + who.name : r;
    }

    /** A password reset code, which the administrator gives to the user in person or by phone. */
    private String[] resetCode(Call c) {
        String name = c.q.search("name");
        String code = c.acc.issueReset(name, m.now());
        if (code == null) return change(c, "no such user, or the user signs in with the company directory");
        server.audit(c.who, c.endpoint, c.q, true, "reset code issued for " + name);
        return ok("{\"ok\":true,\"code\":" + str(code) + ",\"minutes\":" + Accounts.RESET_MINUTES + ",\"message\":"
                + str(
                        "Reset code for " + name + ": " + code + " - valid " + Accounts.RESET_MINUTES
                                + " minutes. Give it to the user in person or by phone; they choose a new password with it on the sign-in page.")
                + "}");
    }

    /** Checks the links between audit entries, so an edited or removed entry shows. */
    private static String auditCheck(Accounts acc) {
        AuditChain.Result r = acc.checkAudit();
        StringBuilder sb = new StringBuilder("{\"intact\":" + r.intact() + ",\"checked\":" + r.checked + ",\"message\":"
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
        return sb.append("]}").toString();
    }

    /** The latest 200 audit entries. */
    private static String audit(Accounts acc) {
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
        return sb.append(']').toString();
    }
}
