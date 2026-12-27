package com.botwithus.bot.core.impl;

import com.botwithus.bot.api.domain.KeyboardAPI;
import com.botwithus.bot.api.input.KeyResult;
import com.botwithus.bot.core.rpc.RpcClient;
import com.botwithus.bot.core.rpc.RpcRemoteException;
import com.botwithus.bot.core.runtime.ScriptGate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import static com.botwithus.bot.core.impl.MapHelper.getBool;

/**
 * {@link KeyboardAPI#holdKey} and {@link KeyboardAPI#releaseKey}: {@code key_down}
 * and {@code key_up} on the pipe, and which owner the hold belongs to.
 *
 * <p>The agent ties a hold to a pipe connection, and every script on a client shares
 * one, so {@code key_up} from any script would end any other's hold. The owner is
 * therefore recorded here: only it can release the key, and its hold is released when
 * its run ends ({@link #releaseOwner}).</p>
 *
 * <p><b>Two locks.</b> {@link #calls} is held across each {@code key_down} and
 * {@code key_up} together with the record of it, so the recorded hold is always the
 * latest one the agent accepted, and a {@code key_up} meant for one hold cannot reach
 * the agent after a newer one. It can be held for as long as the pipe is busy.
 * {@link #state} guards the records themselves and is never held across a call. An
 * owner with no hold takes only that one when its run starts or ends, so it never waits
 * for another owner's call. {@code calls} is always taken before {@code state}.</p>
 *
 * <p>Whoever waited for {@code calls} checks again afterwards that its run is still the
 * current one, or that the hold it came to release is still the recorded one. A hold
 * whose run ends while the agent is answering is released by the thread that made it.</p>
 *
 * <p><b>When a hold runs out.</b> The key comes up by itself at its cap, and nothing says
 * so. The record is forgotten {@value #FORGET_MARGIN_MS} ms after that, so an owner whose
 * hold ran out does not wait for {@code calls} either. The cap is counted from the agent's
 * answer, which it gives after the key went down: a key still down is always on record.
 * A hold that ended sooner (lost focus, a replaced pipe) stays on record until then; that
 * is harmless, as the agent answers a needless {@code key_up} with {@code false}.</p>
 */
final class KeyHoldBinding {

    private static final Logger log = LoggerFactory.getLogger(KeyHoldBinding.class);

    static final String KEY_DOWN = "key_down";
    static final String KEY_UP = "key_up";
    private static final int MIN_HOLD_MS = 1;
    /** How long after its cap a hold stays on record, for an agent that is late to end it. */
    static final long FORGET_MARGIN_MS = 2_000L;

    /**
     * One {@code key_down}, sent or accepted, by {@code owner} in its run {@code run}
     * ({@code null} for an owner that opens none, as the host). The number tells an owner's
     * holds apart, so a release that had to wait cannot end a later hold of the same owner.
     */
    private record Hold(String owner, Long run, long number, int maxHoldMs) { }

    private final RpcClient rpc;
    private final OwnerTags tags;
    private final LongSupplier nanoClock;
    /** Orders the agent calls. See the class comment. */
    private final Object calls = new Object();
    /** Guards every field below; never held across an agent call. */
    private final Object state = new Object();
    /** The latest accepted hold; {@code null} when none is outstanding. Read it with {@link #recorded}. */
    private Hold held;
    /** When {@link #held} is forgotten, on {@link #nanoClock}. */
    private long forgetAtNanos;
    /** The hold the agent is being asked for now, or {@code null}. */
    private Hold pending;
    /** The number of the latest hold asked for. */
    private long lastNumber;
    /** Owners whose run ended; they may not hold until they run again. */
    private final Set<String> closed = new HashSet<>();
    /** The run each owner last opened. */
    private final Map<String, Long> runs = new HashMap<>();

    /** @param nanoClock a monotonic clock, as {@link System#nanoTime} */
    KeyHoldBinding(RpcClient rpc, OwnerTags tags, LongSupplier nanoClock) {
        this.rpc = rpc;
        this.tags = tags;
        this.nanoClock = nanoClock;
    }

    /** See {@link KeyboardAPI#holdKey(int, int)}. */
    KeyResult holdKey(int virtualKey, int maxHoldMs) {
        KeyboardBinding.checkRange("virtualKey", virtualKey, 0, KeyboardAPI.MAX_VIRTUAL_KEY);
        KeyboardBinding.checkRange("maxHoldMs", maxHoldMs, MIN_HOLD_MS, KeyboardAPI.MAX_KEY_DOWN_MS);
        String owner = tags.owner();
        refuseRevokedScript();
        Long run = currentRun(owner);
        synchronized (calls) {
            Hold hold = begin(owner, run, maxHoldMs);
            boolean isDown = false;
            boolean isOver;
            try {
                isDown = getBool(rpc.callSync(KEY_DOWN, Map.of("vk", virtualKey, "max_hold_ms", maxHoldMs)), "held");
            } catch (RpcRemoteException e) {
                return KeyboardBinding.refusal(e);
            } finally {
                isOver = settle(hold, isDown);
            }
            if (!isDown) {
                return KeyResult.NOT_SENT;
            }
            if (isOver) {
                releaseAsHost(hold);
                throw ended(owner);
            }
            return KeyResult.SENT;
        }
    }

    /** See {@link KeyboardAPI#releaseKey()}. */
    boolean releaseKey() {
        String owner = tags.owner();
        refuseRevokedScript();
        Long run;
        synchronized (state) {
            if (isAnothersKey(owner)) {
                return false;
            }
            run = runs.get(owner);
        }
        synchronized (calls) {
            synchronized (state) {
                // Checked again after the wait: the key may be another owner's by now,
                // or that of the run which replaced this caller's.
                if (isAnothersKey(owner) || !Objects.equals(run, runs.get(owner))) {
                    return false;
                }
            }
            return sendKeyUp();
        }
    }

    /** Makes {@code run} the owner's current run and lets it hold keys again. */
    void openOwner(String owner, long run) {
        synchronized (state) {
            runs.put(owner, run);
            closed.remove(owner);
        }
    }

    /**
     * {@link #releaseOwner(String)} for one run. When a newer run of the owner has opened
     * since, the owner stays open and only a key {@code run} itself still holds is
     * released, so a lingering old run cannot release its replacement's key.
     */
    void releaseOwner(String owner, long run) {
        Hold hold;
        synchronized (state) {
            Long current = runs.get(owner);
            if (current == null || current == run) {
                hold = close(owner);
            } else {
                Hold own = holdOf(owner);
                hold = own != null && Objects.equals(own.run(), run) ? own : null;
            }
        }
        release(hold);
    }

    /**
     * Refuses {@code owner}'s later holds and releases the key if the hold is its own.
     * Sends nothing and waits for nobody otherwise, and never throws for a failed call: it
     * runs in cleanup paths, and the agent's own cap still ends the hold. A hold still
     * being asked for is released by the thread asking, once the agent has answered.
     */
    void releaseOwner(String owner) {
        Hold hold;
        synchronized (state) {
            hold = close(owner);
        }
        release(hold);
    }

    /** Closes {@code owner}; returns its hold, or {@code null}. Call with {@link #state} held. */
    private Hold close(String owner) {
        closed.add(owner);
        return holdOf(owner);
    }

    /** The hold on record, forgetting one that has run out. Call with {@link #state} held. */
    private Hold recorded() {
        if (held != null && nanoClock.getAsLong() - forgetAtNanos >= 0) {
            held = null;
        }
        return held;
    }

    /** The hold on record if it is {@code owner}'s, or {@code null}. Call with {@link #state} held. */
    private Hold holdOf(String owner) {
        Hold hold = recorded();
        return hold != null && hold.owner().equals(owner) ? hold : null;
    }

    /** Releases {@code hold} unless it has been released or replaced since. */
    private void release(Hold hold) {
        if (hold == null) {
            return;
        }
        synchronized (calls) {
            synchronized (state) {
                if (!hold.equals(recorded())) {
                    return;
                }
            }
            releaseAsHost(hold);
        }
    }

    /** Call with {@link #calls} held. */
    private void releaseAsHost(Hold hold) {
        try {
            boolean wasDown = tags.asHost(this::sendKeyUp);
            log.debug("Released the key held by {}: wasDown={}", hold.owner(), wasDown);
        } catch (RuntimeException e) {
            log.warn("Could not release the key held by {}; the agent releases it at its cap: {}",
                    hold.owner(), e.getMessage());
        }
    }

    private Long currentRun(String owner) {
        synchronized (state) {
            return runs.get(owner);
        }
    }

    /** Records that the agent is about to be asked, or refuses a caller whose run is over. */
    private Hold begin(String owner, Long run, int maxHoldMs) {
        synchronized (state) {
            if (isOver(owner, run)) {
                throw ended(owner);
            }
            lastNumber++;
            pending = new Hold(owner, run, lastNumber, maxHoldMs);
            return pending;
        }
    }

    /**
     * Records the agent's answer to {@code hold}.
     *
     * @return whether its owner's run ended meanwhile, so that nobody else will release it
     */
    private boolean settle(Hold hold, boolean isDown) {
        synchronized (state) {
            pending = null;
            if (isDown) {
                held = hold;
                forgetAtNanos = nanoClock.getAsLong()
                        + TimeUnit.MILLISECONDS.toNanos(hold.maxHoldMs() + FORGET_MARGIN_MS);
            }
            return isOver(hold.owner(), hold.run());
        }
    }

    /** Whether {@code owner}'s run {@code run} has ended or been replaced. Call with {@link #state} held. */
    private boolean isOver(String owner, Long run) {
        return closed.contains(owner) || tags.isRevoked(owner) || !Objects.equals(run, runs.get(owner));
    }

    /**
     * Whether there is a hold, down or being asked for, and none of them is
     * {@code owner}'s. Call with {@link #state} held.
     */
    private boolean isAnothersKey(String owner) {
        Hold hold = recorded();
        boolean isHeldHere = hold != null && hold.owner().equals(owner);
        boolean isPendingHere = pending != null && pending.owner().equals(owner);
        return (hold != null || pending != null) && !isHeldHere && !isPendingHere;
    }

    private static IllegalStateException ended(String owner) {
        return new IllegalStateException("holdKey: the run of " + owner + " has ended");
    }

    /** {@code key_up}, forgetting the hold once the agent has answered. Call with {@link #calls} held. */
    private boolean sendKeyUp() {
        boolean released = getBool(rpc.callSync(KEY_UP, Map.of()), "released");
        synchronized (state) {
            held = null;
        }
        return released;
    }

    /**
     * Turns a revoked script away before the locks: the gate parks it first, and parked
     * inside the RPC call it would hold up every owner that holds or wants a key.
     */
    private void refuseRevokedScript() {
        ScriptGate gate = tags.gate().get();
        if (gate != null) {
            gate.checkCaller();
        }
    }
}
