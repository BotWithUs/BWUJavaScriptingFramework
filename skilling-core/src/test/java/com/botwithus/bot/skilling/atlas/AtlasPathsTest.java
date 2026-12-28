package com.botwithus.bot.skilling.atlas;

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
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which Atlas file is used, and what is logged, for each kind of {@code -Dbotwithus.atlas} value. */
class AtlasPathsTest {

    private static final String USER_HOME = "user.home";
    /** Not a valid path on any system. */
    private static final String MALFORMED = "atlas\0.sqlite";

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    // rule-exception: {rule:no-casts} - attaching an appender needs logback's own Logger,
    // which the SLF4J facade cannot express.
    private final Logger logger = (Logger) LoggerFactory.getLogger(AtlasPaths.class);
    private final String originalHome = System.getProperty(USER_HOME);
    private final Optional<String> originalOverride =
            Optional.ofNullable(System.getProperty(AtlasPaths.OVERRIDE_PROPERTY));

    @TempDir
    Path home;

    @BeforeEach
    void setUp() {
        System.setProperty(USER_HOME, home.toString());
        System.clearProperty(AtlasPaths.OVERRIDE_PROPERTY);
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(logs);
        System.setProperty(USER_HOME, originalHome);
        originalOverride.ifPresentOrElse(value -> System.setProperty(AtlasPaths.OVERRIDE_PROPERTY, value),
                () -> System.clearProperty(AtlasPaths.OVERRIDE_PROPERTY));
    }

    /** A stray quote makes a path malformed on Windows, and only names no file elsewhere. */
    @ParameterizedTest(name = "value {index}")
    @ValueSource(strings = {MALFORMED, "absent.sqlite\"", "absent.sqlite"})
    void locate_valueNamesNoFile_usesTheInstalledFileAndSaysSo(String value) throws IOException {
        Path installed = install();
        System.setProperty(AtlasPaths.OVERRIDE_PROPERTY, value);

        assertEquals(Optional.of(installed), AtlasPaths.locate());

        assertWarnedOnceAbout(value);
    }

    @Test
    void openDefault_malformedValueAndNothingInstalled_isEmpty() {
        System.setProperty(AtlasPaths.OVERRIDE_PROPERTY, MALFORMED);

        assertTrue(Atlas.openDefault().isEmpty());

        assertWarnedOnceAbout(MALFORMED);
    }

    @Test
    void locate_valueNamesAFile_usesItAndLogsNothing() throws IOException {
        install();
        Path named = Files.createFile(home.resolve("named.sqlite"));
        System.setProperty(AtlasPaths.OVERRIDE_PROPERTY, named.toString());

        assertEquals(Optional.of(named), AtlasPaths.locate());

        assertEquals(List.of(), logs.list);
    }

    @Test
    void locate_noValue_usesTheInstalledFileAndLogsNothing() throws IOException {
        Path installed = install();

        assertEquals(Optional.of(installed), AtlasPaths.locate());

        assertEquals(List.of(), logs.list);
    }

    @Test
    void locate_blankValue_usesTheInstalledFileAndLogsNothing() throws IOException {
        Path installed = install();
        System.setProperty(AtlasPaths.OVERRIDE_PROPERTY, " ");

        assertEquals(Optional.of(installed), AtlasPaths.locate());

        assertEquals(List.of(), logs.list);
    }

    private Path install() throws IOException {
        Path directory = Files.createDirectories(home.resolve(".botwithus").resolve("native"));
        return Files.createFile(directory.resolve(AtlasPaths.ATLAS_FILE_NAME));
    }

    private void assertWarnedOnceAbout(String value) {
        assertEquals(1, logs.list.size(), logs.list::toString);
        assertEquals(Level.WARN, logs.list.getFirst().getLevel());
        assertEquals("-Dbotwithus.atlas=" + value + " is not a readable file; falling back to the "
                + "native cache entry", logs.list.getFirst().getFormattedMessage());
    }
}
