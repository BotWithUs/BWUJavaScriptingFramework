package com.botwithus.bot.core.runtime;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.GameAPI;
import com.botwithus.bot.api.ScriptContext;
import com.botwithus.bot.api.ScriptManifest;
import com.botwithus.bot.api.event.TickEvent;
import com.botwithus.bot.api.runtime.Liveness;
import com.botwithus.bot.core.impl.EventBusImpl;
import com.botwithus.bot.core.impl.MessageBusImpl;
import com.botwithus.bot.core.impl.ScriptContextImpl;
import com.botwithus.bot.core.impl.ScriptManagerImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * A start that comes while the previous run of the same script is still finishing: the new
 * run begins once the old one has ended, never beside it. Every test goes through a real
 * runtime, runner and context; no test waits for a time in which something should happen.
 */
@Timeout(value = 5, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ScriptRestartOverlapTest {

    private static final String NAME = "Held";
    private static final String CONNECTION = "restart-overlap";
    private static final int RACES = 200;

    /** Inherited by any thread the script's thread makes, as the host's own tags are. */
    private static final InheritableThreadLocal<String> SCRIPT_TAG = new InheritableThreadLocal<>();

    @ScriptManifest(name = NAME, version = "1.0", author = "test", description = "stays in its loop")
    private static final class Held implements BotScript {
        private final HeldRuns runs;
        private final List<String> inherited = new CopyOnWriteArrayList<>();
        private volatile Consumer<ScriptContext> onStop = context -> { };
        private volatile Runnable inLoop = () -> { };
        private volatile ScriptContext context;

        private Held(boolean keepsInterrupt) {
            runs = new HeldRuns(keepsInterrupt);
        }

        @Override public void onStart(ScriptContext ctx) {
            context = ctx;
            ctx.getEventBus().subscribe(TickEvent.class, tick -> { });
            inherited.add(String.valueOf(SCRIPT_TAG.get()));
            SCRIPT_TAG.set("made by an earlier run");
            runs.begin();
        }

        @Override public int onLoop() {
            inLoop.run();
            return runs.loop();
        }

        @Override public void onStop() {
            onStop.accept(context);
        }
    }

    private final EventBusImpl events = new EventBusImpl();
    private final ScriptGate gate = new ScriptGate();
    private final List<String> ui = new CopyOnWriteArrayList<>();
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    // rule-exception: {rule:no-casts} - attaching an appender needs logback's own Logger,
    // which the SLF4J facade cannot express; same exception as ScriptStartLogTest.
    private final Logger turnsLog = (Logger) LoggerFactory.getLogger(RunTurns.class);
    private final ScriptRuntime runtime = new ScriptRuntime(
            new ScriptContextImpl(mock(GameAPI.class), events, new MessageBusImpl()));
    private Held script;
    private ScriptRunner runner;

    @BeforeAll
    static void loadRunnerClasses() {
        ScriptWaits.loadScriptRunner();
    }

    @BeforeEach
    void setUp() {
        // The thread that waits to start the next run may append while a test reads it.
        logs.list = new CopyOnWriteArrayList<>();
        logs.start();
        turnsLog.setLevel(Level.INFO);
        turnsLog.addAppender(logs);
        AtomicLong runIds = new AtomicLong();
        runtime.setGameUiLifecycle(new ScriptUiLifecycle(runIds::incrementAndGet,
                (owner, run) -> ui.add("open " + run), (owner, run) -> ui.add("release " + run)));
        runtime.setScriptGate(gate);
        runtime.setConnectionName(CONNECTION);
        register(new Held(true));
    }

    private void register(Held held) {
        if (runner != null) {
            runtime.removeScript(NAME);
        }
        script = held;
        runner = runtime.registerScript(held);
        // Tests sweep by hand; the real watchdog could cut a run off on a busy PC.
        runner.setWatchdogArmer(null);
    }

    @AfterEach
    void endEveryRun() {
        runner.stop();
        script.runs.letAllGo();
        turnsLog.detachAppender(logs);
        turnsLog.setLevel(null);
    }

    /** Starts the script, asks it to stop and starts it again while it is still in its loop. */
    private HeldRuns.Run restartWhileFinishing() throws InterruptedException {
        assertTrue(runner.tryStart());
        HeldRuns.Run first = script.runs.awaitLooping(0);
        runner.stop();
        assertFalse(runner.tryStart(), "the start has to wait, so this call started nothing");
        return first;
    }

    private List<String> logged(Level level) {
        return logs.list.stream().filter(event -> event.getLevel() == level)
                .map(ILoggingEvent::getFormattedMessage).toList();
    }

    private static long after(long nanos, long millis) {
        return nanos + TimeUnit.MILLISECONDS.toNanos(millis);
    }

    // ── The new run begins after the old one ──────────────────────────────────

    @ParameterizedTest(name = "script keeps its interrupt: {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("a start during the previous run's last loop makes one new run, after it")
    void startWhileFinishing_beginsOnceThePreviousRunEnded(boolean keepsInterrupt) throws Exception {
        register(new Held(keepsInterrupt));
        HeldRuns.Run first = restartWhileFinishing();
        assertAll("while waiting",
                () -> assertTrue(runner.isStartWaiting()),
                () -> assertFalse(runner.isRunning()),
                () -> assertTrue(runner.isStopRequested(), "the first run's stop clock keeps running"),
                () -> assertFalse(runner.awaitStop(1), "the run to wait for is still the first"),
                () -> assertEquals(1, script.runs.count()));

        first.end();
        HeldRuns.Run second = script.runs.awaitLooping(1);

        assertAll("the second run",
                () -> assertFalse(script.runs.hasOverlapped()),
                () -> assertTrue(second.thread().isAlive()),
                () -> assertTrue(runner.isRunning()),
                () -> assertFalse(runner.isStartWaiting()),
                () -> assertFalse(runner.isStopRequested()),
                () -> assertEquals(Map.of("TickEvent", 1), events.getSubscriptionInfo()),
                () -> assertEquals(List.of("open 1", "release 1", "open 2"), ui));
        runner.stop();
        second.end();
        assertEquals(List.of("open 1", "release 1", "open 2", "release 2"), ui);
    }

    @Test
    @DisplayName("several starts during the wait make one new run")
    void severalStarts_makeOneRun() throws Exception {
        HeldRuns.Run first = restartWhileFinishing();
        assertFalse(runner.tryStart());
        assertFalse(runner.tryStart());

        first.end();
        HeldRuns.Run second = script.runs.awaitLooping(1);
        // The waiting thread logs the start after it has launched the run, so the run
        // looping does not yet mean the line is there.
        ScriptWaits.until(() -> logged(Level.INFO).size() > 1, "the start was never logged");

        assertFalse(runner.isStartWaiting());
        runner.stop();
        second.end();
        assertAll(
                () -> assertFalse(runner.isStartWaiting()),
                () -> assertEquals(2, script.runs.count()),
                () -> assertEquals(List.of("Held starts again once its previous run has ended",
                        "Started Held: its previous run has ended"), logged(Level.INFO)));
    }

    @Test
    @DisplayName("what the host is told and shows about a start belongs to the actual start")
    void bookkeeping_happensAtTheActualStart() throws Exception {
        List<String> started = new CopyOnWriteArrayList<>();
        runtime.setOnScriptStarted(started::add);
        assertTrue(runner.tryStart());
        HeldRuns.Run first = script.runs.awaitLooping(0);
        Instant firstStart = runner.lastStartedAt();
        runner.stop();
        runner.start();

        assertEquals(List.of(NAME), started);
        assertEquals(firstStart, runner.lastStartedAt());

        first.end();
        script.runs.awaitLooping(1);
        assertEquals(List.of(NAME, NAME), started);
        assertTrue(runner.lastStartedAt().isAfter(firstStart));
    }

    @Test
    @DisplayName("starts that arrive just as the previous run ends are neither lost nor doubled")
    void startsRacingTheEnd_makeExactlyOneRun() throws Exception {
        assertTrue(runner.tryStart());
        for (int race = 0; race < RACES; race++) {
            HeldRuns.Run ending = script.runs.awaitLooping(race);
            runner.stop();
            CyclicBarrier together = new CyclicBarrier(3);
            List<Thread> starters = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                starters.add(Thread.ofPlatform().daemon().start(() -> {
                    await(together);
                    runner.start();
                }));
            }
            await(together);
            ending.letGo();
            for (Thread starter : starters) {
                starter.join();
            }
            script.runs.awaitLooping(race + 1);
            assertEquals(race + 2, script.runs.count(), "two starts made two runs");
        }
        assertFalse(script.runs.hasOverlapped());
    }

    @ParameterizedTest(name = "the stopped run had waited: {0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("a stop just before a run's thread starts ends that run at once, and a start right then waits")
    void stopBeforeTheThreadStarts_endsTheRun_andTheNextStartWaits(boolean hasWaited) throws Exception {
        HeldRuns.Run earlier = hasWaited ? restartWhileFinishing() : null;
        int stopped = script.runs.count();
        AtomicInteger loops = new AtomicInteger();
        script.inLoop = loops::incrementAndGet;
        List<String> told = new CopyOnWriteArrayList<>();
        // The host is told of a stop only once the script neither runs nor waits: what it
        // saved about the start just before is then taken back, never the other way round.
        runtime.setOnStopAsked(name -> told.add("stopped " + !(runner.isStartWaiting() || runner.isRunning())));
        runtime.setOnScriptStarted(name -> {
            told.add("started");
            if (told.size() == 1) {
                runtime.stopScript(NAME);
                runner.start();
                told.add("waits " + runner.isStartWaiting());
            }
        });

        if (earlier != null) {
            earlier.end();
        } else {
            assertTrue(runner.tryStart());
        }
        script.runs.awaitLooping(stopped + 1);

        assertAll(
                () -> assertEquals(1, loops.get(), "the stopped run must not reach its loop"),
                () -> assertFalse(script.runs.hasOverlapped()),
                () -> assertTrue(runner.isRunning()),
                () -> assertEquals(List.of("started", "stopped true", "waits true", "started"), told));
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(ScriptWaits.LIMIT_MS, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("a run that fails before its script code is over, and the script can be started again")
    void runThatFailsBeforeItsScript_canBeStartedAgain() throws Exception {
        runner.setRunLogging(() -> {
            throw new IllegalStateException("no run log");
        });
        assertTrue(runner.tryStart());
        assertTrue(runner.awaitStop(ScriptWaits.LIMIT_MS));

        assertFalse(runner.isRunning(), "its thread is dead");
        runner.setRunLogging(null);
        assertTrue(runner.tryStart());
        script.runs.awaitLooping(0);
        assertTrue(runner.isRunning());
    }

    // ── A script that restarts itself ─────────────────────────────────────────

    @Test
    @DisplayName("a script that restarts itself gets a new run, which inherits nothing from the old one")
    void selfRestart_beginsAfterThisRun_andInheritsNothing() throws Exception {
        ScriptManagerImpl manager = new ScriptManagerImpl(runtime);
        List<String> tags = new CopyOnWriteArrayList<>();
        script.inLoop = () -> {
            tags.add(gate.current() + "/" + ConnectionContext.get());
            if (script.runs.count() == 1) {
                manager.restart(NAME);
            }
        };
        assertTrue(runner.tryStart());

        script.runs.awaitLooping(0).end();
        script.runs.awaitLooping(1);

        assertAll(
                () -> assertFalse(script.runs.hasOverlapped()),
                () -> assertTrue(runner.isRunning()),
                () -> assertEquals("null", script.inherited.get(1)),
                () -> assertEquals(NAME + "/" + CONNECTION, tags.getLast()));
        manager.shutdown();
    }

    @Test
    @DisplayName("a stopSelf from the old run's onStop leaves the waiting start alone")
    void stopSelfOfTheOldRun_doesNotCancel() throws Exception {
        List<Boolean> waitingAfterwards = new CopyOnWriteArrayList<>();
        script.onStop = context -> {
            context.stopSelf();
            waitingAfterwards.add(runner.isStartWaiting());
        };

        restartWhileFinishing().end();
        script.runs.awaitLooping(1);

        assertEquals(List.of(true), waitingAfterwards);
    }

    // ── Taking a waiting start back ───────────────────────────────────────────

    private enum StopPath { RUNNER_STOP, DISPOSE, RUNTIME_STOP, RUNTIME_REMOVE, STOP_ALL }

    private void stopBy(StopPath path) {
        switch (path) {
            case RUNNER_STOP -> runner.stop();
            case DISPOSE -> runner.dispose();
            case RUNTIME_STOP -> assertTrue(runtime.stopScript(NAME), "it was about to run");
            case RUNTIME_REMOVE -> assertFalse(runtime.removeScript(NAME), "its thread is still alive");
            case STOP_ALL -> runtime.stopAll();
        }
    }

    @ParameterizedTest
    @EnumSource(StopPath.class)
    @DisplayName("a stop during the wait takes the waiting start back")
    void stopDuringTheWait_cancelsTheStart(StopPath path) throws Exception {
        List<String> stopAsked = new CopyOnWriteArrayList<>();
        runtime.setOnStopAsked(stopAsked::add);
        HeldRuns.Run first = restartWhileFinishing();

        stopBy(path);

        assertFalse(runner.isStartWaiting());
        assertEquals(path == StopPath.RUNTIME_STOP ? List.of(NAME) : List.of(), stopAsked);
        first.end();
        // A later start makes the next run at once, and only that one.
        assertTrue(runner.tryStart());
        HeldRuns.Run second = script.runs.awaitLooping(1);
        runner.stop();
        second.end();
        assertEquals(2, script.runs.count());
    }

    @Test
    @DisplayName("a schedule's stop timer takes back a start that is still waiting")
    void scheduledStop_takesBackAWaitingStart() throws Exception {
        ScriptManagerImpl manager = new ScriptManagerImpl(runtime);
        assertTrue(runner.tryStart());
        script.runs.awaitLooping(0);
        runner.stop();
        manager.getScheduler().runEvery(NAME, Duration.ofSeconds(1), Duration.ofMillis(500));

        ScriptWaits.until(runner::isStartWaiting, "the schedule never started the script");
        // The first run is still held, so only the timer can end the wait.
        ScriptWaits.until(() -> !runner.isStartWaiting(), "the stop timer left the start waiting");
        assertEquals(1, script.runs.count());
        manager.shutdown();
    }

    // ── A previous run that ignores the stop ──────────────────────────────────

    @Test
    @DisplayName("a restart does not save a run that ignores Stop: it is cut off, and the start dropped")
    void previousRunIgnoresStop_isCutOff_andTheStartIsDropped() throws Exception {
        assertTrue(runner.tryStart());
        HeldRuns.Run first = script.runs.awaitLooping(0);
        runner.stop();
        long stopped = System.nanoTime();
        runner.start();

        runtime.sweep(after(stopped, LivenessWatchdog.STOP_STALL_MS));
        assertEquals(Liveness.STALLED, runner.liveness());
        assertTrue(runner.isStartWaiting());

        runtime.sweep(after(stopped, LivenessWatchdog.REVOKE_GRACE_MS));
        assertAll(
                () -> assertEquals(Liveness.REVOKED, runner.liveness()),
                () -> assertTrue(gate.isRevoked(NAME)),
                () -> assertFalse(runner.isStartWaiting()),
                () -> assertEquals(List.of("Not starting Held again: its previous run did not stop and is REVOKED"),
                        logged(Level.WARN)));

        runtime.sweep(after(stopped, LivenessWatchdog.ABANDON_GRACE_MS));
        assertEquals(Liveness.ABANDONED, runner.liveness());

        first.end();
        assertFalse(runner.tryStart(), "a runner that was cut off never starts again");
        assertEquals(1, script.runs.count());
    }

    @Test
    @DisplayName("a run cut off at the moment it ends does not let the waiting start through")
    void cutOffAsItEnds_dropsTheStart() throws Exception {
        HeldRuns.Run first = restartWhileFinishing();
        // The verdict alone, before the watchdog has told the runner.
        assertTrue(runner.livenessState().revokeStopped(
                after(System.nanoTime(), LivenessWatchdog.REVOKE_GRACE_MS), LivenessWatchdog.REVOKE_GRACE_MS));

        first.end();
        // take() clears the wait before it logs the refusal, so that alone is too early.
        ScriptWaits.until(() -> !logged(Level.WARN).isEmpty(), "the refusal was never logged");

        assertAll(
                () -> assertFalse(runner.isRunning()),
                () -> assertFalse(runner.isStartWaiting()),
                () -> assertNull(runner.currentRun().orElse(null)),
                () -> assertEquals(List.of("Refusing to start Held: its previous run did not stop and is REVOKED"),
                        logged(Level.WARN)));
    }

    @Test
    @DisplayName("a verdict on the old run that comes after the new one began does not hit the new one")
    void lateVerdict_missesTheNewRun() {
        RunnerLiveness liveness = new RunnerLiveness();
        liveness.requestStop();
        assertTrue(liveness.resetForRestart());

        long late = after(System.nanoTime(), LivenessWatchdog.ABANDON_GRACE_MS);
        assertFalse(liveness.revokeStopped(late, LivenessWatchdog.REVOKE_GRACE_MS));
        assertFalse(liveness.abandonStopped(late, LivenessWatchdog.ABANDON_GRACE_MS));
        assertEquals(Liveness.LIVE, liveness.get());

        liveness.requestStop();
        assertTrue(liveness.revokeStopped(after(System.nanoTime(), LivenessWatchdog.REVOKE_GRACE_MS),
                LivenessWatchdog.REVOKE_GRACE_MS));
        assertFalse(liveness.resetForRestart(), "a cut-off runner is not reset");
        assertEquals(Liveness.REVOKED, liveness.get());
    }
}
