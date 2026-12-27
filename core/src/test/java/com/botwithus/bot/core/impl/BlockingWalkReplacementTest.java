package com.botwithus.bot.core.impl;

import com.botwithus.bot.api.GameAPI;
import com.botwithus.bot.api.Navigation;
import com.botwithus.bot.api.event.WalkArrivedEvent;
import com.botwithus.bot.api.event.WalkCancelledEvent;
import com.botwithus.bot.api.model.WalkResult;
import com.botwithus.bot.core.impl.snapshot.NoWorldFrame;
import com.botwithus.bot.core.rpc.RpcClient;
import com.botwithus.bot.core.worldwalker.DisabledMoves;
import com.botwithus.bot.core.worldwalker.WwStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A blocking walk ends with its own result, whatever happens to the walk it replaced.
 *
 * <p>The lease, the event bus and {@link Walker} are the real ones; only the native executor is
 * played by a function, one per walk.</p>
 */
class BlockingWalkReplacementTest {

    private static final int OLD_X = 3200;
    private static final int NEW_X = 3300;
    private static final int Y = 3200;
    private static final int PLANE = 0;
    private static final long WALK_TIMEOUT_MS = 10_000L;
    private static final long SHORT_TIMEOUT_MS = 300L;
    /** How long a walk that arrives or fails takes: long enough to tell it from an instant answer. */
    private static final long WALK_TIME_MS = 200L;

    private final EventBusImpl eventBus = new EventBusImpl();
    private final GameAPIImpl api =
            new GameAPIImpl(mock(RpcClient.class), null, () -> NoWorldFrame.inWorldAtIndexZero(0));
    private final GameAPI scriptApi = mock(GameAPI.class);
    private final Navigation navigation =
            new ScriptContextImpl(scriptApi, eventBus, new MessageBusImpl()).getNavigation();

    /** Plays the native executor of the next walk to start. */
    private volatile Function<WalkLease, WwStatus> nextExecutor;
    private volatile WalkLease latestLease;

    @BeforeEach
    void routeWalksToTheRealLease() {
        doAnswer(call -> {
            startWalk(call.getArgument(0), call.getArgument(1), nextExecutor);
            return null;
        }).when(scriptApi).walkWorldPathAsync(anyInt(), anyInt(), anyInt());
        doAnswer(_ -> {
            api.walkCancel();
            return null;
        }).when(scriptApi).walkCancel();
        when(scriptApi.walkRefusalCount()).thenAnswer(_ -> api.walkRefusalCount());
    }

    @Test
    void replacement_newWalkArrives_returnsArrived() {
        startOldWalk();

        assertEquals(WalkResult.ARRIVED, walkNew(NEW_X, endingWith(WwStatus.ARRIVED), WALK_TIMEOUT_MS));
    }

    @Test
    void replacement_sameTile_returnsTheNewWalksResult() {
        startOldWalk();

        assertEquals(WalkResult.ARRIVED, walkNew(OLD_X, endingWith(WwStatus.ARRIVED), WALK_TIMEOUT_MS));
    }

    @Test
    void replacement_newWalkFails_returnsFailed() {
        startOldWalk();

        assertEquals(WalkResult.FAILED, walkNew(NEW_X, endingWith(WwStatus.FAILED), WALK_TIMEOUT_MS));
    }

    @Test
    void replacement_newWalkTimesOut_returnsTimeoutAndCancelsIt() {
        startOldWalk();

        assertEquals(WalkResult.TIMEOUT,
                walkNew(NEW_X, BlockingWalkReplacementTest::untilCancelled, SHORT_TIMEOUT_MS));
        assertTrue(latestLease.cancel().get(), "a walk that timed out must be stopped");
    }

    @Test
    void replacement_newWalkCancelled_returnsCancelledOnlyOnceItWas() throws Exception {
        startOldWalk();
        CountDownLatch running = new CountDownLatch(1);
        CompletableFuture<WalkResult> result = CompletableFuture.supplyAsync(() -> walkNew(NEW_X, lease -> {
            running.countDown();
            return untilCancelled(lease);
        }, WALK_TIMEOUT_MS));
        assertTrue(running.await(WALK_TIMEOUT_MS, TimeUnit.MILLISECONDS));
        TimeUnit.MILLISECONDS.sleep(WALK_TIME_MS);
        assertFalse(result.isDone(), "the old walk's cancel must not end the new walk");

        api.walkCancel();

        assertEquals(WalkResult.CANCELLED, result.get(WALK_TIMEOUT_MS, TimeUnit.MILLISECONDS));
    }

    /** The old executor outlives the wait for it to stop, and reports while the new walk runs. */
    @Test
    void replacement_oldEventComesLate_returnsTheNewWalksResult() throws Exception {
        CountDownLatch newRunning = new CountDownLatch(1);
        CountDownLatch oldReported = new CountDownLatch(1);
        eventBus.subscribe(WalkArrivedEvent.class, _ -> oldReported.countDown());
        startWalk(OLD_X, Y, _ -> {
            await(newRunning);
            return WwStatus.ARRIVED;
        });

        WalkResult result = walkNew(OLD_X, _ -> {
            newRunning.countDown();
            await(oldReported);
            return endingWith(WwStatus.FAILED).apply(latestLease);
        }, WALK_TIMEOUT_MS);

        assertEquals(0, oldReported.getCount(), "the old walk must have reported during the new one");
        assertEquals(WalkResult.FAILED, result);
    }

    @Test
    void replacedBlockingWalk_returnsCancelled() throws Exception {
        CountDownLatch running = new CountDownLatch(1);
        CompletableFuture<WalkResult> replaced = CompletableFuture.supplyAsync(() -> walkNew(OLD_X, lease -> {
            running.countDown();
            return untilCancelled(lease);
        }, WALK_TIMEOUT_MS));
        assertTrue(running.await(WALK_TIMEOUT_MS, TimeUnit.MILLISECONDS));

        assertEquals(WalkResult.ARRIVED, walkNew(NEW_X, endingWith(WwStatus.ARRIVED), WALK_TIMEOUT_MS));
        assertEquals(WalkResult.CANCELLED, replaced.get(WALK_TIMEOUT_MS, TimeUnit.MILLISECONDS));
    }

    /** A walk cancelled while the pathfinder is still opening never runs, so it publishes no event. */
    @Test
    void blockingWalk_cancelledBeforeItsExecutorStarted_returnsCancelled() {
        doAnswer(call -> {
            WalkLease lease = api.acquireWalkLease(api.callerOwner(), call.getArgument(0), call.getArgument(1));
            api.walkCancel();
            assertFalse(api.startWalkWorker(lease, Thread.ofPlatform().unstarted(() -> { })));
            return null;
        }).when(scriptApi).walkWorldPathAsync(anyInt(), anyInt(), anyInt());

        assertEquals(WalkResult.CANCELLED, navigation.walkWorldPath(NEW_X, Y, PLANE, SHORT_TIMEOUT_MS));
    }

    @Test
    void blockingWalk_returnsAfterTheScriptsOwnListenersHeardTheEvent() {
        AtomicBoolean hasHeard = new AtomicBoolean();
        eventBus.subscribe(WalkCancelledEvent.class, _ -> {
            pause();
            hasHeard.set(true);
        });

        assertEquals(WalkResult.CANCELLED, walkNew(NEW_X, endingWith(WwStatus.CANCELLED), WALK_TIMEOUT_MS));
        assertTrue(hasHeard.get());
    }

    // ============================== Helpers ==============================

    private void startOldWalk() {
        startWalk(OLD_X, Y, BlockingWalkReplacementTest::untilCancelled);
    }

    private WalkResult walkNew(int x, Function<WalkLease, WwStatus> executor, long timeoutMs) {
        nextExecutor = executor;
        return navigation.walkWorldPath(x, Y, PLANE, timeoutMs);
    }

    /** What {@code walkWorldPathAsync} does, with {@code executor} in place of the native call. */
    private void startWalk(int x, int y, Function<WalkLease, WwStatus> executor) {
        WalkLease lease = api.acquireWalkLease(api.callerOwner(), x, y);
        latestLease = lease;
        Thread worker = Thread.ofPlatform().daemon(true).unstarted(() -> api.runWalk(
                () -> executor.apply(lease), DisabledMoves.NONE, lease, eventBus::publish, x, y));
        api.startWalkWorker(lease, worker);
    }

    private static Function<WalkLease, WwStatus> endingWith(WwStatus status) {
        return _ -> {
            pause();
            return status;
        };
    }

    private static WwStatus untilCancelled(WalkLease lease) {
        while (!lease.cancel().get()) {
            Thread.onSpinWait();
        }
        return WwStatus.CANCELLED;
    }

    private static void pause() {
        try {
            TimeUnit.MILLISECONDS.sleep(WALK_TIME_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(WALK_TIMEOUT_MS, TimeUnit.MILLISECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
