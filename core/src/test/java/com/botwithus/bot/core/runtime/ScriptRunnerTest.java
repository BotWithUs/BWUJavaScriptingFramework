package com.botwithus.bot.core.runtime;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.ScriptContext;
import com.botwithus.bot.api.config.ConfigField;
import com.botwithus.bot.api.config.ScriptConfig;
import com.botwithus.bot.api.runtime.Phase;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ScriptRunnerTest {

    private static final long CRASH_TIMEOUT_MS = 120_000;

    private static BotScript simpleScript(int loopResult) {
        return new BotScript() {
            @Override public void onStart(ScriptContext ctx) {}
            @Override public int onLoop() { return loopResult; }
            @Override public void onStop() {}
            @Override public List<ConfigField> getConfigFields() { return List.of(); }
            @Override public void onConfigUpdate(ScriptConfig config) {}
        };
    }

    /**
     * Script threads run below normal priority, so on a PC whose cores are all busy
     * they get a turn only every few seconds. A run that takes longer is stuck, or the PC
     * is busier than any this was measured on.
     */
    private static final long SCRIPT_WAIT_MS = 120_000;

    /**
     * Loads the runner's classes at normal priority, which can take minutes on a starved
     * script thread. Called directly, {@code run()} never enters {@code onLoop}, so the
     * crash comes from {@code onStart}. Proves nothing by itself: every test starts its
     * own script thread.
     */
    @BeforeAll
    static void loadRunnerClasses() {
        new ScriptRunner(simpleScript(-1), mock(ScriptContext.class)).run();
        new ScriptRunner(new BotScript() {
            @Override public void onStart(ScriptContext ctx) { throw new IllegalStateException("warm-up"); }
            @Override public int onLoop() { return -1; }
            @Override public void onStop() {}
        }, mock(ScriptContext.class)).run();
    }

    @Test
    void startAndStop() throws Exception {
        CountDownLatch inLoop = new CountDownLatch(1);
        BotScript script = new BotScript() {
            @Override public void onStart(ScriptContext ctx) {}
            @Override public int onLoop() {
                inLoop.countDown();
                return 100;
            }
            @Override public void onStop() {}
        };
        ScriptContext ctx = mock(ScriptContext.class);
        ScriptRunner runner = new ScriptRunner(script, ctx);

        runner.start();
        assertTrue(runner.isRunning());

        assertTrue(inLoop.await(SCRIPT_WAIT_MS, TimeUnit.MILLISECONDS), "the script never looped");
        runner.stop();
        assertTrue(runner.awaitStop(SCRIPT_WAIT_MS), "stop ends the run");
        assertFalse(runner.isRunning());
    }

    @Test
    void lastStartedAt_isNullBeforeStartAndMovesOnRestart() throws Exception {
        ScriptRunner runner = new ScriptRunner(simpleScript(-1), mock(ScriptContext.class));
        assertNull(runner.lastStartedAt(), "never started");

        Instant before = Instant.now();
        runner.start();
        Instant first = runner.lastStartedAt();
        assertNotNull(first);
        assertFalse(first.isBefore(before), "stamped at start, not earlier");

        assertTrue(runner.awaitStop(SCRIPT_WAIT_MS), "onLoop returned -1, so the run ends");
        while (!Instant.now().isAfter(first)) {
            Thread.onSpinWait();
        }
        runner.start();
        assertTrue(runner.lastStartedAt().isAfter(first), "a restart restamps");
        runner.stop();
    }

    @Test
    void lastStartedAt_precedesTheCrashOfThatRun() throws Exception {
        BotScript script = new BotScript() {
            @Override public void onStart(ScriptContext ctx) {}
            @Override public int onLoop() { throw new IllegalStateException("boom"); }
            @Override public void onStop() {}
        };
        ScriptRunner runner = new ScriptRunner(script, mock(ScriptContext.class));
        runner.start();
        assertTrue(runner.awaitStop(SCRIPT_WAIT_MS));

        Instant crashed = runner.health().lastCrash().orElseThrow().when();
        assertFalse(crashed.isBefore(runner.lastStartedAt()), "this run's crash is not older than its start");
    }

    @Test
    void stopViaMinusOne() throws Exception {
        BotScript script = simpleScript(-1);
        ScriptContext ctx = mock(ScriptContext.class);
        ScriptRunner runner = new ScriptRunner(script, ctx);

        runner.start();
        assertTrue(runner.awaitStop(SCRIPT_WAIT_MS), "onLoop returned -1, so the run ends");
        assertFalse(runner.isRunning());
    }

    @Test
    void errorHandlerCalled() throws Exception {
        BotScript script = new BotScript() {
            @Override public void onStart(ScriptContext ctx) {}
            @Override public int onLoop() { throw new RuntimeException("test error"); }
            @Override public void onStop() {}
            @Override public List<ConfigField> getConfigFields() { return List.of(); }
            @Override public void onConfigUpdate(ScriptConfig config) {}
        };

        ScriptContext ctx = mock(ScriptContext.class);
        ScriptRunner runner = new ScriptRunner(script, ctx);

        AtomicReference<Phase> errorPhase = new AtomicReference<>();
        runner.setErrorHandler(crash -> errorPhase.set(crash.phase()));

        runner.start();
        assertTrue(runner.awaitStop(CRASH_TIMEOUT_MS), "a throwing onLoop ends the run");
        assertEquals(Phase.ON_LOOP, errorPhase.get());
        assertTrue(runner.health().lastCrash().isPresent());
        assertEquals(Phase.ON_LOOP, runner.health().lastCrash().get().phase());
        assertEquals(1L, runner.health().totalCrashes());
    }

    @Test
    void profilerRecordsLoops() throws Exception {
        AtomicBoolean firstLoop = new AtomicBoolean(true);
        BotScript script = new BotScript() {
            @Override public void onStart(ScriptContext ctx) {}
            @Override public int onLoop() {
                if (firstLoop.compareAndSet(true, false)) {
                    return 10;
                }
                return -1; // stop after 2nd loop
            }
            @Override public void onStop() {}
            @Override public List<ConfigField> getConfigFields() { return List.of(); }
            @Override public void onConfigUpdate(ScriptConfig config) {}
        };

        ScriptContext ctx = mock(ScriptContext.class);
        ScriptRunner runner = new ScriptRunner(script, ctx);
        runner.start();
        assertTrue(runner.awaitStop(SCRIPT_WAIT_MS), "the second loop returned -1, so the run ends");

        assertTrue(runner.getProfiler().getLoopCount() >= 1);
    }
}
