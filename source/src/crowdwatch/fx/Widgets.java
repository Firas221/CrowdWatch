package crowdwatch.fx;

import crowdwatch.model.Alert;
import crowdwatch.model.Enums.Priority;
import crowdwatch.model.HistoryEntry;
import java.util.function.Function;
import javafx.beans.property.ReadOnlyObjectWrapper;
import javafx.beans.property.SimpleStringProperty;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.*;
import javafx.scene.layout.*;

/** The building blocks of the desktop console's screens: cards, buttons, lists, table columns, coloured labels. */
final class Widgets {
    private Widgets() {}

    /** A list that holds nothing until somebody has chosen: the first place in it would get help that is needed elsewhere. */
    static ComboBox<String> chooser(String prompt) {
        ComboBox<String> c = new ComboBox<>();
        c.setPromptText(prompt);
        // JavaFX shows the prompt only until the first choice; this list is emptied after each use
        c.setButtonCell(new ListCell<>() {
            @Override
            protected void updateItem(String item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null ? prompt : item);
            }
        });
        return c;
    }

    /** The button of a dialog can only be pressed when all these choices are made: what was typed is not lost in a refusal. */
    static void needs(Dialog<?> d, ButtonType button, ComboBox<?>... choices) {
        javafx.beans.binding.BooleanExpression missing = new javafx.beans.property.SimpleBooleanProperty(false);
        for (ComboBox<?> c : choices) missing = missing.or(c.valueProperty().isNull());
        d.getDialogPane().lookupButton(button).disableProperty().bind(missing);
    }

    /** Replaces a table's rows and keeps the selected row (matched by key). */
    static <T> void keepSelection(TableView<T> table, T[] rows, Function<T, String> key) {
        T sel = table.getSelectionModel().getSelectedItem();
        table.getItems().setAll(rows);
        if (sel == null) return;
        for (T r : rows)
            if (key.apply(r).equals(key.apply(sel))) {
                table.getSelectionModel().select(r);
                return;
            }
    }

    /** @return a text column */
    static <T> TableColumn<T, String> col(String title, double width, Function<T, String> value) {
        TableColumn<T, String> c = new TableColumn<>(title);
        c.setPrefWidth(width);
        c.setCellValueFactory(d -> new SimpleStringProperty(value.apply(d.getValue())));
        return c;
    }

    /** @return a column showing a coloured pill */
    static <T> TableColumn<T, T> pillCol(
            String title, double width, Function<T, String> text, Function<T, String> level) {
        TableColumn<T, T> c = new TableColumn<>(title);
        c.setPrefWidth(width);
        c.setCellValueFactory(d -> new ReadOnlyObjectWrapper<>(d.getValue()));
        c.setCellFactory(x -> new TableCell<>() {
            protected void updateItem(T r, boolean empty) {
                super.updateItem(r, empty);
                setText(null);
                setGraphic(empty || r == null ? null : pill(text.apply(r), level.apply(r)));
            }
        });
        return c;
    }

    /** @return a small coloured label for a level, priority or status */
    static Label pill(String text, String level) {
        Label l = new Label(text);
        l.setMinWidth(Region.USE_PREF_SIZE);
        l.getStyleClass().addAll("pill", "lvl-" + level);
        return l;
    }

    /** @return the pill colour for a priority */
    static String priorityClass(Priority p) {
        return p == Priority.CRITICAL ? "CRITICAL" : p == Priority.HIGH ? "HIGH" : "NORMAL";
    }

    /** @return a full-width banner */
    static Node banner(String text, String style) {
        HBox h = new HBox(new Label(text));
        h.getStyleClass().add(style);
        return h;
    }

    /** @return one alert as a row with a coloured dot */
    static Node alertRow(Alert a) {
        Region dot = new Region();
        String lvl = switch (a.kind) {
            case SOS, NO_ACK, SUPERVISION, DELIVERY, EVACUATION -> "CRITICAL";
            case CROWD, TREND, AUTO_DISPATCH, ESCALATED, NO_UNIT -> "HIGH";
            case CLEARED -> "LOW";
            default -> "NORMAL";
        };
        dot.getStyleClass().addAll("dot", "lvl-" + lvl);
        Label when = new Label(a.time.format(HistoryEntry.FORMAT) + "  -  " + a.kind);
        when.getStyleClass().add("sub");
        Label text = new Label(a.text);
        text.setWrapText(true);
        HBox row = new HBox(10, dot, new VBox(2, when, text));
        row.setPadding(new Insets(8, 0, 8, 0));
        row.setStyle("-fx-border-color: -cw-border transparent transparent transparent");
        return row;
    }

    /** @return a card with a title and content */
    static VBox card(String title, Node... content) {
        VBox v = new VBox(10);
        v.getStyleClass().add("card");
        v.getChildren().add(sectionLabel(title));
        v.getChildren().addAll(content);
        return v;
    }

    /** @return a bold section heading */
    static Label sectionLabel(String text) {
        Label l = new Label(text);
        l.getStyleClass().add("section-title");
        return l;
    }

    /** @return a small grey label */
    static Label sub(String text) {
        Label l = new Label(text);
        l.getStyleClass().add("sub");
        l.setWrapText(true);
        return l;
    }

    /** @return a label that wraps long text */
    static Label wrap(String text) {
        Label l = new Label(text);
        l.setWrapText(true);
        return l;
    }

    /** @return a two-column form grid */
    static GridPane grid() {
        GridPane g = new GridPane();
        g.setHgap(10);
        g.setVgap(8);
        javafx.scene.layout.ColumnConstraints names = new javafx.scene.layout.ColumnConstraints();
        names.setMinWidth(Region.USE_PREF_SIZE); // what a field is for is not cut to "Who needs h..."
        g.getColumnConstraints().add(names);
        return g;
    }

    /** @return a styled button with an action (the action may be set later) */
    static Button button(String text, String style, javafx.event.EventHandler<javafx.event.ActionEvent> action) {
        Button b = new Button(text);
        b.getStyleClass().add(style);
        b.setMinWidth(Region.USE_PREF_SIZE); // in a narrow window it said "..." and nobody knew which button it was
        if (action != null) b.setOnAction(action);
        return b;
    }

    /** Controls in a row that goes on in the next line where there is no room. */
    static FlowPane flow(Node... controls) {
        FlowPane f = new FlowPane(8, 8, controls);
        f.setAlignment(Pos.CENTER_LEFT);
        f.setRowValignment(javafx.geometry.VPos.CENTER);
        f.setPrefWrapLength(300);
        for (Node n : controls) if (n instanceof Label l) l.setMinWidth(Region.USE_PREF_SIZE);
        return f;
    }

    /** @return the number in a text field, or -1 if it is not a number (the monitor then refuses it) */
    static int num(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return -1;
        }
    }
}
