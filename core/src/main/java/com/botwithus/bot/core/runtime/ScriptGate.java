package com.botwithus.bot.core.runtime;

import com.botwithus.bot.api.runtime.ScriptRevokedException;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Decides, for the calling thread, whether the script it belongs to is still
 * allowed to act on the game.
 *
 * <p>One gate per connection, shared by that connection's {@link ScriptRuntime}
 * and its {@code RpcClient}. The runtime tags each script thread on entry; the
 * RPC client asks the gate before every call and throws
 * {@link ScriptRevokedException} once that script has been revoked. Because all
 * three {@code callSync*} methods funnel through a single path, that is one
 * check covering the whole game-facing surface — no need to wrap the ~100-method
 * {@code GameAPI} interface.</p>
 *
 * <p>The tag is carried by an {@link InheritableThreadLocal}, so a thread the
 * script spawns is covered too. That is what catches the walk executor
 * ({@code ww-executor-<nanos>}, started from the script's own thread inside
 * {@code GameAPIImpl.walkWorldPathAsync}), which would otherwise keep issuing
 * {@code queue_action} calls long after the script that started it had stopped.</p>
 *
 * <p>Note this is deliberately an <em>instance</em>, not a static holder: the
 * thread-local lives on the gate object, so per-connection state stays per
 * connection and no process-global mutable state is introduced.</p>
 */
public final class ScriptGate {

    private final InheritableThreadLocal<String> currentScript = new InheritableThreadLocal<>();
    /**
     * Set while the calling thread is lent to a script by {@link #runLent}. Not
     * inheritable: a thread the script spawns from there is the script's own.
     */
    private final ThreadLocal<Lending> lent = new ThreadLocal<>();
    private final Set<String> revoked = ConcurrentHashMap.newKeySet();

    /** One loan of a thread, counting the calls refused in it. Only that thread uses it. */
    private static final class Lending {
        private int refusals;

        /** Counts a refusal; whether it is still among those that do not wait. */
        private boolean isRefusedAtOnce() {
            refusals++;
            return refusals <= LENT_FREE_REFUSALS;
        }
    }

    public ScriptGate() {}

    /** Tags the calling thread — and any thread it later spawns — as belonging to {@code scriptName}. */
    public void enter(String scriptName) {
        currentScript.set(scriptName);
    }

    /** Clears the calling thread's tag. */
    public void exit() {
        currentScript.remove();
    }

    /**
     * Runs {@code action} with the calling thread tagged as {@code scriptName}, for a
     * callback of that script on a thread that is not its own. The thread's previous tag,
     * or none, is put back afterwards, also when {@code action} throws.
     */
    public void runAs(String scriptName, Runnable action) {
        String previous = currentScript.get();
        currentScript.set(scriptName);
        try {
            action.run();
        } finally {
            if (previous != null) {
                currentScript.set(previous);
            } else {
                currentScript.remove();
            }
        }
    }

    /**
     * {@link #runAs} for a thread that others wait for, such as the event pump: while it
     * is lent, a call refused because {@code scriptName} is revoked is refused at once,
     * without the wait {@link #checkCaller} otherwise makes. After {@value #LENT_FREE_REFUSALS}
     * refusals each further one waits {@value #LENT_THROTTLE_MS} ms, so that code which
     * retries forever does not take a whole core. A thread that is already the script's own
     * is not lent and keeps the full wait; one that is lent already stays in the same loan.
     */
    public void runLent(String scriptName, Runnable action) {
        if (lent.get() != null || scriptName.equals(currentScript.get())) {
            runAs(scriptName, action);
            return;
        }
        lent.set(new Lending());
        try {
            runAs(scriptName, action);
        } finally {
            lent.remove();
        }
    }

    /** The script the calling thread belongs to, or {@code null} for host threads. */
    public String current() {
        return currentScript.get();
    }

    /**
     * Withdraws {@code scriptName}'s access to the game. Permanent for the life
     * of the connection: a revoked script's thread can't be killed, so it must
     * never be trusted again, and the runner refuses to restart under the same
     * name ({@link ScriptRunner#start()} guards on terminal liveness).
     */
    public void revoke(String scriptName) {
        revoked.add(scriptName);
    }

    /**
     * Whether {@code scriptName}'s access has already been withdrawn.
     *
     * <p>A read-only view of the same set {@link #checkCaller()} consults, for
     * the one case that has to act on another script's revocation rather than
     * its own: reclaiming a per-connection resource a revoked script is still
     * nominally holding. A revoked script's thread cannot be killed, so nothing
     * that script owns will ever be released by the script itself.</p>
     */
    public boolean isRevoked(String scriptName) {
        return scriptName != null && revoked.contains(scriptName);
    }

    /**
     * How long a revoked caller is parked before its call is rejected.
     *
     * <p>Not politeness — throttling. A revoked script that swallows the
     * exception retries immediately, and the most common script shape,
     * {@code try { api.doThing(); sleep(n); } catch (Exception e) {}}, never
     * reaches its own sleep because the throw happens first. Without a brake
     * here that becomes an unbounded retry loop: measured at a full core burned
     * continuously, almost all of it in {@code fillInStackTrace}. Parking the
     * caller bounds a revoked script to a few rejected calls per second no
     * matter how it handles (or ignores) the exception. A script that lets the
     * exception propagate is unaffected — it is exiting anyway.</p>
     */
    private static final long REVOKED_THROTTLE_MS = 250L;
    /** Refusals in one loan of a thread that do not wait; see {@link #runLent}. */
    static final int LENT_FREE_REFUSALS = 100;
    /** The wait before each refusal after those. */
    static final long LENT_THROTTLE_MS = 10L;

    /**
     * Throws if the calling thread belongs to a revoked script. Called on the
     * RPC path; host threads (no tag) always pass.
     *
     * <p>Parks a revoked caller briefly before throwing — see
     * {@link #REVOKED_THROTTLE_MS}. Safe to block here: this runs before the
     * pipe lock is taken, so a revoked script cannot delay a healthy one. On a
     * thread that is only lent to the script ({@link #runLent}) it does not wait at
     * first, and then only briefly, because others wait for that thread.</p>
     */
    public void checkCaller() {
        String script = currentScript.get();
        if (script == null || !revoked.contains(script)) {
            return;
        }
        Lending loan = lent.get();
        if (loan != null && loan.isRefusedAtOnce()) {
            throw new ScriptRevokedException(script);
        }
        try {
            Thread.sleep(loan != null ? LENT_THROTTLE_MS : REVOKED_THROTTLE_MS);
        } catch (InterruptedException e) {
            // Preserve the flag for whatever the script does next; the
            // revocation still stands and is thrown below either way.
            Thread.currentThread().interrupt();
        }
        throw new ScriptRevokedException(script);
    }
}
