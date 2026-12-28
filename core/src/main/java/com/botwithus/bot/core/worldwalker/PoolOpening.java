package com.botwithus.bot.core.worldwalker;

import com.botwithus.bot.core.util.NativeCache;

import java.nio.file.Path;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * What {@link WorldWalker#open} does once the artifact is open. It takes the library calls
 * as functions and is a type of its own, because {@link WorldWalker} loads
 * {@code worldwalker.dll} when it is initialised: a test can run this without one.
 */
final class PoolOpening {

    private PoolOpening() {
    }

    /**
     * Loads the teleports into {@code artifact}, then creates the pool over it. When any of
     * that throws, the artifact is closed and the failure rethrown as it is.
     */
    static <A, P> P openPool(A artifact, BiConsumer<A, Path> loadTeleports,
                             Function<A, P> createPool, Consumer<A> closeArtifact) {
        try {
            loadTeleports.accept(artifact, NativeCache.locateTeleportsDir());
            return createPool.apply(artifact);
        } catch (RuntimeException | Error e) {
            closeArtifact.accept(artifact);
            throw e;
        }
    }
}
