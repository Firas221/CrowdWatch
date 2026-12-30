package crowdwatch.fx;

import static crowdwatch.fx.Widgets.*;

import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import crowdwatch.core.Result;
import crowdwatch.db.Database;
import crowdwatch.gui.App;
import crowdwatch.net.Accounts;

/**
 * The desktop console's account dialogs: signing in (with two-step set-up), users and roles, scout
 * device codes and the audit log. They work on the accounts of the venue the {@link FxApp} shows.
 */
final class AccountDialogs {
    private final FxApp app;

    AccountDialogs(FxApp app) {
        this.app = app;
    }

    /** Users and roles: lists the users and adds or changes one. */
    void usersDialog() {
        if (!app.allowed(Accounts.Role.ADMIN)) return;
        if (app.accounts() == null) {
            app.say("The accounts file cannot be read: " + App.ACCOUNTS_FILE.toAbsolutePath());
            return;
        }
        StringBuilder list = new StringBuilder();
        for (Accounts.User u : app.accounts().users())
            list.append(u.name)
                    .append("  ")
                    .append(u.role)
                    .append(u.active ? "" : "  (switched off)")
                    .append('\n');
        TextArea current =
                new TextArea(list.length() == 0 ? "No users yet: the first one should be an ADMIN." : list.toString());
        current.setEditable(false);
        current.setPrefRowCount(6);
        TextField name = new TextField();
        ComboBox<Accounts.Role> role = new ComboBox<>(FXCollections.observableArrayList(Accounts.Role.values()));
        role.setValue(Accounts.Role.OPERATOR);
        PasswordField pw = new PasswordField(), pw2 = new PasswordField();
        pw.setPromptText("empty keeps the current password");
        CheckBox active = new CheckBox("Can sign in");
        active.setSelected(true);
        GridPane g = grid();
        g.addRow(0, new Label("User name"), name);
        g.addRow(1, new Label("Role"), role);
        g.addRow(2, new Label("Password"), pw);
        g.addRow(3, new Label("Again"), pw2);
        g.addRow(4, new Label(""), active);
        if (!app.dialog("Users and roles", new VBox(10, current, g))) return;
        if (!pw.getText().equals(pw2.getText())) {
            app.act(Result.fail("The two passwords differ - nothing changed."));
            return;
        }
        String done = app.accounts()
                .setUser(name.getText(), role.getValue(), pw.getText().isEmpty() ? null : pw.getText());
        if (done == null) done = app.accounts().setActive(name.getText(), active.isSelected());
        app.act(
                done == null
                        ? Result.ok("User " + name.getText().trim() + " saved as " + role.getValue()
                                + (active.isSelected() ? "." : " (switched off)."))
                        : Result.fail(done));
    }

    /** Scout device codes: issues or cancels the code of one unit's phone. */
    void deviceDialog() {
        if (!app.allowed(Accounts.Role.OFFICER)) return;
        if (app.accounts() == null) {
            app.say("The accounts file cannot be read.");
            return;
        }
        ComboBox<String> unit = new ComboBox<>();
        try (var lockHeld = app.monitor().write()) {
            unit.getItems().setAll(app.monitor().unitTree().keysInOrder().toArray(new String[0]));
        }
        if (!unit.getItems().isEmpty()) unit.setValue(unit.getItems().get(0));
        CheckBox cancel = new CheckBox("Cancel the unit's code instead of issuing a new one");
        if (!app.dialog("Scout device codes", new VBox(10, new Label("Unit"), unit, cancel)) || unit.getValue() == null)
            return;
        String u = unit.getValue();
        if (cancel.isSelected()) {
            app.act(
                    app.accounts().revokeDevice(u)
                            ? Result.ok("Device code of " + u + " cancelled." + app.accounts().notSavedYet())
                            : Result.fail(u + " has no device code."));
            return;
        }
        String code = app.accounts().issueDevice(u);
        app.act(Result.ok("New device code issued for " + u + "." + app.accounts().notSavedYet()));
        TextField shown = new TextField(code);
        shown.setEditable(false);
        shown.setStyle("-fx-font-size: 22px; -fx-font-family: monospace;");
        app.dialog(
                "Device code for " + u,
                new VBox(
                        10,
                        new Label(
                                "Type this code on the scout phone of " + u + ". It replaces the unit's earlier code."),
                        shown));
    }

    /** Audit log: the newest entries from the venue's database (or from memory). */
    void auditDialog() {
        if (!app.allowed(Accounts.Role.OFFICER)) return;
        String[] lines = null;
        Database d = app.database();
        if (d != null)
            try {
                lines = d.audit().read(300);
            } catch (Exception ignored) {
                // the database could not be read: fall back to the entries held in memory below
            }
        if (lines == null && app.accounts() != null) {
            Accounts.Entry[] e = app.accounts().recentAudit(300);
            lines = new String[e.length];
            for (int k = 0; k < e.length; k++) lines[k] = e[k].toString();
        }
        String check = app.accounts() == null ? "" : app.accounts().checkAudit() + "\n\n";
        TextArea t = new TextArea(
                check + (lines == null || lines.length == 0 ? "No entries yet." : String.join("\n", lines)));
        t.setEditable(false);
        t.setPrefSize(900, 500);
        t.setStyle("-fx-font-family: monospace;");
        app.dialog("Audit log (newest first)", t);
    }

    /**
     * Asks for a user name, password and (when needed) the authenticator code until they are right.
     *
     * @return the user, or null if cancelled
     */
    Accounts.Who signIn(String title, String action) {
        TextField user = new TextField();
        PasswordField pw = new PasswordField();
        TextField code = new TextField();
        Label codeLabel = new Label("Code from the authenticator app");
        Label msg = new Label("");
        msg.setStyle("-fx-text-fill: #FF4D5E;");
        shown(codeLabel, false);
        shown(code, false);
        while (true) {
            GridPane g = new GridPane();
            g.setHgap(8);
            g.setVgap(8);
            g.addRow(0, new Label("User name"), user);
            g.addRow(1, new Label("Password"), pw);
            g.addRow(2, codeLabel, code);
            if (!ask(title, new VBox(10, g, msg), user.getText().isEmpty() ? user : pw)) return null;
            String name = user.getText().trim(), password = pw.getText();
            String typed = code.isVisible() ? code.getText().trim() : null;
            Accounts.Approval a = meanwhile(() -> app.accounts()
                    .approve(name, password, typed, app.monitor().now(), action));
            if (a.who() != null) return a.who().setUpOnly ? setUpTwoStep(a.who()) : a.who();
            if (a.needCode()) {
                shown(codeLabel, true);
                shown(code, true);
                code.clear();
            } else pw.clear();
            msg.setText(Character.toUpperCase(a.refused().charAt(0)) + a.refused().substring(1) + ".");
        }
    }

    /**
     * Runs something that may take seconds, such as a company directory that does not answer, while the windows go on
     * working: an operator's desk must not freeze because somebody signs in.
     */
    @SuppressWarnings("unchecked")
    private static <T> T meanwhile(java.util.function.Supplier<T> slow) {
        Object loop = new Object();
        Throwable[] failed = {null};
        Thread t = new Thread(
                () -> {
                    T[] r = (T[]) new Object[1];
                    try {
                        r[0] = slow.get();
                    } catch (Throwable e) {
                        failed[0] = e;
                    }
                    Platform.runLater(() -> Platform.exitNestedEventLoop(loop, r[0]));
                },
                "sign-in check");
        t.setDaemon(true);
        t.start();
        T result = (T) Platform.enterNestedEventLoop(loop);
        if (failed[0] != null) throw new IllegalStateException("the password could not be checked", failed[0]);
        return result;
    }

    /**
     * Sets up the two-step sign-in that the user's role requires: shows the key for the
     * authenticator app and asks for the code it shows.
     *
     * @return the user, now with all their rights, or null if cancelled
     */
    private Accounts.Who setUpTwoStep(Accounts.Who w) {
        String name = w.name, secret = app.accounts().startTwoStep(name);
        TextField key = new TextField(secret);
        key.setEditable(false);
        TextField link = new TextField(Accounts.twoStepLink(name, secret));
        link.setEditable(false);
        TextField code = new TextField();
        Label msg = new Label(
                "Your role needs two-step sign-in. Add CrowdWatch to an authenticator app with this key, then enter the code it shows.");
        msg.setWrapText(true);
        msg.setMaxWidth(420);
        while (true) {
            GridPane g = new GridPane();
            g.setHgap(8);
            g.setVgap(8);
            g.addRow(0, new Label("Key"), key);
            g.addRow(1, new Label("Link"), link);
            g.addRow(2, new Label("Code from the app"), code);
            if (!ask("Set up two-step sign-in for " + name, new VBox(10, msg, g), code)) return null;
            Accounts.Approval a = app.accounts().finishSetUp(w, code.getText().trim(), app.monitor().now());
            if (a.who() != null) return a.who();
            msg.setText(a.refused());
            code.clear();
        }
    }

    // shows the content in an OK / Cancel dialog with the focus in one field; true for OK
    private static boolean ask(String title, javafx.scene.Node content, Control focus) {
        Dialog<ButtonType> d = new Dialog<>();
        d.setTitle(title);
        d.getDialogPane().setContent(content);
        d.getDialogPane().getButtonTypes().setAll(ButtonType.OK, ButtonType.CANCEL);
        Platform.runLater(focus::requestFocus);
        return d.showAndWait().orElse(ButtonType.CANCEL) == ButtonType.OK;
    }

    // shows or hides a field and the space it takes
    private static void shown(Control c, boolean on) {
        c.setVisible(on);
        c.setManaged(on);
    }
}
