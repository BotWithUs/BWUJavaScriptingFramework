package com.botwithus.bot.api.event;

/**
 * Fired when a break begins. Today the only source is a script scheduling one with
 * {@link com.botwithus.bot.api.GameAPI#scheduleBreak(int)}; a call with a duration of zero or
 * less schedules nothing and fires no event.
 *
 * <p>{@code fatigue} and {@code risk} are <b>reserved</b>. The agent has no fatigue or risk model
 * and always sends {@code 0.0} for both, so do not read meaning into them. If a future agent fills
 * them, it will document their range and meaning at that point.
 *
 * @param durationSeconds the scheduled break duration in whole seconds: the requested duration in
 *                        milliseconds divided by 1000, truncated
 * @param fatigue         reserved; always {@code 0.0}
 * @param risk            reserved; always {@code 0.0}
 * @param timestamp       event creation time in milliseconds since epoch
 */
public record BreakStartedEvent(int durationSeconds, double fatigue, double risk, long timestamp)
        implements GameEvent {

    public BreakStartedEvent(int durationSeconds, double fatigue, double risk) {
        this(durationSeconds, fatigue, risk, System.currentTimeMillis());
    }
}
