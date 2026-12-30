package crowdwatch.fx;

import static crowdwatch.fx.Widgets.*;

import crowdwatch.core.ConsoleRelay;
import crowdwatch.core.CrowdMonitor;
import crowdwatch.model.Enums.UnitStatus;
import crowdwatch.model.HistoryEntry;
import crowdwatch.model.Incident;
import crowdwatch.model.Unit;
import crowdwatch.util.WallTime;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.*;
import javafx.scene.layout.*;

/** The units and scouts: a card for each with its status, task and device, and what can be done with the chosen one. */
final class UnitsScreen {
    private final FxApp app;

    /** One unit row, a copy taken under the monitor's lock. */
    record UnitRow(
            String id,
            String name,
            String area,
            String status,
            String task,
            String skills,
            String device,
            boolean online) {}

    private static final String CALLED = "CALLED FOR HELP";

    private final FlowPane unitCards = new FlowPane(12, 12);
    private final ComboBox<String> moveTo = new ComboBox<>();
    private final TextArea unitHistory = new TextArea();
    private String selectedUnit;

    UnitsScreen(FxApp app) {
        this.app = app;
    }

    private CrowdMonitor m() {
        return app.monitor();
    }

    /** Units: a card per unit with status, task and device state; actions for the chosen unit. */
    Node build() {
        CheckBox approved = new CheckBox("Supervisor approved (restricted areas)");
        approved.setMinWidth(Region.USE_PREF_SIZE);
        Button move = button(
                "Move",
                "btn",
                e -> app.act(m().moveUnit(selectedUnit, moveTo.getValue(), approved.isSelected() ? app.approver() : null)));
        Button avail = button("Set AVAILABLE", "btn", e -> app.act(m().setUnitStatus(selectedUnit, UnitStatus.AVAILABLE)));
        Button off = button("Set OFF DUTY", "btn", e -> app.act(m().setUnitStatus(selectedUnit, UnitStatus.OFF_DUTY)));
        Button add = button("Add unit...", "btn", e -> addUnitDialog());
        unitHistory.setEditable(false);
        unitHistory.setPrefRowCount(8);
        unitHistory.getStyleClass().add("mono");
        GridPane form = grid();
        form.addRow(0, new Label("Move to"), flow(moveTo, move));
        form.addRow(1, new Label(""), approved);
        form.addRow(2, new Label("Status"), flow(avail, off));
        form.addRow(3, new Label(""), add);
        VBox side = card("Selected unit", form, unitHistory);
        side.setPrefWidth(420);
        side.setMinWidth(360);
        unitCards.setPrefWrapLength(620);
        unitCards.setAlignment(Pos.TOP_LEFT);
        unitCards.setRowValignment(javafx.geometry.VPos.TOP);
        HBox.setHgrow(unitCards, javafx.scene.layout.Priority.ALWAYS);
        side.setMaxHeight(Region.USE_PREF_SIZE);
        return new SideBySide(860, unitCards, side);
    }

    /** Dialog to add a unit. */
    private void addUnitDialog() {
        Dialog<ButtonType> d = new Dialog<>();
        d.setTitle("Add unit");
        d.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
        TextField id = new TextField(), name = new TextField(), skills = new TextField();
        ComboBox<String> area = app.areaChooser("Choose the place");
        needs(d, ButtonType.OK, area);
        GridPane g = grid();
        g.addRow(0, new Label("Unit ID"), id);
        g.addRow(1, new Label("Name"), name);
        g.addRow(2, new Label("Area"), area);
        g.addRow(3, new Label("Skills and languages"), skills);
        d.getDialogPane().setContent(g);
        if (d.showAndWait().orElse(ButtonType.CANCEL) == ButtonType.OK)
            app.act(m().addUnit(
                    id.getText(),
                    name.getText(),
                    area.getValue(),
                    skills.getText().split(",")));
    }

    /** Unit cards and the chosen unit's history. */
    void refresh() {
        unitCards.getChildren().clear();
        for (UnitRow u : rows()) {
            Label name = new Label(u.id() + " - " + u.name());
            name.setStyle("-fx-font-weight: bold");
            Region gap = new Region();
            HBox.setHgrow(gap, javafx.scene.layout.Priority.ALWAYS);
            Label dev = new Label(u.device());
            dev.getStyleClass().add("pill");
            dev.getStyleClass().add(u.online() ? "lvl-LOW" : "lvl-CRITICAL");
            VBox body = new VBox(
                    6,
                    new HBox(
                            8,
                            name,
                            gap,
                            pill(
                                    u.status(),
                                    u.status().equals("AVAILABLE")
                                            ? "LOW"
                                            : u.status().equals("UNREACHABLE") || u.status().equals(CALLED)
                                                    ? "CRITICAL"
                                                    : u.status().equals("OFF_DUTY") ? "GRAY" : "NORMAL")),
                    sub("At " + u.area()),
                    wrap(u.task()),
                    dev,
                    sub(u.skills()));
            body.getStyleClass().add("kpi");
            body.setPrefWidth(290);
            body.setMaxHeight(Region.USE_PREF_SIZE);
            if (u.id().equals(selectedUnit)) body.setStyle("-fx-border-color: -cw-accent; -fx-border-width: 2");
            body.setOnMouseClicked(e -> {
                selectedUnit = u.id();
                app.refresh();
            });
            unitCards.getChildren().add(body);
        }
        Unit su = selectedUnit == null ? null : m().findUnit(selectedUnit);
        if (su == null) {
            unitHistory.setText("Select a unit card.");
            return;
        }
        StringBuilder sb = new StringBuilder(su.id + " " + su.name + "\nMessages to the device (newest first):\n");
        for (int k = su.inbox.size() - 1; k >= 0; k--)
            sb.append("  ").append(su.inbox.get(k)).append('\n');
        sb.append("\nHistory:\n");
        for (HistoryEntry h : su.history) sb.append("  ").append(h).append('\n');
        unitHistory.setText(sb.toString());
    }

    /** @return unit rows sorted by status, sector and ID */
    private UnitRow[] rows() {
        Unit[] us = m().unitsSorted();
        UnitRow[] out = new UnitRow[us.length];
        java.time.LocalDateTime now = m().now();
        for (int k = 0; k < us.length; k++) {
            Unit u = us[k];
            Incident t = m().activeIncident(u.id), call = u.call();
            boolean online = u.phoneSeen != null
                    && WallTime.between(u.phoneSeen, now).getSeconds() < ConsoleRelay.DEVICE_ONLINE_SECONDS;
            String task =
                    t == null ? "No task" : t + " " + t.category.label + " at " + t.area.id + " - " + m().device(t);
            if (call != null)
                task = call + " SOS: gets no other task until it is closed" + (t == null ? "" : "\n" + task);
            if (u.reinforcing != null)
                task = "REINFORCING " + u.reinforcing + (u.home != null ? " (returns to " + u.home + ")" : "")
                        + (t == null ? "" : " - " + task);
            out[k] = new UnitRow(
                    u.id,
                    u.name,
                    u.area.id,
                    call == null ? u.status.name() : CALLED,
                    task,
                    u.skillList(),
                    online
                            ? "Device online"
                            : u.phoneSeen == null
                                    ? "No device seen - use radio"
                                    : "Phone silent for " + m().phoneMinutes(u) + " min - use radio",
                    online);
        }
        return out;
    }

    /** Fills the choice of areas for a newly loaded venue. */
    void venueChanged(ObservableList<String> areas) {
        moveTo.setItems(FXCollections.observableArrayList(areas));
        moveTo.setValue(null);
    }

    /** Chooses a unit. */
    void choose(String unitId) {
        selectedUnit = unitId;
    }
}
