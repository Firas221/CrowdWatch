package crowdwatch.core;

import java.io.PrintStream;
import java.util.function.UnaryOperator;
import crowdwatch.model.Enums.MessageKind;
import crowdwatch.model.Unit;
import crowdwatch.model.UnitMessage;
import crowdwatch.util.WallTime;

/**
 * Radio-operator relay for server mode: prints unit messages as "RADIO &gt;&gt; unit: text" so an
 * operator can read them out on the radio.
 * <p>
 * To keep the list short enough for a person to work through, it prints only what the unit
 * cannot already see: messages for units whose device has not been in contact for
 * {@link #DEVICE_ONLINE_SECONDS} seconds (no device, or the device is offline). "Task closed"
 * confirmations are never printed, because the unit closed the task itself. Everything is still
 * kept in the unit's inbox and sent to a radio gateway, if one is configured.
 * <p>
 * The operator needs a lost person's description to read it out; a log file that keeps it does not. So the file can be
 * given its own stream, which gets the text without the personal details.
 */
public class ConsoleRelay implements UnitChannel {
    /** A device seen within this many seconds counts as online (it polls every 3 s). */
    public static final int DEVICE_ONLINE_SECONDS = 30;

    // the screen (null if nobody sits at one), and the log (null if there is none) with what is hidden from it
    private final PrintStream out, log;
    private final UnaryOperator<String> forLog;
    private final Clock clock;
    // messages not printed because the unit's device showed them
    private int skipped;

    /**
     * @param out   where to print (System.out in server mode)
     * @param clock time source, to decide whether a device is online
     */
    public ConsoleRelay(PrintStream out, Clock clock) {
        this(out, null, UnaryOperator.identity(), clock);
    }

    /**
     * @param out    the screen, or null if there is none (a service)
     * @param log    where the lines are kept, or null
     * @param forLog takes personal details out of a line for the log ({@link CrowdMonitor#hidePersonal})
     * @param clock  time source, to decide whether a device is online
     */
    public ConsoleRelay(PrintStream out, PrintStream log, UnaryOperator<String> forLog, Clock clock) {
        this.out = out;
        this.log = log;
        this.forLog = forLog;
        this.clock = clock;
    }

    private void print(String who, String text) {
        if (out != null) out.println(who + text);
        if (log != null) log.println(who + forLog.apply(withoutMessage(text)));
    }

    // what the control room writes to a unit may name anyone: the log says only that it wrote
    private static String withoutMessage(String text) {
        int start = text.startsWith("FROM CONTROL (") ? text.indexOf("): ") : -1;
        return start < 0 ? text : text.substring(0, start + 3) + "(message)";
    }

    /** @return "Console radio relay" */
    public String name() {
        return "Console radio relay";
    }

    /** Prints the message unless the unit's device is online or it is only a "task closed" note. */
    public synchronized void deliver(Unit u, UnitMessage msg) {
        // its phone, not a call by radio, shows it the message
        boolean online = u.phoneSeen != null
                && WallTime.between(u.phoneSeen, clock.now()).getSeconds() < DEVICE_ONLINE_SECONDS;
        if (online || msg.kind == MessageKind.RELEASED) {
            skipped++;
            return;
        }
        if (msg.kind == MessageKind.LOOKOUT) {
            // a lookout goes to every unit: the radio operator reads it out once to all units
            String key = msg.incidentId + ":" + msg.text.substring(0, Math.min(40, msg.text.length()));
            if (key.equals(lastLookout)) {
                skipped++;
                return;
            }
            lastLookout = key;
            print("RADIO >> ALL UNITS: ", msg.text.replaceAll("\\. YOU ARE [^.]*", ""));
            return;
        }
        print("RADIO >> " + u.id + " (" + u.name + "): ", msg.text);
    }

    // the last lookout read out, so the same lookout is not repeated for every unit
    private String lastLookout;

    /** Prints an approved public message for the PA operator. */
    @Override
    public synchronized void announce(String text) {
        print("SIGNS/PA >> ", text);
    }

    /** @return how many messages were not printed because the unit's device showed them */
    public synchronized int skipped() {
        return skipped;
    }
}
