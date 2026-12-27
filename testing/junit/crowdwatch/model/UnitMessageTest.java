package crowdwatch.model;

import static org.junit.jupiter.api.Assertions.assertEquals;

import crowdwatch.model.Enums.MessageKind;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;

/** The first word that a unit reads or hears says what it has to do. */
class UnitMessageTest {
    private static String shown(MessageKind kind, String text) {
        return new UnitMessage(LocalDateTime.of(2026, 12, 27, 14, 7), kind, 0, text).toString();
    }

    // "CANCELLED  STOP: do not go to GATE-B any more" can be read as: the stop is cancelled
    @Test
    void theKindOfAMessageNeverSaysTheOppositeOfItsOrder() {
        String[][] orders = {
            {"CANCELLED", "STOP: do not go to GATE-B any more, GATE-B is not safe (Fire). Wait for your next task."},
            {"CANCELLED", "STAND DOWN from I1001: Called back by the control room. Wait for your next task."},
            {"LOOKOUT", "STAND DOWN lookout I1003: found at HALL. Thank you."},
            {"LOOKOUT", "NEW MEETING POINT for I1001: BAR, NOT GATE. Bring the person there."},
            {"MOVE", "STAND DOWN reinforcement at HALL: it has been calm for 10 min. Stay where you are."},
            {"HOLD", "OPEN AGAIN: GATE-B is back to LOW. Let people through as usual."},
            {"EVACUATE", "Evacuation of B ended by Ann, but the evacuation of A GOES ON."},
            {"SOS_NEARBY", "SOS NEARBY at HALL (Hall), 2 min from you: a fight. Assist if you can and tell the control room."},
        };
        for (String[] x : orders) assertEquals("27/12 14:07  " + x[1], shown(MessageKind.valueOf(x[0]), x[1]));
    }

    @Test
    void whatPeopleWriteAndWhatIsNoOrderHasItsKindInFront() {
        assertEquals("27/12 14:07  MESSAGE  CALL ME", shown(MessageKind.MESSAGE, "CALL ME"));
        assertEquals("27/12 14:07  BROADCAST  FROM CONTROL (Omar): run", shown(MessageKind.BROADCAST, "FROM CONTROL (Omar): run"));
        assertEquals("27/12 14:07  TASK  I1002 FOUND at HALL", shown(MessageKind.TASK, "I1002 FOUND at HALL"));
        assertEquals("27/12 14:07  RELEASED  I1001 closed.", shown(MessageKind.RELEASED, "I1001 closed."));
        assertEquals("27/12 14:07  SHIFT  A", shown(MessageKind.SHIFT, "A"));
        assertEquals("27/12 14:07  SHIFT  ", shown(MessageKind.SHIFT, ""));
    }
}
