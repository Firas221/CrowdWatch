package crowdwatch.fx;

import static crowdwatch.fx.Widgets.*;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.model.HistoryEntry;
import java.io.File;
import java.nio.file.Files;
import java.util.Locale;
import javafx.scene.Node;
import javafx.scene.control.*;
import javafx.scene.layout.*;

/** The reports, which can be exported to a text file, and the live view of the data structures behind the program. */
final class ReportsScreen {
    private final FxApp app;
    private final TextArea reportOut = new TextArea(), dsOut = new TextArea();

    ReportsScreen(FxApp app) {
        this.app = app;
    }

    private CrowdMonitor m() {
        return app.monitor();
    }

    /** Reports made with merge sort, and export to a text file. */
    Node build() {
        reportOut.setEditable(false);
        reportOut.getStyleClass().add("mono");
        reportOut.setPrefRowCount(24);
        Button a = button(
                "Open incidents by priority",
                "btn",
                e -> report(
                        "OPEN INCIDENTS - priority, then longest waiting first", () -> ScreenTexts.openIncidents(m())));
        Button b = button(
                "Areas by crowd load",
                "btn",
                e -> report("AREAS - highest level and occupancy first", () -> ScreenTexts.areasByLoad(m())));
        Button c = button("Units", "btn", e -> report("UNITS - status, sector, ID", () -> ScreenTexts.units(m())));
        Button d = button(
                "Incident log",
                "btn",
                e -> report(
                        "INCIDENT LOG - by time reported (last 24 hours; older ones are archived)",
                        () -> ScreenTexts.incidentLog(m())));
        Button x = button("Export to text file...", "btn-primary", e -> {
            File f = app.files.save(app.stage(), m().venue().code + "-report.txt");
            if (f == null) return;
            try {
                Files.writeString(f.toPath(), reportOut.getText());
                app.say("Report saved to " + f);
            } catch (Exception ex) {
                app.say("Not saved: " + ex.getMessage());
            }
        });
        Button h = button("Handover report", "btn", e -> {
            try (var lockHeld = m().write()) {
                reportOut.setText(m().handoverReport());
            }
        });
        Button rc = button("Reset count check", "btn", e -> {
            if (app.confirm(
                    "Reset the count check? Only after a full recount: the total now becomes the new starting point."))
                app.act(app.asOfficer(() -> m().resetCountCheck(app.officer())));
        });
        return card("Reports (sorted with merge sort)", new FlowPane(8, 8, a, b, c, d, h, rc, x), reportOut);
    }

    /** Fills a report under the monitor's lock. */
    private void report(String title, java.util.function.Supplier<String> body) {
        try (var lockHeld = m().write()) {
            reportOut.setText(m().venueName().toUpperCase(Locale.ROOT) + " - " + title + "\nGenerated "
                    + m().now().format(HistoryEntry.FORMAT) + "\n\n" + body.get());
        }
    }

    /** Data structures: the live AVL trees, cache, buffers, queues, graph, a heap demo and a merge-sort trace. */
    Node buildStructures() {
        dsOut.setEditable(false);
        dsOut.getStyleClass().add("mono");
        dsOut.setPrefRowCount(26);
        Button avl = button("AVL trees", "btn", e -> ds(() -> ScreenTexts.avlTrees(m())));
        Button cache = button("Distance cache and trends", "btn", e -> ds(() -> ScreenTexts.cacheAndTrends(m())));
        Button queues = button("Queues", "btn", e -> ds(() -> ScreenTexts.queues(m())));
        Button graph = button("Area graph", "btn", e -> ds(() -> ScreenTexts.graph(m())));
        Button heap = button("Min-heap demo", "btn", e -> ds(() -> ScreenTexts.heapDemo(m())));
        Button merge = button("Merge-sort trace", "btn", e -> ds(() -> ScreenTexts.mergeTrace(m())));
        return card(
                "Data structures at work (live data)",
                new FlowPane(8, 8, avl, cache, queues, graph, heap, merge),
                dsOut);
    }

    /** Fills the data-structure view under the monitor's lock. */
    private void ds(java.util.function.Supplier<String> body) {
        try (var lockHeld = m().write()) {
            dsOut.setText(body.get());
        }
    }
}
