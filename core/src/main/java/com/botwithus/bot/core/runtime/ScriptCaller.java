package com.botwithus.bot.core.runtime;

import java.util.function.Supplier;

/**
 * Runs one script's callbacks as that script, on whatever thread they arrive.
 *
 * <p>A listener the script registered is called on a host thread, or on the thread of
 * whichever script published. Untagged, what it does would be recorded as the host's:
 * a key it holds or plugin UI it makes would not be released when the script stops, and
 * its walks would carry the host's authority. Tagged as the publisher, it would be that
 * script's.</p>
 *
 * <p>Only the {@link ScriptGate} tag is set. A management tag the thread may carry does
 * not matter, because a script tag is always looked at first.</p>
 *
 * @param gate   the connection's gate; a supplier, since it can be installed after the
 *               script is registered. It may supply {@code null}: then nothing is tagged
 * @param script the script's name, as its own thread is tagged
 */
public record ScriptCaller(Supplier<ScriptGate> gate, String script) {

    /** Tags nothing: callbacks nobody attributed to a script. */
    public static final ScriptCaller NONE = new ScriptCaller(() -> null, "");

    /** Whether the script's access to the game was withdrawn; its callbacks need not run any more. */
    public boolean isRevoked() {
        ScriptGate current = gate.get();
        return current != null && current.isRevoked(script);
    }

    /** Runs {@code callback} as the script, on a thread nobody else waits for. */
    public void run(Runnable callback) {
        ScriptGate current = gate.get();
        if (current == null) {
            callback.run();
        } else {
            current.runAs(script, callback);
        }
    }

    /** Runs {@code callback} as the script, on a thread it shares with others; see {@link ScriptGate#runLent}. */
    public void runShared(Runnable callback) {
        ScriptGate current = gate.get();
        if (current == null) {
            callback.run();
        } else {
            current.runLent(script, callback);
        }
    }
}
