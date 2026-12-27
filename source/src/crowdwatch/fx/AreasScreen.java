package crowdwatch.fx;

import static crowdwatch.fx.Widgets.*;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.Result;
import crowdwatch.feed.CsvFeed;
import crowdwatch.feed.SimulatedFeed;
import crowdwatch.model.Area;
import crowdwatch.model.Enums.CrowdLevel;
import crowdwatch.model.Enums.Source;
import crowdwatch.model.Reading;
import crowdwatch.util.WallTime;
import java.io.File;
import javafx.beans.property.ReadOnlyObjectWrapper;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.scene.Node;
import javafx.scene.chart.LineChart;
import javafx.scene.chart.NumberAxis;
import javafx.scene.chart.XYChart;
import javafx.scene.control.*;
import javafx.scene.layout.*;

/** The areas of the venue: a table with load bars and levels, a live chart of the chosen area, and the forms for counts. */
final class AreasScreen {
    private final FxApp app;

    /** One area row, a copy taken under the monitor's lock. */
    record AreaRow(
            String id,
            String name,
            String sector,
            int people,
            int cap,
            int pct,
            String level,
            String trend,
            boolean restricted) {}

    private final SimulatedFeed sensors = new SimulatedFeed(1500, 7);
    private final TableView<AreaRow> areaTable = new TableView<>();
    private final LineChart<Number, Number> chart = new LineChart<>(new NumberAxis(), new NumberAxis());
    private final ComboBox<String> areaPick = new ComboBox<>();
    private String chartArea;

    AreasScreen(FxApp app) {
        this.app = app;
    }

    private CrowdMonitor m() {
        return app.monitor();
    }

    /** Areas: table with load bars and levels, a live chart of the chosen area, and the count forms. */
    Node build() {
        setUpAreaTable();
        setUpAreaChart();
        GridPane form = countForm();
        VBox chartCard = card("Live chart", chart);
        HBox.setHgrow(chartCard, javafx.scene.layout.Priority.ALWAYS);
        return new VBox(
                14, card("All areas (busiest first)", areaTable), new SideBySide(860, chartCard, card("Update counts", form)));
    }

    /** The areas table: count, load bar, level and trend; choosing a row shows its chart. */
    private void setUpAreaTable() {
        areaTable.getColumns().add(col("Area", 100, AreaRow::id));
        areaTable.getColumns().add(col("Name", 220, AreaRow::name));
        areaTable.getColumns().add(col("Sector", 120, AreaRow::sector));
        areaTable.getColumns().add(col("People", 110, r -> r.people() + " / " + r.cap()));
        TableColumn<AreaRow, AreaRow> load = new TableColumn<>("Load");
        load.setPrefWidth(150);
        load.setCellValueFactory(d -> new ReadOnlyObjectWrapper<>(d.getValue()));
        load.setCellFactory(c -> new TableCell<>() {
            protected void updateItem(AreaRow r, boolean empty) {
                super.updateItem(r, empty);
                if (empty || r == null) {
                    setGraphic(null);
                    setText(null);
                    return;
                }
                ProgressBar pb = new ProgressBar(Math.min(1, r.pct() / 100.0));
                pb.setPrefWidth(90);
                Label t = new Label(r.pct() + "%");
                setGraphic(new HBox(6, pb, t));
            }
        });
        areaTable.getColumns().add(load);
        areaTable.getColumns().add(pillCol("Level", 110, AreaRow::level, AreaRow::level));
        areaTable.getColumns().add(col("Trend", 220, AreaRow::trend));
        areaTable.setPrefHeight(330);
        areaTable.getSelectionModel().selectedItemProperty().addListener((o, a, b) -> {
            if (b != null) {
                chartArea = b.id();
                areaPick.setValue(b.id());
                refreshChart();
            }
        });
    }

    /** The chart of the chosen area's sampled readings. */
    private void setUpAreaChart() {
        chart.setTitle("People in the chosen area (sampled readings)");
        chart.setLegendVisible(false);
        chart.setCreateSymbols(true);
        chart.setAnimated(false);
        chart.setPrefHeight(260);
        ((NumberAxis) chart.getXAxis()).setLabel("minutes ago");
        ((NumberAxis) chart.getYAxis()).setLabel("people");
    }

    /** Counts, gate counter steps and staff observations for the chosen area, and the sensor feeds. */
    private GridPane countForm() {
        TextField count = new TextField();
        count.setPromptText("Count");
        TextField step = new TextField("25");
        Button set = button(
                "Set count",
                "btn",
                e -> app.act(m().updateOccupancy(areaPick.getValue(), num(count.getText()), Source.STAFF)));
        Button in = button(
                "+ entered",
                "btn",
                e -> app.act(m().adjustOccupancy(areaPick.getValue(), num(step.getText()), Source.SENSOR)));
        Button out = button(
                "- left", "btn", e -> app.act(m().adjustOccupancy(areaPick.getValue(), -num(step.getText()), Source.SENSOR)));
        ComboBox<CrowdLevel> lvl = new ComboBox<>(FXCollections.observableArrayList(CrowdLevel.values()));
        lvl.setValue(CrowdLevel.MODERATE);
        Button rec = button(
                "Record observed level",
                "btn",
                e -> app.act(m().recordLevel(areaPick.getValue(), lvl.getValue(), Source.STAFF)));
        Button simB = button("Start simulated sensors", "btn", null);
        simB.setOnAction(e -> {
            if (sensors.running()) {
                sensors.stop();
                simB.setText("Start simulated sensors");
                app.say("Simulated sensors stopped.");
            } else {
                sensors.start(m());
                simB.setText("Stop simulated sensors");
                app.say("Simulated sensors running (every 1.5 s).");
            }
        });
        Button csv = button("Import counts from CSV...", "btn", e -> {
            File f = app.files.open(app.stage());
            if (f == null) return;
            CsvFeed feed = new CsvFeed(f.toPath());
            feed.start(m());
            app.act(
                    feed.log().isEmpty()
                            ? Result.ok(feed.applied() + " readings imported.")
                            : Result.fail(feed.applied() + " imported; problems: " + feed.log()));
        });
        areaPick.setOnAction(e -> {
            chartArea = areaPick.getValue();
            refreshChart();
        });
        GridPane form = grid();
        form.addRow(0, new Label("Area"), areaPick);
        form.addRow(1, new Label("People count"), flow(count, set));
        form.addRow(2, new Label("Gate counter step"), flow(step, in, out));
        form.addRow(3, new Label("Staff observation"), flow(lvl, rec));
        form.addRow(4, new Label("Sensor feeds"), flow(simB, csv));
        return form;
    }

    /** @return area rows, busiest first */
    private AreaRow[] areaRows() {
        Area[] sorted = m().areasByLoad();
        AreaRow[] out = new AreaRow[sorted.length];
        for (int k = 0; k < sorted.length; k++) {
            Area a = sorted[k];
            long rate = Math.round(m().ratePerMinute(a));
            int eta = m().minutesToCritical(a);
            String trend = rate > 0
                    ? "+" + rate + "/min" + (eta > 0 ? ", CRITICAL in " + eta + " min" : "")
                    : rate < 0 ? rate + "/min" : "steady";
            out[k] = new AreaRow(
                    a.id, a.name, a.sector, a.occupancy, a.capacity, a.percent(), a.level.name(), trend, a.restricted);
        }
        return out;
    }

    /** Live chart of the chosen area's sampled readings. */
    private void refreshChart() {
        if (m() == null || chartArea == null) return;
        try (var lockHeld = m().write()) {
            Area a = m().findArea(chartArea);
            if (a == null) return;
            XYChart.Series<Number, Number> s = new XYChart.Series<>();
            java.time.LocalDateTime now = m().now();
            long span = a.readings.size() == 0
                    ? 0
                    : WallTime.between(a.readings.get(0).time, now).getSeconds();
            boolean minutes = span >= 180;
            ((NumberAxis) chart.getXAxis()).setLabel(minutes ? "minutes ago" : "seconds ago");
            for (int k = 0; k < a.readings.size(); k++) {
                Reading r = a.readings.get(k);
                long secs = WallTime.between(r.time, now).getSeconds();
                s.getData().add(new XYChart.Data<>(minutes ? -secs / 60.0 : -secs, r.occupancy));
            }
            chart.setTitle(a.id + " - " + a.name + ": " + a.occupancy + " / " + a.capacity + " (" + a.percent() + "%, "
                    + a.level + ")");
            chart.getData().setAll(java.util.List.of(s));
        }
    }

    /** Redraws the table and the chart; called under the monitor's lock. */
    void refresh() {
        keepSelection(areaTable, areaRows(), AreaRow::id);
        refreshChart();
    }

    /** Fills the choice of areas for a newly loaded venue. */
    void venueChanged(ObservableList<String> areas, String first) {
        areaPick.setItems(FXCollections.observableArrayList(areas));
        choose(first);
    }

    /** Shows the chart of an area. */
    void choose(String areaId) {
        chartArea = areaId;
        areaPick.setValue(areaId);
        refreshChart();
    }

    /** Ends the simulated sensors: they belong to the venue they were started for. */
    void stopSensors() {
        sensors.stop();
    }
}
