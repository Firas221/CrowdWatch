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
    /** The how-manieth message of its unit this is; set by {@link Unit#receive}. */
    public int number;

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

    /** @return time, kind and text on one line; without the kind where the text says itself what to do */
    @Override
    public String toString() {
        return time.format(HistoryEntry.FORMAT) + "  " + (saysItself() ? "" : kind + "  ") + text;
    }

    // orders begin in capitals. "HOLD" in front of "OPEN AGAIN", "LOOKOUT" in front of "STAND DOWN" or "CANCELLED" in front of "STOP:
    // do not go there" would say the opposite (the scouts' page has the same rule)
    private boolean saysItself() {
        if (kind == MessageKind.MESSAGE || kind == MessageKind.BROADCAST) return false;
        return kind == MessageKind.EVACUATE
                || text.length() > 1 && Character.isUpperCase(text.charAt(0)) && Character.isUpperCase(text.charAt(1));
    }
}
