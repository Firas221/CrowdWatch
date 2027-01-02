package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.db.Database;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Enums.IncidentStatus;
import crowdwatch.model.Enums.MessageKind;
import crowdwatch.model.Enums.Source;
import crowdwatch.model.Enums.UnitStatus;
import crowdwatch.model.Incident;
import crowdwatch.model.Unit;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Whoever calls for help is never sent to themselves: the control room read "assigned to A" or "A sent as backup", believed
 * that somebody was on the way to A, and nobody was. And until that SOS is closed the program gives them nothing else to do.
 */
class OwnSosTest {
    static final String VENUE = """
        venue: Hall
        code: hall
        ack: 2
        exit: GATE
        area: HALL | Hall | Ground | HALL | 200
        area: SIDE | Side room | Ground | HALL | 200
        area: GATE | Gate | Ground | ENTRANCE | 100
        link: HALL SIDE 2
        link: SIDE GATE 2
        category: MED | Medical | CRITICAL | first-aid
        category: INFO | Question | LOW
        unit: A | Anna | HALL | first-aid
        unit: B | Ben | GATE | first-aid
        """;

    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    CrowdMonitor m;
    final Set<String> phonesOff = new HashSet<>();

    @BeforeEach
    void open() {
        m = new CrowdMonitor(() -> time);
        m.loadVenue(VenueProfile.parse(VENUE), true);
        m.officerCheckIn("Khalid");
        minutes(1);
    }

    private void minutes(int n) {
        for (int k = 0; k < 4 * n; k++) {
            time = time.plusSeconds(15);
            for (Unit u : m.unitTree().inOrder()) if (!phonesOff.contains(u.id)) m.devicePoll(u.id);
            m.tick();
        }
    }

    private Incident sosFromA() {
        m.sos(null, "A", "a man with a knife");
        return m.findIncident(m.nextIncidentId() - 1);
    }

    private int orders(String unit) {
        int n = 0;
        var inbox = m.findUnit(unit).inbox;
        for (int k = 0; k < inbox.size(); k++) {
            MessageKind kind = inbox.get(k).kind;
            if (kind == MessageKind.SOS || kind == MessageKind.TASK || kind == MessageKind.BACKUP) n++;
        }
        return n;
    }

    @Test
    void theOtherOneIsSentAlsoWhenTheCallerStandsThere() {
        assertEquals("B", sosFromA().unitId);
        assertEquals(0, orders("A"));
    }

    @Test
    void whenThePhoneOfTheOtherIsSilentTheCallerIsNotTheBackup() {
        phonesOff.add("B");
        minutes(1);
        Incident i = sosFromA();
        assertEquals("B", i.unitId);
        String told = m.alerts().getFirst().text;
        assertTrue(told.contains("CALL B BY RADIO NOW"), told);
        assertFalse(told.contains("sent as backup"), "nobody else is there: " + told);
        assertEquals(0, orders("A"));
    }

    @Test
    void withNobodyElseItStaysOpenUntilSomebodyComes() {
        m.setUnitStatus("B", UnitStatus.OFF_DUTY);
        Incident i = sosFromA();
        assertTrue(m.alerts().getFirst().text.contains("NO UNIT AVAILABLE"), m.alerts().getFirst().text);
        minutes(12); // the regular checks, and the stand-in after 10 min
        m.reportIncident("INFO", "HALL", "where is the lift?", "", null); // A gets it, and closes it
        m.resolve(m.nextIncidentId() - 1, "told");
        minutes(1);
        assertEquals(IncidentStatus.WAITING, i.status, "the control room must see that nobody goes");
        assertNull(i.unitId);
        assertTrue(m.choices(i).isEmpty(), "nobody to choose");
        assertTrue(m.summary().contains("; 1 CALLED FOR HELP)"), m.summary());
        m.setUnitStatus("B", UnitStatus.AVAILABLE);
        minutes(1);
        assertEquals("B", i.unitId, "the first who is there");
    }

    @Test
    void whenTheOtherDoesNotAnswerTheCallerDoesNotGetIt() {
        Incident i = sosFromA();
        minutes(5); // a reminder after two minutes, unreachable after two more
        assertEquals(UnitStatus.UNREACHABLE, m.findUnit("B").status);
        assertNull(i.unitId);
        assertEquals(IncidentStatus.WAITING, i.status);
        assertEquals(0, orders("A"));
        int told = 0;
        for (var a : m.alerts()) if (a.kind == AlertKind.NO_ACK && a.text.contains("no other unit free")) told++;
        assertEquals(1, told, "and the control room hears it");
    }

    private void restart(Path dir) throws Exception {
        Database db = new Database(dir.resolve("hall").toString());
        db.save(m);
        m = new CrowdMonitor(() -> time);
        assertTrue(db.load(m));
        db.close();
    }

    @Test
    void afterARestartItIsStillNotSentToTheCaller(@TempDir Path dir) throws Exception {
        m.setUnitStatus("B", UnitStatus.OFF_DUTY);
        int id = sosFromA().id;
        restart(dir);
        minutes(2);
        assertNull(m.findIncident(id).unitId);
        assertEquals(id, m.findUnit("A").call().id);
        m.setUnitStatus("B", UnitStatus.AVAILABLE);
        assertEquals("B", m.findIncident(id).unitId);
        m.resolve(id, "over");
        assertTrue(m.findUnit("A").free());
    }

    @Test
    void afterARestartItIsKnownWhichOfTwoSimilarNamesCalled(@TempDir Path dir) throws Exception {
        m.addUnit("A:1", "Another", "HALL"); // a venue file may name them so
        m.sos(null, "A:1", "help: they are two");
        int id = m.nextIncidentId() - 1;
        restart(dir);
        assertEquals(id, m.findUnit("A:1").call().id);
        assertNull(m.findUnit("A").call());
    }

    @Test
    void whoeverCalledForHelpGetsNothingElseToDo() {
        m.addUnit("C", "Cora", "GATE", "first-aid");
        Incident sos = sosFromA();
        m.setUnitStatus("C", UnitStatus.OFF_DUTY); // only A is left, and stands there
        m.reportIncident("MED", "HALL", "fainted", "", null);
        Incident med = m.findIncident(m.nextIncidentId() - 1);
        assertEquals(IncidentStatus.WAITING, med.status, "A cannot do that now");
        assertTrue(m.choices(med).isEmpty());
        minutes(1);
        m.findIncident(sos.id).acknowledged = time; // B is there, so that nothing else happens to that SOS
        assertEquals(0, orders("A"));
        assertNull(med.unitId);
        m.setUnitStatus("C", UnitStatus.AVAILABLE);
        assertEquals("C", med.unitId, "somebody who is free gets it at once");
        m.reportIncident("INFO", "HALL", "where is the lift?", "", null);
        Incident info = m.findIncident(m.nextIncidentId() - 1);
        assertNull(info.unitId);
        m.resolve(sos.id, "the man is gone");
        assertNotNull(info.unitId, "with the SOS closed there are two again who can go");
        assertNull(m.findUnit("A").call());
    }

    @Test
    void theirPhoneSaysWhetherSomebodyComes() {
        Unit a = m.findUnit("A");
        assertNull(m.helpFor(a));
        Incident i = sosFromA();
        String end = ". You get no other task until this SOS is closed.";
        assertEquals("You called for help (" + i + "): B was told to come and has not answered yet" + end, m.helpFor(a));
        m.acknowledge("B");
        assertEquals("You called for help (" + i + "): B is on the way" + end, m.helpFor(a));
        m.evacuate("HALL", "Khalid", "HALL"); // it burns there: B is stopped before it
        assertEquals(
                "You called for help (" + i + "): B had to stop before the danger, the control room decides" + end, m.helpFor(a));
        m.decideStopped(i.id, true);
        m.confirmOnScene(i.id);
        assertEquals("You called for help (" + i + "): B is there" + end, m.helpFor(a));
        assertNull(m.helpFor(m.findUnit("B")));
        m.resolve(i.id, "over");
        assertNull(m.helpFor(a));
        assertEquals(
                "Your SOS " + i + " is closed. If you still need help, press SOS again.",
                a.inbox.last().text,
                "it may have been closed by mistake");
        m.sos("SIDE", null, "somebody else shouts");
        m.resolve(m.nextIncidentId() - 1, "over");
        int told = 0;
        for (int k = 0; k < a.inbox.size(); k++) if (a.inbox.get(k).text.startsWith("Your SOS ")) told++;
        assertEquals(1, told, "the other one was not theirs");
        m.setUnitStatus("B", UnitStatus.OFF_DUTY);
        i = sosFromA();
        assertEquals("You called for help (" + i + "): nobody is on the way yet, the control room sees it" + end, m.helpFor(a));
    }

    @Test
    void whoeverCalledForHelpGuidesNobodyOut() {
        m.setUnitStatus("B", UnitStatus.OFF_DUTY);
        m.updateOccupancy("HALL", 50, crowdwatch.model.Enums.Source.STAFF);
        assertEquals(1, m.unitsAt("HALL"));
        sosFromA();
        assertEquals(0, m.unitsAt("HALL"), "nobody who can do anything");
        m.evacuate("HALL", "Khalid");
        String nobody = "";
        for (var a : m.alerts()) if (a.text.startsWith("NO UNIT IN ")) nobody = a.text;
        assertTrue(nobody.startsWith("NO UNIT IN HALL (50 people) to guide them out"), "the control room has to send somebody: " + nobody);
    }

    // somebody does not answer, and then calls for help: perhaps for the same reason
    @Test
    void whoeverDidNotAnswerBeforeDoesNotGetThatTaskWithTheirCallForHelp() {
        m.setUnitStatus("B", UnitStatus.OFF_DUTY);
        m.reportIncident("MED", "HALL", "fainted", "", null);
        Incident med = m.findIncident(m.nextIncidentId() - 1);
        assertEquals("A", med.unitId);
        minutes(5);
        assertEquals(UnitStatus.UNREACHABLE, m.findUnit("A").status);
        Incident sos = sosFromA();
        assertEquals(UnitStatus.AVAILABLE, m.findUnit("A").status, "it is there again");
        assertNull(med.unitId, "but has other worries");
        assertNull(sos.unitId);
        m.setUnitStatus("B", UnitStatus.AVAILABLE);
        assertEquals("B", med.unitId, "the first who waited");
        m.resolve(med.id, "well again");
        assertEquals("B", sos.unitId);
    }

    @Test
    void theyStandFirstInTheListsOfTheConsoles() {
        m.addUnit("Z", "Zoe", "GATE");
        m.sos(null, "Z", "help"); // B goes; A and Z are both AVAILABLE
        assertEquals("Z", m.unitsSorted()[0].id);
        m.resolve(m.nextIncidentId() - 1, "over");
        assertEquals("A", m.unitsSorted()[0].id);
    }

    @Test
    void twoCallsAreOverWhenBothAreClosed() {
        Incident first = sosFromA(), second = sosFromA();
        m.resolve(second.id, "sent twice");
        assertSame(first, m.findUnit("A").call());
        assertFalse(m.findUnit("A").free());
        m.resolve(first.id, "over");
        assertTrue(m.findUnit("A").free());
    }

    @Test
    void whoeverCalledForHelpIsNotTakenAwayFromATaskOrSentAsReinforcement() {
        m.setUnitStatus("B", UnitStatus.OFF_DUTY);
        m.reportIncident("INFO", "HALL", "where is the lift?", "", null);
        Incident info = m.findIncident(m.nextIncidentId() - 1);
        assertEquals("A", info.unitId);
        Incident sos = sosFromA();
        String told = m.alerts().getFirst().text;
        assertTrue(told.endsWith(". A HAS " + info + " (Question at HALL): does somebody else have to do it?"), told);
        m.sos("SIDE", null, "somebody else shouts"); // A has a LOW task, and would have been pulled away
        assertEquals("A", info.unitId);
        assertNull(m.findIncident(m.nextIncidentId() - 1).unitId);
        assertNull(sos.unitId);
        m.resolve(info.id, "told"); // the task is over, the danger is not
        m.updateOccupancy("SIDE", 199, crowdwatch.model.Enums.Source.STAFF);
        minutes(2);
        assertEquals("HALL", m.findUnit("A").area.id, "not sent to the crowd");
        assertNull(m.findUnit("A").reinforcing);
        assertEquals(1, orders("A"), "only the question from before");
    }

    @Test
    void whoOnlyHasASimilarNameIsSent() {
        m.setUnitStatus("B", UnitStatus.OFF_DUTY);
        m.addUnit("A1", "Another", "HALL");
        m.addUnit("A2", "One more", "SIDE");
        m.sos(null, "A1", "help");
        Incident i = m.findIncident(m.nextIncidentId() - 1);
        assertEquals("A", i.unitId, "A is not A1");
        m.sos("HALL", null, "SOS from unit A2: read out on the radio"); // typed by the control room, not pressed by A2
        i = m.findIncident(m.nextIncidentId() - 1);
        assertNotNull(i.unitId);
    }

    // nobody can choose it by mistake either: the lists do not offer it, but a page that was loaded before the call does
    @Test
    void norCanAPersonChooseThem() {
        m.setUnitStatus("B", UnitStatus.OFF_DUTY);
        Incident i = sosFromA();
        assertEquals("A called for this help itself: choose somebody else.", m.reassign(i.id, "A", "nearest").message);
        m.reportIncident("INFO", "HALL", "where is the lift?", "", null);
        int question = m.nextIncidentId() - 1;
        assertEquals(
                "A called for help (" + i + ") and gets nothing else to do until that SOS is closed.", m.reassign(question, "A", "").message);
        assertNull(i.unitId);
        m.resolve(i.id, "over");
        assertEquals("A", m.findIncident(question).unitId);
    }

    // ------------------------------------------------------------------ who calls by radio

    private int number() {
        return m.nextIncidentId() - 1;
    }

    @Test
    void whoCallsByRadioIsNotSentToThemselvesIfTheControlRoomSaysWhoItWas() {
        Result r = m.sosByRadio(null, "A", "a man with a knife");
        assertTrue(r.ok, r.message);
        Incident i = m.findIncident(number());
        assertEquals("B", i.unitId);
        assertEquals("HALL", i.area.id, "where A is, the program knows");
        assertEquals("SOS from unit A: a man with a knife", i.details);
        assertEquals(0, orders("A"));
        assertSame(m.findUnit("A"), m.sosCaller(i));
        assertTrue(m.helpFor(m.findUnit("A")).startsWith("You called for help (" + i + "): B was told to come"), m.helpFor(m.findUnit("A")));
        m.sosByRadio("SIDE", "A", "");
        assertEquals("SIDE", m.findIncident(number()).area.id, "but A may be somewhere else by now");
        m.sosByRadio("SIDE", "", "a visitor fell");
        assertNull(m.sosCaller(m.findIncident(number())), "somebody else");
        assertFalse(m.sosByRadio("", "", "help").ok, "no place, and nobody whose place is known");
    }

    @Test
    void aCallByRadioSaysNothingAboutThePhone() {
        phonesOff.add("A");
        m.reportIncident("MED", "HALL", "a man fell", "", null);
        assertEquals("A", m.findIncident(number()).unitId);
        minutes(6);
        assertEquals(UnitStatus.UNREACHABLE, m.findUnit("A").status);
        m.sosByRadio(null, "A", "stuck in the lift");
        assertEquals(UnitStatus.UNREACHABLE, m.findUnit("A").status, "orders still do not reach the phone");
        m.sos(null, "A", "stuck in the lift");
        assertEquals(UnitStatus.AVAILABLE, m.findUnit("A").status, "now they have pressed SOS on it");
    }

    @Test
    void whoIsNearestAndThereAlreadyMayBeTheOneWhoCalled() {
        Result r = m.sos("HALL", null, "help");
        Incident i = m.findIncident(number());
        assertEquals("A", i.unitId, "nobody has said who called");
        String hint = " nearby unit(s) alerted. A is there already: if it called for help itself, say so in " + i;
        assertTrue(r.message.endsWith(": assigned to A. 1" + hint + "."), r.message);
        assertTrue(m.alerts().getFirst().text.endsWith(": assigned to A; 1" + hint), m.alerts().getFirst().text);
        r = m.sosCaller(i.id, "A");
        assertEquals("A itself called for " + i + ": assigned to B. It gets nothing else to do until that SOS is closed.", r.message);
        assertEquals("B", i.unitId);
        assertEquals(IncidentStatus.ASSIGNED, i.status);
        assertNull(i.acknowledged, "B has not said yet that it comes");
        assertEquals("SOS from unit A: help", i.details);
        Unit a = m.findUnit("A");
        assertEquals(UnitStatus.AVAILABLE, a.status);
        assertSame(i, a.call());
        assertEquals(
                "STAND DOWN from " + i + ". You called for help (" + i + "): B was told to come and has not answered yet. You get no"
                        + " other task until this SOS is closed.",
                a.inbox.last().text);
        assertEquals(i + " at Hall: A itself called for help: assigned to B", m.alerts().getFirst().text);
        // the same is known already, or cannot be
        assertEquals("A called for " + i + " itself.", m.sosCaller(i.id, "B").message);
        m.reportIncident("INFO", "HALL", "where is the lift?", "", null);
        assertEquals("I" + number() + " (Question) is not a call for help.", m.sosCaller(number(), "A").message);
        assertEquals("No incident I9.", m.sosCaller(9, "A").message);
        m.resolve(i.id, "over");
        assertEquals(i + " is resolved.", m.sosCaller(i.id, "A").message);
        assertNull(a.call());
        m.alarm("HALL", "Smoke");
        assertFalse(m.alerts().getFirst().text.contains("itself called for help"), "it was sent to look, nobody has called");
        assertFalse(m.mayBeOwnCall(m.findIncident(number())));
        assertNull(m.thereAlready(m.findIncident(number())));
    }

    // "Anna has fallen down the stairs": the control room types that in as a medical case, and Anna is the nearest first-aider
    @Test
    void aColleagueWhoIsHurtMayHaveBeenTypedInAsAMedicalCase() {
        Result r = m.reportIncident("MED", "HALL", "fell down the stairs", "", null);
        Incident i = m.findIncident(number());
        Unit a = m.findUnit("A");
        assertEquals("A", i.unitId);
        assertEquals(
                i + " recorded and assigned to A at HALL. A is there already: if it called for help itself, say so in " + i + ".", r.message);
        assertSame(a, m.thereAlready(i));
        assertTrue(m.mayBeOwnCall(i));
        r = m.sosCaller(i.id, "A");
        assertEquals("A itself called for " + i + ": assigned to B. It gets nothing else to do until that case is closed.", r.message);
        assertEquals("B", i.unitId);
        assertEquals("SOS from unit A: fell down the stairs", i.details);
        assertFalse(m.mayBeOwnCall(i), "it is known");
        assertNull(m.thereAlready(i));
        assertEquals(
                "STAND DOWN from " + i + ". You called for help (" + i + "): B was told to come and has not answered yet. You get no"
                        + " other task until this case is closed.",
                a.inbox.last().text);
        assertEquals(AlertKind.SOS, m.alerts().getFirst().kind, "it sounds in the control room");
        m.reportIncident("INFO", "HALL", "where is the lift?", "", null);
        assertNull(m.findIncident(number()).unitId, "B is busy, and A gets nothing else to do");
        assertEquals(
                "A called for help (" + i + ") and gets nothing else to do until that case is closed.",
                m.reassign(number(), "A", "").message);
        assertEquals("A called for this help itself: choose somebody else.", m.reassign(i.id, "A", "").message);
        m.resolve(i.id, "over");
        boolean told = false;
        for (int k = 0; k < a.inbox.size(); k++)
            told |= a.inbox.get(k).text.equals("Your case " + i + " is closed. If you still need help, press SOS.");
        assertTrue(told);
        assertNull(a.call());
    }

    @Test
    void itStaysKnownAfterARestart(@TempDir Path dir) throws Exception {
        m.reportIncident("MED", "HALL", "fell down the stairs", "", null);
        int id = number();
        assertTrue(m.sosCaller(id, "A").ok);
        restart(dir);
        assertSame(m.findUnit("A"), m.sosCaller(m.findIncident(id)));
        assertFalse(m.findUnit("A").free());
    }

    // only somebody who can help is any use to them: a first-aider from a task that can wait, and neither of the stewards nearer by
    @Test
    void aHurtColleagueGetsAFirstAiderAlsoFromATaskThatCanWait() {
        m = new CrowdMonitor(() -> time);
        m.loadVenue(VenueProfile.parse(VENUE + "unit: C | Carl | SIDE\nunit: D | Dora | SIDE\n"), true);
        m.officerCheckIn("Khalid");
        m.reportIncident("INFO", "SIDE", "where is the exit?", "", null);
        assertEquals("C", m.findIncident(number()).unitId, "one of the stewards has a task that can wait as well");
        m.setUnitStatus("A", UnitStatus.OFF_DUTY);
        m.reportIncident("INFO", "GATE", "where is the lift?", "", null);
        Incident question = m.findIncident(number());
        assertEquals("B", question.unitId);
        m.setUnitStatus("A", UnitStatus.AVAILABLE);
        m.reportIncident("MED", "HALL", "fell down the stairs", "", null);
        Incident i = m.findIncident(number());
        Result r = m.sosCaller(i.id, "A");
        assertTrue(r.message.contains(": assigned to B (taken from a lower-priority task)."), r.message);
        assertEquals(IncidentStatus.WAITING, question.status);
    }

    // it is at the head of the list then, whatever the venue thinks of such cases
    @Test
    void whoeverCallsIsInDangerWhateverTheCaseCountsAs() {
        CrowdMonitor n = new CrowdMonitor(() -> time);
        n.loadVenue(VenueProfile.parse(VENUE.replace("Medical | CRITICAL", "Medical | NORMAL")), true);
        n.reportIncident("MED", "HALL", "fell down the stairs", "", null);
        Incident i = n.findIncident(n.nextIncidentId() - 1);
        assertEquals("A", i.unitId);
        assertTrue(n.sosCaller(i.id, "A").ok);
        assertEquals("B", i.unitId);
        assertEquals(crowdwatch.model.Enums.Priority.CRITICAL, i.priority);
        // and if somebody else was on the way already
        n.resolve(i.id, "over");
        n.setUnitStatus("A", UnitStatus.OFF_DUTY);
        n.reportIncident("MED", "HALL", "fell down the stairs", "", null);
        i = n.findIncident(n.nextIncidentId() - 1);
        n.setUnitStatus("A", UnitStatus.AVAILABLE);
        assertEquals("B", i.unitId);
        assertTrue(n.sosCaller(i.id, "A").ok);
        assertEquals("B", i.unitId, "it goes on");
        assertEquals(crowdwatch.model.Enums.Priority.CRITICAL, i.priority);
    }

    // in a list it was easily missed: the consoles show these on every page, and sound for them again and again
    @Test
    void anSosIsShownUntilSomebodyIsThere() {
        m.reportIncident("INFO", "HALL", "where is the lift?", "", null);
        m.alarm("GATE", "Smoke");
        assertEquals(0, m.openCalls().size(), "the look at what an alarm is about stands there as a proposal");
        m.decideProposal(false, "Khalid", m.proposals().getFirst()[0]);
        m.resolve(number(), "nothing");
        Incident i = sosFromA();
        assertSame(i, m.openCalls().getFirst());
        m.acknowledge(i.unitId);
        assertTrue(m.isOpenCall(i));
        m.confirmOnScene(i.id);
        assertEquals(0, m.openCalls().size());
    }

    @Test
    void somebodyElseWasSentAlready() {
        m.setUnitStatus("A", UnitStatus.OFF_DUTY);
        m.sos("HALL", null, "help");
        Incident i = m.findIncident(number());
        assertEquals("B", i.unitId);
        m.setUnitStatus("A", UnitStatus.AVAILABLE);
        m.reportIncident("INFO", "HALL", "where is the lift?", "", null);
        assertEquals("A", m.findIncident(number()).unitId);
        assertFalse(m.sosCaller(i.id, "X").ok);
        Result r = m.sosCaller(i.id, "A");
        assertTrue(r.ok, r.message);
        assertEquals("B", i.unitId, "it goes on");
        assertTrue(
                m.alerts().getFirst().text.endsWith(
                        ": A itself called for help. A HAS I" + number() + " (Question at HALL): does somebody else have to do it?"),
                m.alerts().getFirst().text);
    }

    @Test
    void withNobodyElseTheSosWaitsForSomebodyWhoCanCome() {
        m.setUnitStatus("B", UnitStatus.OFF_DUTY);
        m.sos("HALL", null, "help");
        Incident i = m.findIncident(number());
        Result r = m.sosCaller(i.id, "A");
        assertTrue(r.message.contains("NO UNIT AVAILABLE - waiting in the CRITICAL queue"), r.message);
        assertEquals(IncidentStatus.WAITING, i.status);
        minutes(3);
        assertNull(i.unitId);
        m.setUnitStatus("B", UnitStatus.AVAILABLE);
        assertEquals("B", i.unitId);
    }

    @Test
    void afterARestartItIsStillKnownWhoCalledByRadio(@TempDir Path dir) throws Exception {
        m.setUnitStatus("B", UnitStatus.OFF_DUTY);
        m.sos("HALL", null, "help");
        m.sosCaller(number(), "A");
        restart(dir);
        assertNotNull(m.findUnit("A").call());
        minutes(1);
        assertNull(m.findIncident(number()).unitId);
    }

    // the control room relied on somebody who needed help themselves
    @Test
    void whoeverCalledForHelpHoldsNobodyBack() {
        m.loadVenue(VenueProfile.parse(FlowHoldsTest.VENUE), true);
        int full = m.findArea("BAR").capacity * 130 / 100;
        m.updateOccupancy("BAR", full, Source.STAFF);
        assertTrue(m.findUnit("W").inbox.last().text.startsWith("HOLD FLOW into BAR "));
        m.sos(null, "W", "help");
        String alert = m.alerts().getFirst().text;
        assertTrue(alert.contains("W KEPT PEOPLE BACK FROM BAR: send somebody else there"), alert);
        m.resolve(number(), "over");
        m.updateOccupancy("BAR", 0, Source.STAFF);
        minutes(1);
        assertTrue(m.findUnit("W").inbox.last().text.startsWith("OPEN AGAIN: BAR "), m.findUnit("W").inbox.last().text);
        // nor are they asked to begin with it
        m.sos(null, "W", "help");
        int before = m.findUnit("W").inbox.size();
        m.updateOccupancy("BAR", full, Source.STAFF);
        minutes(1);
        assertEquals(before, m.findUnit("W").inbox.size());
        m.resolve(number(), "over");
        minutes(1);
        assertEquals(3, m.findUnit("W").inbox.toString().split("HOLD FLOW into BAR ").length, "now they can: " + m.findUnit("W").inbox);
    }
}
