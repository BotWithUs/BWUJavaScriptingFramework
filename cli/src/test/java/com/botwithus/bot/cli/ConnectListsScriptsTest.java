package com.botwithus.bot.cli;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.cli.command.CommandParser;
import com.botwithus.bot.cli.command.CommandRegistry;
import com.botwithus.bot.cli.command.impl.ConnectCommand;
import com.botwithus.bot.cli.command.impl.ScriptsCommand;
import com.botwithus.bot.cli.gui.pages.connections.ConnectCommandPipes;
import com.botwithus.bot.cli.gui.usermode.board.LiveClientBoard;
import com.botwithus.bot.cli.log.LogBuffer;
import com.botwithus.bot.cli.log.LogCapture;
import com.botwithus.bot.cli.scripts.AfterReload;
import com.botwithus.bot.cli.settings.HostSettings;
import com.botwithus.bot.core.config.ScriptProfileStore;
import com.botwithus.bot.core.pipe.PipeClient;
import com.botwithus.bot.core.runtime.LoadReport;
import com.botwithus.bot.core.runtime.ScriptRunner;
import com.botwithus.bot.core.runtime.ScriptRuntime;
import com.botwithus.bot.core.sdn.InstalledScriptsLedger;
import com.botwithus.bot.core.sdn.SdnCatalogueRefresher;
import com.botwithus.bot.core.sdn.SdnCatalogueResult;
import com.botwithus.bot.core.sdn.SdnInstaller;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/**
 * A client connected by hand lists the scripts folder. Over a real pipe, mapping and script
 * JARs; only the account reply is made up.
 */
@EnabledOnOs(OS.WINDOWS)
@Timeout(60)
class ConnectListsScriptsTest {

    /** Not real Windows pids (those are multiples of 4). */
    private static final long PID = 999_999_981L;
    private static final long OTHER_PID = 999_999_977L;
    private static final String NAME = PipeClient.NAME_PREFIX + PID;
    private static final String OTHER_NAME = PipeClient.NAME_PREFIX + OTHER_PID;
    private static final String UUID = "0123456789abcdef0123456789abcdef";
    private static final int IN_GAME = 30;
    /** A scan opens the pipe twice before the connect does. */
    private static final int PIPES = 3;
    private static final double MID_JITTER = 0.5;
    private static final String SCRIPTS_DIR = "botwithus.scripts.dir";
    private static final List<String> BOTH = List.of(FolderScriptJars.COOK, FolderScriptJars.MINER);

    @TempDir
    Path tmp;

    private final ByteArrayOutputStream printed = new ByteArrayOutputStream();
    private final List<AutoCloseable> agents = new ArrayList<>();
    private final ConnectionStatusTracker tracker = mock(ConnectionStatusTracker.class);
    private final ConnectCommand connect = new ConnectCommand();
    /** Runs in a reload once its scripts are loaded, before they are registered. */
    private volatile Runnable betweenLoadAndRegister = () -> { };
    private Path scripts;
    private HostSettings settings;
    private ScriptProfileStore profiles;
    private AutoStartManager autoStart;
    private CliContext ctx;

    @BeforeEach
    void setUp() throws Exception {
        scripts = Files.createDirectories(tmp.resolve("scripts"));
        System.setProperty(SCRIPTS_DIR, scripts.toString());
        PrintStream out = new PrintStream(printed, true, StandardCharsets.UTF_8);
        LogBuffer logBuffer = new LogBuffer();
        ctx = new CliContext(logBuffer, new LogCapture(logBuffer, out, out), tmp.resolve("groups.json")) {
            @Override
            public ConnectionStatusTracker getStatusTracker() {
                return tracker;
            }

            @Override
            public List<BotScript> clientScripts() {
                List<BotScript> loaded = super.clientScripts();
                betweenLoadAndRegister.run();
                return loaded;
            }
        };
        settings = HostSettings.open(tmp.resolve("settings"));
        profiles = new ScriptProfileStore(tmp.resolve("home"));
        autoStart = new AutoStartManager(ctx, profiles, settings, _ -> List.of());
        ctx.setAutoStartManager(autoStart);
        accountIs("Zezima");
    }

    @AfterEach
    void tearDown() throws Exception {
        FolderScriptJars.forgetActions();
        ctx.disconnectAll(true);
        settings.close();
        for (AutoCloseable agent : agents) {
            agent.close();
        }
        System.clearProperty(SCRIPTS_DIR);
    }

    private void accountIs(String name) {
        Map<String, Object> info = FakeAgent.accountInfo(name, name, UUID, IN_GAME, true);
        doAnswer(call -> {
            Connection conn = call.getArgument(0);
            conn.setAccountInfo(info);
            return new AccountReply(info);
        }).when(tracker).refresh(any());
    }

    private void agent(long pid) throws Throwable {
        for (int i = 0; i < PIPES; i++) {
            agents.add(new AnsweringPipe(PipeClient.NAME_PREFIX + pid, PIPES));
        }
        agents.add(new TestAgentMapping(pid));
    }

    private void twoScripts() throws Throwable {
        FolderScriptJars.cookAndMiner(scripts, tmp.resolve("work"));
        agent(PID);
    }

    private void twoScriptsAndTwoClients() throws Throwable {
        twoScripts();
        agent(OTHER_PID);
    }

    private void type(String line) {
        connect.execute(CommandParser.parse(line), ctx);
    }

    private Connection client(String name) {
        return ctx.getConnections().stream().filter(conn -> conn.getName().equals(name))
                .findFirst().orElseThrow(() -> new AssertionError("not connected: " + output()));
    }

    /** With repeats, so a script listed twice shows. */
    private static List<String> listedOn(ScriptRuntime runtime) {
        return runtime.getRunners().stream().map(ScriptRunner::getScriptName).sorted().toList();
    }

    private List<String> listed(String name) {
        return listedOn(client(name).getRuntime());
    }

    private static List<String> runningOn(ScriptRuntime runtime) {
        return runtime.getRunners().stream().filter(runner -> runner.isRunning() || runner.isStartWaiting())
                .map(ScriptRunner::getScriptName).toList();
    }

    private BotScript cookOn(String name) {
        return client(name).getRuntime().findRunner(FolderScriptJars.COOK).getScript();
    }

    private String output() {
        return printed.toString(StandardCharsets.UTF_8);
    }

    // ── The routes ──

    @Test
    void typedConnect_thenStartByName_startsTheScript() throws Throwable {
        twoScripts();

        type("connect " + NAME);
        new ScriptsCommand().execute(CommandParser.parse("scripts start \"" + FolderScriptJars.COOK + "\""), ctx);

        assertEquals(BOTH, listed(NAME), this::output);
        assertEquals(List.of(FolderScriptJars.COOK), runningOn(client(NAME).getRuntime()), this::output);
    }

    @Test
    void connectByNumberAfterAScan_listsTheFolder() throws Throwable {
        twoScripts();
        type("connect scan " + NAME);

        type("connect 1");

        assertEquals(BOTH, listed(NAME), this::output);
    }

    @Test
    void connectOnTheConnectionsPage_listsTheFolder() throws Throwable {
        twoScripts();
        CommandRegistry registry = new CommandRegistry();
        registry.register(connect);

        new ConnectCommandPipes(registry, ctx).connect(NAME);

        assertEquals(BOTH, listed(NAME), this::output);
    }

    @Test
    void aClientWithNoNameYet_listsTheFolder() throws Throwable {
        twoScripts();
        accountIs("");

        type("connect " + NAME);

        assertEquals(BOTH, listed(NAME), this::output);
    }

    @Test
    void aHostWithNoAutoStart_listsTheFolder() throws Throwable {
        twoScripts();
        ctx.setAutoStartManager(null);

        type("connect " + NAME);

        assertEquals(BOTH, listed(NAME), this::output);
    }

    @Test
    void typedReconnect_listsTheFolder() throws Throwable {
        twoScripts();
        ctx.connect(NAME);
        Connection first = client(NAME);

        type("connect reconnect");

        assertNotSame(first, client(NAME), this::output);
        assertEquals(BOTH, listed(NAME), this::output);
    }

    @Test
    void reconnectOnAClientCard_listsTheFolder() throws Throwable {
        twoScripts();
        ctx.connect(NAME);
        Connection first = client(NAME);
        TestContexts.flush(ctx);
        LiveClientBoard board = board();

        board.actions().reconnect(ctx.clientKeyOf(NAME));

        assertNotSame(first, client(NAME), this::output);
        assertEquals(BOTH, listed(NAME), this::output);
    }

    private LiveClientBoard board() {
        SdnCatalogueRefresher catalogue = new SdnCatalogueRefresher(
                () -> new SdnCatalogueResult.Delivered(List.of(), false), Runnable::run,
                InstantSource.system(), () -> MID_JITTER);
        return new LiveClientBoard(ctx, _ -> { }, Clock.systemUTC(), catalogue,
                new SdnInstaller(tmp, new InstalledScriptsLedger(tmp, InstantSource.system())), Runnable::run);
    }

    // ── What is listed ──

    @Test
    void twoClients_shareNeitherScriptsNorTheirClasses() throws Throwable {
        twoScriptsAndTwoClients();
        ctx.loadScripts();

        type("connect " + NAME);
        type("connect " + OTHER_NAME);

        List<BotScript> loaded = ctx.getLastLoadReport().scripts();
        assertAll(
                () -> assertEquals(BOTH, listed(OTHER_NAME), this::output),
                () -> assertNotSame(cookOn(NAME), cookOn(OTHER_NAME)),
                () -> assertNotSame(cookOn(NAME).getClass(), cookOn(OTHER_NAME).getClass(), "static fields"),
                () -> assertFalse(loaded.contains(cookOn(NAME))),
                () -> assertFalse(loaded.contains(cookOn(OTHER_NAME))));
    }

    @Test
    void aScriptTheLastPassDidNotLoad_isNotListed() throws Throwable {
        twoScripts();
        LoadReport all = ctx.loadScriptReport();
        ctx.recordLoadReport(new LoadReport(all.results().stream()
                .filter(result -> result.scriptName().filter(FolderScriptJars.COOK::equals).isPresent()).toList()));

        type("connect " + NAME);

        assertEquals(List.of(FolderScriptJars.COOK), listed(NAME), this::output);
    }

    @Test
    void aScriptThatCannotBeMadeAgain_costsOnlyItself() throws Throwable {
        twoScripts();
        ctx.loadScripts();
        FolderScriptJars.whenACookIsMade(() -> {
            throw new IllegalStateException("not twice");
        });

        type("connect " + NAME);

        assertEquals(List.of(FolderScriptJars.MINER), listed(NAME), this::output);
    }

    @Test
    void aListingThatFails_leavesTheClientConnected() throws Throwable {
        twoScripts();
        FolderScriptJars.whenACookIsMade(() -> {
            throw new IllegalStateException("never");
        });

        type("connect " + NAME);

        assertAll(
                () -> assertTrue(client(NAME).isAlive()),
                () -> assertTrue(output().contains("is connected, but its scripts could not be listed"), this::output),
                () -> assertFalse(output().contains("Connection failed"), this::output));
    }

    @Test
    void connectOfAConnectedClient_addsNothingBesideAScriptThatIsSlowToStop() throws Throwable {
        twoScripts();
        ctx.connect(NAME);
        ScriptRuntime runtime = client(NAME).getRuntime();
        HeldScript held = new HeldScript();
        held.restartedOn(runtime);
        try {
            runtime.stopAll();

            type("connect " + NAME);

            assertEquals(List.of(HeldScript.NAME), listedOn(runtime), this::output);
        } finally {
            held.letGo();
        }
    }

    // ── Auto-start ──

    @Test
    void listing_startsNothing_andKeepsTheSavedList() throws Throwable {
        twoScripts();
        profiles.setAccountScripts(UUID, List.of(FolderScriptJars.MINER));
        profiles.setAutoStart(UUID, false);

        type("connect " + NAME);

        assertEquals(BOTH, listed(NAME), this::output);
        assertEquals(List.of(), runningOn(client(NAME).getRuntime()));
        assertEquals(List.of(FolderScriptJars.MINER), profiles.getAccountScripts(UUID));
    }

    @Test
    void autoStart_startsOnlyTheSavedScript_whichCanUseItsLibrary() throws Throwable {
        FolderScriptJars.cookWithLibrary(scripts, tmp.resolve("work"));
        agent(PID);
        ctx.loadScripts();
        profiles.setAccountScripts(UUID, List.of(FolderScriptJars.COOK));
        profiles.setAutoStart(UUID, true);

        type("connect " + NAME);

        assertEquals(List.of(FolderScriptJars.COOK), runningOn(client(NAME).getRuntime()), this::output);
        assertEquals(List.of(FolderScriptJars.COOK), profiles.getAccountScripts(UUID));
        assertEquals(FolderScriptJars.LIBRARY_ANSWER, askTheCookOn(NAME));
    }

    // ── A script on another client whose library JAR it has not used yet ──

    private String askTheCookOn(String name) {
        // rule-exception: {rule:no-casts} - the script's class exists only in the JAR this test built.
        Supplier<?> cook = (Supplier<?>) cookOn(name);
        try {
            return String.valueOf(cook.get());
        } catch (LinkageError e) {
            return e.toString();
        }
    }

    private void cookRunsOnTheFirstClient() throws Throwable {
        FolderScriptJars.cookWithLibrary(scripts, tmp.resolve("work"));
        agent(PID);
        agent(OTHER_PID);
        ctx.connect(NAME);
        autoStart.probeAndAutoStart(client(NAME));
        client(NAME).getRuntime().findRunner(FolderScriptJars.COOK).start();
        // The start saved it, and auto-start on the second client would run a load pass of its own.
        profiles.setAutoStart(UUID, false);
    }

    @Test
    void connectOfASecondClient_leavesTheFirstOnesLibrary() throws Throwable {
        cookRunsOnTheFirstClient();

        type("connect " + OTHER_NAME);

        assertEquals(FolderScriptJars.LIBRARY_ANSWER, askTheCookOn(NAME));
        assertEquals(FolderScriptJars.LIBRARY_ANSWER, askTheCookOn(OTHER_NAME));
    }

    @Test
    void reconnectOfASecondClient_leavesTheFirstOnesLibrary() throws Throwable {
        cookRunsOnTheFirstClient();
        ctx.connect(OTHER_NAME);

        type("connect reconnect");

        assertEquals(FolderScriptJars.LIBRARY_ANSWER, askTheCookOn(NAME));
        assertEquals(FolderScriptJars.LIBRARY_ANSWER, askTheCookOn(OTHER_NAME));
    }

    // ── At the same time as something else ──

    /** Runs {@code other} up to what {@code holdAt} is given, then lists the client while it is held there. */
    private void listWhileHeld(Connection conn, Runnable other, Consumer<Runnable> holdAt)
            throws InterruptedException {
        CountDownLatch making = new CountDownLatch(1);
        CountDownLatch letGo = new CountDownLatch(1);
        Thread held = Thread.ofPlatform().unstarted(other);
        holdAt.accept(() -> {
            if (Thread.currentThread() == held) {
                making.countDown();
                awaitQuietly(letGo);
            }
        });
        held.start();
        making.await();
        Thread listing = Thread.ofPlatform().start(() -> ctx.listScriptsOn(conn));
        while (listing.getState() != Thread.State.BLOCKED && listing.isAlive()) {
            Thread.onSpinWait();
        }
        letGo.countDown();
        held.join();
        listing.join();
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void connectDuringAReloadOfTheClient_listsTheReloadedScriptsOnce() throws Throwable {
        twoScripts();
        ctx.loadScripts();
        Connection conn = ctx.connect(NAME).orElseThrow();

        listWhileHeld(conn, () -> ctx.reloadScripts(List.of(conn), AfterReload.REGISTER_ONLY),
                hold -> betweenLoadAndRegister = hold);

        assertEquals(BOTH, listed(NAME), this::output);
        assertTrue(ctx.getLastLoadReport().scripts().contains(cookOn(NAME)), "from the reload");
    }

    @Test
    void connectDuringAnotherLoadPass_listsWhatThatPassLoaded() throws Throwable {
        twoScripts();
        ctx.loadScripts();
        Connection conn = ctx.connect(NAME).orElseThrow();

        listWhileHeld(conn, ctx::loadScripts, FolderScriptJars::whenACookIsMade);

        assertEquals(BOTH, listed(NAME), this::output);
        BotScript loaded = ctx.getLastLoadReport().scripts().getFirst();
        assertSame(loaded.getClass().getModule().getLayer().configuration(),
                cookOn(NAME).getClass().getModule().getLayer().configuration(), "from the files of that pass");
    }

    @Test
    void aStopAllWhileItLists_leavesNothingRunning() throws Throwable {
        twoScripts();
        FolderScriptJars.whenACookIsMade(() -> client(NAME).getRuntime().stopAll());

        type("connect " + NAME);

        assertEquals(List.of(), runningOn(client(NAME).getRuntime()));
    }

    @Test
    void aCloseWhileItLists_endsQuietly() throws Throwable {
        twoScripts();
        List<ScriptRuntime> closed = new ArrayList<>();
        FolderScriptJars.whenACookIsMade(() -> {
            closed.add(client(NAME).getRuntime());
            ctx.disconnectAll(true);
        });

        type("connect " + NAME);

        assertEquals(List.of(), ctx.getConnections());
        assertEquals(List.of(), runningOn(closed.getFirst()));
        assertFalse(output().contains("could not be listed"), this::output);
    }

    @Test
    void aClientClosedBeforeItIsListed_getsNothing() throws Throwable {
        twoScripts();
        Connection conn = ctx.connect(NAME).orElseThrow();
        ctx.disconnectAll(true);

        ctx.listScriptsOn(conn);

        assertEquals(List.of(), listedOn(conn.getRuntime()));
        assertSame(LoadReport.EMPTY, ctx.getLastLoadReport(), "no load pass for a client that is gone");
    }
}
