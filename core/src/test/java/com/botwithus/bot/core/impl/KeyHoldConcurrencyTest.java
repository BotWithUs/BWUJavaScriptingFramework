package com.botwithus.bot.core.impl;

import com.botwithus.bot.api.input.KeyResult;
import com.botwithus.bot.core.rpc.RpcClient;
import com.botwithus.bot.core.runtime.ScriptGate;
import com.botwithus.bot.core.runtime.ScriptWaits;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Held keys while an agent call is under way. The call for {@link #SLOW_VK} is answered
 * only when the test says so, which stands for a pipe that is busy.
 *
 * <p>The timeout runs each test on a thread of its own: an interrupt does not free a thread
 * that waits for a monitor, so with the default mode a deadlock would hang the build.</p>
 */
@Timeout(value = 3, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class KeyHoldConcurrencyTest {

    private static final String KEY_DOWN = "key_down";
    private static final String KEY_UP = "key_up";
    private static final String ALPHA = "Alpha";
    private static final String BETA = "Beta";
    private static final int QUICK_VK = 0x31;
    private static final int SLOW_VK = 0x20;
    private static final int CAP_MS = 2_000;
    private static final long FIRST_RUN = 1L;
    private static final long SECOND_RUN = 2L;
    /** Only a call that waits for the slow one takes this long, so a green run never does. */
    private static final long STUCK_MS = 30_000L;

    private final ScriptGate gate = new ScriptGate();
    private final CountDownLatch asked = new CountDownLatch(1);
    private final CountDownLatch answer = new CountDownLatch(1);
    /** The calls that reached the agent, as {@code key_down 49}, in order. */
    private final List<String> calls = new CopyOnWriteArrayList<>();
    private volatile boolean isSlowHoldAccepted = true;
    private GameAPIImpl api;

    @BeforeEach
    void build() {
        RpcClient rpc = mock(RpcClient.class);
        when(rpc.callSync(eq(KEY_DOWN), anyMap())).thenAnswer(call -> {
            Map<String, Object> params = call.getArgument(1);
            calls.add(KEY_DOWN + " " + params.get("vk"));
            if (!params.get("vk").equals(SLOW_VK)) {
                return Map.of("held", true);
            }
            asked.countDown();
            answer.await();
            return Map.of("held", isSlowHoldAccepted);
        });
        when(rpc.callSync(eq(KEY_UP), anyMap())).thenAnswer(_ -> {
            calls.add(KEY_UP);
            return Map.of("released", true);
        });
        api = new GameAPIImpl(rpc);
        api.setScriptGate(gate);
        api.openGameUi(ALPHA, FIRST_RUN);
        api.openGameUi(BETA, FIRST_RUN);
    }

    @AfterEach
    void answerTheSlowCall() {
        answer.countDown();
    }

    /** A call made on a thread of its own, tagged as a script. */
    private record Pending<T>(Thread thread, CompletableFuture<T> result) {

        T get() throws Exception {
            return result.get(STUCK_MS, TimeUnit.MILLISECONDS);
        }

        /** Until the thread waits for a lock of the binding, or got past it and finished. */
        void awaitBlocked() throws InterruptedException {
            ScriptWaits.until(() -> result.isDone() || isAtALockOfTheBinding(), "the call neither waited nor ended");
        }

        private boolean isAtALockOfTheBinding() {
            StackTraceElement[] stack = thread.getStackTrace();
            return thread.getState() == Thread.State.BLOCKED && stack.length > 0
                    && stack[0].getClassName().equals(KeyHoldBinding.class.getName());
        }
    }

    private <T> Pending<T> startAs(String script, Supplier<T> call) {
        CompletableFuture<T> result = new CompletableFuture<>();
        Thread thread = Thread.ofPlatform().daemon().start(() -> gate.runAs(script, () -> {
            try {
                result.complete(call.get());
            } catch (RuntimeException e) {
                result.completeExceptionally(e);
            }
        }));
        return new Pending<>(thread, result);
    }

    private Pending<KeyResult> startSlowHold(String script) throws InterruptedException {
        Pending<KeyResult> hold = startAs(script, () -> api.holdKey(SLOW_VK, CAP_MS));
        assertTrue(asked.await(ScriptWaits.LIMIT_MS, TimeUnit.MILLISECONDS), "the hold never reached the agent");
        return hold;
    }

    private Pending<Boolean> startRelease(String script, long run) {
        return startAs(script, () -> {
            api.releaseGameUi(script, run);
            return true;
        });
    }

    /** Off the test's thread, so that an end which waits for another's call fails the test rather than hanging it. */
    private void endRun(String script, long run) throws Exception {
        startRelease(script, run).get();
    }

    /** As {@link #endRun}, for a run that starts. */
    private void openRun(String script, long run) throws Exception {
        startAs(script, () -> {
            api.openGameUi(script, run);
            return true;
        }).get();
    }

    private KeyResult quickHold(String script) throws Exception {
        return startAs(script, () -> api.holdKey(QUICK_VK, CAP_MS)).get();
    }

    private static void assertRunEnded(Pending<?> call) {
        ExecutionException thrown = assertThrows(ExecutionException.class, call::get);
        assertInstanceOf(IllegalStateException.class, thrown.getCause());
    }

    @Test
    @DisplayName("a script with no key starts, stops and calls releaseKey without waiting for another's call")
    void uninvolvedOwner_neverWaits() throws Exception {
        Pending<KeyResult> hold = startSlowHold(ALPHA);

        endRun(BETA, FIRST_RUN);
        openRun(BETA, SECOND_RUN);
        assertFalse(startAs(BETA, api::releaseKey).get());

        assertFalse(hold.result().isDone(), "the other script's call was still under way");
        assertEquals(List.of("key_down 32"), calls);
    }

    @Test
    @DisplayName("a hold still being asked for when its run ends is released, without the end waiting for it")
    void holdInFlight_whenItsRunEnds_isReleased() throws Exception {
        Pending<KeyResult> hold = startSlowHold(ALPHA);

        endRun(ALPHA, FIRST_RUN);
        answer.countDown();

        assertRunEnded(hold);
        assertEquals(List.of("key_down 32", KEY_UP), calls);
    }

    @Test
    @DisplayName("a hold of the old run that lands after the script started again is released; the new run's is kept")
    void holdInFlight_whenItsRunIsReplaced_isReleased() throws Exception {
        Pending<KeyResult> hold = startSlowHold(ALPHA);
        endRun(ALPHA, FIRST_RUN);
        openRun(ALPHA, SECOND_RUN);
        answer.countDown();
        assertRunEnded(hold);

        assertEquals(KeyResult.SENT, quickHold(ALPHA));
        endRun(ALPHA, FIRST_RUN);

        assertEquals(List.of("key_down 32", KEY_UP, "key_down 49"), calls);
    }

    @Test
    @DisplayName("a hold the agent refuses is not released, even when its run ended meanwhile")
    void refusedHoldInFlight_whenItsRunEnds_sendsNothing() throws Exception {
        isSlowHoldAccepted = false;
        Pending<KeyResult> hold = startSlowHold(ALPHA);
        endRun(ALPHA, FIRST_RUN);
        answer.countDown();

        assertEquals(KeyResult.NOT_SENT, hold.get());
        assertEquals(List.of("key_down 32"), calls);
    }

    @Test
    @DisplayName("two holds go out one after the other, and the key belongs to the later one")
    void secondHold_waitsForTheFirst() throws Exception {
        Pending<KeyResult> first = startSlowHold(ALPHA);
        Pending<KeyResult> second = startAs(BETA, () -> api.holdKey(QUICK_VK, CAP_MS));
        second.awaitBlocked();
        assertEquals(List.of("key_down 32"), calls, "the second hold must not overtake the first one's record");
        answer.countDown();

        assertEquals(KeyResult.SENT, first.get());
        assertEquals(KeyResult.SENT, second.get());
        assertFalse(startAs(ALPHA, api::releaseKey).get());
        assertTrue(startAs(BETA, api::releaseKey).get());
    }

    @Test
    @DisplayName("ending a run whose key ran out does not release the key another script got meanwhile")
    void releaseOfAnExpiredHold_leavesTheNewHoldersKey() throws Exception {
        quickHold(ALPHA);
        Pending<KeyResult> hold = startSlowHold(BETA);
        Pending<Boolean> release = startRelease(ALPHA, FIRST_RUN);
        release.awaitBlocked();
        answer.countDown();

        assertEquals(KeyResult.SENT, hold.get());
        assertTrue(release.get());
        assertEquals(List.of("key_down 49", "key_down 32"), calls);
    }

    @Test
    @DisplayName("a releaseKey that waited does nothing when its run was replaced meanwhile")
    void releaseKey_afterItsRunWasReplaced_sendsNothing() throws Exception {
        quickHold(ALPHA);
        isSlowHoldAccepted = false;
        startSlowHold(BETA);
        Pending<Boolean> release = startAs(ALPHA, api::releaseKey);
        release.awaitBlocked();
        openRun(ALPHA, SECOND_RUN);
        answer.countDown();

        assertFalse(release.get());
        assertEquals(List.of("key_down 49", "key_down 32"), calls);
    }

    @Test
    @DisplayName("releaseKey waits for the script's own hold still being asked for, and releases it")
    void releaseKey_duringItsOwnHold_releasesIt() throws Exception {
        quickHold(BETA);
        Pending<KeyResult> hold = startSlowHold(ALPHA);
        Pending<Boolean> release = startAs(ALPHA, api::releaseKey);
        release.awaitBlocked();
        answer.countDown();

        assertEquals(KeyResult.SENT, hold.get());
        assertTrue(release.get());
        assertEquals(List.of("key_down 49", "key_down 32", KEY_UP), calls);
    }

    @Test
    @DisplayName("a holdKey that waited is refused when its run was replaced meanwhile")
    void holdKey_afterItsRunWasReplaced_isRefused() throws Exception {
        startSlowHold(BETA);
        Pending<KeyResult> hold = startAs(ALPHA, () -> api.holdKey(QUICK_VK, CAP_MS));
        hold.awaitBlocked();
        openRun(ALPHA, SECOND_RUN);
        answer.countDown();

        assertRunEnded(hold);
        assertEquals(List.of("key_down 32"), calls);
    }

    @Test
    @DisplayName("the late cleanup of a replaced run still releases the key that run left down")
    void lateReleaseOfAnOldRun_releasesItsOwnKey() throws Exception {
        quickHold(ALPHA);
        openRun(ALPHA, SECOND_RUN);

        endRun(ALPHA, FIRST_RUN);

        assertEquals(List.of("key_down 49", KEY_UP), calls);
        assertEquals(KeyResult.SENT, quickHold(ALPHA), "the new run may still hold keys");
    }
}
