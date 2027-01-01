package com.botwithus.bot.core.impl;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.ScriptContext;
import com.botwithus.bot.api.ScriptManifest;
import com.botwithus.bot.api.script.ScriptManager;
import com.botwithus.bot.api.script.ScriptScheduler;
import com.botwithus.bot.core.runtime.ConnectionContext;
import com.botwithus.bot.core.runtime.PipeLink;
import com.botwithus.bot.core.runtime.ScriptGate;
import com.botwithus.bot.core.runtime.ScriptRuntime;
import com.botwithus.bot.core.runtime.ScriptWaits;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.*;

class ScriptSchedulerImplTest {

    private static final Duration SHORT_DELAY = Duration.ofMillis(200);
    /** Names no script has: a scheduled start of one shows how far the scheduler thread has got. */
    private static final String HOLD = "Hold";
    private static final String MARKER = "Marker";
    private static final String LATER_MARKER = "Later marker";
    private static final int MAX_THREADS = 1_000;

    private ScriptRuntime runtime;
    private ScriptManagerImpl manager;
    private ScriptSchedulerImpl scheduler;
    /** {@link #manager}, recording what {@link #observed} asks of it. */
    private ScriptManager calls;
    private ScriptSchedulerImpl observed;

    @BeforeAll
    static void loadRunner() {
        ScriptWaits.loadScriptRunner();
    }

    @BeforeEach
    void setUp() {
        ScriptContext ctx = mock(ScriptContext.class);
        runtime = new ScriptRuntime(ctx);
        manager = new ScriptManagerImpl(runtime);
        scheduler = manager.scheduler();
        calls = mock(ScriptManager.class, delegatesTo(manager));
        observed = new ScriptSchedulerImpl(calls);
    }

    @AfterEach
    void tearDown() {
        observed.shutdown();
        manager.shutdown();
        runtime.stopAll();
    }

    /**
     * Keeps the observed scheduler's only thread busy until the latch is released, so nothing
     * scheduled meanwhile can run, however long this thread goes without CPU.
     */
    private CountDownLatch holdScheduler(AtomicReference<Thread> schedulerThread) throws InterruptedException {
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(call -> {
            schedulerThread.set(Thread.currentThread());
            held.countDown();
            release.await();
            return true;
        }).when(calls).start(HOLD);
        observed.runAfter(HOLD, Duration.ZERO);
        assertTrue(held.await(ScriptWaits.LIMIT_MS, TimeUnit.MILLISECONDS), "the scheduler never ran");
        return release;
    }

    @Test
    void schedulerThread_isTheHosts_whicheverScriptSchedulesFirst() throws Exception {
        ScriptGate gate = new ScriptGate();
        CompletableFuture<String> startedAs = new CompletableFuture<>();
        doAnswer(call -> startedAs.complete(gate.current() + " on " + ConnectionContext.get()))
                .when(calls).start(MARKER);
        ConnectionContext.set("BotWithUs_1");
        try {
            gate.runAs("Alpha", () -> observed.runAfter(MARKER, Duration.ZERO));
        } finally {
            ConnectionContext.clear();
        }

        assertEquals("null on BotWithUs_1", startedAs.get(ScriptWaits.LIMIT_MS, TimeUnit.MILLISECONDS));
    }

    /** Waits until the observed scheduler has run everything due up to {@code delay} from now. */
    private void awaitSchedulerPast(Duration delay, String marker) {
        observed.runAfter(marker, delay);
        verify(calls, timeout(ScriptWaits.LIMIT_MS)).start(marker);
    }

    /**
     * Waits until the script itself has run, not just been started. Lifts its thread to normal
     * priority, because on full cores it was seen to get no turn within the wait limit.
     */
    private static void awaitRan(CountDownLatch starts, String scriptName) throws InterruptedException {
        ScriptWaits.until(() -> {
            liveThreads().filter(thread -> thread.getName().equals("script-" + scriptName))
                    .forEach(thread -> thread.setPriority(Thread.NORM_PRIORITY));
            return starts.getCount() == 0;
        }, "the script's own code never ran");
    }

    /** Not from {@code Thread.getAllStackTraces()}, which waits for every starved thread to pause. */
    private static Stream<Thread> liveThreads() {
        Thread[] threads = new Thread[MAX_THREADS];
        int count = Thread.currentThread().getThreadGroup().enumerate(threads);
        return Arrays.stream(threads, 0, count);
    }

    // ── Test scripts ───────────────────────────────────────────────────────────

    @ScriptManifest(name = "Scheduled", version = "1.0", author = "test")
    static class ScheduledScript implements BotScript {
        private final CountDownLatch starts;

        ScheduledScript() { this(new CountDownLatch(1)); }
        ScheduledScript(CountDownLatch starts) { this.starts = starts; }

        @Override public void onStart(ScriptContext ctx) { starts.countDown(); }
        @Override public int onLoop() { return 50; }
        @Override public void onStop() {}
    }

    @ScriptManifest(name = "Counter", version = "1.0", author = "test")
    static class CounterScript implements BotScript {
        private final CountDownLatch starts;

        CounterScript() { this(new CountDownLatch(1)); }
        CounterScript(CountDownLatch starts) { this.starts = starts; }

        @Override public void onStart(ScriptContext ctx) { starts.countDown(); }
        @Override public int onLoop() { return 50; }
        @Override public void onStop() {}
    }

    // ── runAfter ───────────────────────────────────────────────────────────────

    @Test
    void runAfterSchedulesDelayedStart() throws Exception {
        CountDownLatch starts = new CountDownLatch(1);
        runtime.registerScript(new ScheduledScript(starts));
        AtomicLong startedAtNanos = new AtomicLong();
        doAnswer(call -> {
            startedAtNanos.set(System.nanoTime());
            return manager.start("Scheduled");
        }).when(calls).start("Scheduled");

        long scheduledAtNanos = System.nanoTime();
        String id = observed.runAfter("Scheduled", SHORT_DELAY);
        assertNotNull(id);
        assertFalse(id.isEmpty());

        ScriptWaits.until(() -> manager.isRunning("Scheduled"), "the script never started");
        long waitedNanos = startedAtNanos.get() - scheduledAtNanos;
        assertTrue(waitedNanos >= SHORT_DELAY.toNanos(), "started early, after " + waitedNanos + " ns");
        verify(calls).start("Scheduled");
        awaitRan(starts, "Scheduled");

        manager.stop("Scheduled");
    }

    @Test
    void runAfterAppearsInListScheduled() {
        runtime.registerScript(new ScheduledScript());

        String id = scheduler.runAfter("Scheduled", Duration.ofSeconds(60));

        List<ScriptScheduler.ScheduledEntry> entries = scheduler.listScheduled();
        assertEquals(1, entries.size());
        assertEquals(id, entries.get(0).id());
        assertEquals("Scheduled", entries.get(0).scriptName());
        assertNull(entries.get(0).interval()); // one-shot
        assertNull(entries.get(0).maxDuration());

        scheduler.cancel(id);
    }

    @Test
    void runAfterRemovedFromListAfterFiring() throws Exception {
        runtime.registerScript(new ScheduledScript());
        CountDownLatch release = holdScheduler(new AtomicReference<>());

        String id = observed.runAfter("Scheduled", SHORT_DELAY);
        assertTrue(isListed(id));

        release.countDown();
        ScriptWaits.until(() -> !isListed(id), "still listed after it fired");
        verify(calls).start("Scheduled");

        manager.stop("Scheduled");
    }

    private boolean isListed(String id) {
        return observed.listScheduled().stream().anyMatch(entry -> entry.id().equals(id));
    }

    // ── runAt ──────────────────────────────────────────────────────────────────

    @Test
    void runAtSchedulesAtInstant() throws Exception {
        runtime.registerScript(new ScheduledScript());

        Instant at = Instant.now().plusMillis(200);
        String id = scheduler.runAt("Scheduled", at);
        assertNotNull(id);

        ScriptWaits.until(() -> manager.isRunning("Scheduled"), "the script never started");

        manager.stop("Scheduled");
    }

    @Test
    void runAtInThePastStartsImmediately() throws Exception {
        runtime.registerScript(new ScheduledScript());

        // Further in the past than the wait below, so waiting out the difference fails too.
        scheduler.runAt("Scheduled", Instant.now().minus(Duration.ofHours(1)));

        ScriptWaits.until(() -> manager.isRunning("Scheduled"), "the script never started");

        manager.stop("Scheduled");
    }

    // ── runEvery ───────────────────────────────────────────────────────────────

    @Test
    void runEveryRepeatsOnInterval() throws Exception {
        CountDownLatch starts = new CountDownLatch(2);
        runtime.registerScript(new CounterScript(starts));

        String id = scheduler.runEvery("Counter", Duration.ofMillis(200));
        assertNotNull(id);

        awaitRan(starts, "Counter");

        // Verify it's in the list as repeating
        var entries = scheduler.listScheduled();
        assertEquals(1, entries.size());
        assertEquals(Duration.ofMillis(200), entries.get(0).interval());
        assertNull(entries.get(0).maxDuration());

        scheduler.cancel(id);
        manager.stop("Counter");
    }

    @Test
    void runEveryWithMaxDurationStopsScript() throws Exception {
        CountDownLatch starts = new CountDownLatch(1);
        runtime.registerScript(new CounterScript(starts));

        String id = observed.runEvery("Counter",
                Duration.ofMillis(500), Duration.ofMillis(100));

        // Only the auto-stop calls stop(): a repeat that finds the script running calls restart().
        verify(calls, timeout(ScriptWaits.LIMIT_MS).atLeastOnce()).stop("Counter");
        verify(calls, atLeastOnce()).start("Counter");
        awaitRan(starts, "Counter");
        ScriptWaits.until(() -> !manager.isRunning("Counter"),
                "Script should have been auto-stopped after maxDuration");

        var entries = observed.listScheduled();
        assertEquals(1, entries.size());
        assertEquals(Duration.ofMillis(100), entries.get(0).maxDuration());

        observed.cancel(id);
    }

    // ── cancel ─────────────────────────────────────────────────────────────────

    @Test
    void cancelRemovesSchedule() {
        runtime.registerScript(new ScheduledScript());

        String id = scheduler.runAfter("Scheduled", Duration.ofSeconds(60));
        assertEquals(1, scheduler.listScheduled().size());

        assertTrue(scheduler.cancel(id));
        assertTrue(scheduler.listScheduled().isEmpty());
    }

    @Test
    void cancelReturnsFalseForUnknownId() {
        assertFalse(scheduler.cancel("nonexistent-id"));
    }

    @Test
    void cancelPreventsExecution() throws Exception {
        runtime.registerScript(new ScheduledScript());
        CountDownLatch release = holdScheduler(new AtomicReference<>());

        String id = observed.runAfter("Scheduled", SHORT_DELAY);
        assertTrue(observed.cancel(id));
        release.countDown();

        // Due after the cancelled start, on the same thread.
        awaitSchedulerPast(SHORT_DELAY, MARKER);
        verify(calls, never()).start("Scheduled");
        assertFalse(manager.isRunning("Scheduled"));
    }

    @Test
    void cancelStopsRepeating() throws Exception {
        runtime.registerScript(new CounterScript());

        String id = observed.runEvery("Counter", Duration.ofMillis(100));
        verify(calls, timeout(ScriptWaits.LIMIT_MS).atLeastOnce()).start("Counter");

        assertTrue(observed.cancel(id));
        // A repeat already under way may still finish; none may follow it.
        awaitSchedulerPast(Duration.ZERO, MARKER);
        clearInvocations(calls);
        awaitSchedulerPast(Duration.ofMillis(300), LATER_MARKER);

        verify(calls, never()).start("Counter");
        verify(calls, never()).restart("Counter");
    }

    // ── cancelAll ──────────────────────────────────────────────────────────────

    @Test
    void cancelAllClearsEverything() {
        runtime.registerScript(new ScheduledScript());
        runtime.registerScript(new CounterScript());

        scheduler.runAfter("Scheduled", Duration.ofSeconds(60));
        scheduler.runEvery("Counter", Duration.ofSeconds(60));
        assertEquals(2, scheduler.listScheduled().size());

        scheduler.cancelAll();
        assertTrue(scheduler.listScheduled().isEmpty());
    }

    // ── listScheduled ──────────────────────────────────────────────────────────

    @Test
    void listScheduledReturnsSnapshot() {
        runtime.registerScript(new ScheduledScript());
        runtime.registerScript(new CounterScript());

        scheduler.runAfter("Scheduled", Duration.ofSeconds(30));
        scheduler.runEvery("Counter", Duration.ofMinutes(5));

        List<ScriptScheduler.ScheduledEntry> entries = scheduler.listScheduled();
        assertEquals(2, entries.size());

        // Verify entries contain correct data
        boolean foundScheduled = entries.stream()
                .anyMatch(e -> "Scheduled".equals(e.scriptName()) && e.interval() == null);
        boolean foundCounter = entries.stream()
                .anyMatch(e -> "Counter".equals(e.scriptName()) && e.interval() != null);
        assertTrue(foundScheduled);
        assertTrue(foundCounter);

        scheduler.cancelAll();
    }

    @Test
    void listScheduledNextRunIsInFuture() {
        runtime.registerScript(new ScheduledScript());

        scheduler.runAfter("Scheduled", Duration.ofMinutes(10));

        var entries = scheduler.listScheduled();
        Instant nextRun = entries.get(0).nextRun();
        assertTrue(nextRun.isAfter(Instant.now()),
                "nextRun should be in the future");

        scheduler.cancelAll();
    }

    // ── shutdown ───────────────────────────────────────────────────────────────

    @Test
    void shutdownCancelsAllAndStopsExecutor() throws Exception {
        runtime.registerScript(new ScheduledScript());
        AtomicReference<Thread> schedulerThread = new AtomicReference<>();
        CountDownLatch release = holdScheduler(schedulerThread);

        observed.runAfter("Scheduled", SHORT_DELAY);
        observed.shutdown();
        release.countDown();

        assertTrue(schedulerThread.get().join(Duration.ofMillis(ScriptWaits.LIMIT_MS)),
                "the scheduler thread must end");
        verify(calls, never()).start("Scheduled");
        assertFalse(manager.isRunning("Scheduled"));
        assertTrue(observed.listScheduled().isEmpty());
    }

    // ── edge cases ─────────────────────────────────────────────────────────────

    @Test
    void multipleSchedulesForSameScript() {
        runtime.registerScript(new ScheduledScript());

        String id1 = scheduler.runAfter("Scheduled", Duration.ofSeconds(30));
        String id2 = scheduler.runAfter("Scheduled", Duration.ofSeconds(60));

        assertNotEquals(id1, id2);
        assertEquals(2, scheduler.listScheduled().size());

        scheduler.cancelAll();
    }

    @Test
    void cancelOneOfMultipleSchedules() {
        runtime.registerScript(new ScheduledScript());

        String id1 = scheduler.runAfter("Scheduled", Duration.ofSeconds(30));
        String id2 = scheduler.runAfter("Scheduled", Duration.ofSeconds(60));

        scheduler.cancel(id1);
        assertEquals(1, scheduler.listScheduled().size());
        assertEquals(id2, scheduler.listScheduled().get(0).id());

        scheduler.cancelAll();
    }

    @Test
    void aScheduledStartThatDidNotHappen_isAnErrorOnlyIfThereIsNoSuchScript() throws InterruptedException {
        ListAppender<ILoggingEvent> logged = new ListAppender<>();
        // rule-exception: {rule:no-casts} — Logback is the only binding the tests run with.
        Logger logger = (Logger) LoggerFactory.getLogger(ScriptSchedulerImpl.class);
        logged.start();
        logger.addAppender(logged);
        try {
            runtime.setPipeLink(() -> new PipeLink(false, 0));
            runtime.registerScript(new ClosedClientScript());
            scheduler.runAfter(ClosedClientScript.NAME, Duration.ZERO);
            scheduler.runAfter(MARKER, Duration.ZERO);
            ScriptWaits.until(() -> scheduler.listScheduled().isEmpty(), "the scheduled starts never ran");
        } finally {
            logger.detachAppender(logged);
        }

        List<String> notRun = logged.list.stream().filter(e -> !e.getFormattedMessage().startsWith("Scheduled"))
                .map(e -> e.getLevel() + " " + e.getFormattedMessage().replaceAll("\\(id=\\w+\\)", "(id)")).toList();
        assertEquals(List.of("INFO Did not run 'Closed Client' (id): its game client is closed or it was unloaded",
                "ERROR Error running 'Marker' (id): no such script"), notRun);
    }

    @ScriptManifest(name = ClosedClientScript.NAME)
    private static final class ClosedClientScript implements BotScript {
        private static final String NAME = "Closed Client";

        @Override public void onStart(ScriptContext ctx) { }
        @Override public int onLoop() { return -1; }
        @Override public void onStop() { }
    }
}
