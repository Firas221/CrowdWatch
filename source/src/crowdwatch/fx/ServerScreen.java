package crowdwatch.fx;

import static crowdwatch.fx.Widgets.*;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.Result;
import crowdwatch.core.VenueProfile;
import crowdwatch.db.Database;
import crowdwatch.gui.App;
import crowdwatch.util.KeepAwake;
import crowdwatch.util.OwnAddress;
import javafx.scene.Node;
import javafx.scene.control.*;
import javafx.scene.layout.*;

/** The settings of the venue, and the network server for browsers and phones that this console can start. */
final class ServerScreen {
    private final FxApp app;
    private crowdwatch.net.ApiServer api;
    private final CheckBox automationBox = new CheckBox("Automatic dispatch on crowd levels");
    private final Label serverState = new Label("Server not started");
    private final Label settingsText = new Label();

    ServerScreen(FxApp app) {
        this.app = app;
    }

    private CrowdMonitor m() {
        return app.monitor();
    }

    /** Venue and server: settings of the venue, automation switch, network server control, save. */
    Node build() {
        automationBox.setOnAction(e -> {
            Result in = app.asOfficer(() -> m().officerCheckIn(app.officer()));
            if (!in.ok) {
                automationBox.setSelected(m().automation());
                app.act(in);
                return;
            }
            m().setAutomation(automationBox.isSelected());
            app.act(Result.ok("Automatic dispatch " + (automationBox.isSelected() ? "ON" : "OFF") + "."));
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
            app.say("Server stopped.");
        });
        Button save = button("Save now", "btn", e -> app.save());
        serverState.getStyleClass().add("sub");
        GridPane g = grid();
        g.addRow(0, new Label("Port"), port);
        g.addRow(1, new Label("Keys"), flow(ctl, scout));
        g.addRow(2, new Label(""), https);
        g.addRow(3, new Label(""), flow(start, stop));
        Button users = button("Users and roles...", "btn", e -> app.accountDialogs.usersDialog());
        Button devices = button("Scout device codes...", "btn", e -> app.accountDialogs.deviceDialog());
        Button audit = button("Audit log...", "btn", e -> app.accountDialogs.auditDialog());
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
        if (!app.allowed(crowdwatch.net.Accounts.Role.OFFICER)) return;
        try {
            if (api != null) api.stop();
            boolean logins = app.accounts() != null && app.accounts().hasUsers();
            if (ctl.getText().isBlank()
                    && !logins
                    && !app.confirm(
                            "No users and no control key: anyone on the network can read and change everything. Start anyway (demonstration only)?"))
                return;
            api = new crowdwatch.net.ApiServer(m(), ctl.getText(), scout.getText(), crowdwatch.net.ApiServer.RATE_LIMIT);
            api.setAccounts(app.accounts());
            api.setDatabase(app.database());
            api.setSaver(app.autosave());
            api.setDataFolder(App.data());
            if (ctl.getText().isBlank() && !logins) api.openToAll(); // confirmed above
            int p = api.start(Integer.parseInt(port.getText().trim()), https.isSelected() ? App.tls(m()) : null);
            String base = OwnAddress.base("localhost:" + p, https.isSelected());
            serverState.setText(
                    "Server running on port " + p + (logins ? ", personal logins on" : "") + ". "
                            + (base == null
                                    ? "This computer is not connected to a network: phones cannot reach it."
                                    : "Dashboard " + base + "/   scouts " + base + "/scout"
                                            + (base.startsWith("http://")
                                                    ? "\nNOT ENCRYPTED: others in the same network can read passwords and what phones send. For real use choose HTTPS."
                                                    : "")));
            app.say("Server started on port " + p + ".");
            KeepAwake.start(m()::systemAlert);
        } catch (Exception ex) {
            app.say("Server not started: " + ex.getMessage());
        }
    }

    /** @return the venue's settings as shown on the Venue and server screen */
    private String settingsSummary() {
        VenueProfile v = m().venue();
        int[] t = m().thresholds();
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
                + (app.database() == null
                        ? "NONE - running in memory, nothing is saved"
                        : App.DATA_DIR + "/" + Database.safeName(v.code) + ", saved at once after what you do here, "
                                + crowdwatch.db.Autosave.AFTER_CHANGE_SECONDS + " s after any other change and every "
                                + App.AUTOSAVE_SECONDS + " s");
    }

    /** Shows the settings of a newly loaded venue; called under the monitor's lock. */
    void venueChanged() {
        settingsText.setText(settingsSummary());
    }

    /** Redraws what can change; called under the monitor's lock. */
    void refresh() {
        automationBox.setSelected(m().automation());
    }

    /** A network server that is running goes on with the venue, the users and the database that are in use now. */
    void serve() {
        if (api == null) return;
        api.setAccounts(app.accounts());
        api.setDatabase(app.database());
        api.setSaver(app.autosave());
    }

    /** Stops the network server when the program ends. */
    void stopServer() {
        if (api != null) api.stop();
    }
}
