package com.botwithus.bot.core.impl;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.ScriptContext;
import com.botwithus.bot.api.ScriptManifest;
import com.botwithus.bot.api.script.ScriptManager;
import com.botwithus.bot.api.script.ScriptScheduler.ScheduledEntry;
import com.botwithus.bot.core.runtime.ScriptRuntime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.withSettings;

/** What {@link ScriptSchedulerImpl#listScheduled()} shows once a schedule has fired or been cancelled. */
class ScriptSchedulerListTest {

    /** Only a stuck scheduler takes longer: every wait below is for an event. */
    private static final long LIMIT_SECONDS = 120;
    private static final Duration SOON = Duration.ofMillis(50);
    private static final Duration SHORTEST_INTERVAL = Duration.ofMillis(1);
    private static final Duration FAR_OFF = Duration.ofHours(1);

    private static final String IDLE = "Idle";
    private static final String FAKE = "Fake";
    private static final String UNKNOWN = "Unknown";
    private static final String CANCELLER = "Canceller";
    private static final String MARKER = "Marker";

    /** Enough for each race to be lost in every run with the fault put back. */
    private static final int IMMEDIATE_STARTS = 50_000;
    private static final int CANCELLED_TICKS = 1_000;
    private static final int MAX_CANCEL_SPINS = 200;

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    // rule-exception: {rule:no-casts} - attaching an appender needs logback's own Logger,
    // which the SLF4J facade cannot express; same exception as UiEventDispatcherTest.
    private final Logger logger = (Logger) LoggerFactory.getLogger(ScriptSchedulerImpl.class);
    private final Semaphore markersReached = new Semaphore(0);

    private ScriptRuntime runtime;
    private ScriptManager manager;
    private ScriptSchedulerImpl scheduler;

    @ScriptManifest(name = IDLE, version = "1.0", author = "test")
    static class IdleScript implements BotScript {
        @Override public void onStart(ScriptContext ctx) { }
        @Override public int onLoop() { return 50; }
        @Override public void onStop() { }
    }

    @BeforeEach
    void setUp() {
        logs.start();
        logger.addAppender(logs);
        logger.setLevel(Level.ERROR);
        runtime = new ScriptRuntime(mock(ScriptContext.class));
        runtime.registerScript(new IdleScript());
        useManager(mock(ScriptManager.class, delegatesTo(new ScriptManagerImpl(runtime))));
    }

    @AfterEach
    void tearDown() {
        scheduler.shutdown();
        runtime.stopAll();
        logger.setLevel(null);
        logger.detachAppender(logs);
        logs.stop();
    }

    // ── One-time starts ────────────────────────────────────────────────────────

    @Test
    void oneTimeStart_scriptAlreadyRunning_leavesListAndLeavesScriptAlone() throws Exception {
        assertTrue(manager.start(IDLE));

        scheduler.runAfter(IDLE, SOON);
        awaitEverythingDueWithin(SOON);

        assertEquals(List.of(), listed());
        verify(manager, times(2)).start(IDLE);
        verify(manager, never()).restart(anyString());
        verify(manager, never()).stop(anyString());
        assertTrue(manager.isRunning(IDLE));
    }

    @Test
    void oneTimeStartWithConfig_scriptAlreadyRunning_leavesList() throws Exception {
        Map<String, Object> config = Map.of("fish", "trout");
        assertTrue(manager.start(IDLE));

        scheduler.runAfter(IDLE, SOON, config);
        awaitEverythingDueWithin(SOON);

        assertEquals(List.of(), listed());
        verify(manager, times(1)).start(IDLE, config);
    }

    @Test
    void oneTimeStart_scriptAlreadyRunning_isLoggedOnce() throws Exception {
        assertTrue(manager.start(IDLE));

        String id = scheduler.runAfter(IDLE, SOON);
        awaitEverythingDueWithin(SOON);

        assertLoggedOnce(IDLE, id);
    }

    @Test
    void oneTimeStart_startThrowsError_leavesListAndIsLoggedOnce() throws Exception {
        doThrow(new OutOfMemoryError("unable to create native thread")).when(manager).start(FAKE);

        String id = scheduler.runAfter(FAKE, SOON);
        awaitEverythingDueWithin(SOON);

        assertEquals(List.of(), listed());
        assertLoggedOnce(FAKE, id);
    }

    @Test
    void oneTimeStart_unknownScript_leavesListAndIsLoggedOnce() throws Exception {
        String id = scheduler.runAfter(UNKNOWN, SOON);
        awaitEverythingDueWithin(SOON);

        assertEquals(List.of(), listed());
        assertLoggedOnce(UNKNOWN, id);
    }

    @Test
    void oneTimeStart_scriptStarts_isListedUntilTheAttemptIsOver() throws Exception {
        CountDownLatch scheduled = new CountDownLatch(1);
        List<String> listedDuringStart = new ArrayList<>();
        doAnswer(call -> {
            assertTrue(scheduled.await(LIMIT_SECONDS, TimeUnit.SECONDS));
            listedDuringStart.addAll(listed());
            return true;
        }).when(manager).start(FAKE);

        scheduler.runAfter(FAKE, SOON);
        scheduled.countDown();
        awaitEverythingDueWithin(SOON);

        assertEquals(List.of(FAKE), listedDuringStart);
        assertEquals(List.of(), listed());
        assertEquals(List.of(), errors());
    }

    @Test
    void oneTimeStart_cancelled_neverFiresOrComesBack() throws Exception {
        String id = scheduler.runAfter(IDLE, SOON);
        assertTrue(scheduler.cancel(id));
        assertFalse(scheduler.cancel(id));

        awaitEverythingDueWithin(SOON);

        assertEquals(List.of(), listed());
        verify(manager, never()).start(IDLE);
    }

    /**
     * The start can be over before {@code runAt} has returned. That needs an idle scheduler,
     * so each start is waited for before the next is asked for.
     */
    @Test
    void oneTimeStart_withoutDelay_neverLeavesAnEntryBehind() throws Exception {
        AtomicInteger started = new AtomicInteger();
        useManager(stubManager(name -> started.incrementAndGet()));
        long deadline = deadline();

        for (int i = 1; i <= IMMEDIATE_STARTS; i++) {
            int expected = i;
            scheduler.runAt(FAKE, Instant.EPOCH);
            spinUntil(() -> started.get() >= expected, deadline);
        }
        awaitEverythingDueWithin(Duration.ZERO);

        assertEquals(0, listed().size(), "entries of finished one-time starts still listed");
    }

    // ── Repeating schedules ────────────────────────────────────────────────────

    @Test
    void repeatingStart_failedAndRefusedTicks_staysListedAndTicksAgain() throws Exception {
        CountDownLatch thirdTick = new CountDownLatch(1);
        doThrow(new IllegalStateException("refused"))
                .doReturn(false)
                .doAnswer(call -> {
                    thirdTick.countDown();
                    return true;
                }).when(manager).start(FAKE);

        scheduler.runEvery(FAKE, SOON, FAR_OFF);

        assertTrue(thirdTick.await(LIMIT_SECONDS, TimeUnit.SECONDS));
        assertEquals(List.of(FAKE), listed());
    }

    @Test
    void repeatingStart_tickThrowsError_isLoggedOnceStaysListedAndTicksAgain() throws Exception {
        doThrow(new OutOfMemoryError("unable to create native thread"))
                .doReturn(true).when(manager).start(FAKE);

        scheduler.runEvery(FAKE, SOON);
        awaitEverythingDueWithin(SOON.multipliedBy(2));

        verify(manager, atLeast(2)).start(FAKE);
        assertEquals(List.of(FAKE), listed());
        assertEquals(List.of("Error running 'Fake': unable to create native thread"), errors());
    }

    @Test
    void repeatingStart_cancelledBetweenTicks_isNotStoppedLater() throws Exception {
        AtomicReference<String> id = new AtomicReference<>();
        CountDownLatch scheduled = new CountDownLatch(1);
        CountDownLatch cancelled = new CountDownLatch(1);
        doReturn(true).when(manager).isRunning(FAKE);
        // The cancel is queued during the tick, so it comes after it but before the tick's stop timer.
        // On a slow PC a second tick can come first; it fails, so that it sets no timer of its own.
        doAnswer(call -> scheduler.runAfter(CANCELLER, Duration.ZERO) != null)
                .doThrow(new IllegalStateException("second tick")).when(manager).restart(FAKE);
        doAnswer(call -> {
            assertTrue(scheduled.await(LIMIT_SECONDS, TimeUnit.SECONDS));
            assertTrue(scheduler.cancel(id.get()));
            cancelled.countDown();
            return true;
        }).when(manager).start(CANCELLER);

        id.set(scheduler.runEvery(FAKE, SOON, SOON));
        scheduled.countDown();
        assertTrue(cancelled.await(LIMIT_SECONDS, TimeUnit.SECONDS));
        awaitEverythingDueWithin(SOON);

        verify(manager, never()).stop(FAKE);
        assertEquals(List.of(), listed());
    }

    @Test
    void repeatingStart_cancelledDuringItsTick_isNotStoppedLater() throws Exception {
        AtomicReference<String> id = new AtomicReference<>();
        CountDownLatch scheduled = new CountDownLatch(1);
        CountDownLatch cancelled = new CountDownLatch(1);
        doReturn(true).when(manager).isRunning(FAKE);
        doAnswer(call -> {
            assertTrue(scheduled.await(LIMIT_SECONDS, TimeUnit.SECONDS));
            assertTrue(scheduler.cancel(id.get()));
            cancelled.countDown();
            return true;
        }).when(manager).restart(FAKE);

        id.set(scheduler.runEvery(FAKE, SOON, SOON));
        scheduled.countDown();
        assertTrue(cancelled.await(LIMIT_SECONDS, TimeUnit.SECONDS));
        // The first wait outlasts the tick, so the second one outlasts a stop timer made by it.
        awaitEverythingDueWithin(Duration.ZERO);
        awaitEverythingDueWithin(SOON);

        verify(manager, never()).stop(FAKE);
        assertEquals(List.of(), listed());
    }

    /** Each schedule is cancelled while it ticks, a little later each time, to hit every moment of a tick. */
    @Test
    void repeatingStart_cancelledDuringItsTick_neverComesBack() throws Exception {
        AtomicReference<String> ticking = new AtomicReference<>();
        useManager(stubManager(ticking::set));
        long deadline = deadline();

        for (int i = 0; i < CANCELLED_TICKS; i++) {
            String script = FAKE + i;
            String id = scheduler.runEvery(script, SHORTEST_INTERVAL, FAR_OFF);
            spinUntil(() -> script.equals(ticking.get()), deadline);
            for (int spins = i % MAX_CANCEL_SPINS; spins > 0; spins--) {
                Thread.onSpinWait();
            }
            assertTrue(scheduler.cancel(id));
        }
        awaitEverythingDueWithin(Duration.ZERO);

        assertEquals(0, listed().size(), "cancelled schedules listed again");
    }

    // ── Shutdown ───────────────────────────────────────────────────────────────

    @Test
    void schedule_afterShutdown_isRefusedAndNotListed() {
        scheduler.shutdown();

        assertThrows(RejectedExecutionException.class, () -> scheduler.runAfter(IDLE, SOON));
        assertThrows(RejectedExecutionException.class, () -> scheduler.runEvery(IDLE, SOON));

        assertEquals(List.of(), listed());
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    private void useManager(ScriptManager replacement) {
        if (scheduler != null) {
            scheduler.shutdown();
        }
        doAnswer(call -> {
            markersReached.release();
            return true;
        }).when(replacement).start(MARKER);
        manager = replacement;
        scheduler = new ScriptSchedulerImpl(manager);
    }

    /** Every script starts at once and never runs. Keeps no record of its calls, for tests that make many. */
    private static ScriptManager stubManager(Consumer<String> onStart) {
        ScriptManager stub = mock(ScriptManager.class, withSettings().stubOnly());
        doAnswer(call -> {
            onStart.accept(call.getArgument(0));
            return true;
        }).when(stub).start(anyString());
        return stub;
    }

    /** The scheduler has one thread, so a start due later than all the others comes after them. */
    private void awaitEverythingDueWithin(Duration delay) throws InterruptedException {
        scheduler.runAfter(MARKER, delay);
        assertTrue(markersReached.tryAcquire(LIMIT_SECONDS, TimeUnit.SECONDS));
    }

    /** One for a whole loop: with a limit for each wait, a slow fault could take hours to fail. */
    private static long deadline() {
        return System.nanoTime() + TimeUnit.SECONDS.toNanos(LIMIT_SECONDS);
    }

    /** Spins, because a sleeping thread would wake up too late for the race. */
    private static void spinUntil(BooleanSupplier condition, long deadline) {
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() - deadline < 0, "the scheduler is stuck or far too slow");
            Thread.onSpinWait();
        }
    }

    private List<String> listed() {
        return scheduler.listScheduled().stream()
                .map(ScheduledEntry::scriptName)
                .filter(name -> !MARKER.equals(name))
                .toList();
    }

    private List<String> errors() {
        return List.copyOf(logs.list).stream()
                .filter(event -> event.getLevel() == Level.ERROR)
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
    }

    private void assertLoggedOnce(String script, String id) {
        List<String> errors = errors();
        assertEquals(1, errors.size(), () -> "logged errors: " + errors);
        assertTrue(errors.getFirst().contains(script) && errors.getFirst().contains(id), errors.getFirst());
    }
}
