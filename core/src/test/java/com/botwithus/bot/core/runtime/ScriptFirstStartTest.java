package com.botwithus.bot.core.runtime;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.ScriptContext;
import com.botwithus.bot.api.ScriptManifest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** {@link ScriptRunner#requestFirstStart} and the stop-all it must not undo. */
class ScriptFirstStartTest {

    private static final int LOOP_MS = 20;
    private static final Optional<StartOutcome> STARTED = Optional.of(new StartOutcome.Started());

    private final ScriptRuntime runtime = new ScriptRuntime(mock(ScriptContext.class));
    private final ScriptRunner runner = runtime.registerScript(new Idle());

    @ScriptManifest(name = "Idle")
    private static final class Idle implements BotScript {
        @Override public void onStart(ScriptContext context) { }

        @Override public int onLoop() {
            return LOOP_MS;
        }

        @Override public void onStop() { }
    }

    @BeforeAll
    static void loadRunner() {
        ScriptWaits.loadScriptRunner();
    }

    @AfterEach
    void stopScripts() {
        runner.stop();
        runtime.stopAll();
    }

    @Test
    void aRunnerThatHasRun_isNotStartedAgain() {
        assertEquals(STARTED, runner.requestFirstStart());
        assertEquals(Optional.empty(), runner.requestFirstStart());
        runner.stop();
        assertTrue(runner.awaitStop(ScriptWaits.LIMIT_MS));

        assertEquals(Optional.empty(), runner.requestFirstStart());
        assertFalse(runner.isRunning());
    }

    /** The second request comes while the first is still on its way to starting the thread. */
    @Test
    void twoRequestsAtOnce_startItOnce() {
        List<Optional<StartOutcome>> second = new ArrayList<>();
        runner.setStartHook(() -> second.add(runner.requestFirstStart()));

        assertEquals(STARTED, runner.requestFirstStart());

        assertEquals(List.of(Optional.empty()), second);
    }

    /** Whoever found the runner before a stop-all unloaded it holds a runner that no longer starts. */
    @Test
    void anUnloadedRunner_isNotStarted() {
        runtime.stopAll();

        assertEquals(Optional.empty(), runner.requestFirstStart());

        assertFalse(runner.isRunning());
    }

    @Test
    void aStartRefusedWhileThePipeIsDown_canBeMadeLater() {
        AtomicBoolean isOpen = new AtomicBoolean();
        runtime.setPipeLink(() -> new PipeLink(isOpen.get(), 0));

        assertInstanceOf(StartOutcome.ClientDown.class, runner.requestFirstStart().orElseThrow());
        isOpen.set(true);

        assertEquals(STARTED, runner.requestFirstStart());
    }

    /** Told first, so a start that did not hear of the stop-all is one that it ends. */
    @Test
    void aStopAll_isToldBeforeItStopsAnything_andEndsAStartMadeUntilThen() {
        List<Boolean> wasUnloaded = new ArrayList<>();
        runtime.setOnStopAll(() -> {
            wasUnloaded.add(runner.isDisposed());
            assertEquals(STARTED, runner.requestFirstStart());
        });

        runtime.stopAll();

        assertEquals(List.of(false), wasUnloaded);
        assertFalse(runner.isRunning());
        runtime.setOnStopAll(() -> { });
    }

    @Test
    void aStopAllThatIsOnlyNoted_isTold_andStopsNothing() {
        List<String> told = new ArrayList<>();
        runtime.setOnStopAll(() -> told.add("stop-all"));
        runner.start();

        runtime.noteStopAll();

        assertEquals(List.of("stop-all"), told);
        assertTrue(runner.isRunning());
        assertEquals(List.of(runner), runtime.getRunners());
    }

    @Test
    void aCallbackThatThrows_doesNotKeepAStopAllFromStopping() {
        runtime.setOnStopAll(() -> {
            throw new IllegalStateException("callback failed");
        });
        runner.start();

        runtime.stopAll();

        assertFalse(runner.isRunning());
        assertTrue(runner.isDisposed());
        runtime.setOnStopAll(() -> { });
    }
}
