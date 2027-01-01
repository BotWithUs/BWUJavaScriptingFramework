package com.botwithus.bot.core.runtime;

import java.util.Objects;

/** What became of a request to start a script; see {@link ScriptRunner#requestStart()}. */
public sealed interface StartOutcome {

    /** A run was started. */
    record Started() implements StartOutcome { }

    /** The run begins by itself once the previous one has ended. */
    record Waiting() implements StartOutcome { }

    /** The script was running already. */
    record AlreadyRunning() implements StartOutcome { }

    /** Refused: an earlier run ignored its stop and was cut off, so this runner never starts again. */
    record CutOff() implements StartOutcome { }

    /**
     * Refused: this runner was taken out of its runtime, by a reload for example, and never starts again.
     *
     * @param isStillEnding whether its last run has not ended yet
     */
    record Removed(boolean isStillEnding) implements StartOutcome { }

    /** Refused: the pipe of the script's client is closed. */
    record ClientDown(ClientLoss why) implements StartOutcome {
        public ClientDown {
            Objects.requireNonNull(why, "why");
        }
    }
}
