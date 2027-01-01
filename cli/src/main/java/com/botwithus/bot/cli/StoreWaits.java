package com.botwithus.bot.cli;

import com.botwithus.bot.core.sdn.StoreRestorer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Starts the scripts auto-start wants on each connection, and keeps wanting those not
 * found for as long as the launcher may still deliver this PC's Store scripts.
 *
 * <p>There is one {@link StoreWait} per {@link Connection} object, so a reconnect under
 * the same pipe name starts afresh. It lasts until the connection leaves the host, to
 * remember what its user was told; its names go sooner, once each has been started, by
 * auto-start or by the user, or once nothing is left that could bring it. A missing
 * name cannot be matched to a pending catalogue id, since only a delivered script says
 * what it is called, so any pending id keeps every missing name waiting.
 *
 * <p>Thread-safe. No lock is held while scripts are loaded, started or reported.
 */
final class StoreWaits {

    private static final Logger log = LoggerFactory.getLogger(StoreWaits.class);

    /** Starts what it can find on a connection. */
    @FunctionalInterface
    interface Starter {

        /** Starts each of {@code names} found, and returns those that were not, in order. */
        List<String> start(Connection conn, List<String> names, String displayName);
    }

    private final CliContext ctx;
    private final Starter starter;
    /** One listener object for the life of the host, so adding it to the restorer again does nothing. */
    private final StoreRestorer.SettleListener onSettled = this::storeSettled;
    /** By identity. Guarded by itself. */
    private final Map<Connection, StoreWait> waits = new IdentityHashMap<>();

    StoreWaits(CliContext ctx, Starter starter) {
        this.ctx = ctx;
        this.starter = starter;
    }

    /**
     * Starts {@code names} on {@code conn}. Those not found replace whatever the
     * connection was waiting for, or are reported when nothing could bring them.
     */
    void startOrWait(Connection conn, List<String> names, String displayName) {
        // Listening and wanting both come before looking: a restore landing in between finds the wait.
        ctx.storeRestorer().ifPresent(restorer -> restorer.addSettleListener(onSettled));
        StoreWait wait;
        synchronized (waits) {
            wait = waits.computeIfAbsent(conn, ignored -> new StoreWait());
        }
        wait.replace(names, displayName);
        if (!ctx.getConnections().contains(conn)) {
            // It closed before the wait was in place, so its close could not end it.
            forget(conn);
            return;
        }
        work(wait, conn, true);
    }

    /** {@code conn} wants nothing any more; it is still connected. */
    void clear(Connection conn) {
        find(conn).ifPresent(StoreWait::clear);
    }

    /** {@code conn} no longer waits for {@code name}: it was started there, by anyone, or is not wanted any more. */
    void drop(Connection conn, String name) {
        find(conn).ifPresent(wait -> wait.drop(name));
    }

    /** {@code conn} has left the host. */
    void forget(Connection conn) {
        Optional<StoreWait> removed;
        synchronized (waits) {
            removed = Optional.ofNullable(waits.remove(conn));
        }
        removed.ifPresent(StoreWait::clear);
    }

    /** Every script on {@code conn} was asked to stop; see {@link #isStartable}. */
    void noteStopAll(Connection conn) {
        find(conn).ifPresent(StoreWait::noteStopAll);
    }

    /** The names {@code conn} wants now. */
    List<String> wanted(Connection conn) {
        return find(conn).map(StoreWait::wanted).orElse(List.of());
    }

    /** Whether {@code conn} wants {@code name} now. */
    boolean isWanted(Connection conn, String name) {
        return find(conn).filter(wait -> wait.isWanted(name)).isPresent();
    }

    /**
     * Whether {@code conn} wants {@code name} now and nobody has stopped all its scripts
     * since it did. Asked after its pipe recovered; a look after a restore goes by
     * {@link #isWanted} alone.
     */
    boolean isStartable(Connection conn, String name) {
        return find(conn).filter(wait -> wait.isStartable(name)).isPresent();
    }

    /** Whether all scripts on {@code conn} were stopped since auto-start last began there. */
    boolean isStoppedAll(Connection conn) {
        return find(conn).filter(StoreWait::isStoppedAll).isPresent();
    }

    /** The names {@code conn} wants that the Store may still bring. */
    List<String> awaited(Connection conn) {
        return find(conn).map(StoreWait::awaited).orElse(List.of());
    }

    private Optional<StoreWait> find(Connection conn) {
        synchronized (waits) {
            return Optional.ofNullable(waits.get(conn));
        }
    }

    /**
     * A restore settled. One that delivered something is worth another look on every
     * waiting connection; after any other, the user is told why. A connection whose
     * pipe is down at the moment keeps its wait, for its recovery
     * ({@link AutoStartManager#onPipeRecovered}) or the next restore.
     */
    private void storeSettled(boolean isAnyRestored) {
        Map<Connection, StoreWait> waiting;
        synchronized (waits) {
            waiting = new IdentityHashMap<>(waits);
        }
        waiting.forEach((conn, wait) -> {
            try {
                if (conn.isAlive()) {
                    work(wait, conn, isAnyRestored);
                }
            } catch (RuntimeException e) {
                // One client's failure must not cost the others their scripts.
                log.warn("Auto-start after a Store restore failed on {}", conn.getName(), e);
            }
        });
    }

    /**
     * Works on {@code wait} until nothing more is due, unless another thread already is.
     *
     * <p>A round that throws does not cost a call that arrived meanwhile its own round.
     * Each such call earns one, so a starter that always throws still ends here. The
     * first failure is thrown once the claim is released.
     */
    private void work(StoreWait wait, Connection conn, boolean isLookDue) {
        if (!wait.claim()) {
            return;
        }
        RuntimeException failure = null;
        boolean isReleased = false;
        try {
            boolean isLook = isLookDue;
            while (!isReleased) {
                try {
                    settleRound(wait, conn, isLook);
                } catch (RuntimeException e) {
                    failure = firstOf(failure, e);
                }
                isReleased = wait.releaseUnlessDue();
                isLook = true;
            }
        } finally {
            if (!isReleased) {
                // An Error: nothing more is tried here, but the wait must stay usable.
                wait.abandonClaim();
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    /** Goes round until no script arrived during the look; the look after the last arrival is final. */
    private void settleRound(StoreWait wait, Connection conn, boolean isLook) {
        boolean isSettled = round(wait, conn, isLook);
        while (!isSettled) {
            isSettled = round(wait, conn, true);
        }
    }

    private static RuntimeException firstOf(RuntimeException first, RuntimeException next) {
        if (first == null) {
            return next;
        }
        if (first != next) {
            first.addSuppressed(next);
        }
        return first;
    }

    /**
     * Looks for the wanted names, then tells the user about those still missing.
     *
     * <p>Whether more may come is read <em>before</em> looking. A script goes on the
     * shelf before its id stops being pending, so a look made after nothing was pending
     * has seen everything, and only such a look may say a name will not come.
     *
     * @return false when the last script arrived during the look, which must be made again
     */
    private boolean round(StoreWait wait, Connection conn, boolean isLook) {
        Optional<StoreRestorer> hope = ctx.storeRestorer().filter(StoreRestorer::isMoreToCome);
        StoreWait.Round round = wait.begin(hope.isPresent());
        List<String> missing = round.names();
        if (missing.isEmpty()) {
            return true;
        }
        if (isLook || hope.isEmpty()) {
            missing = starter.start(conn, round.names(), round.displayName());
            wait.narrow(round, missing);
        }
        if (hope.isEmpty()) {
            reportNotFound(wait.tellOnce(round, StoreWait.Notice.NOT_FOUND, missing), "");
            wait.narrow(round, List.of());
            return true;
        }
        if (!hope.get().isMoreToCome()) {
            return false;
        }
        reportStillMissing(wait, round, missing, hope.get());
        return true;
    }

    private void reportStillMissing(StoreWait wait, StoreWait.Round round, List<String> missing,
                                    StoreRestorer restorer) {
        if (!restorer.isAwaited()) {
            reportNotFound(wait.tellOnce(round, StoreWait.Notice.NOT_FOUND_YET, missing),
                    " It will start if the launcher delivers it later.");
            return;
        }
        List<String> untold = wait.tellOnce(round, StoreWait.Notice.WAITING, missing);
        if (!untold.isEmpty()) {
            ctx.out().println("[AutoStart] Waiting for the launcher to deliver this PC's Store scripts before "
                    + "starting " + String.join(", ", untold) + " for " + round.displayName() + ".");
        }
    }

    /** @param later what the line adds when a later restore could still bring the script; blank otherwise */
    private void reportNotFound(List<String> names, String later) {
        String why = ctx.storeRestorer().flatMap(StoreRestorer::lastFailure)
                .map(reason -> " (Store scripts could not be delivered again: " + reason + ")")
                .orElse("");
        for (String name : names) {
            ctx.out().println("[AutoStart] Script not found: " + name + why + "." + later);
        }
    }
}
