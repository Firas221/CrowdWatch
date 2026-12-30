package crowdwatch.core;

import crowdwatch.ds.AVLTree;
import crowdwatch.ds.LinkedList;
import crowdwatch.model.*;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.util.SafeFile;
import crowdwatch.util.WallTime;
import java.nio.file.Path;
import java.time.LocalDateTime;

/**
 * The handover report written at every shift change: the situation, open incidents, lost persons, units, decisions
 * awaited and the alerts since the last handover. Kept in memory (the last 20) and, with a report folder, as files.
 * The monitor holds its lock around every call.
 */
final class HandoverReport {
    /** Handover reports kept in memory. */
    static final int KEPT = 20;

    private final CrowdMonitor m;
    private final AutoRules rules;
    // handover reports {time, text}, newest first (at most KEPT)
    private final LinkedList<String[]> handovers = new LinkedList<>();
    // folder for handover report files, or null
    Path folder;
    // alerts counted for the next handover report start after this time
    private LocalDateTime lastHandover;

    HandoverReport(CrowdMonitor m, AutoRules rules) {
        this.m = m;
        this.rules = rules;
    }

    /** Forgets the reports (a new venue was loaded). */
    void reset() {
        handovers.clear();
        lastHandover = null;
    }

    /** Writes the report for a shift change at time t: kept in memory and, with a folder, as a file. @return the file name, or null */
    String atShiftChange(LocalDateTime t) {
        String text = text();
        handovers.addFirst(new String[] {t.withNano(0).toString(), text});
        while (handovers.size() > KEPT) handovers.removeLast();
        lastHandover = t;
        return write(t, text);
    }

    /** Writes a report to the report folder. @return the file name, or null */
    private String write(LocalDateTime t, String text) {
        if (folder == null) return null;
        try {
            Path f = folder.resolve("handover-" + t.toLocalDate() + "-"
                    + String.format("%02d%02d", t.getHour(), t.getMinute()) + ".txt");
            SafeFile.write(f, text);
            return f.getFileName().toString();
        } catch (Exception e) {
            m.alert(AlertKind.SYSTEM, "handover", "Handover report not written: " + e.getMessage());
            return null;
        }
    }

    /** @return the handover report for now: situation, open incidents, lost persons, units, alerts since the last handover */
    String text() {
        LocalDateTime t = m.now();
        StringBuilder sb = new StringBuilder();
        sb.append("CROWDWATCH HANDOVER REPORT - ")
                .append(m.venueName())
                .append(" - ")
                .append(t.toLocalDate())
                .append(' ')
                .append(t.toLocalTime().withNano(0))
                .append("\n\n");
        sb.append(m.summary()).append("\n\n");
        reportHotAreas(sb);
        reportCountCheck(sb);
        reportSensors(sb);
        reportOpenIncidents(sb, t);
        reportLostPersons(sb, t);
        reportUnits(sb);
        reportAwaitingDecisions(sb);
        reportAlertCounts(sb);
        return sb.toString();
    }

    /** Handover report section: areas at HIGH or CRITICAL, with held flows. */
    private void reportHotAreas(StringBuilder sb) {
        sb.append("AREAS AT HIGH OR CRITICAL\n");
        int hot = 0;
        for (Area a : m.areasByLoad()) {
            if (a.level.compareTo(CrowdMonitor.ALERT_LEVEL) < 0) continue;
            hot++;
            sb.append("  ")
                    .append(a.id)
                    .append("  ")
                    .append(a.percent())
                    .append("%  ")
                    .append(a.level)
                    .append(a.flowHeld ? "  flow held" : "")
                    .append('\n');
        }
        if (hot == 0) sb.append("  none\n");
    }

    /** Handover report section: the gate count check, if gates are counted. */
    private void reportCountCheck(StringBuilder sb) {
        long[] cc = m.countCheck();
        if (cc != null)
            sb.append("\nCOUNT CHECK: areas ")
                    .append(cc[1])
                    .append(", gates ")
                    .append(cc[0])
                    .append(", difference ")
                    .append(cc[2])
                    .append('\n');
    }

    /** Handover report section: sensors that are silent or suspect. */
    private void reportSensors(StringBuilder sb) {
        sb.append("\nSENSORS\n");
        int bad = 0;
        for (Area a : m.areaTree().inOrder()) {
            if (a.staleSince == null && a.suspect == null) continue;
            bad++;
            sb.append("  ")
                    .append(a.id)
                    .append(
                            a.staleSince != null
                                    ? "  no data since "
                                            + a.lastSensor.toLocalTime().withNano(0)
                                    : "")
                    .append(a.suspect != null ? "  suspect: " + a.suspect : "")
                    .append('\n');
        }
        if (bad == 0) sb.append("  all reporting\n");
    }

    /** Handover report section: open incidents, most urgent first. */
    private void reportOpenIncidents(StringBuilder sb, LocalDateTime t) {
        sb.append("\nOPEN INCIDENTS (most urgent first)\n");
        Incident[] open = m.openIncidentsByPriority();
        for (Incident i : open)
            sb.append("  ")
                    .append(i)
                    .append("  ")
                    .append(i.priority)
                    .append("  ")
                    .append(i.category.label)
                    .append(" at ")
                    .append(i.area.id)
                    .append("  ")
                    .append(i.status)
                    .append(i.unitId == null ? "" : " (" + i.unitId + ")")
                    .append("  open ")
                    .append(i.minutesOpen(t))
                    .append(" min")
                    .append(i.automatic && i.reviewedBy == null ? "  NEEDS REVIEW" : "")
                    .append('\n');
        if (open.length == 0) sb.append("  none\n");
    }

    /** Handover report section: lost persons, missing or found. */
    private void reportLostPersons(StringBuilder sb, LocalDateTime t) {
        sb.append("\nLOST PERSONS\n");
        Incident[] lost = rules.lostCases();
        for (Incident i : lost)
            sb.append("  ")
                    .append(i)
                    .append("  ")
                    .append(
                            i.foundAt != null
                                    ? "FOUND at " + i.foundWhere + ", to be reunited"
                                    : "MISSING " + i.minutesOpen(t) + " min, last seen " + i.area.id)
                    .append('\n');
        if (lost.length == 0) sb.append("  none\n");
    }

    /** Handover report section: every unit, its status and task. */
    private void reportUnits(StringBuilder sb) {
        sb.append("\nUNITS\n");
        for (Unit u : m.unitsSorted()) {
            Incident task = m.activeIncident(u.id);
            sb.append("  ")
                    .append(u.id)
                    .append("  ")
                    .append(u.status)
                    .append(" at ")
                    .append(u.area.id)
                    .append(u.shift != null ? "  shift " + u.shift : "")
                    .append(task != null ? "  on " + task : "")
                    .append(u.call() != null ? "  CALLED FOR HELP: " + u.call() : "")
                    .append('\n');
        }
    }

    /** Handover report section: evacuations in progress and proposed, messages awaiting approval, scheduled peaks. */
    private void reportAwaitingDecisions(StringBuilder sb) {
        for (String[] z : m.evacuationZones())
            sb.append("\nEVACUATION IN PROGRESS: ")
                    .append(z[0])
                    .append(", ordered by ")
                    .append(z[1])
                    .append(" at ")
                    .append(z[2])
                    .append('\n');
        for (String[] proposal : m.proposals())
            sb.append("\nEVACUATION PROPOSED for ")
                    .append(proposal[0])
                    .append(": ")
                    .append(proposal[1])
                    .append(" - awaiting a decision\n");
        AutoRules.Announcement[] p = rules.pending();
        if (p.length > 0) {
            sb.append("\nPUBLIC MESSAGES AWAITING APPROVAL\n");
            for (AutoRules.Announcement a : p)
                // the report is kept as a file: persons are named by their incident, not described
                sb.append("  #").append(a.id).append("  ").append(m.hidePersonal(a.text)).append('\n');
        }
        LinkedList<String> ev = rules.activeEvents();
        if (!ev.isEmpty())
            sb.append("\nSCHEDULED PEAKS NOW: ").append(AutoRules.join(ev)).append('\n');
    }

    /** Handover report section: alerts since the last handover, counted by kind. */
    private void reportAlertCounts(StringBuilder sb) {
        AVLTree<String, Integer> kinds = new AVLTree<>();
        int total = 0;
        for (Alert a : m.alerts()) {
            if (lastHandover != null && !WallTime.after(a.time, lastHandover)) break;
            Integer n = kinds.search(a.kind.name());
            kinds.insert(a.kind.name(), n == null ? 1 : n + 1);
            total++;
        }
        sb.append("\nALERTS ")
                .append(
                        lastHandover == null
                                ? "IN MEMORY"
                                : "SINCE " + lastHandover.toLocalTime().withNano(0))
                .append(": ")
                .append(total);
        for (String k : kinds.keysInOrder())
            sb.append("  ").append(k).append(' ').append(kinds.search(k));
        sb.append('\n');
    }

    /** @return handover reports written at shift changes, newest first */
    LinkedList<String[]> all() {
        return handovers;
    }
}
