package com.botwithus.bot.core;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.botwithus.bot.core.cache.CacheOpening;
import com.botwithus.bot.core.cache.CacheSource;
import com.botwithus.bot.core.cache.CacheSourceResolver;
import com.botwithus.bot.core.cache.GameCacheCandidates;
import com.botwithus.bot.core.cache.NXTCache;
import com.botwithus.bot.core.gameval.HostGamevals;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the single-client entry point logs about a cache it cannot fully use. No
 * {@code NXTCache.dll} is needed: the home folder is an empty one, so none is found, and
 * a stand-in fails as it would. The CLI's half is {@code CliContextCacheHandleTest}, and
 * {@link HostWithoutLibraryTest} loads the DLL for real.
 */
class JBotApplicationCacheOverrideTest {

    /** Not a real Windows pid (those are multiples of 4). */
    private static final long CLIENT_PID = 999_999_989L;

    private static final String DLL_PROPERTY = "nxtcache.dll";
    private static final String HOME_PROPERTY = "user.home";

    @TempDir
    Path dir;

    private final Map<String, String> previousProperties = new HashMap<>();
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    // rule-exception: {rule:no-casts} - attaching an appender needs logback's own Logger,
    // which the SLF4J facade cannot express.
    private final Logger hostLogger = (Logger) LoggerFactory.getLogger("com.botwithus.bot");

    @BeforeEach
    void setUp() {
        for (String property : List.of(CacheSourceResolver.PATH_PROPERTY, DLL_PROPERTY, HOME_PROPERTY)) {
            previousProperties.put(property, System.getProperty(property));
        }
        System.clearProperty(DLL_PROPERTY);
        System.setProperty(HOME_PROPERTY, dir.toString());
        logs.list = new CopyOnWriteArrayList<>();
        logs.start();
        hostLogger.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        hostLogger.detachAppender(logs);
        previousProperties.forEach((property, value) -> {
            if (value == null) {
                System.clearProperty(property);
            } else {
                System.setProperty(property, value);
            }
        });
    }

    @Test
    void aWrongPathOverride_opensNothingAndIsLoggedOnceAsAnError() {
        Path missing = dir.resolve("missing");
        System.setProperty(CacheSourceResolver.PATH_PROPERTY, missing.toString());

        NXTCache cache = JBotApplication.openNxtCacheOrNull(CLIENT_PID);
        HostGamevals.openForHost(CLIENT_PID).close();

        assertNull(cache);
        List<ILoggingEvent> mentions = logs.list.stream()
                .filter(event -> event.getFormattedMessage().contains(missing.toString())).toList();
        assertEquals(List.of(Level.ERROR), mentions.stream().map(ILoggingEvent::getLevel).toList());
        String problem = "-D" + CacheSourceResolver.PATH_PROPERTY + "=" + missing + " does not exist";
        assertTrue(mentions.getFirst().getFormattedMessage().contains(problem));
        assertEquals(List.of(), messages().stream().filter(message -> message.contains("NXTCache.dll")).toList(),
                "the DLL is not the problem, and is not looked for");
    }

    /** The live cache beside it is never opened: opening one would look for the DLL and say so. */
    @Test
    void aBetaClientWithNoCache_isToldWhyOnceAndReadsNoNames() throws Exception {
        System.clearProperty(CacheSourceResolver.PATH_PROPERTY);
        Path live = Files.createDirectories(dir.resolve(GameCacheCandidates.DEFAULT_GAME_NAME));
        Files.createFile(live.resolve("js5-2.jcache"));
        Path launcher = Files.createDirectories(dir.resolve("launcher"));
        Files.writeString(launcher.resolve(GameCacheCandidates.PREFERENCES_FILE), "cache_folder=" + dir);

        NXTCache cache;
        ClientProcess client = ClientProcess.startIn(launcher.resolve("BETA"));
        try {
            cache = JBotApplication.openNxtCacheOrNull(client.pid());
            HostGamevals.openForHost(client.pid()).close();
        } finally {
            client.stop();
        }

        assertNull(cache);
        List<String> shown = logs.list.stream().filter(event -> event.getLevel().isGreaterOrEqual(Level.INFO))
                .map(ILoggingEvent::getFormattedMessage).toList();
        assertEquals(2, shown.size(), shown::toString);
        assertEquals(warnings(), shown.subList(0, 1));
        assertTrue(shown.getFirst().contains("this is the beta client"), shown::toString);
        assertTrue(shown.getLast().startsWith("gameval: reading no names; this is the beta client"), shown::toString);
    }

    @Test
    void aDllThatDoesNotLoad_isNamedWithItsReason() {
        NXTCache cache = openWith(directory -> {
            throw new ExceptionInInitializerError(new IllegalStateException("not a library"));
        });

        assertNull(cache);
        List<String> warnings = warnings();
        assertEquals(1, warnings.size(), warnings::toString);
        assertTrue(warnings.getFirst().startsWith("NXTCache.dll could not be loaded"), warnings::toString);
        assertTrue(warnings.getFirst().endsWith("not a library"), warnings::toString);
    }

    private NXTCache openWith(CacheOpening.LocalOpener<NXTCache> opener) {
        return JBotApplication.openNxtCacheOrNull(new CacheSource.LocalDirectory(dir, false), opener);
    }

    private List<String> warnings() {
        return logs.list.stream().filter(event -> event.getLevel() == Level.WARN)
                .map(ILoggingEvent::getFormattedMessage).toList();
    }

    private List<String> messages() {
        return logs.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }
}
