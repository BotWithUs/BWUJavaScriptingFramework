package com.botwithus.bot.cli.gui.inspector;

import java.util.HashMap;
import java.util.Map;
import java.util.function.LongPredicate;
import java.util.function.LongSupplier;

/**
 * Which game windows may own a pinned overlay: every one but those that have
 * stopped responding. Windows makes a call that shows or raises an owned window
 * wait for its owner, so a hung owner would stop the thread that draws every
 * window of the host.
 *
 * <p>A game may own again once it has responded for {@link #STEADY_NANOS}
 * without a break, so that one going in and out of a hang does not have the
 * owner set and cleared over and over. Render thread only.</p>
 */
final class HungGames {

    /** How long a game that hung must respond before it may own a window again. */
    static final long STEADY_NANOS = 1_000_000_000L;

    private final LongPredicate isHung;
    /** The time in nanoseconds, as {@link System#nanoTime()}. */
    private final LongSupplier nanoClock;
    /** When each game window seen hung may own again, should it not hang before then. */
    private final Map<Long, Long> steadyAt = new HashMap<>();

    /** @param isHung whether a window has stopped responding, answered without waiting for it */
    HungGames(LongPredicate isHung, LongSupplier nanoClock) {
        this.isHung = isHung;
        this.nanoClock = nanoClock;
    }

    /** Whether the game window {@code game} may own an overlay now. Asked every frame it is wanted as one. */
    boolean mayOwn(long game) {
        if (isHung.test(game)) {
            steadyAt.put(game, nanoClock.getAsLong() + STEADY_NANOS);
            return false;
        }
        Long at = steadyAt.get(game);
        if (at == null) {
            return true;
        }
        if (nanoClock.getAsLong() - at < 0) {
            return false;
        }
        steadyAt.remove(game);
        return true;
    }
}
