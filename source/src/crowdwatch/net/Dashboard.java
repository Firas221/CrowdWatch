package crowdwatch.net;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.model.Area;
import crowdwatch.model.Category;
import crowdwatch.model.Unit;
import crowdwatch.ds.LinkedList;

/**
 * Builds the single-page web dashboard served at {@code GET /}.
 * <p>
 * The page is plain HTML with a script (/classic.js, no inline script) that calls /api/summary, /api/areas,
 * /api/incidents and /api/alerts every 3 seconds, plus forms to report an incident and to
 * send a people count. All text from the monitor is HTML-escaped before it goes into the page.
 */
final class Dashboard {
    // utility class, no instances
    private Dashboard() {}

    /**
     * @param m        the monitor (the caller holds its lock)
     * @param needsKey true to add an API key field to the forms
     * @return the complete HTML page
     */
    static String page(CrowdMonitor m, boolean needsKey) {
        return page(m, needsKey, false);
    }

    /**
     * @param signedIn true if the viewer signed in with a user name (a Sign out button is added)
     */
    static String page(CrowdMonitor m, boolean needsKey, boolean signedIn) {
        return page0(m, needsKey)
                .replace(
                        "<body>",
                        "<body>"
                                + (signedIn
                                        ? "<form method='post' action='/classic/logout' style='position:fixed;top:8px;right:12px;margin:0'><button>Sign out</button></form>"
                                        : ""));
    }

    /**
     * @param plain true if the password would travel unencrypted through a network
     * @return the sign-in page of the plain dashboard (works without JavaScript)
     */
    static String loginPage(String msg, boolean plain) {
        return "<!DOCTYPE html><html><head><meta charset='utf-8'><meta name='viewport' content='width=device-width,initial-scale=1'><title>CrowdWatch - sign in</title>"
                + "<style>body{font-family:system-ui,Arial,sans-serif;background:#eef2f7;display:grid;place-items:center;min-height:100vh;margin:0}"
                + "form{background:#fff;padding:24px;border-radius:10px;display:grid;gap:10px;width:300px;box-shadow:0 4px 20px #0002}"
                + "input,button{font:inherit;padding:9px;border:1px solid #c5cfdc;border-radius:6px}button{background:#1B3A5C;color:#fff;border:0}"
                + "p{color:#b00020;margin:0}</style></head><body><form method='post' action='/classic/login'><b>CrowdWatch - plain dashboard</b>"
                + (msg == null ? "" : "<p>" + esc(msg) + "</p>")
                + (plain
                        ? "<small>This connection is not encrypted: others in the same network can read your password. Use the https:// address if there is one.</small>"
                        : "")
                + "<label>User name<br><input name='user' autocomplete='username' required></label>"
                + "<label>Password<br><input name='password' type='password' autocomplete='current-password' required></label>"
                + "<label>Code from the authenticator app (if you use two-step sign-in)<br><input name='code' inputmode='numeric' autocomplete='one-time-code'></label>"
                + "<button>Sign in</button></form></body></html>";
    }

    // the page itself
    private static String page0(CrowdMonitor m, boolean needsKey) {
        StringBuilder areas = new StringBuilder(), cats = new StringBuilder(), zones = new StringBuilder();
        for (Area a : m.areaTree().inOrder()) option(areas, a.id, a.id + " - " + a.name);
        for (Category c : m.categoryTree().inOrder()) option(cats, c.code, c.label + " (" + c.priority + ")");
        StringBuilder units = new StringBuilder();
        for (Unit u : m.unitTree().inOrder()) option(units, u.id, u.id + " - " + u.name);
        LinkedList<String> sectors = new LinkedList<>();
        for (Area a : m.areaTree().inOrder()) if (!sectors.contains(a.sector)) sectors.addLast(a.sector);
        for (String s : sectors) option(zones, s, "Sector: " + s);
        // nothing is chosen by itself: help would go to the first place of the list if nobody noticed that
        String place = "<option value=''>Choose the place</option>" + areas;
        String key = needsKey ? "<label>API key<input name='key' type='password'></label>" : "";
        String ctlKey = needsKey
                ? "<label>API key (needed to see data; kept in this browser)<input id='ckey' type='password'></label>"
                : "";
        return PAGE.formatted(
                esc(m.venueName()),
                esc(m.venueName()),
                "<option value=''>Choose what it is</option>" + cats,
                place,
                key,
                place,
                key,
                ctlKey,
                // the unit itself is not sent then
                "<option value=''>Somebody else, or not known</option>" + units,
                place,
                "<option value=''>Choose the area or sector</option>" + zones + areas,
                "<option value=''>not known yet</option>" + areas,
                place,
                "<option value=''>the whole place</option>" + areas);
    }

    // one choice of a select list
    private static void option(StringBuilder sb, String value, String label) {
        sb.append("<option value='")
                .append(esc(value))
                .append("'>")
                .append(esc(label))
                .append("</option>");
    }

    // the classic console page: venue name (twice), categories, areas, key field, areas, key field,
    // control key field, units, areas, zones, areas (twice)
    private static final String PAGE = """
<!DOCTYPE html><html><head><meta charset='utf-8'><meta name='viewport' content='width=device-width,initial-scale=1'>
<title>CrowdWatch - %s</title>
<style>
body{font-family:system-ui,Segoe UI,Arial,sans-serif;margin:0;background:#f4f6f9;color:#1d2733}
header{background:#1B3A5C;color:#fff;padding:12px 18px;font-size:18px;font-weight:600}
main{display:grid;grid-template-columns:2fr 1fr;gap:14px;padding:14px}
section{background:#fff;border:1px solid #d6dde6;border-radius:8px;padding:12px}
h2{font-size:14px;margin:0 0 8px;text-transform:uppercase;letter-spacing:.04em;color:#44546a}
table{border-collapse:collapse;width:100%%;font-size:13px}td,th{padding:4px 6px;border-bottom:1px solid #eef1f5;text-align:left}
.LOW{background:#e3f4e6}.MODERATE{background:#fff4cc}.HIGH{background:#ffddbb}.CRITICAL{background:#f8c6c6}
pre{margin:0;font-size:13px;white-space:pre-wrap}form{display:grid;gap:6px;margin-bottom:12px}label{display:grid;font-size:12px;color:#44546a}
input,select,button{font:inherit;padding:5px}button{background:#1B3A5C;color:#fff;border:0;border-radius:5px;padding:7px;cursor:pointer}
#msg{position:sticky;top:0;z-index:2;padding:8px 18px;background:#fffbe6;border-bottom:1px solid #eee;font-size:14px}#msg:empty{display:none}#msg .no{color:#b00020;font-weight:700}
#banner div{padding:10px 18px;font-weight:700}.b-evac{background:#ff6f00;color:#000}.b-sup{background:#b00020;color:#fff}.b-rev{background:#fff4cc;color:#000}
.tick{display:flex;align-items:center;gap:6px}.sos{background:#d50000}.row{display:flex;gap:6px}.row button{flex:1}#plan{font-size:12px}
@media(max-width:900px){main{grid-template-columns:1fr}}
</style></head><body>
<header>CrowdWatch - %s</header><div id='banner'></div><div id='msg'></div>
<main><div>
<section><h2>Summary</h2><pre id='summary'></pre></section><br>
<section><h2>Areas</h2><table><thead><tr><th>Area</th><th>Name</th><th>People</th><th>%%</th><th>Level</th><th>Trend /min</th><th>Critical in</th></tr></thead><tbody id='areas'></tbody></table></section><br>
<section><h2>Open incidents</h2><table><thead><tr><th>ID</th><th>Priority</th><th>Category</th><th>Area</th><th>Status</th><th>Unit</th><th>Min</th></tr></thead><tbody id='incidents'></tbody></table></section>
</div><div>
<section><h2>Report incident</h2><form method='post' action='/api/incidents'><input type='hidden' name='back' value='1'>
<label>Category<select name='category' required>%s</select></label><label>Area<select name='area' required>%s</select></label>
<label>Details<input name='details'></label><label>Contact<input name='contact'></label><label>Language<input name='language'></label>%s<button>Report</button></form>
<h2>People count</h2><form method='post' action='/api/occupancy'><input type='hidden' name='back' value='1'><input type='hidden' name='source' value='STAFF'>
<label>Area<select name='area' required>%s</select></label><label>Count<input name='count' type='number' min='0' required></label>%s<button>Update</button></form></section><br>
<section><h2>Control room</h2>
<label>Officer name / badge<input id='officer'></label>%s
<div class='row'><button data-act='checkin'>Check in</button><button id='auto' data-act='automation'>Automation</button></div>
<div id='review'></div>
<h2>SOS</h2><label>Who needs help<select id='sosUnit'>%s</select></label><label>Area<select id='sosArea'>%s</select></label><label>What is happening<input id='sosText'></label>
<button class='sos' data-act='sos'>SEND SOS</button>
<h2>Evacuation</h2><label>Zone<select id='zone'>%s</select></label><label>Where is the danger?<select id='evDanger'>%s</select></label>
<div class='row'><button class='sos' data-act='evacuate'>Evacuate</button><button data-act='evacuate-end'>End evacuation</button></div>
<pre id='plan'></pre>
<h2>Blocked places</h2><label>Place<select id='blArea'>%s</select></label><label>Only the passage to<select id='blTo'>%s</select></label>
<label>What is wrong<input id='blWhy' maxlength='120' placeholder='e.g. door jammed, lift broken'></label>
<label class='tick'><input type='checkbox' id='blDanger'> Dangerous (smoke, collapse): nobody is sent there</label>
<div class='row'><button data-act='block'>Mark as blocked</button><button data-act='unblock'>Open again</button></div>
<h2>Message to all units</h2><label>Text<input id='bc'></label><button data-act='broadcast'>Send to all units</button>
</section><br>
<section><h2>Alerts</h2><pre id='alerts'></pre></section>
</div></main>
<script src='/net.js'></script><script src='/classic.js'></script></body></html>
""";

    /** @return the text with &amp;, &lt;, &gt; and ' escaped for HTML */
    private static String esc(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("'", "&#39;");
    }
}
