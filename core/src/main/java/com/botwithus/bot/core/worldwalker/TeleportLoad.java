package com.botwithus.bot.core.worldwalker;

import com.botwithus.bot.core.util.NativeCache;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.function.IntPredicate;
import java.util.function.Supplier;

/**
 * Logs what a successful {@code ww_artifact_load_teleports} call really loaded. The library
 * skips a missing dataset file and still returns {@code WW_OK}, so the result code alone cannot
 * tell a full set of teleports from none.
 *
 * <p>It takes the library calls as functions and is a type of its own, because
 * {@link WorldWalker} loads {@code worldwalker.dll} when it is initialised: a test can run this
 * without one.</p>
 */
final class TeleportLoad {

    private static final Logger log = LoggerFactory.getLogger(TeleportLoad.class);

    private static final List<String> DATASETS = List.of(
            NativeCache.WORLDWALKER_SPELL_TELEPORTS_NAME, NativeCache.WORLDWALKER_ITEM_TELEPORTS_NAME);

    /** {@code ww_transition_describe} on the artifact that was loaded into. */
    @FunctionalInterface
    interface Describer {
        int describe(int index, MemorySegment outInfo) throws Throwable;
    }

    private enum Entry { BAKED, RUNTIME, PAST_THE_END }

    private TeleportLoad() {
    }

    /**
     * Logs the outcome of a load from {@code dir} that returned {@code WW_OK}. A failure to
     * count is logged as an unknown count and never thrown.
     *
     * @param loadReport reads {@code ww_last_error}, which after {@code WW_OK} names what the
     *                   load left out. Read before anything is described, since describing
     *                   overwrites it
     * @param describer  empty when the library has no {@code ww_transition_describe}
     */
    static void logOutcome(Path dir, Supplier<String> loadReport, Optional<Describer> describer) {
        String report = loadReport.get();
        if (!report.isBlank()) {
            log.warn("WorldWalker reported a problem with the teleports in {}: {}", dir, report);
        }
        OptionalInt count = describer.map(TeleportLoad::count).orElseGet(OptionalInt::empty);
        List<String> missing = DATASETS.stream().filter(name -> Files.notExists(dir.resolve(name))).toList();
        if (count.orElse(0) > 0) {
            log.info("Loaded {} WorldWalker teleports from {}", count.getAsInt(), dir);
        } else if (count.isPresent() || missing.size() == DATASETS.size()) {
            log.warn("No WorldWalker teleports were loaded from {}: {}", dir, missing.isEmpty()
                    ? "the files are there, but nothing was loaded from them"
                    : "missing " + String.join(" and ", missing));
        } else {
            log.info("Loaded WorldWalker teleports from {} (count not available)", dir);
        }
    }

    /**
     * How many transitions the load appended, or empty when the library cannot say. The baked
     * transitions come first and the loaded ones follow, so two searches find both ends of the
     * loaded run without describing every transition.
     */
    static OptionalInt count(Describer describer) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment info = arena.allocate(
                    WorldWalkerLayouts.WW_TRANSITION_INFO_BYTES, ValueLayout.JAVA_INT.byteAlignment());
            int first = firstIndex(0, index -> entryAt(describer, index, info) != Entry.BAKED);
            int end = firstIndex(first, index -> entryAt(describer, index, info) == Entry.PAST_THE_END);
            return OptionalInt.of(end - first);
        } catch (RuntimeException e) {
            log.debug("The loaded WorldWalker teleports could not be counted", e);
            return OptionalInt.empty();
        }
    }

    /**
     * The lowest index from {@code from} on that is {@code past}, given that every later one is
     * too: doubling steps up to one that is, then a binary search below it.
     *
     * @throws ArithmeticException when no index is, which a working library never answers
     */
    private static int firstIndex(int from, IntPredicate past) {
        int before = from - 1;
        int at = from;
        int step = 1;
        while (!past.test(at)) {
            before = at;
            at = Math.addExact(at, step);
            step = Math.multiplyExact(step, 2);
        }
        while (at - before > 1) {
            int middle = before + (at - before) / 2;
            if (past.test(middle)) {
                at = middle;
            } else {
                before = middle;
            }
        }
        return at;
    }

    private static Entry entryAt(Describer describer, int index, MemorySegment info) {
        int rc;
        try {
            rc = describer.describe(index, info);
        } catch (Throwable t) {
            throw new WorldWalkerException("ww_transition_describe(" + index + ") failed", t);
        }
        return switch (rc) {
            case WorldWalkerLayouts.WW_OK ->
                    info.get(ValueLayout.JAVA_INT, WorldWalkerLayouts.TI_IS_RUNTIME_LOADED_OFFSET) == 0
                            ? Entry.BAKED : Entry.RUNTIME;
            case WorldWalkerLayouts.WW_ERR_NOT_FOUND -> Entry.PAST_THE_END;
            default -> throw new WorldWalkerException("ww_transition_describe(" + index + ") rc=" + rc);
        };
    }
}
