package crowdwatch.fx;

import static crowdwatch.fx.Widgets.*;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.ds.LinkedList;
import crowdwatch.model.Category;
import crowdwatch.model.HistoryEntry;
import crowdwatch.model.Incident;
import javafx.beans.property.ReadOnlyObjectWrapper;
import javafx.scene.Node;
import javafx.scene.control.*;
import javafx.scene.layout.*;

/** The table of open and recent incidents, and the dialog to report one. */
final class IncidentsScreen {
    private final FxApp app;

    /** One incident row, a copy taken under the monitor's lock. */
    record IncRow(
            int num,
            String id,
            String priority,
            String category,
            String area,
            String status,
            String unit,
            String reported,
            String device,
            boolean automatic) {}

    private final TableView<IncRow> incTable = new TableView<>();

    IncidentsScreen(FxApp app) {
        this.app = app;
    }

    private CrowdMonitor m() {
        return app.monitor();
    }

    /** Incidents: table of open and recent incidents; selecting one opens the details panel. */
    Node build() {
        columns(incTable);
        incTable.setPrefHeight(520);
        incTable.setOnMouseClicked(e -> {
            IncRow r = incTable.getSelectionModel().getSelectedItem();
            if (r != null) app.openIncident(r.num());
        });
        Label hint = new Label(
                "Select an incident to open its details panel. Automatic dispatches show AUTO until an officer reviews them.");
        hint.getStyleClass().add("sub");
        return new VBox(10, hint, incTable);
    }

    /** Adds the incident columns to a table. */
    static void columns(TableView<IncRow> t) {
        TableColumn<IncRow, IncRow> idc = new TableColumn<>("ID");
        idc.setPrefWidth(110);
        idc.setCellValueFactory(d -> new ReadOnlyObjectWrapper<>(d.getValue()));
        idc.setCellFactory(c -> new TableCell<>() {
            protected void updateItem(IncRow r, boolean empty) {
                super.updateItem(r, empty);
                if (empty || r == null) {
                    setGraphic(null);
                    setText(null);
                    return;
                }
                Label id = new Label(r.id());
                id.setStyle("-fx-font-weight: bold");
                HBox h = new HBox(6, id);
                if (r.automatic()) h.getChildren().add(pill("AUTO", "MODERATE"));
                setGraphic(h);
            }
        });
        t.getColumns().add(idc);
        t.getColumns()
                .add(pillCol(
                        "Priority",
                        100,
                        IncRow::priority,
                        r -> r.priority().equals("LOW") || r.priority().equals("NORMAL") ? "NORMAL" : r.priority()));
        t.getColumns().add(col("Category", 240, IncRow::category));
        t.getColumns().add(col("Area", 110, IncRow::area));
        t.getColumns().add(col("Status", 100, IncRow::status));
        t.getColumns().add(col("Unit", 70, IncRow::unit));
        t.getColumns().add(col("Reported", 100, IncRow::reported));
        t.getColumns().add(col("Device", 230, IncRow::device));
        t.setPlaceholder(new Label("No incidents."));
    }

    /** @return incident rows: open ones by priority, then resolved ones by time */
    IncRow[] rows() {
        LinkedList<IncRow> out = new LinkedList<>();
        for (Incident i : m().openIncidentsByPriority()) out.addLast(row(i));
        for (Incident i : m().incidentsByTime()) if (!i.open()) out.addLast(row(i));
        return out.toArray(new IncRow[0]);
    }

    /** @return one incident as a table row */
    private IncRow row(Incident i) {
        return new IncRow(
                i.id,
                i.toString(),
                i.priority.name(),
                i.category.label,
                i.area.id,
                i.status.name(),
                i.unitId == null ? "-" : i.unitId,
                i.reported.format(HistoryEntry.FORMAT),
                m().device(i),
                i.automatic && i.reviewedBy == null && i.open());
    }

    /** @return the open incidents only */
    static IncRow[] openOnly(IncRow[] all) {
        LinkedList<IncRow> out = new LinkedList<>();
        for (IncRow r : all) if (!r.status().equals("RESOLVED")) out.addLast(r);
        return out.toArray(new IncRow[0]);
    }

    /** Dialog to report an incident. */
    void reportDialog() {
        Dialog<ButtonType> d = new Dialog<>();
        d.setTitle("Report incident");
        d.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
        ComboBox<String> cat = chooser("Choose what it is"), area = app.areaChooser("Choose the place");
        try (var lockHeld = m().read()) {
            for (Category c : m().categoryTree().inOrder()) cat.getItems().add(c.code);
        }
        needs(d, ButtonType.OK, cat, area);
        TextField details = new TextField(), contact = new TextField(), lang = new TextField();
        GridPane g = grid();
        g.addRow(0, new Label("Category"), cat);
        g.addRow(1, new Label("Area"), area);
        g.addRow(2, new Label("Details"), details);
        g.addRow(3, new Label("Contact"), contact);
        g.addRow(4, new Label("Language"), lang);
        d.getDialogPane().setContent(g);
        d.getDialogPane()
                .getStylesheets()
                .add(FxApp.class.getResource("crowdwatch.css").toExternalForm());
        if (d.showAndWait().orElse(ButtonType.CANCEL) == ButtonType.OK)
            app.act(m().reportIncident(
                    cat.getValue(), area.getValue(), details.getText(), contact.getText(), lang.getText()));
    }

    /** Redraws the table. */
    void refresh(IncRow[] rows) {
        keepSelection(incTable, rows, IncRow::id);
    }
}
