package com.botwithus.bot.core.worldwalker;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What is logged after a load that returned {@code WW_OK}, with a stand-in for the library. */
class TeleportLoadTest {

    private static final String SPELLS = "spell_teleports.json";
    private static final String ITEMS = "item_teleports.json";
    private static final int BAKED = 14_500;
    private static final int LOADED = 600;
    private static final int INFO_BYTES = 912;
    private static final int IS_RUNTIME_LOADED = 12;
    private static final int OK = 0;
    private static final int INVALID = 1;
    private static final int NOT_FOUND = 2;
    private static final int INTERNAL = 5;
    /** Far below one call per transition, and above what the searches need for these sizes. */
    private static final int FEW_CALLS = 60;

    @TempDir
    Path dir;

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    // rule-exception: {rule:no-casts} - attaching an appender needs logback's own Logger,
    // which the SLF4J facade cannot express.
    private final Logger logger = (Logger) LoggerFactory.getLogger(TeleportLoad.class);
    private final List<Integer> described = new ArrayList<>();
    /** What {@code ww_last_error} holds; describing overwrites it, as in the library. */
    private String lastError = "";

    @BeforeEach
    void setUp() {
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(logs);
    }

    @Test
    void bothFiles_logsTheCount() throws IOException {
        create(SPELLS, ITEMS);

        assertEquals(List.of("INFO Loaded 600 WorldWalker teleports from " + dir), load(library(BAKED, LOADED)));
    }

    @ParameterizedTest
    @ValueSource(strings = {SPELLS, ITEMS})
    void oneFile_logsTheCount_andNoWarning(String file) throws IOException {
        create(file);

        assertEquals(List.of("INFO Loaded 1 WorldWalker teleports from " + dir), load(library(BAKED, 1)));
    }

    @Test
    void noFiles_warnsAndNamesBoth() {
        assertEquals(List.of(noneLoaded("missing " + SPELLS + " and " + ITEMS)), load(library(BAKED, 0)));
    }

    @Test
    void noneLoadedFromOneFile_warnsAndNamesOnlyTheMissingOne() throws IOException {
        create(SPELLS);

        assertEquals(List.of(noneLoaded("missing " + ITEMS)), load(library(BAKED, 0)));
    }

    @Test
    void noneLoadedFromBothFiles_warnsAndCallsNeitherMissing() throws IOException {
        create(SPELLS, ITEMS);

        assertEquals(List.of(noneLoaded("the files are there, but nothing was loaded from them")),
                load(library(BAKED, 0)));
    }

    @Test
    void anOlderLibrary_withAFile_givesNoNumber() throws IOException {
        create(ITEMS);

        assertEquals(List.of(countNotAvailable()), load(Optional.empty()));
    }

    @Test
    void anOlderLibrary_withNoFiles_warns() {
        assertEquals(List.of(noneLoaded("missing " + SPELLS + " and " + ITEMS)), load(Optional.empty()));
    }

    @ParameterizedTest
    @ValueSource(ints = {INVALID, INTERNAL, -1})
    void describeFails_givesNoNumber(int rc) throws IOException {
        create(SPELLS, ITEMS);

        assertEquals(List.of(countNotAvailable()), load(Optional.of((index, info) -> rc)));
    }

    /** The first loaded transition is found, then the search for the last one fails. */
    @Test
    void describeFailsPartWay_givesNoNumber() throws IOException {
        create(SPELLS, ITEMS);
        TeleportLoad.Describer working = describer(BAKED, LOADED);

        assertEquals(List.of(countNotAvailable()), load(Optional.of((index, info) -> {
            int rc = working.describe(index, info);
            return rc == NOT_FOUND ? INTERNAL : rc;
        })));
    }

    @Test
    void describeThrows_givesNoNumber_andDoesNotFailTheLoad() throws IOException {
        create(SPELLS, ITEMS);

        assertEquals(List.of(countNotAvailable()), load(Optional.of((index, info) -> {
            throw new LinkageError("describe");
        })));
    }

    @Test
    void describeFails_withNoFiles_warns() {
        assertEquals(List.of(noneLoaded("missing " + SPELLS + " and " + ITEMS)),
                load(Optional.of((index, info) -> INTERNAL)));
    }

    @Test
    void aLoadReport_isReadBeforeDescribing_andLoggedBesideTheCount() throws IOException {
        create(SPELLS, ITEMS);
        lastError = "1 teleport row(s) excluded";

        assertEquals(List.of("WARN WorldWalker reported a problem with the teleports in " + dir
                        + ": 1 teleport row(s) excluded",
                "INFO Loaded 600 WorldWalker teleports from " + dir), load(library(BAKED, LOADED)));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3, 4, 5, 7, 8, 9, 15, 16, 17, 1023, 1024, 1025, BAKED})
    void count_isExactAtEverySize(int baked) {
        for (int loaded : List.of(0, 1, 2, 3, 4, 5, 7, 8, 9, 511, 512, 513)) {
            described.clear();
            String sizes = baked + " baked, " + loaded + " loaded";

            assertEquals(OptionalInt.of(loaded), TeleportLoad.count(describer(baked, loaded)), sizes);
            assertTrue(described.size() < FEW_CALLS, () -> sizes + " took " + described.size() + " calls");
        }
    }

    /** A library that never reports an end must not be searched forever, or past the last index. */
    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void count_withNoEnd_isUnknown(int isRuntimeLoaded) {
        assertEquals(OptionalInt.empty(), TeleportLoad.count((index, info) -> {
            assertTrue(index >= 0, () -> "described " + index);
            info.set(ValueLayout.JAVA_INT, IS_RUNTIME_LOADED, isRuntimeLoaded);
            return OK;
        }));
    }

    private void create(String... files) throws IOException {
        for (String file : files) {
            Files.writeString(dir.resolve(file), "{}");
        }
    }

    private String noneLoaded(String reason) {
        return "WARN No WorldWalker teleports were loaded from " + dir + ": " + reason;
    }

    private String countNotAvailable() {
        return "INFO Loaded WorldWalker teleports from " + dir + " (count not available)";
    }

    /** What a load tells the user: every line above debug, as its level and its text. */
    private List<String> load(Optional<TeleportLoad.Describer> describer) {
        TeleportLoad.logOutcome(dir, () -> lastError, describer);
        return logs.list.stream().filter(line -> line.getLevel().isGreaterOrEqual(Level.INFO))
                .map(line -> line.getLevel() + " " + line.getFormattedMessage()).toList();
    }

    private Optional<TeleportLoad.Describer> library(int baked, int loaded) {
        return Optional.of(describer(baked, loaded));
    }

    private TeleportLoad.Describer describer(int baked, int loaded) {
        return (index, info) -> {
            described.add(index);
            assertEquals(INFO_BYTES, info.byteSize());
            info.fill((byte) 0);
            if (Integer.compareUnsigned(index, baked + loaded) >= 0) {
                lastError = "ww_transition_describe: index out of range";
                return NOT_FOUND;
            }
            describeAs(info, index >= baked);
            return OK;
        };
    }

    /** Fills every other field, so that reading the wrong one is noticed. */
    private static void describeAs(MemorySegment info, boolean isLoaded) {
        info.fill((byte) (isLoaded ? 0 : 1));
        info.set(ValueLayout.JAVA_INT, IS_RUNTIME_LOADED, isLoaded ? 1 : 0);
    }
}
