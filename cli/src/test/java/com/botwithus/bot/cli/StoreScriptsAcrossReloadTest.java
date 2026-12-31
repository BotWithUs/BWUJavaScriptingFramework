package com.botwithus.bot.cli;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.ScriptContext;
import com.botwithus.bot.api.ScriptManifest;
import com.botwithus.bot.cli.command.CommandParser;
import com.botwithus.bot.cli.command.impl.ReloadCommand;
import com.botwithus.bot.cli.log.LogBuffer;
import com.botwithus.bot.cli.log.LogCapture;
import com.botwithus.bot.cli.scripts.AfterReload;
import com.botwithus.bot.cli.scripts.ReloadSummary;
import com.botwithus.bot.cli.scripts.RunningPair;
import com.botwithus.bot.core.runtime.ScriptRunner;
import com.botwithus.bot.core.runtime.ScriptRuntime;
import com.botwithus.bot.core.runtime.SdnDelivery;
import com.botwithus.bot.core.sdn.StoreShelf;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * A reload that cannot make a new copy of a Store script leaves the script on every
 * client that has it. Goes through {@link CliContext#reloadScripts} or the {@code reload}
 * command, over a real {@link StoreShelf} with a short budget and real
 * {@link ScriptRuntime}s. Only the connection and the {@code scripts/} folder are stood
 * in for.
 */
@Timeout(StoreScriptsAcrossReloadTest.TEST_TIMEOUT_SECONDS)
class StoreScriptsAcrossReloadTest {

    static final long TEST_TIMEOUT_SECONDS = 60;
    private static final Duration SHORT_BUDGET = Duration.ofMillis(200);
    private static final long START_TIMEOUT_SECONDS = 10;
    private static final int LOOP_MS = 20;
    private static final String WOODCUTTER = "Store Woodcutter";
    private static final String FISHER = "Store Fisher";
    private static final String MINER = "Store Miner";
    private static final String LOCAL = "Local Cook";
    private static final String BOT_1 = "Bot1";
    private static final String BOT_2 = "Bot2";

    @TempDir
    Path tmp;

    private final ByteArrayOutputStream output = new ByteArrayOutputStream();
    private final List<ScriptRuntime> runtimes = new ArrayList<>();
    private final StoreShelf shelf = new StoreShelf(SHORT_BUDGET);
    /** Opened at the end of every test: hung constructors and stuck loops return then. */
    private final CountDownLatch release = new CountDownLatch(1);
    private final AtomicInteger copiesAsked = new AtomicInteger();
    /** How the shelf's next copy of the woodcutter is made. */
    private volatile Supplier<BotScript> maker = StoreWoodcutter::new;
    private volatile List<Supplier<BotScript>> folder = List.of();
    private CliContext ctx;

    /** Runs and does nothing. */
    public abstract static class IdleScript implements BotScript {
        @Override public void onStart(ScriptContext context) { }

        @Override public int onLoop() {
            return LOOP_MS;
        }

        @Override public void onStop() { }
    }

    /** The delivered script. Tells of its starts, and can be made to ignore a stop. */
    @ScriptManifest(name = WOODCUTTER)
    public static class StoreWoodcutter implements BotScript {
        private final Semaphore starts = new Semaphore(0);
        private final CountDownLatch stuck = new CountDownLatch(1);
        private volatile CountDownLatch stuckUntil;

        @Override public void onStart(ScriptContext context) {
            starts.release();
        }

        @Override public int onLoop() {
            CountDownLatch until = stuckUntil;
            if (until != null) {
                stuck.countDown();
                awaitIgnoringInterrupts(until);
            }
            return LOOP_MS;
        }

        @Override public void onStop() { }

        void awaitStart() throws InterruptedException {
            assertTrue(starts.tryAcquire(START_TIMEOUT_SECONDS, TimeUnit.SECONDS), "it did not start");
        }
    }

    @ScriptManifest(name = FISHER)
    public static final class StoreFisher extends IdleScript { }

    @ScriptManifest(name = MINER)
    public static final class StoreMiner extends IdleScript { }

    @ScriptManifest(name = LOCAL)
    public static final class LocalCook extends IdleScript { }

    /** A folder script that goes by the Store script's name. */
    @ScriptManifest(name = WOODCUTTER)
    public static final class LocalWoodcutter extends IdleScript { }

    @BeforeEach
    void setUp() {
        PrintStream ps = new PrintStream(output, true, StandardCharsets.UTF_8);
        LogBuffer logBuffer = new LogBuffer();
        ctx = spy(new CliContext(logBuffer, new LogCapture(logBuffer, ps, ps), tmp.resolve("groups.json")));
        doReturn(shelf).when(ctx).storeShelf();
        doAnswer(invocation -> folder.stream().map(Supplier::get).toList()).when(ctx).loadScripts();
        stock(new StoreWoodcutter(), () -> {
            copiesAsked.incrementAndGet();
            return maker.get();
        });
    }

    @AfterEach
    void tearDown() {
        release.countDown();
        runtimes.forEach(ScriptRuntime::stopAll);
    }

    private void stock(BotScript delivered, Supplier<BotScript> copies) {
        shelf.stock(Optional.empty(), new SdnDelivery.Jar(0, List.of(delivered), List.of(copies)));
    }

    /** A client that connects now: it is given what the shelf can make. */
    private Connection client(String name) {
        Connection conn = bareClient(name);
        shelf.freshCopies().forEach(conn.getRuntime()::registerScript);
        return conn;
    }

    private Connection bareClient(String name) {
        ScriptRuntime runtime = new ScriptRuntime(mock(ScriptContext.class));
        runtimes.add(runtime);
        Connection conn = mock(Connection.class);
        when(conn.getName()).thenReturn(name);
        when(conn.getIdentifiedUuid()).thenReturn(Optional.of(name));
        when(conn.isAlive()).thenReturn(true);
        when(conn.getRuntime()).thenReturn(runtime);
        return conn;
    }

    private BotScript hang() {
        awaitIgnoringInterrupts(release);
        return new StoreWoodcutter();
    }

    private static BotScript refuse() {
        throw new IllegalStateException("constructor threw");
    }

    private static void awaitIgnoringInterrupts(CountDownLatch latch) {
        while (latch.getCount() > 0) {
            try {
                latch.await();
            } catch (InterruptedException e) {
                // A script that ignores its stop.
            }
        }
    }

    private ReloadSummary reload(AfterReload after, Connection... clients) {
        return ctx.reloadScripts(List.of(clients), after);
    }

    private static List<String> namesOn(Connection conn) {
        return conn.getRuntime().getRunners().stream().map(ScriptRunner::getScriptName).toList();
    }

    private static BotScript scriptOn(Connection conn) {
        assertEquals(List.of(WOODCUTTER), namesOn(conn));
        return conn.getRuntime().getRunners().getFirst().getScript();
    }

    private static StoreWoodcutter startedOn(Connection conn) throws InterruptedException {
        StoreWoodcutter script = assertInstanceOf(StoreWoodcutter.class, scriptOn(conn));
        conn.getRuntime().getRunners().getFirst().start();
        script.awaitStart();
        return script;
    }

    @Test
    void aCopyThatHungForAnotherClient_doesNotTakeTheScriptFromTheOneThatHasIt() {
        Connection bot1 = client(BOT_1);
        BotScript had = scriptOn(bot1);
        maker = this::hang;
        Connection bot2 = client(BOT_2);
        assertEquals(List.of(), namesOn(bot2));
        int asked = copiesAsked.get();

        reload(AfterReload.REGISTER_ONLY, bot1, bot2);

        assertSame(had, scriptOn(bot1));
        assertEquals(List.of(), namesOn(bot2), "one client's copy is not given to another");
        assertEquals(asked, copiesAsked.get(), "the hung class is not tried again");
    }

    @Test
    void aCopyThatHangsDuringTheReload_leavesEachClientItsOwnCopy() {
        Connection bot1 = client(BOT_1);
        Connection bot2 = client(BOT_2);
        BotScript had1 = scriptOn(bot1);
        BotScript had2 = scriptOn(bot2);
        maker = this::hang;
        int asked = copiesAsked.get();

        reload(AfterReload.REGISTER_ONLY, bot1, bot2);
        reload(AfterReload.REGISTER_ONLY, bot1, bot2);

        assertSame(had1, scriptOn(bot1));
        assertSame(had2, scriptOn(bot2));
        assertNotSame(had1, had2);
        assertEquals(asked + 1, copiesAsked.get(), "one budget for both clients and both reloads");
    }

    @Test
    void aCopyThatThrows_keepsTheScript_andTheNextReloadThatCanReplacesIt() {
        Connection bot1 = client(BOT_1);
        BotScript had = scriptOn(bot1);
        maker = StoreScriptsAcrossReloadTest::refuse;

        reload(AfterReload.REGISTER_ONLY, bot1);
        assertSame(had, scriptOn(bot1));

        maker = StoreWoodcutter::new;
        reload(AfterReload.REGISTER_ONLY, bot1);
        assertNotSame(had, scriptOn(bot1));
    }

    @Test
    void aCopyWhoseRunDidNotEnd_isNotUsedAgain_andIsReportedLost() throws InterruptedException {
        Connection bot1 = client(BOT_1);
        StoreWoodcutter had = startedOn(bot1);
        had.stuckUntil = release;
        assertTrue(had.stuck.await(START_TIMEOUT_SECONDS, TimeUnit.SECONDS));
        maker = StoreScriptsAcrossReloadTest::refuse;

        ReloadSummary summary = reload(AfterReload.RESTART_RUNNING, bot1);

        ScriptRuntime runtime = bot1.getRuntime();
        assertEquals(runtime.getQuarantined(), runtime.getRunners(), "only the run that did not end is left");
        assertEquals(0, summary.clients().getFirst().loaded());
        assertEquals(List.of(), summary.restarted());
        assertEquals(List.of("[Bot1] Lost Store Woodcutter: a new copy could not be made and its last run "
                + "has not ended."), summary.notRemadeLines());
        assertEquals(List.of(), summary.missingLines(), "it is not called missing from the scripts folder");
    }

    @Test
    void aScriptTheShelfNeverHeld_goesAway() {
        Connection bot1 = bareClient(BOT_1);
        bot1.getRuntime().registerScript(new LocalCook());

        reload(AfterReload.REGISTER_ONLY, bot1);

        assertEquals(List.of(WOODCUTTER), namesOn(bot1));
    }

    /** The load pass closes the folder script's class loader, so its instance is of no more use. */
    @Test
    void aFolderScriptWithAShelvedScriptsClassName_goesAway() throws IOException {
        BotScript fromFolder = anotherBuild().get();
        assertEquals(StoreWoodcutter.class.getName(), fromFolder.getClass().getName());
        Connection bot1 = bareClient(BOT_1);
        bot1.getRuntime().registerScript(fromFolder);
        maker = StoreScriptsAcrossReloadTest::refuse;

        reload(AfterReload.REGISTER_ONLY, bot1);

        assertEquals(List.of(), namesOn(bot1));
    }

    @Test
    void aFolderScriptOfTheSameName_replacesACopyThatCouldNotBeRemade() {
        Connection bot1 = client(BOT_1);
        maker = StoreScriptsAcrossReloadTest::refuse;
        folder = List.of(LocalWoodcutter::new);

        reload(AfterReload.REGISTER_ONLY, bot1);

        assertInstanceOf(LocalWoodcutter.class, scriptOn(bot1));
    }

    @Test
    void aNewerBuildThatCannotBeMade_leavesTheBuildTheClientHad() throws IOException {
        Connection bot1 = client(BOT_1);
        BotScript had = scriptOn(bot1);
        stock(anotherBuild().get(), StoreScriptsAcrossReloadTest::refuse);

        reload(AfterReload.REGISTER_ONLY, bot1);

        assertSame(had, scriptOn(bot1));
    }

    @Test
    void aNewerBuildThatCanBeMade_replacesTheBuildTheClientHad() throws IOException {
        Connection bot1 = client(BOT_1);
        Supplier<BotScript> newer = anotherBuild();
        BotScript delivered = newer.get();
        stock(delivered, newer);

        reload(AfterReload.REGISTER_ONLY, bot1);

        assertSame(delivered.getClass(), scriptOn(bot1).getClass());
    }

    @Test
    void restartRunning_restartsAKeptScriptThatWasRunning_andOnlyThatOne() throws InterruptedException {
        Connection bot1 = client(BOT_1);
        Connection bot2 = client(BOT_2);
        StoreWoodcutter had = startedOn(bot1);
        maker = StoreScriptsAcrossReloadTest::refuse;

        ReloadSummary summary = reload(AfterReload.RESTART_RUNNING, bot1, bot2);

        assertSame(had, scriptOn(bot1));
        had.awaitStart();
        assertEquals(List.of(new RunningPair(BOT_1, WOODCUTTER)), summary.restarted());
        assertEquals(List.of(), summary.missing());
        assertFalse(bot2.getRuntime().getRunners().getFirst().isRunning());
    }

    @Test
    void startAll_startsAKeptScript() throws InterruptedException {
        Connection bot1 = client(BOT_1);
        StoreWoodcutter had = assertInstanceOf(StoreWoodcutter.class, scriptOn(bot1));
        maker = StoreScriptsAcrossReloadTest::refuse;

        reload(AfterReload.START_ALL, bot1);

        assertSame(had, scriptOn(bot1));
        had.awaitStart();
    }

    @Test
    void registerOnly_doesNotStartAKeptScriptThatWasRunning() throws InterruptedException {
        Connection bot1 = client(BOT_1);
        StoreWoodcutter had = startedOn(bot1);
        maker = StoreScriptsAcrossReloadTest::refuse;

        reload(AfterReload.REGISTER_ONLY, bot1);

        assertSame(had, scriptOn(bot1));
        assertFalse(bot1.getRuntime().getRunners().getFirst().isRunning());
        assertEquals(0, had.starts.availablePermits());
    }

    @Test
    void aKeptScript_keepsItsPlaceAmongTheOthers() {
        stock(new StoreFisher(), StoreFisher::new);
        stock(new StoreMiner(), StoreMiner::new);
        folder = List.of(LocalCook::new);
        Connection bot1 = bareClient(BOT_1);
        reload(AfterReload.REGISTER_ONLY, bot1);
        List<String> order = List.of(LOCAL, WOODCUTTER, FISHER, MINER);
        assertEquals(order, namesOn(bot1));
        maker = StoreScriptsAcrossReloadTest::refuse;

        reload(AfterReload.REGISTER_ONLY, bot1);

        assertEquals(order, namesOn(bot1));
    }

    @Test
    void theReloadCommand_countsAKeptScript_andSaysItWasKept() {
        Connection bot1 = client(BOT_1);
        TestContexts.createGroup(ctx, "farm");
        TestContexts.addMember(ctx, "farm", BOT_1);
        doReturn(List.of(bot1)).when(ctx).getGroupConnections("farm");
        maker = StoreScriptsAcrossReloadTest::refuse;

        new ReloadCommand().execute(CommandParser.parse("reload --group=farm"), ctx);

        String out = output.toString(StandardCharsets.UTF_8);
        assertAll(
                () -> assertTrue(out.contains("[Bot1] Discovered 1 script(s)."), out),
                () -> assertTrue(out.contains("[Bot1] Kept the loaded copy of Store Woodcutter: "
                        + "a new one could not be made."), out));
    }

    /** A provider of {@link StoreWoodcutter} as another jar would hold it: a class of its own, same name. */
    private Supplier<BotScript> anotherBuild() throws IOException {
        Path services = Files.writeString(tmp.resolve("services"), StoreWoodcutter.class.getName());
        ClassLoader loader = new OtherJarLoader(services.toUri().toURL());
        return ServiceLoader.load(BotScript.class, loader).stream()
                .filter(p -> p.type().getClassLoader() == loader).findFirst().orElseThrow();
    }

    /** Defines its own {@link StoreWoodcutter} and names it as the provider; the rest is the test's. */
    private static final class OtherJarLoader extends ClassLoader {

        private final URL services;

        OtherJarLoader(URL services) {
            super(StoreScriptsAcrossReloadTest.class.getClassLoader());
            this.services = services;
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!name.equals(StoreWoodcutter.class.getName())) {
                return super.loadClass(name, resolve);
            }
            synchronized (getClassLoadingLock(name)) {
                Class<?> loaded = findLoadedClass(name);
                return loaded != null ? loaded : defineOwn(name);
            }
        }

        private Class<?> defineOwn(String name) throws ClassNotFoundException {
            try (InputStream in = getParent().getResourceAsStream(name.replace('.', '/') + ".class")) {
                byte[] bytes = in.readAllBytes();
                return defineClass(name, bytes, 0, bytes.length);
            } catch (IOException e) {
                throw new ClassNotFoundException(name, e);
            }
        }

        @Override
        public Enumeration<URL> getResources(String name) throws IOException {
            return name.equals("META-INF/services/" + BotScript.class.getName())
                    ? Collections.enumeration(List.of(services)) : super.getResources(name);
        }
    }
}
