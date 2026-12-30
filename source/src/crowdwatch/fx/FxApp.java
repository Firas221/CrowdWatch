package crowdwatch.fx;

import static crowdwatch.fx.Widgets.*;

import java.io.File;
import java.util.Locale;
import javafx.animation.PauseTransition;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.stage.FileChooser;
import javafx.stage.Stage;
import javafx.stage.Window;
import javafx.util.Duration;
import crowdwatch.core.*;
import crowdwatch.db.Database;
import crowdwatch.ds.LinkedList;
import crowdwatch.gui.App;
import crowdwatch.gui.VenueChoice;
import crowdwatch.model.*;
import crowdwatch.model.Enums.*;
import crowdwatch.model.Alert;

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
    final AccountDialogs accountDialogs = new AccountDialogs(this);
    private Stage stage;
    private Scene scene;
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
    private final AreasScreen areas = new AreasScreen(this);
    private final IncidentsScreen incidents = new IncidentsScreen(this);
    private final UnitsScreen units = new UnitsScreen(this);
    private final RoutesScreen routes = new RoutesScreen(this);
    private final AlertsScreen alerts = new AlertsScreen(this);
    private final ReportsScreen reports = new ReportsScreen(this);
    private final ServerScreen server = new ServerScreen(this);
    // the details panel of the open incident
    private final IncidentDrawer drawer = new IncidentDrawer(this);
    // the venue drawing (see VenueMap), made when first shown
    private VenueMap mapView;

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
        soundAgain.setCycleCount(javafx.animation.Animation.INDEFINITE);
        soundAgain.play();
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

    // the calls for help that somebody has opened here
    private final java.util.Set<Integer> seenCalls = new java.util.HashSet<>();

    // an SOS sounds again and again until somebody has opened it, or is there: one beep is easily missed
    private final javafx.animation.Timeline soundAgain =
            new javafx.animation.Timeline(new javafx.animation.KeyFrame(javafx.util.Duration.seconds(15), e -> soundCalls()));

    /** @return how many calls for help nobody has opened here yet */
    int soundCalls() {
        int n = 0;
        if (m != null) for (Incident i : m.openCalls()) if (!seenCalls.contains(i.id)) n++;
        if (n > 0) java.awt.Toolkit.getDefaultToolkit().beep();
        return n;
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
            areas.build(),
            incidents.build(),
            units.build(),
            routes.build(),
            emergency.build(),
            alerts.build(),
            reports.build(),
            reports.buildStructures(),
            server.build()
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
        // SOS stays in sight, however far the page is scrolled; and an open incident lies over the page, not over the buttons
        StackPane under = new StackPane(page, drawer.pane);
        VBox.setVgrow(under, javafx.scene.layout.Priority.ALWAYS);
        shell.setCenter(new VBox(pageHeader(), under));
        drawer.pane.getStyleClass().add("drawer");
        drawer.pane.setPrefWidth(420);
        drawer.pane.setMaxWidth(420);
        drawer.pane.setVisible(false);
        StackPane.setAlignment(drawer.pane, Pos.CENTER_RIGHT);
        toasts.setAlignment(Pos.BOTTOM_CENTER);
        toasts.setFillWidth(false); // each as wide as its text
        toasts.setMaxSize(Region.USE_PREF_SIZE, Region.USE_PREF_SIZE);
        toasts.setMouseTransparent(true); // what is behind a message can still be pressed
        StackPane.setAlignment(toasts, Pos.BOTTOM_CENTER);
        StackPane.setMargin(toasts, new Insets(0, 0, 24, 0));
        root.getChildren().setAll(shell, toasts);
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
        Button report = button("Report incident", "btn", e -> incidents.reportDialog());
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

    private static final String NOT_OURS = "Somebody else, or not known";

    /** Who calls for help by radio: one of the units on duty, which is not sent to itself then, or somebody else. */
    ComboBox<String> callerChooser() {
        ComboBox<String> c = chooser(NOT_OURS);
        c.setOnShowing(e -> {
            String now = c.getValue();
            c.getItems().setAll(NOT_OURS);
            try (var lockHeld = m.read()) {
                for (Unit u : m.unitTree().inOrder())
                    if (u.status != UnitStatus.OFF_DUTY) c.getItems().add(u.id + " - " + u.name + " (" + u.area.id + ")");
            }
            c.setValue(now);
        });
        return c;
    }

    /** @return the unit chosen with {@link #callerChooser}, or null */
    static String caller(ComboBox<String> c) {
        return c.getValue() == null || c.getValue().equals(NOT_OURS) ? null : c.getValue().split(" - ")[0];
    }

    /** Opens the details panel for an incident. */
    void openIncident(int num) {
        seenCalls.add(num);
        drawer.open(num);
    }

    /** Jumps to an area, unit or incident by ID. */
    private void search(String text) {
        String q = text == null ? "" : text.trim().toUpperCase(Locale.ROOT);
        if (q.isEmpty()) return;
        try (var lockHeld = m.write()) {
            if (m.findArea(q) != null) {
                show("areas");
                areas.choose(q);
                return;
            }
            if (m.findUnit(q) != null) {
                units.choose(q);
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
        seenCalls.clear();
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
            String first = firstPublic == null ? null : firstPublic.id;
            areas.venueChanged(ids, first);
            emergency.venueChanged(zones);
            routes.venueChanged(ids, first, lastPublic == null ? null : lastPublic.id);
            units.venueChanged(ids);
            server.venueChanged();
            if (officerField.getText().isBlank() && m.officer() != null) officerField.setText(m.officer());
        }
        refresh();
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
            IncidentsScreen.IncRow[] inc = incidents.rows();
            switch (view) {
                case "overview" -> overview.refresh(inc);
                case "areas" -> areas.refresh();
                case "incidents" -> incidents.refresh(inc);
                case "units" -> units.refresh();
                case "emergency" -> emergency.refresh();
                case "alerts" -> alerts.refresh();
                case "settings" -> server.refresh();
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
        // an SOS stays in sight on every page until somebody is there
        for (Incident i : m.openCalls()) {
            int id = i.id;
            Button open = button("Open", "btn", e -> openIncident(id));
            HBox line = new HBox(
                    12,
                    new Label("SOS " + i + " at " + i.area.id + " - "
                            + (i.unitId == null
                                    ? "NOBODY IS ON THE WAY"
                                    : i.unitId + (i.acknowledged != null ? " is on the way" : " was sent and has not answered yet"))),
                    open);
            line.setAlignment(Pos.CENTER_LEFT);
            line.getStyleClass().add("banner-bad");
            banners.getChildren().add(line);
        }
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
        areas.choose(areaId);
    }

    // ================================================================ actions and helpers

    /** @return the officer name typed in the top bar */
    String officer() {
        return officerField.getText();
    }

    /** @return the window, for the dialogs that open in front of it */
    Stage stage() {
        return stage;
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
        server.serve();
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
    String approver() {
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
        java.util.regex.Matcher call = java.util.regex.Pattern.compile("^I(\\d+) SOS at ").matcher(r.message);
        if (r.ok && call.find()) seenCalls.add(Integer.parseInt(call.group(1))); // whoever has typed it in here knows of it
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

    /** Saves now on a background thread and reports the outcome. */
    void save() {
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
        server.serve();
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
        areas.stopSensors();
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
        soundAgain.stop();
        if (watchdog != null) watchdog.stop();
        areas.stopSensors();
        server.stopServer();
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

    /** @return a status chip; clicking it opens a view (if given) */
    private Button chip(String text, String style, String target) {
        Button b = new Button(text);
        b.getStyleClass().addAll("chip", style);
        if (target != null) b.setOnAction(e -> show(target));
        else b.setFocusTraversable(false);
        return b;
    }
}
