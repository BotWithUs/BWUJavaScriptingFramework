package com.botwithus.bot.core;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.botwithus.bot.core.cache.CacheOpening;
import com.botwithus.bot.core.cache.CacheSource;
import com.botwithus.bot.core.cache.CacheSourceResolver;
import com.botwithus.bot.core.cache.NXTCache;
import com.botwithus.bot.core.gameval.HostGamevals;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the single-client entry point logs about a cache it cannot fully use. The CLI's
 * half is {@code CliContextCacheHandleTest}.
 *
 * <p>Nothing here may make the host look for {@code NXTCache.dll}. It does that once in a
 * JVM, and the home folder here is an empty one, so every later test in this JVM would be
 * without the DLL. {@link HostWithoutLibraryTest} covers a DLL that does not load.</p>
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

    @Test
    void aCacheThatDoesNotOpen_isReportedEvenWhenTheFailureHasNoMessage() {
        NXTCache cache = openWith(directory -> {
            throw new IOException();
        });

        assertNull(cache);
        List<String> warnings = warnings();
        assertEquals(1, warnings.size(), warnings::toString);
        assertTrue(warnings.getFirst().startsWith("NXTCache failed to open"), warnings::toString);
        assertTrue(warnings.getFirst().endsWith("java.io.IOException"), warnings::toString);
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
