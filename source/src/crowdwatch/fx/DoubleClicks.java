package crowdwatch.fx;

import javafx.collections.ListChangeListener;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.ButtonBase;
import javafx.scene.input.MouseEvent;
import javafx.stage.Stage;
import javafx.stage.Window;

/**
 * The second click of a double click is the same wish as the first: many people click twice where once is enough, and "Escalate"
 * went up two steps. If the first click has closed a dialog, the second meets whatever was behind it, perhaps "Dismiss".
 */
final class DoubleClicks {
    /** Within this time after a dialog has closed nobody presses a button of the window behind it on purpose (0.3 s, in ns). */
    private static final long AFTER_A_DIALOG = 300_000_000;

    // when a dialog closed last, by the clock that nobody can set: one that is set back would block every button
    private static long closed = System.nanoTime() - AFTER_A_DIALOG;

    // utility class, no instances
    private DoubleClicks() {}

    /** Leaves out the second click on the buttons of this window. */
    static void leaveOut(Scene scene) {
        Window.getWindows().addListener((ListChangeListener<Window>) c -> {
            while (c.next()) for (Window w : c.getRemoved()) if (w instanceof Stage) closed = System.nanoTime();
        });
        scene.addEventFilter(MouseEvent.MOUSE_PRESSED, e -> {
            boolean second = e.getClickCount() > 1 || System.nanoTime() - closed < AFTER_A_DIALOG;
            if (second && e.getTarget() instanceof Node n && onAButton(n)) e.consume();
        });
    }

    private static boolean onAButton(Node n) {
        for (; n != null; n = n.getParent()) if (n instanceof ButtonBase) return true;
        return false;
    }
}
