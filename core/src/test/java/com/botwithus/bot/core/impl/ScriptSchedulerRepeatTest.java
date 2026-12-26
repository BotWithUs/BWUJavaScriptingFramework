package com.botwithus.bot.core.impl;

import com.botwithus.bot.api.script.ScriptManager;
import com.botwithus.bot.api.script.ScriptScheduler.ScheduledEntry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntPredicate;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/** Which runs the stop timers of a repeating schedule stop, and when its next run is said to be. */
class ScriptSchedulerRepeatTest {

    /** Only a stuck scheduler takes longer: every wait below is for an event. */
    private static final long LIMIT_SECONDS = 120;
    private static final Duration INTERVAL = Duration.ofMillis(50);
    private static final Duration LONG_MAXIMUM = INTERVAL.multipliedBy(10);
    private static final Duration FAR_OFF = Duration.ofHours(1);
    /** Long enough to tell a wrong next run from an inexact clock. */
    private static final Duration LISTED_INTERVAL = Duration.ofMillis(400);
    private static final Duration CLOCK_TOLERANCE = Duration.ofMillis(20);

    private static final String SCRIPT = "Script";
    private static final String MARKER = "Marker";

    private final Semaphore ticksSeen = new Semaphore(0);
    private final Semaphore stopsSeen = new Semaphore(0);
    private final AtomicInteger ticks = new AtomicInteger();
    private final AtomicInteger markers = new AtomicInteger();
    private final Map<String, Runnable> markerTasks = new ConcurrentHashMap<>();
    /** The number of the tick that started each run that was stopped. */
    private final List<Integer> stoppedRuns = new CopyOnWriteArrayList<>();

    /** Whether the tick with this number starts the script. */
    private volatile IntPredicate onTick = tick -> true;
    private volatile Thread schedulerThread;
    private volatile boolean isRunning;
    private volatile int currentRun;
    private ScriptSchedulerImpl scheduler;

    @BeforeEach
    void setUp() {
        ScriptManager manager = mock(ScriptManager.class);
        doAnswer(call -> isRunning).when(manager).isRunning(SCRIPT);
        doAnswer(call -> {
            Runnable task = markerTasks.remove(call.<String>getArgument(0));
            task.run();
            return true;
        }).when(manager).start(anyString());
        doAnswer(call -> tick()).when(manager).start(SCRIPT);
        doAnswer(call -> tick()).when(manager).restart(SCRIPT);
        doAnswer(call -> stopRun()).when(manager).stop(SCRIPT);
        scheduler = new ScriptSchedulerImpl(manager);
    }

    @AfterEach
    void tearDown() {
        scheduler.shutdown();
    }

    // ── Stop timers after a cancel ─────────────────────────────────────────────

    @Test
    void cancel_betweenTicks_noTimerStopsTheRunLater() throws Exception {
        String id = scheduler.runEvery(SCRIPT, INTERVAL, LONG_MAXIMUM);
        awaitTicks(3);

        assertTrue(onScheduler(Duration.ZERO, () -> scheduler.cancel(id)));
        awaitEverythingDueWithin(LONG_MAXIMUM);

        assertNothingStopped();
    }

    @Test
    void cancel_duringATick_noTimerStopsTheRunLater() throws Exception {
        CompletableFuture<String> id = new CompletableFuture<>();
        CompletableFuture<Boolean> cancelled = new CompletableFuture<>();
        onTick = tick -> {
            if (tick == 3) {
                cancelled.complete(scheduler.cancel(id.join()));
            }
            return true;
        };

        id.complete(scheduler.runEvery(SCRIPT, INTERVAL, LONG_MAXIMUM));
        assertTrue(cancelled.get(LIMIT_SECONDS, TimeUnit.SECONDS));
        // The first wait outlasts the tick, so the second one outlasts a stop timer made by it.
        awaitEverythingDueWithin(Duration.ZERO);
        awaitEverythingDueWithin(LONG_MAXIMUM);

        assertNothingStopped();
    }

    @Test
    void cancelAll_twoSchedules_noTimerStopsTheRunLater() throws Exception {
        scheduler.runEvery(SCRIPT, INTERVAL, LONG_MAXIMUM);
        scheduler.runEvery(SCRIPT, INTERVAL, LONG_MAXIMUM);
        awaitTicks(6);

        onScheduler(Duration.ZERO, () -> {
            scheduler.cancelAll();
            return true;
        });
        awaitEverythingDueWithin(LONG_MAXIMUM);

        assertNothingStopped();
    }

    @Test
    void shutdown_withPendingTimer_endsTheThreadThatWouldRunIt() throws Exception {
        scheduler.runEvery(SCRIPT, INTERVAL, FAR_OFF);
        awaitTicks(3);

        scheduler.shutdown();
        schedulerThread.join(Duration.ofSeconds(LIMIT_SECONDS));

        assertFalse(schedulerThread.isAlive());
        assertNothingStopped();
    }

    // ── Stop timers of an active schedule ──────────────────────────────────────

    /** Each run is replaced before it reaches its maximum, however late the ticks are. */
    @ParameterizedTest(name = "maximum = {0} x interval")
    @ValueSource(ints = {1, 3})
    void tick_maximumNotShorterThanInterval_oldTimerDoesNotStopTheNewRun(int factor) throws Exception {
        scheduler.runEvery(SCRIPT, INTERVAL, INTERVAL.multipliedBy(factor));

        awaitTicks(8);

        assertEquals(List.of(), onScheduler(Duration.ZERO, () -> List.copyOf(stoppedRuns)),
                "runs stopped before their maximum");
    }

    @Test
    void tick_maximumShorterThanInterval_everyRunIsStoppedOnce() throws Exception {
        scheduler.runEvery(SCRIPT, INTERVAL.multipliedBy(4), INTERVAL.dividedBy(5));

        awaitStops(3);

        List<Integer> stopped = List.copyOf(stoppedRuns);
        assertEquals(stopped.stream().distinct().toList(), stopped);
    }

    @ParameterizedTest(name = "tick throws = {0}")
    @ValueSource(booleans = {true, false})
    void tick_thatStartsNothing_leavesTheTimerOfTheOldRun(boolean isThrowing) throws Exception {
        onTick = tick -> {
            if (tick > 1 && isThrowing) {
                throw new IllegalStateException("refused");
            }
            return tick == 1;
        };
        Duration maximum = INTERVAL.multipliedBy(3);

        scheduler.runEvery(SCRIPT, INTERVAL, maximum);
        awaitTicks(2);
        awaitEverythingDueWithin(maximum);

        assertEquals(List.of(1), stoppedRuns);
    }

    @Test
    void twoSchedulesForOneScript_tickOfOne_leavesTheTimerOfTheOther() throws Exception {
        // Made inside the first tick, so that its own ticks come before that tick's stop timer.
        onTick = tick -> {
            if (tick == 1) {
                scheduler.runEvery(SCRIPT, INTERVAL.dividedBy(5), FAR_OFF);
            }
            return true;
        };

        scheduler.runEvery(SCRIPT, INTERVAL.multipliedBy(4), INTERVAL);
        awaitStops(1);
    }

    @Test
    void twoSchedulesForOneScript_cancelOfOne_leavesTheTimerOfTheOther() throws Exception {
        String other = scheduler.runEvery(SCRIPT, FAR_OFF, FAR_OFF);
        CompletableFuture<List<Integer>> stoppedAtCancel = new CompletableFuture<>();
        // Queued by the first tick, so the cancel comes after it but before its stop timer.
        // No later tick starts a run, so that timer is the only one that can stop the script.
        onTick = tick -> {
            if (tick == 1) {
                submit(Duration.ZERO, () -> {
                    assertTrue(scheduler.cancel(other));
                    return List.copyOf(stoppedRuns);
                }).thenAccept(stoppedAtCancel::complete);
            }
            return tick == 1;
        };

        scheduler.runEvery(SCRIPT, INTERVAL, INTERVAL);
        assertEquals(List.of(), stoppedAtCancel.get(LIMIT_SECONDS, TimeUnit.SECONDS));
        awaitEverythingDueWithin(INTERVAL);

        assertEquals(List.of(1), stoppedRuns);
    }

    // ── Next run ───────────────────────────────────────────────────────────────

    @Test
    void nextRun_withoutMaximum_isTheNextTick() throws Exception {
        assertNextRunIsTheNextTick(2, null);
    }

    @Test
    void nextRun_afterFailedTicks_isTheNextTick() throws Exception {
        onTick = tick -> {
            throw new IllegalStateException("refused");
        };

        assertNextRunIsTheNextTick(2, FAR_OFF);
    }

    /** The ticks missed meanwhile follow at once, and the one after them is on time again. */
    @Test
    void nextRun_afterALateTick_isTheNextTick() throws Exception {
        onTick = tick -> {
            if (tick == 1) {
                sleep(LISTED_INTERVAL.multipliedBy(5).dividedBy(2));
            }
            return true;
        };

        assertNextRunIsTheNextTick(3, FAR_OFF);
    }

    /** What the scheduler listed between two ticks, and how long the listing may have taken. */
    private record Listing(int ticksDone, Instant nextRun, Duration took) {}

    private void assertNextRunIsTheNextTick(int ticksToWait, Duration maximum) throws Exception {
        Instant before = Instant.now();
        scheduler.runEvery(SCRIPT, LISTED_INTERVAL, maximum);
        Instant after = Instant.now();
        awaitTicks(ticksToWait);

        Listing listing = onScheduler(Duration.ZERO, this::list);

        Duration untilNextTick = LISTED_INTERVAL.multipliedBy(listing.ticksDone() + 1L);
        Instant earliest = before.plus(untilNextTick).minus(listing.took()).minus(CLOCK_TOLERANCE);
        Instant latest = after.plus(untilNextTick).plus(CLOCK_TOLERANCE);
        assertTrue(!listing.nextRun().isBefore(earliest) && !listing.nextRun().isAfter(latest),
                () -> "after " + listing.ticksDone() + " ticks the next run is off by "
                        + Duration.between(before.plus(untilNextTick), listing.nextRun()));
    }

    private Listing list() {
        Instant start = Instant.now();
        Instant nextRun = listed().getFirst().nextRun();
        return new Listing(ticks.get(), nextRun, Duration.between(start, Instant.now()));
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    private boolean tick() {
        schedulerThread = Thread.currentThread();
        int tick = ticks.incrementAndGet();
        try {
            boolean isStarted = onTick.test(tick);
            if (isStarted) {
                currentRun = tick;
                isRunning = true;
            }
            return isStarted;
        } finally {
            ticksSeen.release();
        }
    }

    private boolean stopRun() {
        stoppedRuns.add(currentRun);
        isRunning = false;
        stopsSeen.release();
        return true;
    }

    private void awaitTicks(int count) throws InterruptedException {
        assertTrue(ticksSeen.tryAcquire(count, LIMIT_SECONDS, TimeUnit.SECONDS), "too few ticks");
    }

    private void awaitStops(int count) throws InterruptedException {
        assertTrue(stopsSeen.tryAcquire(count, LIMIT_SECONDS, TimeUnit.SECONDS), "too few stops");
    }

    /** Runs a task on the scheduler's only thread: after everything due earlier, and never during a tick. */
    private <T> T onScheduler(Duration delay, Supplier<T> task) throws Exception {
        return submit(delay, task).get(LIMIT_SECONDS, TimeUnit.SECONDS);
    }

    private <T> CompletableFuture<T> submit(Duration delay, Supplier<T> task) {
        String marker = MARKER + markers.incrementAndGet();
        return CompletableFuture.supplyAsync(task, work -> {
            markerTasks.put(marker, work);
            scheduler.runAfter(marker, delay);
        });
    }

    private void awaitEverythingDueWithin(Duration delay) throws Exception {
        assertTrue(onScheduler(delay, () -> true));
    }

    private void assertNothingStopped() {
        assertEquals(List.of(), stoppedRuns, "runs stopped");
        assertTrue(isRunning);
        assertEquals(List.of(), listed());
    }

    /** Without the markers: one that has just run can still be listed for a moment. */
    private List<ScheduledEntry> listed() {
        return scheduler.listScheduled().stream()
                .filter(entry -> SCRIPT.equals(entry.scriptName()))
                .toList();
    }

    private static void sleep(Duration time) {
        try {
            Thread.sleep(time);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
