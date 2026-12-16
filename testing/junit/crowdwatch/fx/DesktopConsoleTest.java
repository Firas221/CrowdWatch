package crowdwatch.fx;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.gui.App;
import crowdwatch.model.Alert;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Enums.IncidentStatus;
import crowdwatch.model.Enums.Priority;
import crowdwatch.model.Incident;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import javafx.application.Platform;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.control.*;
import javafx.stage.Stage;
import javafx.stage.Window;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The desktop console, used the way an operator uses it: the tests press its buttons, fill its fields and answer
 * its dialogs, then check both what the monitor did and what the screen shows. One console, on the airport
 * venue with its sample data, in a fresh data folder.
 *
 * <p>Runs with or without a display. Without one (or with CROWDWATCH_FX_HEADLESS=1) JavaFX's headless platform,
 * Monocle, draws the console in memory; its jar is in testing/lib.
 */
class DesktopConsoleTest {
    private static FxApp app;
    private static Stage stage;

    @BeforeAll
    static void start() throws Exception {
        boolean display = !System.getProperty("os.name").startsWith("Linux") || System.getenv("DISPLAY") != null;
        if (!display || "1".equals(System.getenv("CROWDWATCH_FX_HEADLESS"))) headless();
        assertNotEquals(
                "crowdwatch-data",
                App.DATA_DIR,
                "run through run-junit.sh, which gives the tests their own data folder (-Dcrowdwatch.data)");
        System.setProperty("prism.order", "sw");
        CompletableFuture<Void> up = new CompletableFuture<>();
        Platform.startup(() -> up.complete(null));
        up.get(30, TimeUnit.SECONDS);
        Platform.setImplicitExit(false);
        fx(() -> {
            app = new FxApp(App.pick("airport"));
            stage = new Stage();
            app.start(stage);
            return null;
        });
        waitFor(() -> stage.isShowing(), "the main window opens");
        typeInto("Officer name", "Test Officer");
    }

    /** JavaFX's headless platform: the same controls, layout and events, drawn into memory. */
    private static void headless() {
        System.setProperty("glass.platform", "Monocle");
        System.setProperty("monocle.platform", "Headless");
        System.setProperty("headless.geometry", "1920x1200-32"); // larger than the console window
        System.setProperty("testfx.headless", "true");
        System.setProperty("java.awt.headless", "true");
    }

    @AfterAll
    static void stop() {
        if (stage != null) Platform.runLater(stage::hide);
    }

    private static CrowdMonitor m() {
        return app.monitor();
    }

    // ------------------------------------------------------------------ the tests

    @Test
    void opensOnTheVenueWithItsTenScreens() throws Exception {
        assertTrue(fx(() -> stage.getTitle()).contains("Sample International Airport"));
        List<String> screens = fx(() -> {
            List<String> t = new ArrayList<>();
            for (Node n : stage.getScene().getRoot().lookupAll(".nav-button")) t.add(((ToggleButton) n).getText());
            return t;
        });
        assertEquals(
                List.of(
                        "Overview",
                        "Areas and crowd",
                        "Incidents",
                        "Units and scouts",
                        "Routes",
                        "SOS and evacuation",
                        "Alerts",
                        "Reports",
                        "Data structures",
                        "Venue and server"),
                screens);
    }

    @Test
    void aPeopleCountTypedInIsSetAndShownInTheTable() throws Exception {
        search("GATE-B"); // opens Areas and crowd with GATE-B chosen
        typeInto("Count", "777");
        press("Set count");
        assertEquals(777, m().findArea("GATE-B").occupancy);
        String row = fx(() -> {
            for (Node n : stage.getScene().getRoot().lookupAll(".table-view"))
                for (Object r : ((TableView<?>) n).getItems())
                    if (r instanceof FxApp.AreaRow a && a.id().equals("GATE-B")) return a.toString();
            return "no row";
        });
        assertTrue(row.contains("777"), row);
    }

    @Test
    void anIncidentReportedInTheDialogCanBeEscalatedAndResolvedFromItsPanel() throws Exception {
        int before = fx(() -> m().incidentTree().size());
        pressAndAnswer("Report incident", dialog -> {
            choose(dialog, 0, "INFO");
            choose(dialog, 1, "GATE-A");
            fields(dialog).get(0).setText("Lost umbrella near gate A4");
        });
        waitFor(() -> m().incidentTree().size() == before + 1, "a new incident");
        Incident i = newest();
        assertEquals("INFO", i.category.code);
        assertEquals("GATE-A", i.area.id);
        assertEquals("Lost umbrella near gate A4", i.details);
        assertEquals(Priority.LOW, i.priority);

        search("I" + i.id); // opens its details panel
        assertTrue(texts().stream().anyMatch(t -> t.startsWith("I" + i.id + " - LOW")), "panel head");
        press("Escalate");
        assertEquals(Priority.NORMAL, i.priority);
        assertTrue(texts().stream().anyMatch(t -> t.startsWith("I" + i.id + " - NORMAL")), "panel shows NORMAL");

        waitForButton("Resolve...", () -> i.status + " " + i.history);
        pressAndAnswer("Resolve...", dialog -> fields(dialog).get(0).setText("umbrella returned"));
        waitFor(() -> i.status == IncidentStatus.RESOLVED, "the incident is resolved");
        assertTrue(i.history.toString().contains("umbrella returned"), i.history.toString());
    }

    @Test
    void anEvacuationIsStartedAfterConfirmingAndEndedFromTheEmergencyScreen() throws Exception {
        nav("SOS and evacuation");
        String zone = fx(() -> zoneChoice().getValue());
        assertNotNull(zone, "a zone is chosen");
        pressAndAnswer("Evacuate zone", dialog -> {});
        waitFor(() -> zone.equals(m().evacuationZone()), "the evacuation starts");
        assertTrue(texts().contains("EVACUATION of " + zone + " in progress. Plan sent to every unit:"));
        assertFalse(m().evacuationPlan().isEmpty());
        press("End evacuation");
        assertNull(m().evacuationZone());
        assertTrue(texts().contains("No evacuation in progress. The plan appears here when one starts."));
    }

    @Test
    void aCancelledConfirmationStartsNothing() throws Exception {
        nav("SOS and evacuation");
        pressAndCancel("Evacuate zone");
        assertNull(m().evacuationZone());
    }

    @Test
    void aLostPersonLookoutBecomesACaseThatCanBeMarkedFound() throws Exception {
        nav("SOS and evacuation");
        int before = fx(() -> m().lostCases().length);
        fx(() -> {
            comboWithPrompt("Last seen at").setValue("DUTYFREE-1");
            textAreaWithPrompt("Description").setText("Boy, about 6, red cap, speaks French");
            return null;
        });
        press("Send lookout");
        waitFor(() -> m().lostCases().length == before + 1, "a lost-person case");
        Incident c = null;
        for (Incident x : m().lostCases()) if (x.details.contains("red cap")) c = x;
        assertNotNull(c);
        Incident lost = c;
        waitFor(() -> labelTexts().stream().anyMatch(t -> t.startsWith(lost + "  MISSING")), "its tile");
        press("Mark found");
        assertNotNull(lost.foundAt, "marked found");
        waitFor(
                () -> labelTexts().stream().anyMatch(t -> t.startsWith(lost + "  FOUND at DUTYFREE-1")),
                "tile shows found");
    }

    @Test
    void theRouteScreenShowsTheShortestAndTheCrowdAwareRoute() throws Exception {
        nav("Routes");
        fx(() -> {
            comboNextTo("From").setValue("CURB-1");
            comboNextTo("To").setValue("GATE-C");
            return null;
        });
        press("Find route (Dijkstra)");
        String out = fx(() -> {
            for (Node n : stage.getScene().getRoot().lookupAll(".text-area"))
                if (((TextArea) n).getText().startsWith("Shortest walk:")) return ((TextArea) n).getText();
            return "";
        });
        CrowdMonitor.Route plain = m().route("CURB-1", "GATE-C", false);
        assertTrue(out.startsWith("Shortest walk:      " + plain.path + "  (" + plain.walk + " min)"), out);
        assertTrue(out.contains("Crowd-aware route:  "), out);
        assertTrue(out.contains("Dijkstra visit order (min-heap):"), out);
    }

    @Test
    void theAlertFilterShowsOnlyTheChosenKind() throws Exception {
        fx(() -> m().evacuate("GATE-C", "Test Officer"));
        fx(() -> m().endEvacuation("Test Officer"));
        nav("Alerts");
        pressChip("EVACUATION");
        int evac = 0;
        for (Alert a : m().alerts()) if (a.kind == AlertKind.EVACUATION) evac++;
        // the rows sit in a scroll pane, so (as with the buttons) they are found only after a layout pass
        int shown = evac;
        waitFor(() -> alertKinds().size() == shown, shown + " alert rows");
        List<String> kinds = fx(DesktopConsoleTest::alertKinds);
        assertFalse(kinds.isEmpty());
        assertEquals(evac, kinds.size(), kinds.toString());
        assertTrue(kinds.stream().allMatch("EVACUATION"::equals), kinds.toString());
        pressChip("ALL");
    }

    // ------------------------------------------------------------------ helpers

    /** Runs on the JavaFX thread and waits for the answer. */
    private static <T> T fx(Callable<T> c) throws Exception {
        CompletableFuture<T> f = new CompletableFuture<>();
        Platform.runLater(() -> {
            try {
                f.complete(c.call());
            } catch (Throwable t) {
                f.completeExceptionally(t);
            }
        });
        return f.get(20, TimeUnit.SECONDS);
    }

    private static void waitFor(BooleanSupplier ok, String what) throws Exception {
        for (int k = 0; k < 200; k++) {
            if (fx(ok::getAsBoolean)) return;
            Thread.sleep(50);
        }
        fail("timed out waiting for: " + what);
    }

    /**
     * Waits for a button to be on the main window; if it never comes, says what the window shows instead. Needed
     * because the console rebuilds the incident panel every few seconds, and the buttons inside its scroll pane
     * only become part of the scene once the next layout pass has run: a lookup made just after a rebuild finds the
     * panel's heading but not yet its buttons. Firing a button from just before a rebuild is fine: its action
     * works on the incident number, not on the old panel.
     */
    private static Button waitForButton(String text, java.util.function.Supplier<String> state) throws Exception {
        for (int k = 0; k < 200; k++) {
            Button b = fx(() -> findButton(root(), text));
            if (b != null) return b;
            Thread.sleep(50);
        }
        return fail("no button " + text + "; the window shows " + texts() + "; state: " + fx(state::get));
    }

    /** The kind shown on each alert row of the Alerts screen. */
    private static List<String> alertKinds() {
        List<String> k = new ArrayList<>();
        for (Node n : root().lookupAll(".label"))
            if (n instanceof Label l && l.getStyleClass().contains("sub") && l.getText().matches(".+  -  [A-Z_]+"))
                k.add(l.getText().replaceAll(".*  -  ", ""));
        return k;
    }

    private static Parent root() {
        return stage.getScene().getRoot();
    }

    private static Button findButton(Parent in, String text) {
        for (Node n : in.lookupAll(".button"))
            if (n instanceof Button b && text.equals(b.getText()) && b.isVisible()) return b;
        return null;
    }

    /** Presses a button on the main window, then lets the refreshes it queued run. */
    private static void press(String text) throws Exception {
        Button b = waitForButton(text, () -> "");
        fx(() -> {
            b.fire();
            return null;
        });
        fx(() -> null);
    }

    private static void pressChip(String filter) throws Exception {
        fx(() -> {
            for (Node n : root().lookupAll(".chip"))
                if (n instanceof Button b && filter.equals(b.getUserData())) b.fire();
            return null;
        });
    }

    private static void nav(String title) throws Exception {
        fx(() -> {
            for (Node n : root().lookupAll(".nav-button"))
                if (((ToggleButton) n).getText().equals(title)) ((ToggleButton) n).fire();
            return null;
        });
    }

    private static void search(String text) throws Exception {
        fx(() -> {
            for (Node n : root().lookupAll(".text-field"))
                if (n instanceof TextField t
                        && t.getPromptText() != null
                        && t.getPromptText().startsWith("Search")) {
                    t.setText(text);
                    t.fireEvent(new javafx.event.ActionEvent());
                }
            return null;
        });
        fx(() -> null);
    }

    private static void typeInto(String prompt, String text) throws Exception {
        fx(() -> {
            for (Node n : root().lookupAll(".text-field"))
                if (n instanceof TextField t && prompt.equals(t.getPromptText())) {
                    t.setText(text);
                    return null;
                }
            throw new AssertionError("no field " + prompt);
        });
    }

    private static ComboBox<String> zoneChoice() {
        return comboNextTo("Zone");
    }

    /** @return the choice box that follows a label in the same row */
    private static ComboBox<String> comboNextTo(String label) {
        for (Node n : root().lookupAll(".label"))
            if (n instanceof Label l && label.equals(l.getText()) && l.getParent() != null) {
                List<Node> row = l.getParent().getChildrenUnmodifiable();
                int k = row.indexOf(l);
                if (k + 1 < row.size() && row.get(k + 1) instanceof ComboBox<?> c) return cast(c);
            }
        throw new AssertionError("no choice after " + label);
    }

    private static ComboBox<String> comboWithPrompt(String prompt) {
        for (Node n : root().lookupAll(".combo-box"))
            if (prompt.equals(((ComboBox<?>) n).getPromptText())) return cast(n);
        throw new AssertionError("no choice " + prompt);
    }

    private static TextArea textAreaWithPrompt(String start) {
        for (Node n : root().lookupAll(".text-area"))
            if (((TextArea) n).getPromptText() != null
                    && ((TextArea) n).getPromptText().startsWith(start)) return (TextArea) n;
        throw new AssertionError("no text area " + start);
    }

    @SuppressWarnings("unchecked")
    private static ComboBox<String> cast(Node n) {
        return (ComboBox<String>) n;
    }

    /** @return the text of every label on the main window */
    private static List<String> texts() throws Exception {
        return fx(DesktopConsoleTest::labelTexts);
    }

    /** The same, on the JavaFX thread. */
    private static List<String> labelTexts() {
        List<String> t = new ArrayList<>();
        for (Node n : root().lookupAll(".label")) if (n instanceof Labeled l && l.getText() != null) t.add(l.getText());
        return t;
    }

    private static Incident newest() throws Exception {
        return fx(() -> {
            Incident last = null;
            for (Incident i : m().incidentTree().inOrder()) last = i;
            return last;
        });
    }

    private static void choose(DialogPane d, int index, String value) {
        List<ComboBox<String>> boxes = new ArrayList<>();
        for (Node n : d.lookupAll(".combo-box")) boxes.add(cast(n));
        boxes.get(index).setValue(value);
    }

    private static List<TextField> fields(DialogPane d) {
        List<TextField> f = new ArrayList<>();
        for (Node n : d.lookupAll(".text-field")) if (n instanceof TextField t) f.add(t);
        return f;
    }

    /**
     * Presses a button that opens a dialog (which waits for an answer), fills the dialog in and presses its OK
     * button.
     */
    private static void pressAndAnswer(String text, Consumer<DialogPane> fill) throws Exception {
        answer(text, d -> {
            fill.accept(d);
            ((Button) d.lookupButton(ButtonType.OK)).fire();
        });
    }

    private static void pressAndCancel(String text) throws Exception {
        answer(text, d -> ((Button) d.lookupButton(ButtonType.CANCEL)).fire());
    }

    private static void answer(String text, Consumer<DialogPane> act) throws Exception {
        // not waited for: the press only returns once the dialog is closed
        Button b = waitForButton(text, () -> "");
        Platform.runLater(b::fire);
        DialogPane d = null;
        for (int k = 0; k < 200 && d == null; k++) {
            Thread.sleep(50);
            d = fx(() -> {
                for (Window w : Window.getWindows())
                    if (w != stage
                            && w.isShowing()
                            && w.getScene() != null
                            && w.getScene().getRoot() instanceof DialogPane p) return p;
                return null;
            });
        }
        assertNotNull(d, "a dialog opens after " + text);
        DialogPane dialog = d;
        fx(() -> {
            act.accept(dialog);
            return null;
        });
        fx(() -> null);
    }
}
