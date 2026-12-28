package com.botwithus.bot.core.gameval;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.botwithus.bot.api.gameval.GamevalIndex;
import com.botwithus.bot.api.gameval.GamevalType;
import com.botwithus.bot.core.cache.CacheSource;
import com.botwithus.bot.core.cache.GamevalIndexVersion;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Clients on two installs sharing one native directory: real sqlite files and real
 * background builds, with a fake cache source per install in place of {@code NXTCache.dll}.
 */
class GamevalIndexesTest {

    private static final int VERSION_A = 1700;
    private static final int VERSION_B = 1729;
    private static final int SHIPPED_MARKER = 1;
    private static final int MARKER_A = 2;
    private static final int MARKER_B = 3;
    private static final int OVERRIDE_MARKER = 4;
    private static final long CLIENT_A = 10;
    private static final long SECOND_CLIENT_A = 11;
    private static final long CLIENT_B = 20;
    private static final long NO_CACHE_CLIENT = 30;
    private static final long BETA_CLIENT = 40;
    private static final long TIMEOUT_SECONDS = 10;

    @TempDir
    Path dir;

    private final Map<Long, CacheSource> sources = new ConcurrentHashMap<>();
    private final Map<Path, GamevalCacheSource> caches = new ConcurrentHashMap<>();
    /** Every index file opened, in order. */
    private final List<Path> opened = new CopyOnWriteArrayList<>();
    private final List<SqliteGamevalIndex> openIndexes = new CopyOnWriteArrayList<>();
    private final ExecutorService builds = Executors.newVirtualThreadPerTaskExecutor();
    private GamevalFixtures.FakeSource cacheA;
    private GamevalFixtures.FakeSource cacheB;
    private GamevalIndexes indexes;

    @BeforeEach
    void setUp() {
        GamevalFixtures.writeDb(shipped(), Optional.empty(), SHIPPED_MARKER);
        cacheA = GamevalFixtures.FakeSource.probing(VERSION_A, MARKER_A);
        cacheB = GamevalFixtures.FakeSource.probing(VERSION_B, MARKER_B);
        install("A", cacheA, CLIENT_A, SECOND_CLIENT_A);
        install("B", cacheB, CLIENT_B);
        sources.put(NO_CACHE_CLIENT, new CacheSource.Unavailable("none in this test", false));
        sources.put(BETA_CLIENT, new CacheSource.Unavailable("none in this test", false, true));
        indexes = indexes(Optional.empty());
    }

    @AfterEach
    void tearDown() {
        indexes.close();
        builds.close();
        openIndexes.forEach(SqliteGamevalIndex::close);
    }

    private Path shipped() {
        return dir.resolve("gameval.sqlite");
    }

    private LocalGamevalStore store() {
        return new LocalGamevalStore(dir.resolve(LocalGamevalStore.DIR_NAME), 1, pid -> true);
    }

    private void install(String name, GamevalCacheSource cache, long... clients) {
        Path directory = dir.resolve(name);
        caches.put(directory, cache);
        for (long client : clients) {
            sources.put(client, new CacheSource.LocalDirectory(directory, false));
        }
    }

    private GamevalIndexes indexes(Optional<Path> override) {
        return new GamevalIndexes(() -> override.map(this::open), sources::get,
                directory -> GamevalIndexes.own(host(caches.get(directory))),
                () -> HostGamevals.openShipped(shipped(), this::open));
    }

    private HostGamevals host(GamevalCacheSource cache) {
        return new HostGamevals(Optional::empty, shipped(), store(),
                () -> new GamevalSourceOpener.Opening.Opened(cache), this::open, builds,
                new HostGamevals.PeerWait(Duration.ofSeconds(TIMEOUT_SECONDS), Duration.ofMillis(5)));
    }

    private GamevalIndex open(Path file) {
        opened.add(file);
        SqliteGamevalIndex index = SqliteGamevalIndex.open(file);
        openIndexes.add(index);
        return index;
    }

    private long timesOpened(Path file) {
        return opened.stream().filter(file::equals).count();
    }

    private static OptionalInt marker(GamevalIndex index) {
        return index.id(GamevalType.ITEM, GamevalFixtures.MARKER_NAME);
    }

    private void awaitBuilds() throws InterruptedException {
        builds.shutdown();
        assertTrue(builds.awaitTermination(TIMEOUT_SECONDS, TimeUnit.SECONDS), "a build did not finish");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void clientsOnTwoInstalls_readTheirOwnNamesInEitherOrder(boolean isAFirst) throws InterruptedException {
        long first = isAFirst ? CLIENT_A : CLIENT_B;
        long second = isAFirst ? CLIENT_B : CLIENT_A;

        indexes.forClient(first);
        indexes.forClient(second);
        GamevalIndex a = indexes.forClient(CLIENT_A);
        GamevalIndex b = indexes.forClient(CLIENT_B);
        awaitBuilds();

        assertAll(
                () -> assertEquals(OptionalInt.of(MARKER_A), marker(a)),
                () -> assertEquals(OptionalInt.of(MARKER_B), marker(b)),
                () -> assertTrue(store().published(VERSION_A).isPresent()),
                () -> assertTrue(store().published(VERSION_B).isPresent()));
    }

    @Test
    void clientsOnOneInstall_shareOneIndexAndOneBuild() throws InterruptedException {
        GamevalIndex first = indexes.forClient(CLIENT_A);
        GamevalIndex second = indexes.forClient(SECOND_CLIENT_A);
        awaitBuilds();

        assertAll(
                () -> assertSame(first, second),
                () -> assertEquals(1, cacheA.builds().size()),
                () -> assertEquals(1, timesOpened(store().publishedPath(VERSION_A))));
    }

    @Test
    void twoInstallsOnOneVersion_buildItOnce() throws InterruptedException {
        GamevalFixtures.FakeSource sameVersion = GamevalFixtures.FakeSource.probing(VERSION_A, MARKER_A);
        install("B", sameVersion, CLIENT_B);

        GamevalIndex a = indexes.forClient(CLIENT_A);
        GamevalIndex b = indexes.forClient(CLIENT_B);
        awaitBuilds();

        assertAll(
                () -> assertNotSame(a, b),
                () -> assertEquals(1, cacheA.builds().size() + sameVersion.builds().size()),
                () -> assertEquals(OptionalInt.of(MARKER_A), marker(a)),
                () -> assertEquals(OptionalInt.of(MARKER_A), marker(b)));
    }

    @Test
    void aSecondInstallConnectingDuringABuild_isNotHeldUpAndThenBuildsItsOwn() throws InterruptedException {
        SlowSource slowA = new SlowSource(cacheA);
        install("A", slowA, CLIENT_A);

        GamevalIndex a = indexes.forClient(CLIENT_A);
        slowA.awaitBuildStart();
        GamevalIndex b = indexes.forClient(CLIENT_B);
        assertAll("both read the shipped index while A builds",
                () -> assertEquals(OptionalInt.of(SHIPPED_MARKER), marker(a)),
                () -> assertEquals(OptionalInt.of(SHIPPED_MARKER), marker(b)),
                () -> assertTrue(cacheB.builds().isEmpty(), "builds run one at a time"));
        slowA.finish();
        awaitBuilds();

        assertAll(
                () -> assertEquals(OptionalInt.of(MARKER_A), marker(a)),
                () -> assertEquals(OptionalInt.of(MARKER_B), marker(b)));
    }

    @Test
    void clientsWithNoCache_shareOneShippedIndexAndAffectNobodyElse() throws InterruptedException {
        GamevalIndex first = indexes.forClient(NO_CACHE_CLIENT);
        GamevalIndex a = indexes.forClient(CLIENT_A);
        awaitBuilds();
        long opensBefore = timesOpened(shipped());

        GamevalIndex again = indexes.forClient(NO_CACHE_CLIENT);

        assertAll(
                () -> assertEquals(OptionalInt.of(SHIPPED_MARKER), marker(first)),
                () -> assertEquals(OptionalInt.of(MARKER_A), marker(a)),
                () -> assertSame(first, again),
                () -> assertEquals(opensBefore, timesOpened(shipped()), "a reconnect must not open the file again"));
    }

    @Test
    void aClientWithNoCache_isToldOnceAtInfoThatItReadsTheShippedIndex() {
        String line = infoLoggedFor(NO_CACHE_CLIENT);
        assertTrue(line.contains(NO_CACHE_CLIENT + " has no game cache"), line);
    }

    @Test
    void aBetaClientWithNoCache_readsNoNamesAndAffectsNobodyElse() throws InterruptedException {
        GamevalIndex before = indexes.forClient(NO_CACHE_CLIENT);
        GamevalIndex beta = indexes.forClient(BETA_CLIENT);
        GamevalIndex after = indexes.forClient(NO_CACHE_CLIENT);
        GamevalIndex a = indexes.forClient(CLIENT_A);
        awaitBuilds();

        assertAll(
                () -> assertFalse(beta.isAvailable()),
                () -> assertEquals(OptionalInt.empty(), marker(beta)),
                () -> assertEquals(OptionalInt.of(SHIPPED_MARKER), marker(before)),
                () -> assertSame(before, after),
                () -> assertEquals(OptionalInt.of(MARKER_A), marker(a)));
    }

    @Test
    void aBetaClientWithNoCache_isToldOnceAtInfoThatItReadsNoNames() {
        String line = infoLoggedFor(BETA_CLIENT);
        assertTrue(line.contains(BETA_CLIENT + " is the beta client"), line);
        assertTrue(line.contains("it reads none"), line);
    }

    @Test
    void aBetaClientWhoseCacheAppearsLater_readsItOnItsNextConnection() throws InterruptedException {
        indexes.forClient(BETA_CLIENT);
        install("B", cacheB, BETA_CLIENT);

        GamevalIndex next = indexes.forClient(BETA_CLIENT);
        awaitBuilds();

        assertEquals(OptionalInt.of(MARKER_B), marker(next));
    }

    /** The one line logged for a client that connects, which must be at info. */
    private String infoLoggedFor(long client) {
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        // rule-exception: {rule:no-casts} - attaching an appender needs logback's own Logger,
        // which the SLF4J facade cannot express.
        Logger logger = (Logger) LoggerFactory.getLogger(GamevalIndexes.class);
        logs.start();
        logger.addAppender(logs);
        try {
            indexes.forClient(client);
        } finally {
            logger.detachAppender(logs);
        }
        assertEquals(List.of(Level.INFO), logs.list.stream().map(ILoggingEvent::getLevel).toList());
        return logs.list.getFirst().getFormattedMessage();
    }

    @Test
    void aClientWhoseCacheAppearsLater_readsItOnItsNextConnection() throws InterruptedException {
        indexes.forClient(NO_CACHE_CLIENT);
        install("A", cacheA, NO_CACHE_CLIENT);

        GamevalIndex next = indexes.forClient(NO_CACHE_CLIENT);
        awaitBuilds();

        assertEquals(OptionalInt.of(MARKER_A), marker(next));
    }

    @Test
    void aCacheWithNoNamesYet_isAskedAgainOnTheNextConnection() throws InterruptedException {
        install("A", new GamevalFixtures.FakeSource(new GamevalIndexVersion.Absent(), MARKER_A, false), CLIENT_A);
        GamevalIndex before = indexes.forClient(CLIENT_A);
        install("A", cacheA, CLIENT_A);

        GamevalIndex after = indexes.forClient(CLIENT_A);
        awaitBuilds();

        assertAll(
                () -> assertEquals(OptionalInt.of(SHIPPED_MARKER), marker(before)),
                () -> assertEquals(OptionalInt.of(MARKER_A), marker(after)));
    }

    @Test
    void anOverride_isTheOneIndexForEveryClientAndNoCacheIsLookedFor() {
        Path override = GamevalFixtures.writeDb(dir.resolve("override.sqlite"), Optional.empty(), OVERRIDE_MARKER);
        sources.clear();
        caches.clear();
        indexes = new GamevalIndexes(() -> Optional.of(open(override)),
                pid -> {
                    throw new AssertionError("an override must not look for a cache");
                },
                directory -> {
                    throw new AssertionError("an override must not open a cache");
                },
                () -> {
                    throw new AssertionError("an override must not open the shipped index");
                });

        GamevalIndex a = indexes.forClient(CLIENT_A);

        assertAll(
                () -> assertSame(a, indexes.forClient(CLIENT_B)),
                () -> assertEquals(OptionalInt.of(OVERRIDE_MARKER), marker(a)),
                () -> assertEquals(1, timesOpened(override)),
                () -> assertTrue(Files.notExists(dir.resolve(LocalGamevalStore.DIR_NAME))));
    }

    @Test
    void close_closesEveryIndexIncludingOneStillBuilding() throws InterruptedException {
        SlowSource slowB = new SlowSource(cacheB);
        install("B", slowB, CLIENT_B);
        indexes.forClient(CLIENT_A);
        indexes.forClient(NO_CACHE_CLIENT);
        GamevalIndex b = indexes.forClient(CLIENT_B);
        slowB.awaitBuildStart();

        indexes.close();
        assertEquals(OptionalInt.empty(), marker(b), "closed at once, without waiting for its build");
        slowB.finish();
        awaitBuilds();

        List<Path> stillOpen = opened.stream()
                .filter(file -> !openIndexes.get(opened.indexOf(file)).isClosed()).toList();
        assertAll(
                () -> assertTrue(openIndexes.stream().allMatch(SqliteGamevalIndex::isClosed), "open: " + stillOpen),
                () -> assertEquals(1, timesOpened(store().publishedPath(VERSION_B)), "B's build did finish"));
    }

    @Test
    void close_closesTheOverride() {
        Path override = GamevalFixtures.writeDb(dir.resolve("override.sqlite"), Optional.empty(), OVERRIDE_MARKER);
        indexes = indexes(Optional.of(override));
        indexes.forClient(CLIENT_A);

        indexes.close();

        assertTrue(openIndexes.getFirst().isClosed());
    }

    @Test
    void aClientConnectingAfterClose_getsAnOpenIndex() throws InterruptedException {
        indexes.forClient(CLIENT_A);
        indexes.forClient(NO_CACHE_CLIENT);
        indexes.close();

        GamevalIndex a = indexes.forClient(CLIENT_A);
        GamevalIndex none = indexes.forClient(NO_CACHE_CLIENT);
        awaitBuilds();

        assertAll(
                () -> assertEquals(OptionalInt.of(MARKER_A), marker(a)),
                () -> assertEquals(OptionalInt.of(SHIPPED_MARKER), marker(none)));
    }

    /** A source whose build waits for the test. */
    private static final class SlowSource implements GamevalCacheSource {

        private final GamevalCacheSource source;
        private final CountDownLatch started = new CountDownLatch(1);
        private final CountDownLatch mayFinish = new CountDownLatch(1);

        SlowSource(GamevalCacheSource source) {
            this.source = source;
        }

        void awaitBuildStart() throws InterruptedException {
            assertTrue(started.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "the build did not start");
        }

        void finish() {
            mayFinish.countDown();
        }

        @Override
        public GamevalIndexVersion probe() {
            return source.probe();
        }

        @Override
        public void build(Path out) {
            started.countDown();
            try {
                assertTrue(mayFinish.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "the test never let the build finish");
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            source.build(out);
        }

        @Override
        public void close() {
            source.close();
        }
    }
}
