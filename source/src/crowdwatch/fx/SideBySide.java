package crowdwatch.fx;

import javafx.geometry.Orientation;
import javafx.scene.Node;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Pane;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;

/**
 * Cards beside each other in a window that is wide enough, and below each other in one that is not, such as on a small laptop
 * with large letters. There a row of cards would push its last one, with its buttons, out of the window. Beside each other
 * they are as wide as they like to be, and one with {@link HBox#setHgrow} takes the rest.
 */
final class SideBySide extends Pane {
    private static final double GAP = 14;
    // the width from which the cards stand beside each other
    private final double room;

    SideBySide(double room, Region... cards) {
        this.room = room;
        getChildren().addAll(cards);
    }

    boolean stacked(double width) {
        if (width < room) return true;
        double min = -GAP;
        for (Node c : getManagedChildren()) min += GAP + c.minWidth(-1);
        return min > width;
    }

    @Override
    public Orientation getContentBias() {
        return Orientation.HORIZONTAL;
    }

    @Override
    protected double computeMinWidth(double height) {
        double w = 0;
        for (Node c : getManagedChildren()) w = Math.max(w, c.minWidth(-1));
        return w;
    }

    @Override
    protected double computePrefWidth(double height) {
        double w = -GAP;
        for (Node c : getManagedChildren()) w += GAP + c.prefWidth(-1);
        return Math.max(room, w);
    }

    @Override
    protected double computeMinHeight(double width) {
        return computePrefHeight(width);
    }

    @Override
    protected double computePrefHeight(double width) {
        double w = width < 0 ? getWidth() > 0 ? getWidth() : computePrefWidth(-1) : width, h = 0;
        double[] widths = widths(w);
        boolean stacked = stacked(w);
        int k = 0;
        for (Node c : getManagedChildren()) {
            double own = c.prefHeight(widths[k++]);
            h = stacked ? h + own + (k > 1 ? GAP : 0) : Math.max(h, own);
        }
        return h;
    }

    // how wide each card is
    private double[] widths(double w) {
        Node[] cards = getManagedChildren().toArray(new Node[0]);
        double[] out = new double[cards.length];
        if (stacked(w)) {
            java.util.Arrays.fill(out, w);
            return out;
        }
        double rest = w - GAP * (cards.length - 1);
        int growing = 0;
        for (int k = 0; k < cards.length; k++) {
            rest -= out[k] = cards[k].minWidth(-1);
            if (HBox.getHgrow(cards[k]) == Priority.ALWAYS) growing++;
        }
        for (int k = 0; k < cards.length; k++) { // first those that do not grow get what they like, if there is as much
            if (HBox.getHgrow(cards[k]) == Priority.ALWAYS) continue;
            double more = Math.max(0, Math.min(rest, cards[k].prefWidth(-1) - out[k]));
            out[k] += more;
            rest -= more;
        }
        for (int k = 0; k < cards.length; k++)
            if (HBox.getHgrow(cards[k]) == Priority.ALWAYS) out[k] += Math.max(0, rest) / growing;
        return out;
    }

    @Override
    protected void layoutChildren() {
        double w = getWidth(), x = 0, y = 0;
        double[] widths = widths(w);
        boolean stacked = stacked(w);
        int k = 0;
        for (Node c : getManagedChildren()) {
            double cw = Math.floor(widths[k++]), pref = c.prefHeight(cw);
            boolean asHighAsItsContent = c instanceof Region r && r.getMaxHeight() == Region.USE_PREF_SIZE;
            c.resizeRelocate(x, y, cw, stacked || asHighAsItsContent ? pref : Math.max(pref, getHeight()));
            if (stacked) y += pref + GAP;
            else x += cw + GAP;
        }
    }
}
