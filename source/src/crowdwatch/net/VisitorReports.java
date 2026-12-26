package crowdwatch.net;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.Result;
import crowdwatch.ds.AVLTree;
import crowdwatch.model.Area;
import crowdwatch.model.Category;
import crowdwatch.model.Incident;
import crowdwatch.net.ApiExtras.Reply;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.function.LongSupplier;

/**
 * Reports from visitors' phones (the public help page): how many may become incidents, and which.
 * <p>
 * Anybody can send a report without signing in, so there must be a limit; but behind the venue's own Wi-Fi a thousand
 * phones share one address, and an emergency is exactly when many people write at once. So a phone is known by a cookie,
 * the limits per address and for the venue are far higher, and a report over a limit is not turned away: it is shown to
 * the control room, which decides. Only a flood beyond that is refused. Whoever writes from an area that is being evacuated
 * is told to leave it, not to wait there.
 */
final class VisitorReports {
    /** Reports that become an incident at once, in {@link #MINUTES} minutes: from one phone ... */
    static final int PER_PHONE = 3;
    /** ... of one kind in one area (units are on their way there already) ... */
    static final int PER_PLACE = 4;
    /** ... from phones without a cookie behind one address, and from all phones behind it ... */
    static final int NO_COOKIE = 10, PER_ADDRESS = 40;
    /** ... and in the whole venue. */
    static final int PER_VENUE = 80;
    /** Reports over a limit that are shown to the control room: from one phone, and in all. */
    static final int SHOWN_PER_PHONE = 5, SHOWN = 100;

    static final int MINUTES = 10;
    static final String COOKIE = "cw_visitor";
    /** Marks a report from a visitor in the incident's details. */
    static final String MARK = "[visitor report] ";
    // the longest description and contact an incident takes
    private static final int DETAILS = 400 - MARK.length(), CONTACT = 120;

    private final CrowdMonitor m;
    private final LongSupplier millis;
    private final SecureRandom random = new SecureRandom();
    // what is counted -> {start of its ten minutes, reports}
    private final AVLTree<String, long[]> counts = new AVLTree<>();

    VisitorReports(CrowdMonitor m) {
        this(m, () -> System.nanoTime() / 1_000_000);
    }

    VisitorReports(CrowdMonitor m, LongSupplier millis) {
        this.m = m;
        this.millis = millis;
    }

    /** @return a new value for the cookie that tells one phone from another; it says nothing about its owner */
    String newPhone() {
        byte[] b = new byte[15];
        random.nextBytes(b);
        return Base64.getUrlEncoder().encodeToString(b);
    }

    /**
     * POST /api/public/report: "kind" (lost, found, medical or help), "area", "details", "contact" and "language".
     *
     * @param phone   the phone's cookie, or null
     * @param address where the request comes from
     */
    Reply report(AVLTree<String, String> q, String phone, String address) {
        String kind = q.search("kind") == null ? "help" : q.search("kind");
        String details = q.search("details") == null ? "" : q.search("details").trim();
        if (details.isEmpty()) return Reply.refuse(400, "Please describe what is needed.");
        String contact = cut(q.search("contact"), CONTACT), language = cut(q.search("language"), 40);
        try (var lockHeld = m.write()) {
            Area a = m.findArea(q.search("area"));
            if (a == null || a.restricted) return Reply.refuse(400, "Choose where you are.");
            return switch (admit(phone, address, kind + " " + a.id)) {
                case INCIDENT -> incident(kind, a, MARK + cut(details, DETAILS), contact, language);
                case SHOW -> {
                    m.visitorReport(a, kind, cut(details, DETAILS), contact);
                    yield thanks(a, false);
                }
                case REFUSE -> Reply.refuse(
                        429, "Too many reports at the moment: please ask a member of staff or call the emergency number.");
            };
        }
    }

    private static String cut(String s, int max) {
        if (s == null) return null;
        s = s.trim();
        return s.length() > max ? s.substring(0, max) : s;
    }

    private Reply incident(String kind, Area a, String text, String contact, String language) {
        int before = m.nextIncidentId();
        Result r = kind.equals("found")
                ? m.foundPerson(a.id, text, contact, "visitor")
                : m.reportIncident(category(kind).code, a.id, text, contact, language);
        if (!r.ok) return Reply.json(422, ApiServer.answer(false, r.message));
        Incident i = m.findIncident(before);
        return thanks(a, i == null || i.unitId != null);
    }

    // says that somebody is coming only if somebody was sent, and to stay only where people can stay
    private Reply thanks(Area a, boolean sent) {
        String told = sent
                ? "Thank you. Staff have been told and are on their way."
                : "Thank you. The control room has been told.";
        String leave = leave(m, a);
        if (leave == null) return Reply.json(200, ApiServer.answer(true, told + " Please stay where you are."));
        return Reply.json(
                200,
                ApiServer.answer(
                        true,
                        told + " " + leave
                                + (sent
                                        ? " If you cannot leave, wait for them."
                                        : " If you cannot leave, call the emergency number.")));
    }

    /** @return what people in an area do now because it is being evacuated or not safe, or null if they can stay there */
    static String leave(CrowdMonitor m, Area a) {
        if (a == null || !a.evacuating && !a.keepOut) return null;
        if (!a.evacuating) return "Please leave this area now and follow the staff.";
        String id = m.exitFor(a);
        Area exit = id == null || id.equals(a.id) ? null : m.findArea(id);
        return "This area is being evacuated: please leave it now" + (exit == null ? "" : " towards " + exit.name)
                + " and follow the staff. Do not use lifts.";
    }

    /**
     * @return the venue's category for a kind of report: the one with the matching skill. Without one, somebody who is
     *         unwell gets the most urgent category there is, and anything else the least urgent
     */
    private Category category(String kind) {
        String skill = kind.equals("lost") ? "lost-person" : kind.equals("medical") ? "first-aid" : null;
        Category best = null;
        for (Category c : m.categoryTree().inOrder()) {
            if (skill != null && skill.equalsIgnoreCase(c.skill)) return c;
            int order = best == null ? 0 : c.priority.compareTo(best.priority);
            if (best == null || (kind.equals("medical") ? order < 0 : order > 0)) best = c;
        }
        return best;
    }

    private enum Verdict {
        INCIDENT,
        SHOW,
        REFUSE
    }

    /** Counts a report and decides what becomes of it. */
    private Verdict admit(String phone, String address, String place) {
        boolean known = phone != null && phone.matches("[A-Za-z0-9_-]{20}");
        String who = known ? "phone " + phone : "no cookie " + address;
        if (counts.size() > 20_000) counts.clear();
        long[] mine = count(who), there = count("place " + place), from = count("address " + address), all = count("all");
        if (mine[1] < (known ? PER_PHONE : NO_COOKIE)
                && there[1] < PER_PLACE
                && from[1] < PER_ADDRESS
                && all[1] < PER_VENUE) {
            for (long[] c : new long[][] {mine, there, from, all}) c[1]++;
            return Verdict.INCIDENT;
        }
        long[] shown = count("shown"), mineShown = count("shown " + who);
        if (shown[1] >= SHOWN || mineShown[1] >= (known ? SHOWN_PER_PHONE : SHOWN)) return Verdict.REFUSE;
        shown[1]++;
        mineShown[1]++;
        return Verdict.SHOW;
    }

    private long[] count(String key) {
        long now = millis.getAsLong();
        long[] c = counts.search(key);
        if (c == null) counts.insert(key, c = new long[] {now, 0});
        else if (now - c[0] >= MINUTES * 60_000L) {
            c[0] = now;
            c[1] = 0;
        }
        return c;
    }
}
