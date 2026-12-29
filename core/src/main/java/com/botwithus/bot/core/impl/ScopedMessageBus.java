package com.botwithus.bot.core.impl;

import com.botwithus.bot.api.isc.MessageBus;
import com.botwithus.bot.api.isc.ScriptMessage;
import com.botwithus.bot.core.runtime.ScriptCaller;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Per-script view of a connection's {@link MessageBus} that remembers what the
 * script subscribed to, so the runtime can take it all back off again when the
 * script stops — the ISC counterpart of {@link ScopedEventBus}.
 *
 * <p>Without this, a stopped script keeps handling ISC traffic forever:
 * {@code MessageBusImpl} keeps handlers in a shared per-channel list and
 * {@link MessageBus#unsubscribe} needs the exact {@code Consumer} reference
 * back, which a script that subscribed with a lambda cannot produce. The
 * handler then outlives the script that registered it and can still drive the
 * game.</p>
 *
 * <p>This class needs one thing {@code ScopedEventBus} does not. The event bus
 * dispatches inline on the event-pump thread, so dropping the subscription is
 * enough; the message bus dispatches on a <em>fresh virtual thread per handler
 * per message</em>, so a delivery picked up microseconds before teardown can
 * still be waiting to run after it. Every handler is therefore registered
 * behind a gate that checks its own subscription is still live when the message
 * reaches it, not only at subscribe time.</p>
 *
 * <p>The gate is best-effort by construction: it rejects a delivery that has
 * not yet entered the script's handler, but a handler already executing runs to
 * completion. Narrowing the window is the whole of what is on offer — nothing
 * short of cancelling the thread could close it, and that is the escalation
 * path the watchdog owns.</p>
 *
 * <p>A handler runs as the script that subscribed it ({@link ScriptCaller}). The
 * thread a message is delivered on starts out tagged as the script that published
 * it, so without this a handler would act as the sender.</p>
 *
 * <p>Release covers the outbound direction too: after it, a leftover thread
 * belonging to the stopped script can no longer publish, respond, or reach into
 * the shared bus's subscriber lists. {@code onStop()} runs before release, so a
 * script can still say goodbye on its way out.</p>
 *
 * <p>Release lasts until the script is started again. A restart without a reload
 * keeps the context the script was registered with, so {@link #openForRun} opens
 * the same scope for the new run. No subscription of an earlier run comes back, not
 * even for a message already picked up for it, and an earlier run that ends late
 * closes nothing of the new one. Calls are not told apart by run, though: a thread
 * an earlier run left behind can publish and subscribe again once the script has
 * been restarted, and what it subscribes is released with the new run.</p>
 *
 * <p>Scoped only onto {@code BotScript} contexts. A {@code ManagementScript}
 * still receives the connection's raw bus, so this class does not contain one.</p>
 *
 * <p>Delegates every call to the shared bus while running — this only adds
 * bookkeeping, so scripts see identical behaviour until they stop.</p>
 */
public final class ScopedMessageBus implements MessageBus {

    private final MessageBus delegate;
    private final ScriptCaller caller;
    /**
     * One entry per live subscription. A list rather than a map keyed by handler
     * because the bus permits the same handler on several channels — and the same
     * handler twice on one channel — and each of those registrations needs its own
     * undo. Subscriptions per script are a handful, so the linear scan in
     * {@link #unsubscribe} is cheaper than the bookkeeping to avoid it.
     */
    private final List<Registration> registrations = new ArrayList<>();
    /** Guards {@link #registrations} and orders subscribe against {@link #unsubscribeAll}. */
    private final Object lock = new Object();
    /**
     * The run the scope is open for, {@code null} while it is released. Each run has an
     * object of its own, so the close of an earlier run is not taken for the current
     * one's. Open from the start, for a scope used without a runner. Written under
     * {@link #lock}.
     */
    private volatile Object openRun = new Object();

    /**
     * A live subscription: the {@code handler} the script passed in, and the
     * {@code gated} wrapper actually registered with the shared bus. Unsubscribing
     * has to hand back the wrapper, since that is what the delegate holds.
     * {@code isLive} is what the wrapper checks, and is never set again once cleared.
     */
    private record Registration(String channel, Consumer<ScriptMessage> handler,
                                Consumer<ScriptMessage> gated, AtomicBoolean isLive) {}

    /** A scope whose handlers run on the delivery thread as it comes, attributed to nobody. */
    public ScopedMessageBus(MessageBus delegate) {
        this(delegate, ScriptCaller.NONE);
    }

    /** A scope whose handlers run as {@code caller}'s script. */
    public ScopedMessageBus(MessageBus delegate, ScriptCaller caller) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.caller = Objects.requireNonNull(caller, "caller");
    }

    @Override
    public void subscribe(String channel, Consumer<ScriptMessage> handler) {
        if (channel == null || handler == null) {
            return;
        }
        AtomicBoolean isLive = new AtomicBoolean(true);
        Consumer<ScriptMessage> gated = message -> {
            if (!isLive.get() || caller.isRevoked()) {
                return;
            }
            caller.run(() -> handler.accept(message));
        };
        // Registering under the same lock unsubscribeAll holds gives the two a
        // total order: a subscribe either lands before release and is undone by
        // it, or finds no open run and never reaches the shared bus at all.
        synchronized (lock) {
            if (openRun == null) {
                return;
            }
            registrations.add(new Registration(channel, handler, gated, isLive));
            delegate.subscribe(channel, gated);
        }
    }

    /**
     * Removes a subscription this scope made. Deliberately does nothing for a
     * handler it did not register: the shared bus holds gated wrappers, so
     * forwarding a raw handler reference could only ever hit another script's
     * subscription.
     */
    @Override
    public void unsubscribe(String channel, Consumer<ScriptMessage> handler) {
        if (openRun == null || channel == null || handler == null) {
            return;
        }
        synchronized (lock) {
            for (int i = 0; i < registrations.size(); i++) {
                Registration candidate = registrations.get(i);
                if (channel.equals(candidate.channel()) && candidate.handler().equals(handler)) {
                    registrations.remove(i);
                    undo(candidate);
                    return;
                }
            }
        }
    }

    @Override
    public void publish(String channel, String sender, Object payload) {
        if (openRun == null) {
            return;
        }
        delegate.publish(channel, sender, payload);
    }

    @Override
    public CompletableFuture<ScriptMessage> request(String channel, String sender, Object payload,
                                                    long timeoutMs) {
        if (openRun == null) {
            return CompletableFuture.failedFuture(new IllegalStateException(
                    "ISC request from a stopped script on '" + channel + "'"));
        }
        return delegate.request(channel, sender, payload, timeoutMs);
    }

    @Override
    public void respond(String requestId, String channel, String sender, Object payload) {
        if (openRun == null) {
            return;
        }
        delegate.respond(requestId, channel, sender, payload);
    }

    /**
     * Opens the scope for a new run of the script. Called by the runner before any of the
     * script's code runs. What an earlier run still had subscribed, if it has not ended
     * yet, is released first.
     *
     * @return closes the scope at the end of that run, as {@link #unsubscribeAll} does;
     *         does nothing once a later run has opened it
     */
    public Runnable openForRun() {
        Object run = new Object();
        synchronized (lock) {
            unsubscribeAll();
            openRun = run;
        }
        return () -> closeRun(run);
    }

    /**
     * Removes every subscription this script made and closes the scope until the
     * next {@link #openForRun}, so a delivery not yet handed to its handler, and any
     * call from a thread the script left behind, becomes a no-op. Safe to call more
     * than once.
     */
    public void unsubscribeAll() {
        synchronized (lock) {
            openRun = null;
            registrations.forEach(this::undo);
            registrations.clear();
        }
    }

    private void closeRun(Object run) {
        synchronized (lock) {
            if (openRun == run) {
                unsubscribeAll();
            }
        }
    }

    private void undo(Registration registration) {
        registration.isLive().set(false);
        delegate.unsubscribe(registration.channel(), registration.gated());
    }
}
