package crowdwatch.db;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.ds.LinkedList;
import crowdwatch.model.*;
import java.time.LocalDateTime;

/**
 * A copy of everything the database stores, taken while the monitor is locked.
 * Each row is an array of column values in table order: Strings, Integers and Timestamps
 * (null where the column is empty). Strings are cut to their column length.
 */
final class Snapshot {
    final String code;
    final LinkedList<Object[]> venue = new LinkedList<>(),
            areas = new LinkedList<>(),
            units = new LinkedList<>(),
            skills = new LinkedList<>(),
            incidents = new LinkedList<>(),
            history = new LinkedList<>(),
            alerts = new LinkedList<>(),
            counters = new LinkedList<>(),
            state = new LinkedList<>(),
            inbox = new LinkedList<>(),
            archiveRows = new LinkedList<>(),
            archiveHistory = new LinkedList<>();
    // minute frames not saved yet, and the messages
    final LinkedList<crowdwatch.core.Records.Frame> frames;
    final LinkedList<Object[]> messages = new LinkedList<>();
    // personal data of archived incidents older than this many days is erased (0 = keep)
    final int retentionDays;
    final LocalDateTime now;

    // the caller holds the monitor's lock and took the incidents to archive and the new frames out of it
    Snapshot(
            CrowdMonitor m, LinkedList<Incident> archived, LinkedList<crowdwatch.core.Records.Frame> frames) {
        this.frames = frames;
        code = m.venue().code;
        retentionDays = m.venue().retentionDays;
        now = m.now();
        venue.addLast(new Object[] {1, Sql.fit(m.venue().code, 40), Sql.fit(m.venue().name, 120), m.venue().text});
        for (Area a : m.areaTree().inOrder())
            areas.addLast(new Object[] {
                Sql.fit(a.id, 40),
                a.occupancy,
                a.level.name(),
                a.source == null ? null : a.source.name(),
                Sql.ts(a.updated),
                a.evacuating ? 1 : 0,
                a.autoIncident,
                Sql.fit(a.rules(), 600)
            });
        for (Unit u : m.unitTree().inOrder()) {
            units.addLast(new Object[] {
                Sql.fit(u.id, 20), Sql.fit(u.name, 80), Sql.fit(u.area.id, 40), u.status.name(), Sql.fit(u.rules(), 600)
            });
            int k = 0;
            for (String sk : u.skills) skills.addLast(new Object[] {Sql.fit(u.id, 20), k++, Sql.fit(sk, 40)});
            addHistory("U", u.id, u.history);
            // the newest messages on its phone, which may name people: not longer than anybody could still need them
            for (k = 0; k < u.inbox.size(); k++) {
                UnitMessage x = u.inbox.get(k);
                if (x.time.isAfter(now.minusHours(crowdwatch.core.SavedState.INBOX_HOURS)))
                    inbox.addLast(new Object[] {
                        Sql.fit(u.id, 20), x.number, Sql.ts(x.time), x.kind.name(), x.incidentId, Sql.fit(x.sign, 40),
                        Sql.fit(x.text, Schema.INBOX_TEXT)
                    });
            }
        }
        for (crowdwatch.core.Records.Message x : m.records.allMessages())
            messages.addLast(new Object[] {
                x.id,
                Sql.ts(x.time),
                Sql.fit(x.unit, 20),
                x.fromUnit ? 1 : 0,
                Sql.fit(x.by, 40),
                x.incident,
                Sql.fit(x.text, 500),
                Sql.fit(x.photo, 80)
            });
        for (Incident i : archived) {
            archiveRows.addLast(incidentRow(m, i));
            int k = 0;
            for (HistoryEntry e : i.history)
                archiveHistory.addLast(new Object[] {"I", String.valueOf(i.id), k++, Sql.ts(e.time), Sql.fit(e.text, 400)});
        }
        for (Incident i : m.incidentTree().inOrder()) {
            incidents.addLast(incidentRow(m, i));
            addHistory("I", String.valueOf(i.id), i.history);
        }
        // seq is minus the alert's number, so the newest comes first and an alert keeps its row
        for (Alert a : m.alerts())
            alerts.addLast(new Object[] {
                (int) -a.number, Sql.ts(a.time), Sql.fit(a.kind.name(), 20), Sql.fit(a.ref, 40), Sql.fit(a.text, 400)
            });
        counters.addLast(new Object[] {"incident", m.nextIncidentId()});
        counters.addLast(new Object[] {"archived", m.archivedCount()});
        state.addLast(new Object[] {"automation", m.automation() ? "ON" : "OFF", null});
        long[] g = m.gateCounts();
        if (g[3] == 1) state.addLast(new Object[] {"gates", g[0] + "," + g[1] + "," + g[2], null});
        if (m.officer() != null)
            state.addLast(new Object[] {"officer", Sql.fit(m.officer(), 400), Sql.ts(m.officerCheckInTime())});
        for (Object[] e : m.saved().rows())
            state.addLast(new Object[] {Sql.fit((String) e[0], 40), Sql.fit((String) e[1], 400), Sql.ts((LocalDateTime) e[2])});
    }

    // one incidents (or incident_archive) row, columns in table order
    private static Object[] incidentRow(CrowdMonitor m, Incident i) {
        return new Object[] {
            i.id,
            Sql.fit(i.category.code, 40),
            i.priority.name(),
            Sql.fit(i.area.id, 40),
            Sql.fit(i.details, 400),
            Sql.fit(i.contact, 120),
            Sql.fit(i.language, 40),
            Sql.ts(i.reported),
            i.status.name(),
            Sql.fit(i.unitId, 20),
            Sql.ts(i.onScene),
            Sql.ts(i.resolved),
            queuePos(m, i),
            i.automatic ? 1 : 0,
            Sql.fit(i.reviewedBy, 40),
            Sql.ts(i.notified),
            Sql.ts(i.acknowledged),
            i.reminders,
            Sql.ts(i.foundAt),
            Sql.fit(i.foundWhere, 40),
            Sql.fit(i.foundBy, 40),
            i.searchMinutes,
            i.lostSteps,
            i.followUps,
            (i.waitHandled ? 1 : 0) + (i.sentAnyway ? 2 : 0) + (i.toldToGoOn ? 4 : 0)
        };
    }

    // one row per history line; type U = unit, I = incident
    private void addHistory(String type, String id, LinkedList<HistoryEntry> h) {
        int k = 0;
        for (HistoryEntry e : h)
            history.addLast(new Object[] {type, Sql.fit(id, 20), k++, Sql.ts(e.time), Sql.fit(e.text, 400)});
    }

    /** @return the incident's position in its waiting queue, or -1 if it is not waiting */
    private static int queuePos(CrowdMonitor m, Incident i) {
        int k = 0;
        for (Incident q : m.queue(i.priority)) {
            if (q == i) return k;
            k++;
        }
        return -1;
    }
}
