package crowdwatch.net;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.PersonalText;
import crowdwatch.core.Records;
import crowdwatch.core.Result;
import crowdwatch.db.Database;
import crowdwatch.ds.AVLTree;
import crowdwatch.ds.LinkedList;
import crowdwatch.model.Incident;
import crowdwatch.net.ApiExtras.Reply;
import crowdwatch.util.Json;
import crowdwatch.util.Log;
import crowdwatch.util.LogFiles;
import crowdwatch.util.SafeFile;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.Locale;

/**
 * Data-protection requests (PDPL, GDPR): finds what CrowdWatch holds about a person, exports it and erases it. It looks
 * through the monitor (incidents, messages, alerts, histories, public messages), the database's archive and the text
 * files kept on the server. An answer that is not complete says so: "nothing found" while the archive could not be read
 * would be a wrong answer to a legal request.
 */
final class PrivacyApi {
    private final CrowdMonitor m;
    private final ApiServer server;

    PrivacyApi(CrowdMonitor m, ApiServer server) {
        this.m = m;
        this.server = server;
    }

    /** GET /api/privacy and /api/privacy/export: everything that contains the name, phone number or e-mail in "find". */
    Reply find(AVLTree<String, String> q, boolean export) {
        String find = q.search("find") == null ? "" : q.search("find").trim();
        if (find.length() < 3) return Reply.refuse(400, "search for at least 3 characters: a name, phone number or e-mail");
        String needle = find.toLowerCase(Locale.ROOT);
        int[] found = {0};
        Json j = new Json().object().put("find", find).array("incidents");
        try (var lockHeld = m.read()) {
            for (Incident i : m.incidentTree().inOrder())
                if (contains(i.details, needle) || contains(i.contact, needle))
                    hit(j, found, i.id, i.category.code, i.area.id, i.reported, i.details, i.contact, "current");
        }
        Database db = server.database();
        String incomplete = null;
        LinkedList<Object[]> lines = new LinkedList<>();
        if (db != null)
            try {
                for (Object[] r : db.archive().search(find))
                    hit(
                            j,
                            found,
                            (Integer) r[0],
                            (String) r[1],
                            (String) r[2],
                            (LocalDateTime) r[3],
                            (String) r[4],
                            (String) r[5],
                            "archive");
                lines = db.archive().searchLines(find);
            } catch (SQLException e) {
                Log.error("a personal-data search could not read the archive", e);
                incomplete = "the archive could not be searched: " + Database.explain(e);
            }
        j.end().array("messages");
        try (var lockHeld = m.read()) {
            for (Records.Message x : m.records.allMessages()) {
                if (!contains(x.text, needle)) continue;
                found[0]++;
                j.object()
                        .put("id", x.id)
                        .put("time", x.time.withNano(0).toString())
                        .put("unit", x.unit)
                        .put("incident", x.incident)
                        .put("text", x.text)
                        .put("photo", x.photo != null)
                        .end();
            }
        }
        j.end().array("elsewhere");
        for (String[] r : m.findText(find)) elsewhere(j, found, r[0], r[1], r[2]);
        for (Object[] r : lines)
            elsewhere(j, found, "archived history of I" + r[0], ((LocalDateTime) r[1]).withNano(0).toString(), (String) r[2]);
        String json = j.end().put("incomplete", incomplete).end().toString();
        Reply r = export
                ? Reply.text("application/json; charset=utf-8", json, "crowdwatch-personal-data.json")
                : Reply.json(200, json);
        return r.saying(found[0] + " place(s) found" + (incomplete == null ? "" : ", " + incomplete));
    }

    private static boolean contains(String s, String needle) {
        return s != null && s.toLowerCase(Locale.ROOT).contains(needle);
    }

    /** One incident found, current or archived. */
    private static void hit(
            Json j,
            int[] found,
            int id,
            String category,
            String area,
            LocalDateTime reported,
            String details,
            String contact,
            String where) {
        found[0]++;
        j.object()
                .put("id", id)
                .put("category", category)
                .put("area", area)
                .put("reported", reported == null ? null : reported.withNano(0).toString())
                .put("details", details)
                .put("contact", contact)
                .put("where", where)
                .end();
    }

    private static void elsewhere(Json j, int[] found, String where, String time, String text) {
        found[0]++;
        j.object().put("where", where).put("time", time).put("text", text).end();
    }

    /**
     * POST /api/privacy/erase: "ids" erases incidents (details, contact, notes, messages, photos and every text that
     * repeats them), "text" erases a name or number wherever it stands. The rest of each record stays for statistics.
     */
    Reply erase(AVLTree<String, String> q, Accounts.Who who) {
        String by = who == null ? "admin" : who.name;
        String ids = q.search("ids") == null ? "" : q.search("ids"), text = q.search("text");
        if (text != null && !text.isBlank() && text.trim().length() < 4)
            return Reply.refuse(400, "a text to erase everywhere needs at least 4 characters");
        Erasure e = new Erasure(by);
        for (String part : ids.split("[,\\s]+")) if (!part.isBlank()) e.incident(ApiServer.num(part));
        if (text != null && !text.isBlank()) e.text(text.trim());
        return Reply.ok(e.done(text != null && !text.isBlank()));
    }

    /** One request to erase: what was done, and what could not be. */
    private final class Erasure {
        private final String by;
        private final Database db = server.database();
        private final LinkedList<String> failed = new LinkedList<>();
        private int incidents, texts;

        Erasure(String by) {
            this.by = by;
        }

        void incident(int id) {
            PersonalText person = m.personalTexts(id);
            LinkedList<String> photos = new LinkedList<>();
            boolean known = false;
            if (db != null) attempt("the archive", () -> db.archive().addTexts(id, person));
            try (var lockHeld = m.write()) {
                for (Records.Message x : m.records.messages(null, id)) if (x.photo != null) photos.addLast(x.photo);
                known = m.erasePersonal(id, by, person);
            }
            boolean[] archived = {false};
            if (db != null) attempt("the archive", () -> archived[0] = db.archive().erase(id, person));
            for (String p : photos) attempt("a photo", () -> Files.deleteIfExists(server.photoFolder().resolve(p)));
            files(person);
            if (known || archived[0]) incidents++;
        }

        void text(String text) {
            texts += m.eraseText(text, by);
            if (db != null) attempt("the archive", () -> texts += db.archive().eraseText(text));
            files(new PersonalText(0, PersonalText.ERASED).add(text));
        }

        // log files and handover reports written before personal data was kept out of them
        private void files(PersonalText person) {
            Path data = server.dataFolder();
            if (data == null || person.isEmpty()) return;
            attempt("the log files", () -> texts += LogFiles.rewrite(data.resolve("logs"), person::erase));
            attempt("the handover reports", () -> {
                Path reports = data.resolve("reports").resolve(Database.safeName(m.venue().code));
                texts += SafeFile.rewrite(reports, "handover-*.txt", person::erase);
            });
        }

        /** Saves, so that the database holds nothing of it either, and says what was done. */
        Result done(boolean byText) {
            if (db != null && incidents + texts > 0) attempt("the database", () -> db.save(m));
            if (!failed.isEmpty())
                return Result.fail("NOT everything was erased, please try again: " + String.join("; ", failed.toArray(new String[0])));
            if (incidents + texts == 0)
                return Result.fail(byText ? "Nothing with that text was found." : "No incident found with those numbers.");
            return Result.ok((incidents > 0
                            ? "Personal data erased from " + incidents
                                    + " incident(s); the rest of each record stays for statistics."
                            : "Erased.")
                    + (texts > 0 ? " " + texts + " other text(s) that held it were cleaned too." : "")
                    + (db != null
                            ? " The daily backups still hold it until they are deleted, after " + Database.BACKUP_DAYS
                                    + " days."
                            : ""));
        }

        private void attempt(String what, Step step) {
            try {
                step.run();
            } catch (SQLException | IOException | RuntimeException e) {
                Log.error("erasing personal data failed for " + what, e);
                String why = what + " (" + (db == null ? Database.explain(e) : db.whyNot(e)) + ")";
                if (!failed.contains(why)) failed.addLast(why);
            }
        }
    }

    private interface Step {
        void run() throws SQLException, IOException;
    }
}
