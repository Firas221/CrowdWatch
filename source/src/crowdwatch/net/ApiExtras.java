package crowdwatch.net;

import crowdwatch.util.Json;
import crowdwatch.util.SafeFile;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.Records;
import crowdwatch.core.Reports;
import crowdwatch.core.Result;
import crowdwatch.core.VenueProfile;
import crowdwatch.db.Database;
import crowdwatch.ds.AVLTree;
import crowdwatch.ds.LinkedList;
import crowdwatch.model.*;
import crowdwatch.util.Http;
import crowdwatch.util.Log;
import crowdwatch.util.TextFile;
import crowdwatch.util.OwnAddress;
import crowdwatch.util.WallTime;
import java.util.concurrent.CompletableFuture;
import static crowdwatch.net.ApiServer.err;

/**
 * The server's newer endpoints, kept apart from {@link ApiServer}, which checks the caller's
 * rights before handing a request here:
 * <ul>
 * <li>reports over a period (JSON, CSV for Excel, printable HTML) and replay of the minute frames;</li>
 * <li>messages and photos between scout phones and the control room; a phone's position, duty and battery;</li>
 * <li>weather for heat stress; the other sites of a head office; Prometheus metrics;</li>
 * <li>data-protection requests (find, export, erase a person's data);</li>
 * <li>password change and reset; the venue editor's file;</li>
 * <li>the public help page for visitors, with QR codes to print.</li>
 * </ul>
 */
final class ApiExtras {
    /** Largest photo accepted from a phone (bytes after decoding). */
    static final int MAX_PHOTO = 2 * 1024 * 1024;
    /** Body limit for a message with a photo. */
    static final int MAX_MESSAGE_BODY = 3 * 1024 * 1024;

    /** A reply: status, content type, body. */
    static final class Reply {
        final int code;
        final String type;
        final byte[] body;
        final String file;
        // what happened, in words, for the audit log
        final String message;

        Reply(int code, String type, byte[] body, String file) {
            this(code, type, body, file, "HTTP " + code);
        }

        private Reply(int code, String type, byte[] body, String file, String message) {
            this.code = code;
            this.type = type;
            this.body = body;
            this.file = file;
            this.message = message;
        }

        /** @return the same reply with words for the audit log */
        Reply saying(String message) {
            return new Reply(code, type, body, file, message);
        }

        static Reply json(int code, String json) {
            return new Reply(code, "application/json", json.getBytes(StandardCharsets.UTF_8), null);
        }

        static Reply ok(Result r) {
            return json(r.ok ? 200 : 422, ApiServer.answer(r.ok, r.message)).saying(r.message);
        }

        static Reply refuse(int code, String why) {
            return json(code, err(why)).saying(why);
        }

        static Reply text(String type, String body, String file) {
            return new Reply(200, type, body.getBytes(StandardCharsets.UTF_8), file);
        }
    }

    private final CrowdMonitor m;
    private final ApiServer server;
    private final PrivacyApi privacy;
    private final HttpClient http = Http.client(Duration.ofSeconds(SITE_LIMIT_SECONDS));
    private volatile String sitesCache;
    private volatile long sitesAt;
    final java.util.concurrent.atomic.AtomicLong requests = new java.util.concurrent.atomic.AtomicLong();

    ApiExtras(CrowdMonitor m, ApiServer server) {
        this.m = m;
        this.server = server;
        this.privacy = new PrivacyApi(m, server);
    }

    static boolean handles(String endpoint) {
        switch (endpoint) {
            case "GET /api/report",
                    "GET /api/replay",
                    "POST /api/message",
                    "GET /api/messages",
                    "GET /api/photo",
                    "POST /api/position",
                    "POST /api/duty",
                    "POST /api/weather",
                    "GET /api/sites",
                    "GET /api/privacy",
                    "GET /api/privacy/export",
                    "POST /api/privacy/erase",
                    "POST /api/password",
                    "POST /api/password/reset",
                    "GET /api/venuefile",
                    "POST /api/venuefile",
                    "GET /help",
                    "GET /api/qr",
                    "GET /metrics":
                return true;
            default:
                return false;
        }
    }

    Reply handle(
            String endpoint, AVLTree<String, String> q, Accounts.Who who, String host, boolean https, String address)
            throws IOException {
        switch (endpoint) {
            case "GET /api/report":
                return report(q);
            case "GET /api/replay":
                return replay(q);
            case "POST /api/message":
                return message(q, who);
            case "GET /api/messages":
                return messages(q, who);
            case "GET /api/photo":
                return photo(q, who);
            case "POST /api/position":
                try (var lockHeld = m.write()) {
                    return Reply.ok(m.reportPosition(q.search("unit"), q.search("area")));
                }
            case "POST /api/duty":
                try (var lockHeld = m.write()) {
                    return Reply.ok(m.duty(q.search("unit"), !"0".equals(q.search("on"))));
                }
            case "POST /api/weather": {
                return Reply.ok(m.weather(decimal(q, "temp"), decimal(q, "humidity")));
            }
            case "GET /api/sites":
                return Reply.json(200, sites());
            case "GET /api/privacy":
                return privacy.find(q, false);
            case "GET /api/privacy/export":
                return privacy.find(q, true);
            case "POST /api/privacy/erase":
                return privacy.erase(q, who);
            case "POST /api/password":
                return changePassword(q, who, address);
            case "POST /api/password/reset":
                return resetPassword(q, address);
            case "GET /api/venuefile":
                try (var lockHeld = m.read()) {
                    return Reply.text("text/plain; charset=utf-8", m.venue() == null ? "" : m.venue().text, null);
                }
            case "POST /api/venuefile":
                return saveVenue(q);
            case "GET /help":
                return Reply.text(
                        "text/html; charset=utf-8",
                        WatchedPage.of(HelpPage.page(
                                publicAreas(),
                                q.search("area"),
                                m.venueName(),
                                VisitorReports.leave(m, m.findArea(q.search("area"))))),
                        null);
            case "GET /api/qr":
                return qrPage(host, https);
            case "GET /metrics":
                return Reply.text("text/plain; version=0.0.4; charset=utf-8", metrics(), null);
            default:
                return Reply.json(404, "{\"ok\":false}");
        }
    }

    private static double decimal(AVLTree<String, String> q, String name) {
        String v = q.search(name);
        if (v == null || v.isBlank()) throw new IllegalArgumentException("missing number: " + name);
        try {
            double d = Double.parseDouble(v.trim());
            if (!Double.isNaN(d) && !Double.isInfinite(d)) return d;
        } catch (NumberFormatException e) {
            // said below
        }
        throw new IllegalArgumentException(name + " is not a number: " + v.trim());
    }

    // a signed-in personal user changes their own password
    private Reply changePassword(AVLTree<String, String> q, Accounts.Who who, String device) {
        Accounts acc = server.accounts();
        if (acc == null || who.role == null || acc.user(who.name) == null)
            return Reply.refuse(422, "only a personal user can change a password");
        String r = acc.changePassword(who.name, q.search("current"), q.search("password"), m.now(), device);
        return Reply.ok(r == null ? Result.ok("Password changed.") : Result.fail(r));
    }

    // a new password with the one-time code an ADMIN gave
    private Reply resetPassword(AVLTree<String, String> q, String device) {
        Accounts acc = server.accounts();
        if (acc == null) return Reply.refuse(404, "personal logins are not switched on");
        String r = acc.resetPassword(q.search("user"), q.search("code"), q.search("password"), m.now(), device);
        return Reply.ok(r == null ? Result.ok("New password set: sign in with it.") : Result.fail(r));
    }

    // ------------------------------------------------------------------ reports and replay

    private Reply report(AVLTree<String, String> q) throws IOException {
        LocalDate to = q.search("to") == null ? m.now().toLocalDate() : LocalDate.parse(q.search("to"));
        LocalDate from = q.search("from") == null ? to.minusDays(6) : LocalDate.parse(q.search("from"));
        if (from.isAfter(to) || from.isBefore(to.minusDays(366)))
            return Reply.refuse(400, "choose a period of at most a year, from before to");
        LocalDateTime start = from.atStartOfDay(),
                end = to.plusDays(1).atStartOfDay().minusSeconds(1);
        LinkedList<String> missing = new LinkedList<>();
        LinkedList<Records.Frame> frames = frames(start, end, missing);
        LinkedList<Object[]> incidents = new LinkedList<>();
        Database db = server.database();
        if (db != null)
            try {
                for (Object[] r : db.archive().incidentTimes(start, end)) incidents.addLast(r);
            } catch (java.sql.SQLException e) {
                Log.error("a report could not read the archive", e);
                missing.addLast("The archive could not be read (" + Database.explain(e) + "): closed incidents are missing");
            }
        LinkedList<Alert> alerts = new LinkedList<>();
        try (var lockHeld = m.read()) {
            for (Incident i : m.incidentTree().inOrder()) incidents.addLast(Reports.times(i));
            for (Alert a : m.alerts()) alerts.addLast(a);
        }
        Reports.Report r = Reports.build(m, from, to, frames, incidents, alerts);
        for (String s : missing) r.notes.addLast(s);
        String format = q.search("format") == null ? "json" : q.search("format");
        String name = "crowdwatch-report-" + from + "-to-" + to;
        switch (format) {
            case "csv":
                return Reply.text("text/csv; charset=utf-8", "﻿" + Reports.csv(r), name + ".csv");
            case "html":
                return Reply.text("text/html; charset=utf-8", Reports.html(r), null);
            default:
                return Reply.json(200, Reports.json(r));
        }
    }

    // the frames of a period: from memory where it has them, else from the database; says what is missing
    private LinkedList<Records.Frame> frames(LocalDateTime from, LocalDateTime to, LinkedList<String> missing) {
        LinkedList<Records.Frame> out = new LinkedList<>();
        LocalDateTime firstInMemory;
        try (var lockHeld = m.read()) {
            firstInMemory = m.records.firstFrame();
        }
        Database db = server.database();
        if (db != null && (firstInMemory == null || from.isBefore(firstInMemory))) {
            try {
                LocalDateTime dbTo =
                        firstInMemory == null ? to : (firstInMemory.isBefore(to) ? firstInMemory.minusSeconds(1) : to);
                for (Records.Frame f : db.archive().frames(from, dbTo)) out.addLast(f);
            } catch (java.sql.SQLException e) {
                Log.error("the counts of earlier minutes could not be read", e);
                missing.addLast("The database could not be read (" + Database.explain(e) + "): the counts before "
                        + (firstInMemory == null ? "now" : firstInMemory.withNano(0).toString().replace('T', ' '))
                        + " are missing");
            }
        }
        try (var lockHeld = m.read()) {
            for (Records.Frame f : m.records.frames(from, to)) out.addLast(f);
        }
        return out;
    }

    private Reply replay(AVLTree<String, String> q) {
        LocalDateTime to = q.search("to") == null ? m.now() : LocalDateTime.parse(q.search("to"));
        LocalDateTime from = q.search("from") == null ? to.minusHours(1) : LocalDateTime.parse(q.search("from"));
        if (from.isAfter(to) || WallTime.between(from, to).toHours() > 24)
            return Reply.refuse(400, "replay at most 24 hours at a time");
        LinkedList<String> missing = new LinkedList<>();
        LinkedList<Records.Frame> frames = frames(from, to, missing);
        Json j = new Json()
                .object()
                .put("from", from.withNano(0).toString())
                .put("to", to.withNano(0).toString())
                .array("frames");
        for (Records.Frame f : frames) {
            j.object().put("t", f.minute.withNano(0).toString()).object("areas");
            for (int i = 0; i < f.ids.length; i++)
                j.array(f.ids[i]).value(f.occupancy[i]).value(f.level[i]).end();
            j.end().end();
        }
        j.end().array("missing").values(missing).end().array("alerts");
        try (var lockHeld = m.read()) {
            for (Alert a : m.alerts()) {
                if (a.time.isBefore(from) || a.time.isAfter(to)) continue;
                j.object()
                        .put("time", a.time.withNano(0).toString())
                        .put("kind", a.kind.name())
                        .put("text", a.text)
                        .end();
            }
        }
        return Reply.json(200, j.end().end().toString());
    }

    // ------------------------------------------------------------------ messages and photos

    private Reply message(AVLTree<String, String> q, Accounts.Who who) throws IOException {
        String photoName = null, text = q.search("text");
        String data = q.search("photo"), without = "";
        if (data != null && !data.isEmpty()) {
            java.util.regex.Matcher mt = java.util.regex.Pattern.compile(
                            "^data:image/(jpeg|png|webp);base64,(.+)$", java.util.regex.Pattern.DOTALL)
                    .matcher(data);
            if (!mt.find()) return Reply.refuse(400, "the photo must be a JPEG, PNG or WebP image");
            byte[] img = java.util.Base64.getMimeDecoder().decode(mt.group(2));
            if (img.length > MAX_PHOTO) return Reply.refuse(413, "photo larger than 2 MB");
            // what somebody has written arrives, whatever becomes of the photo: while the disk was full both were lost
            Path folder = server.photoFolder();
            if (folder == null) without = "this server stores no photos";
            else
                try {
                    photoName = store(folder, mt.group(1), img);
                } catch (IOException e) {
                    crowdwatch.util.Log.error("a photo could not be stored", e);
                    without = server.noRoom() ? "the server's disk is full" : "the server could not store it";
                }
            String both = (text == null || text.isBlank() ? "" : text.trim() + " ") + "[a photo came with it, but " + without + "]";
            if (photoName == null && both.length() <= 500) text = both;
        }
        int incident = q.search("incident") == null || q.search("incident").isBlank()
                ? 0
                : ApiServer.num(q.search("incident"));
        // a scout cannot write as the control room; and a phone says that it is one, or without its own key it would write to itself
        boolean fromUnit = who != null && who.role == null || "unit".equals(q.search("from"));
        Result r;
        try (var lockHeld = m.write()) {
            r = fromUnit
                    ? m.messageFromUnit(q.search("unit"), text, incident, photoName)
                    : m.messageUnit(q.search("unit"), text, who == null ? "control" : who.name, incident);
        }
        return Reply.ok(r.ok && !without.isEmpty() ? Result.ok(r.message + " WITHOUT THE PHOTO: " + without + ". Describe what it shows.") : r);
    }

    private String store(Path folder, String type, byte[] img) throws IOException {
        Files.createDirectories(folder);
        cleanPhotos(folder);
        byte[] rnd = new byte[9];
        new java.security.SecureRandom().nextBytes(rnd);
        String name = "photo-" + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(rnd) + "."
                + (type.equals("jpeg") ? "jpg" : type);
        SafeFile.write(folder.resolve(name), img);
        return name;
    }

    // photos are personal data: they are deleted after the venue's retention period
    private void cleanPhotos(Path folder) {
        int days;
        try (var lockHeld = m.read()) {
            days = m.venue() == null ? 30 : m.venue().retentionDays;
        }
        if (days <= 0) return;
        long limit = System.currentTimeMillis() - days * 86_400_000L;
        try (java.nio.file.DirectoryStream<Path> ds = Files.newDirectoryStream(folder, "photo-*")) {
            for (Path p : ds) if (Files.getLastModifiedTime(p).toMillis() < limit) Files.deleteIfExists(p);
        } catch (IOException ignored) {
        }
    }

    private Reply messages(AVLTree<String, String> q, Accounts.Who who) {
        String unit = who != null && who.unit != null ? who.unit : q.search("unit");
        int incident = q.search("incident") == null ? 0 : ApiServer.num(q.search("incident"));
        Json j = new Json().array();
        try (var lockHeld = m.read()) {
            for (Records.Message x : m.records.messages(unit == null || unit.isBlank() ? null : unit, incident))
                j.object()
                        .put("id", x.id)
                        .put("time", x.time.withNano(0).toString())
                        .put("unit", x.unit)
                        .put("fromUnit", x.fromUnit)
                        .put("by", x.by)
                        .put("incident", x.incident)
                        .put("text", x.text)
                        .put("photo", x.photo != null)
                        .end();
        }
        return Reply.json(200, j.end().toString());
    }

    private Reply photo(AVLTree<String, String> q, Accounts.Who who) throws IOException {
        Records.Message x;
        try (var lockHeld = m.read()) {
            x = m.records.message(ApiServer.num(q.search("id")));
        }
        if (x == null || x.photo == null) return Reply.refuse(404, "no photo");
        if (who != null && who.unit != null && !who.unit.equalsIgnoreCase(x.unit))
            return Reply.refuse(403, "this device can only see its own unit's photos");
        Path folder = server.photoFolder();
        Path f = folder == null ? null : folder.resolve(x.photo).normalize();
        if (f == null || !f.startsWith(folder) || !Files.exists(f))
            return Reply.refuse(404, "the photo was deleted (retention period)");
        String type = x.photo.endsWith(".png") ? "image/png" : x.photo.endsWith(".webp") ? "image/webp" : "image/jpeg";
        return new Reply(200, type, Files.readAllBytes(f), null);
    }

    // ------------------------------------------------------------------ sites of a head office

    /**
     * The other CrowdWatch servers of a head office, from crowdwatch-data/sites.txt
     * (one per line: name | address | control key). Each site's overview is fetched with its key,
     * at most every 5 seconds.
     */
    private String sites() {
        String cached = sitesCache;
        if (cached != null && System.nanoTime() - sitesAt < SITES_SECONDS * 1_000_000_000L) return cached;
        if (!fetchingSites.tryLock()) {
            if (cached != null) return cached; // another console is asking them at this moment
            fetchingSites.lock();
        }
        try {
            if (sitesCache == null || System.nanoTime() - sitesAt >= SITES_SECONDS * 1_000_000_000L) {
                sitesCache = askSites();
                sitesAt = System.nanoTime(); // from the answers on, not from the questions
            }
            return sitesCache;
        } finally {
            fetchingSites.unlock();
        }
    }

    // seconds the answers of the sites are used again, and seconds a site has to answer
    private static final int SITES_SECONDS = 5, SITE_LIMIT_SECONDS = 4;
    private final java.util.concurrent.locks.ReentrantLock fetchingSites = new java.util.concurrent.locks.ReentrantLock();

    /** One line of sites.txt, and the question under way. */
    private record Site(String name, String url, CompletableFuture<HttpResponse<String>> asked, String wrong) {}

    /** Asks all sites at the same time, so one that does not answer costs its time limit once, not once for each. */
    private String askSites() {
        LinkedList<Site> sites = new LinkedList<>();
        Path file = server.dataFolder() == null ? null : server.dataFolder().resolve("sites.txt");
        try {
            if (file != null && Files.exists(file))
                for (String line : TextFile.read(file).split("\\r?\\n")) {
                    String[] f = line.trim().split("\\s*\\|\\s*");
                    if (f.length >= 2 && !f[0].startsWith("#")) sites.addLast(ask(f));
                }
        } catch (IOException e) {
            Log.error("sites.txt could not be read", e);
        }
        long end = System.nanoTime() + Duration.ofSeconds(SITE_LIMIT_SECONDS).toNanos();
        Json j = new Json().array();
        for (Site s : sites) {
            String overview = null, problem = s.wrong;
            if (s.asked != null)
                try {
                    HttpResponse<String> r = Http.finish(s.asked, Duration.ofNanos(Math.max(0, end - System.nanoTime())));
                    if (r.statusCode() == 200 && r.body().startsWith("{")) overview = r.body();
                    else problem = "HTTP " + r.statusCode();
                } catch (IOException e) {
                    problem = "not answering";
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    problem = "interrupted";
                }
            j.object()
                    .put("name", s.name)
                    .put("url", s.url)
                    .put("ok", overview != null)
                    .put("problem", problem)
                    .raw("overview", overview == null ? "null" : overview)
                    .end();
        }
        return j.end().toString();
    }

    private Site ask(String[] f) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(f[1].replaceAll("/+$", "") + "/api/overview"))
                    .timeout(Duration.ofSeconds(SITE_LIMIT_SECONDS));
            if (f.length > 2 && !f[2].isEmpty()) b.header("X-Api-Key", f[2]);
            return new Site(f[0], f[1], http.sendAsync(b.build(), HttpResponse.BodyHandlers.ofString()), null);
        } catch (IllegalArgumentException e) {
            return new Site(f[0], f[1], null, "the address in sites.txt is not valid");
        }
    }

    // ------------------------------------------------------------------ venue editor

    private Reply saveVenue(AVLTree<String, String> q) throws IOException {
        String text = q.search("text");
        if (text == null || text.isBlank()) return Reply.refuse(400, "no venue text");
        VenueProfile p;
        try {
            p = VenueProfile.parse(text).checked();
            new CrowdMonitor(() -> m.now()).loadVenue(p, true);
        } catch (RuntimeException e) {
            return Reply.refuse(422, "Not saved: " + e.getMessage());
        }
        Path base = server.dataFolder();
        if (base == null) return Reply.refuse(422, "no data folder");
        Path folder = base.resolve("venues");
        Files.createDirectories(folder);
        String stamp =
                m.now().withNano(0).toString().replace(":", "").replace("-", "").replace("T", "-");
        Path f = folder.resolve(Database.safeName(p.code) + "-" + stamp + ".venue");
        Files.writeString(f, text, StandardCharsets.UTF_8);
        return Reply.ok(Result.ok("Saved as " + f.toAbsolutePath() + ". To use it, start the server once with this file in "
                + "place of the venue's name (run-server <file>, or VENUE=<file> in service.conf). Counts, units and open "
                + "incidents stay as they are."));
    }

    // ------------------------------------------------------------------ the public help page

    private String[][] publicAreas() {
        LinkedList<String[]> out = new LinkedList<>();
        try (var lockHeld = m.read()) {
            for (Area a : m.areaTree().inOrder()) if (!a.restricted) out.addLast(new String[] {a.id, a.name});
        }
        return out.toArray(new String[0][]);
    }

    /**
     * Codes for visitors, one per area, to print. They lead to an address that phones can reach: on the server's own screen
     * the console is open at "localhost", which on a phone is the phone.
     */
    private Reply qrPage(String host, boolean https) {
        String base = server.onlyThisComputer() ? null : OwnAddress.base(host, https);
        StringBuilder sb = new StringBuilder(
                        "<!DOCTYPE html><html><head><meta charset='utf-8'><title>CrowdWatch help codes</title><style>")
                .append(
                        "body{font-family:system-ui,Arial,sans-serif;margin:20px}h1{font-size:20px}.grid{display:grid;grid-template-columns:repeat(auto-fill,minmax(230px,1fr));gap:16px}")
                .append(
                        ".c{border:1px solid #ccd;border-radius:10px;padding:12px;text-align:center;break-inside:avoid}.c b{display:block;font-size:16px}.c small{word-break:break-all;color:#556}")
                .append(
                        ".note{border:2px solid #d97706;border-radius:10px;padding:4px 16px;margin-bottom:14px;background:#fffbeb;max-width:900px}.scout{display:flex;gap:16px;align-items:center}")
                .append(
                        "button{padding:8px 14px;margin-bottom:12px}@media print{button,.note{display:none}}</style></head><body><h1>")
                .append(ApiServer.html(m.venueName()))
                .append(" - help codes for visitors</h1>");
        if (base == null)
            return Reply.text(
                    "text/html; charset=utf-8",
                    sb.append("<div class='note'><p><b>No codes: no phone can reach this server.</b> ")
                            .append(
                                    server.onlyThisComputer()
                                            ? "It answers only this computer until there are users or a control key."
                                            : "This computer is not connected to a network: connect it.")
                            .append(" Then open this page again.</p></div></body></html>")
                            .toString(),
                    null);
        noteAboutAddress(sb, base, host);
        sb.append("<p>Print and put each code up in its area. Scanning it opens the help page with the area already chosen."
                        + " Help / مساعدة</p>")
                .append("<button data-print>Print</button><div class='grid'>");
        for (String[] a : publicAreas()) {
            String url = base + "/help?area=" + java.net.URLEncoder.encode(a[0], StandardCharsets.UTF_8);
            sb.append("<div class='c'><b>Need help? / تحتاج مساعدة؟</b>")
                    .append(QrCode.encode(url).svg(4))
                    .append("<div>")
                    .append(ApiServer.html(a[1]))
                    .append("</div><small>")
                    .append(ApiServer.html(url))
                    .append("</small></div>");
        }
        return Reply.text(
                "text/html; charset=utf-8", sb.append("</div></body></html>").toString(), null);
    }

    // what to try before a hundred codes are printed; it is not printed itself
    private static void noteAboutAddress(StringBuilder sb, String base, String host) {
        String scout = base + "/scout";
        sb.append("<div class='note'><p>These codes lead to <b>")
                .append(ApiServer.html(base))
                .append("</b>. <b>Try one with a phone before you print them.</b> If it does not open: is the phone in the same")
                .append(" network, and does the firewall of the server's computer let phones in? See the guide, Phones cannot")
                .append(" connect.</p>");
        if (OwnAddress.set() == null && OwnAddress.onlyHere(host)) {
            LinkedList<String> others = OwnAddress.all();
            others.remove(OwnAddress.name(base.substring(base.indexOf("//") + 2)));
            sb.append("<p>This is the address of the server's computer in its network. Give it a fixed one: if it changes, printed")
                    .append(" codes lead nowhere.")
                    .append(others.isEmpty() ? "" : " It has other addresses as well: " + String.join(", ", others.toArray(new String[0])) + ".")
                    .append(" To use another address or a name, start the server with ")
                    .append(OwnAddress.VARIABLE)
                    .append("=http://...</p>");
        }
        if (base.startsWith("http://"))
            sb.append("<p>The connection is not encrypted: others in the same network can read what visitors and staff send. For")
                    .append(" real use start the server with HTTPS and a certificate that phones accept.</p>");
        sb.append("<div class='scout'>")
                .append(QrCode.encode(scout).svg(3))
                .append("<p>For the phones of your staff, not to be put up: <b>")
                .append(ApiServer.html(scout))
                .append("</b></p></div></div>");
    }

    // ------------------------------------------------------------------ monitoring

    /** Prometheus text format: people, areas, incidents, units, alerts, requests, saves. */
    private String metrics() {
        StringBuilder sb = new StringBuilder();
        try (var lockHeld = m.write()) {
            areaMetrics(sb);
            int[] pr = new int[4];
            for (Incident i : m.openIncidentsByPriority()) pr[i.priority.ordinal()]++;
            help(sb, "crowdwatch_incidents_open", "Open incidents by priority", "gauge");
            String[] names = {"CRITICAL", "HIGH", "NORMAL", "LOW"};
            for (int k = 0; k < 4; k++) sample(sb, "crowdwatch_incidents_open{priority=\"" + names[k] + "\"}", pr[k]);
            int[] us = new int[4];
            for (Unit u : m.unitTree().inOrder()) us[u.status.ordinal()]++;
            help(sb, "crowdwatch_units", "Units by status", "gauge");
            String[] st = {"AVAILABLE", "BUSY", "OFF_DUTY", "UNREACHABLE"};
            for (int k = 0; k < 4; k++) sample(sb, "crowdwatch_units{status=\"" + st[k] + "\"}", us[k]);
            help(sb, "crowdwatch_alerts_kept", "Alerts held in memory", "gauge");
            sample(sb, "crowdwatch_alerts_kept", m.alerts().size());
            help(sb, "crowdwatch_officer_overdue", "1 if the officer's check-in is overdue", "gauge");
            sample(
                    sb,
                    "crowdwatch_officer_overdue",
                    m.officerOverdue() ? 1 : 0);
            LocalDateTime saved = m.lastSaved();
            help(sb, "crowdwatch_seconds_since_save", "Seconds since the last save (-1 never)", "gauge");
            sample(
                    sb,
                    "crowdwatch_seconds_since_save",
                    saved == null ? -1 : WallTime.between(saved, m.now()).getSeconds());
        }
        help(sb, "crowdwatch_requests_total", "Requests answered by the server", "counter");
        sample(sb, "crowdwatch_requests_total", requests.get());
        return sb.toString();
    }

    // people, load and level of every area, and the people on site
    private void areaMetrics(StringBuilder sb) {
        int people = 0;
        help(sb, "crowdwatch_area_people", "People counted in an area now", "gauge");
        for (Area a : m.areaTree().inOrder()) {
            people += a.occupancy;
            sample(sb, "crowdwatch_area_people{area=\"" + a.id + "\"}", a.occupancy);
        }
        help(sb, "crowdwatch_area_percent", "Load of an area in percent of its capacity", "gauge");
        for (Area a : m.areaTree().inOrder()) sample(sb, "crowdwatch_area_percent{area=\"" + a.id + "\"}", a.percent());
        help(sb, "crowdwatch_area_level", "Crowd level: 0 LOW, 1 MODERATE, 2 HIGH, 3 CRITICAL", "gauge");
        for (Area a : m.areaTree().inOrder())
            sample(sb, "crowdwatch_area_level{area=\"" + a.id + "\"}", a.level.ordinal());
        help(sb, "crowdwatch_people_on_site", "People on site", "gauge");
        sample(sb, "crowdwatch_people_on_site", people);
    }

    // the HELP and TYPE lines of a metric
    private static void help(StringBuilder sb, String name, String help, String type) {
        sb.append("# HELP ")
                .append(name)
                .append(' ')
                .append(help)
                .append("\n# TYPE ")
                .append(name)
                .append(' ')
                .append(type)
                .append('\n');
    }

    // one sample line: the metric (with its labels) and the value
    private static void sample(StringBuilder sb, String metric, Object value) {
        sb.append(metric).append(' ').append(value).append('\n');
    }
}
