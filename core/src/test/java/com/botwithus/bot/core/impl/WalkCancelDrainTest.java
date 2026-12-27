package com.botwithus.bot.core.impl;

import com.botwithus.bot.api.GameAPI;
import com.botwithus.bot.api.Navigation;
import com.botwithus.bot.api.event.GameEvent;
import com.botwithus.bot.api.event.WalkArrivedEvent;
import com.botwithus.bot.api.event.WalkCancelledEvent;
import com.botwithus.bot.api.event.WalkFailedEvent;
import com.botwithus.bot.api.model.WalkResult;
import com.botwithus.bot.core.impl.snapshot.NoWorldFrame;
import com.botwithus.bot.core.rpc.RpcClient;
import com.botwithus.bot.core.runtime.ScriptGate;
import com.botwithus.bot.core.worldwalker.DisabledMoves;
import com.botwithus.bot.core.worldwalker.WwStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A cancelled walk keeps the character until its executor can no longer act on it, however the
 * cancel's own wait ended.
 *
 * <p>Headless: a latch-driven stand-in plays the native executor, on a real worker thread behind
 * the real lease.</p>
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class WalkCancelDrainTest {

    private static final int X = 3200;
    private static final int Y = 3201;
    private static final int OTHER_X = 2500;
    private static final int PLANE = 0;

    /** Ceiling on any wait for something that should happen promptly. */
    private static final long WAIT_MS = 10_000L;
    /** A cancel or an acquire waits about 2 s once; three such waits would pass this. */
    private static final long ONE_BOUNDED_WAIT_MS = 3_500L;

    private final ScriptGate gate = new ScriptGate();
    private final GameAPIImpl api =
            new GameAPIImpl(mock(RpcClient.class), null, () -> NoWorldFrame.inWorldAtIndexZero(0));
    private final List<GameEvent> events = new CopyOnWriteArrayList<>();
    private final CountDownLatch running = new CountDownLatch(1);
    /** Holds a stuck executor inside its current call until the test lets it go. */
    private final CountDownLatch unstick = new CountDownLatch(1);

    @BeforeEach
    void setUp() {
        api.setScriptGate(gate);
    }

    @AfterEach
    void letStuckExecutorsGo() {
        unstick.countDown();
    }

    // ============================== The wait ran out ==============================

    @Test
    void cancelThatTimesOut_keepsTheLeaseUntilTheExecutorEnds() throws Exception {
        Thread worker = startWalkAs("A", this::stuck);

        runAs("A", api::walkCancel);

        assertTrue(worker.isAlive(), "the executor must still be running for this to mean anything");
        assertNull(acquireAs("B"), "no other script may take a character an executor can still move");
        assertEquals(WalkState.WALKING.wireName(), stateAs("A"));
        assertEquals(WalkState.WALKING.wireName(), onFreshThread(() -> api.getWalkStatus().state()));

        unstick.countDown();
        join(worker);

        assertEquals(WalkState.CANCELLED.wireName(), stateAs("A"));
        assertNotNull(acquireAs("B"), "the executor hands the character back when it ends");
    }

    @Test
    void cancelThatTimesOut_isNotRevisedByALateArrival() throws Exception {
        Thread worker = startWalkAs("A", () -> {
            stuck();
            return WwStatus.ARRIVED;
        });
        runAs("A", api::walkCancel);

        unstick.countDown();
        join(worker);

        assertEquals(WalkState.CANCELLED.wireName(), stateAs("A"));
    }

    @Test
    void cancelOfAStuckExecutor_returnsWithinItsBound() throws Exception {
        startWalkAs("A", this::stuck);

        assertTrue(millisFor(() -> runAs("A", api::walkCancel)) < ONE_BOUNDED_WAIT_MS);
    }

    // ============================== The wait was interrupted ==============================

    @Test
    void interruptedCancel_keepsTheLeaseAndTheInterrupt() throws Exception {
        Thread worker = startWalkAs("A", this::stuck);

        boolean isStillInterrupted = callAs("A", () -> {
            Thread.currentThread().interrupt();
            api.walkCancel();
            return Thread.currentThread().isInterrupted();
        });

        assertTrue(isStillInterrupted);
        assertTrue(worker.isAlive());
        assertNull(acquireAs("B"), "an interrupted wait says nothing about the executor");
    }

    /** What stopping a script does: interrupt its blocking walk, then clean up with the flag cleared. */
    @Test
    void stoppingAScriptInABlockingWalk_waitsForTheExecutorInCleanup() throws Exception {
        CountDownLatch cancelSeen = new CountDownLatch(1);
        AtomicReference<Thread> worker = new AtomicReference<>();
        Navigation navigation = navigationStarting(worker, lease -> {
            running.countDown();
            awaitCancel(lease);
            cancelSeen.countDown();
            await(unstick);
            return WwStatus.CANCELLED;
        });
        CountDownLatch blockingWalkReturned = new CountDownLatch(1);
        AtomicReference<WalkResult> result = new AtomicReference<>();
        AtomicBoolean isWorkerAliveAfterCleanup = new AtomicBoolean(true);
        Thread script = new Thread(() -> {
            gate.enter("A");
            result.set(navigation.walkWorldPath(X, Y, PLANE, WAIT_MS));
            Thread.interrupted();
            blockingWalkReturned.countDown();
            navigation.cleanup();
            isWorkerAliveAfterCleanup.set(worker.get().isAlive());
        }, "script-A");
        script.start();
        await(running);

        script.interrupt();
        await(blockingWalkReturned);
        await(cancelSeen);

        assertNull(acquireAs("B"), "the interrupted walk's executor has not ended yet");
        unstick.countDown();
        join(script);
        assertEquals(WalkResult.TIMEOUT, result.get());
        assertFalse(isWorkerAliveAfterCleanup.get(), "cleanup exists to wait for the executor");
        assertNotNull(acquireAs("B"));
    }

    // ============================== The start race ==============================

    /** The cancel lands after the starter saw no cancel, and before the executor thread runs. */
    @Test
    void cancelRacingTheStart_neverFreesACharacterWhoseExecutorThenRuns() throws Exception {
        WalkLease lease = acquireAs("A");
        AtomicReference<Thread> canceller = new AtomicReference<>();
        Runnable walk = () -> api.runWalk(this::stuck, DisabledMoves.NONE, lease, events::add, X, Y);
        Thread worker = new Thread(walk, "ww-executor-stub") {
            @Override
            public void start() {
                canceller.set(startAndSettle(api::walkCancel));
                super.start();
            }
        };

        api.startWalkWorker(lease, worker);
        await(running);
        join(canceller.get());

        assertNull(acquireAs("B"), "the executor is running, so its lease must still be up");
        unstick.countDown();
        join(worker);
        assertNotNull(acquireAs("B"));
    }

    @Test
    void executorThatCannotStart_handsTheLeaseBack() {
        WalkLease lease = acquireAs("A");
        Thread worker = new Thread(() -> { }, "ww-executor-stub") {
            @Override
            public void start() {
                throw new OutOfMemoryError("unable to create native thread");
            }
        };

        assertThrows(OutOfMemoryError.class, () -> api.startWalkWorker(lease, worker));

        assertEquals(WalkState.FAILED.wireName(), stateAs("A"));
        assertNotNull(acquireAs("B"), "a walk that never started must not hold the character");
    }

    // ============================== Taking the character over ==============================

    @Test
    void preemptingAStuckWalk_isRefusedAfterOneBoundedWait() throws Exception {
        Thread worker = startWalkAs("A", this::stuck);
        AtomicReference<WalkLease> second = new AtomicReference<>();

        long tookMs = millisFor(() -> second.set(acquireAs("A")));

        assertNull(second.get(), "two executors must never drive one character");
        assertTrue(tookMs < ONE_BOUNDED_WAIT_MS, "waited " + tookMs + " ms");
        assertEquals(1L, callAs("A", api::walkRefusalCount));
        assertEquals(WalkState.WALKING.wireName(), stateAs("A"), "the old walk is still in flight");

        unstick.countDown();
        join(worker);
        assertEquals(WalkState.REFUSED_BUSY.wireName(), stateAs("A"));
        assertNotNull(acquireAs("A"), "the same request goes through once the old walk has ended");
    }

    @Test
    void hostAndRevokedTakeovers_alsoWaitForTheExecutor() throws Exception {
        Thread worker = startWalkAs("A", this::stuck);
        gate.revoke("A");

        assertNull(onFreshThread(() -> api.acquireWalkLease(api.callerOwner(), OTHER_X, Y)));
        assertNull(acquireAs("B"));

        unstick.countDown();
        join(worker);
        assertNotNull(acquireAs("B"));
    }

    @Test
    void preemptingAWalkThatDrains_isGranted() throws Exception {
        AtomicReference<WalkLease> first = new AtomicReference<>();
        Thread worker = startWalkAs("A", () -> {
            running.countDown();
            awaitCancel(first.get());
            return WwStatus.CANCELLED;
        }, first);

        assertNotNull(acquireAs("A"));
        assertFalse(worker.isAlive());
    }

    /** A script's own slow listener runs after the hand-back, so it must not cost the next walk. */
    @Test
    void preemptingAWalkStillTellingItsListeners_isGranted() throws Exception {
        CountDownLatch published = new CountDownLatch(1);
        WalkLease lease = acquireAs("A");
        Thread worker = new Thread(() -> api.runWalk(() -> {
            running.countDown();
            awaitCancel(lease);
            return WwStatus.CANCELLED;
        }, DisabledMoves.NONE, lease, event -> {
            published.countDown();
            await(unstick);
        }, X, Y), "ww-executor-stub");
        api.startWalkWorker(lease, worker);
        await(running);

        assertNotNull(acquireAs("A"));
        await(published);
        assertTrue(worker.isAlive());
    }

    // ============================== How a walk ends ==============================

    @Test
    void walkThatArrives_isReportedAndFreesTheCharacter() throws Exception {
        Thread worker = startWalkAs("A", () -> {
            running.countDown();
            return WwStatus.ARRIVED;
        });
        join(worker);

        assertEquals(List.of(WalkArrivedEvent.class), eventTypes());
        assertEquals(WalkState.ARRIVED.wireName(), stateAs("A"));
        assertNotNull(acquireAs("B"));
    }

    /** With its clicks withheld, a cancelled executor can give up before it looks at the flag. */
    @Test
    void cancelledWalkWhoseExecutorGaveUp_isReportedAsCancelled() throws Exception {
        AtomicReference<WalkLease> lease = new AtomicReference<>();
        startWalkAs("A", () -> {
            running.countDown();
            awaitCancel(lease.get());
            return WwStatus.FAILED;
        }, lease);

        runAs("A", api::walkCancel);

        assertEquals(List.of(WalkCancelledEvent.class), eventTypes());
        assertEquals(WalkState.CANCELLED.wireName(), stateAs("A"));
    }

    /** The recorded state and the published event always agree, whatever the executor answers. */
    @ParameterizedTest
    @EnumSource(WwStatus.class)
    void everyExecutorStatus_hasOneStateAndItsEvent(WwStatus status) {
        join(startWalkAs("A", () -> {
            running.countDown();
            return status;
        }));

        WalkState state = switch (status) {
            case ARRIVED -> WalkState.ARRIVED;
            case CANCELLED -> WalkState.CANCELLED;
            case FAILED, UNKNOWN -> WalkState.FAILED;
        };
        GameEvent event = events.getFirst();
        assertEquals(state.wireName(), stateAs("A"));
        assertEquals(1, events.size());
        switch (event) {
            case WalkArrivedEvent e -> assertEnded(WalkState.ARRIVED, state, e.targetX(), e.targetY());
            case WalkCancelledEvent e -> assertEnded(WalkState.CANCELLED, state, e.targetX(), e.targetY());
            case WalkFailedEvent e -> assertEnded(WalkState.FAILED, state, e.targetX(), e.targetY());
            default -> fail("not a walk event: " + event);
        }
    }

    private static void assertEnded(WalkState published, WalkState expected, int x, int y) {
        assertEquals(expected, published);
        assertEquals(X, x);
        assertEquals(Y, y);
    }

    @Test
    void closingWithAStuckExecutor_returnsAndLeavesItsLeaseToIt() throws Exception {
        Thread worker = startWalkAs("A", this::stuck);

        assertTrue(millisFor(api::closeWorldWalker) < ONE_BOUNDED_WAIT_MS);

        assertNull(acquireAs("B"));
        unstick.countDown();
        join(worker);
        assertNotNull(acquireAs("B"));
    }

    // ============================== Helpers ==============================

    /** An executor parked in one call that does not look at the cancel flag. */
    private WwStatus stuck() {
        running.countDown();
        await(unstick);
        return WwStatus.CANCELLED;
    }

    private Thread startWalkAs(String script, Supplier<WwStatus> executor) {
        return startWalkAs(script, executor, new AtomicReference<>());
    }

    /** What the production start does, with {@code executor} in place of the native call. */
    private Thread startWalkAs(String script, Supplier<WwStatus> executor,
                               AtomicReference<WalkLease> lease) {
        lease.set(acquireAs(script));
        Thread worker = startWorker(lease.get(), executor);
        await(running);
        return worker;
    }

    private Thread startWorker(WalkLease lease, Supplier<WwStatus> executor) {
        Thread worker = Thread.ofPlatform().daemon(true).name("ww-executor-stub").unstarted(
                () -> api.runWalk(executor, DisabledMoves.NONE, lease, events::add, X, Y));
        assertTrue(api.startWalkWorker(lease, worker));
        return worker;
    }

    /** The navigation a script holds, its walks played by {@code executor} behind the real lease. */
    private Navigation navigationStarting(AtomicReference<Thread> worker, Executor executor) {
        GameAPI scriptApi = mock(GameAPI.class);
        doAnswer(_ -> {
            WalkLease lease = api.acquireWalkLease(api.callerOwner(), X, Y);
            worker.set(startWorker(lease, () -> executor.run(lease)));
            return null;
        }).when(scriptApi).walkWorldPathAsync(anyInt(), anyInt(), anyInt());
        doAnswer(_ -> {
            api.walkCancel();
            return null;
        }).when(scriptApi).walkCancel();
        when(scriptApi.walkRefusalCount()).thenAnswer(_ -> api.walkRefusalCount());
        return new ScriptContextImpl(scriptApi, new EventBusImpl(), new MessageBusImpl()).getNavigation();
    }

    @FunctionalInterface
    private interface Executor {
        WwStatus run(WalkLease lease);
    }

    /** Starts {@code body}, and returns once it has ended or is blocked on a lock. */
    private static Thread startAndSettle(Runnable body) {
        Thread thread = new Thread(body, "canceller");
        thread.start();
        while (thread.isAlive() && thread.getState() != Thread.State.BLOCKED) {
            Thread.onSpinWait();
        }
        return thread;
    }

    private List<Class<?>> eventTypes() {
        return events.stream().<Class<?>>map(GameEvent::getClass).toList();
    }

    private static long millisFor(Runnable body) {
        long start = System.nanoTime();
        body.run();
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    private static void awaitCancel(WalkLease lease) {
        while (!lease.cancel().get()) {
            Thread.onSpinWait();
        }
    }

    private WalkLease acquireAs(String script) {
        return callAs(script, () -> api.acquireWalkLease(api.callerOwner(), OTHER_X, Y));
    }

    private String stateAs(String script) {
        return callAs(script, () -> api.getWalkStatus().state());
    }

    private void runAs(String script, Runnable body) {
        callAs(script, () -> {
            body.run();
            return null;
        });
    }

    private <T> T callAs(String script, Supplier<T> body) {
        return onFreshThread(() -> {
            gate.enter(script);
            return body.get();
        });
    }

    /** The owner tag is a thread-local, so each caller gets its own thread; untagged is the host. */
    private static <T> T onFreshThread(Supplier<T> body) {
        AtomicReference<T> result = new AtomicReference<>();
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        Thread thread = new Thread(() -> {
            try {
                result.set(body.get());
            } catch (Throwable e) {
                thrown.set(e);
            }
        }, "walk-cancel-test");
        thread.start();
        join(thread);
        if (thrown.get() != null) {
            throw new AssertionError("test body threw on its own thread", thrown.get());
        }
        return result.get();
    }

    private static void join(Thread thread) {
        try {
            thread.join(WAIT_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        assertFalse(thread.isAlive(), () -> thread.getName() + " did not end in time");
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(WAIT_MS, TimeUnit.MILLISECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted", e);
        }
    }
}
