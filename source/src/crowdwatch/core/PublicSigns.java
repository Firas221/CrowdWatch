package crowdwatch.core;

import crowdwatch.ds.LinkedList;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.util.WallTime;
import java.time.LocalDateTime;

/**
 * Messages for the public screens and the PA: drafted by the rules and sent only after an officer approves, or
 * written and sent by an officer. A draft nobody decides on expires. The monitor holds its lock around every call.
 */
final class PublicSigns {
    private final CrowdMonitor m;
    private final LinkedList<AutoRules.Announcement> announcements = new LinkedList<>();
    private int nextAnnouncement = 1;

    PublicSigns(CrowdMonitor m) {
        this.m = m;
    }

    /** Forgets the messages (a new venue was loaded); the numbering goes on. */
    void reset() {
        announcements.clear();
    }

    /** Drafts a public message for an officer to approve (no duplicate of a pending draft about the same thing). */
    void draft(String ref, String text) {
        for (AutoRules.Announcement a : announcements) if (a.status.equals("PROPOSED") && a.ref.equals(ref)) return;
        AutoRules.Announcement a = new AutoRules.Announcement(nextAnnouncement++, m.now(), ref, text);
        announcements.addFirst(a);
        while (announcements.size() > AutoRules.MAX_ANNOUNCEMENTS) announcements.removeLast();
        m.alert(AlertKind.ANNOUNCE, "#" + a.id, "Public message drafted (#" + a.id + "), approve or reject: " + text);
    }

    /** Drafts a message again if it says something else than the last one about the same thing, which is out of date then. */
    void draftAgain(String ref, String text) {
        for (AutoRules.Announcement a : announcements) {
            if (!a.ref.equals(ref)) continue;
            if (a.text.equals(text)) return;
            break;
        }
        expireAbout(ref);
        draft(ref, text);
    }

    /** Puts back a draft that waited for a decision when it was saved; nobody is told again. */
    void restore(String ref, String text, LocalDateTime time) {
        announcements.addFirst(new AutoRules.Announcement(nextAnnouncement++, time, ref, text));
    }

    /** Expires drafts nobody decided on. */
    void expire(LocalDateTime t) {
        for (AutoRules.Announcement a : announcements)
            if (a.status.equals("PROPOSED")
                    && WallTime.between(a.time, t).toMinutes() >= AutoRules.ANNOUNCEMENT_MINUTES) {
                a.status = "EXPIRED";
                a.decided = t;
            }
    }

    /** The officer approves (sends) or rejects a drafted message. */
    Result decide(int id, boolean approve, String by) {
        AutoRules.Announcement a = null;
        for (AutoRules.Announcement x : announcements) if (x.id == id) a = x;
        if (a == null) return Result.fail("No public message #" + id + ".");
        if (!a.status.equals("PROPOSED")) return Result.fail("Message #" + id + " is already " + a.status + ".");
        Result in = m.officerCheckIn(by);
        if (!in.ok) return in;
        a.decidedBy = m.officer();
        a.decided = m.now();
        if (!approve) {
            a.status = "REJECTED";
            m.changed();
            return Result.ok("Message #" + id + " rejected.");
        }
        a.status = "SENT";
        send(a.text);
        m.alert(
                AlertKind.ANNOUNCE,
                "#" + a.id,
                "Public message #" + a.id + " approved by " + a.decidedBy + " and sent: " + a.text);
        m.changed();
        return Result.ok("Message #" + id + " sent to the public signs and PA.");
    }

    /** The officer sends a message of their own. */
    Result announce(String text, String by) {
        if (text == null || text.isBlank()) return Result.fail("Message text is required.");
        if (CrowdMonitor.tooLong("Message", text, 300) != null) return CrowdMonitor.tooLong("Message", text, 300);
        Result in = m.officerCheckIn(by);
        if (!in.ok) return in;
        AutoRules.Announcement a = new AutoRules.Announcement(nextAnnouncement++, m.now(), "officer", text.trim());
        a.status = "SENT";
        a.decidedBy = m.officer();
        a.decided = m.now();
        announcements.addFirst(a);
        send(a.text);
        m.alert(AlertKind.ANNOUNCE, "#" + a.id, "Public message by " + a.decidedBy + ": " + a.text);
        m.changed();
        return Result.ok("Message sent to the public signs and PA.");
    }

    /** Hands a public message to every channel (radio gateway, console relay) on the event thread. */
    private void send(String text) {
        m.announceToChannels(text);
    }

    /** @return drafts waiting for a decision, oldest first */
    AutoRules.Announcement[] pending() {
        LinkedList<AutoRules.Announcement> out = new LinkedList<>();
        for (AutoRules.Announcement a : announcements) if (a.status.equals("PROPOSED")) out.addFirst(a);
        return out.toArray(new AutoRules.Announcement[0]);
    }

    /** @return all announcements in memory, newest first */
    LinkedList<AutoRules.Announcement> all() {
        return announcements;
    }

    /** Expires the drafts about one thing (an area, a zone or an incident) that no longer apply. */
    void expireAbout(String ref) {
        expireAbout(ref, "");
    }

    /** The same, but only those that hold these words. */
    void expireAbout(String ref, String words) {
        for (AutoRules.Announcement an : announcements)
            if (an.status.equals("PROPOSED") && ref.equals(an.ref) && an.text.contains(words)) {
                an.status = "EXPIRED";
                an.decided = m.now();
            }
    }
}
