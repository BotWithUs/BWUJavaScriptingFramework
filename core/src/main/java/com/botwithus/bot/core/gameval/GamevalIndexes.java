package com.botwithus.bot.core.gameval;

import com.botwithus.bot.api.gameval.GamevalIndex;
import com.botwithus.bot.core.cache.CacheHandles;
import com.botwithus.bot.core.cache.CacheOpening;
import com.botwithus.bot.core.cache.CacheSource;
import com.botwithus.bot.core.cache.NoLocalCacheException;
import com.botwithus.bot.core.util.NativeCache;
import com.botwithus.bot.core.util.NativeFolders;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Objects;
import java.util.Optional;
import java.util.function.LongFunction;
import java.util.function.Supplier;

/**
 * The gameval indexes a host with several clients reads: one per game cache
 * directory, shared by every client that plays from it, so a client's names come
 * from the same install as its ids. Directories are told apart as
 * {@link CacheHandles} does it.
 *
 * <p>A client whose cache cannot be found or opened, or has no names in it, reads
 * the shipped index. All such clients share one, opened once, and nothing about
 * them is remembered: the next connection looks for its cache again. The beta client
 * with no cache is the exception: it reads no names, because the shipped index is the
 * live game's and an id can mean something else in the beta game.</p>
 *
 * <p>When an override is configured it is the one index for every client, and no
 * client's cache is looked for.</p>
 *
 * <p>Safe for use by several threads. {@link #forClient} never waits for a build;
 * see {@link HostGamevals}.</p>
 */
public final class GamevalIndexes implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(GamevalIndexes.class);

    private final Supplier<Optional<GamevalIndex>> configuredOverride;
    private final CacheHandles<GamevalIndex> ownIndexes;
    private final Supplier<GamevalIndex> shippedOpener;
    /** The override once opened; guarded by {@code this}. */
    private Optional<GamevalIndex> override = Optional.empty();
    /** The shared shipped index once a client needed it; guarded by {@code this}. */
    private Optional<GamevalIndex> fallback = Optional.empty();

    /**
     * @param configuredOverride opens the override's index when one is configured, else empty
     * @param sourceOfClient     decides the cache of the client with the given pid
     * @param ownOpener          opens the index for a cache directory, throwing when that
     *                           cache has no names to offer
     * @param shippedOpener      opens the shipped index, never throwing
     */
    public GamevalIndexes(Supplier<Optional<GamevalIndex>> configuredOverride,
                          LongFunction<CacheSource> sourceOfClient,
                          CacheOpening.LocalOpener<GamevalIndex> ownOpener,
                          Supplier<GamevalIndex> shippedOpener) {
        this.configuredOverride = Objects.requireNonNull(configuredOverride, "configuredOverride");
        this.ownIndexes = new CacheHandles<>(sourceOfClient, ownOpener);
        this.shippedOpener = Objects.requireNonNull(shippedOpener, "shippedOpener");
    }

    /** The indexes as a host reads and builds them, under {@code ~/.botwithus/native/}. */
    public static GamevalIndexes forHost(LongFunction<CacheSource> sourceOfClient) {
        return new GamevalIndexes(HostGamevals::configuredOverride, sourceOfClient,
                directory -> own(HostGamevals.reading(NxtCacheGamevalSource.forResolver(
                        () -> new CacheSource.LocalDirectory(directory, false)))),
                () -> HostGamevals.openShipped(NativeFolders.current().locateOrHome(
                        NativeCache.GAMEVAL_DB_NAME), SqliteGamevalIndex::open));
    }

    /** The index {@code host} opens for its cache, for use as an {@code ownOpener}. */
    static GamevalIndex own(HostGamevals host) throws IOException {
        return host.openOwn().orElseThrow(() -> new IOException("its game cache offers no gameval names"));
    }

    /**
     * The index for the client running as {@code clientPid}. Never null and never
     * throws: with no index deployed at all, every lookup comes back empty.
     */
    public synchronized GamevalIndex forClient(long clientPid) {
        if (override.isEmpty()) {
            override = configuredOverride.get();
        }
        return override.orElseGet(() -> ownOrShipped(clientPid));
    }

    private GamevalIndex ownOrShipped(long clientPid) {
        try {
            return ownIndexes.forClient(clientPid);
        } catch (NoLocalCacheException e) {
            // The reason is left to whoever opens this client's cache handle, which reports it.
            if (e.isBetaClient()) {
                log.info("gameval: the client running as {} is the beta client and has no game cache to read "
                        + "names from; it reads none until it connects again, because the shipped index is "
                        + "the live game's", clientPid);
                return GamevalIndex.empty();
            }
            log.info("gameval: the client running as {} has no game cache to read names from; it reads the "
                    + "shipped index until it connects again", clientPid);
        } catch (IOException | RuntimeException e) {
            log.info("gameval: the client running as {} reads the shipped index until it connects again: {}",
                    clientPid, e.getMessage());
        }
        GamevalIndex shipped = fallback.orElseGet(shippedOpener);
        fallback = Optional.of(shipped);
        return shipped;
    }

    /**
     * Closes every index, whether or not its background build has finished; a build that
     * finishes later is not installed. A client connecting afterwards opens them again.
     */
    @Override
    public synchronized void close() {
        ownIndexes.drain().forEach(GamevalIndex::close);
        fallback.ifPresent(GamevalIndex::close);
        override.ifPresent(GamevalIndex::close);
        fallback = Optional.empty();
        override = Optional.empty();
    }
}
