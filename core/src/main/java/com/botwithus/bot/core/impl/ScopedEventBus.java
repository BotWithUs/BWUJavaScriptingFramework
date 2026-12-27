package com.botwithus.bot.core.impl;

import com.botwithus.bot.api.event.EventBus;
import com.botwithus.bot.api.event.GameEvent;
import com.botwithus.bot.core.runtime.ScriptCaller;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Per-script view of a connection's {@link EventBus} that remembers what the
 * script subscribed to, so the runtime can take it all back off again when the
 * script stops, and that runs the script's listeners as the script.
 *
 * <p>Without the first, a stopped script keeps receiving events forever:
 * {@code EventBusImpl} dispatches inline on the event-pump thread and
 * {@link EventBus#unsubscribe} needs the exact {@code Consumer} reference back,
 * which a script that subscribed with a lambda cannot produce. The listener then
 * outlives the script that registered it and can still drive the game.</p>
 *
 * <p>Without the second, a listener acts as whoever published: the host on the pump
 * thread, or another script that published inline. See {@link ScriptCaller}.</p>
 *
 * <p>A revoked script's listeners are not called any more, and one that throws because
 * its script was stopped or revoked meanwhile does not cost the listeners after it the
 * event. Everything else reaches the publisher as on the shared bus, also from a listener
 * that unsubscribed itself first.</p>
 *
 * <p>Usable again after {@link #unsubscribeAll}: a script that is restarted keeps the
 * context it was registered with.</p>
 */
public final class ScopedEventBus implements EventBus {

    private static final Logger log = LoggerFactory.getLogger(ScopedEventBus.class);

    private final EventBus delegate;
    private final ScriptCaller caller;
    /**
     * One entry per live subscription, oldest first. A list, because the shared bus
     * permits one listener on several event types, and twice on one.
     */
    private final List<Registration> registrations = new ArrayList<>();
    /** Guards {@link #registrations}, and keeps each change to it in step with the shared bus. */
    private final Object lock = new Object();
    /** How often the script was stopped, to tell whether that happened while a listener ran. */
    private final AtomicInteger stops = new AtomicInteger();

    /**
     * A live subscription. {@code undo} is captured at {@code subscribe} while {@code T}
     * is still in scope; it hands the shared bus back the wrapper it holds, which an
     * unchecked cast would otherwise be needed for.
     */
    private record Registration(Class<?> eventType, Consumer<?> listener, Runnable undo) { }

    /** A scope whose listeners run on whatever thread publishes, attributed to nobody. */
    public ScopedEventBus(EventBus delegate) {
        this(delegate, ScriptCaller.NONE);
    }

    /** A scope whose listeners run as {@code caller}'s script. */
    public ScopedEventBus(EventBus delegate, ScriptCaller caller) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.caller = Objects.requireNonNull(caller, "caller");
    }

    @Override
    public <T extends GameEvent> void subscribe(Class<T> eventType, Consumer<T> listener) {
        Objects.requireNonNull(eventType, "eventType");
        Objects.requireNonNull(listener, "listener");
        AtomicBoolean isLive = new AtomicBoolean(true);
        Consumer<T> delivered = event -> deliver(isLive, () -> listener.accept(event));
        Runnable undo = () -> {
            isLive.set(false);
            delegate.unsubscribe(eventType, delivered);
        };
        synchronized (lock) {
            registrations.add(new Registration(eventType, listener, undo));
            delegate.subscribe(eventType, delivered);
        }
    }

    /** Removes the oldest matching subscription, as the shared bus does. */
    @Override
    public <T extends GameEvent> void unsubscribe(Class<T> eventType, Consumer<T> listener) {
        synchronized (lock) {
            for (int i = 0; i < registrations.size(); i++) {
                Registration candidate = registrations.get(i);
                if (candidate.eventType().equals(eventType) && candidate.listener().equals(listener)) {
                    registrations.remove(i);
                    candidate.undo().run();
                    return;
                }
            }
        }
    }

    @Override
    public void publish(GameEvent event) {
        delegate.publish(event);
    }

    /**
     * Removes every subscription this script made. Called from the runner's
     * cleanup, and safe to call more than once.
     */
    public void unsubscribeAll() {
        synchronized (lock) {
            registrations.forEach(registration -> registration.undo().run());
            registrations.clear();
            stops.incrementAndGet();
        }
    }

    private void deliver(AtomicBoolean isLive, Runnable call) {
        int stopsBefore = stops.get();
        if (!isLive.get() || caller.isRevoked()) {
            return;
        }
        try {
            caller.runShared(call);
        } catch (RuntimeException e) {
            if (stops.get() == stopsBefore && !caller.isRevoked()) {
                throw e;
            }
            log.warn("Event listener of {} threw after its script was stopped or revoked: {}",
                    caller.script(), e.toString());
        }
    }
}
