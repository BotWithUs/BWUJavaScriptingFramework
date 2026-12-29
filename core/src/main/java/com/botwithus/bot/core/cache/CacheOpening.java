package com.botwithus.bot.core.cache;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Turns a decided {@link CacheSource} into an open cache. This is the only
 * policy between the resolver and the native library, and its only native
 * verb is a <b>local</b> open: there is no path from here to the live JS5
 * service or to a live fallback.
 *
 * <p>It is generic over the handle type and takes the local open as a
 * function, so the policy is testable with a spy in place of
 * {@code NXTCache.dll}: {@link NXTCache#open(CacheSource)} is this with
 * {@link NXTCache#openLocal(Path)} plugged in.</p>
 */
public final class CacheOpening {

    private static final Logger log = LoggerFactory.getLogger(CacheOpening.class);

    private CacheOpening() {
    }

    /**
     * Opens a cache directory read-only and local-only.
     *
     * @param <T> the handle type
     */
    @FunctionalInterface
    public interface LocalOpener<T> {
        /** Opens the local cache at {@code directory}. */
        T openLocal(Path directory) throws IOException;
    }

    /**
     * How a host opens the cache its config-type lookups read: it warns of damaged files,
     * opens the cache, then starts {@link NXTCache#startVarpInfoWarmup()}. Every host uses
     * this one opener, so none can leave a step out.
     *
     * <p>Opening loads {@code NXTCache.dll}, so a host decides its {@link CacheSource}
     * first, or a missing DLL would hide a wrong path.</p>
     */
    public static LocalOpener<NXTCache> forHost() {
        return forHost(NXTCache::openLocal, NXTCache::startVarpInfoWarmup);
    }

    /** As {@link #forHost()}, over given steps, so a test can stand in for {@code NXTCache.dll}. */
    public static <T> LocalOpener<T> forHost(LocalOpener<T> opener, Consumer<T> warmUp) {
        return CacheFileCheck.thenOpen(directory -> {
            T cache = opener.openLocal(directory);
            warmUp.accept(cache);
            return cache;
        });
    }

    /**
     * Opens {@code source} through {@code opener}, logging which source was taken. A
     * refusal is only thrown: a connection resolves its cache more than once, so the
     * caller that owns the connection's handle logs it, with {@link #logRefusal}.
     *
     * @throws NoLocalCacheException when the source is {@link CacheSource.Unavailable};
     *         the opener is not called
     * @throws IOException           when the local open itself fails
     */
    public static <T> T open(CacheSource source, LocalOpener<T> opener) throws IOException {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(opener, "opener");
        return switch (source) {
            case CacheSource.LocalDirectory local -> openLocal(local, opener);
            case CacheSource.Unavailable unavailable -> throw new NoLocalCacheException(unavailable);
        };
    }

    /**
     * Logs why a connection has no game cache; call it once for each connection. It is
     * an error when the operator's own setting caused it, since only they can correct it.
     */
    public static void logRefusal(NoLocalCacheException refusal) {
        Level level = refusal.isExplicit() ? Level.ERROR : Level.WARN;
        log.atLevel(level).log("NXTCache: {}. Config-type lookups on this connection will fail; the "
                + "host never reads the cache over the network.", refusal.getMessage());
    }

    /** Logs that {@code NXTCache.dll} could not be loaded, with the reason. */
    public static void logUnusableLibrary(LinkageError error) {
        log.warn("NXTCache.dll could not be loaded, config-type lookups will throw until that is fixed "
                + "and the host restarted: {}", reasonFor(error));
    }

    /**
     * Why {@code NXTCache.dll} could not be loaded. That is what {@link NxtCacheLibrary} says
     * when the DLL is at fault: it says the same every time, and the JVM does not. Otherwise
     * it is what the error says.
     */
    public static String reasonFor(LinkageError error) {
        return reasonFor(NxtCacheLibrary.unusableReason(), error);
    }

    /** As {@link #reasonFor(LinkageError)}, over a given {@code libraryFault}, so a test needs no DLL. */
    static String reasonFor(Optional<String> libraryFault, LinkageError error) {
        // An error that has a cause says nothing itself: its message is missing, or names only a class.
        return libraryFault.orElseGet(() -> describe(error.getCause() == null ? error : error.getCause()));
    }

    /**
     * What failed, then what caused that. A cause is given with its type, because its message
     * can be missing, a bare file name, or as little as "Input length = 1".
     */
    public static String describe(Throwable failure) {
        String reason = failure.getMessage() == null ? failure.toString() : failure.getMessage();
        for (Throwable cause = failure.getCause(); cause != null; cause = cause.getCause()) {
            if (!reason.contains(cause.toString())) {
                reason += " (" + cause + ")";
            }
        }
        return reason;
    }

    private static <T> T openLocal(CacheSource.LocalDirectory local, LocalOpener<T> opener)
            throws IOException {
        T cache = opener.openLocal(local.directory());
        if (local.isExplicit()) {
            log.info("NXTCache: local cache {} named by -D{} (local only)",
                    local.directory(), CacheSourceResolver.PATH_PROPERTY);
        } else {
            log.info("NXTCache: discovered the client's local cache at {} (local only)",
                    local.directory());
        }
        return cache;
    }
}
