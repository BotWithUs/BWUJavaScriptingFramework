package com.botwithus.bot.core.runtime;

import java.util.concurrent.TimeUnit;

/**
 * Lets tests outside this package have a real runtime give up on a stuck script
 * without waiting through the real grace time.
 */
public final class WatchdogSweeps {

    private WatchdogSweeps() {}

    /** One watchdog pass, as if every grace time for a stop already asked for had run out. */
    public static void pastEveryGrace(ScriptRuntime runtime) {
        runtime.sweep(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(LivenessWatchdog.ABANDON_GRACE_MS));
    }
}
