package crowdwatch.fx;

import static crowdwatch.fx.Widgets.*;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.Result;
import crowdwatch.model.*;
import javafx.geometry.Insets;
import javafx.scene.Node;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.scene.paint.Color;

/**
 * The incident details panel of the desktop console: a coloured head, tags, facts with the unit's
 * route, the commands that apply, and the incident's timeline.
 */
final class IncidentDrawer {
    private final FxApp app;
    /** The panel itself, shown over the right edge of the window. */
    final VBox pane = new VBox();
    // the incident to show, or null; the one that is drawn, and the part of it that scrolls
    private Integer selected, drawn;
    private ScrollPane body;

    IncidentDrawer(FxApp app) {
        this.app = app;
    }

    private CrowdMonitor m() {
        return app.monitor();
    }

    /** Opens the panel for an incident. */
    void open(int num) {
        selected = num;
        drawn = null; // read from the top
        pane.setVisible(true);
        refresh();
    }

    /**
     * Fills the details panel from the selected incident (under the monitor's lock). While it is the same incident, somebody
     * who reads its history or works with the keyboard stays where they are.
     */
    void refresh() {
        if (selected == null || !pane.isVisible()) return;
        try (var lockHeld = m().write()) {
            Incident i = m().findIncident(selected);
            Button close = button("Close", "btn", e -> {
                pane.setVisible(false);
                selected = null;
            });
            close.setMinWidth(Region.USE_PREF_SIZE);
            if (i == null) {
                Redraw.put(pane, new Label("I" + selected + " is no longer in memory (archived)."), close);
                return;
            }
            VBox headBox = head(i, close);
            FlowPane tags = tags(i);
            GridPane facts = facts(i);
            VBox hist = timeline(i);
            FlowPane actions = actions(i);
            VBox inner = new VBox(12, tags, facts, actions, sectionLabel("Timeline"), hist);
            if (m().stopped(i) != null) inner.getChildren().add(0, decision(i));
            if (m().nobodySent(i) != null)
                inner.getChildren().add(0, toDecide("NOBODY IS SENT to " + i.area.id, wrap(m().nobodySent(i) + ".")));
            inner.setPadding(new Insets(16, 18, 18, 18));
            ScrollPane sp = new ScrollPane(inner);
            sp.setFitToWidth(true);
            VBox.setVgrow(sp, javafx.scene.layout.Priority.ALWAYS);
            boolean same = selected.equals(drawn);
            double read = same ? body.getVvalue() : 0;
            String button = same ? Redraw.focused(pane) : null;
            drawn = selected;
            if (!Redraw.put(pane, headBox, sp)) {
                body.setVvalue(read);
                return;
            }
            body = sp;
            pane.applyCss();
            pane.layout(); // before that it cannot scroll, and its buttons cannot be found
            sp.setVvalue(read);
            Redraw.focus(pane, button);
        }
    }

    /** The drawer's coloured head: number, priority, what and where, status, and the close button. */
    private VBox head(Incident i, Button close) {
        Label kicker = new Label("I" + i.id + " - " + i.priority + (i.automatic ? " - AUTOMATIC" : ""));
        kicker.setStyle("-fx-text-fill: white; -fx-font-size: 12px; -fx-font-weight: bold; -fx-opacity: 0.9;");
        Label head = new Label(i.category.label + " at " + i.area.id);
        head.setStyle("-fx-text-fill: white; -fx-font-size: 19px; -fx-font-weight: bold;");
        head.setWrapText(true);
        Label state = new Label(i.status + (i.unitId == null ? "" : " - " + i.unitId) + " - " + m().device(i));
        state.setStyle("-fx-text-fill: white; -fx-font-size: 13px;");
        state.setWrapText(true);
        close.getStyleClass().setAll("drawer-close");
        close.setText("x");
        Region gap = new Region();
        HBox.setHgrow(gap, javafx.scene.layout.Priority.ALWAYS);
        Color pc = Vivid.color(priorityClass(i.priority));
        VBox headBox = new VBox(4, new HBox(8, kicker, gap, close), head, state);
        headBox.setStyle("-fx-background-color: linear-gradient(to bottom right, " + Vivid.hex(pc) + ", "
                + Vivid.rgba(pc, 0.6) + "); -fx-padding: 16 18 16 18; -fx-background-radius: 0;");
        return headBox;
    }

    /** Priority, status and automatic-dispatch tags. */
    private FlowPane tags(Incident i) {
        FlowPane tags = new FlowPane(
                6,
                6,
                pill(i.priority.name(), priorityClass(i.priority)),
                pill(i.status.name(), "GRAY"));
        if (i.automatic)
            tags.getChildren()
                    .add(pill(
                            i.reviewedBy == null
                                    ? "AUTOMATIC - needs review"
                                    : "AUTOMATIC - reviewed by " + i.reviewedBy,
                            "MODERATE"));
        return tags;
    }

    /** Area, unit, time reported, device, details, and the unit's route there. */
    private GridPane facts(Incident i) {
        GridPane facts = grid();
        ColumnConstraints keys = new ColumnConstraints(76);
        ColumnConstraints vals = new ColumnConstraints();
        vals.setHgrow(javafx.scene.layout.Priority.ALWAYS);
        facts.getColumnConstraints().addAll(keys, vals);
        facts.addRow(0, sub("Area"), new Label(i.area.id + " - " + i.area.name));
        facts.addRow(1, sub("Unit"), new Label(i.unitId == null ? "none yet (waiting in queue)" : i.unitId));
        facts.addRow(2, sub("Reported"), new Label(i.reported.format(HistoryEntry.FORMAT)));
        facts.addRow(3, sub("Device"), new Label(m().device(i)));
        facts.addRow(4, sub("Details"), wrap(i.details.isEmpty() ? "-" : i.details));
        if (i.unitId != null) {
            Unit u = m().findUnit(i.unitId);
            facts.addRow(
                    5,
                    sub("Route"),
                    wrap(u == null ? "-" : u.area == i.area ? "the unit is there" : m().way(u.area, i.area)));
        }
        return facts;
    }

    /** The unit was told to stop before a dangerous area: why, and the two answers. */
    private VBox decision(Incident i) {
        int id = i.id;
        String unit = i.unitId, area = i.area.id, why = m().stopped(i);
        Button in = button("Send " + unit + " in", "btn-danger", e -> {
            if (app.confirm("Send " + unit + " into " + area + "?\n" + why
                    + ". It goes in as soon as it reads this, although nobody is sent there otherwise."))
                app.act(m().ifStill(why, () -> m().stopped(i), () -> m().decideStopped(id, true)));
        });
        Button back = button("Call " + unit + " back", "btn", e -> app.act(m().decideStopped(id, false)));
        return toDecide(
                unit + " waits before " + area,
                wrap(why + "."),
                wrap("Somebody may be in danger there. Ask the unit what it sees, and the emergency services; then decide."),
                flow(in, back));
    }

    private static VBox toDecide(String title, Node... rest) {
        Label head = new Label(title);
        head.setStyle("-fx-font-size: 16px; -fx-font-weight: bold;");
        head.setWrapText(true);
        VBox box = new VBox(8, head);
        box.getChildren().addAll(rest);
        box.setStyle("-fx-border-color: " + Vivid.hex(Vivid.color("CRITICAL")) + "; -fx-border-width: 2; -fx-border-radius: 10; "
                + "-fx-padding: 12;");
        return box;
    }

    /** The incident's history as a timeline, the latest entry in green. */
    private VBox timeline(Incident i) {
        VBox hist = new VBox(0);
        hist.getStyleClass().add("timeline");
        int left = i.history.size();
        for (HistoryEntry h : i.history) {
            javafx.scene.shape.Circle dot =
                    new javafx.scene.shape.Circle(6, --left == 0 ? Vivid.color("LOW") : Color.web("#2F7CF6"));
            dot.setTranslateX(-7);
            Label t = new Label(h.time.format(HistoryEntry.FORMAT));
            t.getStyleClass().add("sub");
            HBox item = new HBox(6, dot, new VBox(1, t, wrap(h.text)));
            item.setPadding(new Insets(0, 0, 10, 0));
            hist.getChildren().add(item);
        }
        return hist;
    }

    /** Review, radio acknowledgement, on scene, reassign, escalate and resolve, as they apply. */
    private FlowPane actions(Incident i) {
        FlowPane actions = new FlowPane(6, 6);
        int id = i.id;
        if (i.automatic && i.reviewedBy == null && i.open())
            actions.getChildren()
                    .addAll(
                            button(
                                    "Confirm dispatch",
                                    "btn-primary",
                                    e -> app.act(app.asOfficer(() -> m().review(id, app.officer(), true, "")))),
                            button(
                                    "False alarm",
                                    "btn",
                                    e -> app.act(app.asOfficer(() -> m().review(id, app.officer(), false, "")))));
        if (i.open())
            actions.getChildren()
                    .addAll(
                            acknowledged(i),
                            button("On scene", "btn", e -> app.act(m().confirmOnScene(id))),
                            button("Reassign...", "btn", e -> reassignDialog(id)),
                            button("Escalate", "btn", e -> app.act(m().escalate(id))),
                            button("Resolve...", "btn-primary", e -> resolveDialog(id)));
        if (i.open() && m().isCall(i) && m().sosCaller(i) == null)
            actions.getChildren().add(button("A unit needs help itself...", "btn", e -> callerDialog(id)));
        return actions;
    }

    /** One of the units had called for this help by radio, and nobody had written down which: it is not sent to itself then. */
    private void callerDialog(int id) {
        ComboBox<String> who = app.callerChooser();
        Dialog<ButtonType> d = new Dialog<>();
        d.setTitle("I" + id);
        d.setHeaderText("Did one of your units call for help itself?");
        d.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
        d.getDialogPane().setContent(who);
        if (d.showAndWait().orElse(ButtonType.CANCEL) == ButtonType.OK && FxApp.caller(who) != null)
            app.act(m().sosCaller(id, FxApp.caller(who)));
    }

    /**
     * The unit has said by radio that it has understood. That counts for the order that stands here: it may have been told to
     * stop since, and nobody has read that out yet.
     */
    private Button acknowledged(Incident i) {
        int id = i.id;
        String read = m().orderSign(i);
        Button b = button("Acknowledged by radio", "btn", e -> {
            Incident x = m().findIncident(id);
            app.act(x == null || x.unitId == null ? Result.fail("No unit assigned.") : m().acknowledge(x.unitId, read));
        });
        b.getStyleClass().add("order-" + read); // another order looks different, so the button is not kept (see Redraw.put)
        return b;
    }

    /** Dialog to hand an incident to another unit: the free ones with the skill, nearest first. */
    private void reassignDialog(int id) {
        ComboBox<String> unit = chooser("Choose a unit");
        try (var lockHeld = m().read()) {
            Incident i = m().findIncident(id);
            if (i != null)
                for (CrowdMonitor.Choice c : m().choices(i))
                    unit.getItems()
                            .add(c.unit().id + " - " + c.unit().name + " (" + c.unit().area.id + ", "
                                    + (c.minutes() < 0 ? "no way there" : c.minutes() + " min") + ")");
        }
        if (unit.getItems().isEmpty()) {
            app.say("No unit with the skill is free.");
            return;
        }
        Dialog<ButtonType> d = new Dialog<>();
        d.setTitle("Reassign I" + id);
        d.setHeaderText("Unit to take over");
        d.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
        d.getDialogPane().setContent(unit);
        needs(d, ButtonType.OK, unit);
        if (d.showAndWait().orElse(ButtonType.CANCEL) == ButtonType.OK)
            app.act(m().reassign(id, unit.getValue().split(" - ")[0], "reassigned from the console"));
    }

    /** Dialog for the closing note of an incident. */
    private void resolveDialog(int id) {
        TextInputDialog d = new TextInputDialog();
        d.setTitle("Resolve I" + id);
        d.setHeaderText("Closing note (optional)");
        d.showAndWait().ifPresent(n -> app.act(m().resolve(id, n)));
    }
}
