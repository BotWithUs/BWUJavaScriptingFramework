package com.botwithus.bot.core.runtime;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.ScriptContext;
import com.botwithus.bot.api.runtime.ScriptPause;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * Pause and resume on a real runner thread. Failure meaning: loops counted while paused (the
 * runner ignores the switch), no loops after resume (the wake is lost), a stop that does not
 * end a paused runner, or a Timing wait on the script thread that does not see the switch.
 */
class ScriptRunnerPauseTest {

    private static final int LOOP_DELAY_MS = 10;
    private static final long SETTLE_MS = 200;

    private ScriptRunner runner;

    @BeforeAll
    static void loadRunner() {
        ScriptWaits.loadScriptRunner();
    }

    @AfterEach
    void tearDown() {
        if (runner != null) {
            runner.stop();
            runner.awaitStop(ScriptWaits.LIMIT_MS);
        }
    }

    @Test
    void paused_runnerCallsNoLoop_untilResumed() throws Exception {
        AtomicInteger loops = new AtomicInteger();
        AtomicReference<Thread> scriptThread = new AtomicReference<>();
        runner = new ScriptRunner(script(() -> {
            scriptThread.set(Thread.currentThread());
            loops.incrementAndGet();
        }), mock(ScriptContext.class));
        runner.start();
        ScriptWaits.until(() -> loops.get() > 2, "the script never looped");

        runner.pause();
        awaitHeld(scriptThread.get());
        int atPause = loops.get();
        Thread.sleep(SETTLE_MS);

        assertTrue(runner.isPaused());
        assertEquals(atPause, loops.get(), "no loop runs while paused");

        runner.resume();
        ScriptWaits.until(() -> loops.get() > atPause + 2, "no loop runs after the resume");
        assertFalse(runner.isPaused());
    }

    @Test
    void stop_endsAPausedRunner() throws Exception {
        AtomicReference<Thread> scriptThread = new AtomicReference<>();
        runner = new ScriptRunner(script(() -> scriptThread.set(Thread.currentThread())), mock(ScriptContext.class));
        runner.start();
        ScriptWaits.until(() -> scriptThread.get() != null, "the script never looped");
        runner.pause();
        awaitHeld(scriptThread.get());

        runner.stop();

        assertTrue(runner.awaitStop(ScriptWaits.LIMIT_MS), "a stop wakes the paused loop");
    }

    @Test
    void scriptThread_seesTheRunnersSwitch_throughScriptPauseCurrent() throws Exception {
        AtomicReference<ScriptPause> seen = new AtomicReference<>();
        AtomicBoolean recorded = new AtomicBoolean();
        runner = new ScriptRunner(script(() -> {
            seen.set(ScriptPause.current().orElse(null));
            recorded.set(true);
        }), mock(ScriptContext.class));
        runner.start();

        ScriptWaits.until(recorded::get, "the script never looped");
        assertSame(runner.livenessState().pauseGate(), seen.get());
    }

    @Test
    void restart_clearsAPause() {
        runner = new ScriptRunner(script(() -> { }), mock(ScriptContext.class));
        runner.pause();

        runner.start();

        assertFalse(runner.isPaused());
    }

    /**
     * Waits until the paused runner holds its thread. That wait has no time limit, unlike the
     * sleep between loops, so a runner that ignores the pause never gets here.
     */
    private static void awaitHeld(Thread scriptThread) throws InterruptedException {
        ScriptWaits.until(() -> scriptThread.getState() == Thread.State.WAITING, "the pause never held the loop");
    }

    private static BotScript script(Runnable eachLoop) {
        return new BotScript() {
            @Override
            public void onStart(ScriptContext ctx) {
            }

            @Override
            public int onLoop() {
                eachLoop.run();
                return LOOP_DELAY_MS;
            }

            @Override
            public void onStop() {
            }
        };
    }
}
