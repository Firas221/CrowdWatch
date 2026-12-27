package crowdwatch.model;

import java.time.LocalDateTime;
import crowdwatch.model.Enums.MessageKind;

/**
 * A message sent to one response unit (scout team): a new task, a reminder, an SOS call,
 * an evacuation order or a broadcast. Messages are kept in the unit's inbox for its device
 * and handed to every delivery channel (radio gateway, console relay).
 */
public class UnitMessage {
    public final LocalDateTime time;
    public final MessageKind kind;
    // incident the message is about, or 0
    public final int incidentId;
    // text to show on the device or read out on the radio
    // changed only when a person's data is erased from it
    public String text;
    /** What an acknowledgement has to name to count for this order and no newer one, or "" if it needs none. */
    public final String sign;

    /** Creates a message that nobody has to acknowledge. */
    public UnitMessage(LocalDateTime time, MessageKind kind, int incidentId, String text) {
        this(time, kind, incidentId, text, "");
    }

    /** Creates a message. */
    public UnitMessage(LocalDateTime time, MessageKind kind, int incidentId, String text, String sign) {
        this.time = time;
        this.kind = kind;
        this.incidentId = incidentId;
        this.text = text;
        this.sign = sign;
    }

    /** @return time, kind and text on one line; without the kind if the text says it, as "HOLD" in front of "OPEN" is wrong */
    @Override
    public String toString() {
        String said = kind == MessageKind.HOLD || text.startsWith(kind.name().replace('_', ' ')) ? "" : kind + "  ";
        return time.format(HistoryEntry.FORMAT) + "  " + said + text;
    }
}
