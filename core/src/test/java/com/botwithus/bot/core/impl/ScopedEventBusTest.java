package com.botwithus.bot.core.impl;

import com.botwithus.bot.api.event.ChatMessageEvent;
import com.botwithus.bot.api.event.GameEvent;
import com.botwithus.bot.api.event.TickEvent;
import com.botwithus.bot.api.runtime.ScriptRevokedException;
import com.botwithus.bot.core.rpc.RpcClient;
import com.botwithus.bot.core.runtime.ScriptCaller;
import com.botwithus.bot.core.runtime.ScriptGate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** The timeout is for a delivery that never returns; it needs a thread of its own to end a lock wait. */
@Timeout(value = 3, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ScopedEventBusTest {

    private static GameEvent anyEvent() {
        return new ChatMessageEvent(null);
    }

    @Test
    @DisplayName("subscriptions work exactly as on the shared bus while running")
    void delegatesWhileRunning() {
        EventBusImpl shared = new EventBusImpl();
        ScopedEventBus scoped = new ScopedEventBus(shared);
        AtomicInteger seen = new AtomicInteger();

        scoped.subscribe(ChatMessageEvent.class, e -> seen.incrementAndGet());
        shared.publish(anyEvent());

        assertEquals(1, seen.get());
    }

    @Test
    @DisplayName("unsubscribeAll drops listeners the script registered as lambdas")
    void unsubscribeAllRemovesLambdaListeners() {
        // The point of the class: EventBus.unsubscribe needs the exact Consumer
        // back, which a script that subscribed with a lambda cannot produce. Its
        // listeners would otherwise keep firing on the event-pump thread — and
        // keep driving the game — long after the script stopped.
        EventBusImpl shared = new EventBusImpl();
        ScopedEventBus scoped = new ScopedEventBus(shared);
        AtomicInteger seen = new AtomicInteger();

        scoped.subscribe(ChatMessageEvent.class, e -> seen.incrementAndGet());
        scoped.subscribe(ChatMessageEvent.class, e -> seen.incrementAndGet());
        shared.publish(anyEvent());
        assertEquals(2, seen.get());

        scoped.unsubscribeAll();
        shared.publish(anyEvent());

        assertEquals(2, seen.get(), "no listener should fire after unsubscribeAll");
    }

    @Test
    @DisplayName("unsubscribeAll leaves another script's listeners alone")
    void unsubscribeAllIsScopedToItsOwnScript() {
        EventBusImpl shared = new EventBusImpl();
        ScopedEventBus mine = new ScopedEventBus(shared);
        ScopedEventBus theirs = new ScopedEventBus(shared);
        AtomicInteger myHits = new AtomicInteger();
        AtomicInteger theirHits = new AtomicInteger();

        mine.subscribe(ChatMessageEvent.class, e -> myHits.incrementAndGet());
        theirs.subscribe(ChatMessageEvent.class, e -> theirHits.incrementAndGet());

        mine.unsubscribeAll();
        shared.publish(anyEvent());

        assertEquals(0, myHits.get(), "stopping one script must silence its own listeners");
        assertEquals(1, theirHits.get(), "…and must not silence a sibling script's");
    }

    @Test
    @DisplayName("unsubscribeAll is safe to call twice")
    void unsubscribeAllIsIdempotent() {
        EventBusImpl shared = new EventBusImpl();
        ScopedEventBus scoped = new ScopedEventBus(shared);
        Consumer<ChatMessageEvent> listener = e -> { };
        scoped.subscribe(ChatMessageEvent.class, listener);

        scoped.unsubscribeAll();
        scoped.unsubscribeAll();

        assertEquals(0, shared.getSubscriptionInfo().getOrDefault("ChatMessageEvent", 0));
    }

    @Test
    @DisplayName("unsubscribe with the script's own listener removes one subscription of that type only")
    void unsubscribe_ofAListenerUsedSeveralTimes_removesOne() {
        EventBusImpl shared = new EventBusImpl();
        ScopedEventBus scoped = new ScopedEventBus(shared);
        AtomicInteger ticks = new AtomicInteger();
        ReusedListener listener = new ReusedListener();
        Consumer<TickEvent> tick = e -> ticks.incrementAndGet();
        listener.subscribeTo(scoped, ChatMessageEvent.class);
        listener.subscribeTo(scoped, ChatMessageEvent.class);
        listener.subscribeTo(scoped, TickEvent.class);
        scoped.subscribe(TickEvent.class, tick);

        listener.unsubscribeFrom(scoped, ChatMessageEvent.class);
        shared.publish(anyEvent());
        assertEquals(1, listener.seen.get(), "one of the two chat subscriptions is left");
        listener.unsubscribeFrom(scoped, ChatMessageEvent.class);
        listener.unsubscribeFrom(scoped, ChatMessageEvent.class);
        shared.publish(anyEvent());
        assertEquals(1, listener.seen.get(), "no chat subscription is left");
        shared.publish(new TickEvent(1));
        assertEquals(2, listener.seen.get(), "the tick subscription is untouched");
        assertEquals(1, ticks.get());

        scoped.unsubscribeAll();
        assertEquals(0, shared.getSubscriptionInfo().size());
    }

    /** One listener object, equal to itself however often it is subscribed and to whichever type. */
    private static final class ReusedListener {
        private final AtomicInteger seen = new AtomicInteger();

        private record Shared<T extends GameEvent>(AtomicInteger seen) implements Consumer<T> {
            @Override
            public void accept(T event) {
                seen.incrementAndGet();
            }
        }

        <T extends GameEvent> void subscribeTo(ScopedEventBus bus, Class<T> type) {
            bus.subscribe(type, new Shared<>(seen));
        }

        <T extends GameEvent> void unsubscribeFrom(ScopedEventBus bus, Class<T> type) {
            bus.unsubscribe(type, new Shared<>(seen));
        }
    }

    @Test
    @DisplayName("a script that is started again can subscribe again")
    void subscribe_afterUnsubscribeAll_works() {
        EventBusImpl shared = new EventBusImpl();
        ScopedEventBus scoped = new ScopedEventBus(shared);
        AtomicInteger seen = new AtomicInteger();
        scoped.unsubscribeAll();

        scoped.subscribe(ChatMessageEvent.class, e -> seen.incrementAndGet());
        shared.publish(anyEvent());

        assertEquals(1, seen.get());
    }

    /** A listener acts as the script that subscribed it, whoever publishes. */
    @Nested
    class RunAsTheScript {

        private static final String ALPHA = "Alpha";
        private static final String BETA = "Beta";
        /** Refused calls in one listener; at the gate's normal wait they would take ten seconds. */
        private static final int REFUSED_CALLS = 40;
        private static final long WAITED_MS = 5_000L;
        private static final long NANOS_PER_MS = 1_000_000L;

        private final ScriptGate gate = new ScriptGate();
        private final EventBusImpl shared = new EventBusImpl();
        private final ScopedEventBus alpha = new ScopedEventBus(shared, new ScriptCaller(() -> gate, ALPHA));
        private final ScopedEventBus beta = new ScopedEventBus(shared, new ScriptCaller(() -> gate, BETA));
        private final List<String> tags = new ArrayList<>();

        private void recordTags() {
            alpha.subscribe(ChatMessageEvent.class, e -> tags.add(gate.current()));
            beta.subscribe(ChatMessageEvent.class, e -> tags.add(gate.current()));
        }

        @Test
        @DisplayName("on the pump thread, which stays the host's")
        void fromTheHost() {
            recordTags();

            shared.publish(anyEvent());

            assertEquals(List.of(ALPHA, BETA), tags);
            assertNull(gate.current());
        }

        @Test
        @DisplayName("when a script publishes inline from its own thread, which stays that script's")
        void fromAnotherScript() {
            recordTags();
            gate.enter(BETA);

            beta.publish(anyEvent());

            assertEquals(List.of(ALPHA, BETA), tags);
            assertEquals(BETA, gate.current());
        }

        @Test
        @DisplayName("also when a listener publishes in turn")
        void nested() {
            beta.subscribe(TickEvent.class, e -> tags.add(gate.current()));
            alpha.subscribe(ChatMessageEvent.class, e -> {
                alpha.publish(new TickEvent(1));
                tags.add(gate.current());
            });

            shared.publish(anyEvent());

            assertEquals(Arrays.asList(BETA, ALPHA), tags);
            assertNull(gate.current());
        }

        @Test
        @DisplayName("and the tag is put back when it throws, which the publisher still sees")
        void whenItThrows() {
            alpha.subscribe(ChatMessageEvent.class, e -> {
                throw new IllegalStateException("script bug");
            });
            assertThrows(IllegalStateException.class, () -> shared.publish(anyEvent()));
            assertNull(gate.current());

            gate.enter(BETA);
            assertThrows(IllegalStateException.class, () -> shared.publish(anyEvent()));
            assertEquals(BETA, gate.current());
        }

        @Test
        @DisplayName("so a walk it starts is the script's own, not one with the host's authority")
        void walksAsTheScript() {
            GameAPIImpl api = new GameAPIImpl(mock(RpcClient.class));
            api.setScriptGate(gate);
            alpha.subscribe(ChatMessageEvent.class, e -> tags.add(api.callerOwner()));

            shared.publish(anyEvent());

            assertEquals(List.of(ALPHA), tags);
        }

        @Test
        @DisplayName("and not at all once the script is revoked")
        void notOnceRevoked() {
            recordTags();
            gate.revoke(ALPHA);

            shared.publish(anyEvent());

            assertEquals(List.of(BETA), tags);
        }

        @Test
        @DisplayName("a listener whose script is revoked while it runs does not cost the next one the event")
        void revokedWhileRunning_theNextListenerStillHears() {
            alpha.subscribe(ChatMessageEvent.class, e -> {
                gate.revoke(ALPHA);
                gate.checkCaller();
            });
            beta.subscribe(ChatMessageEvent.class, e -> tags.add(gate.current()));

            assertDoesNotThrow(() -> shared.publish(anyEvent()));

            assertEquals(List.of(BETA), tags);
        }

        @Test
        @DisplayName("nor does one that keeps retrying refused calls hold the pump up at each")
        void revokedWhileRunning_refusedCallsDoNotWait() {
            AtomicInteger refused = new AtomicInteger();
            alpha.subscribe(ChatMessageEvent.class, e -> {
                gate.revoke(ALPHA);
                for (int i = 0; i < REFUSED_CALLS; i++) {
                    try {
                        gate.checkCaller();
                    } catch (ScriptRevokedException _) {
                        refused.incrementAndGet();
                    }
                }
            });

            long start = System.nanoTime();
            shared.publish(anyEvent());
            long tookMs = (System.nanoTime() - start) / NANOS_PER_MS;

            assertEquals(REFUSED_CALLS, refused.get());
            assertTrue(tookMs < WAITED_MS, "took " + tookMs + " ms");
        }

        @Test
        @DisplayName("a listener that throws because its script stopped meanwhile does not cost the next one the event")
        void stoppedWhileRunning_theNextListenerStillHears() {
            alpha.subscribe(ChatMessageEvent.class, e -> {
                alpha.unsubscribeAll();
                throw new IllegalStateException("holdKey: the run has ended");
            });
            beta.subscribe(ChatMessageEvent.class, e -> tags.add(gate.current()));

            assertDoesNotThrow(() -> shared.publish(anyEvent()));

            assertEquals(List.of(BETA), tags);
        }

        @Test
        @DisplayName("a listener that unsubscribes itself and then throws belongs to a running script; the publisher sees it")
        void unsubscribedItself_thePublisherStillSeesTheException() {
            AtomicReference<Consumer<ChatMessageEvent>> self = new AtomicReference<>();
            self.set(e -> {
                alpha.unsubscribe(ChatMessageEvent.class, self.get());
                throw new IllegalStateException("script bug");
            });
            alpha.subscribe(ChatMessageEvent.class, self.get());

            assertThrows(IllegalStateException.class, () -> shared.publish(anyEvent()));
        }

        @Test
        @DisplayName("a delivery that reaches the listener after unsubscribeAll is dropped")
        void inFlightAfterUnsubscribeAll_isDropped() {
            beta.subscribe(ChatMessageEvent.class, e -> alpha.unsubscribeAll());
            alpha.subscribe(ChatMessageEvent.class, e -> tags.add(gate.current()));

            shared.publish(anyEvent());

            assertEquals(List.of(), tags);
        }
    }
}
