package crowdwatch.fx;

import java.io.File;
import java.nio.file.Files;
import java.util.Locale;
import java.util.function.Function;
import javafx.animation.PauseTransition;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.beans.property.ReadOnlyObjectWrapper;
import javafx.beans.property.SimpleStringProperty;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.chart.LineChart;
import javafx.scene.chart.NumberAxis;
import javafx.scene.chart.XYChart;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.stage.FileChooser;
import javafx.stage.Stage;
import javafx.stage.Window;
import javafx.util.Duration;
import crowdwatch.core.*;
import crowdwatch.db.Database;
import crowdwatch.ds.LinkedList;
import crowdwatch.feed.CsvFeed;
import crowdwatch.feed.SimulatedFeed;
import crowdwatch.gui.App;
import crowdwatch.gui.VenueChoice;
import crowdwatch.model.*;
import crowdwatch.model.Enums.*;
import crowdwatch.model.Alert;
import crowdwatch.model.Enums.Priority;
import crowdwatch.util.KeepAwake;
import crowdwatch.util.OwnAddress;
import crowdwatch.util.WallTime;

/**
 * The JavaFX console: the CrowdWatch desktop interface, in a Fluent-style layout
 * like a cloud portal: a dark top bar, a menu on the left, status chips, cards, a colour-coded
 * venue map, live charts and a details panel that slides in for an incident. Light and dark themes
 * come from {@code crowdwatch.css}.
 * <p>
 * It uses the same {@link CrowdMonitor}, database, autosave, watchdog, radio gateway and network
 * server as headless server mode. Every read of the monitor's data
 * happens under the monitor's lock, and the monitor's change notices (which arrive on its event
 * thread) are passed to the JavaFX thread with {@link Platform#runLater}, merged into one refresh.
 */
public final class FxApp extends Application {
    // ---------------------------------------------------------------- rows shown in tables (copies taken under the
    // lock)
    /** One area row. */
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
    /** One incident row. */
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
    /** One unit row. */
    record UnitRow(
            String id,
            String name,
            String area,
            String status,
            String task,
            String skills,
            String device,
            boolean online) {}

    // the venue given by whoever made this window without the launcher (the tests), or null
    private final VenueProfile given;
    private CrowdMonitor m;
    private volatile Database db;
    // logins, device codes and the audit log (shared with the network server); null if the accounts file cannot be read
    private crowdwatch.net.Accounts accounts;
    // the signed-in user (null when no users exist)
    private crowdwatch.net.Accounts.Who me;
    // the venue's sensor connections (feed: lines)
    private crowdwatch.ds.LinkedList<crowdwatch.feed.CrowdFeed> feeds;
    // sends urgent alerts nobody dealt with to the duty officer's phone (notify: line), or null
    private crowdwatch.core.Notifier notifier;
    // sign-in, users, device codes and audit log dialogs
    private final AccountDialogs accountDialogs = new AccountDialogs(this);
    private Stage stage;
    private Scene scene;
    private final SimulatedFeed sim = new SimulatedFeed(1500, 7);
    private crowdwatch.net.ApiServer api;
    private UnitChannel gateway;
    private Watchdog watchdog;
    private crowdwatch.db.Autosave autosave;

    /** Asks the user for a file. The console uses JavaFX's file chooser; the tests give the file themselves. */
    interface FilePicker {
        /** @return the file to open, or null if cancelled */
        File open(Window owner);

        /** @return the file to save to, or null if cancelled */
        File save(Window owner, String suggestedName);
    }

    FilePicker files = new FilePicker() {
        public File open(Window owner) {
            return new FileChooser().showOpenDialog(owner);
        }

        public File save(Window owner, String suggestedName) {
            FileChooser fc = new FileChooser();
            fc.setInitialFileName(suggestedName);
            return fc.showSaveDialog(owner);
        }
    };

    /** Ends the program (the tests replace it, so the test run carries on). */
    Runnable endProcess = () -> {
        Platform.exit();
        System.exit(0);
    };

    /** Stops the database engine on exit (the tests replace it: other tests in the same run still use it). */
    Runnable stopDatabases = Database::shutdown;
    /** Refreshes the window after changes, without getting in the way of the person using it. */
    final Redraw redraw = new Redraw(this::refresh);

    // layout
    private final StackPane root = new StackPane();
    private final BorderPane shell = new BorderPane();
    private final StackPane center = new StackPane();
    private final ToggleGroup navGroup = new ToggleGroup();
    private final VBox banners = new VBox();
    private final FlowPane chips = new FlowPane(8, 8);
    private final Label titleLabel = new Label();
    private final Label crumb = new Label();
    private final Label venueLabel = new Label();
    private final Label alertBadge = new Label("0");
    private final TextField officerField = new TextField();
    private final VBox toasts = new VBox(8);
    private String view = "overview";
    private Node[] views;
    private final String[] viewIds = {
        "overview", "areas", "incidents", "units", "routes", "emergency", "alerts", "reports", "structures", "settings"
    };
    private final String[] viewTitles = {
        "Overview",
        "Areas and crowd",
        "Incidents",
        "Units and scouts",
        "Routes",
        "SOS and evacuation",
        "Alerts",
        "Reports",
        "Data structures",
        "Venue and server"
    };

    // overview (key numbers, floor plan, charts)
    private final OverviewScreen overview = new OverviewScreen(this);
    // SOS, evacuation, lost persons, public screens
    private final EmergencyScreen emergency = new EmergencyScreen(this);

    // areas
    private final TableView<AreaRow> areaTable = new TableView<>();
    private final LineChart<Number, Number> chart = new LineChart<>(new NumberAxis(), new NumberAxis());
    private final ComboBox<String> areaPick = new ComboBox<>();
    private String chartArea;

    // incidents
    private final TableView<IncRow> incTable = new TableView<>();
    // the details panel of the open incident
    private final IncidentDrawer drawer = new IncidentDrawer(this);

    // units
    private final FlowPane unitCards = new FlowPane(12, 12);
    private final ComboBox<String> moveTo = new ComboBox<>();
    private final TextArea unitHistory = new TextArea();
    private String selectedUnit;

    // routes, emergency, alerts, reports, structures, settings
    private final ComboBox<String> routeFrom = new ComboBox<>(), routeTo = new ComboBox<>();
    private final TextArea routeOut = new TextArea();
    // the venue drawing (see VenueMap), made when first shown
    private VenueMap mapView;
    private final VBox alertList = new VBox();
    private String alertFilter = "ALL";
    private final FlowPane alertFilters = new FlowPane(8, 8);
    private final TextArea reportOut = new TextArea(), dsOut = new TextArea();
    private final CheckBox automationBox = new CheckBox("Automatic dispatch on crowd levels");
    private final Label serverState = new Label("Server not started");
    private final Label settingsText = new Label();

    // ================================================================ start-up

    /** The console as the launcher makes it: the venue comes from the command line or the chooser. */
    public FxApp() {
        this(null);
    }

    /** A console for the given venue, without the chooser (the desktop tests start it this way). */
    FxApp(VenueProfile venue) {
        given = venue;
    }

    /**
     * Chooses the venue (argument or dialog), loads it from its database (or asks whether to run
     * in memory if the database cannot be used), then opens the main window.
     */
    @Override
    public void start(Stage primary) {
        stage = primary;
        VenueChoice choice;
        try {
            Parameters ps = getParameters();
            choice = given != null
                    ? new VenueChoice(given, null)
                    : ps == null || ps.getRaw().isEmpty()
                            ? chooseVenue()
                            : VenueChoice.of(ps.getRaw().get(0));
        } catch (Exception e) {
            error("Venue not loaded", String.valueOf(e.getMessage()));
            Platform.exit();
            return;
        }
        if (choice == null) {
            Platform.exit();
            return;
        }
        VenueProfile p = choice.venue();
        m = new CrowdMonitor(Clock.SYSTEM);
        db = App.openDatabase(p.code);
        String note;
        try {
            note = App.loadOrSeed(m, db, p);
        } catch (IllegalStateException e) {
            if (p.problem() != null) error("Venue not loaded", e.getMessage());
            if (p.problem() != null || !askMemoryOnly(e.getMessage())) {
                Platform.exit();
                return;
            }
            db = null;
            note = App.loadOrSeed(m, null, p);
        }
        if (choice.news() != null) m.systemAlert(choice.news());
        try {
            openAccounts();
        } catch (java.io.IOException e) {
            // without the accounts nobody could be asked to sign in: the console must not open for everybody then
            error("The accounts cannot be read", String.valueOf(e.getMessage()));
            endProcess.run();
            return;
        }
        if (accounts.hasUsers()) {
            me = accountDialogs.signIn("CrowdWatch - sign in", "desktop sign-in");
            if (me == null) {
                endProcess.run();
                return;
            }
            officerField.setText(me.name);
            officerField.setEditable(false);
        }
        buildWindow();
        connect(m.venue());
        startBackgroundWork();
        venueChanged();
        stage.show();
        say(note);
    }

    /** Starts the watchdog and the autosave, and listens to the monitor: refresh on changes, beep on urgent alerts. */
    private void startBackgroundWork() {
        watchdog = new Watchdog(m);
        watchdog.start();
        startAutosave();
        m.addListener(new MonitorListener() {
            public void onChange() {
                scheduleRefresh();
            }

            public void onAlert(Alert a) {
                if (a.kind == AlertKind.SOS
                        || a.kind == AlertKind.SUPERVISION
                        || a.kind == AlertKind.NO_ACK
                        || a.kind == AlertKind.DELIVERY
                        || a.kind == AlertKind.VISITOR
                        || a.kind == AlertKind.EVACUATION)
                    Platform.runLater(() -> {
                        java.awt.Toolkit.getDefaultToolkit().beep();
                        say(a.kind + ": " + a.text);
                    });
            }
        });
    }

    /** @return the chosen built-in venue or file, or null if the user cancelled */
    private VenueChoice chooseVenue() {
        ChoiceDialog<String> d =
                new ChoiceDialog<>("Airport", "Airport", "Stadium", "Umrah (Holy Mosques)", "Open venue file...");
        d.setTitle("CrowdWatch");
        d.setHeaderText("Choose the venue to monitor. Each venue keeps its own database.");
        String c = d.showAndWait().orElse(null);
        if (c == null) return null;
        if (c.startsWith("Open")) {
            File f = files.open(null);
            return f == null ? null : VenueChoice.of(f.getPath());
        }
        return VenueChoice.of(c.startsWith("Airport") ? "airport" : c.startsWith("Stadium") ? "stadium" : "umrah");
    }

    /** @return true if the user chooses to continue in memory when the database cannot be used */
    private boolean askMemoryOnly(String reason) {
        javafx.scene.control.Alert a = new javafx.scene.control.Alert(
                javafx.scene.control.Alert.AlertType.WARNING,
                reason
                        + "\n\nContinue WITHOUT the database? The window will show sample data, not the real situation, and nothing will be saved.",
                ButtonType.YES,
                ButtonType.NO);
        a.setTitle("CrowdWatch - database not available");
        a.setHeaderText(null);
        return a.showAndWait().orElse(ButtonType.NO) == ButtonType.YES;
    }

    /** Shows an error dialog. */
    private static void error(String title, String text) {
        javafx.scene.control.Alert a =
                new javafx.scene.control.Alert(javafx.scene.control.Alert.AlertType.ERROR, text, ButtonType.OK);
        a.setTitle(title);
        a.setHeaderText(null);
        a.showAndWait();
    }

    // ================================================================ window layout

    /** Builds the header, navigation, status strip, all views and the toast, and sets the stylesheet. */
    private void buildWindow() {
        views = new Node[] {
            overview.build(),
            areas(),
            incidents(),
            units(),
            routes(),
            emergency.build(),
            alerts(),
            reports(),
            structures(),
            settings()
        };
        VBox top = new VBox(header(), banners);
        shell.setTop(top);
        shell.setLeft(nav());
        VBox main = new VBox(12, chips, center);
        main.getStyleClass().add("content");
        VBox.setVgrow(center, javafx.scene.layout.Priority.ALWAYS);
        page = new ScrollPane(main);
        page.setFitToWidth(true);
        // drawings are made for the window's width; a few pixels more or less, as from a scroll bar, change nothing
        page.viewportBoundsProperty().addListener((o, was, is) -> {
            if (Math.abs(is.getWidth() - drawnFor) > 24) scheduleRefresh();
        });
        VBox.setVgrow(page, javafx.scene.layout.Priority.ALWAYS);
        shell.setCenter(new VBox(pageHeader(), page)); // SOS stays in sight, however far the page is scrolled
        drawer.pane.getStyleClass().add("drawer");
        drawer.pane.setPrefWidth(420);
        drawer.pane.setMaxWidth(420);
        drawer.pane.setVisible(false);
        StackPane.setAlignment(drawer.pane, Pos.CENTER_RIGHT);
        StackPane.setMargin(drawer.pane, new Insets(52, 0, 0, 0));
        toasts.setAlignment(Pos.BOTTOM_CENTER);
        toasts.setFillWidth(false); // each as wide as its text
        toasts.setMaxSize(Region.USE_PREF_SIZE, Region.USE_PREF_SIZE);
        toasts.setMouseTransparent(true); // what is behind a message can still be pressed
        StackPane.setAlignment(toasts, Pos.BOTTOM_CENTER);
        StackPane.setMargin(toasts, new Insets(0, 0, 24, 0));
        root.getChildren().setAll(shell, drawer.pane, toasts);
        if (!root.getStyleClass().contains("dark"))
            root.getStyleClass().add("dark"); // the control-room look is dark by default
        Vivid.startPulse();
        // no larger than the screen: on a small one the top bar, or the end of the page, would be out of reach
        javafx.geometry.Rectangle2D screen = javafx.stage.Screen.getPrimary().getVisualBounds();
        scene = new Scene(root, Math.min(1360, screen.getWidth()), Math.min(860, screen.getHeight() - TITLE_BAR));
        scene.getStylesheets().add(FxApp.class.getResource("crowdwatch.css").toExternalForm());
        redraw.watch(scene);
        DoubleClicks.leaveOut(scene);
        stage.setScene(scene);
        stage.setTitle("CrowdWatch console");
        stage.getProperties().put("crowdwatch.monitor", m); // lets automated tests reach the monitor
        stage.setOnCloseRequest(e -> {
            e.consume();
            exit();
        });
        show("overview");
    }

    /** The dark top bar: brand, venue menu, search, theme switch, alerts, officer check-in. */
    private Node header() {
        Label brand = new Label("CrowdWatch");
        brand.getStyleClass().add("brand");
        TextField search = new TextField();
        search.setPromptText("Search an area, unit or incident (e.g. GATE-A, A03, I1001) and press Enter");
        HBox.setHgrow(search, javafx.scene.layout.Priority.ALWAYS);
        search.setMaxWidth(460);
        search.setOnAction(e -> search(search.getText()));

        Button theme = new Button("Light");
        theme.getStyleClass().add("header-button");
        theme.setOnAction(e -> {
            boolean dark = !root.getStyleClass().contains("dark");
            if (dark) root.getStyleClass().add("dark");
            else root.getStyleClass().remove("dark");
            theme.setText(dark ? "Light" : "Dark");
        });
        Button alertsBtn = new Button("Alerts");
        alertsBtn.getStyleClass().add("header-button");
        alertsBtn.setOnAction(e -> show("alerts"));
        alertBadge.getStyleClass().add("badge");
        officerField.setPromptText("Officer name");
        officerField.setPrefWidth(150);
        Button checkIn = new Button("Check in");
        checkIn.getStyleClass().add("header-button");
        checkIn.setOnAction(e -> act(asOfficer(() -> m.officerCheckIn(officerField.getText()))));
        Region gap = new Region();
        HBox.setHgrow(gap, javafx.scene.layout.Priority.SOMETIMES);
        HBox h = new HBox(
                brand,
                new Label("|"),
                venueMenu(),
                gap,
                search,
                theme,
                new HBox(2, alertsBtn, alertBadge),
                officerField,
                checkIn);
        h.getStyleClass().add("header");
        // in a narrow window the fields give way, and every button keeps its words
        for (Region r : new Region[] {brand, theme, alertsBtn, alertBadge, checkIn}) r.setMinWidth(Region.USE_PREF_SIZE);
        search.setMinWidth(60);
        officerField.setMinWidth(90);
        return h;
    }

    /** The venue menu in the header: switch venue, open a venue file, save, reset to the sample data. */
    private MenuButton venueMenu() {
        MenuButton venueMenu = new MenuButton();
        venueMenu.textProperty().bind(venueLabel.textProperty());
        venueMenu.getStyleClass().add("header-button");
        for (String code : VenueProfile.BUILT_IN) {
            MenuItem it = new MenuItem("Switch to " + code);
            it.setOnAction(e -> switchVenue(VenueProfile.builtIn(code)));
            venueMenu.getItems().add(it);
        }
        MenuItem open = new MenuItem("Open venue file...");
        open.setOnAction(e -> {
            File f = files.open(stage);
            if (f == null) return;
            try {
                switchVenue(VenueProfile.fromFile(f.toPath()));
            } catch (Exception ex) {
                say("Venue file not loaded: " + ex.getMessage());
            }
        });
        MenuItem save = new MenuItem("Save now");
        save.setOnAction(e -> save());
        MenuItem reset = new MenuItem("Reset to sample data");
        reset.setOnAction(e -> {
            if (confirm("Replace all current data with the venue's sample data?")) {
                m.loadVenue(m.venue(), true);
                venueChanged();
            }
        });
        venueMenu.getItems().addAll(new SeparatorMenuItem(), open, save, reset);
        return venueMenu;
    }

    /** Left menu of views. */
    private Node nav() {
        VBox v = new VBox();
        v.getStyleClass().add("nav");
        for (int i = 0; i < viewIds.length; i++) {
            ToggleButton b = new ToggleButton(viewTitles[i]);
            b.getStyleClass().add("nav-button");
            b.setToggleGroup(navGroup);
            b.setUserData(viewIds[i]);
            String id = viewIds[i];
            b.setOnAction(e -> show(id));
            v.getChildren().add(b);
        }
        navGroup.selectedToggleProperty().addListener((o, was, now) -> {
            if (now == null) was.setSelected(true);
        });
        return v;
    }

    /** Breadcrumb, title and the main commands. */
    private Node pageHeader() {
        crumb.getStyleClass().add("sub");
        titleLabel.getStyleClass().add("title");
        VBox left = new VBox(2, crumb, titleLabel);
        Button report = button("Report incident", "btn", e -> reportDialog());
        Button evac = button("Evacuate", "btn", e -> show("emergency"));
        Button sos = button("SOS", "btn-danger", e -> emergency.sosDialog());
        Region gap = new Region();
        HBox.setHgrow(gap, javafx.scene.layout.Priority.ALWAYS);
        HBox h = new HBox(8, left, gap, report, evac, sos);
        h.setAlignment(Pos.BOTTOM_LEFT);
        h.getStyleClass().add("page-head");
        return h;
    }

    /** Switches the centre to a view and selects its menu entry. */
    void show(String id) {
        view = id;
        for (int i = 0; i < viewIds.length; i++)
            if (viewIds[i].equals(id)) {
                center.getChildren().setAll(views[i]);
                titleLabel.setText(viewTitles[i]);
                for (Toggle t : navGroup.getToggles()) if (id.equals(t.getUserData())) t.setSelected(true);
            }
        if (!"incidents".equals(id) && !"overview".equals(id)) drawer.pane.setVisible(false);
        refresh();
    }

    // ================================================================ views

    /** Areas: table with load bars and levels, a live chart of the chosen area, and the count forms. */
    private Node areas() {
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
                e -> act(m.updateOccupancy(areaPick.getValue(), num(count.getText()), Source.STAFF)));
        Button in = button(
                "+ entered",
                "btn",
                e -> act(m.adjustOccupancy(areaPick.getValue(), num(step.getText()), Source.SENSOR)));
        Button out = button(
                "- left", "btn", e -> act(m.adjustOccupancy(areaPick.getValue(), -num(step.getText()), Source.SENSOR)));
        ComboBox<CrowdLevel> lvl = new ComboBox<>(FXCollections.observableArrayList(CrowdLevel.values()));
        lvl.setValue(CrowdLevel.MODERATE);
        Button rec = button(
                "Record observed level",
                "btn",
                e -> act(m.recordLevel(areaPick.getValue(), lvl.getValue(), Source.STAFF)));
        Button simB = button("Start simulated sensors", "btn", null);
        simB.setOnAction(e -> {
            if (sim.running()) {
                sim.stop();
                simB.setText("Start simulated sensors");
                say("Simulated sensors stopped.");
            } else {
                sim.start(m);
                simB.setText("Stop simulated sensors");
                say("Simulated sensors running (every 1.5 s).");
            }
        });
        Button csv = button("Import counts from CSV...", "btn", e -> {
            File f = files.open(stage);
            if (f == null) return;
            CsvFeed feed = new CsvFeed(f.toPath());
            feed.start(m);
            act(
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

    /** Incidents: table of open and recent incidents; selecting one opens the details panel. */
    private Node incidents() {
        incidentColumns(incTable);
        incTable.setPrefHeight(520);
        incTable.setOnMouseClicked(e -> {
            IncRow r = incTable.getSelectionModel().getSelectedItem();
            if (r != null) openIncident(r.num());
        });
        Label hint = new Label(
                "Select an incident to open its details panel. Automatic dispatches show AUTO until an officer reviews them.");
        hint.getStyleClass().add("sub");
        return new VBox(10, hint, incTable);
    }

    /** Units: a card per unit with status, task and device state; actions for the chosen unit. */
    private Node units() {
        CheckBox approved = new CheckBox("Supervisor approved (restricted areas)");
        approved.setMinWidth(Region.USE_PREF_SIZE);
        Button move = button(
                "Move",
                "btn",
                e -> act(m.moveUnit(selectedUnit, moveTo.getValue(), approved.isSelected() ? approver() : null)));
        Button avail = button("Set AVAILABLE", "btn", e -> act(m.setUnitStatus(selectedUnit, UnitStatus.AVAILABLE)));
        Button off = button("Set OFF DUTY", "btn", e -> act(m.setUnitStatus(selectedUnit, UnitStatus.OFF_DUTY)));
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

    /** Routes: shortest walk and crowd-aware route with the Dijkstra visit order. */
    private Node routes() {
        routeOut.setEditable(false);
        routeOut.getStyleClass().add("mono");
        routeOut.setPrefRowCount(20);
        Button go = button("Find route (Dijkstra)", "btn-primary", e -> {
            CrowdMonitor.Route plain = m.route(routeFrom.getValue(), routeTo.getValue(), false);
            CrowdMonitor.Route smart = m.route(routeFrom.getValue(), routeTo.getValue(), true);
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
        String danger = m.inTheWay(m.findArea(routeFrom.getValue()), m.findArea(routeTo.getValue()));
        return danger.isEmpty() ? "no route" : "no route that avoids " + danger;
    }

    /** Alerts: filter chips and the full alert list. */
    private Node alerts() {
        for (String f : new String[] {
            "ALL", "CROWD", "TREND", "AUTO_DISPATCH", "SUPERVISION", "NO_ACK", "SOS", "EVACUATION", "SYSTEM"
        }) {
            Button b = new Button(f.equals("ALL") ? "All" : f.replace('_', ' '));
            b.getStyleClass().addAll("chip", "chip-neutral");
            b.setUserData(f);
            b.setOnAction(e -> {
                alertFilter = f;
                refresh();
            });
            alertFilters.getChildren().add(b);
        }
        ScrollPane sp = new ScrollPane(alertList);
        sp.setFitToWidth(true);
        sp.setPrefHeight(560);
        return card("All alerts (newest first)", alertFilters, sp);
    }

    /** Reports made with merge sort, and export to a text file. */
    private Node reports() {
        reportOut.setEditable(false);
        reportOut.getStyleClass().add("mono");
        reportOut.setPrefRowCount(24);
        Button a = button(
                "Open incidents by priority",
                "btn",
                e -> report(
                        "OPEN INCIDENTS - priority, then longest waiting first", () -> ScreenTexts.openIncidents(m)));
        Button b = button(
                "Areas by crowd load",
                "btn",
                e -> report("AREAS - highest level and occupancy first", () -> ScreenTexts.areasByLoad(m)));
        Button c = button("Units", "btn", e -> report("UNITS - status, sector, ID", () -> ScreenTexts.units(m)));
        Button d = button(
                "Incident log",
                "btn",
                e -> report(
                        "INCIDENT LOG - by time reported (last 24 hours; older ones are archived)",
                        () -> ScreenTexts.incidentLog(m)));
        Button x = button("Export to text file...", "btn-primary", e -> {
            File f = files.save(stage, m.venue().code + "-report.txt");
            if (f == null) return;
            try {
                Files.writeString(f.toPath(), reportOut.getText());
                say("Report saved to " + f);
            } catch (Exception ex) {
                say("Not saved: " + ex.getMessage());
            }
        });
        Button h = button("Handover report", "btn", e -> {
            try (var lockHeld = m.write()) {
                reportOut.setText(m.handoverReport());
            }
        });
        Button rc = button("Reset count check", "btn", e -> {
            if (confirm(
                    "Reset the count check? Only after a full recount: the total now becomes the new starting point."))
                act(asOfficer(() -> m.resetCountCheck(officerField.getText())));
        });
        return card("Reports (sorted with merge sort)", new FlowPane(8, 8, a, b, c, d, h, rc, x), reportOut);
    }

    /** Data structures: the live AVL trees, cache, buffers, queues, graph, a heap demo and a merge-sort trace. */
    private Node structures() {
        dsOut.setEditable(false);
        dsOut.getStyleClass().add("mono");
        dsOut.setPrefRowCount(26);
        Button avl = button("AVL trees", "btn", e -> ds(() -> ScreenTexts.avlTrees(m)));
        Button cache = button("Distance cache and trends", "btn", e -> ds(() -> ScreenTexts.cacheAndTrends(m)));
        Button queues = button("Queues", "btn", e -> ds(() -> ScreenTexts.queues(m)));
        Button graph = button("Area graph", "btn", e -> ds(() -> ScreenTexts.graph(m)));
        Button heap = button("Min-heap demo", "btn", e -> ds(() -> ScreenTexts.heapDemo(m)));
        Button merge = button("Merge-sort trace", "btn", e -> ds(() -> ScreenTexts.mergeTrace(m)));
        return card(
                "Data structures at work (live data)",
                new FlowPane(8, 8, avl, cache, queues, graph, heap, merge),
                dsOut);
    }

    /** Venue and server: settings of the venue, automation switch, network server control, save. */
    private Node settings() {
        automationBox.setOnAction(e -> {
            Result in = asOfficer(() -> m.officerCheckIn(officerField.getText()));
            if (!in.ok) {
                automationBox.setSelected(m.automation());
                act(in);
                return;
            }
            m.setAutomation(automationBox.isSelected());
            act(Result.ok("Automatic dispatch " + (automationBox.isSelected() ? "ON" : "OFF") + "."));
        });
        settingsText.setWrapText(true);
        TextField port = new TextField("8080");
        port.setPrefWidth(80);
        PasswordField ctl = new PasswordField();
        ctl.setPromptText("Control key");
        PasswordField scout = new PasswordField();
        scout.setPromptText("Scout key (optional)");
        CheckBox https = new CheckBox("HTTPS (encrypted)");
        Button start = button("Start server", "btn-primary", e -> startServer(port, ctl, scout, https));
        Button stop = button("Stop server", "btn", e -> {
            if (api != null) api.stop();
            api = null;
            serverState.setText("Server not started");
            say("Server stopped.");
        });
        Button save = button("Save now", "btn", e -> save());
        serverState.getStyleClass().add("sub");
        GridPane g = grid();
        g.addRow(0, new Label("Port"), port);
        g.addRow(1, new Label("Keys"), flow(ctl, scout));
        g.addRow(2, new Label(""), https);
        g.addRow(3, new Label(""), flow(start, stop));
        Button users = button("Users and roles...", "btn", e -> accountDialogs.usersDialog());
        Button devices = button("Scout device codes...", "btn", e -> accountDialogs.deviceDialog());
        Button audit = button("Audit log...", "btn", e -> accountDialogs.auditDialog());
        Label accNote = new Label(
                "Personal logins: each person signs in with a name and password and gets a role (OPERATOR, OFFICER or ADMIN). "
                        + "Each scout phone can get its own code that only works for its unit. Every change, here or on the network, is written to the audit log.");
        accNote.setWrapText(true);
        accNote.getStyleClass().add("sub");
        return new VBox(
                14,
                card("Venue settings", settingsText, automationBox, save),
                card("Network server for other terminals and scout devices", g, serverState),
                card("Users, scout devices and audit log", accNote, flow(users, devices, audit)));
    }

    /** Starts (or restarts) the network server for other terminals and scout devices. */
    private void startServer(TextField port, PasswordField ctl, PasswordField scout, CheckBox https) {
        if (!allowed(crowdwatch.net.Accounts.Role.OFFICER)) return;
        try {
            if (api != null) api.stop();
            boolean logins = accounts != null && accounts.hasUsers();
            if (ctl.getText().isBlank()
                    && !logins
                    && !confirm(
                            "No users and no control key: anyone on the network can read and change everything. Start anyway (demonstration only)?"))
                return;
            api = new crowdwatch.net.ApiServer(m, ctl.getText(), scout.getText(), crowdwatch.net.ApiServer.RATE_LIMIT);
            api.setAccounts(accounts);
            api.setDatabase(db);
            api.setSaver(autosave);
            api.setDataFolder(App.data());
            if (ctl.getText().isBlank() && !logins) api.openToAll(); // confirmed above
            int p = api.start(Integer.parseInt(port.getText().trim()), https.isSelected() ? App.tls(m) : null);
            String base = OwnAddress.base("localhost:" + p, https.isSelected());
            serverState.setText(
                    "Server running on port " + p + (logins ? ", personal logins on" : "") + ". "
                            + (base == null
                                    ? "This computer is not connected to a network: phones cannot reach it."
                                    : "Dashboard " + base + "/   scouts " + base + "/scout"
                                            + (base.startsWith("http://")
                                                    ? "\nNOT ENCRYPTED: others in the same network can read passwords and what phones send. For real use choose HTTPS."
                                                    : "")));
            say("Server started on port " + p + ".");
            KeepAwake.start(m::systemAlert);
        } catch (Exception ex) {
            say("Server not started: " + ex.getMessage());
        }
    }

    /** Shows content in an OK / Cancel dialog. @return true for OK */
    boolean dialog(String title, Node content) {
        Dialog<ButtonType> d = new Dialog<>();
        d.setTitle(title);
        d.getDialogPane().setContent(content);
        d.getDialogPane().getButtonTypes().setAll(ButtonType.OK, ButtonType.CANCEL);
        if (stage != null && stage.getScene() != null)
            d.getDialogPane().getStylesheets().setAll(stage.getScene().getStylesheets());
        return d.showAndWait().orElse(ButtonType.CANCEL) == ButtonType.OK;
    }

    // ================================================================ incident details panel and dialogs

    /** A list that holds nothing until somebody has chosen: the first place in it would get help that is needed elsewhere. */
    static ComboBox<String> chooser(String prompt) {
        ComboBox<String> c = new ComboBox<>();
        c.setPromptText(prompt);
        // JavaFX shows the prompt only until the first choice; this list is emptied after each use
        c.setButtonCell(new ListCell<>() {
            @Override
            protected void updateItem(String item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null ? prompt : item);
            }
        });
        return c;
    }

    /** A {@link #chooser} of the venue's areas, read afresh each time it opens. */
    ComboBox<String> areaChooser(String prompt) {
        ComboBox<String> c = chooser(prompt);
        c.setOnShowing(e -> {
            String now = c.getValue();
            try (var lockHeld = m.read()) {
                c.getItems().setAll(m.areaTree().keysInOrder().toArray(new String[0]));
            }
            c.setValue(now);
        });
        return c;
    }

    /** The button of a dialog can only be pressed when all these choices are made: what was typed is not lost in a refusal. */
    static void needs(Dialog<?> d, ButtonType button, ComboBox<?>... choices) {
        javafx.beans.binding.BooleanExpression missing = new javafx.beans.property.SimpleBooleanProperty(false);
        for (ComboBox<?> c : choices) missing = missing.or(c.valueProperty().isNull());
        d.getDialogPane().lookupButton(button).disableProperty().bind(missing);
    }

    /** Opens the details panel for an incident. */
    void openIncident(int num) {
        drawer.open(num);
    }

    /** Dialog to report an incident. */
    private void reportDialog() {
        Dialog<ButtonType> d = new Dialog<>();
        d.setTitle("Report incident");
        d.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
        ComboBox<String> cat = chooser("Choose what it is"), area = areaChooser("Choose the place");
        try (var lockHeld = m.read()) {
            for (Category c : m.categoryTree().inOrder()) cat.getItems().add(c.code);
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
            act(m.reportIncident(
                    cat.getValue(), area.getValue(), details.getText(), contact.getText(), lang.getText()));
    }

    /** Dialog to add a unit. */
    private void addUnitDialog() {
        Dialog<ButtonType> d = new Dialog<>();
        d.setTitle("Add unit");
        d.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
        TextField id = new TextField(), name = new TextField(), skills = new TextField();
        ComboBox<String> area = areaChooser("Choose the place");
        needs(d, ButtonType.OK, area);
        GridPane g = grid();
        g.addRow(0, new Label("Unit ID"), id);
        g.addRow(1, new Label("Name"), name);
        g.addRow(2, new Label("Area"), area);
        g.addRow(3, new Label("Skills and languages"), skills);
        d.getDialogPane().setContent(g);
        if (d.showAndWait().orElse(ButtonType.CANCEL) == ButtonType.OK)
            act(m.addUnit(
                    id.getText(),
                    name.getText(),
                    area.getValue(),
                    skills.getText().split(",")));
    }

    /** Jumps to an area, unit or incident by ID. */
    private void search(String text) {
        String q = text == null ? "" : text.trim().toUpperCase(Locale.ROOT);
        if (q.isEmpty()) return;
        try (var lockHeld = m.write()) {
            if (m.findArea(q) != null) {
                show("areas");
                chartArea = q;
                areaPick.setValue(q);
                refreshChart();
                return;
            }
            if (m.findUnit(q) != null) {
                selectedUnit = q;
                show("units");
                return;
            }
            String digits = q.replaceAll("[^0-9]", "");
            if (!digits.isEmpty() && m.findIncident(Integer.parseInt(digits)) != null) {
                show("incidents");
                openIncident(Integer.parseInt(digits));
                return;
            }
        }
        say("Nothing called " + q + ".");
    }

    // ================================================================ refresh

    /** Called on the monitor's event thread after a change: queues one refresh on the JavaFX thread. */
    private void scheduleRefresh() {
        redraw.soon();
    }

    /** Reloads what depends on the venue: title, drop-downs and settings. */
    private void venueChanged() {
        try (var lockHeld = m.write()) {
            venueLabel.setText(m.venueName() + (db == null ? "  [NOT SAVED - memory only]" : ""));
            stage.setTitle("CrowdWatch console - " + m.venueName());
            ObservableList<String> ids = FXCollections.observableArrayList();
            ObservableList<String> zones = FXCollections.observableArrayList();
            Area firstPublic = null, lastPublic = null;
            for (Area a : m.areaTree().inOrder()) {
                ids.add(a.id);
                if (!zones.contains(a.sector)) zones.add(a.sector);
                if (!a.restricted) {
                    if (firstPublic == null) firstPublic = a;
                    lastPublic = a;
                }
            }
            zones.addAll(ids);
            for (ComboBox<String> c : java.util.List.of(areaPick, moveTo, routeFrom, routeTo))
                c.setItems(FXCollections.observableArrayList(ids));
            String first = firstPublic == null ? null : firstPublic.id;
            areaPick.setValue(first);
            emergency.venueChanged(zones);
            routeFrom.setValue(first);
            routeTo.setValue(lastPublic == null ? null : lastPublic.id);
            moveTo.setValue(null);
            chartArea = first;
            settingsText.setText(settingsSummary());
            if (officerField.getText().isBlank() && m.officer() != null) officerField.setText(m.officer());
        }
        refresh();
    }

    /** @return the venue's settings as shown on the Venue and server screen */
    private String settingsSummary() {
        VenueProfile v = m.venue();
        int[] t = m.thresholds();
        return "Venue: " + v.name + " (code " + v.code + ")\n"
                + "Thresholds: MODERATE " + t[0] + "%, HIGH " + t[1] + "%, CRITICAL " + t[2] + "%\n"
                + "Automatic dispatch: "
                + (v.autoCategory == null
                        ? "not configured (add an auto: line)"
                        : v.autoCategory + " at " + v.autoLevel + (v.autoOnTrend ? " or on a TREND warning" : ""))
                + "\n"
                + "Officer check-in: every " + v.supervisionMinutes + " min; unit acknowledgement: within "
                + v.ackMinutes + " min\n"
                + "Exits for evacuation: "
                + (v.exits.isEmpty() ? "none (add an exit: line)" : String.join(", ", v.exits.toArray(new String[0])))
                + "\n"
                + "Archive resolved incidents after: "
                + (v.archiveMinutes % 60 == 0 ? v.archiveMinutes / 60 + " h" : v.archiveMinutes + " min") + "\n"
                + "Radio gateway: " + (v.gateway == null ? "none" : v.gateway) + "\n"
                + "Database: "
                + (db == null
                        ? "NONE - running in memory, nothing is saved"
                        : App.DATA_DIR + "/" + Database.safeName(v.code) + ", saved at once after what you do here, "
                                + crowdwatch.db.Autosave.AFTER_CHANGE_SECONDS + " s after any other change and every "
                                + App.AUTOSAVE_SECONDS + " s");
    }

    /** Redraws everything visible from the monitor's current data, under its lock. */
    void refresh() {
        if (m == null || views == null) return;
        try (var lockHeld = m.write()) {
            crumb.setText("CrowdWatch  >  " + m.venueName() + "  >  " + titleLabel.getText());
            if (officerField.getText().isBlank() && m.officer() != null && !officerField.isFocused())
                officerField.setText(m.officer());
            refreshBanners();
            refreshChips();
            alertBadge.setText(String.valueOf(Math.min(99, m.alerts().size())));
            IncRow[] inc = incidentRows();
            switch (view) {
                case "overview" -> overview.refresh(inc);
                case "areas" -> {
                    keepSelection(areaTable, areaRows(), AreaRow::id);
                    refreshChart();
                }
                case "incidents" -> keepSelection(incTable, inc, IncRow::id);
                case "units" -> refreshUnits();
                case "emergency" -> emergency.refresh();
                case "alerts" -> refreshAlerts();
                case "settings" -> automationBox.setSelected(m.automation());
                default -> {}
            }
            drawer.refresh();
        }
    }

    /** Storage, evacuation and supervision banners under the top bar. */
    private void refreshBanners() {
        banners.getChildren().clear();
        if (m.saveProblem() != null)
            banners.getChildren().add(banner("NOT SAVED: " + m.saveProblem(), "banner-bad"));
        if (m.backupProblem() != null)
            banners.getChildren().add(banner("NO BACKUP: " + m.backupProblem(), "banner-bad"));
        if (m.evacuationZone() != null)
            banners.getChildren()
                    .add(banner(
                            "EVACUATION IN PROGRESS: " + m.evacuationZone() + "  -  see SOS and evacuation",
                            "banner-evac"));
        if (!m.dangers().isEmpty()) {
            java.util.List<String> d = new java.util.ArrayList<>();
            for (String[] x : m.dangers()) d.add(EmergencyScreen.dangerName(x));
            banners.getChildren()
                    .add(banner(
                            "NOBODY IS LED THROUGH: " + String.join(", ", d) + "  -  see SOS and evacuation", "banner-bad"));
        }
        for (String[] p : m.proposals())
            banners.getChildren()
                    .add(banner(
                            "EVACUATION PROPOSED for " + p[0] + ": " + p[1] + "  -  decide in SOS and evacuation",
                            "banner-bad"));
        if (m.officerOverdue())
            banners.getChildren()
                    .add(banner(
                            "SECURITY OFFICER CHECK-IN NEEDED (" + m.officerStatus()
                                    + ") - enter your name at the top right and press Check in",
                            "banner-bad"));
    }

    /** Status chips: officer, automation, reviews, unacknowledged tasks, unreachable units. */
    private void refreshChips() {
        java.util.List<Node> now = new java.util.ArrayList<>();
        now.add(chip("Officer: " + m.officerStatus(), m.officerOverdue() ? "chip-bad" : "chip-ok", null));
        now.add(chip(
                "Automatic dispatch " + (m.automation() ? "ON" : "OFF"),
                m.automation() ? "chip-ok" : "chip-warn",
                "settings"));
        int review = m.awaitingReview().length;
        if (review > 0) now.add(chip(review + " automatic dispatch(es) awaiting review", "chip-warn", "incidents"));
        int unack = 0, unreachable = 0;
        for (Incident i : m.openIncidentsByPriority()) {
            if (i.status == IncidentStatus.ASSIGNED && i.acknowledged == null) unack++;
            boolean nobody = m.nobodySent(i) != null;
            if (!nobody && !m.undecided(i)) continue;
            String what = nobody ? i + " at " + i.area.id + ": nobody is sent" : i.unitId + " waits before " + i.area.id;
            Button b = chip(what + " - decide", "chip-bad", null);
            int id = i.id;
            b.setFocusTraversable(true);
            b.setOnAction(e -> openIncident(id));
            now.add(0, b);
        }
        for (Unit u : m.unitsSorted()) if (u.status == UnitStatus.UNREACHABLE) unreachable++;
        if (unack > 0) now.add(chip(unack + " task(s) not yet acknowledged", "chip-warn", "incidents"));
        if (m.silentPhones() > 0) now.add(chip(m.silentPhones() + " phone(s) silent - use radio", "chip-bad", "units"));
        if (unreachable > 0) now.add(chip(unreachable + " unit(s) UNREACHABLE", "chip-bad", "units"));
        if (db == null) now.add(chip("NOT SAVED - memory only", "chip-bad", "settings"));
        int missing = 0, doubtful = 0;
        for (Incident i : m.lostCases()) if (i.foundAt == null) missing++;
        for (Area a : m.areaTree().inOrder()) if (a.staleSince != null || a.suspect != null) doubtful++;
        for (String[] p : m.proposals()) now.add(chip("Evacuation proposed for " + p[0], "chip-bad", "emergency"));
        if (missing > 0) now.add(chip(missing + " lost person(s) missing", "chip-bad", "emergency"));
        if (m.pendingAnnouncements().length > 0)
            now.add(chip(m.pendingAnnouncements().length + " public message(s) to approve", "chip-warn", "emergency"));
        if (doubtful > 0) now.add(chip(doubtful + " area(s) with doubtful sensor data", "chip-neutral", "areas"));
        long[] cc = m.countCheck();
        if (cc != null
                && m.venue().reconcilePercent > 0
                && Math.abs(cc[2]) > Math.max(50, Math.abs(cc[0]) * m.venue().reconcilePercent / 100))
            now.add(chip(
                    "Counts do not add up: areas " + String.format("%,d", cc[1]) + ", gates "
                            + String.format("%,d", cc[0]) + " - recount",
                    "chip-bad",
                    "reports"));
        for (String ev : m.activeEvents()) now.add(chip("Scheduled peak: " + ev, "chip-neutral", null));
        Redraw.put(chips, now.toArray(new Node[0]));
    }

    /**
     * Draws the venue drawing with every area on it in its crowd colour, the number of units there, the
     * exits, and (if rows are given) the evacuation routes as arrows, thicker for more people.
     * Called under the monitor's lock.
     *
     * @param rows  evacuation rows {area, exit, path, walk, zone, people, clear}, or null for none
     * @param width width to show it at, in pixels, if the window is wide enough: a wider drawing would push the page, and
     *              with it the SOS button, past the edge of the window
     * @param beside pixels taken by what stands beside it on the page, in a page that is at least {@code room} wide
     * @return the map, or null if the venue has no layout
     */
    Node venueMap(LinkedList<String[]> rows, double width, int beside, int room) {
        if (mapView == null) mapView = new VenueMap(m, this::openAreaChart);
        drawnFor = page.getViewportBounds().getWidth();
        int taken = AROUND_A_DRAWING + (drawnFor < room ? 0 : beside);
        return mapView.draw(rows, drawnFor < 400 ? width : Math.min(width, drawnFor - taken));
    }

    // room for the window's own title bar
    private static final int TITLE_BAR = 40;
    // the page with its scroll bar, the width the drawings were last made for, and the edges around a drawing in its card
    private ScrollPane page;
    private double drawnFor;
    private static final int AROUND_A_DRAWING = 100;

    /** Opens the areas screen with the area's chart (clicking an area on the map). */
    void openAreaChart(String areaId) {
        show("areas");
        chartArea = areaId;
        areaPick.setValue(areaId);
        refreshChart();
    }

    /** Unit cards and the chosen unit's history. */
    private void refreshUnits() {
        unitCards.getChildren().clear();
        for (UnitRow u : unitRows()) {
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
                                            : u.status().equals("UNREACHABLE")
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
                refresh();
            });
            unitCards.getChildren().add(body);
        }
        Unit su = selectedUnit == null ? null : m.findUnit(selectedUnit);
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

    /** Alert list with the current filter. */
    private void refreshAlerts() {
        for (Node b : alertFilters.getChildren()) {
            b.getStyleClass().removeAll("chip-neutral", "chip-selected");
            b.getStyleClass().add(alertFilter.equals(b.getUserData()) ? "chip-selected" : "chip-neutral");
        }
        alertList.getChildren().clear();
        for (Alert a : m.alerts())
            if (alertFilter.equals("ALL") || a.kind.name().equals(alertFilter))
                alertList.getChildren().add(alertRow(a));
    }

    /** Live chart of the chosen area's sampled readings. */
    private void refreshChart() {
        if (m == null || chartArea == null) return;
        try (var lockHeld = m.write()) {
            Area a = m.findArea(chartArea);
            if (a == null) return;
            XYChart.Series<Number, Number> s = new XYChart.Series<>();
            java.time.LocalDateTime now = m.now();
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

    // ================================================================ rows (copied under the monitor's lock)

    /** @return incident rows: open ones by priority, then resolved ones by time */
    private IncRow[] incidentRows() {
        LinkedList<IncRow> out = new LinkedList<>();
        for (Incident i : m.openIncidentsByPriority()) out.addLast(incRow(i));
        for (Incident i : m.incidentsByTime()) if (!i.open()) out.addLast(incRow(i));
        return out.toArray(new IncRow[0]);
    }

    /** @return one incident as a table row */
    private IncRow incRow(Incident i) {
        return new IncRow(
                i.id,
                i.toString(),
                i.priority.name(),
                i.category.label,
                i.area.id,
                i.status.name(),
                i.unitId == null ? "-" : i.unitId,
                i.reported.format(HistoryEntry.FORMAT),
                m.device(i),
                i.automatic && i.reviewedBy == null && i.open());
    }

    /** @return the open incidents only */
    static IncRow[] openOnly(IncRow[] all) {
        LinkedList<IncRow> out = new LinkedList<>();
        for (IncRow r : all) if (!r.status().equals("RESOLVED")) out.addLast(r);
        return out.toArray(new IncRow[0]);
    }

    /** @return area rows, busiest first */
    private AreaRow[] areaRows() {
        Area[] sorted = m.areasByLoad();
        AreaRow[] out = new AreaRow[sorted.length];
        for (int k = 0; k < sorted.length; k++) {
            Area a = sorted[k];
            long rate = Math.round(m.ratePerMinute(a));
            int eta = m.minutesToCritical(a);
            String trend = rate > 0
                    ? "+" + rate + "/min" + (eta > 0 ? ", CRITICAL in " + eta + " min" : "")
                    : rate < 0 ? rate + "/min" : "steady";
            out[k] = new AreaRow(
                    a.id, a.name, a.sector, a.occupancy, a.capacity, a.percent(), a.level.name(), trend, a.restricted);
        }
        return out;
    }

    /** @return unit rows sorted by status, sector and ID */
    private UnitRow[] unitRows() {
        Unit[] us = m.unitsSorted();
        UnitRow[] out = new UnitRow[us.length];
        java.time.LocalDateTime now = m.now();
        for (int k = 0; k < us.length; k++) {
            Unit u = us[k];
            Incident t = m.activeIncident(u.id);
            boolean online = u.phoneSeen != null
                    && WallTime.between(u.phoneSeen, now).getSeconds() < ConsoleRelay.DEVICE_ONLINE_SECONDS;
            String task =
                    t == null ? "No task" : t + " " + t.category.label + " at " + t.area.id + " - " + m.device(t);
            if (u.reinforcing != null)
                task = "REINFORCING " + u.reinforcing + (u.home != null ? " (returns to " + u.home + ")" : "")
                        + (t == null ? "" : " - " + task);
            out[k] = new UnitRow(
                    u.id,
                    u.name,
                    u.area.id,
                    u.status.name(),
                    task,
                    u.skillList(),
                    online
                            ? "Device online"
                            : u.phoneSeen == null
                                    ? "No device seen - use radio"
                                    : "Phone silent for " + m.phoneMinutes(u) + " min - use radio",
                    online);
        }
        return out;
    }

    // ================================================================ actions and helpers

    /** @return the officer name typed in the top bar */
    String officer() {
        return officerField.getText();
    }

    /** @return the monitor of the venue on screen */
    CrowdMonitor monitor() {
        return m;
    }

    /** @return the venue's database, or null when running in memory only */
    Database database() {
        return db;
    }

    /** @return the accounts and audit log, or null if the accounts file cannot be read */
    crowdwatch.net.Accounts accounts() {
        return accounts;
    }

    /** @return what saves the venue in the background */
    crowdwatch.db.Autosave autosave() {
        return autosave;
    }

    /** Opens the accounts and the audit log for the current venue (again after a venue switch). */
    private void openAccounts() throws java.io.IOException {
        accounts = App.openAccounts(db, m.venue() == null ? "venue" : m.venue().code);
        accounts.onWarning(m::systemAlert);
        if (api != null) api.setAccounts(accounts);
    }

    /** @return true if the signed-in user has the role (always true without users); says why not otherwise */
    boolean allowed(crowdwatch.net.Accounts.Role r) {
        if (me == null || me.atLeast(r)) return true;
        say("Needs " + (r == crowdwatch.net.Accounts.Role.ADMIN ? "an ADMIN" : "an OFFICER")
                + " sign-in: you are signed in as " + me.name + " (" + me.role + ").");
        return false;
    }

    /** Runs an officer's decision only if the signed-in user is an OFFICER or ADMIN. */
    Result asOfficer(java.util.function.Supplier<Result> decision) {
        if (me != null && !me.atLeast(crowdwatch.net.Accounts.Role.OFFICER))
            return Result.fail("Needs an OFFICER sign-in: " + me.name + " is " + me.role + ".");
        return decision.get();
    }

    /** Who approves entering a restricted area: the signed-in officer, or an officer signing in at this desk. */
    private String approver() {
        if (accounts == null || !accounts.hasUsers() || me == null) return "supervisor";
        if (me.atLeast(crowdwatch.net.Accounts.Role.OFFICER)) return me.name;
        crowdwatch.net.Accounts.Who w = accountDialogs.signIn("Officer approval for a restricted area", "approval");
        if (w == null) return null;
        if (!w.atLeast(crowdwatch.net.Accounts.Role.OFFICER)) {
            say(w.name + " is not an officer: approval refused.");
            return null;
        }
        return w.name;
    }

    /** Shows the result of an action, writes it to the audit log (role DESKTOP) and refreshes. */
    void act(Result r) {
        if (accounts != null) {
            String who = me != null
                    ? me.name
                    : officerField.getText().isBlank()
                            ? (m.officer() == null ? "desktop" : m.officer())
                            : officerField.getText().trim();
            accounts.record(m.now(), who, me != null ? me.role.name() : "DESKTOP", "desktop", r.message, r.ok);
        }
        if (r.ok && autosave != null) autosave.now(); // what a person decided is on the disk at once
        say((r.ok ? "" : REFUSED) + r.message);
        refresh();
    }

    /**
     * Shows a short message at the bottom of the window for a few seconds, a refusal for longer. Every message stays for its own
     * time: an alert that comes right after a click must not cover "Refused: ..." before it was read.
     */
    void say(String text) {
        Label t = new Label(text);
        t.getStyleClass().add("toast");
        t.setWrapText(true);
        t.setMaxWidth(720);
        var shown = toasts.getChildren();
        shown.removeIf(n -> ((Label) n).getText().equals(text));
        if (shown.size() > 3)
            shown.remove(shown.stream()
                    .filter(n -> !((Label) n).getText().startsWith(REFUSED))
                    .findFirst()
                    .orElse(shown.get(0)));
        shown.add(t);
        PauseTransition end = new PauseTransition(Duration.seconds(text.startsWith(REFUSED) ? 8 : 3.5));
        end.setOnFinished(e -> shown.remove(t));
        end.play();
    }

    private static final String REFUSED = "Refused: ";

    /** Fills a report under the monitor's lock. */
    private void report(String title, java.util.function.Supplier<String> body) {
        try (var lockHeld = m.write()) {
            reportOut.setText(m.venueName().toUpperCase(Locale.ROOT) + " - " + title + "\nGenerated "
                    + m.now().format(HistoryEntry.FORMAT) + "\n\n" + body.get());
        }
    }

    /** Fills the data-structure view under the monitor's lock. */
    private void ds(java.util.function.Supplier<String> body) {
        try (var lockHeld = m.write()) {
            dsOut.setText(body.get());
        }
    }

    /** Saves now on a background thread and reports the outcome. */
    private void save() {
        Thread t = new Thread(
                () -> {
                    Result r = saveNow();
                    Platform.runLater(() -> act(r));
                },
                "save");
        t.setDaemon(true);
        t.start();
    }

    /** @return the outcome of saving now on the calling thread */
    private Result saveNow() {
        Database d = db;
        if (d == null) return Result.fail("Running in memory only: nothing can be saved.");
        try {
            d.save(m);
            return Result.ok("Saved " + m.venueName() + ".");
        } catch (Exception e) {
            return Result.fail("Save failed: " + Database.explain(e));
        }
    }

    /** Connects the venue that is loaded: its sensors, its radio gateway and the duty officer's phone. */
    private void connect(VenueProfile p) {
        if (p == null) return;
        if (p.notifyUrl != null) {
            notifier = new crowdwatch.core.Notifier(m, p.notifyUrl, p.notifyMinutes);
            notifier.start();
        }
        if (p.gateway != null) {
            gateway = new crowdwatch.net.HttpGatewayChannel(p.gateway);
            m.addChannel(gateway);
        }
        feeds = crowdwatch.feed.Feeds.start(m, p.feeds, t -> Platform.runLater(() -> say(t)));
    }

    /** Before another venue is loaded: its tasks and alerts must not go to this one's radio and phone, or the reverse. */
    private void disconnect() {
        crowdwatch.feed.Feeds.stopAll(feeds);
        feeds = null;
        if (notifier != null) notifier.stop();
        notifier = null;
        if (gateway != null) m.removeChannel(gateway);
        gateway = null;
    }

    private void startAutosave() {
        autosave = crowdwatch.db.Autosave.start(
                m, () -> db, why -> Platform.runLater(() -> say("Autosave: save failed: " + why)));
        if (api != null) { // a network server that runs on belongs to the venue shown now
            api.setDatabase(db);
            api.setSaver(autosave);
        }
    }

    /** Switches to another venue (checks its database first, offers to save the current one). */
    private void switchVenue(VenueProfile p) {
        Database next = App.openDatabase(p.code);
        if (next != null) {
            try {
                next.check();
            } catch (Exception e) {
                if (!askMemoryOnly("The database for " + p.name + " cannot be used: " + Database.explain(e))) return;
                next = null;
            }
        }
        if (db != null && confirm("Save " + m.venueName() + " before switching?")) {
            Result r = saveNow();
            if (!r.ok && !confirm(r.message + "\nSwitch anyway and lose the unsaved changes?")) return;
        }
        sim.stop();
        // no save may run during the switch: it could write the old venue into the new folder, and
        // Database.load takes the database's lock before the monitor's, so the monitor's lock is not
        // held around it here (that order, against a save, could deadlock)
        if (autosave != null) autosave.stop(30);
        String note;
        disconnect();
        try (var lockHeld = m.write()) {
            db = next;
        }
        try {
            note = App.loadOrSeed(m, next, p);
        } catch (IllegalStateException e) {
            db = null;
            note = e.getMessage() + " " + App.loadOrSeed(m, null, p);
        }
        connect(m.venue());
        if (autosave != null) startAutosave();
        try {
            openAccounts();
        } catch (java.io.IOException e) { // the accounts opened before stay in use
            error("The accounts cannot be read again", String.valueOf(e.getMessage()));
        }
        venueChanged();
        say(note);
    }

    /** Offers to save, stops the background work and closes the program. */
    private void exit() {
        if (db != null) {
            javafx.scene.control.Alert a = new javafx.scene.control.Alert(
                    javafx.scene.control.Alert.AlertType.CONFIRMATION,
                    "Save before exit?",
                    ButtonType.YES,
                    ButtonType.NO,
                    ButtonType.CANCEL);
            a.setHeaderText(null);
            ButtonType c = a.showAndWait().orElse(ButtonType.CANCEL);
            if (c == ButtonType.CANCEL) return;
            if (c == ButtonType.YES) {
                Result r = saveNow();
                if (!r.ok && !confirm(r.message + "\nExit anyway and lose the unsaved changes?")) return;
            }
        }
        if (autosave != null) autosave.stopNow();
        if (watchdog != null) watchdog.stop();
        sim.stop();
        if (api != null) api.stop();
        if (m != null) m.awaitListeners(1000);
        if (accounts != null) accounts.finishAudit();
        if (db != null) stopDatabases.run();
        endProcess.run();
    }

    /** @return true if the user answers OK to a question */
    boolean confirm(String q) {
        javafx.scene.control.Alert a = new javafx.scene.control.Alert(
                javafx.scene.control.Alert.AlertType.CONFIRMATION, q, ButtonType.OK, ButtonType.CANCEL);
        a.setHeaderText(null);
        a.setTitle("CrowdWatch");
        return a.showAndWait().orElse(ButtonType.CANCEL) == ButtonType.OK;
    }

    /** Replaces a table's rows and keeps the selected row (matched by key). */
    static <T> void keepSelection(TableView<T> table, T[] rows, Function<T, String> key) {
        T sel = table.getSelectionModel().getSelectedItem();
        table.getItems().setAll(rows);
        if (sel == null) return;
        for (T r : rows)
            if (key.apply(r).equals(key.apply(sel))) {
                table.getSelectionModel().select(r);
                return;
            }
    }

    /** Adds the incident columns to a table. */
    void incidentColumns(TableView<IncRow> t) {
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

    /** @return a text column */
    private static <T> TableColumn<T, String> col(String title, double width, Function<T, String> value) {
        TableColumn<T, String> c = new TableColumn<>(title);
        c.setPrefWidth(width);
        c.setCellValueFactory(d -> new SimpleStringProperty(value.apply(d.getValue())));
        return c;
    }

    /** @return a column showing a coloured pill */
    private static <T> TableColumn<T, T> pillCol(
            String title, double width, Function<T, String> text, Function<T, String> level) {
        TableColumn<T, T> c = new TableColumn<>(title);
        c.setPrefWidth(width);
        c.setCellValueFactory(d -> new ReadOnlyObjectWrapper<>(d.getValue()));
        c.setCellFactory(x -> new TableCell<>() {
            protected void updateItem(T r, boolean empty) {
                super.updateItem(r, empty);
                setText(null);
                setGraphic(empty || r == null ? null : pill(text.apply(r), level.apply(r)));
            }
        });
        return c;
    }

    /** @return a small coloured label for a level, priority or status */
    static Label pill(String text, String level) {
        Label l = new Label(text);
        l.setMinWidth(Region.USE_PREF_SIZE);
        l.getStyleClass().addAll("pill", "lvl-" + level);
        return l;
    }

    /** @return the pill colour for a priority */
    static String priorityClass(Priority p) {
        return p == Priority.CRITICAL ? "CRITICAL" : p == Priority.HIGH ? "HIGH" : "NORMAL";
    }

    /** @return a status chip; clicking it opens a view (if given) */
    private Button chip(String text, String style, String target) {
        Button b = new Button(text);
        b.getStyleClass().addAll("chip", style);
        if (target != null) b.setOnAction(e -> show(target));
        else b.setFocusTraversable(false);
        return b;
    }

    /** @return a full-width banner */
    private static Node banner(String text, String style) {
        HBox h = new HBox(new Label(text));
        h.getStyleClass().add(style);
        return h;
    }

    /** @return one alert as a row with a coloured dot */
    static Node alertRow(Alert a) {
        Region dot = new Region();
        String lvl = switch (a.kind) {
            case SOS, NO_ACK, SUPERVISION, DELIVERY, EVACUATION -> "CRITICAL";
            case CROWD, TREND, AUTO_DISPATCH, ESCALATED, NO_UNIT -> "HIGH";
            case CLEARED -> "LOW";
            default -> "NORMAL";
        };
        dot.getStyleClass().addAll("dot", "lvl-" + lvl);
        Label when = new Label(a.time.format(HistoryEntry.FORMAT) + "  -  " + a.kind);
        when.getStyleClass().add("sub");
        Label text = new Label(a.text);
        text.setWrapText(true);
        HBox row = new HBox(10, dot, new VBox(2, when, text));
        row.setPadding(new Insets(8, 0, 8, 0));
        row.setStyle("-fx-border-color: -cw-border transparent transparent transparent");
        return row;
    }

    /** @return a card with a title and content */
    static VBox card(String title, Node... content) {
        VBox v = new VBox(10);
        v.getStyleClass().add("card");
        v.getChildren().add(sectionLabel(title));
        v.getChildren().addAll(content);
        return v;
    }

    /** @return a bold section heading */
    static Label sectionLabel(String text) {
        Label l = new Label(text);
        l.getStyleClass().add("section-title");
        return l;
    }

    /** @return a small grey label */
    static Label sub(String text) {
        Label l = new Label(text);
        l.getStyleClass().add("sub");
        l.setWrapText(true);
        return l;
    }

    /** @return a label that wraps long text */
    static Label wrap(String text) {
        Label l = new Label(text);
        l.setWrapText(true);
        return l;
    }

    /** @return a two-column form grid */
    static GridPane grid() {
        GridPane g = new GridPane();
        g.setHgap(10);
        g.setVgap(8);
        return g;
    }

    /** @return a styled button with an action (the action may be set later) */
    static Button button(String text, String style, javafx.event.EventHandler<javafx.event.ActionEvent> action) {
        Button b = new Button(text);
        b.getStyleClass().add(style);
        b.setMinWidth(Region.USE_PREF_SIZE); // in a narrow window it said "..." and nobody knew which button it was
        if (action != null) b.setOnAction(action);
        return b;
    }

    /** Controls in a row that goes on in the next line where there is no room. */
    static FlowPane flow(Node... controls) {
        FlowPane f = new FlowPane(8, 8, controls);
        f.setAlignment(Pos.CENTER_LEFT);
        f.setRowValignment(javafx.geometry.VPos.CENTER);
        f.setPrefWrapLength(300);
        for (Node n : controls) if (n instanceof Label l) l.setMinWidth(Region.USE_PREF_SIZE);
        return f;
    }

    /** @return the number in a text field, or -1 if it is not a number (the monitor then refuses it) */
    private static int num(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return -1;
        }
    }
}
