package com.botwithus.bot.core.gameval;

import com.botwithus.bot.api.gameval.GamevalIndex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * The background half of {@link HostGamevals}: builds the index the local game cache
 * needs and swaps it in, trying again later when that does not work.
 *
 * <p>A build is refused while the game is part-way through updating its cache, and that
 * passes. So a failed try is followed by a wait and another one, until the waits run out.
 * <b>Every try after the first starts over</b>: it opens the cache anew, because an open
 * handle keeps the table of contents it loaded, and decides again, because the cache may be
 * on another version by then and another host may have published its file. Nothing is held
 * during a wait: no cache handle and no build lock.</p>
 *
 * <p>Closing the target index ends a wait at once, and no build starts afterwards. A
 * build already running finishes and is published, but not installed.</p>
 */
final class GamevalRefresh {

    private static final Logger log = LoggerFactory.getLogger(GamevalRefresh.class);

    /** Why a try did not end with the right names in place. */
    private record Failure(String reason, boolean isWorthRetrying) {

        /** A cause that can pass while the host runs. */
        static Optional<Failure> passing(String reason) {
            // Every build has another temp name; without it a reason that repeats is recognisable.
            return Optional.of(new Failure(LocalGamevalStore.withoutBuildNames(reason), true));
        }

        /** A cause that stays until the host restarts, such as a library with no builder. */
        static Optional<Failure> lasting(String reason) {
            return Optional.of(new Failure(reason, false));
        }
    }

    /** One try. Empty when there is nothing left to do: the names are in place, or the index is closed. */
    @FunctionalInterface
    private interface Try {
        Optional<Failure> run() throws IOException, InterruptedException;
    }

    private final Path shippedDb;
    private final LocalGamevalStore store;
    private final GamevalSourceOpener opener;
    private final Function<Path, GamevalIndex> indexOpener;
    private final HostGamevals.PeerWait peerWait;
    private final List<Duration> retryWaits;

    /** As {@link HostGamevals}, whose parameters these are. */
    GamevalRefresh(Path shippedDb, LocalGamevalStore store, GamevalSourceOpener opener,
                   Function<Path, GamevalIndex> indexOpener, HostGamevals.PeerWait peerWait,
                   List<Duration> retryWaits) {
        this.shippedDb = Objects.requireNonNull(shippedDb, "shippedDb");
        this.store = Objects.requireNonNull(store, "store");
        this.opener = Objects.requireNonNull(opener, "opener");
        this.indexOpener = Objects.requireNonNull(indexOpener, "indexOpener");
        this.peerWait = Objects.requireNonNull(peerWait, "peerWait");
        this.retryWaits = List.copyOf(retryWaits);
    }

    /**
     * Builds {@code version} from {@code source}, which this closes, and swaps it into
     * {@code target}; then keeps trying as the class comment says. Returns once the names
     * are in place, the target is closed or the waits have run out.
     */
    void run(int version, GamevalCacheSource source, SwappableGamevalIndex target) {
        try {
            keepTrying(version, source, target);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void keepTrying(int version, GamevalCacheSource first, SwappableGamevalIndex target)
            throws InterruptedException {
        Set<String> reported = new HashSet<>();
        Optional<Failure> failure = attempt(() -> {
            try (first) {
                return build(version, first, target);
            }
        });
        for (Duration wait : retryWaits) {
            if (target.isClosed() || failure.filter(Failure::isWorthRetrying).isEmpty()) {
                break;
            }
            reportRetry(failure.get().reason(), wait, reported);
            if (target.awaitClose(wait)) {
                return;
            }
            failure = attempt(() -> startOver(target));
        }
        if (!target.isClosed()) {
            failure.ifPresent(last -> reportEnd(last.reason(), reported));
        }
    }

    /** Runs one try, turning whatever it throws into the reason it failed. */
    private static Optional<Failure> attempt(Try once) throws InterruptedException {
        try {
            return once.run();
        } catch (LinkageError | UnsupportedOperationException e) {
            return Failure.lasting(e.toString());
        } catch (IOException e) {
            return Failure.passing(e.toString());
        } catch (RuntimeException e) {
            return Failure.passing(Objects.requireNonNullElseGet(e.getMessage(), e::toString));
        }
    }

    /** A try after the first: a newly opened cache and a new decision. */
    private Optional<Failure> startOver(SwappableGamevalIndex target) throws IOException, InterruptedException {
        return switch (opener.open()) {
            case GamevalSourceOpener.Opening.Unavailable unavailable -> Failure.passing(unavailable.reason());
            case GamevalSourceOpener.Opening.Opened opened -> {
                try (GamevalCacheSource source = opened.source()) {
                    yield decideAgain(source, target);
                }
            }
        };
    }

    private Optional<Failure> decideAgain(GamevalCacheSource source, SwappableGamevalIndex target)
            throws IOException, InterruptedException {
        GamevalPlan plan = GamevalPlan.decide(HostGamevals.probeOpened(source), store::published,
                this::shippedVersion);
        return switch (plan) {
            case GamevalPlan.UseShipped unanswered -> Failure.passing(unanswered.reason());
            case GamevalPlan.UseShippedCurrent current -> {
                // Opened anew: the launcher may have installed the file since the target opened it.
                install(indexOpener.apply(shippedDb), shippedDb, current.version(), target);
                yield Optional.empty();
            }
            case GamevalPlan.UseLocal local -> useOrRebuild(local, source, target);
            case GamevalPlan.BuildThenSwap build -> build(build.version(), source, target);
        };
    }

    /** The shipped file's version, or empty when it cannot be read; the first look reported that. */
    private Optional<String> shippedVersion() {
        if (!Files.isRegularFile(shippedDb)) {
            return Optional.empty();
        }
        try (GamevalIndex shipped = indexOpener.apply(shippedDb)) {
            return shipped.meta(HostGamevals.INDEX_VERSION_KEY);
        } catch (RuntimeException e) {
            log.debug("gameval: the shipped index at {} still does not open: {}", shippedDb, e.toString());
            return Optional.empty();
        }
    }

    /** Reads the published file, or rebuilds it when it will not open. */
    private Optional<Failure> useOrRebuild(GamevalPlan.UseLocal local, GamevalCacheSource source,
                                           SwappableGamevalIndex target) throws IOException, InterruptedException {
        try {
            installPublished(local.file(), local.version(), target);
            return Optional.empty();
        } catch (RuntimeException e) {
            log.debug("gameval: the local build {} would not open ({}); rebuilding it", local.file(), e.toString());
            LocalGamevalStore.deleteQuietly(local.file());
            return build(local.version(), source, target);
        }
    }

    private Optional<Failure> build(int version, GamevalCacheSource source, SwappableGamevalIndex target)
            throws IOException, InterruptedException {
        store.sweep(version);
        Optional<Path> file = buildInTurn(version, source, target);
        if (file.isPresent()) {
            installPublished(file.get(), version, target);
            return Optional.empty();
        }
        return target.isClosed() ? Optional.empty()
                : Failure.passing("another build was still running after " + peerWait.total().toSeconds() + " s");
    }

    private void installPublished(Path file, int version, SwappableGamevalIndex target) {
        store.markUsed(file);
        install(indexOpener.apply(file), file, version, target);
    }

    private static void install(GamevalIndex index, Path file, int version, SwappableGamevalIndex target) {
        if (target.swapTo(index)) {
            log.info("gameval: now reading {} (index_version {})", file, version);
        }
    }

    /**
     * The published file for {@code version}, built here unless a peer publishes it
     * first. Whoever holds the lock may be building another install's version, so
     * waiting means trying for the lock again, not only looking for the file.
     *
     * @return empty when the lock stayed taken for all of {@link HostGamevals.PeerWait#total()},
     *         or {@code target} was closed before a build could start
     */
    private Optional<Path> buildInTurn(int version, GamevalCacheSource source, SwappableGamevalIndex target)
            throws IOException, InterruptedException {
        long started = System.nanoTime();
        Optional<Path> file = buildIfUnlocked(version, source, target);
        if (file.isEmpty()) {
            log.debug("gameval: another build is running; waiting up to {} s for a turn to build "
                    + "index_version {}", peerWait.total().toSeconds(), version);
        }
        while (file.isEmpty() && System.nanoTime() - started < peerWait.total().toNanos()
                && !target.awaitClose(peerWait.poll())) {
            file = buildIfUnlocked(version, source, target);
        }
        return file;
    }

    /**
     * One look: the file if it is published, else a build, else empty because the lock is
     * taken or {@code target} is closed.
     */
    private Optional<Path> buildIfUnlocked(int version, GamevalCacheSource source, SwappableGamevalIndex target)
            throws IOException {
        Optional<LocalGamevalStore.BuildLock> lock = store.tryLockForBuild();
        if (lock.isEmpty()) {
            return store.published(version);
        }
        LocalGamevalStore.BuildLock held = lock.get();
        try {
            // Checked under the lock: a peer may have published since the decision to
            // build, and a second build would be wasted.
            Optional<Path> existing = store.published(version);
            if (existing.isPresent() || target.isClosed()) {
                return existing;
            }
            return Optional.of(buildAndPublish(version, source));
        } finally {
            held.close();
        }
    }

    private Path buildAndPublish(int version, GamevalCacheSource source) throws IOException {
        Path temp = store.newBuildPath();
        long started = System.nanoTime();
        try {
            source.build(temp);
            Path published = store.publish(temp, version);
            log.info("gameval: built index_version {} from the local game cache in {} ms", version,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            return published;
        } finally {
            // Gone already when it was published.
            LocalGamevalStore.deleteQuietly(temp);
        }
    }

    /** A warning the first time a reason comes up, so a refusal that repeats for hours is one line. */
    private static void reportRetry(String reason, Duration wait, Set<String> reported) {
        String message = "gameval: could not bring the names up to date with the local game cache; keeping the "
                + "current ones and trying again in {} min: {}";
        if (reported.add(reason)) {
            log.warn(message, wait.toMinutes(), reason);
        } else {
            log.debug(message, wait.toMinutes(), reason);
        }
    }

    private static void reportEnd(String reason, Set<String> reported) {
        String message = "gameval: giving up on newer names until the host restarts; keeping the current ones: {}";
        if (reported.add(reason)) {
            log.warn(message, reason);
        } else {
            log.info(message, reason);
        }
    }
}
