package com.botwithus.bot.core.runtime;

import java.io.IOException;
import java.lang.ref.PhantomReference;
import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

/** Waits for what only a garbage collection brings about. */
final class GcWaits {

    private static final long LIMIT_NANOS = TimeUnit.SECONDS.toNanos(60);
    /** How long one collection may take to report the object it was asked to find. */
    private static final long ONE_COLLECTION_MS = 1_000;

    private static final int CLEANUP_COLLECTIONS = 5;

    private GcWaits() {}

    /** Collects until {@code isDone}, and returns whether it was within the limit. */
    static boolean until(BooleanSupplier isDone) {
        long deadline = System.nanoTime() + LIMIT_NANOS;
        while (!isDone.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                return false;
            }
            collectOnce();
        }
        return true;
    }

    /** Returns once {@code reference} is cleared, or false at the limit. */
    static boolean isCollected(Reference<?> reference) {
        return until(() -> reference.refersTo(null));
    }

    /** Deletes what it can of {@code dir}; a JAR that stays open through a few collections is left. */
    static void deleteUnused(Path dir) {
        for (int i = 0; i < CLEANUP_COLLECTIONS && !isDeleted(dir); i++) {
            collectOnce();
        }
    }

    /** A collection that found garbage made just before it. */
    private static void collectOnce() {
        ReferenceQueue<Object> found = new ReferenceQueue<>();
        PhantomReference<Object> garbage = new PhantomReference<>(new Object(), found);
        System.gc();
        try {
            found.remove(ONE_COLLECTION_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        Reference.reachabilityFence(garbage);
    }

    private static boolean isDeleted(Path dir) {
        if (!Files.exists(dir)) {
            return true;
        }
        try (Stream<Path> files = Files.walk(dir)) {
            for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(file);
            }
            return true;
        } catch (IOException e) {
            return false;
        }
    }
}
