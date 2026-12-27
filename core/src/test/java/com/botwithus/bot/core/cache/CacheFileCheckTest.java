package com.botwithus.bot.core.cache;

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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which damage in a cache is reported, and how often, with a stand-in for {@code NXTCache.dll}. */
class CacheFileCheckTest {

    /** The start of a real index file: the SQLite header, then its page size. */
    private static final String SOUND = "SQLite format 3\0\u0010\0";
    private static final List<Integer> INDEXES_READ = List.of(2, 16, 17, 18, 19, 20, 22, 41, 67);
    /** Indexes the client does not use; a healthy install has an empty file for each. */
    private static final List<Integer> UNUSED_INDEXES = List.of(0, 4, 6, 7, 9, 11, 15, 25, 30, 39);

    @TempDir
    Path cache;

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    // rule-exception: {rule:no-casts} - attaching an appender needs logback's own Logger,
    // which the SLF4J facade cannot express.
    private final Logger logger = (Logger) LoggerFactory.getLogger(CacheFileCheck.class);

    @BeforeEach
    void aHealthyCache() throws IOException {
        for (int index : INDEXES_READ) {
            write(index, SOUND);
        }
        for (int index : UNUSED_INDEXES) {
            write(index, "");
        }
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(logs);
    }

    private Path write(int index, String start) throws IOException {
        return Files.writeString(cache.resolve("js5-" + index + ".jcache"), start);
    }

    private static Object open(Path directory) throws IOException {
        return CacheFileCheck.thenOpen(Path::toString).openLocal(directory);
    }

    /** The one warning there must be. */
    private String warning() {
        assertEquals(List.of(Level.WARN), logs.list.stream().map(ILoggingEvent::getLevel).toList());
        return logs.list.getFirst().getFormattedMessage();
    }

    @Test
    void aHealthyCache_isOpenedWithoutAWord() throws IOException {
        assertEquals(cache.toString(), open(cache));
        assertEquals(List.of(), logs.list);
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 16, 17, 18, 19, 20, 22, 41, 67})
    void anEmptyFileTheHostReads_isNamedWithItsFolder(int index) throws IOException {
        write(index, "");

        assertEquals(cache.toString(), open(cache), "it is still opened");

        String expected = "the game cache at " + cache + " has damaged files: js5-" + index + ".jcache is empty. ";
        assertTrue(warning().contains(expected), this::warning);
    }

    @Test
    void everyKindOfDamage_isInOneWarning() throws IOException {
        write(2, "");
        write(16, "not a database at all");
        write(17, SOUND.substring(0, 6));
        // Opening a folder as a file fails on every platform.
        Files.delete(cache.resolve("js5-18.jcache"));
        Files.createDirectory(cache.resolve("js5-18.jcache"));

        open(cache);

        String warning = warning();
        assertTrue(warning.contains("js5-2.jcache is empty, js5-16.jcache is not an SQLite database, "
                + "js5-17.jcache is not an SQLite database, js5-18.jcache cannot be read ("), warning);
        assertFalse(warning.contains("js5-19"), warning);
        assertTrue(warning.endsWith("Lookups that need them will find nothing or fail."), warning);
    }

    @Test
    void aMissingFile_isNotReported() throws IOException {
        Files.delete(cache.resolve("js5-41.jcache"));

        open(cache);

        assertEquals(List.of(), logs.list);
    }

    @Test
    void clientsSharingAHandle_areWarnedOnce() throws IOException {
        write(19, "");
        CacheHandles<Object> handles = new CacheHandles<>(pid -> new CacheSource.LocalDirectory(cache, false),
                CacheFileCheck.thenOpen(directory -> new Object()));

        assertSame(handles.forClient(1), handles.forClient(2));

        assertTrue(warning().contains("js5-19.jcache is empty"), this::warning);
    }

    @Test
    void anOpenThatFails_stillFailsAndTheDamageIsLogged() throws IOException {
        write(19, "");
        CacheOpening.LocalOpener<Object> failing = CacheFileCheck.thenOpen(directory -> {
            throw new IOException("will not open");
        });

        assertEquals("will not open", assertThrows(IOException.class, () -> failing.openLocal(cache)).getMessage());

        assertTrue(warning().contains("js5-19.jcache is empty"), this::warning);
    }
}
