package com.botwithus.bot.core.worldwalker;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a real {@code worldwalker.dll} is logged to have loaded, on open and on reload, with both
 * teleport datasets, with one and with none. The number is checked against a walk over every
 * transition of a second artifact handle, which shares no code with the search.
 *
 * <p>Needs {@code -Dworldwalker.dll}, {@code -Dworldwalker.testArtifact} and
 * {@code -Dworldwalker.teleports}, the folder with {@code spell_teleports.json} and
 * {@code item_teleports.json}. That folder is only copied from.</p>
 */
@EnabledIfSystemProperty(named = "worldwalker.dll",          matches = ".+")
@EnabledIfSystemProperty(named = "worldwalker.testArtifact", matches = ".+")
@EnabledIfSystemProperty(named = "worldwalker.teleports",    matches = ".+")
class WorldWalkerTeleportLoadE2ETest {

    private static final String USER_HOME = "user.home";
    private static final String TELEPORTS = "worldwalker.teleports";
    private static final String SPELLS = "spell_teleports.json";
    private static final String ITEMS = "item_teleports.json";

    private final Path artifact = Path.of(System.getProperty("worldwalker.testArtifact"));
    private final String originalHome = System.getProperty(USER_HOME);
    private final String datasets = System.getProperty(TELEPORTS);

    @TempDir
    Path home;
    @TempDir
    Path dir;

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    // rule-exception: {rule:no-casts} - attaching an appender needs logback's own Logger,
    // which the SLF4J facade cannot express.
    private final Logger logger = (Logger) LoggerFactory.getLogger(TeleportLoad.class);

    @BeforeEach
    void setUp() {
        System.setProperty(USER_HOME, home.toString());
        System.setProperty(TELEPORTS, dir.toString());
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(logs);
        System.setProperty(USER_HOME, originalHome);
        System.setProperty(TELEPORTS, datasets);
    }

    @Test
    void open_withBothFiles_thenReloadWithFewer_logsWhatEachLoadLoaded() throws Throwable {
        copy(SPELLS);
        int spells = countByWalking();
        copy(ITEMS);
        int both = countByWalking();
        assertTrue(spells > 0 && both > spells, () -> spells + " spells, " + both + " in all");

        try (WorldWalker walker = WorldWalker.open(artifact, 1)) {
            assertEquals(loaded(both), lastLine());

            Files.delete(dir.resolve(ITEMS));
            walker.reloadTeleports();
            assertEquals(loaded(spells), lastLine());

            Files.delete(dir.resolve(SPELLS));
            walker.reloadTeleports();
            assertEquals(noneLoaded(), lastLine());

            copy(ITEMS);
            walker.reloadTeleports();
            assertEquals(loaded(both - spells), lastLine());
        }
    }

    @Test
    void open_withNoFiles_warns_andAReloadFindsFilesAddedLater() throws Throwable {
        assertEquals(0, countByWalking());

        try (WorldWalker walker = WorldWalker.open(artifact, 1)) {
            assertEquals(noneLoaded(), lastLine());

            copy(SPELLS);
            copy(ITEMS);
            walker.reloadTeleports();
            assertEquals(loaded(countByWalking()), lastLine());
        }
    }

    private void copy(String file) throws IOException {
        Files.copy(Path.of(datasets, file), dir.resolve(file));
    }

    /** The last line logged: a library may put a report of its own before it. */
    private String lastLine() {
        ILoggingEvent line = logs.list.getLast();
        return line.getLevel() + " " + line.getFormattedMessage();
    }

    private String loaded(int count) {
        return "INFO Loaded " + count + " WorldWalker teleports from " + dir;
    }

    private String noneLoaded() {
        return "WARN No WorldWalker teleports were loaded from " + dir + ": missing " + SPELLS + " and " + ITEMS;
    }

    private int countByWalking() throws Throwable {
        try (Arena arena = Arena.ofConfined()) {
            WorldWalkerNative library = new WorldWalkerNative(
                    SymbolLookup.libraryLookup(Path.of(System.getProperty("worldwalker.dll")), arena));
            MemorySegment handle =
                    (MemorySegment) library.wwArtifactOpen.invokeExact(arena.allocateFrom(artifact.toString()));
            try {
                assertEquals(WorldWalkerLayouts.WW_OK, (int) library.wwArtifactLoadTeleports.invokeExact(
                        handle, arena.allocateFrom(dir.toString())));
                return walk(library.wwTransitionDescribe.orElseThrow(), handle,
                        arena.allocate(WorldWalkerLayouts.WW_TRANSITION_INFO_BYTES, Integer.BYTES));
            } finally {
                library.wwArtifactClose.invokeExact(handle);
            }
        }
    }

    private static int walk(MethodHandle describe, MemorySegment handle, MemorySegment info) throws Throwable {
        int count = 0;
        int index = 0;
        int rc = (int) describe.invokeExact(handle, index, info);
        while (rc == WorldWalkerLayouts.WW_OK) {
            count += info.get(ValueLayout.JAVA_INT, WorldWalkerLayouts.TI_IS_RUNTIME_LOADED_OFFSET);
            index++;
            rc = (int) describe.invokeExact(handle, index, info);
        }
        assertEquals(WorldWalkerLayouts.WW_ERR_NOT_FOUND, rc);
        System.out.println(index + " transitions, " + count + " of them loaded");
        return count;
    }
}
