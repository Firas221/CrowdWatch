package crowdwatch.core;

import crowdwatch.model.Unit;
import crowdwatch.model.UnitMessage;

/**
 * A way of getting a message to a response unit: a radio gateway, an SMS service, a pager
 * system or a console that a radio operator reads out.
 * <p>
 * Register channels with {@link CrowdMonitor#addChannel}. Every message sent to a unit (a new
 * task, a reminder, an SOS call, an evacuation order, a broadcast) is passed to every channel.
 * Each channel has threads of its own, so a slow one delays neither the monitor nor the other
 * channels. Every message is also kept in the unit's inbox, which the scout device page shows.
 * If {@link #deliver} throws, the message is tried again for up to 10 minutes and the monitor
 * raises a DELIVERY alert so the control room can reach the unit another way. A channel should
 * therefore give up on its own within a few seconds rather than wait for an answer that never comes.
 */
public interface UnitChannel {
    /** @return a short name for alerts, e.g. "Radio gateway" */
    String name();

    /**
     * @return how many messages may be delivered at the same time, always to different units (1 by default). With more
     *         than one, {@link #deliver} is called from several threads.
     */
    default int parallel() {
        return 1;
    }

    /**
     * Delivers one message to one unit.
     *
     * @throws Exception if the message could not be delivered
     */
    void deliver(Unit unit, UnitMessage message) throws Exception;

    /**
     * Delivers an approved public message for screens and the PA. Channels that cannot reach
     * public systems ignore it (the default).
     *
     * @param text the message
     * @throws Exception if delivery failed (a DELIVERY alert is raised)
     */
    default void announce(String text) throws Exception {}
}
