package com.botwithus.bot.core.runtime;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.GameAPI;
import com.botwithus.bot.api.ScriptContext;
import com.botwithus.bot.api.ScriptManifest;
import com.botwithus.bot.core.impl.EventBusImpl;
import com.botwithus.bot.core.impl.MessageBusImpl;
import com.botwithus.bot.core.impl.ScriptContextImpl;
import com.botwithus.bot.core.impl.ScriptManagerImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * A runner that a stop-all, a reload or a removal took out of its runtime never runs again:
 * nothing would stop that run, and it would go on beside the copy that replaced it. Every
 * test goes through a real runtime, runner and context.
 */
@Timeout(value = 5, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class RemovedRunnerStartTest {

    private static final String NAME = "Held";

    @ScriptManifest(name = NAME, version = "1.0", author = "test", description = "stays in its loop")
    private static final class Held implements BotScript {
        private final HeldRuns runs = new HeldRuns(true);

        @Override public void onStart(ScriptContext ctx) {
            runs.begin();
        }

        @Override public int onLoop() {
            return runs.loop();
        }

        @Override public void onStop() { }
    }

    private final ScriptRuntime runtime = new ScriptRuntime(
            new ScriptContextImpl(mock(GameAPI.class), new EventBusImpl(), new MessageBusImpl()));
    private final List<Held> scripts = new ArrayList<>();
    private final List<ScriptRunner> runners = new ArrayList<>();

    @BeforeAll
    static void loadRunnerClasses() {
        ScriptWaits.loadScriptRunner();
    }

    @AfterEach
    void endEveryRun() {
        runners.forEach(ScriptRunner::stop);
        scripts.forEach(script -> script.runs.letAllGo());
    }

    /** Registers a new copy, as a reload does. */
    private ScriptRunner register() {
        Held script = new Held();
        ScriptRunner runner = runtime.registerScript(script);
        // The real watchdog could cut a held run off on a busy PC.
        runner.setWatchdogArmer(null);
        scripts.add(script);
        runners.add(runner);
        return runner;
    }

    /** Registers a copy whose first run is in its loop. */
    private ScriptRunner started() throws InterruptedException {
        ScriptRunner runner = register();
        assertTrue(runner.tryStart());
        scripts.getLast().runs.awaitLooping(0);
        return runner;
    }

    /** A runner that a stop-all gave up waiting for, with its old thread still alive. */
    private ScriptRunner quarantined() throws InterruptedException {
        ScriptRunner runner = started();
        runtime.stopAll();
        assertEquals(List.of(runner), runtime.getQuarantined());
        return runner;
    }

    private void endFirstRunOf(int copy) throws InterruptedException {
        scripts.get(copy).runs.awaitLooping(0).end();
    }

    private void assertOnlyTheNewCopyRuns(ScriptRunner old, ScriptRunner fresh) {
        assertAll(
                () -> assertFalse(old.isRunning(), "the old copy runs"),
                () -> assertFalse(old.isStartWaiting(), "the old copy is about to run"),
                () -> assertEquals(1, scripts.getFirst().runs.count(), "runs of the old copy"),
                () -> assertTrue(fresh.isRunning(), "the new copy does not run"));
    }

    @Test
    @DisplayName("a script that ended after its stop-all gave up on it does not start by name")
    void lateFinisher_doesNotStartByName() throws Exception {
        ScriptRunner old = quarantined();
        endFirstRunOf(0);

        runtime.findRunner(NAME).start();
        runtime.stopAll();
        ScriptRunner fresh = started();

        assertOnlyTheNewCopyRuns(old, fresh);
    }

    @Test
    @DisplayName("a restart that a reload overtakes does not start the copy the reload removed")
    void restartOvertakenByAReload_doesNotStartTheOldCopy() throws Exception {
        ScriptRunner old = started();
        ScriptManagerImpl manager = new ScriptManagerImpl(runtime);
        Thread restart = Thread.ofPlatform().daemon().start(() -> manager.restart(NAME));
        ScriptWaits.until(old::isStopRequested, "the restart never asked for a stop");
        Thread reload = Thread.ofPlatform().daemon().start(runtime::stopAll);
        ScriptWaits.until(old::isDisposed, "the reload never took the runner out");

        endFirstRunOf(0);
        restart.join();
        reload.join();
        ScriptRunner fresh = started();

        assertOnlyTheNewCopyRuns(old, fresh);
        manager.shutdown();
    }

    @Test
    @DisplayName("a removed runner does not start for whoever still holds it")
    void removedRunner_doesNotStart() throws Exception {
        ScriptRunner old = started();
        old.stop();
        endFirstRunOf(0);
        assertTrue(runtime.removeScript(NAME));

        old.start();
        ScriptRunner fresh = started();

        assertOnlyTheNewCopyRuns(old, fresh);
    }

    @Test
    @DisplayName("a start that waits when a stop-all comes is not made")
    void waitingStart_isDroppedByAStopAll() throws Exception {
        ScriptRunner old = started();
        old.stop();
        old.start();
        assertTrue(old.isStartWaiting());

        runtime.stopAll();
        endFirstRunOf(0);
        ScriptRunner fresh = started();

        assertOnlyTheNewCopyRuns(old, fresh);
    }

    @Test
    @DisplayName("a start is refused, not kept for later, while the removed copy's thread still lives")
    void quarantinedRunner_refusesWhileItsThreadLives() throws Exception {
        ScriptRunner old = quarantined();

        assertEquals(new StartOutcome.Removed(true), old.requestStart());

        assertFalse(old.isStartWaiting());
        assertTrue(old.isThreadAlive());
    }

    @Test
    @DisplayName("a removed copy on a closed client says it was removed, and does not count as cut off by it")
    void removedRunnerOnAClosedClient_saysItWasRemoved() throws Exception {
        ScriptRunner old = quarantined();
        runtime.setPipeLink(() -> new PipeLink(false, 0));

        assertEquals(new StartOutcome.Removed(true), old.requestStart());
        assertFalse(old.isCutOff());
    }

    @Test
    @DisplayName("with an old copy in quarantine, the new one starts, stops and starts again")
    void newCopy_stopsAndStarts_besideAQuarantinedOne() throws Exception {
        ScriptRunner old = quarantined();
        ScriptRunner fresh = started();

        assertTrue(runtime.stopScript(NAME));
        assertEquals(new StartOutcome.Waiting(), runtime.findRunner(NAME).requestStart());
        endFirstRunOf(1);
        scripts.getLast().runs.awaitLooping(1);

        assertOnlyTheNewCopyRuns(old, fresh);
    }

    @Test
    @DisplayName("the script manager says that a removed copy was not started")
    void scriptManager_doesNotClaimAStart() throws Exception {
        quarantined();
        ScriptManagerImpl manager = new ScriptManagerImpl(runtime);

        assertAll(
                () -> assertFalse(manager.start(NAME)),
                () -> assertFalse(manager.start(NAME, Map.of())));
        manager.shutdown();
    }

    @Test
    @DisplayName("a new copy is wanted only once the removed copy's run has ended")
    void removedRunner_needsANewCopy_onlyOnceItsRunEnded() throws Exception {
        ScriptRunner old = quarantined();
        assertFalse(old.needsNewCopy());

        endFirstRunOf(0);

        assertTrue(old.needsNewCopy());
    }
}
