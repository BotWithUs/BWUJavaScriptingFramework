package com.botwithus.bot.cli.gui.pages.installed;

import com.botwithus.bot.cli.gui.runners.RunnerReading;

/**
 * One client's dot in a script's row: where the script stands on that client.
 */
public enum RunnerState {

    /** Looping normally. */
    RUNNING,

    /** Running, but stuck inside one {@code onLoop} call past the watchdog's threshold. */
    STALLED,

    /** The current run ended by throwing. */
    CRASHED,

    /**
     * The runtime gave up on a thread that would not stop and cut it off from
     * the game. It cannot be started again until that thread exits.
     */
    CUT_OFF,

    /** Ran here before and is stopped now. */
    STOPPED,

    /** Asked to start again; begins once its last run has ended. */
    START_WAITING,

    /** The client is not connected: reconnecting, or its pipe is gone. */
    OFFLINE;

    /**
     * Derives the state from what the runner reports, by the shared
     * {@link RunnerReading#status()} rule. A client that is not connected wins
     * over everything else, because what its runner last said is no longer news.
     */
    public static RunnerState of(RunnerFacts facts) {
        if (!facts.isClientAlive()) {
            return OFFLINE;
        }
        return switch (facts.reading().status()) {
            case CUT_OFF -> CUT_OFF;
            case STALLED -> STALLED;
            case RUNNING -> RUNNING;
            case CRASHED -> CRASHED;
            case START_WAITING -> START_WAITING;
            case CLIENT_LOST, STOPPED -> STOPPED;
        };
    }

    /** Running, stalled or about to run: what a stop stops. */
    public boolean isActive() {
        return this == RUNNING || this == STALLED || this == START_WAITING;
    }

    /** Stalled, crashed or cut off: something a person should look at. */
    public boolean isProblem() {
        return this == STALLED || this == CRASHED || this == CUT_OFF;
    }
}
