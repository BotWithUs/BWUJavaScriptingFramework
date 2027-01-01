package com.botwithus.bot.core.runtime;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.ScriptContext;
import com.botwithus.bot.api.ScriptManifest;
import com.botwithus.bot.api.runtime.Liveness;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * A script registered and started while {@link ScriptRuntime#stopAll} waits for the scripts
 * that were there: it stays listed, can be stopped and is watched. Tests called a guard also
 * pass without the fix. {@link ManagementStartDuringStopAllTest} is the same for management scripts.
 */
@Timeout(value = 5, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class StartDuringStopAllTest {

    private static final String SLOW = "Slow";
    private static final String LATE = "Late";
    private static final String QUICK = "Quick";
    private static final String CONNECTION = "start-during-stop-all";
    private static final String WATCHDOG = "script-watchdog-" + CONNECTION;
    private static final int RACES = 200;
    private static final int LOOP_MS = 20;

    private abstract static class Held implements BotScript {
        final HeldRuns runs = new HeldRuns(true);

        @Override public void onStart(ScriptContext ctx) {
            runs.begin();
        }

        @Override public int onLoop() {
            return runs.loop();
        }

        @Override public void onStop() { }
    }

    @ScriptManifest(name = SLOW)
    private static final class Slow extends Held { }

    @ScriptManifest(name = LATE)
    private static final class Late extends Held { }

    /** Ends as soon as it is asked to. */
    @ScriptManifest(name = QUICK)
    private static final class Quick implements BotScript {
        @Override public void onStart(ScriptContext ctx) { }

        @Override public int onLoop() {
            return LOOP_MS;
        }

        @Override public void onStop() { }
    }

    private final Slow slow = new Slow();
    private final Late late = new Late();
    private final ScriptRuntime runtime = new ScriptRuntime(mock(ScriptContext.class));

    @BeforeAll
    static void loadRunnerClasses() {
        ScriptWaits.loadScriptRunner();
    }

    @BeforeEach
    void nameTheWatchdog() {
        runtime.setConnectionName(CONNECTION);
    }

    @AfterEach
    void endEveryRun() {
        runtime.getRunners().forEach(ScriptRunner::stop);
        slow.runs.letAllGo();
        late.runs.letAllGo();
        runtime.stopAll();
    }

    /** Runs {@link #slow} and asks for a stop-all, which then waits for it to end. */
    private Thread stopAllWaitingForSlow() throws InterruptedException {
        ScriptRunner runner = runtime.registerScript(slow);
        runner.start();
        slow.runs.awaitLooping(0);
        Thread stopper = Thread.ofPlatform().name("test-stop-all").start(runtime::stopAll);
        ScriptWaits.until(() -> runner.isDisposed() && stopper.getState() == Thread.State.TIMED_WAITING
                || !stopper.isAlive(), "the stop-all never waited");
        return stopper;
    }

    private ScriptRunner startLate() throws InterruptedException {
        ScriptRunner runner = runtime.registerScript(late);
        runner.start();
        late.runs.awaitLooping(0);
        return runner;
    }

    private static void finish(Thread thread) throws InterruptedException {
        thread.join(ScriptWaits.LIMIT_MS);
        assertFalse(thread.isAlive(), thread.getName() + " did not finish");
    }

    @Test
    @DisplayName("a script started while a stop-all waits stays listed and can be stopped")
    void startedDuringTheWait_staysListedAndStoppable() throws Exception {
        Thread stopper = stopAllWaitingForSlow();
        ScriptRunner started = startLate();
        slow.runs.letAllGo();
        finish(stopper);

        // On a PC that stalls, the slow one may not end in time and is then kept as quarantined.
        List<ScriptRunner> active = new ArrayList<>(runtime.getRunners());
        active.removeAll(runtime.getQuarantined());
        assertAll(
                () -> assertTrue(started.isRunning()),
                () -> assertFalse(started.isDisposed()),
                () -> assertEquals(List.of(started), active, "it alone is listed as not quarantined"),
                () -> assertSame(started, runtime.findRunner(LATE)),
                () -> assertTrue(runtime.stopScript(LATE), "it cannot be stopped"));
        assertFalse(started.isRunning());
    }

    @Test
    @DisplayName("a script started while a stop-all waits is still watched")
    void startedDuringTheWait_isStillWatched() throws Exception {
        Thread stopper = stopAllWaitingForSlow();
        ScriptRunner started = startLate();
        slow.runs.letAllGo();
        finish(stopper);

        assertTrue(runtime.getRunners().contains(started), "it is not even listed");
        // Only from here on does its one endless loop count as a stall.
        runtime.setStallThreshold(() -> 0L);
        ScriptWaits.until(() -> started.liveness() == Liveness.STALLED, "nothing watches it");
    }

    @Test
    @DisplayName("a script started after a stop-all asked the last one to stop, but before it waits, is not waited for")
    void startedBeforeTheWait_isNotQuarantined() throws Exception {
        runtime.registerScript(new Quick()).start();
        AtomicReference<ScriptRunner> registered = new AtomicReference<>();
        WhenLogged.run(ScriptRuntime.class, "Stopped script: " + QUICK, () -> {
            registered.set(runtime.registerScript(late));
            registered.get().start();
        }, runtime::stopAll);

        ScriptRunner started = registered.get();
        assertNotNull(started, "the stop-all never got to the line the test steps in at");
        late.runs.awaitLooping(0);
        assertAll(
                () -> assertTrue(started.isRunning()),
                () -> assertFalse(started.isDisposed()),
                () -> assertFalse(runtime.getQuarantined().contains(started)),
                () -> assertEquals(1, Collections.frequency(runtime.getRunners(), started),
                        "it is listed once, not also as one that did not end"));
    }

    @Test
    @DisplayName("a script that does not end is quarantined, and one started meanwhile is not")
    void slowScriptIsQuarantined_theLateOneIsNot() throws Exception {
        Thread stopper = stopAllWaitingForSlow();
        ScriptRunner stuck = runtime.findRunner(SLOW);
        ScriptRunner started = startLate();
        finish(stopper);

        assertEquals(List.of(stuck), runtime.getQuarantined());
        assertEquals(List.of(started, stuck), runtime.getRunners());
    }

    @Test
    @DisplayName("a stop-all waits for a registration that has begun, so it cannot miss it")
    void registrationInFlight_isWaitedFor() throws Exception {
        CountDownLatch parked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        runtime.setBeforeRunnerPublished(() -> {
            parked.countDown();
            awaitQuietly(release);
        });
        Thread registrar = Thread.ofPlatform().name("test-registrar").start(() -> runtime.registerScript(late));
        assertTrue(parked.await(ScriptWaits.LIMIT_MS, TimeUnit.MILLISECONDS), "registration never reached the seam");

        Thread stopper = Thread.ofPlatform().name("test-stop-all").start(runtime::stopAll);
        ScriptWaits.until(() -> !stopper.isAlive() || stopper.getState() == Thread.State.BLOCKED,
                "the stop-all neither blocked nor finished");
        boolean isWaiting = stopper.isAlive();
        release.countDown();
        finish(registrar);
        finish(stopper);

        assertTrue(isWaiting, "the stop-all decided beside a registration");
        assertEquals(1, runtime.getRunners().size());
    }

    @Test
    @DisplayName("guard: a stop-all with nothing started during it empties the list and ends the watchdog")
    void nothingStarted_listIsEmptyAndTheWatchdogEnds() throws Exception {
        Set<Thread> others = ScriptWaits.threadsNamed(WATCHDOG);
        runtime.registerScript(new Quick());
        runtime.registerScript(slow).start();
        slow.runs.awaitLooping(0);
        Set<Thread> watchdog = ScriptWaits.threadsNamed(WATCHDOG);
        watchdog.removeAll(others);
        assertEquals(1, watchdog.size(), "the start did not arm the watchdog");
        slow.runs.letAllGo();

        runtime.stopAll();

        assertEquals(List.of(), runtime.getRunners());
        finish(watchdog.iterator().next());
    }

    /**
     * A runner that was registered before the stop-all looked, and was started only after it was
     * disposed, was there when the stop-all was asked. Whether such a start is refused is the
     * runner's business, so the race leaves it out.
     */
    @Test
    @DisplayName("however a register and start falls against a stop-all, the script is not left running unlisted")
    void raceAgainstStopAll_neverRunsUnlisted() throws Exception {
        for (int race = 0; race < RACES; race++) {
            runtime.registerScript(new Quick()).start();
            Late script = new Late();
            CyclicBarrier together = new CyclicBarrier(2);
            Thread stopper = Thread.ofPlatform().name("test-stop-all").start(() -> {
                awaitQuietly(together);
                runtime.stopAll();
            });
            awaitQuietly(together);
            ScriptRunner started = runtime.registerScript(script);
            started.start();
            finish(stopper);

            boolean isLost = started.isRunning() && !started.isDisposed() && !runtime.getRunners().contains(started);
            started.stop();
            script.runs.letAllGo();
            assertTrue(started.awaitStop(ScriptWaits.LIMIT_MS));
            runtime.removeScript(LATE);
            assertFalse(isLost, "race " + race + ": it runs, but is not listed");
        }
    }

    private static void awaitQuietly(CyclicBarrier barrier) {
        try {
            barrier.await(ScriptWaits.LIMIT_MS, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            throw new IllegalStateException("the race never began", e);
        }
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(ScriptWaits.LIMIT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
