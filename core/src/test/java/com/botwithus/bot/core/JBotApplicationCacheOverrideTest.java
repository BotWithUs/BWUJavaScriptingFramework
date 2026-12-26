package com.botwithus.bot.core;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.botwithus.bot.core.cache.CacheSourceResolver;
import com.botwithus.bot.core.cache.NXTCache;
import com.botwithus.bot.core.gameval.HostGamevals;
import com.botwithus.bot.core.util.NativeCache;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * What the single-client entry point does with a wrong {@code -Dnxtcache.path}. It
 * loads {@code NXTCache.dll} before it looks for a cache, so this skips where no DLL
 * is deployed; the CLI's half, {@code CliContextCacheHandleTest}, needs none.
 */
class JBotApplicationCacheOverrideTest {

    /** Not a real Windows pid (those are multiples of 4). */
    private static final long CLIENT_PID = 999_999_989L;

    private final String previousOverride = System.getProperty(CacheSourceResolver.PATH_PROPERTY);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    // rule-exception: {rule:no-casts} - attaching an appender needs logback's own Logger,
    // which the SLF4J facade cannot express.
    private final Logger hostLogger = (Logger) LoggerFactory.getLogger("com.botwithus.bot");

    @BeforeEach
    void setUp() {
        assumeTrue(NativeCache.locateNxtCacheDll().isPresent(), "no NXTCache.dll deployed");
        logs.list = new CopyOnWriteArrayList<>();
        logs.start();
        hostLogger.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        hostLogger.detachAppender(logs);
        if (previousOverride == null) {
            System.clearProperty(CacheSourceResolver.PATH_PROPERTY);
        } else {
            System.setProperty(CacheSourceResolver.PATH_PROPERTY, previousOverride);
        }
    }

    @Test
    void aWrongPathOverride_opensNothingAndIsLoggedOnceAsAnError(@TempDir Path dir) {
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
    }
}
