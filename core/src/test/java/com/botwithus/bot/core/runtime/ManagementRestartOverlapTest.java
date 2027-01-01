package com.botwithus.bot.core.runtime;

import com.botwithus.bot.api.ScriptManifest;
import com.botwithus.bot.api.runtime.Liveness;
import com.botwithus.bot.api.script.ManagementContext;
import com.botwithus.bot.api.script.ManagementScript;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** As {@link ScriptRestartOverlapTest}, for management scripts: they share {@link RunTurns}. */
@Timeout(value = 5, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ManagementRestartOverlapTest {

    private static final String NAME = "Held manager";

    @ScriptManifest(name = NAME, version = "1.0", author = "test", description = "stays in its loop")
    private static final class Held implements ManagementScript {
        private final HeldRuns runs = new HeldRuns(true);
        private volatile boolean isDone;

        @Override public void onStart(ManagementContext context) {
            runs.begin();
        }

        @Override public int onLoop() {
            int delay = runs.loop();
            return isDone ? -1 : delay;
        }

        @Override public void onStop() {}
    }

    private final Held script = new Held();
    private final ManagementScriptRuntime runtime = new ManagementScriptRuntime(mock(ManagementContext.class));
    private final ManagementScriptRunner runner = runtime.registerScript(script);

    @BeforeAll
    static void loadRunnerClasses() {
        ScriptWaits.loadManagementRunner();
    }

    /** Tests sweep by hand; the real watchdog could cut a run off on a busy PC. */
    @BeforeEach
    void leaveTheWatchdogOff() {
        runner.setWatchdogArmer(null);
    }

    @AfterEach
    void endEveryRun() {
        runner.stop();
        script.runs.letAllGo();
    }

    private HeldRuns.Run restartWhileFinishing() throws InterruptedException {
        runner.start();
        HeldRuns.Run first = script.runs.awaitLooping(0);
        runner.stop();
        runner.start();
        assertTrue(runner.isStartWaiting());
        assertFalse(runner.isRunning());
        return first;
    }

    @Test
    @DisplayName("a start while the previous run finishes begins after it")
    void startWhileFinishing_beginsOnceThePreviousRunEnded() throws Exception {
        restartWhileFinishing().end();
        script.runs.awaitLooping(1);

        assertTrue(runner.isRunning());
        assertFalse(runner.isStopRequested());
        assertFalse(script.runs.hasOverlapped());
    }

    @Test
    @DisplayName("a previous run that ends itself leaves the waiting start alone")
    void previousRunEndsItself_theStartStillFollows() throws Exception {
        HeldRuns.Run first = restartWhileFinishing();
        script.isDone = true;

        first.end();

        script.runs.awaitLooping(1);
        assertTrue(runner.isRunning());
    }

    @Test
    @DisplayName("a run that fails before its script code is over, and the script can be started again")
    void runThatFailsBeforeItsScript_canBeStartedAgain() throws Exception {
        runner.setUiLifecycle(new ScriptUiLifecycle(() -> {
            throw new IllegalStateException("no run id");
        }, (owner, run) -> { }, (owner, run) -> { }));
        runner.start();
        assertTrue(runner.awaitStop(ScriptWaits.LIMIT_MS));

        assertFalse(runner.isRunning(), "its thread is dead");
        runner.setUiLifecycle(ScriptUiLifecycle.NONE);
        runner.start();
        script.runs.awaitLooping(0);
        assertTrue(runner.isRunning());
    }

    @Test
    @DisplayName("stopping every management script, as the host does when it closes, takes a waiting start back")
    void stopAllDuringTheWait_cancelsTheStart() throws Exception {
        HeldRuns.Run first = restartWhileFinishing();

        runtime.stopAll();

        assertFalse(runner.isStartWaiting());
        first.end();
        assertEquals(1, script.runs.count());
    }

    @Test
    @DisplayName("a stop during the wait takes the waiting start back")
    void stopDuringTheWait_cancelsTheStart() throws Exception {
        HeldRuns.Run first = restartWhileFinishing();

        assertTrue(runtime.stopScript(NAME), "it was about to run");

        assertFalse(runner.isStartWaiting());
        first.end();
        runner.start();
        script.runs.awaitLooping(1);
        assertEquals(2, script.runs.count());
    }

    @Test
    @DisplayName("a previous run that ignores Stop is written off, and the waiting start dropped")
    void previousRunIgnoresStop_dropsTheStart() throws Exception {
        HeldRuns.Run first = restartWhileFinishing();
        long stopped = System.nanoTime();

        runtime.sweep(stopped + TimeUnit.MILLISECONDS.toNanos(LivenessWatchdog.ABANDON_GRACE_MS));

        assertEquals(Liveness.ABANDONED, runner.liveness());
        assertFalse(runner.isStartWaiting());
        first.end();
        runner.start();
        assertFalse(runner.isRunning(), "a runner that was written off never starts again");
        assertEquals(1, script.runs.count());
    }

    @Test
    @DisplayName("a removed runner never starts again, whether its thread still lives or not")
    void removedRunner_doesNotStart() throws Exception {
        runner.start();
        HeldRuns.Run first = script.runs.awaitLooping(0);
        runtime.stopAll();

        assertEquals(new StartOutcome.Removed(true), runner.requestStart());
        assertFalse(runner.isStartWaiting());
        first.end();
        runner.start();

        assertFalse(runner.isRunning());
        assertEquals(1, script.runs.count());
    }
}
