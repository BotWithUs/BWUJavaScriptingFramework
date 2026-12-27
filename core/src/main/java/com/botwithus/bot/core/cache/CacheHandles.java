package com.botwithus.bot.core.cache;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongFunction;

/**
 * The cache handles a host with several clients holds open: one per game cache
 * directory, shared by every client that plays from it.
 *
 * <p>Each client's cache is resolved from its own pid, so clients on different
 * installs (a live and a beta client, say) each read their own cache, while
 * several accounts on one install share a handle instead of opening it again.</p>
 *
 * <p><b>Only a successful open is remembered.</b> A client whose cache could not
 * be found or opened gets the failure, and the next call resolves and tries
 * again.</p>
 *
 * <p><b>Handles stay open until the owner {@linkplain #drain() drains} them</b>, if
 * it ever does. They are not closed when a client disconnects, because scripts and
 * other clients may still be reading; their number is bounded by the installs the
 * clients run from.</p>
 *
 * <p>Generic over the handle type, with the local open passed in, for the same
 * reason as {@link CacheOpening}: it is testable without {@code NXTCache.dll}.
 * Safe for use by several threads.</p>
 *
 * @param <T> the handle type
 */
public final class CacheHandles<T> {

    private static final Logger log = LoggerFactory.getLogger(CacheHandles.class);

    private final LongFunction<CacheSource> sourceOfClient;
    private final CacheOpening.LocalOpener<T> opener;
    /** Open handles by {@link #keyOf key}; guarded by itself, held across an open so each runs once. */
    private final Map<Path, T> handles = new HashMap<>();

    /**
     * @param sourceOfClient decides the cache of the client with the given pid
     * @param opener         opens a directory's cache, never returning {@code null}
     */
    public CacheHandles(LongFunction<CacheSource> sourceOfClient, CacheOpening.LocalOpener<T> opener) {
        this.sourceOfClient = Objects.requireNonNull(sourceOfClient, "sourceOfClient");
        this.opener = Objects.requireNonNull(opener, "opener");
    }

    /**
     * The handle on the cache of the client running as {@code clientPid}, opened
     * now unless a client on the same directory already opened it.
     *
     * @throws NoLocalCacheException when that client has no local cache
     * @throws IOException           when the cache cannot be opened
     */
    public T forClient(long clientPid) throws IOException {
        CacheSource source = sourceOfClient.apply(clientPid);
        return switch (source) {
            case CacheSource.LocalDirectory local -> reuseOrOpen(local);
            case CacheSource.Unavailable unavailable -> CacheOpening.open(unavailable, opener);
        };
    }

    /**
     * Forgets every open handle and returns them, for the caller to close. An open
     * under way finishes first and is included; the next {@link #forClient} opens anew.
     */
    public List<T> drain() {
        synchronized (handles) {
            List<T> open = List.copyOf(handles.values());
            handles.clear();
            return open;
        }
    }

    private T reuseOrOpen(CacheSource.LocalDirectory local) throws IOException {
        Path key = keyOf(local.directory());
        synchronized (handles) {
            T open = handles.get(key);
            if (open != null) {
                log.debug("NXTCache: {} is already open; sharing its handle", local.directory());
                return open;
            }
            T opened = Objects.requireNonNull(CacheOpening.open(local, opener), "opener returned no handle");
            handles.put(key, opened);
            return opened;
        }
    }

    /**
     * One key for every spelling of a directory: case, {@code ..}, short names and
     * links. The directory is still opened as it was named, so logs show that name.
     */
    private static Path keyOf(Path directory) {
        try {
            return directory.toRealPath();
        } catch (IOException e) {
            log.debug("cannot resolve the real path of {}: {}", directory, e.toString());
            return directory.toAbsolutePath().normalize();
        }
    }
}
