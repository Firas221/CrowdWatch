package crowdwatch.fx;

import java.util.concurrent.atomic.AtomicBoolean;
import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Labeled;
import javafx.scene.control.ScrollPane;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.Pane;
import javafx.scene.shape.Shape;
import javafx.util.Duration;

/**
 * Draws the window anew without getting in the way of the person using it. The window refreshes after every change, in a venue
 * with many sensors several times a second. A button that is replaced between pressing and releasing it does nothing; the
 * keyboard loses its place; and what somebody is reading jumps back to the top.
 */
final class Redraw {
    /** How many milliseconds a refresh waits for the release of a button: old figures are worse than a lost press. */
    long patience = 5_000;

    private final Runnable draw;
    private final AtomicBoolean waiting = new AtomicBoolean();
    // on the JavaFX thread: whether, and since when, the mouse button or the space bar is down; whether a refresh waits for it
    private boolean down, late;
    private long since;

    Redraw(Runnable draw) {
        this.draw = draw;
    }

    /** Notices when something is pressed and released in this window. */
    void watch(Scene scene) {
        scene.addEventFilter(MouseEvent.MOUSE_PRESSED, e -> press(true));
        scene.addEventFilter(MouseEvent.MOUSE_RELEASED, e -> press(false));
        scene.addEventFilter(KeyEvent.KEY_PRESSED, e -> {
            if (e.getCode() == KeyCode.SPACE && !down) press(true);
        });
        scene.addEventFilter(KeyEvent.KEY_RELEASED, e -> press(false));
    }

    private void press(boolean now) {
        down = now;
        since = System.nanoTime();
        if (!now && late) soon();
    }

    /** Draws as soon as the JavaFX thread can, once for many changes, but not between pressing and releasing a button. */
    void soon() {
        if (!waiting.compareAndSet(false, true)) return;
        Platform.runLater(() -> {
            waiting.set(false);
            boolean known = late;
            late = down && System.nanoTime() - since < patience * 1_000_000;
            if (!late) draw.run();
            else if (!known) { // the release may never be seen, for example when another program takes the mouse
                PauseTransition end = new PauseTransition(Duration.millis(patience));
                end.setOnFinished(e -> soon());
                end.play();
            }
        });
    }

    /**
     * Puts new content into a part of the window, but only if it looks different from what is there: else the button somebody is
     * on, and how far they scrolled, stay as they are.
     *
     * @return whether the content was replaced
     */
    static boolean put(Pane part, Node... now) {
        StringBuilder s = new StringBuilder();
        for (Node n : now) looks(n, s);
        String looks = s.toString();
        if (looks.equals(part.getProperties().put("looks", looks))) return false;
        part.getChildren().setAll(now);
        return true;
    }

    /** Adds what can be seen of a node: its kind, style and text, and the same of everything in it. */
    private static void looks(Node n, StringBuilder s) {
        s.append(n instanceof Shape ? n.toString() : n.getClass().getSimpleName()).append(n.getStyleClass()).append(n.getStyle());
        if (n instanceof Labeled l) {
            s.append(l.getText());
            if (l.getGraphic() != null) looks(l.getGraphic(), s);
        }
        if (n instanceof ScrollPane p) looks(p.getContent(), s);
        else if (n instanceof Parent p) for (Node c : p.getChildrenUnmodifiable()) looks(c, s);
        s.append('\n');
    }

    /** @return the text of the button in this part that the keyboard is on, or null */
    static String focused(Parent part) {
        Node f = part.getScene() == null ? null : part.getScene().getFocusOwner();
        if (f instanceof Button b) for (Node p = f; p != null; p = p.getParent()) if (p == part) return b.getText();
        return null;
    }

    /** Puts the keyboard on the button with this text, if there is one. */
    static void focus(Parent part, String text) {
        if (text == null) return;
        for (Node n : part.lookupAll(".button"))
            if (n instanceof Button b && text.equals(b.getText())) {
                b.requestFocus();
                return;
            }
    }
}
