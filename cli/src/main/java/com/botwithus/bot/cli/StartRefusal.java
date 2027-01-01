package com.botwithus.bot.cli;

import com.botwithus.bot.core.runtime.StartOutcome;

import java.util.Optional;

/** Words a refused start for whoever asked for it. */
public final class StartRefusal {

    private static final String CANNOT_START = "Can't start: ";
    private static final String CUT_OFF =
            "its last run ignored Stop and was cut off. Restart BotWithUs to use it again.";
    private static final String REMOVED =
            "this copy of the script was unloaded. Pick it again under Start a script, or reload scripts.";
    private static final String STILL_ENDING =
            "its last run has not ended yet. Try again in a moment.";

    private StartRefusal() {}

    /** Why {@code outcome} is no start; empty when the script runs or is about to. */
    public static Optional<String> of(StartOutcome outcome) {
        return reasonOf(outcome).map(CANNOT_START::concat);
    }

    /** As {@link #of(StartOutcome)}, and names the script and its client's pipe. */
    public static Optional<String> of(StartOutcome outcome, String script, String pipe) {
        return reasonOf(outcome).map(why -> "Can't start " + script + " on " + pipe + ": " + why);
    }

    /** As {@link #of(StartOutcome)}, for a sentence that already says that the script did not start. */
    public static Optional<String> reasonOf(StartOutcome outcome) {
        return switch (outcome) {
            case StartOutcome.ClientDown down -> Optional.of(down.why().startReason());
            case StartOutcome.CutOff _ -> Optional.of(CUT_OFF);
            case StartOutcome.Removed removed -> Optional.of(removed.isStillEnding() ? STILL_ENDING : REMOVED);
            case StartOutcome.Started _, StartOutcome.Waiting _, StartOutcome.AlreadyRunning _ -> Optional.empty();
        };
    }
}
