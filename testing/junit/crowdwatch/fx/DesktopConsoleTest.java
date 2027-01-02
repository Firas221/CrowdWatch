package crowdwatch.fx;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.VenueProfile;
import crowdwatch.gui.App;
import crowdwatch.model.Alert;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Enums.IncidentStatus;
import crowdwatch.model.Enums.Priority;
import crowdwatch.model.Enums.Source;
import crowdwatch.model.HistoryEntry;
import crowdwatch.model.Incident;
import java.nio.file.Files;
import java.nio.file.Path;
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
import javafx.scene.input.MouseButton;
import javafx.scene.robot.Robot;
import javafx.stage.Stage;
import javafx.stage.Window;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * The desktop console, used the way an operator uses it: the tests press its buttons, fill its fields and answer
 * its dialogs, then check both what the monitor did and what the screen shows. One console, on the airport
 * venue with its sample data, in a fresh data folder.
 *
 * <p>Runs with or without a display. Without one (or with CROWDWATCH_FX_HEADLESS=1) JavaFX's headless platform,
 * Monocle, draws the console in memory; its jar is in testing/lib.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class) // the account tests add users, so they run last
class DesktopConsoleTest {
    // the order of the tests that change what later tests see (the others run first, in any order)
    private static final int VENUES = Integer.MAX_VALUE - 30,
            ACCOUNTS = Integer.MAX_VALUE - 20,
            SECOND_CONSOLE = Integer.MAX_VALUE - 10,
            QUIT = Integer.MAX_VALUE;
    private static FxApp second;
    private static Stage secondStage;
    private static final List<String> ended = new java.util.concurrent.CopyOnWriteArrayList<>();

    @org.junit.jupiter.api.io.TempDir
    Path tmp;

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
            app = new FxApp(VenueProfile.builtIn("airport"));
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

    /** Every test begins with free units, whatever the one before it has left: the check of an alarm keeps one busy. */
    @BeforeEach
    void freeUnits() throws Exception {
        fx(() -> {
            for (Incident i : m().openIncidentsByPriority()) m().resolve(i.id, "");
            return null;
        });
    }

    private static CrowdMonitor m() {
        return app.monitor();
    }

    // ------------------------------------------------------------------ the tests

    // ---------------------------------------------------------------- files, venues, a second console, quitting

    /** A file picker that answers with the given file (null: the user cancelled). */
    private static FxApp.FilePicker picking(java.io.File f) {
        return new FxApp.FilePicker() {
            public java.io.File open(Window owner) {
                return f;
            }

            public java.io.File save(Window owner, String suggestedName) {
                return f;
            }
        };
    }

    private static void use(java.io.File f) throws Exception {
        fx(() -> {
            app.files = picking(f);
            return null;
        });
    }

    // the venue map was always drawn 1100 pixels wide: it pushed the page, and half of the SOS button, out of the window
    @Test
    void theSosButtonIsInTheWindowOnEveryScreen() throws Exception {
        double before = fx(stage::getWidth);
        for (double width : new double[] {1360, 1180}) {
            fx(() -> {
                stage.setWidth(width);
                return null;
            });
            for (String screen : new String[] {
                "Overview", "Areas and crowd", "Incidents", "Units and scouts", "Routes", "SOS and evacuation", "Alerts", "Reports",
                "Data structures", "Venue and server"
            }) {
                nav(screen);
                waitFor(
                        () -> {
                            Button sos = findButton(root(), "SOS");
                            double right = sos.localToScene(sos.getLayoutBounds()).getMaxX(), edge = stage.getScene().getWidth();
                            return right > edge - 80 && right < edge - 8;
                        },
                        "the whole SOS button on " + screen + " in a window of " + width);
                ScrollPane page = fx(() -> {
                    for (Node n : root().lookupAll(".scroll-pane"))
                        if (n instanceof ScrollPane p && p.getContent() != null && p.getContent().getStyleClass().contains("content")) return p;
                    return null;
                });
                fx(() -> {
                    page.setVvalue(1);
                    root().layout();
                    javafx.geometry.Bounds sos = findButton(root(), "SOS").localToScene(findButton(root(), "SOS").getLayoutBounds());
                    assertTrue(sos.getMinY() > 0 && sos.getMaxY() < 300, screen + ", scrolled to its end: " + sos);
                    page.setVvalue(0);
                    return null;
                });
            }
        }
        fx(() -> {
            stage.setWidth(before);
            return null;
        });
    }

    // On a laptop with 1366 x 768 pixels at 150 % the window is 911 wide, and the red button said "..."
    @Test
    void everyButtonKeepsItsWordsOnASmallLaptop() throws Exception {
        double width = fx(stage::getWidth), height = fx(stage::getHeight);
        fx(() -> {
            stage.setWidth(911);
            stage.setHeight(512);
            return null;
        });
        List<String> cut = new ArrayList<>();
        try {
            for (String screen : new String[] {
                "Overview", "Areas and crowd", "Incidents", "Units and scouts", "Routes", "SOS and evacuation", "Alerts", "Reports",
                "Data structures", "Venue and server"
            }) {
                nav(screen);
                refreshNow();
                cut.addAll(fx(() -> {
                    root().applyCss();
                    root().layout();
                    List<String> c = new ArrayList<>();
                    for (Node n : root().lookupAll(".button")) {
                        if (!(n instanceof Button b) || b.getText() == null || b.getText().isEmpty() || !b.isVisible()) continue;
                        Node words = b.lookup(".text");
                        if (words instanceof javafx.scene.text.Text t && !t.getText().equals(b.getText()))
                            c.add(screen + ": \"" + b.getText() + "\" says \"" + t.getText() + "\"");
                    }
                    Button sos = findButton(root(), "SOS");
                    javafx.geometry.Bounds at = sos.localToScene(sos.getLayoutBounds());
                    if (at.getMinX() < 0 || at.getMaxX() > stage.getScene().getWidth()) c.add(screen + ": SOS is outside: " + at);
                    return c;
                }));
            }
        } finally {
            fx(() -> {
                stage.setWidth(width);
                stage.setHeight(height);
                return null;
            });
        }
        assertEquals(List.of(), cut);
    }

    // The window refreshes after every change and replaced the button that was just being pressed: with ten sensor reports a
    // second every press on "On scene", "Resolve..." or "Start evacuation" did nothing.
    @Test
    void aPressCountsAlsoWhenSomethingChangesBeforeTheRelease() throws Exception {
        int id = report("MEDICAL", "GATE-B", "pressed while a sensor reports");
        fx(() -> {
            app.openIncident(id);
            return null;
        });
        Robot mouse = fx(Robot::new);
        nav("Overview");
        Label people = fx(() -> (Label) root().lookup(".big-number"));
        hold(mouse, "On scene");
        String before = fx(people::getText);
        fx(() -> m().updateOccupancy("GATE-B", 1234, Source.STAFF));
        Thread.sleep(200);
        assertEquals(before, fx(people::getText), "nothing is drawn while the button is held");
        fx(() -> {
            mouse.mouseRelease(MouseButton.PRIMARY);
            return null;
        });
        waitFor(() -> m().findIncident(id).status == IncidentStatus.ON_SCENE, "the press counts");
        waitFor(() -> !people.getText().equals(before), "and the window shows the change");

        // a release that is never seen does not leave old figures on the screen
        fx(() -> {
            app.redraw.patience = 300;
            return null;
        });
        String then = fx(people::getText);
        hold(mouse, "Escalate");
        fx(() -> m().updateOccupancy("GATE-B", 0, Source.STAFF));
        waitFor(() -> !people.getText().equals(then), "drawn all the same");
        fx(() -> {
            app.redraw.patience = 5_000;
            mouse.mouseRelease(MouseButton.PRIMARY);
            return m().resolve(id, "the unit is free for the next test");
        });
    }

    // "Escalate" went up two steps; and the second click on a button that closes a dialog met the button behind it
    @Test
    void theSecondClickOfADoubleClickIsNotAnotherWish() throws Exception {
        int id = report("INFO", "GATE-B", "clicked twice");
        fx(() -> {
            app.openIncident(id);
            return null;
        });
        Robot mouse = fx(Robot::new);
        hold(mouse, "Escalate");
        fx(() -> {
            mouse.mouseRelease(MouseButton.PRIMARY);
            mouse.mousePress(MouseButton.PRIMARY);
            mouse.mouseRelease(MouseButton.PRIMARY);
            return null;
        });
        waitFor(() -> m().findIncident(id).priority == Priority.NORMAL, "one step up");
        Thread.sleep(700); // from here on it is not a double click any more
        assertEquals(Priority.NORMAL, fx(() -> m().findIncident(id).priority));
        Stage dialog = fx(() -> {
            Stage d = new Stage();
            d.show();
            return d;
        });
        for (Priority after : new Priority[] {Priority.NORMAL, Priority.HIGH}) {
            fx(() -> {
                dialog.close(); // by the first click; the second time it is closed already
                mouse.mousePress(MouseButton.PRIMARY);
                mouse.mouseRelease(MouseButton.PRIMARY);
                return null;
            });
            fx(() -> null); // the press has arrived: on a busy computer that takes a while, and the next one came too soon after it
            Thread.sleep(700);
            assertEquals(after, fx(() -> m().findIncident(id).priority));
        }
        fx(() -> m().resolve(id, "the unit is free for the next test"));
    }

    // the panel lay over them; in a control room an incident is open most of the time
    @Test
    void anOpenIncidentDoesNotCoverSosAndEvacuate() throws Exception {
        int id = report("MEDICAL", "GATE-B", "fainted");
        nav("Overview");
        fx(() -> {
            app.openIncident(id);
            return null;
        });
        for (double width : new double[] {1360, 1024}) {
            fx(() -> {
                stage.setWidth(width);
                return null;
            });
            for (String name : new String[] {"Report incident", "Evacuate", "SOS"})
                waitFor(
                        () -> {
                            Node drawer = root().lookup(".drawer"), b = findButton(root(), name);
                            javafx.geometry.Bounds mine = b.localToScene(b.getLayoutBounds()), its = drawer.localToScene(drawer.getLayoutBounds());
                            return drawer.isVisible() && its.getHeight() > 200 && mine.getWidth() > 30 && !mine.intersects(its);
                        },
                        name + " beside the open incident in a window of " + width);
        }
        fx(() -> {
            stage.setWidth(1360);
            return null;
        });
    }

    // after every change the panel began at the top again, and the keyboard was nowhere
    @Test
    void anOpenIncidentStaysWhereItIsBeingRead() throws Exception {
        int id = report("MEDICAL", "GATE-B", "with a long history");
        nav("Overview");
        Label people = fx(() -> (Label) root().lookup(".big-number"));
        String before = fx(people::getText);
        fx(() -> {
            for (int k = 0; k < 40; k++) m().findIncident(id).history.addLast(new HistoryEntry(m().now(), "entry " + k));
            app.openIncident(id);
            return null;
        });
        Button on = fx(() -> findButton(root(), "Escalate"));
        ScrollPane reading = fx(() -> {
            on.requestFocus();
            for (Node n = on; n != null; n = n.getParent()) if (n instanceof ScrollPane p) return p;
            return null;
        });
        fx(() -> {
            reading.setVvalue(0.5);
            return null;
        });
        fx(() -> m().updateOccupancy("GATE-B", 321, Source.STAFF));
        waitFor(() -> !people.getText().equals(before), "the window has refreshed");
        assertSame(on, fx(() -> stage.getScene().getFocusOwner()), "nothing new about it: the same button");
        assertEquals(0.5, fx(reading::getVvalue));
        fx(() -> m().acknowledge(m().findIncident(id).unitId));
        waitFor(() -> on.getScene() == null, "drawn anew");
        assertEquals("Escalate", fx(() -> ((Button) stage.getScene().getFocusOwner()).getText()));
        fx(() -> {
            ScrollPane now = null;
            for (Node n = stage.getScene().getFocusOwner(); n != null; n = n.getParent()) if (n instanceof ScrollPane p) now = p;
            assertEquals(0.5, now.getVvalue(), 0.05);
            return m().resolve(id, "the unit is free for the next test");
        });
    }

    // an alert that came right after a click covered "Refused: ..." at once
    @Test
    void aMessageDoesNotCoverTheOneBeforeIt() throws Exception {
        fx(() -> {
            app.act(crowdwatch.core.Result.fail("the unit is busy"));
            for (int i = 1; i <= 5; i++) app.say("alert " + i);
            app.say("alert 5"); // the same again: once
            return null;
        });
        java.util.function.Supplier<List<String>> shown =
                () -> labelTexts().stream().filter(t -> t.startsWith("alert ") || t.equals("Refused: the unit is busy")).toList();
        assertEquals(List.of("Refused: the unit is busy", "alert 3", "alert 4", "alert 5"), fx(shown::get));
        waitFor(() -> shown.get().equals(List.of("Refused: the unit is busy")), "the refusal stays longer than the others");
        waitFor(() -> shown.get().isEmpty(), "and goes as well");
    }

    @Test
    void aReportIsExportedToTheChosenFileOrSaysWhyNot() throws Exception {
        nav("Reports");
        press("Units");
        Path out = tmp.resolve("units.txt");
        use(out.toFile());
        press("Export to text file...");
        assertTrue(Files.readString(out).startsWith("SAMPLE INTERNATIONAL AIRPORT - UNITS"), Files.readString(out));
        assertTrue(texts().contains("Report saved to " + out));

        use(tmp.toFile()); // a folder cannot be written as a file
        press("Export to text file...");
        assertTrue(texts().stream().anyMatch(t -> t.startsWith("Not saved: ")), texts().toString());

        use(null); // cancelled
        Files.delete(out);
        press("Export to text file...");
        assertFalse(Files.exists(out));
    }

    @Test
    void countsAreImportedFromACsvFileAndBadLinesAreListed() throws Exception {
        Path csv = tmp.resolve("counts.csv");
        Files.writeString(csv, "area,count\nGATE-C,321\nNOWHERE,5\n");
        search("GATE-C");
        use(csv.toFile());
        press("Import counts from CSV...");
        assertEquals(321, fx(() -> m().findArea("GATE-C").occupancy));
        assertTrue(texts().stream().anyMatch(t -> t.startsWith("Refused: 1 imported; problems: ")), texts().toString());

        Files.writeString(csv, "GATE-C,300\n");
        press("Import counts from CSV...");
        assertTrue(texts().contains("1 readings imported."));
        use(null);
        press("Import counts from CSV..."); // cancelled: nothing happens
        assertEquals(300, fx(() -> m().findArea("GATE-C").occupancy));
    }

    private static void menu(String item) throws Exception {
        MenuItem it = fx(() -> {
            for (Node n : root().lookupAll(".menu-button"))
                if (n instanceof MenuButton b) for (MenuItem i : b.getItems()) if (item.equals(i.getText())) return i;
            return null;
        });
        assertNotNull(it, "menu item " + item);
        answerAfter(it::fire, null);
    }

    /** Fires the item; if a dialog opens, act on it. */
    private static void menuAnswering(String item, Consumer<DialogPane> act) throws Exception {
        MenuItem it = fx(() -> {
            for (Node n : root().lookupAll(".menu-button"))
                if (n instanceof MenuButton b) for (MenuItem i : b.getItems()) if (item.equals(i.getText())) return i;
            return null;
        });
        assertNotNull(it, "menu item " + item);
        answerAfter(it::fire, act);
    }

    @Test
    @Order(VENUES)
    void aBrokenVenueFileIsNotOpenedAndSaysWhy() throws Exception {
        Path bad = tmp.resolve("bad.venue");
        Files.writeString(bad, "venue: Broken\nthis is not a venue line\n");
        use(bad.toFile());
        menu("Open venue file...");
        assertTrue(texts().stream().anyMatch(t -> t.startsWith("Venue file not loaded: ")), texts().toString());
        assertEquals("airport", fx(() -> m().venue().code));
        use(null);
        menu("Open venue file..."); // cancelled
        assertEquals("airport", fx(() -> m().venue().code));
    }

    @Test
    @Order(VENUES + 1)
    void switchingVenueOffersToSaveFirstAndComesBackToWhatWasSaved() throws Exception {
        int port = startNetworkServer("desk-key");
        fx(() -> m().updateOccupancy("GATE-B", 555, crowdwatch.model.Enums.Source.STAFF));
        menuAnswering("Switch to umrah", d -> ((Button) d.lookupButton(ButtonType.OK)).fire()); // save first
        waitFor(() -> m().venue().code.equals("umrah"), "the umrah venue");
        assertTrue(fx(() -> stage.getTitle()).length() > 0);

        // the network server goes on with the new venue, and saves into its database before it says OK
        for (String text : new String[] {"on+the+phone+now", "and+a+second+one"}) {
            assertEquals(200, callForHelp(port, text));
            assertTrue(app.autosave().upToDate(), "saved when the answer came");
        }
        nav("Venue and server");
        press("Stop server");

        menuAnswering("Switch to airport", d -> ((Button) d.lookupButton(ButtonType.CANCEL)).fire()); // no save
        waitFor(() -> m().venue().code.equals("airport"), "back to the airport");
        assertEquals(555, fx(() -> m().findArea("GATE-B").occupancy), "loaded from its database, as saved");
    }

    @Test
    @Order(VENUES + 2)
    void resetToSampleDataAsksFirst() throws Exception {
        fx(() -> m().updateOccupancy("GATE-B", 556, crowdwatch.model.Enums.Source.STAFF));
        menuAnswering("Reset to sample data", d -> ((Button) d.lookupButton(ButtonType.CANCEL)).fire());
        assertEquals(556, fx(() -> m().findArea("GATE-B").occupancy));
        menuAnswering("Reset to sample data", d -> ((Button) d.lookupButton(ButtonType.OK)).fire());
        assertNotEquals(556, fx(() -> m().findArea("GATE-B").occupancy));
    }

    /**
     * A second console started as a person starts it: the venue chooser, then (users exist since the account
     * tests) the sign-in, with the two-step set-up an administrator needs.
     */
    @Test
    @Order(SECOND_CONSOLE)
    void aConsoleStartsWithTheVenueChooserAndASignInWithTwoStepSetUp() throws Exception {
        Platform.runLater(() -> {
            second = new FxApp();
            second.endProcess = () -> ended.add("ended");
            second.stopDatabases = () -> ended.add("databases stopped");
            secondStage = new Stage();
            second.start(secondStage); // waits in its dialogs until the test answers them
        });
        DialogPane choose = nextDialog(null);
        fx(() -> {
            ((ComboBox<String>) cast(choose.lookup(".combo-box"))).setValue("Stadium");
            ((Button) choose.lookupButton(ButtonType.OK)).fire();
            return null;
        });

        DialogPane signIn = nextDialog(choose);
        fx(() -> {
            fields(signIn).get(0).setText("dana");
            passwords(signIn).get(0).setText("wrong password");
            ((Button) signIn.lookupButton(ButtonType.OK)).fire();
            return null;
        });
        DialogPane again = nextDialog(signIn);
        assertTrue(
                fx(() -> dialogLabels(again)).contains("Wrong user name or password, or the account is switched off."));
        fx(() -> {
            passwords(again).get(0).setText("a long pass phrase 1");
            ((Button) again.lookupButton(ButtonType.OK)).fire();
            return null;
        });

        DialogPane setUp = nextDialog(again);
        String secret = fx(() -> fields(setUp).get(0).getText());
        fx(() -> {
            fields(setUp).get(2).setText("000000");
            ((Button) setUp.lookupButton(ButtonType.OK)).fire();
            return null;
        });
        DialogPane setUpAgain = nextDialog(setUp);
        fx(() -> {
            fields(setUpAgain).get(2).setText(crowdwatch.net.Totp.code(secret, java.time.LocalDateTime.now()));
            ((Button) setUpAgain.lookupButton(ButtonType.OK)).fire();
            return null;
        });
        waitFor(() -> secondStage.isShowing(), "the second console opens");
        assertEquals("stadium", fx(() -> second.monitor().venue().code));
        TextField officer = fx(() -> {
            for (Node n : secondStage.getScene().getRoot().lookupAll(".text-field"))
                if (n instanceof TextField t && "Officer name".equals(t.getPromptText())) return t;
            return null;
        });
        assertEquals("dana", fx(officer::getText));
        assertFalse(fx(officer::isEditable), "the signed-in user acts in their own name");
        assertTrue(ended.isEmpty());
    }

    @Test
    @Order(SECOND_CONSOLE + 1)
    void aCancelledSignInEndsTheProgram() throws Exception {
        int before = ended.size();
        Platform.runLater(() -> {
            FxApp third = new FxApp(crowdwatch.core.VenueProfile.builtIn("umrah"));
            third.endProcess = () -> ended.add("ended by the sign-in");
            third.start(new Stage());
        });
        DialogPane signIn = nextDialog(null);
        fx(() -> {
            ((Button) signIn.lookupButton(ButtonType.CANCEL)).fire();
            return null;
        });
        waitFor(() -> ended.size() == before + 1, "the program ends");
        assertEquals("ended by the sign-in", ended.get(ended.size() - 1));
    }

    @Test
    @Order(QUIT)
    void quittingAsksToSaveAndCanBeCancelled() throws Exception {
        assertNotNull(second, "the second console is open");
        java.time.LocalDateTime saved = fx(() -> second.monitor().lastSaved());
        Runnable close = () -> secondStage.fireEvent(
                new javafx.stage.WindowEvent(secondStage, javafx.stage.WindowEvent.WINDOW_CLOSE_REQUEST));
        answerAfter(close, d -> ((Button) d.lookupButton(ButtonType.CANCEL)).fire());
        assertFalse(ended.contains("ended"), "cancelled: the console stays open");
        fx(() -> second.monitor().updateOccupancy("PITCH", 0, crowdwatch.model.Enums.Source.STAFF));

        answerAfter(close, d -> ((Button) d.lookupButton(ButtonType.YES)).fire());
        waitFor(() -> ended.contains("ended"), "the program ends");
        assertEquals(List.of("databases stopped", "ended"), ended.subList(ended.size() - 2, ended.size()));
        assertNotEquals(saved, fx(() -> second.monitor().lastSaved()), "saved before it ended");
        fx(() -> {
            secondStage.hide();
            return null;
        });
    }

    @Test
    void theReportButtonsFillTheReportWithLiveData() throws Exception {
        nav("Reports");
        press("Open incidents by priority");
        assertTrue(monoText("OPEN INCIDENTS").contains("SAMPLE INTERNATIONAL AIRPORT"));
        press("Areas by crowd load");
        assertTrue(monoText("AREAS - highest").contains("GATE-A"));
        press("Units");
        assertTrue(monoText("UNITS - status").contains("A01"));
        press("Incident log");
        assertTrue(monoText("INCIDENT LOG").contains("by time reported"));
        press("Handover report");
        assertFalse(monoText("").isBlank());
    }

    @Test
    void theDataStructureButtonsShowTheLiveStructures() throws Exception {
        nav("Data structures");
        press("AVL trees");
        assertTrue(monoText("Unit AVL tree").contains("Incident AVL tree"));
        press("Distance cache and trends");
        assertTrue(monoText("Distance cache").contains("Sampled readings per area"));
        press("Queues");
        assertTrue(monoText("CRITICAL").contains("Dispatch serves CRITICAL first"));
        press("Area graph");
        assertTrue(monoText("Adjacency lists").contains("GATE-A"));
        press("Min-heap demo");
        assertTrue(monoText("Insert every area").contains("Poll order:"));
        press("Merge-sort trace");
        assertFalse(monoText("").isBlank());
    }

    @Test
    void theCardOfAUnitThatCalledForHelpSaysSo() throws Exception {
        String id = fx(() -> {
            for (crowdwatch.model.Unit u : m().unitsSorted()) if (u.free()) return u.id;
            return null;
        });
        assertNotNull(id, "a free unit");
        assertTrue(fx(() -> m().sos(null, id, "help")).ok);
        int sos = newest().id;
        nav("Units and scouts");
        assertTrue(texts().contains("CALLED FOR HELP"), texts().toString());
        assertTrue(texts().contains("I" + sos + " SOS: gets no other task until it is closed"), texts().toString());
        assertTrue(fx(() -> m().resolve(sos, "over")).ok);
        nav("Units and scouts");
        assertFalse(texts().contains("CALLED FOR HELP"));
    }

    @Test
    void aUnitFoundBySearchCanBeTakenOffDutyMovedAndAdded() throws Exception {
        String id = fx(() -> {
            for (crowdwatch.model.Unit u : m().unitsSorted())
                if (u.status == crowdwatch.model.Enums.UnitStatus.AVAILABLE) return u.id;
            return null;
        });
        assertNotNull(id, "a free unit");
        search(id); // opens Units and scouts with the unit chosen
        assertTrue(texts().stream().anyMatch(t -> t.startsWith(id + " - ")), "a card per unit");
        press("Set OFF DUTY");
        assertEquals(crowdwatch.model.Enums.UnitStatus.OFF_DUTY, fx(() -> m().findUnit(id).status));
        press("Set AVAILABLE");
        assertEquals(crowdwatch.model.Enums.UnitStatus.AVAILABLE, fx(() -> m().findUnit(id).status));
        fx(() -> {
            for (Node n : root().lookupAll(".combo-box"))
                if (n.getParent() instanceof javafx.scene.layout.Pane h
                        && h.getChildren().stream().anyMatch(c -> c instanceof Button b && "Move".equals(b.getText())))
                    cast(n).setValue("CURB-1");
            return null;
        });
        press("Move");
        assertEquals("CURB-1", fx(() -> m().findUnit(id).area.id));

        pressAndAnswer("Add unit...", d -> {
            fields(d).get(0).setText("Z9");
            fields(d).get(1).setText("Extra Steward");
            fields(d).get(2).setText("first-aid,arabic");
            assertTrue(d.lookupButton(ButtonType.OK).isDisabled(), "without a place it cannot be added");
            choose(d, 0, "CURB-1");
        });
        waitFor(() -> m().findUnit("Z9") != null, "the new unit");
        assertEquals("Extra Steward", fx(() -> m().findUnit("Z9").name));
    }

    @Test
    void aSearchForNothingSaysSo() throws Exception {
        search("NO-SUCH-THING");
        waitFor(() -> labelTexts().contains("Nothing called NO-SUCH-THING."), "the message");
    }

    @Test
    void gateCounterStepsAndAStaffObservationChangeTheArea() throws Exception {
        search("SEC-2");
        typeInto("Count", "300");
        press("Set count");
        press("+ entered"); // step 25
        assertEquals(325, fx(() -> m().findArea("SEC-2").occupancy));
        press("- left");
        press("- left");
        assertEquals(275, fx(() -> m().findArea("SEC-2").occupancy));
        press("Record observed level");
        waitFor(() -> labelTexts().stream().anyMatch(t -> t.contains("SEC-2")), "a message about SEC-2");
        press("Start simulated sensors");
        waitFor(() -> findButton(root(), "Stop simulated sensors") != null, "the button turns into Stop");
        press("Stop simulated sensors");
        waitFor(() -> labelTexts().contains("Simulated sensors stopped."), "stopped");
    }

    @Test
    void theThemeButtonSwitchesBetweenLightAndDark() throws Exception {
        boolean dark = fx(() -> root().getStyleClass().contains("dark"));
        press(dark ? "Light" : "Dark");
        assertEquals(!dark, fx(() -> root().getStyleClass().contains("dark")));
        press(dark ? "Dark" : "Light");
        assertEquals(dark, fx(() -> root().getStyleClass().contains("dark")));
    }

    @Test
    void theServerStartsAndStopsAndTheVenueIsSavedOnRequest() throws Exception {
        nav("Venue and server");
        fx(() -> {
            for (Node n : root().lookupAll(".text-field"))
                if (n instanceof TextField t && "8080".equals(t.getText())) t.setText("0"); // any free port
            return null;
        });
        typeInto("Control key", "desk-key");
        press("Start server");
        waitFor(() -> labelTexts().stream().anyMatch(t -> t.startsWith("Server started on port")), "the server starts");
        press("Stop server");
        waitFor(() -> labelTexts().contains("Server stopped."), "the server stops");

        press("Save now");
        waitFor(() -> labelTexts().contains("Saved Sample International Airport."), "saved");
    }

    @Test
    void automaticDispatchIsSwitchedFromTheSettingsScreen() throws Exception {
        nav("Venue and server");
        boolean was = fx(() -> m().automation());
        CheckBox box = fx(() -> {
            for (Node n : root().lookupAll(".check-box"))
                if (n instanceof CheckBox c && c.getText().startsWith("Automatic dispatch")) return c;
            return null;
        });
        assertNotNull(box);
        fx(() -> {
            box.fire();
            return null;
        });
        assertEquals(!was, fx(() -> m().automation()));
        fx(() -> {
            box.fire();
            return null;
        });
        assertEquals(was, fx(() -> m().automation()));
    }

    @Test
    @Order(ACCOUNTS)
    void anAdminIsAddedInUsersAndRolesButNotWithTwoDifferentPasswords() throws Exception {
        nav("Venue and server");
        pressAndAnswer("Users and roles...", d -> {
            fields(d).get(0).setText("dana");
            passwords(d).get(0).setText("a long pass phrase 1");
            passwords(d).get(1).setText("a different one");
        });
        assertNull(fx(() -> app.accounts().user("dana")), "nothing changed");
        assertTrue(texts().contains("Refused: The two passwords differ - nothing changed."));

        pressAndAnswer("Users and roles...", d -> {
            fields(d).get(0).setText("dana");
            List<ComboBox<crowdwatch.net.Accounts.Role>> roles = new ArrayList<>();
            for (Node n : d.lookupAll(".combo-box")) roles.add(castRole(n));
            roles.get(0).setValue(crowdwatch.net.Accounts.Role.ADMIN);
            passwords(d).get(0).setText("a long pass phrase 1");
            passwords(d).get(1).setText("a long pass phrase 1");
        });
        assertEquals(crowdwatch.net.Accounts.Role.ADMIN, fx(() -> app.accounts().user("dana").role));
        assertTrue(texts().contains("User dana saved as ADMIN."));

        // the list in the dialog now shows her
        answer("Users and roles...", d -> {
            String list = ((TextArea) d.lookup(".text-area")).getText();
            assertTrue(list.startsWith("dana  ADMIN"), list);
            ((Button) d.lookupButton(ButtonType.CANCEL)).fire();
        });
    }

    @Test
    @Order(ACCOUNTS)
    void aScoutDeviceCodeIsIssuedShownAndCancelled() throws Exception {
        nav("Venue and server");
        pressAndAnswer("Scout device codes...", d -> choose(d, 0, "A03"));
        String code = shownDialogField(); // the second dialog shows the code
        assertFalse(code.isBlank());
        assertTrue(fx(() -> app.accounts().hasDevice("A03")));

        pressAndAnswer("Scout device codes...", d -> {
            choose(d, 0, "A03");
            ((CheckBox) d.lookup(".check-box")).setSelected(true);
        });
        assertFalse(fx(() -> app.accounts().hasDevice("A03")));
        assertTrue(texts().contains("Device code of A03 cancelled."));
        pressAndAnswer("Scout device codes...", d -> {
            choose(d, 0, "A03");
            ((CheckBox) d.lookup(".check-box")).setSelected(true);
        });
        assertTrue(texts().contains("Refused: A03 has no device code."));
    }

    @Test
    @Order(ACCOUNTS)
    void theAuditLogShowsTheChecksAndTheNewestEntries() throws Exception {
        nav("Venue and server");
        press("Save now"); // writes nothing to the audit, but makes sure the tables exist
        waitFor(() -> labelTexts().contains("Saved Sample International Airport."), "saved");
        answer("Audit log...", d -> {
            String t = ((TextArea) d.getContent()).getText();
            assertFalse(t.isBlank());
            ((Button) d.lookupButton(ButtonType.OK)).fire();
        });
    }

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
                    if (r instanceof AreasScreen.AreaRow a && a.id().equals("GATE-B")) return a.toString();
            return "no row";
        });
        assertTrue(row.contains("777"), row);
    }

    @Test
    void anIncidentReportedInTheDialogCanBeEscalatedAndResolvedFromItsPanel() throws Exception {
        int before = fx(() -> m().incidentTree().size());
        pressAndAnswer("Report incident", dialog -> {
            assertTrue(dialog.lookupButton(ButtonType.OK).isDisabled(), "nothing is chosen by itself");
            choose(dialog, 0, "INFO");
            assertTrue(dialog.lookupButton(ButtonType.OK).isDisabled(), "the place is not chosen yet");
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
        assertNull(fx(() -> zoneChoice().getValue()), "no zone is chosen by itself");
        assertTrue(fx(() -> findButton(root(), "Evacuate zone").isDisabled()));
        String zone = "GATE-A";
        chooseZone(zone);
        String unknown = "NOT KNOWN:  nobody has said where the danger is. The ways out may lead through it.";
        pressAndAnswer("Evacuate zone", dialog -> assertTrue(labels(dialog).contains("Where is the danger?"), labels(dialog)));
        waitFor(() -> zone.equals(m().evacuationZone()), "the evacuation starts");
        waitFor(() -> labelTexts().contains(unknown), "that nobody has said it");
        pressAndCancel("End evacuation");
        assertEquals(zone, m().evacuationZone(), "one press on the wrong button ends nothing");
        // a second fire is reported while the question is on the screen: nobody has said that this one is over
        pressAndAnswer("End evacuation", dialog -> m().alarm("GATE-B", "Smoke"));
        String no = "NOT DONE: something has changed since you were asked. Look at it, then decide again.";
        waitFor(() -> labelTexts().stream().anyMatch(t -> t.contains(no)), "it says why");
        assertEquals(zone, m().evacuationZone());
        pressAndAnswer("Open it again", dialog -> m().alarm("GATE-B", "Smoke"));
        assertTrue(fx(() -> m().findArea("GATE-B").keepOut), "reported again: it is no false alarm");
        String proposed = fx(() -> m().proposals().getFirst()[0]);
        pressAndAnswer("Dismiss", dialog -> {
            assertTrue(dialog.getContentText().contains("Smoke at GATE-B\nFrom then on routes and units lead through GATE-B"),
                    dialog.getContentText());
            m().block("CURB-1", null, "x", false, "Bob");
        });
        assertEquals(proposed, fx(() -> m().proposals().getFirst()[0]));
        fx(() -> m().unblock("CURB-1", null, "Bob"));
        pressAndAnswer("Dismiss", dialog -> {});
        waitFor(() -> m().proposals().isEmpty(), "dismissed by somebody who has seen all of it");
        assertFalse(fx(() -> m().findArea("GATE-B").keepOut));
        pressAndAnswer("End evacuation", dialog -> assertTrue(
                dialog.getContentText().contains("Only do this if you know that the danger is over."), dialog.getContentText()));
        waitFor(() -> m().evacuationZone() == null, "it has ended");
        waitFor(() -> !labelTexts().contains(unknown), "nothing to say");
        chooseZone(zone);
        pressAndAnswer("Evacuate zone", dialog -> {
            ComboBox<String> where = cast(dialog.lookup(".combo-box"));
            where.setValue("DUTYFREE-1");
        });
        waitFor(() -> m().findArea("DUTYFREE-1").keepOut, "the place is avoided");
        fx(() -> m().unblock("DUTYFREE-1", null, "Test Officer"));
        waitFor(() -> labelTexts().contains(unknown), "not known any more");
        assertTrue(texts().contains("EVACUATION of " + zone + " in progress. Plan sent to every unit:"));
        assertFalse(m().evacuationPlan().isEmpty());
        pressAndAnswer("End evacuation", dialog -> {});
        waitFor(() -> m().evacuationZone() == null, "it has ended");
        assertNull(m().evacuationZone());
        assertTrue(texts().contains("No evacuation in progress. The plan appears here when one starts."));
    }

    /** The operator reads the task out by radio. While they press the button the unit is told to stop: nobody has read that out. */
    @Test
    void acknowledgedByRadioCountsForTheOrderThatStoodThere() throws Exception {
        int id = report("MEDICAL", "GATE-C", "a man, 40");
        fx(() -> {
            m().findUnit(m().findIncident(id).unitId).area = m().findArea("CURB-1");
            return null;
        });
        try {
            search("I" + id); // opens its details panel
            waitForButton("Acknowledged by radio", () -> "");
            refreshNow();
            fx(() -> { // all before the window can be drawn anew
                Button old = findButton(root(), "Acknowledged by radio");
                m().alarm("GATE-C", "Fire");
                m().evacuate("GATE-C", "Test Officer");
                old.fire();
                return null;
            });
            assertNotNull(fx(() -> m().stopped(m().findIncident(id))));
            assertNull(fx(() -> m().findIncident(id).acknowledged), "STOP has not been read out yet");
            waitFor(() -> labelTexts().stream().anyMatch(t -> t.contains("NOT ACKNOWLEDGED: there is a newer order.")), "it says so");
            refreshNow();
            press("Acknowledged by radio");
            assertNotNull(fx(() -> m().findIncident(id).acknowledged), "now it has");
        } finally {
            fx(() -> {
                m().endEvacuation("Test Officer");
                while (m().proposal() != null) m().decideProposal(false, "Test Officer", m().proposal()[0]);
                return m().resolve(id, "");
            });
        }
    }

    /** A fire breaks out where a unit is going: it waits before the area, and this console asks whether it goes in. */
    @Test
    void whetherAUnitGoesIntoAFireIsDecidedWithTwoButtons() throws Exception {
        int id = report("INFO", "GATE-C", "Somebody is stuck"); // whoever is sent comes from another area
        fx(() -> {
            Incident i = m().findIncident(id);
            m().findUnit(i.unitId).area = m().findArea("CURB-1");
            while (i.priority != crowdwatch.model.Enums.Priority.CRITICAL) m().escalate(id);
            m().block("GATE-C", null, "smoke", true, "Test Officer");
            return m().evacuate("GATE-C", "Test Officer");
        });
        String unit = fx(() -> m().findIncident(id).unitId);
        try {
            refreshNow();
            press(unit + " waits before GATE-C - decide"); // the chip at the top leads to the incident
            waitFor(() -> labelTexts().contains(unit + " waits before GATE-C"), "the question");
            assertTrue(texts().contains("GATE-C is being evacuated (smoke)."));
            pressAndCancel("Send " + unit + " in");
            assertNotNull(fx(() -> m().stopped(m().findIncident(id))), "nobody goes in by mistake");
            pressAndAnswer("Send " + unit + " in", d -> {});
            waitFor(() -> m().stopped(m().findIncident(id)) == null, "it goes in");
            assertTrue(fx(() -> m().findIncident(id).sentAnyway));
            waitFor(() -> !labelTexts().contains(unit + " waits before GATE-C"), "decided");
            // it is safe for a while, and then not again: this time it is called back
            fx(() -> {
                m().findIncident(id).sentAnyway = false;
                m().unblock("GATE-C", null, "Test Officer");
                return m().block("GATE-C", null, "smoke", true, "Test Officer");
            });
            refreshNow();
            press("Call " + unit + " back");
            assertNull(fx(() -> m().findIncident(id).unitId));
            assertEquals(crowdwatch.model.Enums.UnitStatus.AVAILABLE, fx(() -> m().findUnit(unit).status));
            // whoever is in there is not forgotten
            refreshNow();
            press("I" + id + " at GATE-C: nobody is sent - decide");
            waitFor(() -> labelTexts().contains("NOBODY IS SENT to GATE-C"), "that nobody is sent");
            assertTrue(
                    texts().contains("GATE-C is being evacuated (smoke). TELL THE EMERGENCY SERVICES. If one of your units must go, "
                            + "choose it yourself."),
                    texts().toString());
        } finally {
            fx(() -> {
                m().endEvacuation("Test Officer");
                m().unblock("GATE-C", null, "Test Officer");
                return m().resolve(id, "over");
            });
        }
    }

    @Test
    void anEvacuationIsExtendedAndEndedZoneByZone() throws Exception {
        nav("SOS and evacuation");
        fx(() -> m().evacuate("GATE-A", "Test Officer"));
        try {
            refreshNow();
            fx(() -> {
                zoneChoice().setValue("GATE-C");
                return null;
            });
            press("Preview on map");
            assertTrue(shows("Preview with GATE-C added"), texts().toString());
            assertEquals("GATE-A", m().evacuationZone(), "a preview sends nothing");
            pressAndAnswer("Extend to this zone", dialog -> {});
            waitFor(() -> "GATE-A + GATE-C".equals(m().evacuationZone()), "the evacuation is extended");
            refreshNow();
            assertTrue(shows("Live plan"), "the live plan again, not the preview");
            pressAndAnswer("End GATE-A only", dialog -> assertTrue(
                    dialog.getContentText().startsWith("End the evacuation of GATE-A only?\nThe evacuation of the other zones goes on."),
                    dialog.getContentText()));
            waitFor(() -> "GATE-C".equals(m().evacuationZone()), "the other one goes on");
            assertTrue(texts().contains("EVACUATION of GATE-C in progress. Plan sent to every unit:"));
        } finally {
            fx(() -> m().endEvacuation("Test Officer"));
        }
    }

    @Test
    void everyProposedEvacuationHasItsOwnButtons() throws Exception {
        nav("SOS and evacuation");
        String first = fx(() -> m().alarm("GATE-A", "Smoke") == null ? null : m().proposal()[0]);
        String second = fx(() -> m().alarm("CHECKIN-1", "Smoke") == null ? null : m().proposals().get(1)[0]);
        try {
            refreshNow();
            for (String zone : new String[] {first, second})
                assertTrue(shows("EVACUATION PROPOSED for " + zone), zone);
            pressAndCancel("Dismiss"); // the first card, the oldest proposal
            assertEquals(2, fx(() -> m().proposals().size()), "one press on the wrong button dismisses nothing");
            pressAndCancel("Start evacuation");
            assertNull(fx(() -> m().evacuationZone()), "and one press sends nobody out");
            assertEquals(2, fx(() -> m().proposals().size()));
            pressAndAnswer("Dismiss", dialog -> assertTrue(
                    dialog.getContentText().contains("From then on routes and units lead through GATE-A (Smoke) again."),
                    dialog.getContentText()));
            waitFor(() -> second.equals(m().proposal()[0]), "the other one stays");
            pressAndAnswer("Start evacuation", dialog -> {
                String asked = dialog.getContentText();
                assertTrue(asked.startsWith("Evacuate " + second + "?\n"), asked);
                assertTrue(asked.contains("CHECKIN-1") && asked.endsWith("\nEvery unit will be told."), asked);
            });
            waitFor(() -> second.equals(m().evacuationZone()), "the evacuation has begun");
            assertNull(fx(() -> m().proposal()), "both are decided");
        } finally {
            fx(() -> {
                m().endEvacuation("Test Officer");
                while (m().proposal() != null) m().decideProposal(false, "Test Officer", m().proposal()[0]);
                return null;
            });
        }
    }

    @Test
    void aFailedSaveIsABannerOnTheDesktop() throws Exception {
        String shown = fx(() -> {
            try (var lockHeld = m().write()) { // no real save meanwhile: it would work, and the banner go
                m().noteSave("the disk is full");
                app.refresh();
                return bannerTexts();
            }
        });
        assertTrue(shown.contains("NOT SAVED: ") && shown.contains("the disk is full"), shown);
        fx(() -> {
            m().noteSave(null);
            return null;
        });
        refreshNow();
        assertFalse(banners().contains("NOT SAVED: "), banners());
    }

    private static boolean shows(String start) throws Exception {
        return texts().stream().anyMatch(t -> t.startsWith(start));
    }

    /** @return the red banners under the top bar, one per line */
    private static String banners() throws Exception {
        return fx(DesktopConsoleTest::bannerTexts);
    }

    private static String bannerTexts() {
        StringBuilder sb = new StringBuilder();
        for (Node n : root().lookupAll(".banner-bad"))
            for (Node l : n.lookupAll(".label")) sb.append(((Label) l).getText()).append('\n');
        return sb.toString();
    }

    @Test
    void aCancelledConfirmationStartsNothing() throws Exception {
        nav("SOS and evacuation");
        chooseZone("GATE-A");
        pressAndCancel("Evacuate zone");
        assertNull(m().evacuationZone());
    }

    private static void chooseZone(String zone) throws Exception {
        fx(() -> {
            zoneChoice().setValue(zone);
            return null;
        });
    }

    // The first area of the list was filled in: whoever only pressed "Send SOS" sent help to the wrong place.
    @Test
    void anSosIsOnlySentToAPlaceThatWasChosen() throws Exception {
        nav("Overview");
        int before = fx(() -> m().incidentTree().size());
        answer("SOS", d -> {
            Button send = (Button) d.lookupButton(d.getButtonTypes().get(0));
            assertEquals("Send SOS", send.getText());
            assertTrue(send.isDisabled(), "no place is chosen by itself");
            send.fire();
            choose(d, 1, "GATE-B");
            fields(d).get(0).setText("fight");
            assertFalse(send.isDisabled());
            send.fire();
        });
        waitFor(() -> m().incidentTree().size() == before + 1, "one SOS");
        Incident sos = newest();
        assertEquals("GATE-B", sos.area.id);
        assertEquals("SOS: fight", sos.details);
        fx(() -> m().resolve(sos.id, "over"));

        nav("SOS and evacuation");
        press("Send SOS");
        waitFor(() -> labelTexts().contains("Choose the place where help is needed."), "it asks for the place");
        assertEquals(before + 1, fx(() -> m().incidentTree().size()));
        fx(() -> {
            comboWithPrompt("Choose the place").setValue("GATE-C");
            return null;
        });
        pressAndAnswer("Send SOS", d -> {});
        waitFor(() -> m().incidentTree().size() == before + 2, "the SOS");
        Incident other = newest();
        assertEquals("GATE-C", other.area.id);
        assertNull(fx(() -> comboWithPrompt("Choose the place").getValue()), "the next SOS asks again");
        fx(() -> m().resolve(other.id, "over"));
    }

    // the officer types in what somebody has said by radio: whoever called was the nearest unit, and was sent
    @Test
    void whoCallsByRadioIsNotSentToThemselves() throws Exception {
        nav("Overview");
        int before = fx(() -> m().incidentTree().size());
        String at = fx(() -> m().findUnit("A05").area.id);
        answer("SOS", d -> {
            Button send = (Button) d.lookupButton(d.getButtonTypes().get(0));
            choose(d, 0, "A05");
            assertFalse(send.isDisabled(), "where one of the units is, the program knows");
            fields(d).get(0).setText("stuck in the lift");
            send.fire();
        });
        waitFor(() -> m().incidentTree().size() == before + 1, "the SOS");
        Incident sos = newest();
        assertEquals(at, sos.area.id);
        assertEquals("SOS from unit A05: stuck in the lift", sos.details);
        assertNotEquals("A05", sos.unitId);
        fx(() -> m().resolve(sos.id, "over"));

        nav("SOS and evacuation");
        fx(() -> {
            ComboBox<String> who = comboWithPrompt("Somebody else, or not known");
            who.getOnShowing().handle(null);
            assertEquals("Somebody else, or not known", who.getItems().get(0));
            who.setValue(who.getItems().stream().filter(x -> x.startsWith("A06 - ")).findFirst().orElseThrow());
            return null;
        });
        pressAndAnswer("Send SOS", d -> {});
        waitFor(() -> m().incidentTree().size() == before + 2, "the SOS");
        Incident other = newest();
        assertEquals("SOS from unit A06", other.details);
        assertNull(fx(() -> comboWithPrompt("Somebody else, or not known").getValue()), "the next SOS asks again");
        fx(() -> m().resolve(other.id, "over"));

        // or it turns out afterwards
        fx(() -> m().sos(m().findUnit("A05").area.id, null, "help"));
        Incident third = newest();
        String nearest = third.unitId;
        assertNotNull(nearest);
        fx(() -> {
            app.openIncident(third.id);
            return null;
        });
        waitFor(() -> findButton(root(), "A unit needs help itself...") != null, "the question");
        pressAndAnswer("A unit needs help itself...", d -> choose(d, 0, nearest));
        waitFor(() -> m().sosCaller(third) != null, "it is known now");
        assertNotEquals(nearest, third.unitId);
        waitFor(() -> findButton(root(), "A unit needs help itself...") == null, "asked and answered");
        fx(() -> m().resolve(third.id, "over"));
    }

    // one beep, and then only a number in a list
    @Test
    void anSosStaysInSightOnEveryPageAndSoundsAgainUntilItIsOpened() throws Exception {
        nav("Settings and server");
        fx(() -> m().sos("GATE-C", null, "a fight"));
        Incident i = newest();
        waitFor(() -> labelTexts().stream().anyMatch(x -> x.startsWith("SOS " + i + " at GATE-C - ")), "the banner");
        assertEquals(1, fx(() -> app.soundCalls()));
        press("Open");
        waitFor(() -> labelTexts().stream().anyMatch(x -> x.contains("a fight")), "its panel");
        assertEquals(0, fx(() -> app.soundCalls()), "somebody knows of it");
        assertTrue(labelTexts().stream().anyMatch(x -> x.startsWith("SOS " + i + " at GATE-C - ")), "and it stays in sight");
        fx(() -> m().confirmOnScene(i.id));
        fx(() -> m().resolve(i.id, "over"));
        waitFor(() -> labelTexts().stream().noneMatch(x -> x.startsWith("SOS " + i + " at ")), "over");
    }

    // "Who needs h..."
    @Test
    void whatAFieldIsForIsNeverCut() throws Exception {
        nav("SOS and evacuation");
        fx(() -> {
            root().applyCss();
            root().layout();
            for (Node n : root().lookupAll(".label"))
                if (n instanceof Label l && l.getText().equals("Who needs help"))
                    assertTrue(l.getWidth() >= l.prefWidth(-1) - 0.5, l.getWidth() + " of " + l.prefWidth(-1));
            return null;
        });
    }

    @Test
    void whoIsStillInADangerousPlaceStandsInTheList() throws Exception {
        nav("SOS and evacuation");
        String at = fx(() -> m().findUnit("A05").area.id);
        fx(() -> m().block(at, null, "smoke", true, "Omar"));
        waitFor(() -> labelTexts().stream().anyMatch(x -> x.contains("NOT SAFE:  " + at + " (smoke)") && x.contains("Told to get out, and still there as far as we know: A05")), "who is there");
        fx(() -> m().unblock(at, null, "Omar"));
    }

    @Test
    void aBlockedPassageIsMarkedShownAndOpenedAgain() throws Exception {
        nav("SOS and evacuation");
        assertTrue(fx(() -> findButton(root(), "Mark this place").isDisabled()));
        fx(() -> {
            comboWithPrompt("Which place?").setValue("DUTYFREE-1");
            ComboBox<String> passage = comboWithPrompt("the whole place");
            passage.getOnShowing().handle(null);
            assertEquals(List.of("the whole place", "PASS-1", "GATE-A", "GATE-B"), passage.getItems(), "its neighbours");
            passage.setValue("PASS-1");
            fieldWithPrompt("What is wrong").setText("door jammed");
            return null;
        });
        press("Mark this place");
        waitFor(() -> labelTexts().stream().anyMatch(t -> t.startsWith("BLOCKED:  DUTYFREE-1 - PASS-1 (door jammed)")), "the list");
        assertTrue(banners().contains("NOBODY IS LED THROUGH: DUTYFREE-1 - PASS-1 (door jammed)"), banners());
        assertNull(fx(() -> comboWithPrompt("Which place?").getValue()), "the next one starts empty");
        nav("Overview");
        waitFor(() -> root().lookup("#no-entry") != null, "a sign on the drawing");
        nav("SOS and evacuation");
        pressAndCancel("Open it again");
        assertEquals(1, fx(() -> m().dangers().size()));
        pressAndAnswer("Open it again", d -> {});
        waitFor(() -> m().dangers().isEmpty(), "open again");
        refreshNow();
        assertFalse(banners().contains("NOBODY IS LED THROUGH"), banners());
    }

    private static TextField fieldWithPrompt(String start) {
        for (Node n : root().lookupAll(".text-field"))
            if (n instanceof TextField t && t.getPromptText() != null && t.getPromptText().startsWith(start)) return t;
        throw new AssertionError("no field " + start);
    }

    // "Reassign..." asked for the ID of a unit, typed from memory
    @Test
    void anotherUnitIsChosenFromAListWithTheNearestFirst() throws Exception {
        int id = report("INFO", "GATE-B", "where is gate A");
        String had = m().findIncident(id).unitId;
        fx(() -> {
            app.openIncident(id);
            return null;
        });
        List<String> offered = new ArrayList<>();
        answer("Reassign...", d -> {
            ComboBox<String> units = cast(d.lookup(".combo-box"));
            offered.addAll(units.getItems());
            assertTrue(d.lookupButton(ButtonType.OK).isDisabled(), "none is chosen by itself");
            ((Button) d.lookupButton(ButtonType.CANCEL)).fire();
        });
        assertEquals(had, m().findIncident(id).unitId);
        assertFalse(offered.isEmpty());
        assertTrue(offered.get(0).matches("A0\\d - .* \\([A-Z0-9-]+, \\d+ min\\)"), offered.toString());
        pressAndAnswer("Reassign...", d -> {
            ComboBox<String> units = cast(d.lookup(".combo-box"));
            units.setValue(units.getItems().get(0));
        });
        waitFor(() -> offered.get(0).startsWith(m().findIncident(id).unitId + " - "), "the chosen one");
        fx(() -> m().resolve(id, "over"));
    }

    @Test
    void aLostPersonLookoutBecomesACaseThatCanBeMarkedFound() throws Exception {
        nav("SOS and evacuation");
        int before = fx(() -> m().lostCases().length);
        fx(() -> {
            comboWithPrompt("Where?").setValue("DUTYFREE-1");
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
        assertNull(lost.foundAt, "where is not chosen by itself");
        fx(() -> {
            comboWithPrompt("Found where?").setValue("DUTYFREE-1");
            return null;
        });
        press("Mark found");
        assertNotNull(lost.foundAt, "marked found");
        waitFor(
                () -> labelTexts().stream().anyMatch(t -> t.startsWith(lost + "  FOUND at DUTYFREE-1")),
                "tile shows found");
    }

    // The tile was drawn anew once a minute: after a fire alarm it went on naming the meeting point in the fire.
    @Test
    void aLostChildsTileShowsTheNewMeetingPointAtOnce() throws Exception {
        nav("SOS and evacuation");
        assertTrue(fx(() -> m().reportIncident("LOST_PERSON", "DUTYFREE-1", "Girl, 5, yellow coat", "", null)).ok);
        Incident lost = newest();
        String old = fx(() -> m().meetingFor("DUTYFREE-1"));
        waitFor(() -> lostTile("Meeting point: " + old + " "), "the case with its meeting point");
        try {
            String now = fx(() -> {
                assertTrue(m().block(old, null, "smoke", true, "Test Officer").ok);
                return m().meetingFor("DUTYFREE-1");
            });
            assertNotEquals(old, now);
            waitFor(() -> lostTile("Meeting point: " + now + " "), "the new one");
        } finally {
            fx(() -> m().unblock(old, null, "Test Officer"));
            fx(() -> m().resolve(lost.id, "found"));
        }
    }

    private static boolean lostTile(String text) {
        return labelTexts().stream().anyMatch(t -> t.startsWith("Search: ") && t.contains(text));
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
        try {
            return f.get(20, TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            throw new AssertionError("the JavaFX thread did not answer in 20 s; threads:\n" + threadDump(), e);
        }
    }

    /** What every thread is doing, to see what holds up the JavaFX thread. */
    private static String threadDump() {
        StringBuilder sb = new StringBuilder();
        for (var e : Thread.getAllStackTraces().entrySet()) {
            sb.append('"')
                    .append(e.getKey().getName())
                    .append("\" ")
                    .append(e.getKey().getState())
                    .append('\n');
            for (StackTraceElement f : e.getValue())
                sb.append("    at ").append(f).append('\n');
        }
        return sb.toString();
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
            if (n instanceof Label l
                    && l.getStyleClass().contains("sub")
                    && l.getText().matches(".+  -  [A-Z_]+")) k.add(l.getText().replaceAll(".*  -  ", ""));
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

    private static String labels(DialogPane d) {
        StringBuilder sb = new StringBuilder();
        for (Node n : d.lookupAll(".label")) if (n instanceof Labeled l) sb.append(l.getText()).append('\n');
        return sb.toString();
    }

    /** Reports an incident that gets a unit. */
    private static int report(String category, String area, String details) throws Exception {
        assertTrue(fx(() -> m().reportIncident(category, area, details, null, null)).ok);
        Incident i = newest();
        assertNotNull(i.unitId, "a unit is free");
        return i.id;
    }

    /** Presses a button with the mouse and holds it: what a person does, not only what the button does then. */
    private static void hold(Robot mouse, String text) throws Exception {
        waitForButton(text, () -> "");
        Thread.sleep(400); // a press right after the last test's dialog would be the second click of a double click
        fx(() -> {
            javafx.geometry.Bounds b = findButton(root(), text).localToScreen(findButton(root(), text).getBoundsInLocal());
            mouse.mouseMove(b.getCenterX(), b.getCenterY());
            return null;
        });
        Thread.sleep(50);
        fx(() -> {
            mouse.mousePress(MouseButton.PRIMARY);
            return null;
        });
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
     * The warnings an operator must not miss: a unit that does not answer, a lost person still missing, an area whose
     * sensor data looks wrong, and an evacuation in progress each show as soon as they are true, and go when they
     * end (the test puts everything back as it was).
     */
    @Test
    void theWarningsShowWhileTheirConditionHoldsAndGoWhenItEnds() throws Exception {
        String unit = fx(() -> {
            for (crowdwatch.model.Unit u : m().unitsSorted())
                if (u.status == crowdwatch.model.Enums.UnitStatus.AVAILABLE) return u.id;
            return null;
        });
        assertNotNull(unit, "a free unit");
        String zone = fx(() -> m().findArea("GATE-A").sector);
        fx(() -> {
            try (var lockHeld = m().write()) {
                m().findUnit(unit).status = crowdwatch.model.Enums.UnitStatus.UNREACHABLE;
                m().findArea("GATE-C").suspect = "count jumped by half its capacity in a minute";
            }
            return null;
        });
        Incident lost = null;
        int missing;
        try {
            assertTrue(fx(() -> m().reportIncident(
                            "LOST_PERSON", "GATE-A", "Girl, 6, yellow dress", "0500000009", null))
                    .ok);
            lost = newest();
            assertTrue(fx(() -> m().evacuate(zone, "Test Officer")).ok);
            missing = fx(() -> {
                int k = 0;
                for (Incident i : m().lostCases()) if (i.foundAt == null) k++;
                return k;
            });
            refreshNow();
            List<String> chips = chipTexts();
            assertTrue(chips.stream().anyMatch(t -> t.endsWith("unit(s) UNREACHABLE")), chips.toString());
            assertTrue(chips.contains(missing + " lost person(s) missing"), chips.toString());
            assertTrue(chips.stream().anyMatch(t -> t.endsWith("area(s) with doubtful sensor data")), chips.toString());
            assertTrue(texts().contains("EVACUATION IN PROGRESS: " + zone + "  -  see SOS and evacuation"));
            // a warning is a way there: the unreachable units chip opens the units screen
            fx(() -> {
                for (Node n : root().lookupAll(".chip"))
                    if (n instanceof Button b && b.getText().endsWith("unit(s) UNREACHABLE")) b.fire();
                return null;
            });
            assertTrue(texts().contains("Units and scouts"), "the units screen is shown");
        } finally {
            // back as it was, whatever happened above: the other tests share this console
            Incident found = lost;
            fx(() -> {
                if (m().evacuationZone() != null) m().endEvacuation("Test Officer");
                if (found != null && found.foundAt == null) m().found(found.id, "GATE-A", "Test Officer");
                try (var lockHeld = m().write()) {
                    m().findUnit(unit).status = crowdwatch.model.Enums.UnitStatus.AVAILABLE;
                    m().findArea("GATE-C").suspect = null;
                }
                return null;
            });
        }
        refreshNow();
        assertFalse(texts().stream().anyMatch(t -> t.startsWith("EVACUATION IN PROGRESS")), texts().toString());
        List<String> after = chipTexts();
        assertFalse(after.stream().anyMatch(t -> t.endsWith("unit(s) UNREACHABLE")), after.toString());
        assertFalse(after.contains(missing + " lost person(s) missing"), "one fewer missing: " + after);
    }

    // the status chips under the top bar (buttons: each opens the screen where it is dealt with)
    private static List<String> chipTexts() throws Exception {
        return fx(() -> {
            List<String> t = new ArrayList<>();
            for (Node n : root().lookupAll(".chip")) if (n instanceof Button b) t.add(b.getText());
            return t;
        });
    }

    /** A person's decision at the desktop does not wait for the next save by the clock, 2 s after a change. */
    @Test
    void whatIsDoneHereIsOnTheDiskAtOnce() throws Exception {
        waitFor(() -> app.autosave().upToDate(), "what the tests before have done is saved");
        for (int k = 0; k < 3; k++) {
            int count = 10 + k;
            fx(() -> {
                app.act(m().updateOccupancy("GATE-C", count, crowdwatch.model.Enums.Source.STAFF));
                return null;
            });
            long t0 = System.nanoTime();
            waitFor(() -> app.autosave().upToDate(), "a save");
            assertTrue(System.nanoTime() - t0 < 1_500_000_000L, "at once, not by the clock");
        }
    }

    private static int callForHelp(int port, String text) throws Exception {
        return java.net.http.HttpClient.newHttpClient()
                .send(
                        java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:" + port
                                        + "/api/sos?text=" + text + "&area=" + m().areaTree().inOrder().getFirst().id))
                                .header("X-Api-Key", "desk-key")
                                .POST(java.net.http.HttpRequest.BodyPublishers.noBody())
                                .build(),
                        java.net.http.HttpResponse.BodyHandlers.ofString())
                .statusCode();
    }

    private static int startNetworkServer(String key) throws Exception {
        nav("Venue and server");
        int port;
        try (java.net.ServerSocket free = new java.net.ServerSocket(0)) {
            port = free.getLocalPort();
        }
        fx(() -> {
            textFieldNextTo("Port").setText(Integer.toString(port));
            return null;
        });
        typeInto("Control key", key);
        press("Start server");
        waitFor(() -> labelTexts().stream().anyMatch(t -> t.startsWith("Server running on port " + port)), "the server runs");
        return port;
    }

    /** The network server is started from the console (after a warning when it has no key) and stopped again. */
    @Test
    void theNetworkServerIsStartedAndStoppedFromTheSettings() throws Exception {
        nav("Venue and server");
        int port;
        try (java.net.ServerSocket free = new java.net.ServerSocket(0)) {
            port = free.getLocalPort();
        }
        fx(() -> {
            textFieldNextTo("Port").setText(Integer.toString(port));
            return null;
        });
        // with no users and no control key it first asks whether to start an open server; with users it does not
        Button start = waitForButton("Start server", () -> "");
        Platform.runLater(start::fire);
        waitFor(() -> {
            for (Window w : Window.getWindows())
                if (w != stage && w.isShowing() && w.getScene() != null && w.getScene().getRoot() instanceof DialogPane d) {
                    ((Button) d.lookupButton(ButtonType.OK)).fire();
                    return false;
                }
            return labelTexts().stream().anyMatch(t -> t.startsWith("Server running on port " + port));
        }, "the server runs (" + labelTexts() + ")");
        java.net.HttpURLConnection c = (java.net.HttpURLConnection)
                java.net.URI.create("http://127.0.0.1:" + port + "/health").toURL().openConnection();
        assertTrue(c.getResponseCode() == 200 || c.getResponseCode() == 503, "the server answers its health check");
        c.disconnect();
        press("Stop server");
        waitFor(() -> labelTexts().contains("Server not started"), "stopped");
        assertThrows(java.io.IOException.class, () -> {
            try (java.net.Socket s = new java.net.Socket("127.0.0.1", port)) {
                // connected: the server still runs
            }
        }, "the port is closed again");
    }

    // redraws the console now (as a change in the monitor does a moment later)
    private static void refreshNow() throws Exception {
        fx(() -> {
            app.refresh();
            return null;
        });
    }

    // the text field next to a label in a form row
    private static TextField textFieldNextTo(String label) {
        for (Node n : root().lookupAll(".label"))
            if (n instanceof Label l && label.equals(l.getText()) && l.getParent() != null) {
                List<Node> row = l.getParent().getChildrenUnmodifiable();
                int k = row.indexOf(l);
                if (k + 1 < row.size() && row.get(k + 1) instanceof TextField t) return t;
            }
        throw new AssertionError("no text field after " + label);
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

    /** @return the text of the read-only report area (on the screen shown) that starts with {@code start} */
    private static String monoText(String start) throws Exception {
        return fx(() -> {
            for (Node n : root().lookupAll(".text-area"))
                if (n instanceof TextArea t
                        && t.getStyleClass().contains("mono")
                        && t.isVisible()
                        && t.getScene() != null
                        && !t.getText().isEmpty()
                        && (t.getText().startsWith(start)
                                || t.getText().contains("\n" + start)
                                || t.getText().contains(" - " + start))) return t.getText();
            return "";
        });
    }

    private static List<PasswordField> passwords(DialogPane d) {
        List<PasswordField> f = new ArrayList<>();
        for (Node n : d.lookupAll(".password-field")) f.add((PasswordField) n);
        return f;
    }

    @SuppressWarnings("unchecked")
    private static ComboBox<crowdwatch.net.Accounts.Role> castRole(Node n) {
        return (ComboBox<crowdwatch.net.Accounts.Role>) n;
    }

    /** Waits for a dialog that opened by itself, reads its first text field and closes it. */
    private static String shownDialogField() throws Exception {
        DialogPane d = null;
        for (int k = 0; k < 200 && d == null; k++) {
            Thread.sleep(50);
            d = openDialog();
        }
        assertNotNull(d, "a dialog opens");
        DialogPane dialog = d;
        return fx(() -> {
            String t = fields(dialog).get(0).getText();
            ((Button) dialog.lookupButton(ButtonType.OK)).fire();
            return t;
        });
    }

    private static DialogPane openDialog() throws Exception {
        return fx(() -> {
            for (Window w : Window.getWindows())
                if (w != stage
                        && w.isShowing()
                        && w.getScene() != null
                        && w.getScene().getRoot() instanceof DialogPane p) return p;
            return null;
        });
    }

    /** Runs the trigger on the JavaFX thread (it may wait in a dialog) and acts on the dialog it opens, if any. */
    private static void answerAfter(Runnable trigger, Consumer<DialogPane> act) throws Exception {
        if (act == null) {
            fx(() -> {
                trigger.run();
                return null;
            });
            fx(() -> null);
            return;
        }
        Platform.runLater(trigger);
        DialogPane d = nextDialog(null);
        fx(() -> {
            act.accept(d);
            return null;
        });
        fx(() -> null);
    }

    /** Waits for an open dialog other than {@code previous}. */
    private static DialogPane nextDialog(DialogPane previous) throws Exception {
        for (int k = 0; k < 200; k++) {
            DialogPane d = fx(() -> {
                for (Window w : Window.getWindows())
                    if (w.isShowing()
                            && w.getScene() != null
                            && w.getScene().getRoot() instanceof DialogPane p
                            && p != previous) return p;
                return null;
            });
            if (d != null) return d;
            Thread.sleep(50);
        }
        return fail("no dialog opened");
    }

    private static List<String> dialogLabels(DialogPane d) {
        List<String> t = new ArrayList<>();
        for (Node n : d.lookupAll(".label")) if (n instanceof Label l && l.getText() != null) t.add(l.getText());
        return t;
    }
}
