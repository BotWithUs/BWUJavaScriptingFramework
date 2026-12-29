package com.botwithus.bot.cli;

import com.botwithus.bot.core.runtime.StartOutcome;

import java.util.Optional;

/** Words a refused start for whoever asked for it. */
public final class StartRefusal {

    private static final String CUT_OFF =
            "Can't start: its last run ignored Stop and was cut off. Restart BotWithUs to use it again.";

    private StartRefusal() {}

    /** Why {@code outcome} is no start; empty when the script runs or is about to. */
    public static Optional<String> of(StartOutcome outcome) {
        return switch (outcome) {
            case StartOutcome.ClientDown down -> Optional.of(down.why().startText());
            case StartOutcome.CutOff _ -> Optional.of(CUT_OFF);
            case StartOutcome.Started _, StartOutcome.Waiting _, StartOutcome.AlreadyRunning _ -> Optional.empty();
        };
    }
}
