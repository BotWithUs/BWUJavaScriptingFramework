package com.botwithus.bot.core.impl;

import com.botwithus.bot.api.isc.MessageBus;
import com.botwithus.bot.api.isc.ScriptMessage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.function.Consumer;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * A subscription is taken off the shared bus once and then forgotten. A scope that kept it
 * would take it off again at the next release, and would grow with every subscription.
 */
class ScopedMessageBusReleaseTest {

    private static final String CHANNEL = "ch";

    private final MessageBus shared = mock(MessageBus.class);
    private final ScopedMessageBus scoped = new ScopedMessageBus(shared);
    private final Consumer<ScriptMessage> handler = message -> { };

    private void assertTakenOffOnce() {
        verify(shared, times(1)).unsubscribe(eq(CHANNEL), any());
    }

    @Test
    @DisplayName("a released subscription is not kept")
    void release_forgetsTheSubscription() {
        scoped.subscribe(CHANNEL, handler);

        scoped.unsubscribeAll();
        scoped.unsubscribeAll();

        assertTakenOffOnce();
    }

    @Test
    @DisplayName("a subscription the script took off itself is not kept")
    void unsubscribe_forgetsTheSubscription() {
        scoped.subscribe(CHANNEL, handler);

        scoped.unsubscribe(CHANNEL, handler);
        scoped.unsubscribeAll();

        assertTakenOffOnce();
    }
}
