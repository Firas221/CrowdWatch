package crowdwatch.fx;

import static crowdwatch.fx.Widgets.*;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.model.Alert;
import javafx.scene.Node;
import javafx.scene.control.*;
import javafx.scene.layout.*;

/** All alerts, the newest first, with a filter for their kind. */
final class AlertsScreen {
    private final FxApp app;
    private final VBox alertList = new VBox();
    private String alertFilter = "ALL";
    private final FlowPane alertFilters = new FlowPane(8, 8);

    AlertsScreen(FxApp app) {
        this.app = app;
    }

    private CrowdMonitor m() {
        return app.monitor();
    }

    /** Alerts: filter chips and the full alert list. */
    Node build() {
        for (String f : new String[] {
            "ALL", "CROWD", "TREND", "AUTO_DISPATCH", "SUPERVISION", "NO_ACK", "SOS", "EVACUATION", "SYSTEM"
        }) {
            Button b = new Button(f.equals("ALL") ? "All" : f.replace('_', ' '));
            b.getStyleClass().addAll("chip", "chip-neutral");
            b.setUserData(f);
            b.setOnAction(e -> {
                alertFilter = f;
                app.refresh();
            });
            alertFilters.getChildren().add(b);
        }
        ScrollPane sp = new ScrollPane(alertList);
        sp.setFitToWidth(true);
        sp.setPrefHeight(560);
        return card("All alerts (newest first)", alertFilters, sp);
    }

    /** Alert list with the current filter. */
    void refresh() {
        for (Node b : alertFilters.getChildren()) {
            b.getStyleClass().removeAll("chip-neutral", "chip-selected");
            b.getStyleClass().add(alertFilter.equals(b.getUserData()) ? "chip-selected" : "chip-neutral");
        }
        alertList.getChildren().clear();
        for (Alert a : m().alerts())
            if (alertFilter.equals("ALL") || a.kind.name().equals(alertFilter))
                alertList.getChildren().add(alertRow(a));
    }
}
