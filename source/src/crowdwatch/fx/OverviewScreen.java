package crowdwatch.fx;

import static crowdwatch.fx.Widgets.*;

import java.util.Locale;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.chart.LineChart;
import javafx.scene.chart.NumberAxis;
import javafx.scene.chart.XYChart;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.scene.paint.Color;
import crowdwatch.core.CrowdMonitor;
import crowdwatch.ds.LinkedList;
import crowdwatch.model.*;
import crowdwatch.model.Alert;
import crowdwatch.model.Enums.*;
import crowdwatch.model.Enums.Priority;
import crowdwatch.util.WallTime;

/**
 * The console's Overview screen: the five key numbers with their trend, the venue map, the live floor plan
 * (one row of tiles per sector in walking order), live alerts, the three busiest areas over time, the units
 * and incidents donuts, and the open incidents. Built once; {@link #refresh} redraws it under the monitor's lock.
 */
final class OverviewScreen {
    private static final String[] KPI_LEVEL = {"NORMAL", "HIGH", "CRITICAL", "LOW", "VIOLET"};
    private static final int HIST = 20;
    private final FxApp app;
    private final Label[] kpiValue = new Label[5], kpiNote = new Label[5], kpiDelta = new Label[5];
    private final StackPane[] kpiSpark = new StackPane[5];
    // the key numbers' last samples (one every 3 seconds at most), for the sparklines and the change
    private final double[][] kpiHist = new double[5][HIST];
    private int histCount;
    private long histAt;
    private final LineChart<Number, Number> topChart = new LineChart<>(new NumberAxis(), new NumberAxis(0, 110, 10));
    private final Label topLegend = new Label();
    private final VBox donutBox = new VBox(14);
    private final VBox mapBox = new VBox(10);
    private final VBox alertsShort = new VBox();
    private final TableView<IncidentsScreen.IncRow> overviewTable = new TableView<>();
    private final VBox venueMapBox = new VBox(), mapCard = new VBox(10);

    OverviewScreen(FxApp app) {
        this.app = app;
    }

    // the monitor of the venue on screen (a venue switch replaces it)
    private CrowdMonitor m() {
        return app.monitor();
    }

    /** Overview: five key numbers, the venue map, live alerts and the open incidents. */
    Node build() {
        TilePane kpis = kpiTiles();
        VBox map = floorPlanCard();
        SideBySide row2 = occupancyRow();
        HBox.setHgrow(map, javafx.scene.layout.Priority.ALWAYS);
        VBox al = card("Live alerts", alertsShort);
        al.setPrefWidth(360);
        al.setMinWidth(300);
        SideBySide row = new SideBySide(760, map, al);
        IncidentsScreen.columns(overviewTable);
        overviewTable.setPrefHeight(230);
        overviewTable.setOnMouseClicked(e -> {
            IncidentsScreen.IncRow r = overviewTable.getSelectionModel().getSelectedItem();
            if (r != null) app.openIncident(r.num());
        });
        mapCard.getChildren()
                .setAll(
                        sectionLabel("Venue map"),
                        sub(
                                "The venue drawing: colour is the crowd level, blue badges count the units there, dashed green outlines are exits. During an evacuation the routes are drawn as arrows."),
                        venueMapBox);
        mapCard.getStyleClass().add("card");
        return new VBox(14, kpis, mapCard, row, row2, card("Open incidents", overviewTable));
    }

    /** The five key numbers, each a button to the screen behind it. */
    private TilePane kpiTiles() {
        String[] labels = {
            "People on site", "Areas HIGH or CRITICAL", "Open incidents", "Units available", "Awaiting officer review"
        };
        String[] targets = {"areas", "areas", "incidents", "units", "incidents"};
        String[] icons = {Vivid.I_PEOPLE, Vivid.I_AREA, Vivid.I_WARN, Vivid.I_CHECK, Vivid.I_REVIEW};
        TilePane kpis = new TilePane(14, 14);
        kpis.setPrefColumns(5);
        kpis.setPrefTileWidth(198); // all five in one row of the window as it opens
        for (int i = 0; i < 5; i++) {
            Label l = new Label(labels[i]);
            l.getStyleClass().add("sub");
            kpiValue[i] = new Label();
            kpiValue[i].getStyleClass().add("big-number");
            kpiNote[i] = new Label();
            kpiNote[i].getStyleClass().add("sub");
            kpiDelta[i] = new Label("live");
            kpiDelta[i].getStyleClass().addAll("pill", "lvl-" + KPI_LEVEL[i]);
            kpiSpark[i] = new StackPane();
            kpiSpark[i].setAlignment(Pos.CENTER_LEFT);
            Region gap = new Region();
            HBox.setHgrow(gap, javafx.scene.layout.Priority.ALWAYS);
            HBox top = new HBox(Vivid.iconChip(icons[i], KPI_LEVEL[i]), gap, kpiDelta[i]);
            top.setAlignment(Pos.CENTER_LEFT);
            VBox body = new VBox(3, top, l, kpiValue[i], kpiSpark[i], kpiNote[i]);
            VBox.setMargin(l, new Insets(8, 0, 0, 0));
            Button card = new Button();
            card.setGraphic(body);
            card.getStyleClass().add("kpi");
            card.setStyle("-fx-border-color: " + Vivid.hex(Vivid.color(KPI_LEVEL[i]))
                    + " -cw-border -cw-border -cw-border; -fx-border-width: 3 1 1 1;");
            card.setMaxWidth(Double.MAX_VALUE);
            body.setPrefWidth(164);
            String target = targets[i];
            card.setOnAction(e -> app.show(target));
            kpis.getChildren().add(card);
        }
        return kpis;
    }

    /** The floor plan: one row per sector in walking order, with the crowd-level legend. */
    private VBox floorPlanCard() {
        Region mgap = new Region();
        HBox.setHgrow(mgap, javafx.scene.layout.Priority.ALWAYS);
        HBox legend = new HBox(10);
        for (String lv : new String[] {"LOW", "MODERATE", "HIGH", "CRITICAL"}) {
            Region sw = new Region();
            sw.setStyle("-fx-background-color: " + Vivid.hex(Vivid.color(lv)) + "; -fx-background-radius: 4;");
            sw.setMinSize(12, 12);
            Label t = new Label(lv);
            t.getStyleClass().add("sub");
            HBox it = new HBox(5, sw, t);
            it.setAlignment(Pos.CENTER_LEFT);
            legend.getChildren().add(it);
        }
        Label mapTitle = sectionLabel("Live floor plan");
        HBox mapHead = new HBox(mapTitle, mgap, legend);
        mapHead.setAlignment(Pos.CENTER_LEFT);
        VBox map = new VBox(
                10,
                mapHead,
                sub(
                        "Each row is a sector in walking order - colour is the crowd level, a glowing outline means act now"),
                mapBox);
        map.getStyleClass().add("card");
        return map;
    }

    /** The three busiest areas over time, and the units and incidents donuts. */
    private SideBySide occupancyRow() {
        topChart.setLegendVisible(false);
        topChart.setCreateSymbols(false);
        topChart.setAnimated(false);
        topChart.setPrefHeight(250);
        topChart.getStyleClass().add("top-chart");
        ((NumberAxis) topChart.getXAxis()).setLabel("minutes ago");
        ((NumberAxis) topChart.getYAxis()).setLabel("% of capacity");
        topLegend.getStyleClass().add("sub");
        VBox chartCard = card("Occupancy - the three busiest areas", topLegend, topChart);
        HBox.setHgrow(chartCard, javafx.scene.layout.Priority.ALWAYS);
        VBox donuts = card("Units and open incidents", donutBox);
        donuts.setMinWidth(300);
        donuts.setPrefWidth(360);
        return new SideBySide(760, chartCard, donuts);
    }

    /** Overview numbers, map tiles, short alert list and the open incidents. */
    void refresh(IncidentsScreen.IncRow[] inc) {
        refreshKpis();
        refreshFloorPlan();
        refreshTopChart();
        Node vm = app.venueMap(m().evacuationZone() != null ? m().evacuationRows(null) : null, 1100, 0, 0);
        mapCard.setVisible(vm != null);
        mapCard.setManaged(vm != null);
        if (vm != null) venueMapBox.getChildren().setAll(vm);
        donutBox.getChildren()
                .setAll(
                        Vivid.donut(
                                new String[] {"Available", "Busy", "Unreachable", "Off duty"},
                                unitCounts(),
                                new String[] {"LOW", "NORMAL", "CRITICAL", "GRAY"},
                                "units"),
                        Vivid.donut(
                                new String[] {"Critical", "High", "Normal", "Low"},
                                priorityCounts(),
                                new String[] {"CRITICAL", "HIGH", "NORMAL", "MODERATE"},
                                "open"));
        alertsShort.getChildren().clear();
        int n = 0;
        for (Alert a : m().alerts()) {
            if (n++ == 7) break;
            alertsShort.getChildren().add(alertRow(a));
        }
        keepSelection(overviewTable, IncidentsScreen.openOnly(inc), IncidentsScreen.IncRow::id);
    }

    /** The five key numbers, their notes, and their trend over the last minute (sparkline and change). */
    private void refreshKpis() {
        int people = 0, cap = 0, hot = 0, open = 0, critical = 0, waiting = m().waitingCount(), avail = 0, onDuty = 0;
        for (Area a : m().areaTree().inOrder()) {
            people += a.occupancy;
            cap += a.capacity;
            if (a.level.compareTo(CrowdLevel.HIGH) >= 0) hot++;
        }
        for (Incident i : m().openIncidentsByPriority()) {
            open++;
            if (i.priority == Priority.CRITICAL) critical++;
        }
        for (Unit u : m().unitTree().inOrder()) {
            if (u.status == UnitStatus.AVAILABLE) avail++;
            if (u.status != UnitStatus.OFF_DUTY) onDuty++;
        }
        setKpi(
                0,
                String.format("%,d", people),
                (cap == 0 ? 0 : Math.round(people * 100.0 / cap)) + "% of " + String.format("%,d", cap) + " capacity");
        setKpi(1, String.valueOf(hot), "of " + m().areaTree().size() + " areas");
        setKpi(2, String.valueOf(open), critical + " critical, " + waiting + " waiting");
        setKpi(3, String.valueOf(avail), "of " + onDuty + " on duty");
        setKpi(4, String.valueOf(m().awaitingReview().length), "automatic dispatches");
        recordKpis(new double[] {people, hot, open, avail, m().awaitingReview().length});
        for (int k = 0; k < 5; k++) {
            double d = kpiHist[k][histCount - 1] - kpiHist[k][0];
            String txt = histCount < 2
                    ? "live"
                    : d == 0
                            ? "steady"
                            : k == 0 && kpiHist[k][0] > 0
                                    ? (d > 0 ? "+" : "") + Math.round(d * 100 / kpiHist[k][0]) + "%"
                                    : (d > 0 ? "+" : "") + Math.round(d);
            kpiDelta[k].setText(txt);
            kpiSpark[k]
                    .getChildren()
                    .setAll(Vivid.sparkline(kpiHist[k], histCount, Vivid.color(KPI_LEVEL[k]), 162, 30));
        }
    }

    /** Adds the key numbers to their history: one sample every 3 seconds at most, the last 20 kept. */
    private void recordKpis(double[] now) {
        long ms = System.currentTimeMillis();
        if (histCount == 0 || ms - histAt >= 3000) { // one sample every 3 seconds at most
            histAt = ms;
            for (int k = 0; k < 5; k++) {
                if (histCount == HIST) System.arraycopy(kpiHist[k], 1, kpiHist[k], 0, HIST - 1);
                kpiHist[k][Math.min(histCount, HIST - 1)] = now[k];
            }
            if (histCount < HIST) histCount++;
        }
    }

    /** One row of tiles per sector, in walking order. */
    private void refreshFloorPlan() {
        mapBox.getChildren().clear();
        LinkedList<String> sectors = new LinkedList<>();
        for (Area a : m().areaTree().inOrder()) if (!sectors.contains(a.sector)) sectors.addLast(a.sector);
        for (String s : sectors) {
            FlowPane tiles = new FlowPane(6, 6);
            tiles.setAlignment(Pos.CENTER_LEFT);
            LinkedList<Area> lane = walkOrder(s);
            int k = 0;
            for (Area a : lane) {
                tiles.getChildren().add(tile(a));
                if (++k < lane.size()) tiles.getChildren().add(Vivid.icon(Vivid.I_CHEV, Color.web("#93A4C2"), 16));
            }
            Label sl = new Label(s.toUpperCase(Locale.ROOT));
            sl.getStyleClass().add("lane-name");
            mapBox.getChildren().addAll(sl, tiles);
        }
    }

    /** @return the areas of a sector in walking order: start at an end of the chain and follow the links */
    private LinkedList<Area> walkOrder(String sector) {
        LinkedList<Area> in = new LinkedList<>(), out = new LinkedList<>();
        for (Area a : m().areaTree().inOrder()) if (a.sector.equals(sector)) in.addLast(a);
        LinkedList<String> done = new LinkedList<>();
        while (out.size() < in.size()) {
            Area cur = null;
            for (Area a : in)
                if (!done.contains(a.id) && (cur == null || links(a, sector) < links(cur, sector))) cur = a;
            while (cur != null) {
                done.addLast(cur.id);
                out.addLast(cur);
                Area next = null;
                for (crowdwatch.ds.Graph.Edge e : m().map().neighbours(m().map().indexOf(cur.id))) {
                    Area b = m().findArea(m().map().name(e.to));
                    if (b != null
                            && b.sector.equals(sector)
                            && !done.contains(b.id)
                            && (next == null || links(b, sector) < links(next, sector))) next = b;
                }
                cur = next;
            }
        }
        return out;
    }

    /** @return how many walking links an area has to areas of the same sector */
    private int links(Area a, String sector) {
        int n = 0;
        for (crowdwatch.ds.Graph.Edge e : m().map().neighbours(m().map().indexOf(a.id))) {
            Area b = m().findArea(m().map().name(e.to));
            if (b != null && b.sector.equals(sector)) n++;
        }
        return n;
    }

    /** @return one floor-plan tile: ID and level, percentage, a fill bar and the head count */
    private Node tile(Area a) {
        int eta = m().minutesToCritical(a);
        boolean rising = eta > 0 && eta <= 30 && a.level != CrowdLevel.CRITICAL && m().ratePerMinute(a) > 0;
        Label id = new Label(a.id);
        id.setStyle("-fx-font-weight: bold; -fx-font-size: 12px;");
        id.setMinWidth(0);
        String doubt = a.staleSince != null ? "STALE" : a.suspect != null ? "CHECK" : null;
        Label lv = new Label(
                a.keepOut
                        ? "NOT SAFE"
                        : a.danger != null
                                ? "BLOCKED"
                                : a.evacuating ? "EVAC" : doubt != null ? doubt : a.level.name());
        lv.setStyle("-fx-font-weight: bold; -fx-font-size: 10px;");
        lv.setMinWidth(Region.USE_PREF_SIZE);
        Region gap = new Region();
        HBox.setHgrow(gap, javafx.scene.layout.Priority.ALWAYS);
        HBox top = new HBox(4, id, gap, lv);
        top.setAlignment(Pos.BASELINE_LEFT);
        Label pct = new Label(a.percent() + "%");
        pct.getStyleClass().add("tile-pct");
        Label n = new Label(String.format("%,d / %,d", a.occupancy, a.capacity)
                + (rising ? "  +" + Math.round(m().ratePerMinute(a)) + "/min" : ""));
        n.setStyle("-fx-font-size: 11px; -fx-opacity: 0.85;");
        VBox box = new VBox(3, top, pct, Vivid.bar(a.percent() / 100.0, Vivid.color(a.level.name()), 116), n);
        int wanted = m().unitsWanted(a.id);
        if (wanted > 0) {
            int here = m().unitsAt(a.id);
            Label units = new Label(here + " of " + wanted + " units");
            units.setStyle(
                    "-fx-font-size: 10px; -fx-font-weight: bold;" + (here < wanted ? " -fx-text-fill: #FF9AA4;" : ""));
            box.getChildren().add(units);
        }
        box.setPrefWidth(116);
        Button tile = new Button();
        tile.setGraphic(box);
        tile.getStyleClass().addAll("tile", "lvl-" + (doubt != null ? "GRAY" : a.level.name()));
        if (rising) tile.getStyleClass().add("rising");
        if (a.evacuating) tile.getStyleClass().add("evac");
        if (a.danger != null) tile.getStyleClass().add("danger");
        if (a.level.compareTo(CrowdLevel.HIGH) >= 0) tile.setEffect(Vivid.PULSE_RED);
        else if (rising) tile.setEffect(Vivid.PULSE_AMBER);
        Tooltip.install(
                tile,
                new Tooltip(a.name
                        + (a.danger != null ? " - nobody is led through: " + a.danger : "")
                        + (rising ? " - CRITICAL in about " + eta + " min" : "")
                        + (a.staleSince != null ? " - no sensor data: count may be out of date" : "")
                        + (a.suspect != null ? " - sensor count doubtful: " + a.suspect : "")
                        + (a.flowHeld ? " - flow held" : "")));
        String aid = a.id;
        tile.setOnAction(e -> app.openAreaChart(aid));
        return tile;
    }

    /** Fills the overview chart with the three busiest areas (percent of capacity) and the HIGH and CRITICAL lines. */
    private void refreshTopChart() {
        Area[] top = new Area[3];
        for (Area a : m().areaTree().inOrder()) {
            for (int k = 0; k < 3; k++) {
                if (top[k] == null || a.percent() > top[k].percent()) {
                    for (int j = 2; j > k; j--) top[j] = top[j - 1];
                    top[k] = a;
                    break;
                }
            }
        }
        java.time.LocalDateTime now = m().now();
        java.util.List<XYChart.Series<Number, Number>> list = new java.util.ArrayList<>();
        double oldest = -5; // at least five minutes wide, like the web console
        StringBuilder legend = new StringBuilder();
        String[] names = {"orange", "violet", "blue"};
        for (int k = 0; k < 3; k++) {
            XYChart.Series<Number, Number> s = new XYChart.Series<>();
            Area a = top[k];
            if (a != null) {
                for (int r = 0; r < a.readings.size(); r++) {
                    Reading rd = a.readings.get(r);
                    double min = -WallTime.between(rd.time, now).getSeconds() / 60.0;
                    if (min < -60) continue;
                    oldest = Math.min(oldest, min);
                    s.getData().add(new XYChart.Data<>(min, a.capacity == 0 ? 0 : rd.occupancy * 100.0 / a.capacity));
                }
                s.getData().add(new XYChart.Data<>(0, a.percent()));
                legend.append(legend.length() > 0 ? "     " : "")
                        .append(names[k])
                        .append(": ")
                        .append(a.id)
                        .append(' ')
                        .append(a.percent())
                        .append('%');
            }
            list.add(s);
        }
        int[] t = m().thresholds();
        for (int k = 1; k <= 2; k++) {
            XYChart.Series<Number, Number> s = new XYChart.Series<>();
            s.getData().add(new XYChart.Data<>(Math.floor(oldest), t[k]));
            s.getData().add(new XYChart.Data<>(0, t[k]));
            list.add(s);
        }
        NumberAxis x = (NumberAxis) topChart.getXAxis();
        x.setAutoRanging(false);
        x.setLowerBound(Math.floor(oldest));
        x.setUpperBound(0);
        x.setTickUnit(Math.max(1, Math.ceil(-oldest / 6)));
        topLegend.setText(legend + "     dashed: HIGH " + t[1] + "% and CRITICAL " + t[2] + "%");
        topChart.getData().setAll(list);
    }

    /** @return units per status: available, busy, unreachable, off duty */
    private int[] unitCounts() {
        int[] c = new int[4];
        for (Unit u : m().unitTree().inOrder())
            c[
                    switch (u.status) {
                        case AVAILABLE -> 0;
                        case BUSY -> 1;
                        case UNREACHABLE -> 2;
                        default -> 3;
                    }]++;
        return c;
    }

    /** @return open incidents per priority: critical, high, normal, low */
    private int[] priorityCounts() {
        int[] c = new int[4];
        for (Incident i : m().openIncidentsByPriority()) c[i.priority.ordinal()]++;
        return c;
    }

    /** Sets one of the overview numbers. */
    private void setKpi(int k, String value, String note) {
        kpiValue[k].setText(value);
        kpiNote[k].setText(note);
    }
}
