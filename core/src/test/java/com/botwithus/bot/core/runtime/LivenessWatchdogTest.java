package com.botwithus.bot.core.runtime;

import com.botwithus.bot.api.runtime.Liveness;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What one sweep decides about a runner whose run changes under it. */
@Timeout(60)
class LivenessWatchdogTest {

    /**
     * Its first run ended and its second began and was stopped, all while the watchdog was
     * between reading the first run's stop clock and its verdict.
     */
    private static final class RestartedMeanwhile implements LivenessWatchdog.Subject {
        private final RunnerLiveness liveness = new RunnerLiveness();
        private final long firstStopped;
        private boolean isRestarted;

        private RestartedMeanwhile() {
            liveness.requestStop();
            firstStopped = System.nanoTime();
        }

        /** The one call the watchdog makes between the two. */
        @Override public boolean isThreadAlive() {
            if (!isRestarted) {
                isRestarted = true;
                assertTrue(liveness.resetForRestart());
                while (System.nanoTime() == firstStopped) {
                    Thread.onSpinWait();
                }
                liveness.requestStop();
            }
            return true;
        }

        @Override public String getScriptName() {
            return "Restarted";
        }

        @Override public RunnerLiveness livenessState() {
            return liveness;
        }

        @Override public void revokeAccess() { }

        @Override public void pinClassLoader() { }

        @Override public void onLivenessChanged(Liveness to) { }
    }

    @ParameterizedTest
    @ValueSource(longs = {LivenessWatchdog.REVOKE_GRACE_MS, LivenessWatchdog.ABANDON_GRACE_MS})
    @DisplayName("a verdict on a run's stop does not hit the next run, even if that was just stopped too")
    void lateVerdict_missesANextRunThatWasStoppedToo(long graceMs) {
        RestartedMeanwhile subject = new RestartedMeanwhile();
        long now = subject.firstStopped + TimeUnit.MILLISECONDS.toNanos(graceMs);
        try (LivenessWatchdog watchdog = new LivenessWatchdog(() -> "watchdog-test", () -> List.of(subject),
                () -> graceMs)) {

            watchdog.sweep(now);
            assertTrue(subject.isRestarted);
            assertEquals(Liveness.LIVE, subject.liveness.get());

            // The second run gets its own full grace, counted from its own stop.
            watchdog.sweep(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(graceMs));
            assertTrue(subject.liveness.get().isTerminal());
        }
    }
}
