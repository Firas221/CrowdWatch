import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javafx.application.Platform;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.Labeled;
import javafx.scene.control.TableView;
import javafx.scene.control.TextInputControl;
import javafx.scene.control.ToggleButton;
import javafx.stage.Stage;
import javafx.stage.Window;

/**
 * Smoke test for the desktop console (FxApp): starts it on a venue in the current folder (run it in an empty
 * folder, so the venue's sample data is used), opens each of the ten screens in turn, then the first open
 * incident, and writes for each screen what it shows (the scene graph with numbers masked) to OUT/screens.txt
 * and a picture to OUT/NN-screen.png. Any exception on the JavaFX thread fails the test.
 *
 * <pre>
 * xvfb-run -a java -cp CrowdWatch.jar:javafx/*:out FxSmoke airport OUT
 * </pre>
 *
 * Run it on the jar before and after a change and compare the two screens.txt files.
 */
public class FxSmoke {
    static final AtomicInteger errors = new AtomicInteger();

    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        Path out = Path.of(args[1]);
        Files.createDirectories(out);
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            errors.incrementAndGet();
            System.out.println("EXCEPTION on " + t.getName() + ": " + e);
            e.printStackTrace(System.out);
        });
        Thread app = new Thread(() -> crowdwatch.fx.FxLauncher.main(new String[] {args[0]}), "fx-launcher");
        app.setDaemon(true);
        app.start();
        Stage stage = null;
        for (int k = 0; k < 600 && stage == null; k++) {
            Thread.sleep(100);
            stage = onFx(() -> {
                for (Window w : Window.getWindows())
                    if (w instanceof Stage s && s.isShowing() && s.getScene() != null
                            && !s.getScene().getRoot().lookupAll(".nav-button").isEmpty())
                        return s;
                return null;
            });
        }
        if (stage == null) {
            System.out.println("FAIL: the main window did not open in 60 s");
            System.exit(1);
        }
        Stage main = stage;
        Thread.sleep(1500); // first refresh
        StringBuilder screens = new StringBuilder();
        List<String> titles = onFx(() -> {
            List<String> t = new ArrayList<>();
            for (Node n : main.getScene().getRoot().lookupAll(".nav-button")) t.add(((ToggleButton) n).getText());
            return t;
        });
        int shot = 0;
        for (String title : titles) {
            onFx(() -> {
                for (Node n : main.getScene().getRoot().lookupAll(".nav-button"))
                    if (((ToggleButton) n).getText().equals(title)) ((ToggleButton) n).fire();
                return null;
            });
            Thread.sleep(700);
            shot++;
            screens.append(capture(main, out, shot, title));
        }
        // the incident drawer: the incidents screen, then the first row
        onFx(() -> {
            for (Node n : main.getScene().getRoot().lookupAll(".nav-button"))
                if (((ToggleButton) n).getText().equals("Incidents")) ((ToggleButton) n).fire();
            return null;
        });
        Thread.sleep(500);
        onFx(() -> {
            for (Node n : main.getScene().getRoot().lookupAll(".table-view"))
                if (n instanceof TableView<?> t && t.isVisible() && !t.getItems().isEmpty()) {
                    t.getSelectionModel().select(0);
                    break;
                }
            return null;
        });
        Thread.sleep(700);
        screens.append(capture(main, out, ++shot, "Incident drawer"));
        // an evacuation: an officer checks in, then evacuates the zone the SOS screen offers
        onFx(() -> {
            for (Node n : main.getScene().getRoot().lookupAll(".text-field"))
                if (n instanceof javafx.scene.control.TextField t && "Officer name".equals(t.getPromptText()))
                    t.setText("Smoke Test");
            return null;
        });
        press(main, "Check in");
        Thread.sleep(500);
        nav(main, "SOS and evacuation");
        Thread.sleep(500);
        press(main, "Evacuate zone");
        Thread.sleep(700);
        screens.append(capture(main, out, ++shot, "Evacuation"));
        nav(main, "Overview");
        Thread.sleep(700);
        screens.append(capture(main, out, ++shot, "Overview during evacuation"));
        // a lost child reported, the first public message approved, the case found
        nav(main, "SOS and evacuation");
        Thread.sleep(500);
        onFx(() -> {
            for (Node n : main.getScene().getRoot().lookupAll(".combo-box"))
                if (n instanceof javafx.scene.control.ComboBox<?> c && "Last seen at".equals(c.getPromptText()))
                    ((javafx.scene.control.ComboBox<String>) c).setValue("GATE-A");
            for (Node n : main.getScene().getRoot().lookupAll(".text-area"))
                if (n instanceof javafx.scene.control.TextArea t && t.getPromptText() != null
                        && t.getPromptText().startsWith("Description"))
                    t.setText("Boy, about 8, red cap, speaks Arabic");
            return null;
        });
        press(main, "Send lookout");
        press(main, "Approve and send");
        Thread.sleep(700);
        screens.append(capture(main, out, ++shot, "Lost child and approved message"));
        press(main, "Mark found");
        Thread.sleep(700);
        screens.append(capture(main, out, ++shot, "Child found"));
        nav(main, "Incidents");
        Thread.sleep(700);
        screens.append(capture(main, out, ++shot, "Incidents at the end"));
        // every report and data-structure button, and the text it shows (numbers masked: times and live rates)
        String[][] pages = {
            {"Reports", "Open incidents by priority", "Areas by crowd load", "Units", "Incident log", "Handover report"},
            {"Data structures", "AVL trees", "Distance cache and trends", "Queues", "Area graph", "Min-heap demo",
                "Merge-sort trace"}
        };
        for (String[] page : pages) {
            nav(main, page[0]);
            Thread.sleep(500);
            for (int k = 1; k < page.length; k++) {
                press(main, page[k]);
                String shown = onFx(() -> {
                    StringBuilder sb = new StringBuilder();
                    for (Node n : main.getScene().getRoot().lookupAll(".text-area"))
                        if (n instanceof javafx.scene.control.TextArea t && t.isVisible() && n.getScene() != null
                                && n.localToScreen(0, 0) != null)
                            sb.append(t.getText());
                    return sb.toString();
                });
                screens.append("== ").append(page[0]).append(": ").append(page[k]).append('\n')
                        .append(shown.replaceAll("\\d+", "#")).append('\n');
            }
        }
        // the account dialogs open and close (the toast says what happened)
        nav(main, "Venue and server");
        Thread.sleep(500);
        for (String b : new String[] {"Users and roles...", "Scout device codes...", "Audit log..."}) press(main, b);
        Thread.sleep(300);
        screens.append(capture(main, out, ++shot, "After the account dialogs"));
        Files.writeString(out.resolve("screens.txt"), screens.toString());
        System.out.println(errors.get() == 0
                ? "OK: " + shot + " screens shown without an exception; see " + out
                : "FAIL: " + errors.get() + " exception(s)");
        System.out.flush();
        Runtime.getRuntime().halt(errors.get() == 0 ? 0 : 1); // the console's own exit asks questions
    }

    /** Opens a screen from the menu. */
    static void nav(Stage main, String title) throws Exception {
        onFx(() -> {
            for (Node n : main.getScene().getRoot().lookupAll(".nav-button"))
                if (((ToggleButton) n).getText().equals(title)) ((ToggleButton) n).fire();
            return null;
        });
    }

    /**
     * Presses a button without waiting (it may open a dialog), then answers OK to the dialogs it opens. A dialog
     * that does not close counts as a failure.
     */
    static void press(Stage main, String text) throws Exception {
        Platform.runLater(() -> {
            for (Node n : main.getScene().getRoot().lookupAll(".button"))
                if (n instanceof javafx.scene.control.Button b && text.equals(b.getText()) && b.isVisible()) {
                    b.fire();
                    return;
                }
            System.out.println("EXCEPTION: no button '" + text + "'");
            errors.incrementAndGet();
        });
        for (int k = 0; k < 10; k++) {
            Thread.sleep(400);
            boolean answered = onFx(() -> {
                for (Window w : new ArrayList<>(Window.getWindows()))
                    if (w != main && w.isShowing() && w.getScene() != null
                            && w.getScene().getRoot() instanceof javafx.scene.control.DialogPane d) {
                        Node ok = d.lookupButton(javafx.scene.control.ButtonType.OK);
                        if (ok == null) ok = d.lookupButton(javafx.scene.control.ButtonType.YES);
                        if (ok instanceof javafx.scene.control.Button b) b.fire();
                        else ((Stage) w).close();
                        return true;
                    }
                return false;
            });
            if (!answered && k > 0) return;
        }
        System.out.println("EXCEPTION: dialogs kept opening after '" + text + "'");
        errors.incrementAndGet();
    }

    /** What one screen shows, and its picture. */
    static String capture(Stage main, Path out, int n, String title) throws Exception {
        return onFx(() -> {
            Scene s = main.getScene();
            StringBuilder sb = new StringBuilder("=== " + title + "\n");
            dump(s.getRoot(), 0, sb);
            File f = out.resolve(String.format("%02d-%s.png", n, title.replaceAll("\\W+", "-"))).toFile();
            javax.imageio.ImageIO.write(png(s.snapshot(null)), "png", f);
            return sb.toString();
        });
    }

    /** The snapshot as a picture ImageIO can write. */
    static java.awt.image.BufferedImage png(javafx.scene.image.WritableImage img) {
        int w = (int) img.getWidth(), h = (int) img.getHeight();
        java.awt.image.BufferedImage b = new java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_ARGB);
        javafx.scene.image.PixelReader r = img.getPixelReader();
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) b.setRGB(x, y, r.getArgb(x, y));
        return b;
    }

    /** Visible nodes, with their style classes and text; numbers and times are masked (the feed is live). */
    static void dump(Node n, int depth, StringBuilder sb) {
        if (!n.isVisible()) return;
        String text = n instanceof Labeled l
                ? l.getText()
                : n instanceof TextInputControl t
                        ? t.getText()
                        : n instanceof javafx.scene.text.Text t ? t.getText() : null;
        String cls = String.join(".", n.getStyleClass());
        if (n instanceof javafx.scene.shape.Shape sh && !(n instanceof javafx.scene.text.Text))
            cls = (cls.isEmpty() ? "" : cls + ".") + "fill-" + sh.getFill() + ".stroke-" + sh.getStroke();
        if (text != null || !cls.isEmpty()) {
            sb.append("  ".repeat(Math.min(depth, 30))).append(n.getClass().getSimpleName());
            if (!cls.isEmpty()) sb.append(" .").append(cls);
            if (text != null && !text.isEmpty()) sb.append(" \"").append(mask(text)).append('"');
            if (n instanceof TableView<?> t) sb.append(" rows=").append(t.getItems().isEmpty() ? "0" : "some");
            sb.append('\n');
        }
        if (n instanceof TableView<?>) return; // cells are recycled as rows change
        if (n instanceof Parent p) for (Node c : p.getChildrenUnmodifiable()) dump(c, depth + 1, sb);
    }

    static String mask(String s) {
        return s.replaceAll("\\d+", "#").replaceAll("\\s+", " ");
    }

    interface FxCall<T> {
        T call() throws Exception;
    }

    /** Runs on the JavaFX thread and waits for the answer. */
    static <T> T onFx(FxCall<T> c) throws Exception {
        Object[] r = new Object[2];
        CountDownLatch done = new CountDownLatch(1);
        Platform.runLater(() -> {
            try {
                r[0] = c.call();
            } catch (Throwable e) {
                r[1] = e;
            } finally {
                done.countDown();
            }
        });
        if (!done.await(20, TimeUnit.SECONDS)) throw new IllegalStateException("JavaFX thread did not answer");
        if (r[1] != null) throw new IllegalStateException((Throwable) r[1]);
        @SuppressWarnings("unchecked")
        T t = (T) r[0];
        return t;
    }
}
