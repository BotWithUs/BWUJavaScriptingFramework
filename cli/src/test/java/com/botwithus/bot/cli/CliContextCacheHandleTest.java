package com.botwithus.bot.cli;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.botwithus.bot.api.GameAPI;
import com.botwithus.bot.api.gameval.GamevalIndex;
import com.botwithus.bot.api.gameval.GamevalType;
import com.botwithus.bot.cli.groups.GroupsFile;
import com.botwithus.bot.cli.log.LogBuffer;
import com.botwithus.bot.cli.log.LogCapture;
import com.botwithus.bot.core.cache.CacheHandles;
import com.botwithus.bot.core.cache.CacheOpening;
import com.botwithus.bot.core.cache.CacheSource;
import com.botwithus.bot.core.cache.CacheSourceResolver;
import com.botwithus.bot.core.cache.GameCacheCandidates;
import com.botwithus.bot.core.cache.NXTCache;
import com.botwithus.bot.core.gameval.GamevalIndexes;
import com.botwithus.bot.core.pipe.PipeClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.LongFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Every connect asks for the cache of the client it connects to. The connects
 * are real, over a {@link TestPipeServer} and a {@link TestAgentMapping}; only
 * the cache open is a stand-in. It records the directory and then fails, because
 * an {@link NXTCache} cannot exist without {@code NXTCache.dll}. Sharing an open
 * handle is covered by {@code CacheHandlesTest}. Each directory's name index is a
 * stand-in too; opening and building real ones is covered by {@code GamevalIndexesTest}.
 */
@EnabledOnOs(OS.WINDOWS)
class CliContextCacheHandleTest {

    /** Not real Windows pids (those are multiples of 4). */
    private static final long LIVE_PID = 999_999_989L;
    private static final long BETA_PID = 999_999_985L;

    private static final String ITEM_NAME = "YEW_LOGS";
    private static final int LIVE_ID = 1515;
    private static final int BETA_ID = 1516;
    private static final int SHIPPED_ID = 1514;
    private static final int LOOKUPS = 5;
    private static final long RELEASE_TIMEOUT_SECONDS = 60;
    private static final long POLL_MILLIS = 50;

    @TempDir
    Path tempDir;

    private final Map<Long, CacheSource> sources = new HashMap<>();
    private final List<Path> opened = new CopyOnWriteArrayList<>();
    private final Map<Path, GamevalIndex> names = new HashMap<>();
    private final String previousOverride = System.getProperty(CacheSourceResolver.PATH_PROPERTY);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    // rule-exception: {rule:no-casts} - attaching an appender needs logback's own Logger,
    // which the SLF4J facade cannot express.
    private final Logger hostLogger = (Logger) LoggerFactory.getLogger("com.botwithus.bot");
    private CliContext ctx;

    @BeforeEach
    void setUp() {
        System.clearProperty(CacheSourceResolver.PATH_PROPERTY);
        logs.list = new CopyOnWriteArrayList<>();
        logs.start();
        hostLogger.addAppender(logs);
        ctx = context(new CacheHandles<>(sources::get, this::recordAndFail));
    }

    private CliContext context(CacheHandles<NXTCache> caches) {
        return context(caches, sources::get);
    }

    private CliContext context(CacheHandles<NXTCache> caches, LongFunction<CacheSource> sourceOfNames) {
        LogBuffer logBuffer = new LogBuffer();
        return new CliContext(logBuffer, discarding(logBuffer),
                tempDir.resolve(GroupsFile.FILE_NAME), Runnable::run, caches,
                new GamevalIndexes(Optional::empty, sourceOfNames, this::namesIn, () -> namesWith(SHIPPED_ID)));
    }

    /** Wired exactly as the host is, so it would load {@code NXTCache.dll} if a cache were opened. */
    private CliContext hostContext() {
        LogBuffer logBuffer = new LogBuffer();
        return new CliContext(logBuffer, discarding(logBuffer),
                tempDir.resolve(GroupsFile.FILE_NAME), Runnable::run);
    }

    private static LogCapture discarding(LogBuffer logBuffer) {
        PrintStream discard = new PrintStream(OutputStream.nullOutputStream());
        return new LogCapture(logBuffer, discard, discard);
    }

    private NXTCache recordAndFail(Path directory) throws IOException {
        opened.add(directory);
        throw new IOException("no NXTCache.dll in this test");
    }

    private GamevalIndex namesIn(Path directory) throws IOException {
        GamevalIndex index = names.get(directory);
        if (index == null) {
            throw new IOException("no names in " + directory);
        }
        return index;
    }

    private static GamevalIndex namesWith(int id) {
        GamevalIndex index = mock(GamevalIndex.class);
        when(index.id(GamevalType.ITEM, ITEM_NAME)).thenReturn(OptionalInt.of(id));
        return index;
    }

    /** What a script on the client running as {@code pid} is told. */
    private OptionalInt idReadBy(long pid) {
        return ctx.getConnections().stream()
                .filter(connection -> connection.getName().equals(PipeClient.NAME_PREFIX + pid))
                .findFirst().orElseThrow().getGameAPI().gamevals().id(GamevalType.ITEM, ITEM_NAME);
    }

    private void bothInstallsHaveNames() {
        names.put(clientReads(LIVE_PID, "RuneScape"), namesWith(LIVE_ID));
        names.put(clientReads(BETA_PID, "RuneScape-BETA"), namesWith(BETA_ID));
    }

    @AfterEach
    void tearDown() {
        ctx.disconnectAll(true);
        hostLogger.detachAppender(logs);
        if (previousOverride == null) {
            System.clearProperty(CacheSourceResolver.PATH_PROPERTY);
        } else {
            System.setProperty(CacheSourceResolver.PATH_PROPERTY, previousOverride);
        }
    }

    @Test
    void clientsOnDifferentInstalls_eachOpenTheirOwnCache() throws Throwable {
        Path live = clientReads(LIVE_PID, "RuneScape");
        Path beta = clientReads(BETA_PID, "RuneScape-BETA");

        connect(LIVE_PID);
        connect(BETA_PID);

        assertEquals(List.of(live, beta), opened);
    }

    @Test
    void afterACacheThatDidNotOpen_theNextConnectTriesAgain() throws Throwable {
        Path live = clientReads(LIVE_PID, "RuneScape");
        clientReads(BETA_PID, "RuneScape");

        connect(LIVE_PID);
        connect(BETA_PID);

        assertEquals(List.of(live, live), opened);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void clientsOnDifferentInstalls_eachReadTheirOwnNames(boolean isLiveFirst) throws Throwable {
        bothInstallsHaveNames();

        connect(isLiveFirst ? LIVE_PID : BETA_PID);
        connect(isLiveFirst ? BETA_PID : LIVE_PID);

        assertEquals(OptionalInt.of(LIVE_ID), idReadBy(LIVE_PID));
        assertEquals(OptionalInt.of(BETA_ID), idReadBy(BETA_PID));
    }

    @Test
    void aClientWithNoCache_readsTheShippedNamesAndTheNextClientItsOwn() throws Throwable {
        bothInstallsHaveNames();
        sources.put(LIVE_PID, new CacheSource.Unavailable("none in this test", false));

        connect(LIVE_PID);
        connect(BETA_PID);

        assertEquals(OptionalInt.of(SHIPPED_ID), idReadBy(LIVE_PID));
        assertEquals(OptionalInt.of(BETA_ID), idReadBy(BETA_PID));
    }

    /**
     * From the second client on, the JVM wraps the reason in words of its own. This test's
     * home folder has no {@code NXTCache.dll}, so that is the reason to give.
     */
    @Test
    void aDllThatDidNotLoad_isReportedInPlainWordsForALaterClient() throws Throwable {
        clientReads(LIVE_PID, "RuneScape");
        ctx = context(new CacheHandles<>(sources::get, directory -> {
            NoClassDefFoundError again = new NoClassDefFoundError("Could not initialize class NXTCache");
            again.initCause(new ExceptionInInitializerError(
                    "Exception java.lang.IllegalStateException: gone [in thread]"));
            throw again;
        }));

        connect(LIVE_PID);

        List<String> lines = logs.list.stream().map(ILoggingEvent::getFormattedMessage)
                .filter(message -> message.startsWith("NXTCache.dll could not be loaded")).toList();
        assertEquals(1, lines.size(), lines::toString);
        assertTrue(lines.getFirst().contains("restarted: NXTCache.dll was not found. Looked for "), lines::toString);
        assertFalse(lines.getFirst().contains("[in thread"), lines::toString);
    }

    @Test
    void closeGamevals_closesEveryInstallsIndex() throws Throwable {
        bothInstallsHaveNames();
        connect(LIVE_PID);
        connect(BETA_PID);

        ctx.closeGamevals();

        for (GamevalIndex index : names.values()) {
            verify(index).close();
        }
    }

    /**
     * The host's own way of finding a client's cache, with a real process running from
     * a made-up install. Were the pid ignored, the cache asked for would be one this
     * machine has installed, or none; the stand-in open never touches it.
     */
    @Test
    void theHostFindsTheCacheOfTheInstallItsClientRunsFrom() throws Throwable {
        ctx = context(CliContext.cachePerClient(this::recordAndFail));

        Path cache = connectToAClientWithItsOwnCache();

        assertEquals(List.of(cache), opened);
    }

    @Test
    void aWrongPathOverride_opensNothingEvenWhenTheClientHasACache() throws Throwable {
        overridePath(tempDir.resolve("missing"));
        ctx = context(CliContext.cachePerClient(this::recordAndFail));

        connectToAClientWithItsOwnCache();

        assertEquals(List.of(), opened);
    }

    @Test
    void aWrongPathOverride_leavesTheClientReadingTheShippedNames() throws Throwable {
        overridePath(tempDir.resolve("missing"));
        ctx = context(CliContext.cachePerClient(this::recordAndFail),
                pid -> new CacheSourceResolver(pid).resolve());

        connect(LIVE_PID);

        assertEquals(OptionalInt.of(SHIPPED_ID), idReadBy(LIVE_PID));
    }

    @Test
    void aGoodPathOverride_isTheOnlyCacheOpened() throws Throwable {
        Path named = Files.createDirectory(tempDir.resolve("named"));
        Files.createFile(named.resolve("js5-2.jcache"));
        overridePath(named);
        ctx = context(CliContext.cachePerClient(this::recordAndFail));

        connectToAClientWithItsOwnCache();

        assertEquals(List.of(named), opened);
        assertEquals(List.of(), errors());
    }

    @Test
    void aWrongPathOverride_isOneErrorPerConnectionAndNoneForLookups() throws Throwable {
        Path missing = tempDir.resolve("missing");
        overridePath(missing);
        ctx = hostContext();

        connect(LIVE_PID);
        assertOverrideReported(missing, 1);

        GameAPI api = ctx.getConnections().iterator().next().getGameAPI();
        for (int id = 0; id < LOOKUPS; id++) {
            int item = id;
            assertThrows(IllegalStateException.class, () -> api.getItemType(item));
            api.gamevals().id(GamevalType.ITEM, ITEM_NAME);
        }
        assertOverrideReported(missing, 1);

        connect(BETA_PID);
        assertOverrideReported(missing, 2);
    }

    /** The names are read from the same folder, through a handle of their own. */
    @Test
    void aDamagedCacheFile_isOneWarningPerConnection() throws Throwable {
        Path named = Files.createDirectory(tempDir.resolve("named"));
        Files.createFile(named.resolve("js5-19.jcache"));
        overridePath(named);
        names.put(named, namesWith(LIVE_ID));
        ctx = context(CliContext.cachePerClient(CacheOpening.forHost(this::recordAndFail, cache -> { })),
                pid -> new CacheSourceResolver(pid).resolve());

        connect(LIVE_PID);

        assertEquals(OptionalInt.of(LIVE_ID), idReadBy(LIVE_PID), "the names were read too");
        List<String> warnings = warnings().stream().filter(message -> message.contains("damaged")).toList();
        assertEquals(1, warnings.size(), warnings::toString);
        assertTrue(warnings.getFirst().contains(named + " has damaged files: js5-19.jcache is empty"),
                warnings::toString);
    }

    /** Only the opens are stand-ins: a live client, then a beta client with no cache, then a live client. */
    @Test
    void aBetaClientWithNoCache_readsNothingOfTheLiveGameNextToIt() throws Throwable {
        Path live = installedCache(GameCacheCandidates.DEFAULT_GAME_NAME);
        names.put(live, namesWith(LIVE_ID));
        ctx = contextFindingCaches();

        long before = connectToAClientIn(launcher());
        long beta = connectToAClientIn(betaDirectory());
        long after = connectToAClientIn(launcher());

        assertEquals(List.of(live, live), opened);
        assertEquals(OptionalInt.empty(), idReadBy(beta));
        assertEquals(OptionalInt.of(LIVE_ID), idReadBy(before));
        assertEquals(OptionalInt.of(LIVE_ID), idReadBy(after));
    }

    @Test
    void aBetaClientWithNoCache_isToldWhyOncePerConnection() throws Throwable {
        installedCache(GameCacheCandidates.DEFAULT_GAME_NAME);
        ctx = contextFindingCaches();

        for (int connections = 1; connections <= 2; connections++) {
            connectToAClientIn(betaDirectory());

            List<String> reasons = logs.list.stream().map(ILoggingEvent::getFormattedMessage)
                    .filter(message -> message.contains(CacheSourceResolver.PATH_PROPERTY)
                            || message.contains("RuneScape-BETA"))
                    .toList();
            assertEquals(connections, reasons.size(), reasons::toString);
            assertEquals(reasons, warnings());
        }
    }

    @Test
    void aBetaClientWhoseCacheIsFilledLater_readsItOnItsNextConnection() throws Throwable {
        installedCache(GameCacheCandidates.DEFAULT_GAME_NAME);
        ctx = contextFindingCaches();
        connectToAClientIn(betaDirectory());
        assertEquals(List.of(), opened);

        Path beta = installedCache("RuneScape-BETA");
        names.put(beta, namesWith(BETA_ID));
        long again = connectToAClientIn(betaDirectory());

        assertEquals(List.of(beta), opened);
        assertEquals(OptionalInt.of(BETA_ID), idReadBy(again));
    }

    @Test
    void aBetaClientWithAGoodPathOverride_readsTheNamedCacheAndItsNames() throws Throwable {
        installedCache(GameCacheCandidates.DEFAULT_GAME_NAME);
        Path named = installedCache("named");
        names.put(named, namesWith(BETA_ID));
        overridePath(named);
        ctx = contextFindingCaches();

        long beta = connectToAClientIn(betaDirectory());

        assertEquals(List.of(named), opened);
        assertEquals(OptionalInt.of(BETA_ID), idReadBy(beta));
    }

    /** Finds each client's cache and names from its pid, as the host does. */
    private CliContext contextFindingCaches() {
        return context(CliContext.cachePerClient(this::recordAndFail),
                pid -> new CacheSourceResolver(pid).resolve());
    }

    /** One ERROR per connection says it all, and no line of any level says it again. */
    private void assertOverrideReported(Path path, int connections) {
        List<String> errors = errors();
        assertEquals(connections, errors.size(), errors::toString);
        String problem = "-D" + CacheSourceResolver.PATH_PROPERTY + "=" + path + " does not exist";
        errors.forEach(error -> assertTrue(error.contains(problem), error));
        List<String> mentions = logs.list.stream().map(ILoggingEvent::getFormattedMessage)
                .filter(message -> message.contains(CacheSourceResolver.PATH_PROPERTY)
                        || message.contains(path.toString()))
                .toList();
        assertEquals(errors, mentions);
    }

    private List<String> warnings() {
        return logs.list.stream().filter(event -> event.getLevel() == Level.WARN)
                .map(ILoggingEvent::getFormattedMessage).toList();
    }

    private List<String> errors() {
        return logs.list.stream().filter(event -> event.getLevel() == Level.ERROR)
                .map(ILoggingEvent::getFormattedMessage).toList();
    }

    private static void overridePath(Path path) {
        System.setProperty(CacheSourceResolver.PATH_PROPERTY, path.toString());
    }

    /** Connects to a real process running from a made-up install, and returns that install's cache. */
    private Path connectToAClientWithItsOwnCache() throws Throwable {
        Path cache = installedCache(GameCacheCandidates.DEFAULT_GAME_NAME);
        connectToAClientIn(launcher());
        return cache;
    }

    /** Puts a game cache in the made-up install. */
    private Path installedCache(String name) throws IOException {
        Path cache = Files.createDirectories(tempDir.resolve(name));
        Files.createFile(cache.resolve("js5-2.jcache"));
        return cache;
    }

    private Path launcher() {
        return tempDir.resolve("launcher");
    }

    private Path betaDirectory() {
        return launcher().resolve("BETA");
    }

    /** Connects to a real process running from {@code directory} of the made-up install, and returns its pid. */
    private long connectToAClientIn(Path directory) throws Throwable {
        Files.createDirectories(directory);
        Files.writeString(launcher().resolve(GameCacheCandidates.PREFERENCES_FILE), "cache_folder=" + tempDir);
        Path shell = Path.of(System.getenv("SystemRoot"), "System32", "cmd.exe");
        Path executable = Files.copy(shell, directory.resolve(shell.getFileName()));
        Process client = startClient(executable);
        try {
            connect(client.pid());
        } finally {
            client.destroyForcibly().waitFor();
        }
        deleteOnceReleased(executable);
        return client.pid();
    }

    /** It waits on its input, so it cannot outlive this JVM. */
    private static Process startClient(Path executable) throws IOException {
        return new ProcessBuilder(executable.toString()).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
    }

    /** Windows can keep a program's file in use just after it ends, which would fail the folder's clean-up. */
    private static void deleteOnceReleased(Path executable) throws IOException, InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(RELEASE_TIMEOUT_SECONDS);
        while (!isDeleted(executable, deadline)) {
            Thread.sleep(POLL_MILLIS);
        }
    }

    private static boolean isDeleted(Path executable, long deadline) throws IOException {
        try {
            Files.deleteIfExists(executable);
            return true;
        } catch (IOException e) {
            if (System.nanoTime() > deadline) {
                throw e;
            }
            return false;
        }
    }

    private Path clientReads(long pid, String directoryName) {
        Path directory = tempDir.resolve(directoryName);
        sources.put(pid, new CacheSource.LocalDirectory(directory, false));
        return directory;
    }

    /**
     * Connects to a stand-in for {@code pid}'s agent, which is gone again on return.
     * It must go before the host's end closes: it answers nothing, and closing a pipe
     * waits for the read the host has outstanding on it.
     */
    private void connect(long pid) throws Throwable {
        String pipe = PipeClient.NAME_PREFIX + pid;
        int before = ctx.getConnections().size();
        TestAgentMapping mapping = new TestAgentMapping(pid);
        try (mapping; TestPipeServer server = new TestPipeServer(pipe)) {
            ctx.connect(pipe);
            assertEquals(TestPipeServer.ClientState.CONNECTED, server.clientState());
            assertEquals(before + 1, ctx.getConnections().size(), "a cache that did not open must not fail the connect");
        }
    }
}
