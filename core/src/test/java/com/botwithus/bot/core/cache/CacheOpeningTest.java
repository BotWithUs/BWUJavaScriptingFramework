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
import java.nio.charset.MalformedInputException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The open policy between the resolver and {@code NXTCache.dll}, driven with a
 * spy in place of the library. The spy is the whole native surface this
 * policy can reach — a local open — so every case here asserts what it was
 * asked to open, and the fail-closed cases assert it was asked nothing.
 */
class CacheOpeningTest {

    private static final String AN_INDEX_FILE = "js5-2.jcache";

    /** Records every local open it is asked for and answers with a marker handle. */
    private static final class SpyOpener implements CacheOpening.LocalOpener<String> {
        private final List<Path> opened = new ArrayList<>();

        @Override
        public String openLocal(Path directory) {
            opened.add(directory);
            return "handle:" + directory;
        }
    }

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    // rule-exception: {rule:no-casts} - attaching an appender needs logback's own Logger,
    // which the SLF4J facade cannot express.
    private final Logger logger = (Logger) LoggerFactory.getLogger(CacheOpening.class);

    @BeforeEach
    void setUp() {
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(logs);
    }

    private List<Level> levels() {
        return logs.list.stream().map(ILoggingEvent::getLevel).toList();
    }

    /** The reason given for {@code error} when the library itself has none, whatever DLL this PC has. */
    private static String reasonFor(LinkageError error) {
        return CacheOpening.reasonFor(Optional.empty(), error);
    }

    private static CacheSource resolve(List<Path> candidates, Map<String, String> properties,
                                       Path fromClient) {
        return new CacheSourceResolver(candidates, properties::get,
                () -> Optional.ofNullable(fromClient)
                        .map(directory -> new CacheSource.LocalDirectory(directory, false))).resolve();
    }

    @Test
    void aLocalDirectoryIsOpenedLocallyOnce(@TempDir Path dir) throws IOException {
        SpyOpener spy = new SpyOpener();

        String handle = CacheOpening.open(new CacheSource.LocalDirectory(dir, false), spy);

        assertEquals("handle:" + dir, handle);
        assertEquals(List.of(dir), spy.opened);
    }

    @Test
    void anUnavailableSourceFailsClosedWithoutOpeningAnything() {
        SpyOpener spy = new SpyOpener();

        NoLocalCacheException thrown = assertThrows(NoLocalCacheException.class,
                () -> CacheOpening.open(new CacheSource.Unavailable("nothing here", false), spy));

        assertTrue(thrown.getMessage().contains("nothing here"), thrown.getMessage());
        assertEquals(List.of(), spy.opened);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aCacheThatOpensIsNamedInOneInfoLine(boolean isExplicit, @TempDir Path dir) throws IOException {
        CacheOpening.open(new CacheSource.LocalDirectory(dir, isExplicit), new SpyOpener());

        assertEquals(List.of(Level.INFO), levels());
        String line = logs.list.getFirst().getFormattedMessage();
        assertTrue(line.contains(dir.toString()), line);
        assertEquals(isExplicit, line.contains("-D" + CacheSourceResolver.PATH_PROPERTY), line);
    }

    /** The caller owning the connection logs a refusal; logging it here too would repeat it. */
    @Test
    void aRefusalIsLoggedOnlyWhenAskedAndIsAnErrorOnlyWhenTheOperatorCausedIt() {
        NoLocalCacheException typo = refusal(new CacheSource.Unavailable("a typo", true));
        NoLocalCacheException noGame = refusal(new CacheSource.Unavailable("no game here", false));
        assertEquals(List.of(), logs.list);

        CacheOpening.logRefusal(typo);
        CacheOpening.logRefusal(noGame);

        assertEquals(List.of(Level.ERROR, Level.WARN), levels());
        assertTrue(logs.list.getFirst().getFormattedMessage().contains("a typo"));
        assertTrue(logs.list.getLast().getFormattedMessage().contains("no game here"));
    }

    private static NoLocalCacheException refusal(CacheSource.Unavailable source) {
        return assertThrows(NoLocalCacheException.class, () -> CacheOpening.open(source, new SpyOpener()));
    }

    @Test
    void aHostsCacheIsWarmedOnceItIsOpenAndADamagedFileIsReported(@TempDir Path dir) throws IOException {
        Files.createFile(dir.resolve("js5-19.jcache"));
        ListAppender<ILoggingEvent> warnings = new ListAppender<>();
        // rule-exception: {rule:no-casts} - as for logger above.
        Logger checkLogger = (Logger) LoggerFactory.getLogger(CacheFileCheck.class);
        warnings.start();
        checkLogger.addAppender(warnings);
        SpyOpener spy = new SpyOpener();
        List<String> warmed = new ArrayList<>();

        String handle;
        try {
            handle = CacheOpening.forHost(spy, warmed::add).openLocal(dir);
        } finally {
            checkLogger.detachAppender(warnings);
        }

        assertEquals("handle:" + dir, handle);
        assertEquals(List.of(dir), spy.opened);
        assertEquals(List.of(handle), warmed);
        assertEquals(1, warnings.list.size(), warnings.list::toString);
    }

    @Test
    void aFailureNamesItsCauseWhenThatSaysMore() {
        IOException unreadable = new MalformedInputException(1);
        IOException refused = new AccessDeniedException("a.sha256");

        assertEquals("check error for a.dll (java.nio.charset.MalformedInputException: Input length = 1)",
                reasonFor(initialiser("check error for a.dll", unreadable)));
        assertEquals("check error for a.dll (java.nio.file.AccessDeniedException: a.sha256)",
                reasonFor(initialiser("check error for a.dll", refused)));
        assertEquals("check error for a.dll (java.io.IOException)",
                reasonFor(initialiser("check error for a.dll", new IOException())));
    }

    @Test
    void aFailureIsNotRepeated() {
        IOException cause = new IOException("the disk is gone");

        assertEquals("no such DLL", reasonFor(initialiser("no such DLL", null)));
        assertEquals("java.io.IOException: the disk is gone",
                reasonFor(new ExceptionInInitializerError(new IllegalStateException(cause))));
        assertEquals("java.lang.IllegalStateException", reasonFor(initialiser(null, null)));
        assertEquals("missing symbol", reasonFor(new UnsatisfiedLinkError("missing symbol")));
    }

    /** From the second use on the JVM adds words of its own, so the library's reason is the one to give. */
    @Test
    void theLibrarysOwnReasonIsGivenBeforeTheJvms() {
        assertEquals("the file is empty", CacheOpening.reasonFor(Optional.of("the file is empty"),
                new NoClassDefFoundError("Could not initialize class NXTCache")));
    }

    /** What the JVM throws when {@code NXTCache} fails to initialise for the first time. */
    private static LinkageError initialiser(String message, IOException cause) {
        return new ExceptionInInitializerError(new IllegalStateException(message, cause));
    }

    @Test
    void aMachineWithNoLocalCacheGetsNoCacheAndNoOpen(@TempDir Path dir) {
        SpyOpener spy = new SpyOpener();
        CacheSource source = resolve(List.of(dir, dir.resolve("absent")), Map.of(), null);

        NoLocalCacheException thrown = assertThrows(NoLocalCacheException.class,
                () -> CacheOpening.open(source, spy));

        assertTrue(thrown.getMessage().startsWith("no local game cache"), thrown.getMessage());
        assertEquals(List.of(), spy.opened);
    }

    @Test
    void theLiveSwitchOpensNothingEvenWithEveryLocalTierAvailable(@TempDir Path dir)
            throws IOException {
        Files.createFile(dir.resolve(AN_INDEX_FILE));
        SpyOpener spy = new SpyOpener();
        CacheSource source = resolve(List.of(dir), Map.of(
                CacheSourceResolver.LIVE_PROPERTY, "true",
                CacheSourceResolver.PATH_PROPERTY, dir.toString()), dir);

        NoLocalCacheException thrown = assertThrows(NoLocalCacheException.class,
                () -> CacheOpening.open(source, spy));

        assertTrue(thrown.getMessage().contains(CacheSourceResolver.LIVE_PROPERTY),
                thrown.getMessage());
        assertEquals(List.of(), spy.opened);
    }

    @Test
    void aDiscoveredCacheIsTheOnlyThingOpened(@TempDir Path dir) throws IOException {
        Path populated = Files.createDirectories(dir.resolve("RuneScape"));
        Files.createFile(populated.resolve(AN_INDEX_FILE));
        SpyOpener spy = new SpyOpener();

        String handle = CacheOpening.open(
                resolve(List.of(dir.resolve("absent"), populated), Map.of(), null), spy);

        assertEquals(List.of(populated), spy.opened);
        assertEquals("handle:" + populated, handle);
    }
}
