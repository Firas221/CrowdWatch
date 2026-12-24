package crowdwatch.fx;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.ds.LinkedList;
import crowdwatch.model.*;
import java.util.ArrayList;
import java.util.List;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.*;
import javafx.scene.layout.*;

/**
 * The SOS and evacuation screen of the desktop console: the SOS form, evacuation with its plan on the
 * drawing, the automation's evacuation proposal, lost-person cases, and public messages to approve.
 */
final class EmergencyScreen {
    private final FxApp app;
    private final ComboBox<String> sosArea = new ComboBox<>(), zonePick = new ComboBox<>();
    private final VBox planBox = new VBox();
    private final VBox proposalBox = new VBox(8), lostBox = new VBox(10), signsBox = new VBox(8);
    private final VBox evacMapBox = new VBox(6), zonesBox = new VBox(6);
    private final Label evacState = new Label();
    private Button start;
    // the zone whose evacuation is previewed on top of the one in progress, or null for the live plan
    private String addedZone;
    // what the lost-person and sign lists last showed
    private String lostSig;

    EmergencyScreen(FxApp app) {
        this.app = app;
    }

    private CrowdMonitor m() {
        return app.monitor();
    }

    /** Fills the area and zone choices for a newly loaded venue. */
    void venueChanged(ObservableList<String> ids, ObservableList<String> zones, String first) {
        sosArea.setItems(FXCollections.observableArrayList(ids));
        zonePick.setItems(zones);
        zonePick.getSelectionModel().selectFirst();
        sosArea.setValue(first);
    }

    /** SOS and evacuation: SOS form, evacuation zone with its live plan, message to all units. */
    Node build() {
        VBox sosCard = sosCard(), evCard = evacuationCard(), lostCard = lostPersonsCard(), signsCard = signsCard();
        return new VBox(14, proposalBox, new HBox(14, sosCard, evCard), new HBox(14, lostCard, signsCard));
    }

    // the SOS form is at least this wide
    private static final int SOS_WIDTH = 320;

    /** The SOS form: area and details. */
    private VBox sosCard() {
        TextField sosText = new TextField();
        sosText.setPromptText("What is happening (e.g. fight, one person injured)");
        Button sos = FxApp.button("Send SOS", "btn-danger", e -> sosDialog(sosText.getText()));
        sos.setMaxWidth(Double.MAX_VALUE);
        Label sosHelp = new Label(
                "Sends the nearest available unit, alerts every unit within 5 minutes as backup, and takes a unit from a low-priority task if none is free.");
        sosHelp.setWrapText(true);
        sosHelp.getStyleClass().add("sub");
        GridPane sf = FxApp.grid();
        sf.addRow(0, new Label("Area"), sosArea);
        sf.addRow(1, new Label("Details"), sosText);
        VBox sosCard = FxApp.card("SOS - person in danger", sosHelp, sf, sos);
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
        start = FxApp.button("Evacuate zone", "btn-danger", e -> {
            String zone = zonePick.getValue();
            String question = m().evacuationZone() == null
                    ? "Evacuate " + zone + "?"
                    : "Extend the evacuation of " + m().evacuationZone() + " to " + zone + "?";
            if (!app.confirm(question + " Every unit will be told.")) return;
            addedZone = null; // it is part of the live plan now
            app.act(app.asOfficer(() -> m().evacuate(zone, app.officer())));
        });
        Button end = FxApp.button(
                "End evacuation", "btn", e -> app.act(app.asOfficer(() -> m().endEvacuation(app.officer()))));
        TextField bc = new TextField();
        bc.setPromptText("Message to every unit on duty");
        HBox.setHgrow(bc, javafx.scene.layout.Priority.ALWAYS);
        Button send = FxApp.button(
                "Send to all units",
                "btn-primary",
                e -> app.act(app.asOfficer(() -> m().broadcast(bc.getText(), app.officer()))));
        Button preview = FxApp.button("Preview on map", "btn", e -> {
            addedZone = m().evacuationZone() == null ? null : zonePick.getValue();
            app.refresh();
        });
        VBox evCard = FxApp.card(
                "Evacuation",
                evHelp,
                new HBox(8, new Label("Zone"), zonePick, start, end, preview),
                evacState,
                zonesBox,
                evacMapBox,
                planBox,
                FxApp.sectionLabel("Message to all units"),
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
        ComboBox<String> lostArea = areaChooser("Last seen at");
        TextField lostContact = new TextField();
        lostContact.setPromptText("Reporter contact");
        Button lookout = FxApp.button("Send lookout", "btn-primary", e -> {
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
            app.act(m().reportIncident(code, lostArea.getValue(), lostDesc.getText(), lostContact.getText(), null));
            if (!lostDesc.getText().isBlank()) lostDesc.clear();
        });
        Button foundSomeone = FxApp.button("Found someone alone...", "btn", e -> {
            String area = lostArea.getValue();
            if (area == null || lostDesc.getText().isBlank()) {
                app.say("Choose where and describe the person found (use the fields above).");
                return;
            }
            app.act(m().foundPerson(area, lostDesc.getText(), lostContact.getText(), app.officer()));
        });
        VBox lostCard = FxApp.card(
                "Lost persons",
                FxApp.sub(
                        "A lookout goes to every unit; units at exits check people leaving; the search widens with time; escalation at 15 and 30 min."),
                new HBox(8, lostArea, lostContact),
                lostDesc,
                new HBox(8, lookout, foundSomeone),
                lostBox);
        HBox.setHgrow(lostCard, javafx.scene.layout.Priority.ALWAYS);
        return lostCard;
    }

    /** Public screens and PA (drafts to approve, an own message) and the fire alarm input. */
    private VBox signsCard() {
        TextField own = new TextField();
        own.setPromptText("Your own message for screens and the PA");
        HBox.setHgrow(own, javafx.scene.layout.Priority.ALWAYS);
        Button ownSend = FxApp.button("Send", "btn-primary", e -> {
            app.act(app.asOfficer(() -> m().announce(own.getText(), app.officer())));
            own.clear();
        });
        ComboBox<String> alarmArea = areaChooser("Alarm at");
        Button alarm = FxApp.button("Fire alarm", "btn-danger", e -> {
            if (alarmArea.getValue() != null && app.confirm("Raise a fire alarm at " + alarmArea.getValue() + "?"))
                app.act(m().alarm(alarmArea.getValue(), "Fire alarm"));
        });
        VBox signsCard = FxApp.card(
                "Public screens and PA",
                FxApp.sub("Drafted by the system; nothing reaches the public until an officer approves it."),
                signsBox,
                new HBox(8, own, ownSend),
                FxApp.sectionLabel("Alarm input"),
                new HBox(8, alarmArea, alarm));
        signsCard.setPrefWidth(460);
        signsCard.setMinWidth(380);
        return signsCard;
    }

    /** A list of the venue's areas, read afresh each time it opens. */
    private ComboBox<String> areaChooser(String prompt) {
        ComboBox<String> c = new ComboBox<>();
        c.setPromptText(prompt);
        c.setOnShowing(e -> {
            try (var lockHeld = m().write()) {
                c.getItems().setAll(m().areaTree().keysInOrder().toArray(new String[0]));
            }
        });
        return c;
    }

    /** Asks for confirmation, then sends an SOS for the chosen area. */
    void sosDialog(String text) {
        String area = sosArea.getValue();
        if (area == null) {
            app.show("emergency");
            return;
        }
        if (!app.confirm(
                "Send SOS for " + area
                        + "?\nThe nearest available unit is sent at once and every unit within 5 minutes' walk is alerted. If a life is at risk, also call the emergency services."))
            return;
        app.act(m().sos(area, null, text == null ? "" : text));
    }

    /** The SOS and evacuation screen: evacuation state and plan, a proposal, lost persons and drafts to approve. */
    void refresh() {
        refreshEvacuation();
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
                        FxApp.button(
                                "End " + z[0] + " only",
                                "btn",
                                e -> app.act(app.asOfficer(() -> m().endEvacuation(app.officer(), z[0]))))));
        Redraw.put(zonesBox, each.toArray(new Node[0]));
        evacState.setText(
                zone == null
                        ? "No evacuation in progress. The plan appears here when one starts."
                        : "EVACUATION of " + zone + " in progress. Plan sent to every unit:");
        evacState.setStyle(zone == null ? "" : "-fx-font-weight: bold; -fx-text-fill: #C24E00");
        for (String line : m().evacuationPlan()) planBox.getChildren().add(FxApp.wrap(line));
        // the plan on the drawing: the live one, or a preview for the chosen zone
        String pz = zone != null ? addedZone : zonePick.getValue();
        LinkedList<String[]> rows = zone != null || pz != null ? m().evacuationRows(pz) : null;
        Node em = rows == null || rows.isEmpty() ? null : app.venueMap(rows, 740, SOS_WIDTH + 14);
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
                    FxApp.button(
                            m().evacuationZone() == null ? "Start evacuation" : "Extend the evacuation",
                            "btn-danger",
                            e -> app.act(app.asOfficer(() -> m().decideProposal(true, app.officer(), p[0])))),
                    FxApp.button(
                            "Dismiss",
                            "btn",
                            e -> app.act(app.asOfficer(() -> m().decideProposal(false, app.officer(), p[0])))));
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
                    .append('|');
        for (crowdwatch.core.AutoRules.Announcement a : m().pendingAnnouncements())
            sig.append('#').append(a.id);
        return sig.toString();
    }

    /** One tile per open lost-person case. */
    private void refreshLostCases() {
        lostBox.getChildren().clear();
        for (Incident i : m().lostCases()) lostBox.getChildren().add(lostCaseTile(i));
        if (lostBox.getChildren().isEmpty()) lostBox.getChildren().add(FxApp.sub("No open lost-person cases."));
    }

    /** A lost-person case: missing or found, where to search or bring them, and its commands. */
    private VBox lostCaseTile(Incident i) {
        Label head = new Label(i + "  "
                + (i.foundAt != null
                        ? "FOUND at " + i.foundWhere + " by " + i.foundBy
                        : "MISSING " + i.minutesOpen(m().now()) + " min")
                + "  -  last seen " + i.area.id);
        head.setStyle("-fx-font-weight: bold;");
        Label d = FxApp.wrap(i.details);
        Label s = FxApp.sub(
                i.foundAt != null
                        ? "Bring to " + m().meetingFor(i.area.id) + ", check identity, then resolve."
                        : "Search: " + String.join(", ", m().searchAreas(i).toArray(new String[0]))
                                + "   Meeting point: " + m().meetingFor(i.area.id) + "   On the case: "
                                + (i.unitId == null ? "waiting" : i.unitId));
        int id = i.id;
        HBox acts = new HBox(8, FxApp.button("Open", "btn", e -> app.openIncident(id)));
        if (i.foundAt == null) {
            ComboBox<String> where = new ComboBox<>(FXCollections.observableArrayList(
                    m().areaTree().keysInOrder().toArray(new String[0])));
            where.setValue(i.area.id);
            acts.getChildren()
                    .addAll(
                            where,
                            FxApp.button(
                                    "Mark found",
                                    "btn-primary",
                                    e -> app.act(m().found(id, where.getValue(), app.officer()))));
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
            Label t = FxApp.wrap("#" + a.id + "  " + a.text);
            HBox row = new HBox(
                    8,
                    FxApp.button(
                            "Approve and send",
                            "btn-primary",
                            e -> app.act(app.asOfficer(() -> m().decideAnnouncement(id, true, app.officer())))),
                    FxApp.button(
                            "Reject",
                            "btn",
                            e -> app.act(app.asOfficer(() -> m().decideAnnouncement(id, false, app.officer())))));
            signsBox.getChildren().add(new VBox(4, t, row));
        }
        if (signsBox.getChildren().isEmpty()) signsBox.getChildren().add(FxApp.sub("No drafts waiting."));
    }
}
