package com.botwithus.bot.core.cache;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.botwithus.bot.core.util.NativeCache;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * {@link CacheOpening#forHost()} with the real {@code NXTCache.dll}: the varp warm-up is
 * started and a damaged file is reported. The other tests of it use stand-ins, so only
 * this one sees that the real steps are the ones plugged in.
 *
 * <p>It skips when no DLL is deployed, as in CI. The cache is a made-up one, so no game
 * is needed.</p>
 */
class NXTCacheForHostLiveTest {

    private static final long NO_SUCH_PID = 999_999_989L;
    private static final long WARMUP_WAIT_SECONDS = 60;
    private static final long POLL_MILLIS = 10;

    @TempDir
    Path dir;

    private final ListAppender<ILoggingEvent> warnings = new ListAppender<>();
    // rule-exception: {rule:no-casts} - attaching an appender needs logback's own Logger,
    // which the SLF4J facade cannot express.
    private final Logger logger = (Logger) LoggerFactory.getLogger(CacheFileCheck.class);
    private final String previousPath = System.getProperty(CacheSourceResolver.PATH_PROPERTY);

    @BeforeAll
    static void requireAVarpCapableLibrary() {
        assumeTrue(NativeCache.locateNxtCacheDll().isPresent(), "no NXTCache.dll deployed");
        assumeTrue(NXTCache.supportsVarpInfo(), "this NXTCache.dll has no nxt_get_varp_info");
    }

    @BeforeEach
    void nameADamagedCache() throws IOException {
        Files.writeString(dir.resolve("js5-2.jcache"), "SQLite format 3\0");
        Files.createFile(dir.resolve("js5-19.jcache"));
        System.setProperty(CacheSourceResolver.PATH_PROPERTY, dir.toString());
        warnings.start();
        logger.addAppender(warnings);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(warnings);
        if (previousPath == null) {
            System.clearProperty(CacheSourceResolver.PATH_PROPERTY);
        } else {
            System.setProperty(CacheSourceResolver.PATH_PROPERTY, previousPath);
        }
    }

    @Test
    void openForHost_reportsTheDamageAndWarmsTheCache() throws IOException, InterruptedException {
        try (NXTCache cache = NXTCache.openForHost(NO_SUCH_PID)) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WARMUP_WAIT_SECONDS);
            while (!cache.isVarpInfoWarm()) {
                assertTrue(System.nanoTime() < deadline, "the varp warm-up was not started");
                Thread.sleep(POLL_MILLIS);
            }
        }
        assertEquals(1, warnings.list.size(), warnings.list::toString);
    }
}
