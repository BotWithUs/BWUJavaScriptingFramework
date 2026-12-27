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
import java.util.Set;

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
 * <p>One lock covers each call together with the record of it, so the recorded owner is
 * always that of the latest hold the agent accepted. Both verbs are answered at once,
 * so it is held briefly. A record can outlive its hold (the cap, lost focus, a
 * replaced pipe); that is harmless, as the next accepted hold replaces it and the
 * agent answers a needless {@code key_up} with {@code false}.</p>
 */
final class KeyHoldBinding {

    private static final Logger log = LoggerFactory.getLogger(KeyHoldBinding.class);

    static final String KEY_DOWN = "key_down";
    static final String KEY_UP = "key_up";
    private static final int MIN_HOLD_MS = 1;

    private final RpcClient rpc;
    private final OwnerTags tags;
    private final Object lock = new Object();
    /** Who made the latest accepted hold; {@code null} when none is outstanding. Guarded by {@link #lock}. */
    private String holder;
    /** Owners whose run ended; they may not hold until they run again. Guarded by {@link #lock}. */
    private final Set<String> closed = new HashSet<>();
    /** The run each owner last opened. Guarded by {@link #lock}. */
    private final Map<String, Long> runs = new HashMap<>();

    KeyHoldBinding(RpcClient rpc, OwnerTags tags) {
        this.rpc = rpc;
        this.tags = tags;
    }

    /** See {@link KeyboardAPI#holdKey(int, int)}. */
    KeyResult holdKey(int virtualKey, int maxHoldMs) {
        KeyboardBinding.checkRange("virtualKey", virtualKey, 0, KeyboardAPI.MAX_VIRTUAL_KEY);
        KeyboardBinding.checkRange("maxHoldMs", maxHoldMs, MIN_HOLD_MS, KeyboardAPI.MAX_KEY_DOWN_MS);
        String owner = tags.owner();
        refuseRevokedScript();
        synchronized (lock) {
            // Checked under the lock the release takes, so a hold is either refused
            // here or recorded before the release looks for it.
            if (closed.contains(owner) || tags.isRevoked(owner)) {
                throw new IllegalStateException("holdKey: the run of " + owner + " has ended");
            }
            try {
                Map<String, Object> reply =
                        rpc.callSync(KEY_DOWN, Map.of("vk", virtualKey, "max_hold_ms", maxHoldMs));
                if (!getBool(reply, "held")) {
                    return KeyResult.NOT_SENT;
                }
            } catch (RpcRemoteException e) {
                return KeyboardBinding.refusal(e);
            }
            holder = owner;
            return KeyResult.SENT;
        }
    }

    /** See {@link KeyboardAPI#releaseKey()}. */
    boolean releaseKey() {
        String owner = tags.owner();
        refuseRevokedScript();
        synchronized (lock) {
            if (holder != null && !holder.equals(owner)) {
                return false;
            }
            return sendKeyUp();
        }
    }

    /** Makes {@code run} the owner's current run and lets it hold keys again. */
    void openOwner(String owner, long run) {
        synchronized (lock) {
            runs.put(owner, run);
            closed.remove(owner);
        }
    }

    /**
     * {@link #releaseOwner(String)} for one run: does nothing when a newer run of the
     * owner has opened since, so a lingering old run cannot release its replacement's key.
     */
    void releaseOwner(String owner, long run) {
        synchronized (lock) {
            Long current = runs.get(owner);
            if (current == null || current == run) {
                releaseOwner(owner);
            }
        }
    }

    /**
     * Refuses {@code owner}'s later holds and releases the key if the hold is its own.
     * Sends nothing otherwise, and never throws for a failed call: it runs in cleanup
     * paths, and the agent's own cap still ends the hold.
     */
    void releaseOwner(String owner) {
        synchronized (lock) {
            closed.add(owner);
            if (!owner.equals(holder)) {
                return;
            }
            try {
                boolean wasDown = tags.asHost(this::sendKeyUp);
                log.debug("Released the key held by {}: wasDown={}", owner, wasDown);
            } catch (RuntimeException e) {
                log.warn("Could not release the key held by {}; the agent releases it at its cap: {}",
                        owner, e.getMessage());
            }
        }
    }

    /** {@code key_up}, forgetting the holder once the agent has answered. Call with {@link #lock} held. */
    private boolean sendKeyUp() {
        boolean released = getBool(rpc.callSync(KEY_UP, Map.of()), "released");
        holder = null;
        return released;
    }

    /**
     * Turns a revoked script away before the lock: the gate parks it first, and parked
     * inside the RPC call it would hold up every other owner.
     */
    private void refuseRevokedScript() {
        ScriptGate gate = tags.gate().get();
        if (gate != null) {
            gate.checkCaller();
        }
    }
}
