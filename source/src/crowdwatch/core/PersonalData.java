package crowdwatch.core;

import crowdwatch.ds.LinkedList;
import crowdwatch.model.Alert;
import crowdwatch.model.HistoryEntry;
import crowdwatch.model.Incident;
import crowdwatch.model.Unit;
import crowdwatch.model.UnitMessage;
import java.time.LocalDateTime;

/**
 * Finds what the monitor holds about a person and erases it: when a personal-data incident is closed, and for a request
 * under data-protection law. The details of an incident are repeated in alerts, histories, the inboxes of the units'
 * phones, public messages and handover reports, so all of these are gone through. The monitor holds its lock around
 * every call.
 */
final class PersonalData {
    private final CrowdMonitor m;

    PersonalData(CrowdMonitor m) {
        this.m = m;
    }

    /** @return the texts that say who an incident is about: its details, its contact and the messages about it */
    PersonalText of(int id) {
        PersonalText person = new PersonalText(id, PersonalText.ERASED);
        Incident i = m.findIncident(id);
        if (i != null && !i.automatic) person.add(i.details).add(i.contact);
        for (Records.Message x : m.records.messages(null, id)) person.add(x.text);
        return person;
    }

    /** A personal-data incident was closed: its details and contact go, here and wherever they were repeated. */
    void forgetClosed(Incident i) {
        PersonalText person = new PersonalText(i.id, Incident.ERASED);
        if (!i.automatic) person.add(i.details).add(i.contact);
        i.details = Incident.ERASED;
        i.contact = Incident.ERASED;
        eraseRepeated(person, i.id);
    }

    /** Erases an incident's data on request, with the messages and photos about it. @return false if it is not in memory */
    boolean erase(int id, String by) {
        Incident i = m.findIncident(id);
        for (Records.Message x : m.records.messages(null, id)) {
            x.text = PersonalText.ERASED;
            x.photo = null;
        }
        if (i == null) return false;
        i.details = PersonalText.ERASED;
        i.contact = null;
        for (HistoryEntry e : i.history) e.text = PersonalText.withoutNote(e.text);
        i.history.addLast(new HistoryEntry(m.now(), "Personal data erased on request by " + by));
        return true;
    }

    /** Erases texts from everything that may repeat them. @return how many texts held one */
    int eraseRepeated(PersonalText person, int id) {
        int[] n = {0};
        String own = "I" + id;
        for (Alert a : m.alerts()) a.text = swap(a.text, person, own.equals(a.ref), n);
        for (Incident i : m.incidentTree().inOrder())
            for (HistoryEntry e : i.history) e.text = swap(e.text, person, i.id == id, n);
        for (Unit u : m.unitTree().inOrder()) {
            for (HistoryEntry e : u.history) e.text = swap(e.text, person, false, n);
            for (int k = 0; k < u.inbox.size(); k++) {
                UnitMessage x = u.inbox.get(k);
                x.text = swap(x.text, person, x.incidentId == id && id > 0, n);
            }
        }
        for (AutoRules.Announcement a : m.rules.announcements()) a.text = swap(a.text, person, own.equals(a.ref), n);
        for (String[] report : m.rules.handovers()) report[1] = swap(report[1], person, false, n);
        for (Records.Message x : m.records.allMessages()) x.text = swap(x.text, person, false, n);
        return n[0];
    }

    private static String swap(String text, PersonalText person, boolean own, int[] n) {
        String now = own ? person.eraseOwn(text) : person.erase(text);
        if (now == null || now.equals(text)) return text;
        n[0]++;
        return now;
    }

    /** Erases a text wherever it stands, also in the details and contacts of incidents. @return how many texts held it */
    int eraseText(String text) {
        PersonalText person = new PersonalText(0, PersonalText.ERASED).add(text);
        int[] n = {0};
        for (Incident i : m.incidentTree().inOrder()) {
            i.details = swap(i.details, person, true, n);
            i.contact = swap(i.contact, person, true, n);
        }
        return n[0] + eraseRepeated(person, 0);
    }

    /** @see CrowdMonitor#findText */
    LinkedList<String[]> find(String text) {
        PersonalText wanted = new PersonalText(0, "").add(text);
        LinkedList<String[]> out = new LinkedList<>();
        for (Alert a : m.alerts()) add(out, wanted, "alert", a.time, a.text);
        for (Incident i : m.incidentTree().inOrder())
            for (HistoryEntry e : i.history) add(out, wanted, "history of " + i, e.time, e.text);
        for (Unit u : m.unitTree().inOrder())
            for (HistoryEntry e : u.history) add(out, wanted, "history of " + u.id, e.time, e.text);
        for (Unit u : m.unitTree().inOrder())
            for (int k = 0; k < u.inbox.size(); k++)
                add(out, wanted, "phone of " + u.id, u.inbox.get(k).time, u.inbox.get(k).text);
        for (AutoRules.Announcement a : m.rules.announcements())
            add(out, wanted, "public message #" + a.id, a.time, a.text);
        return out;
    }

    private static void add(
            LinkedList<String[]> out, PersonalText wanted, String where, LocalDateTime time, String text) {
        if (wanted.in(text)) out.addLast(new String[] {where, time.withNano(0).toString(), text});
    }

    /**
     * A text for places that are kept but cannot be erased from later (log files, the audit log): the details and
     * contacts of the incidents in memory are replaced by the incident's number.
     */
    String hide(String text) {
        if (text == null) return null;
        for (Incident i : m.incidentTree().inOrder())
            // most texts name nobody, and there may be thousands of incidents: look first, then replace
            if (!i.automatic && (repeats(text, i.details) || repeats(text, i.contact)))
                text = new PersonalText(i.id, "(see " + i + ")").add(i.details).add(i.contact).erase(text);
        return text;
    }

    private static boolean repeats(String text, String words) {
        return words != null && words.length() > 1 && words.length() <= text.length() && text.contains(words);
    }
}
