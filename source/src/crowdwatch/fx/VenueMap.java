package crowdwatch.fx;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.VenueProfile;
import crowdwatch.ds.LinkedList;
import crowdwatch.model.Area;
import crowdwatch.model.Enums.CrowdLevel;
import crowdwatch.model.Enums.UnitStatus;
import crowdwatch.model.Unit;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import javafx.scene.Cursor;
import javafx.scene.Group;
import javafx.scene.Node;
import javafx.scene.control.Tooltip;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.Pane;
import javafx.scene.paint.Color;
import javafx.scene.shape.Circle;
import javafx.scene.shape.Polygon;
import javafx.scene.shape.Polyline;
import javafx.scene.shape.Rectangle;
import javafx.scene.shape.Shape;
import javafx.scene.shape.StrokeLineCap;
import javafx.scene.shape.StrokeLineJoin;
import javafx.scene.text.Font;
import javafx.scene.text.FontWeight;
import javafx.scene.text.Text;
import javafx.scene.transform.Scale;

/**
 * The venue drawing of the desktop console: every area in its crowd colour, the number of units there, the exits,
 * and during an evacuation the routes as arrows, thicker for more people. Clicking an area opens its chart.
 */
final class VenueMap {
    private final CrowdMonitor m;
    // called with the area ID when an area is clicked
    private final Consumer<String> onArea;
    // the venue's background picture, loaded once per venue
    private Image image;
    private String imageFor;

    VenueMap(CrowdMonitor m, Consumer<String> onArea) {
        this.m = m;
        this.onArea = onArea;
    }

    /**
     * Draws the map. Called under the monitor's lock.
     *
     * @param rows  evacuation rows {area, exit, path, walk, zone, people, clear}, or null for none
     * @param width width to show it at, in pixels
     * @return the map, or null if the venue has no layout
     */
    Node draw(LinkedList<String[]> rows, double width) {
        VenueProfile v = m.venue();
        if (v == null || v.positions.isEmpty() || v.mapWidth <= 0) return null;
        Pane pane = background(v);
        double fs = Math.max(11, v.mapWidth / 95.0);
        Map<String, double[]> centre = new HashMap<>();
        Map<String, Integer> unitsAt = new HashMap<>();
        for (Unit u : m.unitTree().inOrder())
            if (u.status != UnitStatus.OFF_DUTY) unitsAt.merge(u.area.id, 1, Integer::sum);
        for (String[] p : v.positions) {
            Area a = m.findArea(p[0]);
            if (a == null) continue;
            double x = Double.parseDouble(p[1]),
                    y = Double.parseDouble(p[2]),
                    w = Double.parseDouble(p[3]),
                    h = Double.parseDouble(p[4]);
            centre.put(a.id, new double[] {x + w / 2, y + h / 2});
            drawArea(pane, v, a, x, y, w, h, fs, unitsAt.get(a.id));
        }
        for (String[] d : m.dangers()) {
            double[] a = centre.get(d[0]), b = d[1].isEmpty() ? a : centre.get(d[1]);
            if (a != null && b != null) drawNoEntry(pane, d, (a[0] + b[0]) / 2, (a[1] + b[1]) / 2, d[1].isEmpty() ? fs * 1.4 : fs);
        }
        if (rows != null) drawRoutes(pane, rows, centre);
        double k = width / v.mapWidth;
        Group g = new Group(pane);
        g.getTransforms().add(new Scale(k, k));
        return new Group(g);
    }

    /** The drawing area, with the venue's picture if it has one. */
    private Pane background(VenueProfile v) {
        Pane pane = new Pane();
        pane.setPrefSize(v.mapWidth, v.mapHeight);
        if (!v.code.equals(imageFor)) {
            byte[] b = v.mapBytes();
            image = b == null ? null : new Image(new java.io.ByteArrayInputStream(b));
            imageFor = v.code;
        }
        if (image != null) {
            ImageView iv = new ImageView(image);
            iv.setFitWidth(v.mapWidth);
            iv.setFitHeight(v.mapHeight);
            pane.getChildren().add(iv);
        } else pane.setStyle("-fx-background-color: -cw-tint;");
        return pane;
    }

    /** The road sign for "no entry", where nobody is led through. */
    private static void drawNoEntry(Pane pane, String[] danger, double x, double y, double r) {
        Circle sign = new Circle(x, y, r, Color.web("#E11D48"));
        sign.setStroke(Color.WHITE);
        sign.setStrokeWidth(2);
        Rectangle bar = new Rectangle(x - r * 0.6, y - r * 0.16, r * 1.2, r * 0.32);
        bar.setFill(Color.WHITE);
        Group both = new Group(sign, bar);
        both.setId("no-entry");
        Tooltip.install(both, new Tooltip(EmergencyScreen.dangerName(danger)));
        pane.getChildren().add(both);
    }

    /** One area: its outline in the crowd colour, its ID and percentage, EXIT, and a badge with its units. */
    private void drawArea(
            Pane pane, VenueProfile v, Area a, double x, double y, double w, double h, double fs, Integer units) {
        String lv = a.restricted || a.staleSince != null || a.suspect != null ? "GRAY" : a.level.name();
        Color c = Vivid.color(lv);
        boolean hot = !a.restricted && a.level.compareTo(CrowdLevel.HIGH) >= 0, exit = v.exits.contains(a.id);
        Shape r = outline(v.shapeOf(a.id), x, y, w, h);
        r.setFill(Color.color(c.getRed(), c.getGreen(), c.getBlue(), a.restricted ? 0.12 : hot ? 0.45 : 0.26));
        r.setStroke(c);
        r.setStrokeWidth(hot ? 4 : 2);
        if (exit || a.evacuating) r.getStrokeDashArray().addAll(exit ? 10.0 : 4.0, exit ? 6.0 : 4.0);
        if (hot) r.setEffect(Vivid.PULSE_RED);
        pane.getChildren().addAll(r, text(x + 7, y + fs + 4, a.id, fs, Color.WHITE));
        if (!a.restricted)
            pane.getChildren().add(text(x + 7, y + 2 * fs + 10, a.percent() + "%", fs * 1.25, c.brighter()));
        if (exit) {
            int flow = m.exitFlow(a.id);
            String label = "EXIT" + (flow > 0 ? " " + String.format("%,d", flow) + "/min" : "");
            pane.getChildren().add(text(x + 7, y + h - 8, label, fs, Color.web("#86EFAC")));
        }
        if (units != null) {
            Circle badge = new Circle(x + w - fs, y + fs, fs * 0.85, Color.web("#2F7CF6"));
            Text t = text(0, 0, String.valueOf(units), fs, Color.WHITE);
            t.setX(x + w - fs - t.getLayoutBounds().getWidth() / 2);
            t.setY(y + fs * 1.35);
            pane.getChildren().addAll(badge, t);
        }
        Tooltip.install(
                r,
                new Tooltip(a.name
                        + (a.restricted ? " - staff only" : " - " + a.percent() + "% " + a.level)
                        + (a.danger == null ? "" : " - nobody is led through: " + a.danger)
                        + (units != null ? " - " + units + " unit(s)" : "")));
        String aid = a.id;
        r.setOnMouseClicked(e -> onArea.accept(aid));
        r.setCursor(Cursor.HAND);
    }

    /** The area's drawn outline (a shape: line), or a rounded rectangle. */
    private static Shape outline(String points, double x, double y, double w, double h) {
        if (points != null) {
            Polygon poly = new Polygon();
            for (String n : points.trim().split("\\s+")) poly.getPoints().add(Double.parseDouble(n));
            poly.setStrokeLineJoin(StrokeLineJoin.ROUND);
            return poly;
        }
        Rectangle rect = new Rectangle(x, y, w, h);
        rect.setArcWidth(16);
        rect.setArcHeight(16);
        return rect;
    }

    /** Bold text at a point. */
    private static Text text(double x, double y, String s, double size, Color fill) {
        Text t = new Text(x, y, s);
        t.setFont(Font.font(null, FontWeight.BOLD, size));
        t.setFill(fill);
        return t;
    }

    /** Each evacuation route once, as a line through the area centres with an arrow head at the exit. */
    private void drawRoutes(Pane pane, LinkedList<String[]> rows, Map<String, double[]> centre) {
        Set<String> drawn = new HashSet<>();
        for (String[] row : rows) {
            if (row[1].equals("-") || !drawn.add(row[2])) continue; // without a way there are only words about it
            String[] ids = row[2].replaceAll("[\\[\\]]", "").split(" -> ");
            if (ids.length < 2) continue;
            Polyline line = new Polyline();
            for (String s : ids) {
                double[] c = centre.get(s.trim());
                if (c != null) line.getPoints().addAll(c[0], c[1]);
            }
            if (line.getPoints().size() < 4) continue;
            int people = row[5] == null || !row[5].matches("\\d+") ? 0 : Integer.parseInt(row[5]);
            Color col = "zone".equals(row[4]) ? Vivid.color("HIGH") : Vivid.color("LOW");
            line.setStroke(col);
            line.setStrokeWidth(people > 0 ? Math.max(3, Math.min(14, Math.log(people + 1) * 1.4)) : 2);
            line.setStrokeLineCap(StrokeLineCap.ROUND);
            line.setStrokeLineJoin(StrokeLineJoin.ROUND);
            line.setOpacity(0.9);
            Polygon head = arrowHead(line, col);
            Tooltip.install(line, new Tooltip(row[0] + " -> " + row[1] + routeNote(row, people)));
            pane.getChildren().addAll(line, head);
        }
    }

    /** ": N people, out in about M min" for a route that carries people. */
    private String routeNote(String[] row, int people) {
        if (people <= 0) return "";
        boolean clearKnown = row[6] != null && row[6].matches("\\d+") && m.evacuationClearMinutesKnown();
        return ": " + String.format("%,d", people) + " people"
                + (clearKnown ? ", out in about " + row[6] + " min" : "");
    }

    /** An arrow head on the last segment of the line. */
    private static Polygon arrowHead(Polyline line, Color col) {
        int k = line.getPoints().size();
        double x2 = line.getPoints().get(k - 2),
                y2 = line.getPoints().get(k - 1),
                x1 = line.getPoints().get(k - 4),
                y1 = line.getPoints().get(k - 3);
        double ang = Math.atan2(y2 - y1, x2 - x1), s = 18;
        Polygon head = new Polygon(
                x2,
                y2,
                x2 - s * Math.cos(ang - 0.45),
                y2 - s * Math.sin(ang - 0.45),
                x2 - s * Math.cos(ang + 0.45),
                y2 - s * Math.sin(ang + 0.45));
        head.setFill(col);
        return head;
    }
}
