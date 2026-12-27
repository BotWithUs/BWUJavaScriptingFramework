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
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What happens after a background build that did not work: the waits, the tries that
 * follow and how closing ends them. Real sqlite files, with a scripted cache in place of
 * {@code NXTCache.dll}. Tests that need no second thread run the background half inline,
 * with waits of a millisecond; tests about waiting use {@link #FOREVER} and never sit it out.
 */
class GamevalBuildRetryTest {

    private static final int VERSION = 1729;
    private static final int NEXT_VERSION = 1730;
    private static final int UNUSED_VERSION = 1600;
    private static final int SHIPPED_MARKER = 1;
    private static final int BUILT_MARKER = 2;
    private static final int PEER_MARKER = 3;
    private static final int OTHER_MARKER = 4;
    private static final long CLIENT = 10;
    private static final long SECOND_CLIENT = 11;
    private static final long OTHER_INSTALL_CLIENT = 20;
    private static final String REFUSAL = "an archive is missing";
    private static final Duration SHORT = Duration.ofMillis(1);
    private static final Duration FOREVER = Duration.ofHours(1);
    private static final Duration LONG_UNUSED = LocalGamevalStore.KEEP_UNUSED.plusDays(1);
    private static final long TIMEOUT_SECONDS = 10;
    private static final long POLL_MILLIS = 2;
    private static final HostGamevals.PeerWait NO_PEER_WAIT =
            new HostGamevals.PeerWait(Duration.ZERO, Duration.ZERO);

    @TempDir
    Path dir;

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(HostGamevals.class.getPackageName());
    private final List<Thread> threads = new CopyOnWriteArrayList<>();
    private final List<SqliteGamevalIndex> openIndexes = new CopyOnWriteArrayList<>();
    private final Executor onItsOwnThread = command -> threads.add(Thread.ofVirtual().start(command));

    @BeforeEach
    void setUp() {
        logs.list = new CopyOnWriteArrayList<>();
        logs.start();
        logger.addAppender(logs);
        ship(Optional.empty());
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        logger.detachAppender(logs);
        for (Thread thread : threads) {
            thread.interrupt();
            assertTrue(thread.join(Duration.ofSeconds(TIMEOUT_SECONDS)), "a background thread is still running");
        }
        openIndexes.forEach(SqliteGamevalIndex::close);
    }

    // ---------------------------------------------------------- trying again

    @Test
    void aRefusedBuild_isTriedAgainOnANewlyOpenedSource() {
        ScriptedSource refused = refusing(VERSION, REFUSAL);
        ScriptedSource second = building(VERSION, BUILT_MARKER);
        AtomicBoolean wasFirstClosed = new AtomicBoolean();
        ScriptedCache cache = new ScriptedCache(() -> opened(refused), () -> {
            wasFirstClosed.set(refused.isClosed());
            return opened(second);
        });

        try (GamevalIndex index = inline(cache, times(1)).open()) {
            assertAll(
                    () -> assertEquals(OptionalInt.of(BUILT_MARKER), marker(index)),
                    () -> assertEquals(1, refused.builds(), "a source that refused is not asked again"),
                    () -> assertEquals(1, second.builds()),
                    () -> assertTrue(wasFirstClosed.get(), "the old source must be closed first"),
                    () -> assertTrue(second.isClosed()),
                    () -> assertEquals(1, warnings().size(), () -> "warnings: " + warnings()),
                    () -> assertTrue(warnings().getFirst().contains(REFUSAL)));
        }
    }

    @Test
    void aVersionThatChangedBetweenTries_isBuiltNamedAndSweptForTheNewOne() {
        Path unused = store().publishedPath(UNUSED_VERSION);
        ScriptedCache cache = new ScriptedCache(() -> opened(refusing(VERSION, REFUSAL)), () -> {
            publishedLongAgo(unused);
            publishedLongAgo(store().publishedPath(NEXT_VERSION - 1));
            return opened(building(NEXT_VERSION, BUILT_MARKER));
        });

        try (GamevalIndex index = inline(cache, times(1)).open()) {
            assertAll(
                    () -> assertEquals(OptionalInt.of(BUILT_MARKER), marker(index)),
                    () -> assertEquals(Optional.of(Integer.toString(NEXT_VERSION)),
                            index.meta(HostGamevals.INDEX_VERSION_KEY)),
                    () -> assertTrue(store().published(NEXT_VERSION).isPresent()),
                    () -> assertTrue(store().published(VERSION).isEmpty(), "the old version is swept, not kept"),
                    () -> assertFalse(Files.exists(unused)));
        }
    }

    @Test
    void aShippedFileThatNowMatches_isReadAndEndsTheRetries() throws IOException {
        Files.delete(shipped());
        ScriptedSource matching = building(NEXT_VERSION, BUILT_MARKER);
        ScriptedCache cache = new ScriptedCache(() -> opened(refusing(VERSION, REFUSAL)), () -> {
            ship(Optional.of(Integer.toString(NEXT_VERSION)));
            return opened(matching);
        });

        try (GamevalIndex index = inline(cache, times(3)).open()) {
            assertAll(
                    () -> assertEquals(OptionalInt.of(SHIPPED_MARKER), marker(index)),
                    () -> assertEquals(0, matching.builds()),
                    () -> assertTrue(matching.isClosed()),
                    () -> assertEquals(2, cache.opens()));
        }
    }

    @Test
    void aCacheThatCannotBeOpenedOrProbedOnARetry_isOnlyAFailedTry() {
        ScriptedSource absent = new ScriptedSource(GamevalIndexVersion.Absent::new, out -> { });
        ScriptedSource unprobed = new ScriptedSource(() -> {
            throw new IllegalStateException("the probe failed");
        }, out -> { });
        ScriptedCache cache = new ScriptedCache(
                () -> opened(refusing(VERSION, REFUSAL)),
                () -> new GamevalSourceOpener.Opening.Unavailable("the cache would not open"),
                () -> opened(absent),
                () -> opened(unprobed),
                () -> opened(building(VERSION, BUILT_MARKER)));

        try (GamevalIndex index = inline(cache, times(4)).open()) {
            assertAll(
                    () -> assertEquals(OptionalInt.of(BUILT_MARKER), marker(index)),
                    () -> assertEquals(5, cache.opens()),
                    () -> assertTrue(absent.isClosed()),
                    () -> assertTrue(unprobed.isClosed()));
        }
    }

    @Test
    void aFileAPeerPublishedBetweenTries_isUsedWithoutABuild() {
        ScriptedSource second = building(VERSION, BUILT_MARKER);
        ScriptedCache cache = new ScriptedCache(() -> opened(refusing(VERSION, REFUSAL)), () -> {
            published(VERSION, PEER_MARKER);
            return opened(second);
        });

        try (GamevalIndex index = inline(cache, times(1)).open()) {
            assertAll(
                    () -> assertEquals(OptionalInt.of(PEER_MARKER), marker(index)),
                    () -> assertEquals(0, second.builds()),
                    () -> assertTrue(second.isClosed()));
        }
    }

    @Test
    void aDamagedFileFoundOnARetry_isRebuiltInThatTry() {
        ScriptedCache cache = new ScriptedCache(() -> opened(refusing(VERSION, REFUSAL)), () -> {
            writeString(store().publishedPath(VERSION), "not a database");
            return opened(building(VERSION, BUILT_MARKER));
        });

        try (GamevalIndex index = inline(cache, times(1)).open()) {
            assertEquals(OptionalInt.of(BUILT_MARKER), marker(index));
        }
    }

    @Test
    void aBuildLockThatStaysTaken_isAFailedTryAndTriedAgain() throws IOException {
        LocalGamevalStore.BuildLock peerLock = store().tryLockForBuild().orElseThrow();
        ScriptedSource first = building(VERSION, BUILT_MARKER);
        ScriptedCache cache = new ScriptedCache(() -> opened(first), () -> {
            peerLock.close();
            return opened(building(VERSION, BUILT_MARKER));
        });

        try (GamevalIndex index = inline(cache, times(1)).open()) {
            assertAll(
                    () -> assertEquals(OptionalInt.of(BUILT_MARKER), marker(index)),
                    () -> assertEquals(0, first.builds(), "the lock was taken"),
                    () -> assertEquals(1, warnings().size(), () -> "warnings: " + warnings()));
        } finally {
            peerLock.close();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aShippedFileThatIsMissingOrDamaged_doesNotStopARetryFromBuilding(boolean isMissing) throws IOException {
        Files.delete(shipped());
        if (!isMissing) {
            writeString(shipped(), "not a database");
        }
        ScriptedCache cache = new ScriptedCache(() -> opened(refusing(VERSION, REFUSAL)),
                () -> opened(building(VERSION, BUILT_MARKER)));

        try (GamevalIndex index = inline(cache, times(1)).open()) {
            assertEquals(OptionalInt.of(BUILT_MARKER), marker(index));
        }
    }

    @Test
    void aStoreThatCannotBeWritten_isAFailedTryAndTriedAgain() {
        Path notADirectory = dir.resolve(LocalGamevalStore.DIR_NAME);
        writeString(notADirectory, "in the way");
        ScriptedCache cache = new ScriptedCache(() -> opened(building(VERSION, BUILT_MARKER)), () -> {
            LocalGamevalStore.deleteQuietly(notADirectory);
            return opened(building(VERSION, BUILT_MARKER));
        });

        try (GamevalIndex index = inline(cache, times(1)).open()) {
            assertAll(
                    () -> assertEquals(OptionalInt.of(BUILT_MARKER), marker(index)),
                    () -> assertEquals(2, cache.opens()));
        }
    }

    /** A wait is never cut short, so every gap between two tries is at least as long as its own wait. */
    @Test
    void theWaits_areUsedInOrder() {
        List<Duration> waits = List.of(SHORT, Duration.ofMillis(50), Duration.ofMillis(100));
        List<Long> openedAt = new CopyOnWriteArrayList<>();
        ScriptedCache cache = new ScriptedCache(() -> {
            openedAt.add(System.nanoTime());
            return opened(refusing(VERSION, REFUSAL));
        });

        inline(cache, waits).open().close();

        assertEquals(waits.size() + 1, openedAt.size());
        for (int i = 0; i < waits.size(); i++) {
            Duration gap = Duration.ofNanos(openedAt.get(i + 1) - openedAt.get(i));
            assertTrue(gap.compareTo(waits.get(i)) >= 0, "wait " + i + " took " + gap + " instead of " + waits.get(i));
        }
    }

    // ---------------------------------------------------------- giving up

    @Test
    void aBuildRefusedEveryTime_endsAfterTheLastWaitWithAWarning() {
        int retries = 8;
        List<ScriptedSource> sources = new CopyOnWriteArrayList<>();
        ScriptedCache cache = new ScriptedCache(() -> {
            ScriptedSource source = refusing(VERSION, REFUSAL);
            sources.add(source);
            return opened(source);
        });

        try (GamevalIndex index = inline(cache, times(retries)).open()) {
            assertAll(
                    () -> assertEquals(OptionalInt.of(SHIPPED_MARKER), marker(index)),
                    () -> assertEquals(retries + 1, sources.stream().mapToInt(ScriptedSource::builds).sum()),
                    () -> assertTrue(sources.stream().allMatch(ScriptedSource::isClosed)),
                    () -> assertEquals(2, warnings().size(), () -> "warnings: " + warnings()),
                    () -> assertTrue(warnings().getLast().contains("giving up")),
                    () -> assertTrue(logs.list.stream().allMatch(event -> event.getThrowableProxy() == null),
                            "no stack traces"),
                    () -> assertEquals(List.of(), leftovers()));
        }
    }

    /** The library puts details in its reasons, such as a file name, that can differ on every try. */
    @Test
    void reasonsThatAllDiffer_giveOneWarningAtTheStartAndOneAtTheEnd() {
        int retries = 8;
        AtomicInteger tries = new AtomicInteger();
        ScriptedCache cache = new ScriptedCache(() -> opened(refusing(VERSION, "refusal " + tries.incrementAndGet())));

        inline(cache, times(retries)).open().close();

        assertAll(
                () -> assertEquals(retries + 1, cache.opens()),
                () -> assertEquals(2, warnings().size(), () -> "warnings: " + warnings()),
                () -> assertTrue(warnings().getFirst().endsWith("refusal 1"), () -> "warnings: " + warnings()),
                () -> assertTrue(warnings().getLast().contains("giving up"), () -> "warnings: " + warnings()),
                () -> assertTrue(warnings().getLast().endsWith("refusal " + tries.get()),
                        () -> "warnings: " + warnings()));
    }

    @Test
    void aFailureWithNoMessage_isReportedByItsType() {
        ScriptedCache cache = new ScriptedCache(() -> opened(new ScriptedSource(present(VERSION), out -> {
            throw new IllegalStateException();
        })));

        inline(cache, times(1)).open().close();

        assertTrue(warnings().getFirst().endsWith(IllegalStateException.class.getName()),
                () -> "warnings: " + warnings());
    }

    static Stream<Throwable> failuresNoRetryCanFix() {
        return Stream.of(new UnsatisfiedLinkError("no such symbol"), new NoClassDefFoundError("NXTCache"),
                new UnsupportedOperationException("no builder in this library"));
    }

    @ParameterizedTest
    @MethodSource("failuresNoRetryCanFix")
    void aLibraryThatCannotBuildAtAll_isNotTriedAgain(Throwable failure) {
        ScriptedSource broken = new ScriptedSource(present(VERSION), out -> {
            writeString(out, "half a file");
            throwUnchecked(failure);
        });
        ScriptedCache cache = new ScriptedCache(() -> opened(broken));

        try (GamevalIndex index = inline(cache, times(3)).open()) {
            assertAll(
                    () -> assertEquals(OptionalInt.of(SHIPPED_MARKER), marker(index)),
                    () -> assertEquals(1, cache.opens()),
                    () -> assertTrue(broken.isClosed()),
                    () -> assertEquals(1, warnings().size(), () -> "warnings: " + warnings()),
                    () -> assertEquals(List.of(), leftovers()));
        }
    }

    @Test
    void aHostRunningForReal_triesAgainForAboutThreeHours() throws InterruptedException {
        ScriptedCache cache = new ScriptedCache(() -> opened(refusing(VERSION, REFUSAL)));
        HostGamevals host = new HostGamevals(Optional::empty, shipped(), store(), cache, this::open,
                onItsOwnThread, NO_PEER_WAIT);

        try (SwappableGamevalIndex index = host.open()) {
            awaitWaiting(threads.getFirst());
            assertEquals(OptionalInt.of(SHIPPED_MARKER), marker(index));
        }

        assertEquals(Stream.of(1, 2, 5, 10, 20, 30, 60, 60).map(Duration::ofMinutes).toList(),
                HostGamevals.DEFAULT_RETRY_WAITS);
    }

    // ---------------------------------------------------------- closing

    @Test
    void whileWaiting_nothingIsHeldAndClosingEndsItAtOnce() throws Exception {
        ScriptedSource refused = refusing(VERSION, REFUSAL);
        ScriptedCache cache = new ScriptedCache(() -> opened(refused));
        SwappableGamevalIndex index = threaded(cache, NO_PEER_WAIT, List.of(FOREVER)).open();
        awaitWaiting(threads.getFirst());

        assertTrue(refused.isClosed(), "no cache handle may stay open during the wait");
        Optional<LocalGamevalStore.BuildLock> lock = store().tryLockForBuild();
        lock.ifPresent(LocalGamevalStore.BuildLock::close);
        assertTrue(lock.isPresent(), "the build lock may not be held during the wait");
        index.close();
        joinAll();

        assertAll(
                () -> assertEquals(1, cache.opens()),
                () -> assertTrue(openIndexes.stream().allMatch(SqliteGamevalIndex::isClosed)));
    }

    /** Closes with no pause, so over many runs it lands before, during and after the wait begins. */
    @Test
    void closingAroundTheStartOfTheWait_isNeverMissed() throws Exception {
        int rounds = 50;
        for (int round = 0; round < rounds; round++) {
            CountDownLatch isBuilding = new CountDownLatch(1);
            ScriptedCache cache = new ScriptedCache(() -> opened(new ScriptedSource(present(VERSION), out -> {
                isBuilding.countDown();
                throw new IllegalStateException(REFUSAL);
            })));
            SwappableGamevalIndex index = threaded(cache, NO_PEER_WAIT, List.of(FOREVER)).open();
            await(isBuilding);
            index.close();
            joinAll();
            assertEquals(1, cache.opens());
        }
    }

    @Test
    void closingDuringARetriedBuild_letsItFinishWithoutInstallingIt() throws Exception {
        CountDownLatch isBuilding = new CountDownLatch(1);
        CountDownLatch mayFinish = new CountDownLatch(1);
        ScriptedCache cache = new ScriptedCache(() -> opened(refusing(VERSION, REFUSAL)),
                () -> opened(new ScriptedSource(present(VERSION), out -> {
                    isBuilding.countDown();
                    await(mayFinish);
                    writeBuilt(out, VERSION, BUILT_MARKER);
                })));
        SwappableGamevalIndex index = threaded(cache, NO_PEER_WAIT, times(3)).open();
        GamevalIndex before = index.current();
        await(isBuilding);

        index.close();
        mayFinish.countDown();
        joinAll();

        assertAll(
                () -> assertSame(before, index.current(), "a closed index takes no new names"),
                () -> assertTrue(store().published(VERSION).isPresent(), "the build itself did finish"),
                () -> assertEquals(2, cache.opens()),
                () -> assertTrue(openIndexes.stream().allMatch(SqliteGamevalIndex::isClosed)));
    }

    @Test
    void aBuildThatFailsAfterClosing_isNeitherReportedNorTriedAgain() throws Exception {
        CountDownLatch isBuilding = new CountDownLatch(1);
        CountDownLatch mayFinish = new CountDownLatch(1);
        ScriptedSource source = new ScriptedSource(present(VERSION), out -> {
            isBuilding.countDown();
            await(mayFinish);
            throw new IllegalStateException(REFUSAL);
        });
        ScriptedCache cache = new ScriptedCache(() -> opened(source));
        SwappableGamevalIndex index = threaded(cache, NO_PEER_WAIT, times(3)).open();
        await(isBuilding);

        index.close();
        mayFinish.countDown();
        joinAll();

        assertAll(
                () -> assertEquals(1, cache.opens()),
                () -> assertTrue(source.isClosed()),
                () -> assertEquals(List.of(), warnings()));
    }

    @Test
    void anIndexClosedWhileTheCacheOpens_startsNoBuild() throws Exception {
        CountDownLatch isOpening = new CountDownLatch(1);
        CountDownLatch mayOpen = new CountDownLatch(1);
        ScriptedSource second = building(VERSION, BUILT_MARKER);
        ScriptedCache cache = new ScriptedCache(() -> opened(refusing(VERSION, REFUSAL)), () -> {
            isOpening.countDown();
            await(mayOpen);
            return opened(second);
        });
        SwappableGamevalIndex index = threaded(cache, NO_PEER_WAIT, times(3)).open();
        await(isOpening);

        index.close();
        mayOpen.countDown();
        joinAll();

        assertAll(
                () -> assertEquals(0, second.builds()),
                () -> assertTrue(second.isClosed()),
                () -> assertEquals(2, cache.opens()));
    }

    @Test
    void closingWhileAnotherBuildHoldsTheLock_endsTheWaitForIt() throws Exception {
        LocalGamevalStore.BuildLock peerLock = store().tryLockForBuild().orElseThrow();
        ScriptedSource source = building(VERSION, BUILT_MARKER);
        ScriptedCache cache = new ScriptedCache(() -> opened(source));
        HostGamevals.PeerWait longWait = new HostGamevals.PeerWait(FOREVER, FOREVER);
        try {
            SwappableGamevalIndex index = threaded(cache, longWait, List.of(FOREVER)).open();
            awaitTrue(() -> threads.getFirst().getState() == Thread.State.TIMED_WAITING);
            index.close();
            joinAll();
        } finally {
            peerLock.close();
        }

        assertAll(
                () -> assertEquals(0, source.builds()),
                () -> assertTrue(source.isClosed()),
                () -> assertEquals(1, cache.opens()));
    }

    // ---------------------------------------------------------- several clients

    @Test
    void twoClientsOnOneInstall_shareOneRunOfRetries() throws Exception {
        CountDownLatch mayRetry = new CountDownLatch(1);
        ScriptedCache cache = new ScriptedCache(() -> opened(refusing(VERSION, REFUSAL)), () -> {
            await(mayRetry);
            return opened(building(VERSION, BUILT_MARKER));
        });
        try (GamevalIndexes indexes = indexes(Map.of(installed("A"), threaded(cache, NO_PEER_WAIT, times(3))),
                Map.of(CLIENT, "A", SECOND_CLIENT, "A"))) {
            GamevalIndex first = indexes.forClient(CLIENT);
            GamevalIndex second = indexes.forClient(SECOND_CLIENT);
            assertEquals(OptionalInt.of(SHIPPED_MARKER), marker(second));
            mayRetry.countDown();
            joinAll();

            assertAll(
                    () -> assertSame(first, second),
                    () -> assertEquals(1, threads.size(), "one background task per install"),
                    () -> assertEquals(2, cache.opens()),
                    () -> assertEquals(OptionalInt.of(BUILT_MARKER), marker(first)));
        }
    }

    @Test
    void anInstallThatIsRefused_neverReadsAnotherInstallsNames() throws Exception {
        CountDownLatch mayRetry = new CountDownLatch(1);
        ScriptedCache refused = new ScriptedCache(() -> opened(refusing(VERSION, REFUSAL)), () -> {
            await(mayRetry);
            return opened(building(VERSION, BUILT_MARKER));
        });
        ScriptedCache fine = new ScriptedCache(() -> opened(building(NEXT_VERSION, OTHER_MARKER)));
        HostGamevals.PeerWait turns =
                new HostGamevals.PeerWait(Duration.ofSeconds(TIMEOUT_SECONDS), Duration.ofMillis(POLL_MILLIS));
        try (GamevalIndexes indexes = indexes(
                Map.of(installed("A"), threaded(refused, turns, times(1)),
                        installed("B"), threaded(fine, turns, times(1))),
                Map.of(CLIENT, "A", OTHER_INSTALL_CLIENT, "B"))) {
            GamevalIndex a = indexes.forClient(CLIENT);
            GamevalIndex b = indexes.forClient(OTHER_INSTALL_CLIENT);
            join(threads.get(1));
            assertAll("the healthy install is ready while the other still waits",
                    () -> assertEquals(OptionalInt.of(SHIPPED_MARKER), marker(a)),
                    () -> assertEquals(OptionalInt.of(OTHER_MARKER), marker(b)));
            mayRetry.countDown();
            joinAll();

            assertAll(
                    () -> assertEquals(OptionalInt.of(BUILT_MARKER), marker(a)),
                    () -> assertEquals(OptionalInt.of(OTHER_MARKER), marker(b)));
        }
    }

    // ---------------------------------------------------------- fixture

    private Path shipped() {
        return dir.resolve("gameval.sqlite");
    }

    private void ship(Optional<String> version) {
        GamevalFixtures.writeDb(shipped(), version, SHIPPED_MARKER);
    }

    private LocalGamevalStore store() {
        return new LocalGamevalStore(dir.resolve(LocalGamevalStore.DIR_NAME), 1, pid -> true);
    }

    private Path installed(String name) {
        return dir.resolve(name);
    }

    private HostGamevals inline(GamevalSourceOpener cache, List<Duration> waits) {
        return host(cache, Runnable::run, NO_PEER_WAIT, waits);
    }

    private HostGamevals threaded(GamevalSourceOpener cache, HostGamevals.PeerWait peerWait, List<Duration> waits) {
        return host(cache, onItsOwnThread, peerWait, waits);
    }

    private HostGamevals host(GamevalSourceOpener cache, Executor background, HostGamevals.PeerWait peerWait,
                              List<Duration> waits) {
        return new HostGamevals(Optional::empty, shipped(), store(), cache, this::open, background, peerWait, waits);
    }

    private GamevalIndexes indexes(Map<Path, HostGamevals> hosts, Map<Long, String> installOfClient) {
        return new GamevalIndexes(Optional::empty,
                pid -> new CacheSource.LocalDirectory(installed(installOfClient.get(pid)), false),
                directory -> GamevalIndexes.own(hosts.get(directory)),
                () -> HostGamevals.openShipped(shipped(), this::open));
    }

    private GamevalIndex open(Path file) {
        SqliteGamevalIndex index = SqliteGamevalIndex.open(file);
        openIndexes.add(index);
        return index;
    }

    private static List<Duration> times(int retries) {
        return Collections.nCopies(retries, SHORT);
    }

    private static OptionalInt marker(GamevalIndex index) {
        return index.id(GamevalType.ITEM, GamevalFixtures.MARKER_NAME);
    }

    private void published(int version, int marker) {
        createDirectory(store().publishedPath(version).getParent());
        writeBuilt(store().publishedPath(version), version, marker);
    }

    private static void publishedLongAgo(Path file) {
        writeString(file, "x");
        try {
            Files.setLastModifiedTime(file, FileTime.from(Instant.now().minus(LONG_UNUSED)));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void writeBuilt(Path out, int version, int marker) {
        GamevalFixtures.writeDb(out, Optional.of(Integer.toString(version)), marker);
    }

    private static void writeString(Path file, String content) {
        createDirectory(file.getParent());
        try {
            Files.writeString(file, content);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void createDirectory(Path directory) {
        try {
            Files.createDirectories(directory);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Files in the store other than the lock and published names. */
    private List<String> leftovers() throws IOException {
        try (Stream<Path> files = Files.list(dir.resolve(LocalGamevalStore.DIR_NAME))) {
            return files.map(file -> file.getFileName().toString()).filter(name -> name.contains(".build")).toList();
        }
    }

    private Stream<String> messages(Level level) {
        return logs.list.stream()
                .filter(event -> event.getLevel() == level)
                .filter(event -> !event.getLoggerName().equals(SqliteGamevalIndex.class.getName()))
                .map(ILoggingEvent::getFormattedMessage);
    }

    private List<String> warnings() {
        return messages(Level.WARN).toList();
    }

    /** Until {@code thread} has reported a failed try and is parked in the wait after it. */
    private void awaitWaiting(Thread thread) throws InterruptedException {
        awaitTrue(() -> !warnings().isEmpty() && thread.getState() == Thread.State.TIMED_WAITING);
    }

    private static void awaitTrue(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "timed out waiting for the background task");
            Thread.sleep(POLL_MILLIS);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "timed out");
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private void joinAll() throws InterruptedException {
        for (Thread thread : threads) {
            join(thread);
        }
    }

    private static void join(Thread thread) throws InterruptedException {
        assertTrue(thread.join(Duration.ofSeconds(TIMEOUT_SECONDS)), "the background task did not end");
    }

    private static void throwUnchecked(Throwable failure) {
        switch (failure) {
            case RuntimeException e -> throw e;
            case Error e -> throw e;
            default -> throw new IllegalArgumentException(failure);
        }
    }

    private static GamevalSourceOpener.Opening opened(GamevalCacheSource source) {
        return new GamevalSourceOpener.Opening.Opened(source);
    }

    private static Supplier<GamevalIndexVersion> present(int version) {
        return () -> new GamevalIndexVersion.Present(version);
    }

    private static ScriptedSource refusing(int version, String reason) {
        return new ScriptedSource(present(version), out -> {
            throw new IllegalStateException(reason);
        });
    }

    private static ScriptedSource building(int version, int marker) {
        return new ScriptedSource(present(version), out -> writeBuilt(out, version, marker));
    }

    /** A game cache whose answers to being opened are listed in order; the last one repeats. */
    private static final class ScriptedCache implements GamevalSourceOpener {

        private final List<GamevalSourceOpener> answers;
        private final List<GamevalSourceOpener> given = new CopyOnWriteArrayList<>();

        ScriptedCache(GamevalSourceOpener... answers) {
            this.answers = List.of(answers);
        }

        @Override
        public Opening open() {
            GamevalSourceOpener answer = answers.get(Math.min(given.size(), answers.size() - 1));
            given.add(answer);
            return answer.open();
        }

        int opens() {
            return given.size();
        }
    }

    /** One opened handle, with its own answer to a probe and its own way to build. */
    private static final class ScriptedSource implements GamevalCacheSource {

        private final Supplier<GamevalIndexVersion> version;
        private final Consumer<Path> builder;
        private final List<Path> builds = new CopyOnWriteArrayList<>();
        private final AtomicBoolean isClosed = new AtomicBoolean();

        ScriptedSource(Supplier<GamevalIndexVersion> version, Consumer<Path> builder) {
            this.version = version;
            this.builder = builder;
        }

        @Override
        public GamevalIndexVersion probe() {
            return version.get();
        }

        @Override
        public void build(Path out) {
            assertFalse(isClosed.get(), "a closed source was asked to build");
            builds.add(out);
            builder.accept(out);
        }

        @Override
        public void close() {
            isClosed.set(true);
        }

        int builds() {
            return builds.size();
        }

        boolean isClosed() {
            return isClosed.get();
        }
    }
}
