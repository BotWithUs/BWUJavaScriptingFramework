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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * When the record of a held key is forgotten, on a clock the test moves. The timeout runs
 * each test on a thread of its own, since an interrupt does not end a wait for a monitor.
 */
@Timeout(value = 3, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class KeyHoldExpiryTest {

    private static final String ALPHA = "Alpha";
    private static final String BETA = "Beta";
    private static final int QUICK_VK = 0x31;
    private static final int SLOW_VK = 0x20;
    private static final int CAP_MS = 2_000;
    private static final long RUN = 1L;
    /** Only a call that waits for the slow one takes this long, so a green run never does. */
    private static final long STUCK_MS = 30_000L;

    private final ScriptGate gate = new ScriptGate();
    private final CountDownLatch asked = new CountDownLatch(1);
    private final CountDownLatch answer = new CountDownLatch(1);
    private final List<String> calls = new CopyOnWriteArrayList<>();
    /** Starts where the next step wraps around, as a monotonic clock may. */
    private final AtomicLong nanos = new AtomicLong(Long.MAX_VALUE);
    private volatile long answerTakesMs;
    private KeyHoldBinding keys;

    @BeforeEach
    void build() {
        RpcClient rpc = mock(RpcClient.class);
        when(rpc.callSync(eq("key_down"), anyMap())).thenAnswer(call -> {
            Map<String, Object> params = call.getArgument(1);
            calls.add("key_down " + params.get("vk"));
            pass(answerTakesMs);
            if (params.get("vk").equals(SLOW_VK)) {
                asked.countDown();
                answer.await();
            }
            return Map.of("held", true);
        });
        when(rpc.callSync(eq("key_up"), anyMap())).thenAnswer(_ -> {
            calls.add("key_up");
            return Map.of("released", true);
        });
        keys = new KeyHoldBinding(rpc, new OwnerTags(() -> gate, () -> null, "<host>"), nanos::get);
        keys.openOwner(ALPHA, RUN);
        keys.openOwner(BETA, RUN);
    }

    @AfterEach
    void answerTheSlowCall() {
        answer.countDown();
    }

    private void pass(long ms) {
        nanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(ms));
    }

    private <T> CompletableFuture<T> startAs(String script, Supplier<T> call) {
        CompletableFuture<T> result = new CompletableFuture<>();
        Thread.ofPlatform().daemon().start(() -> gate.runAs(script, () -> result.complete(call.get())));
        return result;
    }

    private <T> T callAs(String script, Supplier<T> call) throws Exception {
        return startAs(script, call).get(STUCK_MS, TimeUnit.MILLISECONDS);
    }

    private void endRun(String script) throws Exception {
        callAs(script, () -> {
            keys.releaseOwner(script, RUN);
            return true;
        });
    }

    private void holdQuickly(String script) throws Exception {
        assertEquals(KeyResult.SENT, callAs(script, () -> keys.holdKey(QUICK_VK, CAP_MS)));
    }

    @Test
    @DisplayName("a script whose hold ran out calls releaseKey and stops without waiting for another's call")
    void holdThatRanOut_itsOwnerNeverWaits() throws Exception {
        holdQuickly(ALPHA);
        pass(CAP_MS + KeyHoldBinding.FORGET_MARGIN_MS);
        CompletableFuture<KeyResult> slow = startAs(BETA, () -> keys.holdKey(SLOW_VK, CAP_MS));
        assertTrue(asked.await(ScriptWaits.LIMIT_MS, TimeUnit.MILLISECONDS), "the hold never reached the agent");

        assertFalse(callAs(ALPHA, keys::releaseKey));
        endRun(ALPHA);

        assertFalse(slow.isDone(), "the other script's call was still under way");
        assertEquals(List.of("key_down 49", "key_down 32"), calls);
    }

    @Test
    @DisplayName("a hold is on record at once, also when its time ends past the clock's wrap-around")
    void holdJustMade_isReleased() throws Exception {
        holdQuickly(ALPHA);

        endRun(ALPHA);

        assertEquals(List.of("key_down 49", "key_up"), calls);
    }

    @Test
    @DisplayName("a key is released at the stop until the margin after its cap has passed")
    void holdWithinTheMargin_isReleased() throws Exception {
        holdQuickly(ALPHA);
        pass(CAP_MS + KeyHoldBinding.FORGET_MARGIN_MS - 1);

        endRun(ALPHA);

        assertEquals(List.of("key_down 49", "key_up"), calls);
    }

    @Test
    @DisplayName("the time runs from the agent's answer, however long that took")
    void slowAnswer_doesNotShortenTheRecord() throws Exception {
        answerTakesMs = CAP_MS + KeyHoldBinding.FORGET_MARGIN_MS;
        holdQuickly(ALPHA);
        pass(CAP_MS);

        endRun(ALPHA);

        assertEquals(List.of("key_down 49", "key_up"), calls);
    }

    @Test
    @DisplayName("each hold counts its own cap")
    void secondHold_startsItsOwnTime() throws Exception {
        holdQuickly(ALPHA);
        pass(CAP_MS);
        holdQuickly(ALPHA);
        pass(CAP_MS);

        endRun(ALPHA);

        assertEquals(List.of("key_down 49", "key_down 49", "key_up"), calls);
    }
}
