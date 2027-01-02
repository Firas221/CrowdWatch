package crowdwatch.fx;

import static crowdwatch.fx.Widgets.*;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.Result;
import crowdwatch.ds.Graph;
import crowdwatch.ds.LinkedList;
import crowdwatch.model.*;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javafx.collections.ObservableList;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.*;
import javafx.scene.layout.*;

/**
 * The SOS and evacuation screen of the desktop console: the SOS form, evacuation with its plan on the
 * drawing, the automation's evacuation proposal, blocked and dangerous places, lost-person cases, and public messages to
 * approve. No place is filled in by itself.
 */
final class EmergencyScreen {
    private final FxApp app;
    private final ComboBox<String> sosArea, sosCaller, zonePick = chooser("Choose the zone");
    private final TextField sosText = new TextField();
    private final VBox planBox = new VBox();
    private final VBox proposalBox = new VBox(8), lostBox = new VBox(10), signsBox = new VBox(8);
    private final VBox evacMapBox = new VBox(6), zonesBox = new VBox(6), blockedBox = new VBox(6);
    private final Label evacState = new Label();
    private Button start;
    // the zone whose evacuation is previewed on top of the one in progress, or null for the live plan
    private String addedZone;
    // where a lost person was found, as far as it was chosen: incident -> choice
    private final Map<Integer, ComboBox<String>> foundWhere = new HashMap<>();
    // what the lost-person and sign lists last showed
    private String lostSig;

    EmergencyScreen(FxApp app) {
        this.app = app;
        sosArea = app.areaChooser("Choose the place");
        sosCaller = app.callerChooser();
    }

    private CrowdMonitor m() {
        return app.monitor();
    }

    /** Fills the choice of zones for a newly loaded venue. */
    void venueChanged(ObservableList<String> zones) {
        zonePick.setValue(null);
        sosArea.setValue(null);
        sosCaller.setValue(null);
        foundWhere.clear();
        zonePick.setItems(zones);
    }

    /** SOS and evacuation: SOS form, evacuation zone with its live plan, message to all units. */
    Node build() {
        VBox sosCard = sosCard(), evCard = evacuationCard(), lostCard = lostPersonsCard(), signsCard = signsCard();
        return new VBox(
                14, proposalBox, new SideBySide(ROOM, sosCard, evCard), blockedCard(), new SideBySide(860, lostCard, signsCard));
    }

    // the SOS form is at least this wide, and beside the plan only in a page of this width
    private static final int SOS_WIDTH = 320, ROOM = 860;

    /** The SOS form: area and details. */
    private VBox sosCard() {
        sosText.setPromptText("What is happening (e.g. fight, one person injured)");
        Button sos = button("Send SOS", "btn-danger", e -> sosFromCard());
        sos.setMaxWidth(Double.MAX_VALUE);
        Label sosHelp = new Label(
                "Sends the nearest available unit, alerts every unit within 5 minutes as backup, and takes a unit from a low-priority task if none is free.");
        sosHelp.setWrapText(true);
        sosHelp.getStyleClass().add("sub");
        GridPane sf = grid();
        sf.addRow(0, new Label("Who needs help"), sosCaller);
        sf.addRow(1, new Label("Area"), sosArea);
        sf.addRow(2, new Label("Details"), sosText);
        VBox sosCard = card("SOS - person in danger", sosHelp, sf, sos);
        sosCard.setPrefWidth(380);
        sosCard.setMinWidth(SOS_WIDTH);
        return sosCard;
    }

    /** Evacuation: zone, start and end, the live plan on the map, and a message to every unit. */
    private VBox evacuationCard() {
        Label evHelp = new Label(
                "Each public area is sent to the nearest exit outside the zone, avoiding crowded areas. Units in the zone are told where to guide people; every other unit is told to keep the exits clear.");
        evHelp.setWrapText(true);
        evHelp.getStyleClass().add("sub");
        start = button("Evacuate zone", "btn-danger", e -> {
            String zone = zonePick.getValue();
            ComboBox<String> danger = askEvacuation(evacuationQuestion(zone) + " Every unit will be told.");
            if (danger == null) return;
            addedZone = null; // it is part of the live plan now
            Result r = app.asOfficer(() -> m().evacuate(zone, app.officer(), danger.getValue()));
            app.act(r);
            if (r.ok) zonePick.setValue(null);
        });
        Button end = button(
                "End evacuation", "btn", e -> endEvacuation(null));
        TextField bc = new TextField();
        bc.setPromptText("Message to every unit on duty");
        HBox.setHgrow(bc, javafx.scene.layout.Priority.ALWAYS);
        Button send = button(
                "Send to all units",
                "btn-primary",
                e -> app.act(app.asOfficer(() -> m().broadcast(bc.getText(), app.officer()))));
        Button preview = button("Preview on map", "btn", e -> {
            addedZone = m().evacuationZone() == null ? null : zonePick.getValue();
            app.refresh();
        });
        for (Button b : List.of(start, preview)) b.disableProperty().bind(zonePick.valueProperty().isNull());
        VBox evCard = card(
                "Evacuation",
                evHelp,
                flow(new Label("Zone"), zonePick, start, end, preview),
                evacState,
                zonesBox,
                evacMapBox,
                planBox,
                sectionLabel("Message to all units"),
                new HBox(8, bc, send));
        HBox.setHgrow(evCard, javafx.scene.layout.Priority.ALWAYS);
        return evCard;
    }

    /** Lost persons: a lookout for a missing person, or a person found alone, and the open cases. */
    private VBox lostPersonsCard() {
        TextArea lostDesc = new TextArea();
        lostDesc.setPromptText("Description: age, clothes, language, who they were with");
        lostDesc.setPrefRowCount(2);
        lostDesc.setWrapText(true);
        ComboBox<String> lostArea = app.areaChooser("Where?");
        TextField lostContact = new TextField();
        lostContact.setPromptText("Reporter contact");
        Button lookout = button("Send lookout", "btn-primary", e -> {
            String code = null;
            try (var lockHeld = m().write()) {
                for (Category c : m().categoryTree().inOrder())
                    if ("lost-person".equalsIgnoreCase(c.skill)) {
                        code = c.code;
                        break;
                    }
            }
            if (code == null) {
                app.say("This venue has no lost-person category.");
                return;
            }
            if (lostArea.getValue() == null) {
                app.say("Choose where the person was last seen.");
                return;
            }
            Result r = m().reportIncident(code, lostArea.getValue(), lostDesc.getText(), lostContact.getText(), null);
            app.act(r);
            if (r.ok) empty(lostArea, lostDesc, lostContact);
        });
        Button foundSomeone = button("Found someone alone...", "btn", e -> {
            String area = lostArea.getValue();
            if (area == null || lostDesc.getText().isBlank()) {
                app.say("Choose where and describe the person found (use the fields above).");
                return;
            }
            Result r = m().foundPerson(area, lostDesc.getText(), lostContact.getText(), app.officer());
            app.act(r);
            if (r.ok) empty(lostArea, lostDesc, lostContact);
        });
        VBox lostCard = card(
                "Lost persons",
                sub(
                        "A lookout goes to every unit; units at exits check people leaving; the search widens with time; escalation at 15 and 30 min."),
                flow(lostArea, lostContact),
                lostDesc,
                flow(lookout, foundSomeone),
                lostBox);
        HBox.setHgrow(lostCard, javafx.scene.layout.Priority.ALWAYS);
        return lostCard;
    }

    /** Public screens and PA (drafts to approve, an own message) and the fire alarm input. */
    private VBox signsCard() {
        TextField own = new TextField();
        own.setPromptText("Your own message for screens and the PA");
        HBox.setHgrow(own, javafx.scene.layout.Priority.ALWAYS);
        Button ownSend = button("Send", "btn-primary", e -> {
            app.act(app.asOfficer(() -> m().announce(own.getText(), app.officer())));
            own.clear();
        });
        ComboBox<String> alarmArea = app.areaChooser("Alarm at");
        Button alarm = button("Fire alarm", "btn-danger", e -> {
            if (!app.confirm("Raise a fire alarm at " + alarmArea.getValue() + "?")) return;
            app.act(m().alarm(alarmArea.getValue(), "Fire alarm"));
            alarmArea.setValue(null);
        });
        alarm.disableProperty().bind(alarmArea.valueProperty().isNull());
        VBox signsCard = card(
                "Public screens and PA",
                sub("Drafted by the system; nothing reaches the public until an officer approves it."),
                signsBox,
                new HBox(8, own, ownSend),
                sectionLabel("Alarm input"),
                flow(alarmArea, alarm));
        signsCard.setPrefWidth(460);
        signsCard.setMinWidth(380);
        return signsCard;
    }

    /** Asks before an evacuation ends: one press on the wrong button would tell every unit that the danger is over. */
    private void endEvacuation(String zone) {
        String all = m().evacuationZone(), seen = m().dangerState();
        boolean one = zone != null && m().evacuationZones().size() > 1;
        if (all != null
                && !app.confirm("End the evacuation of " + (one ? zone + " only" : all) + "?\n"
                        + (one ? "The evacuation of the other zones goes on." : "Every unit is told to resume normal duties.") + "\n"
                        + m().ifEvacuationEnded(one ? zone : null) + "\nOnly do this if you know that the danger is over.")) return;
        app.act(app.asOfficer(() -> m().ifStill(seen, m()::dangerState, () -> m().endEvacuation(app.officer(), zone))));
    }

    // The questions say what is true when the button is pressed: a row stays as it was drawn as long as it looks the same.

    private void openAgain(String area, String to) {
        String seen = m().dangerState(), goOn = to.isEmpty() ? m().ifOpened(area) : "", place = area;
        for (String[] d : m().dangers()) if (d[0].equals(area) && d[1].equals(to)) place = dangerName(d);
        if (app.confirm("Lead people and units through " + place + " again?\n" + (goOn.isEmpty() ? "" : goOn + "\n")
                + "Only do this if you know that it is safe."))
            app.act(app.asOfficer(() -> m().ifStill(seen, m()::dangerState, () -> m().unblock(area, to, app.officer()))));
    }

    /** The question before an evacuation begins or grows. */
    private String evacuationQuestion(String zone) {
        String already = m().evacuationZone();
        return already == null ? "Evacuate " + zone + "?" : "Extend the evacuation of " + already + " to " + zone + "?";
    }

    private void startProposed(String zone) {
        String why = "";
        for (String[] p : m().proposals()) if (p[0].equals(zone)) why = p[1] + "\n";
        if (app.confirm(evacuationQuestion(zone) + "\n" + why + "Every unit will be told."))
            app.act(app.asOfficer(() -> m().decideProposal(true, app.officer(), zone)));
    }

    private void dismiss(String zone) {
        String seen = m().dangerState(), then = "";
        for (String[] p : m().proposals()) if (p[0].equals(zone)) then = p[1] + "\n" + p[3];
        if (app.confirm("Dismiss the proposal to evacuate " + zone + "?\n" + then
                + "\nOnly do this if you know that there is no danger."))
            app.act(app.asOfficer(
                    () -> m().ifStill(seen, m()::dangerState, () -> m().decideProposal(false, app.officer(), zone))));
    }

    /**
     * Asks before an evacuation, and where the danger is if nobody has said so.
     *
     * @return the choice of the place, which may be empty; or null if the officer does not want to evacuate
     */
    private ComboBox<String> askEvacuation(String question) {
        ComboBox<String> where = app.areaChooser("not known yet: the ways out may lead through it");
        Dialog<ButtonType> d = new Dialog<>();
        d.setTitle("Evacuation");
        d.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
        VBox box = new VBox(10, wrap(question));
        if (!m().knowsDanger()) box.getChildren().addAll(new Label("Where is the danger?"), where);
        d.getDialogPane().setContent(box);
        return d.showAndWait().orElse(ButtonType.CANCEL) == ButtonType.OK ? where : null;
    }

    /** Places nobody is led through: the list, and marking one or opening it again. */
    private VBox blockedCard() {
        ComboBox<String> where = app.areaChooser("Which place?"), passage = chooser(WHOLE);
        passage.setOnShowing(e -> {
            passage.getItems().setAll(WHOLE);
            try (var lockHeld = m().read()) {
                Graph g = m().map();
                int at = where.getValue() == null ? -1 : g.indexOf(where.getValue());
                if (at >= 0) for (Graph.Edge x : g.neighbours(at)) passage.getItems().add(g.name(x.to));
            }
        });
        where.valueProperty().addListener((o, was, now) -> passage.setValue(null));
        TextField why = new TextField();
        why.setPromptText("What is wrong (e.g. door jammed, lift broken)");
        CheckBox danger = new CheckBox("Dangerous (smoke, collapse): send nobody there");
        danger.setMinWidth(Region.USE_PREF_SIZE);
        Button mark = button("Mark this place", "btn-primary", e -> {
            String to = WHOLE.equals(passage.getValue()) ? null : passage.getValue();
            Result r = m().block(where.getValue(), to, why.getText(), danger.isSelected(), app.officer());
            app.act(r);
            if (!r.ok) return;
            empty(where, why);
            danger.setSelected(false);
        });
        mark.disableProperty().bind(where.valueProperty().isNull());
        why.setPrefColumnCount(22);
        FlowPane form = flow(where, new Label("Only the passage to"), passage, why, danger, mark);
        return card(
                "Blocked and dangerous places",
                wrap(
                        "Evacuation plans, public routes and the ways of the units lead around these places. The place of an alarm is one of them at once, until an officer dismisses the alarm or ends the evacuation. For a fire raise the alarm below: it also sends a unit to check and proposes the evacuation."),
                blockedBox,
                form);
    }

    private static final String WHOLE = "the whole place";

    /** @param d a row of {@link CrowdMonitor#dangers} */
    static String dangerName(String[] d) {
        return d[0] + (d[1].isEmpty() ? "" : " - " + d[1]) + " (" + d[2] + ")";
    }

    private void refreshBlocked() {
        List<Node> rows = new ArrayList<>();
        if (m().evacuationZone() != null && !m().knowsDanger()) {
            Label t = wrap("NOT KNOWN:  nobody has said where the danger is. The ways out may lead through it.");
            t.setStyle("-fx-font-weight: bold; -fx-text-fill: #C24E00;");
            rows.add(t);
        }
        for (String[] d : m().dangers()) {
            Label t = new Label((d[3].equals("danger") ? "NOT SAFE:  " : "BLOCKED:  ") + dangerName(d) + "  -  "
                    + (d[4].isEmpty() ? "alarm" : "marked by " + d[4]) + " at " + d[5]
                    + (d[6].isEmpty() ? "" : "\nTold to get out, and still there as far as we know: " + d[6]));
            t.setStyle("-fx-font-weight: bold;");
            Button open = button("Open it again", "btn", e -> openAgain(d[0], d[1]));
            rows.add(flow(t, open));
        }
        Redraw.put(blockedBox, rows.toArray(new Node[0]));
    }

    // what was sent is not sent again by mistake: the next one starts with empty fields
    private static void empty(ComboBox<String> place, TextInputControl... typed) {
        place.setValue(null);
        for (TextInputControl t : typed) t.clear();
    }

    private static final String SOS_MEANS =
            "The nearest available unit is sent at once and every unit within 5 minutes' walk is alerted. If a life is at risk, also call the emergency services.";

    /** The SOS button that is always in sight: asks where, and sends. */
    void sosDialog() {
        Dialog<ButtonType> d = new Dialog<>();
        d.setTitle("SOS");
        ButtonType send = new ButtonType("Send SOS", ButtonBar.ButtonData.OK_DONE);
        d.getDialogPane().getButtonTypes().addAll(send, ButtonType.CANCEL);
        ComboBox<String> who = app.callerChooser(), where = app.areaChooser("Choose the place");
        TextField what = new TextField();
        what.setPromptText("optional");
        // where one of the units is, the program knows
        d.getDialogPane()
                .lookupButton(send)
                .disableProperty()
                .bind(javafx.beans.binding.Bindings.createBooleanBinding(
                        () -> where.getValue() == null && FxApp.caller(who) == null, where.valueProperty(), who.valueProperty()));
        d.getDialogPane().lookupButton(send).getStyleClass().add("btn-danger");
        GridPane g = grid();
        g.addRow(0, new Label("Who needs help"), who);
        g.addRow(1, new Label("Where"), where);
        g.addRow(2, new Label("What is happening"), what);
        Label means = wrap(SOS_MEANS);
        means.setPrefWidth(420);
        d.getDialogPane().setContent(new VBox(10, means, g));
        d.getDialogPane().getStylesheets().add(FxApp.class.getResource("crowdwatch.css").toExternalForm());
        if (d.showAndWait().orElse(ButtonType.CANCEL) == send)
            app.act(m().sosByRadio(where.getValue(), FxApp.caller(who), what.getText()));
    }

    /** The SOS form of this screen: asks once more, then sends. */
    private void sosFromCard() {
        String area = sosArea.getValue(), unit = FxApp.caller(sosCaller);
        if (area == null && unit == null) {
            app.say("Choose the place where help is needed.");
            return;
        }
        if (!app.confirm("Send SOS for " + (unit == null ? area : unit + (area == null ? "" : " at " + area)) + "?\n" + SOS_MEANS)) return;
        Result r = m().sosByRadio(area, unit, sosText.getText());
        app.act(r);
        if (!r.ok) return;
        empty(sosArea, sosText);
        sosCaller.setValue(null);
    }

    /** The SOS and evacuation screen: evacuation state and plan, a proposal, lost persons and drafts to approve. */
    void refresh() {
        refreshEvacuation();
        refreshBlocked();
        refreshProposals();
        // rebuild the lost-person and sign lists only when they changed, so a half-made choice is not lost
        String sig = lostAndSignsSignature();
        if (sig.equals(lostSig)) return;
        lostSig = sig;
        refreshLostCases();
        refreshSigns();
    }

    /** Evacuation state, the plan, and the plan on the drawing (the live one, or a preview for the chosen zone). */
    private void refreshEvacuation() {
        planBox.getChildren().clear();
        String zone = m().evacuationZone();
        if (zone == null) addedZone = null;
        start.setText(zone == null ? "Evacuate zone" : "Extend to this zone");
        LinkedList<String[]> zones = m().evacuationZones();
        List<Node> each = new ArrayList<>();
        if (zones.size() > 1)
            for (String[] z : zones)
                each.add(new HBox(
                        10,
                        new Label(z[0] + "  -  ordered by " + z[1] + " at " + z[2]),
                        button(
                                "End " + z[0] + " only",
                                "btn",
                                e -> endEvacuation(z[0]))));
        Redraw.put(zonesBox, each.toArray(new Node[0]));
        evacState.setText(
                zone == null
                        ? "No evacuation in progress. The plan appears here when one starts."
                        : "EVACUATION of " + zone + " in progress. Plan sent to every unit:");
        evacState.setStyle(zone == null ? "" : "-fx-font-weight: bold; -fx-text-fill: #C24E00");
        for (String line : m().evacuationPlan()) planBox.getChildren().add(wrap(line));
        // the plan on the drawing: the live one, or a preview for the chosen zone
        String pz = zone != null ? addedZone : zonePick.getValue();
        LinkedList<String[]> rows = zone != null || pz != null ? m().evacuationRows(pz) : null;
        Node em = rows == null || rows.isEmpty() ? null : app.venueMap(rows, 740, SOS_WIDTH + 14, ROOM);
        evacMapBox.getChildren().clear();
        if (em != null) {
            int clear = 0;
            for (String[] r : rows)
                if ("zone".equals(r[4]) && r[6] != null && r[6].matches("\\d+") && m().evacuationClearMinutesKnown())
                    clear = Math.max(clear, Integer.parseInt(r[6]));
            Label est = new Label(
                    (pz == null ? "Live plan" : zone == null ? "Preview for " + pz : "Preview with " + pz + " added")
                            + (clear > 0 ? ": the zone is clear in about " + clear + " min" : "")
                            + (pz == null ? "" : zone == null ? " (nothing has been started)" : " (nothing has been sent)"));
            est.setStyle("-fx-font-weight: bold;");
            evacMapBox.getChildren().addAll(est, em);
        }
    }

    /** The evacuations the system proposes, each with the officer's two choices. */
    private void refreshProposals() {
        List<Node> rows = new ArrayList<>();
        for (String[] p : m().proposals()) {
            Label t = new Label("EVACUATION PROPOSED for " + p[0] + ": " + p[1] + " (since " + p[2]
                    + "). The system never starts an evacuation by itself.");
            t.setWrapText(true);
            t.setStyle("-fx-font-weight: bold;");
            HBox.setHgrow(t, javafx.scene.layout.Priority.ALWAYS);
            HBox row = new HBox(
                    10,
                    t,
                    button(
                            m().evacuationZone() == null ? "Start evacuation" : "Extend the evacuation",
                            "btn-danger",
                            e -> startProposed(p[0])),
                    button(
                            "Dismiss",
                            "btn",
                            e -> dismiss(p[0])));
            row.setAlignment(Pos.CENTER_LEFT);
            row.getStyleClass().add("card");
            row.setStyle("-fx-border-color: #FF4D5E;");
            rows.add(row);
        }
        Redraw.put(proposalBox, rows.toArray(new Node[0]));
    }

    /** @return what the lost-person and sign lists show, to tell when they need rebuilding */
    private String lostAndSignsSignature() {
        StringBuilder sig = new StringBuilder();
        for (Incident i : m().lostCases())
            sig.append(i.id)
                    .append(i.foundAt != null)
                    .append(i.minutesOpen(m().now()))
                    .append(i.unitId)
                    .append(i.searchMinutes)
                    .append(m().meetingFor(i.area.id)) // a fire moves it, and the search goes around the place
                    .append(String.join(",", m().searchAreas(i).toArray(new String[0])))
                    .append('|');
        for (crowdwatch.core.AutoRules.Announcement a : m().pendingAnnouncements())
            sig.append('#').append(a.id);
        return sig.toString();
    }

    /** One tile per open lost-person case. */
    private void refreshLostCases() {
        lostBox.getChildren().clear();
        for (Incident i : m().lostCases()) lostBox.getChildren().add(lostCaseTile(i));
        if (lostBox.getChildren().isEmpty()) lostBox.getChildren().add(sub("No open lost-person cases."));
    }

    /** A lost-person case: missing or found, where to search or bring them, and its commands. */
    private VBox lostCaseTile(Incident i) {
        Label head = new Label(i + "  "
                + (i.foundAt != null
                        ? "FOUND at " + i.foundWhere + " by " + i.foundBy
                        : "MISSING " + i.minutesOpen(m().now()) + " min")
                + "  -  last seen " + i.area.id);
        head.setStyle("-fx-font-weight: bold;");
        Label d = wrap(i.details);
        Label s = sub(
                i.foundAt != null
                        ? "Bring to " + m().meetingFor(i.area.id) + ", check identity, then resolve."
                        : "Search: " + String.join(", ", m().searchAreas(i).toArray(new String[0]))
                                + "   Meeting point: " + m().meetingFor(i.area.id) + "   On the case: "
                                + (i.unitId == null ? "waiting" : i.unitId));
        int id = i.id;
        FlowPane acts = flow(button("Open", "btn", e -> app.openIncident(id)));
        if (i.foundAt == null) {
            // the tile is made anew every minute, the choice stays
            ComboBox<String> where = foundWhere.computeIfAbsent(id, k -> app.areaChooser("Found where?"));
            Button found = button(
                    "Mark found", "btn-primary", e -> app.act(m().found(id, where.getValue(), app.officer())));
            found.disableProperty().bind(where.valueProperty().isNull());
            acts.getChildren().addAll(where, found);
        }
        VBox box = new VBox(4, head, d, s, acts);
        box.getStyleClass().addAll("tile", i.foundAt != null ? "lvl-LOW" : "lvl-VIOLET");
        box.setStyle("-fx-cursor: default;");
        return box;
    }

    /** Public messages drafted by the system, each to approve or reject. */
    private void refreshSigns() {
        signsBox.getChildren().clear();
        for (crowdwatch.core.AutoRules.Announcement a : m().pendingAnnouncements()) {
            int id = a.id;
            Label t = wrap("#" + a.id + "  " + a.text);
            HBox row = new HBox(
                    8,
                    button(
                            "Approve and send",
                            "btn-primary",
                            e -> app.act(app.asOfficer(() -> m().decideAnnouncement(id, true, app.officer())))),
                    button(
                            "Reject",
                            "btn",
                            e -> app.act(app.asOfficer(() -> m().decideAnnouncement(id, false, app.officer())))));
            signsBox.getChildren().add(new VBox(4, t, row));
        }
        if (signsBox.getChildren().isEmpty()) signsBox.getChildren().add(sub("No drafts waiting."));
    }
}
