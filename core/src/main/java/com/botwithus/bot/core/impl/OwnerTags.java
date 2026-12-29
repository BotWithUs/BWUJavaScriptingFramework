package com.botwithus.bot.core.impl;

import com.botwithus.bot.core.runtime.ManagementCallerTag;
import com.botwithus.bot.core.runtime.ScriptGate;

import java.util.function.Supplier;

/**
 * Who the calling thread acts for on one connection: a script, a management script
 * or the host. Shared by the bindings that keep per-owner agent state, because the
 * agent sees one pipe for all of them.
 *
 * @param gate          the connection's gate, or a supplier of {@code null} when none is wired
 * @param managementTag the process-wide management tag, or a supplier of {@code null}
 * @param hostOwner     the owner name of host code
 */
record OwnerTags(Supplier<ScriptGate> gate, Supplier<ManagementCallerTag> managementTag, String hostOwner) {

    /** The caller: a script, else a management script, else the host. */
    String owner() {
        ScriptGate scriptGate = gate.get();
        String script = scriptGate != null ? scriptGate.current() : null;
        if (script != null) {
            return script;
        }
        ManagementCallerTag tag = managementTag.get();
        String management = tag != null ? tag.current() : null;
        return management != null ? management : hostOwner;
    }

    /** Whether the watchdog revoked {@code owner}: a script on this connection's gate, or a management run. */
    boolean isRevoked(String owner) {
        ScriptGate scriptGate = gate.get();
        ManagementCallerTag tag = managementTag.get();
        return (scriptGate != null && scriptGate.isRevoked(owner)) || (tag != null && tag.isRevoked(owner));
    }

    /**
     * Runs {@code action} with the calling thread untagged, so the gate treats its
     * calls as the host's: never parked, never refused for a revoked script.
     */
    <T> T asHost(Supplier<T> action) {
        ScriptGate scriptGate = gate.get();
        ManagementCallerTag tag = managementTag.get();
        String script = scriptGate != null ? scriptGate.current() : null;
        String management = tag != null ? tag.current() : null;
        clearTags(scriptGate, tag);
        try {
            return action.get();
        } finally {
            if (script != null) {
                scriptGate.enter(script);
            }
            if (management != null) {
                tag.enter(management);
            }
        }
    }

    private static void clearTags(ScriptGate scriptGate, ManagementCallerTag tag) {
        if (scriptGate != null) {
            scriptGate.exit();
        }
        if (tag != null) {
            tag.exit();
        }
    }
}
