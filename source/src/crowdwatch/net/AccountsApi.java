package crowdwatch.net;

import crowdwatch.util.Json;
import static crowdwatch.net.ApiServer.err;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.Result;
import crowdwatch.ds.AVLTree;
import crowdwatch.model.Unit;
import java.util.Locale;

/**
 * The endpoints for personal logins: users, device codes, two-step sign-in, password reset codes
 * and the audit log. Each answer is a status code and a JSON body.
 * <p>
 * Changes answer {@code {"ok":..., "message":...}}: 200 when done, 422 with the reason otherwise, and
 * every change is written to the audit log.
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
    String[] handle(Accounts acc, Accounts.Who who, String endpoint, AVLTree<String, String> q, String device) {
        Call c = new Call(acc, who, endpoint, q);
        return switch (endpoint) {
            case "GET /api/users" -> ok(users(acc));
            case "POST /api/users" -> change(c, saveUser(acc, q));
            case "POST /api/devices/code" -> deviceCode(c);
            case "POST /api/devices/revoke" -> change(c, revokeDevice(acc, q.search("unit")));
            case "POST /api/twostep/start" -> startTwoStep(acc, who);
            case "POST /api/twostep/confirm" -> change(c, confirmTwoStep(acc, who, q.search("code")));
            case "POST /api/twostep/off" -> change(c, stopTwoStep(acc, who, q.search("code"), device));
            case "POST /api/users/reset" -> resetCode(c);
            case "GET /api/audit/check" -> ok(auditCheck(acc));
            case "GET /api/audit" -> ok(audit(acc));
            default -> new String[] {"404", err("unknown endpoint " + endpoint)};
        };
    }

    private static String[] ok(String json) {
        return new String[] {"200", json};
    }

    /** The answer to a change: 200, or 422 with the reason it was refused. */
    private String[] change(Call c, Result done) {
        server.audit(c.who, c.endpoint, c.q, done.ok, done.toString());
        return new String[] {done.ok ? "200" : "422", ApiServer.answer(done.ok, done.message)};
    }

    /** @param refused why something was refused, or null if it was done */
    private static Result result(String refused, String done) {
        return refused == null ? Result.ok(done) : Result.fail(refused);
    }

    private static String users(Accounts acc) {
        Json j = new Json().array();
        for (Accounts.User u : acc.users())
            j.object()
                    .put("name", u.name)
                    .put("role", u.role.name())
                    .put("active", u.active)
                    .put("twoStep", u.twoStep())
                    .put("directory", acc.isDirectoryUser(u.name))
                    .end();
        return j.end().toString();
    }

    /** Adds or changes a user: role, password or directory sign-in, two-step off, switched on or off. */
    private static Result saveUser(Accounts acc, AVLTree<String, String> q) {
        String name = q.search("name");
        String pw = q.search("password");
        if (pw != null && pw.isEmpty()) pw = null;
        Accounts.Role role;
        try {
            role = Accounts.Role.valueOf(String.valueOf(q.search("role")).trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            role = acc.user(name) == null ? null : acc.user(name).role;
        }
        String no = "1".equals(q.search("directory")) ? acc.setDirectoryUser(name, role) : acc.setUser(name, role, pw);
        if (no == null && "off".equals(q.search("twostep"))) no = acc.stopTwoStep(name);
        if (no == null && q.search("active") != null)
            no = acc.setActive(name, !"0".equals(q.search("active")) && !"false".equals(q.search("active")));
        if (no != null) return Result.fail(no);
        Accounts.User u = acc.user(name);
        return Result.ok("user " + name + " saved as " + u.role + (u.active ? "" : " (switched off)"));
    }

    /** A new device code for a unit's phone; the unit's earlier code stops working. */
    private String[] deviceCode(Call c) {
        String unit;
        try (var lockHeld = m.read()) {
            Unit u = m.findUnit(c.q.search("unit"));
            unit = u == null ? null : u.id;
        }
        if (unit == null) return change(c, Result.fail("unknown unit " + c.q.search("unit")));
        String code = c.acc.issueDevice(unit);
        server.audit(c.who, c.endpoint, c.q, true, "new device code issued for " + unit);
        return ok(new Json()
                .object()
                .put("ok", true)
                .put("unit", unit)
                .put("code", code)
                .put("message", "Device code for " + unit + ": " + code + " (the unit's earlier code no longer works)" + c.acc.notSavedYet())
                .end()
                .toString());
    }

    private static Result revokeDevice(Accounts acc, String unit) {
        if (!acc.revokeDevice(String.valueOf(unit))) return Result.fail("unit " + unit + " has no device code");
        String more = acc.notSavedYet();
        return Result.ok("the device code of " + unit + " was cancelled" + (more.isEmpty() ? "" : "." + more));
    }

    /** The secret for the user's authenticator app; two-step sign-in is on once a code is confirmed. */
    private static String[] startTwoStep(Accounts acc, Accounts.Who who) {
        String secret = acc.startTwoStep(who.name);
        if (secret == null) return new String[] {"422", err("two-step sign-in is for personal users only")};
        return ok(new Json()
                .object()
                .put("ok", true)
                .put("secret", secret)
                .put("link", Accounts.twoStepLink(who.name, secret))
                .put("message", "Add CrowdWatch to your authenticator app with this key, then enter the code it shows")
                .end()
                .toString());
    }

    private Result confirmTwoStep(Accounts acc, Accounts.Who who, String code) {
        return result(
                acc.confirmTwoStep(who.name, code, m.now()),
                "two-step sign-in is on for " + who.name + "; from now on a sign-in also needs the app's code");
    }

    /** Switches two-step sign-in off with a current code, unless the user's role must keep it. */
    private Result stopTwoStep(Accounts acc, Accounts.Who who, String code, String device) {
        Accounts.User u = acc.user(who.name);
        if (u == null || !u.twoStep()) return Result.fail("two-step sign-in is not on");
        if (acc.twoStepRequired(who.name))
            return Result.fail("your role " + u.role
                    + " must keep two-step sign-in; an administrator can reset it if the phone is lost");
        return result(
                acc.stopTwoStep(who.name, code, m.now(), device), "two-step sign-in switched off for " + who.name);
    }

    /** A password reset code, which the administrator gives to the user in person or by phone. */
    private String[] resetCode(Call c) {
        String name = c.q.search("name");
        String code = c.acc.issueReset(name, m.now());
        if (code == null)
            return change(c, Result.fail("no such user, or the user signs in with the company directory"));
        server.audit(c.who, c.endpoint, c.q, true, "reset code issued for " + name);
        return ok(new Json()
                .object()
                .put("ok", true)
                .put("code", code)
                .put("minutes", Accounts.RESET_MINUTES)
                .put(
                        "message",
                        "Reset code for " + name + ": " + code + " - valid " + Accounts.RESET_MINUTES
                                + " minutes. Give it to the user in person or by phone; they choose a new password with it on the sign-in page.")
                .end()
                .toString());
    }

    /** Checks the links between audit entries, so an edited or removed entry shows. */
    private static String auditCheck(Accounts acc) {
        AuditChain.Result r = acc.checkAudit();
        return new Json()
                .object()
                .put("intact", r.intact())
                .put("checked", r.checked)
                .put(
                        "message",
                        r.intact()
                                ? "Intact: " + r.checked + " linked entries checked."
                                : r.problems.size() + " problem(s) found")
                .array("problems")
                .values(r.problems)
                .end()
                .end()
                .toString();
    }

    /** The latest 200 audit entries. */
    private static String audit(Accounts acc) {
        Json j = new Json().array();
        for (Accounts.Entry e : acc.recentAudit(200))
            j.object()
                    .put("time", e.at.withNano(0).toString())
                    .put("user", e.user)
                    .put("role", e.role)
                    .put("action", e.action)
                    .put("summary", e.summary)
                    .put("ok", e.ok)
                    .end();
        return j.end().toString();
    }
}
