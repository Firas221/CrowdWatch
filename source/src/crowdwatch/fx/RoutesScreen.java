package crowdwatch.fx;

import static crowdwatch.fx.Widgets.*;

import crowdwatch.core.CrowdMonitor;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.scene.Node;
import javafx.scene.control.*;
import javafx.scene.layout.*;

/** The way from one area to another: the shortest walk and the one that avoids crowds. */
final class RoutesScreen {
    private final FxApp app;
    private final ComboBox<String> routeFrom = new ComboBox<>(), routeTo = new ComboBox<>();
    private final TextArea routeOut = new TextArea();

    RoutesScreen(FxApp app) {
        this.app = app;
    }

    private CrowdMonitor m() {
        return app.monitor();
    }

    /** Routes: shortest walk and crowd-aware route with the Dijkstra visit order. */
    Node build() {
        routeOut.setEditable(false);
        routeOut.getStyleClass().add("mono");
        routeOut.setPrefRowCount(20);
        Button go = button("Find route (Dijkstra)", "btn-primary", e -> {
            CrowdMonitor.Route plain = m().route(routeFrom.getValue(), routeTo.getValue(), false);
            CrowdMonitor.Route smart = m().route(routeFrom.getValue(), routeTo.getValue(), true);
            StringBuilder sb = new StringBuilder();
            sb.append("Shortest walk:      ")
                    .append(plain.found() ? plain.path + "  (" + plain.walk + " min)" : noRoute())
                    .append("\n\n");
            sb.append("Crowd-aware route:  ")
                    .append(
                            smart.found()
                                    ? smart.path + "  (" + smart.walk + " min, weighted cost " + smart.cost + ")"
                                    : noRoute())
                    .append("\n\n");
            sb.append(
                    "Crowd-aware cost = walk minutes x factor of the area entered (LOW 1, MODERATE 2, HIGH 4, CRITICAL 10).\n");
            sb.append(
                    "Restricted areas, an evacuation zone and blocked or dangerous places are never passed through.\n\nDijkstra visit order (min-heap):\n");
            for (String s : smart.visitOrder) sb.append("  ").append(s).append('\n');
            routeOut.setText(sb.toString());
        });
        FlowPane top = flow(new Label("From"), routeFrom, new Label("To"), routeTo, go);
        return card("Guidance for staff and signage", top, routeOut);
    }

    private String noRoute() {
        String danger = m().inTheWay(m().findArea(routeFrom.getValue()), m().findArea(routeTo.getValue()));
        return danger.isEmpty() ? "no route" : "no route that avoids " + danger;
    }

    /** Fills the choice of areas for a newly loaded venue. */
    void venueChanged(ObservableList<String> areas, String from, String to) {
        routeFrom.setItems(FXCollections.observableArrayList(areas));
        routeTo.setItems(FXCollections.observableArrayList(areas));
        routeFrom.setValue(from);
        routeTo.setValue(to);
    }
}
