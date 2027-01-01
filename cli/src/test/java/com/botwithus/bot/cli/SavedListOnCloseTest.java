package com.botwithus.bot.cli;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.GameAPI;
import com.botwithus.bot.api.ScriptContext;
import com.botwithus.bot.api.ScriptManifest;
import com.botwithus.bot.api.isc.MessageBus;
import com.botwithus.bot.cli.scripts.AfterReload;
import com.botwithus.bot.cli.settings.HostSettings;
import com.botwithus.bot.core.config.ScriptProfileStore;
import com.botwithus.bot.core.impl.EventBusImpl;
import com.botwithus.bot.core.impl.ScriptContextImpl;
import com.botwithus.bot.core.impl.ScriptManagerImpl;
import com.botwithus.bot.core.pipe.PipeClient;
import com.botwithus.bot.core.pipe.PipeException;
import com.botwithus.bot.core.rpc.PipeResolution;
import com.botwithus.bot.core.rpc.ReconnectController;
import com.botwithus.bot.core.rpc.ReconnectPolicy;
import com.botwithus.bot.core.rpc.RpcClient;
import com.botwithus.bot.core.runtime.ScriptRunner;
import com.botwithus.bot.core.runtime.ScriptRuntime;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What the saved auto-start list of an account holds after its connection closes, for
 * every way a connection can close.
 *
 * <p>Every connection here is a real {@link Connection} over a real {@link ScriptRuntime},
 * closed by its real {@link Connection#close()}: only the pipe, the RPC transport and the
 * {@code scripts/} folder are stood in for. {@link StoreInstallsStickTest} covers the same
 * with a Store script still awaited.
 *
 * <p>Tests called a guard pass without the fix too.
 */
@Timeout(SavedListOnCloseTest.TIMEOUT_SECONDS)
class SavedListOnCloseTest {

    static final long TIMEOUT_SECONDS = 30;
    private static final long STOP_TIMEOUT_MS = 10_000;
    private static final int LOOP_MS = 20;
    private static final int LOGIN_SCREEN = 10;
    private static final int IN_GAME = 30;
    private static final String COOK = "Local Cook";
    private static final String MINER = "Local Miner";
    private static final String PIPE = "BotWithUs_1";
    private static final String OTHER_PIPE = "BotWithUs_2";
    private static final String ACCOUNT = "0123456789abcdef0123456789abcdef";
    private static final String OTHER_ACCOUNT = "fedcba9876543210fedcba9876543210";
    private static final String NAME = "Zezima";
    private static final String OTHER_NAME = "Oakheart";

    @TempDir
    Path tmp;

    private final List<ScriptRuntime> runtimes = new ArrayList<>();
    private CliContext ctx;
    private HostSettings settings;
    private ScriptProfileStore profiles;
    private AutoStartManager autoStart;

    /** What each script does in a loop, given its context; a test swaps them at will. */
    private volatile ToIntFunction<ScriptContext> cookLoop = context -> LOOP_MS;
    private volatile ToIntFunction<ScriptContext> minerLoop = context -> LOOP_MS;

    /** Does in each loop what the test says. */
    public abstract static class LoopingScript implements BotScript {
        private final ToIntFunction<ScriptContext> loop;
        private volatile ScriptContext context;

        LoopingScript(ToIntFunction<ScriptContext> loop) {
            this.loop = loop;
        }

        @Override public void onStart(ScriptContext context) {
            this.context = context;
        }

        @Override public int onLoop() {
            return loop.applyAsInt(context);
        }

        @Override public void onStop() { }
    }

    @ScriptManifest(name = COOK)
    public static final class LocalCook extends LoopingScript {
        LocalCook(ToIntFunction<ScriptContext> loop) {
            super(loop);
        }
    }

    @ScriptManifest(name = MINER)
    public static final class LocalMiner extends LoopingScript {
        LocalMiner(ToIntFunction<ScriptContext> loop) {
            super(loop);
        }
    }

    private LocalCook cook() {
        return new LocalCook(context -> cookLoop.applyAsInt(context));
    }

    private LocalMiner miner() {
        return new LocalMiner(context -> minerLoop.applyAsInt(context));
    }

    @BeforeEach
    void setUp() {
        ctx = spy(TestContexts.inDirInLine(tmp, new PrintStream(OutputStream.nullOutputStream())));
        doAnswer(ignored -> List.of(cook(), miner())).when(ctx).loadScripts();
        doAnswer(ignored -> List.of()).when(ctx).loadBlueprints();
        settings = HostSettings.open(tmp.resolve("settings"));
        profiles = spy(new ScriptProfileStore(tmp.resolve("home")));
        autoStart = new AutoStartManager(ctx, profiles, settings, prefix -> List.of());
        ctx.setProfileStore(profiles);
        ctx.setAutoStartManager(autoStart);
    }

    @AfterEach
    void tearDown() {
        ctx.disconnectAll(true);
        runtimes.forEach(ScriptRuntime::stopAll);
        // The host's event thread writes the remembered clients into tmp.
        TestContexts.flush(ctx);
        settings.close();
    }

    // ── Fixture ─────────────────────────────────────────────────────────────

    /** A client the host has connected to and not yet probed. */
    private Connection connected(String pipe, Map<String, Object> accountInfo) {
        return connected(pipe, accountInfo, TestContexts.runtime(pipe));
    }

    private Connection connected(String pipe, Map<String, Object> accountInfo, ScriptRuntime runtime) {
        runtimes.add(runtime);
        FakeAgent agent = new FakeAgent().reply(FakeAgent.GET_ACCOUNT_INFO, accountInfo).world(1);
        Connection conn = agent.connection(pipe, runtime);
        TestContexts.register(ctx, conn);
        return conn;
    }

    /** Connects {@code pipe} to {@link #ACCOUNT}, probes it and auto-starts, as the pipe scanner does. */
    private Connection client(String pipe) {
        return client(pipe, ACCOUNT, NAME);
    }

    private Connection client(String pipe, String uuid, String name) {
        Connection conn = connected(pipe, FakeAgent.accountInfo(name, name, uuid, IN_GAME, true));
        autoStart.probeAndAutoStart(conn);
        return conn;
    }

    private void save(String... names) {
        profiles.setAccountScripts(ACCOUNT, List.of(names));
    }

    private List<String> saved() {
        return profiles.getAccountScripts(ACCOUNT);
    }

    private static List<String> running(Connection conn) {
        return conn.getRuntime().getRunners().stream()
                .filter(ScriptRunner::isRunning)
                .map(ScriptRunner::getScriptName)
                .toList();
    }

    private static ScriptRunner runner(Connection conn, String name) {
        ScriptRunner runner = conn.getRuntime().findRunner(name);
        assertNotNull(runner, name + " is not registered on " + conn.getName());
        return runner;
    }

    private static void setPipeOpen(Connection conn, boolean isOpen) {
        when(conn.getPipe().isOpen()).thenReturn(isOpen);
    }

    /** The pipe comes back in place, and the RPC client reports that to its listeners. */
    private static void reopenPipe(Connection conn) {
        setPipeOpen(conn, true);
        ArgumentCaptor<Runnable> listeners = ArgumentCaptor.forClass(Runnable.class);
        verify(conn.getRpc(), atLeast(0)).addConnectionResetListener(listeners.capture());
        listeners.getAllValues().forEach(Runnable::run);
    }

    /** The pipe breaks, and every running script ends by itself over it: nobody stopped them. */
    private void breakPipe(Connection conn) {
        ToIntFunction<ScriptContext> cookBefore = cookLoop;
        ToIntFunction<ScriptContext> minerBefore = minerLoop;
        setPipeOpen(conn, false);
        cookLoop = SavedListOnCloseTest::failOverThePipe;
        minerLoop = SavedListOnCloseTest::failOverThePipe;
        awaitEnd(conn, COOK);
        awaitEnd(conn, MINER);
        assertEquals(List.of(), running(conn));
        cookLoop = cookBefore;
        minerLoop = minerBefore;
    }

    private static int failOverThePipe(ScriptContext context) {
        throw new IllegalStateException("the pipe is broken");
    }

    private static void awaitEnd(Connection conn, String name) {
        assertTrue(runner(conn, name).awaitStop(STOP_TIMEOUT_MS), name + " did not end");
    }

    /** Both scripts ended over a broken pipe, which is open again under the same connection. */
    private Connection recoveredAfterADrop() {
        save(COOK, MINER);
        Connection conn = client(PIPE);
        breakPipe(conn);
        reopenPipe(conn);
        return conn;
    }

    // ── Connection lost ─────────────────────────────────────────────────────

    @Test
    void connectionLost_leavesTheList_andTheNextConnectionStartsTheScriptsAgain() {
        save(COOK, MINER);
        Connection lost = client(PIPE);
        assertEquals(List.of(COOK, MINER), running(lost));

        ctx.handleConnectionError(PIPE);

        assertEquals(List.of(), running(lost));
        assertEquals(List.of(COOK, MINER), saved());
        assertEquals(List.of(COOK, MINER), running(client(PIPE)));
    }

    @Test
    void connectionLost_ofOneOfTwoClients_leavesBothLists_andTheOthersScripts() {
        save(COOK);
        profiles.setAccountScripts(OTHER_ACCOUNT, List.of(MINER));
        client(PIPE);
        Connection other = client(OTHER_PIPE, OTHER_ACCOUNT, OTHER_NAME);

        ctx.handleConnectionError(PIPE);

        assertEquals(List.of(COOK), saved());
        assertEquals(List.of(MINER), profiles.getAccountScripts(OTHER_ACCOUNT));
        assertEquals(List.of(MINER), running(other));
        assertEquals(List.of(COOK), running(client(PIPE)));
    }

    /** A script that answers the broken pipe by stopping itself was not stopped by the user. */
    @Test
    void aScriptThatStopsItselfOverABrokenPipe_staysInTheList() {
        save(COOK, MINER);
        ScriptRuntime runtime = new ScriptRuntime(new ScriptContextImpl(mock(GameAPI.class), new EventBusImpl(),
                mock(MessageBus.class)));
        Connection conn = connected(PIPE, FakeAgent.accountInfo(NAME, NAME, ACCOUNT, IN_GAME, true), runtime);
        autoStart.probeAndAutoStart(conn);
        setPipeOpen(conn, false);
        cookLoop = context -> {
            context.stopSelf();
            return LOOP_MS;
        };
        awaitEnd(conn, COOK);
        assertEquals(List.of(COOK, MINER), saved());
        setPipeOpen(conn, true);

        autoStart.saveAllState();

        assertEquals(List.of(MINER), running(conn));
        assertEquals(List.of(MINER, COOK), saved(), "what runs comes first");
    }

    /** Pressing Run on a client that is closed must not cost the script its place in the list. */
    @Test
    void aStartRefusedOnAClosedClient_leavesTheList() {
        save(COOK, MINER);
        Connection conn = client(PIPE);
        breakPipe(conn);

        runner(conn, COOK).start();
        autoStart.saveAllState();

        assertEquals(List.of(), running(conn));
        assertEquals(List.of(COOK, MINER), saved());
    }

    @Test
    void autoStart_onAClientThatIsGoneAgain_doesNotSayItStartedAnything() {
        ByteArrayOutputStream said = new ByteArrayOutputStream();
        doReturn(new PrintStream(said, true, StandardCharsets.UTF_8)).when(ctx).out();
        save(COOK, MINER);
        Connection conn = connected(PIPE, FakeAgent.accountInfo(NAME, NAME, ACCOUNT, IN_GAME, true));
        ctx.getStatusTracker().refresh(conn);
        setPipeOpen(conn, false);

        // Not through the probe, which registers every script: these are new to the client.
        autoStart.onConnectionEstablished(conn, NAME);

        assertEquals(List.of(), running(conn));
        assertNotNull(conn.getRuntime().findRunner(MINER), "the premise: its start was tried");
        assertFalse(said.toString(StandardCharsets.UTF_8).contains("Started"), said::toString);
        assertEquals(List.of(COOK, MINER), saved());
    }

    // ── A pipe that comes back under the same connection ────────────────────

    /**
     * The real reconnect controller over a real RPC client. The cook ends while the pipe
     * is down; the miner sees the same failure but ends only once the pipe is back.
     */
    @Test
    void aDropThatRecovers_keepsTheScriptsItEnded_evenOneThatEndsAfterwards() throws InterruptedException {
        save(COOK, MINER);
        PipeClient pipe = mock(PipeClient.class);
        AtomicBoolean isOpen = new AtomicBoolean(true);
        when(pipe.isOpen()).thenAnswer(ignored -> isOpen.get());
        doAnswer(ignored -> {
            isOpen.set(false);
            return null;
        }).when(pipe).close();
        doAnswer(ignored -> {
            isOpen.set(true);
            return null;
        }).when(pipe).reconnect(PIPE);
        doThrow(new PipeException("the agent hung up")).when(pipe).send(any());
        RpcClient rpc = new RpcClient(pipe);
        ScriptRuntime runtime = TestContexts.runtime(PIPE);
        runtimes.add(runtime);
        Connection conn = new Connection(PIPE, pipe, rpc, runtime, new ScriptManagerImpl(runtime));
        conn.setAccountInfo(FakeAgent.accountInfo(NAME, NAME, ACCOUNT, IN_GAME, true));
        CountDownLatch mayReopen = new CountDownLatch(1);
        CountDownLatch isBack = new CountDownLatch(1);
        ReconnectController controller = new ReconnectController(rpc::setDisconnectHandler, name -> {
            awaitUnchecked(mayReopen);
            rpc.reconnect(name);
        }, attempt -> new PipeResolution.Found(PIPE), PIPE, new ReconnectPolicy(1, 0, 1.0, 0), state -> {
            if (state.equals(conn.currentReconnectState()) && conn.isAlive()) {
                isBack.countDown();
            }
        }, event -> { });
        conn.setReconnectController(controller);
        controller.arm();
        TestContexts.register(ctx, conn);
        autoStart.onConnectionEstablished(conn, NAME);
        assertEquals(List.of(COOK, MINER), running(conn));

        CountDownLatch hasMinerFailed = new CountDownLatch(1);
        CountDownLatch mayMinerEnd = new CountDownLatch(1);
        minerLoop = context -> {
            try {
                rpc.callSync("get_current_world", Map.of());
            } finally {
                hasMinerFailed.countDown();
                awaitUnchecked(mayMinerEnd);
            }
            return LOOP_MS;
        };
        assertTrue(hasMinerFailed.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        cookLoop = context -> rpc.callSync("get_current_world", Map.of()).size();
        awaitEnd(conn, COOK);
        assertFalse(conn.isAlive());
        mayReopen.countDown();
        assertTrue(isBack.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        autoStart.saveAllState();
        assertEquals(List.of(MINER, COOK), saved(), "the miner has not ended yet");
        mayMinerEnd.countDown();
        awaitEnd(conn, MINER);

        autoStart.saveAllState();

        assertTrue(conn.isAlive());
        assertEquals(List.of(), running(conn), "a recovered pipe restarts nothing");
        assertEquals(List.of(MINER, COOK), saved());
    }

    private static void awaitUnchecked(CountDownLatch latch) {
        try {
            assertTrue(latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void afterADropThatRecovered_aDisconnectKeepsTheScriptsItEnded() {
        recoveredAfterADrop();

        ctx.disconnect(PIPE, true);

        assertEquals(List.of(COOK, MINER), saved());
        assertEquals(List.of(COOK, MINER), running(client(PIPE)));
    }

    /** Fails if an ended script is kept for good. */
    @Test
    void afterADropThatRecovered_aScriptTheUserStops_leavesTheList() {
        Connection conn = recoveredAfterADrop();

        assertFalse(conn.getRuntime().stopScript(COOK), "it was not running");

        assertEquals(List.of(MINER), saved());
        autoStart.saveAllState();
        assertEquals(List.of(MINER), saved());
    }

    /** Guard. */
    @Test
    void afterADropThatRecovered_stoppingAll_emptiesTheList() {
        Connection conn = recoveredAfterADrop();

        conn.getRuntime().stopAll();
        autoStart.saveAllState();

        assertEquals(List.of(), saved());
    }

    /** Fails if a start does not end the exception: the run's own end must count again. */
    @Test
    void afterADropThatRecovered_aScriptStartedAgain_followsItsRunAsUsual() {
        Connection conn = recoveredAfterADrop();
        runner(conn, COOK).start();
        cookLoop = context -> -1;
        awaitEnd(conn, COOK);

        autoStart.saveAllState();

        assertEquals(List.of(MINER), saved());
    }

    /** Guard: a name taken off the list by hand is not put back. */
    @Test
    void afterADropThatRecovered_aScriptTakenOffTheList_staysOff() {
        recoveredAfterADrop();
        save(MINER);

        autoStart.saveAllState();

        assertEquals(List.of(MINER), saved());
    }

    /** Guard: a script that lived through a drop, then ended by itself, leaves the list as ever. */
    @Test
    void aScriptThatOutlivedADrop_andEndsLater_leavesTheList() throws InterruptedException {
        save(COOK, MINER);
        Connection conn = client(PIPE);
        awaitLoops(2);
        setPipeOpen(conn, false);
        awaitLoops(2);
        reopenPipe(conn);
        awaitLoops(2);
        cookLoop = context -> -1;
        awaitEnd(conn, COOK);

        autoStart.saveAllState();

        assertEquals(List.of(MINER), saved());
    }

    /** Waits until the cook has begun {@code count} more loops. */
    private void awaitLoops(int count) throws InterruptedException {
        CountDownLatch loops = new CountDownLatch(count);
        cookLoop = context -> {
            loops.countDown();
            return LOOP_MS;
        };
        assertTrue(loops.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    }

    /** The user's stop counts at once, though nothing else changes the list while the pipe is down. */
    @Test
    void aScriptTheUserStopsWhileThePipeIsDown_leavesTheList() {
        save(COOK, MINER);
        Connection conn = client(PIPE);
        setPipeOpen(conn, false);

        assertTrue(conn.getRuntime().stopScript(COOK));

        assertEquals(List.of(MINER), saved());
    }

    // ── Reload ──────────────────────────────────────────────────────────────

    /** Runs {@code during} in the reload's load pass: its scripts are stopped, none started again. */
    private void reloadWith(Connection conn, AfterReload after, Supplier<List<BotScript>> during) {
        doAnswer(ignored -> during.get()).when(ctx).loadScripts();
        ctx.reloadScripts(List.of(conn), after);
    }

    @Test
    void aConnectionLostDuringAReload_keepsWhatRanBefore() {
        save(COOK, MINER);

        reloadWith(client(PIPE), AfterReload.RESTART_RUNNING, () -> {
            ctx.handleConnectionError(PIPE);
            return List.of(cook(), miner());
        });

        assertEquals(List.of(COOK, MINER), saved());
    }

    @Test
    void aShutdownDuringAReload_keepsWhatRanBefore() {
        save(COOK, MINER);

        reloadWith(client(PIPE), AfterReload.RESTART_RUNNING, () -> {
            autoStart.saveAllState();
            ctx.disconnectAll();
            return List.of(cook(), miner());
        });

        assertEquals(List.of(COOK, MINER), saved());
    }

    /** A failed reload leaves nothing running, but the user stopped nothing. Later changes count again. */
    @Test
    void aReloadThatFails_keepsWhatRanBefore_andTheListFollowsTheClientAgain() {
        save(COOK, MINER);
        Connection conn = client(PIPE);

        assertThrows(IllegalStateException.class, () -> reloadWith(conn, AfterReload.RESTART_RUNNING, () -> {
            throw new IllegalStateException("the scripts cannot be loaded");
        }));

        assertEquals(List.of(COOK, MINER), saved());
        conn.getRuntime().startScript(miner());
        assertEquals(List.of(MINER), saved());
    }

    @Test
    void aSaveAskedForDuringAReload_waitsForItsEnd() {
        save(COOK, MINER);
        Connection conn = client(PIPE);
        List<String> savedMeanwhile = new ArrayList<>();

        reloadWith(conn, AfterReload.RESTART_RUNNING, () -> {
            autoStart.saveState(conn);
            savedMeanwhile.addAll(saved());
            return List.of(cook());
        });

        assertEquals(List.of(COOK, MINER), savedMeanwhile);
        assertEquals(List.of(COOK), saved());
    }

    /** Guard. */
    @Test
    void aScriptGoneAfterAReload_leavesTheList() {
        save(COOK, MINER);

        reloadWith(client(PIPE), AfterReload.RESTART_RUNNING, () -> List.of(cook()));

        assertEquals(List.of(COOK), saved());
    }

    /** Guard: a reload that starts nothing leaves nothing running, so nothing listed. */
    @Test
    void aReloadThatOnlyRegisters_emptiesTheList() {
        save(COOK, MINER);

        reloadWith(client(PIPE), AfterReload.REGISTER_ONLY, () -> List.of(cook(), miner()));

        assertEquals(List.of(), saved());
    }

    /** The miner's JAR is gone after the reload, so only the cook is still wanted. */
    @Test
    void afterADropThatRecovered_aReloadKeepsTheEndedScriptsItFound() {
        Connection conn = recoveredAfterADrop();

        reloadWith(conn, AfterReload.RESTART_RUNNING, () -> List.of(cook()));

        assertEquals(List.of(), running(conn));
        assertEquals(List.of(COOK), saved());
    }

    // ── Two things at once ──────────────────────────────────────────────────

    /** The starting thread is held just before it adds the name; the stop goes first. */
    @Test
    void aScriptStoppedWhileItIsStarting_isNotAdded() throws InterruptedException {
        ScriptRuntime runtime = TestContexts.runtime(PIPE);
        runtimes.add(runtime);
        Connection conn = spy(new FakeAgent()
                .reply(FakeAgent.GET_ACCOUNT_INFO, FakeAgent.accountInfo(NAME, NAME, ACCOUNT, IN_GAME, true))
                .world(1).connection(PIPE, runtime));
        TestContexts.register(ctx, conn);
        autoStart.probeAndAutoStart(conn);
        ScriptRunner cook = runner(conn, COOK);
        CountDownLatch isAdding = new CountDownLatch(1);
        CountDownLatch mayAdd = new CountDownLatch(1);
        Thread starting = Thread.ofPlatform().unstarted(cook::start);
        doAnswer(call -> {
            if (Thread.currentThread() == starting) {
                isAdding.countDown();
                awaitUnchecked(mayAdd);
            }
            return call.callRealMethod();
        }).when(conn).getAccountUuid();
        starting.start();
        assertTrue(isAdding.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));

        assertTrue(runtime.stopScript(COOK));
        mayAdd.countDown();
        starting.join();

        assertEquals(List.of(), running(conn));
        assertEquals(List.of(), saved());
    }

    /**
     * The connection is lost, and its scripts stopped by the close, just after a save has
     * found it still on the host. The save must have read what ran before it asked.
     */
    @Test
    void aConnectionLostInTheMiddleOfASave_doesNotEmptyTheList() {
        save(COOK, MINER);
        Connection conn = client(PIPE);
        AtomicBoolean isLost = new AtomicBoolean();
        doAnswer(call -> {
            Object before = call.callRealMethod();
            if (isLost.compareAndSet(false, true)) {
                ctx.handleConnectionError(PIPE);
            }
            return before;
        }).when(ctx).getConnections();

        autoStart.onScriptsChanged(conn);

        assertTrue(isLost.get());
        assertEquals(List.of(), running(conn));
        assertEquals(List.of(COOK, MINER), saved());
    }

    // ── Disconnect, rebuild, Forget ─────────────────────────────────────────

    @Test
    void disconnect_savesWhatWasRunning_andTheCloseDoesNotChangeIt() {
        save(COOK, MINER);
        Connection conn = client(PIPE);
        runner(conn, MINER).stop();

        ctx.disconnect(PIPE, true);

        assertEquals(List.of(), running(conn));
        assertEquals(List.of(COOK), saved());
    }

    @Test
    void disconnectAll_savesWhatWasRunningOnEachClient() {
        client(PIPE);
        Connection other = client(OTHER_PIPE, OTHER_ACCOUNT, OTHER_NAME);
        runner(ctx.getConnections().getFirst(), COOK).start();
        runner(other, MINER).start();

        ctx.disconnectAll(true);

        assertEquals(List.of(), ctx.getConnections());
        assertEquals(List.of(COOK), saved());
        assertEquals(List.of(MINER), profiles.getAccountScripts(OTHER_ACCOUNT));
    }

    /** What a Reconnect or a Retry does to a connection with nothing left to retry. */
    @Test
    void rebuildingADeadConnection_leavesTheList_andTheNewOneStartsTheScriptsAgain() {
        save(COOK, MINER);
        breakPipe(client(PIPE));

        ctx.disconnect(PIPE, true);

        assertEquals(List.of(COOK, MINER), saved());
        assertEquals(List.of(COOK, MINER), running(client(PIPE)));
    }

    @Test
    void forgettingADeadClient_leavesTheList() {
        save(COOK, MINER);
        breakPipe(client(PIPE));

        assertEquals(ForgetResult.FORGOTTEN, ctx.forget(PIPE));

        assertEquals(List.of(COOK, MINER), saved());
    }

    // ── Host shutdown ───────────────────────────────────────────────────────

    /** The {@code exit} command: a client with running scripts is saved, then left for the process to end. */
    @Test
    void shutdown_savesAClientItSkips() {
        save(COOK, MINER);
        Connection conn = client(PIPE);
        runner(conn, MINER).stop();

        ctx.disconnectAll();

        assertEquals(List.of(COOK), running(conn));
        assertEquals(List.of(COOK), saved());
    }

    /** Known by its account but still at the login screen: auto-start has not had its turn. */
    @Test
    void shutdown_atTheLoginScreen_leavesTheList() {
        save(COOK);
        Connection conn = connected(PIPE, FakeAgent.accountInfo("", NAME, ACCOUNT, LOGIN_SCREEN, true));
        conn.setAccountInfo(FakeAgent.accountInfo("", NAME, ACCOUNT, LOGIN_SCREEN, true));

        autoStart.saveAllState();
        ctx.disconnectAll();

        assertEquals(List.of(), ctx.getConnections());
        assertEquals(List.of(COOK), saved());
    }

    // ── A newer connection of the same account ──────────────────────────────

    /** An old connection that runs nothing, beside a newer one that runs the listed scripts. */
    private Connection oldBesideNewer() {
        Connection old = client(PIPE);
        save(COOK, MINER);
        assertEquals(List.of(COOK, MINER), running(client(OTHER_PIPE)));
        return old;
    }

    @Test
    void disconnectingAnOldConnection_leavesTheNewerOnesList() {
        oldBesideNewer();

        ctx.disconnect(PIPE, true);

        assertEquals(List.of(COOK, MINER), saved());
    }

    @Test
    void losingAnOldConnection_leavesTheNewerOnesList() {
        oldBesideNewer();

        ctx.handleConnectionError(PIPE);

        assertEquals(List.of(COOK, MINER), saved());
    }

    @Test
    void disconnectAll_withTwoConnectionsOfOneAccount_keepsTheNewerOnesList() {
        oldBesideNewer();

        ctx.disconnectAll(true);

        assertEquals(List.of(COOK, MINER), saved());
    }

    /** What a script thread or a scheduled start may still do once its connection is gone. */
    @Test
    void aClosedConnection_cannotSaveLate() {
        save(COOK, MINER);
        Connection closed = client(PIPE);
        ctx.handleConnectionError(PIPE);
        client(PIPE);

        closed.getRuntime().startScript(miner());
        closed.getRuntime().stopScript(MINER);

        assertEquals(List.of(COOK, MINER), saved());
    }

    /**
     * A stop is being saved when its connection is lost, and the account is back before
     * the write lands. The new connection reads the list after the write, not before.
     */
    @Test
    void aSaveUnderWayWhenTheConnectionIsLost_landsBeforeTheNextOneReads() throws InterruptedException {
        save(COOK, MINER);
        Connection old = client(PIPE);
        CountDownLatch isWriting = new CountDownLatch(1);
        CountDownLatch mayWrite = new CountDownLatch(1);
        doAnswer(call -> {
            isWriting.countDown();
            assertTrue(mayWrite.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            return call.callRealMethod();
        }).when(profiles).setAccountScripts(ACCOUNT, List.of(COOK));
        Thread stopping = Thread.ofPlatform().start(() -> old.getRuntime().stopScript(MINER));
        isWriting.await();
        // On its own thread: the close also reports a change, which waits for the write.
        Thread losing = Thread.ofPlatform().start(() -> ctx.handleConnectionError(PIPE));
        while (!ctx.getConnections().isEmpty()) {
            Thread.onSpinWait();
        }

        Connection next = connected(PIPE, FakeAgent.accountInfo(NAME, NAME, ACCOUNT, IN_GAME, true));
        Thread connecting = Thread.ofPlatform().start(() -> autoStart.probeAndAutoStart(next));
        while (connecting.isAlive() && connecting.getState() != Thread.State.BLOCKED) {
            Thread.onSpinWait();
        }
        mayWrite.countDown();
        stopping.join();
        losing.join();
        connecting.join();

        assertEquals(List.of(COOK), running(next));
        assertEquals(List.of(COOK), saved());
    }

    // ── A live connection ───────────────────────────────────────────────────

    /** Guard. */
    @Test
    void stoppingAScript_onALiveConnection_takesItOffTheList() {
        save(COOK, MINER);
        Connection conn = client(PIPE);

        assertTrue(conn.getRuntime().stopScript(MINER));

        assertEquals(List.of(COOK), saved());
    }

    /** Guard. */
    @Test
    void stoppingAll_onALiveConnection_emptiesTheList() {
        save(COOK, MINER);
        Connection conn = client(PIPE);

        conn.getRuntime().stopAll();

        assertEquals(List.of(), saved());
    }

    /** The CLI and most of the GUI start a runner directly, which reports no state change. */
    @Test
    void aScriptStartedDirectly_isSaved_andStartsAgainAfterALoss() {
        Connection conn = client(PIPE);
        assertEquals(List.of(), running(conn));

        runner(conn, COOK).start();

        assertEquals(List.of(COOK), saved());
        ctx.handleConnectionError(PIPE);
        assertEquals(List.of(COOK), running(client(PIPE)));
    }

    /** A reload stops everything, then starts the runners directly. */
    @Test
    void scriptsRestartedByAReload_startAgainAfterALoss() {
        save(COOK, MINER);
        Connection conn = client(PIPE);

        ctx.reloadScripts(List.of(conn), AfterReload.RESTART_RUNNING);
        assertEquals(List.of(COOK, MINER), running(conn));
        ctx.handleConnectionError(PIPE);

        assertEquals(List.of(COOK, MINER), running(client(PIPE)));
        assertFalse(conn.hasRunningScripts());
    }

    // ── A script restarted while its last run is still finishing ────────────

    /** Starts the cook, which stays in its loop until {@code letGo}, and restarts it there. */
    private Connection cookWaitingToRunAgain(CountDownLatch letGo) {
        save(COOK);
        CountDownLatch looping = new CountDownLatch(1);
        cookLoop = context -> {
            looping.countDown();
            awaitThroughInterrupts(letGo);
            return LOOP_MS;
        };
        Connection conn = client(PIPE);
        awaitUnchecked(looping);
        runner(conn, COOK).stop();
        runner(conn, COOK).start();
        assertEquals(List.of(), running(conn), "its last run has not ended");
        return conn;
    }

    private static void awaitThroughInterrupts(CountDownLatch latch) {
        while (latch.getCount() > 0) {
            try {
                latch.await();
            } catch (InterruptedException e) {
                // A long key press does not end over a stop either.
            }
        }
    }

    @Test
    void aScriptWaitingToRunAgain_staysInTheList_andHoldsItsConnection() {
        CountDownLatch letGo = new CountDownLatch(1);
        try {
            Connection conn = cookWaitingToRunAgain(letGo);

            autoStart.saveState(conn);

            assertEquals(List.of(COOK), saved());
            assertTrue(conn.hasRunningScripts());
        } finally {
            letGo.countDown();
        }
    }

    @Test
    void aScriptWaitingToRunAgain_thatTheUserStops_leavesTheList() {
        CountDownLatch letGo = new CountDownLatch(1);
        try {
            Connection conn = cookWaitingToRunAgain(letGo);

            assertTrue(conn.getRuntime().stopScript(COOK));

            assertEquals(List.of(), saved());
            assertFalse(conn.hasRunningScripts());
        } finally {
            letGo.countDown();
        }
    }

    @Test
    void aScriptWaitingToRunAgain_neverDoesOnAClosedConnection() {
        CountDownLatch letGo = new CountDownLatch(1);
        try {
            Connection conn = cookWaitingToRunAgain(letGo);
            ScriptRunner cook = runner(conn, COOK);
            Instant onlyStart = cook.lastStartedAt();

            conn.close();
            assertFalse(cook.isStartWaiting());
            letGo.countDown();

            assertTrue(cook.awaitStop(STOP_TIMEOUT_MS));
            assertFalse(cook.isRunning());
            assertEquals(onlyStart, cook.lastStartedAt());
        } finally {
            letGo.countDown();
        }
    }

    @Test
    void aScriptWaitingToRunAgain_isStartedByAReload() {
        CountDownLatch letGo = new CountDownLatch(1);
        try {
            Connection conn = cookWaitingToRunAgain(letGo);
            ScriptRunner before = runner(conn, COOK);

            ctx.reloadScripts(List.of(conn), AfterReload.RESTART_RUNNING);

            assertFalse(before.isStartWaiting(), "the reload replaced it");
            assertEquals(List.of(COOK), running(conn));
            assertEquals(List.of(COOK), saved());
        } finally {
            letGo.countDown();
        }
    }

    // ── An unloaded copy that is still listed ───────────────────────────────

    /** A stop-all gave up on the script, which ended later: auto-start makes a new copy. */
    @Test
    void autoStart_passesOverACopyThatWasUnloaded_andStartsAFreshOne() {
        CountDownLatch looping = new CountDownLatch(1);
        CountDownLatch letGo = new CountDownLatch(1);
        save(COOK);
        cookLoop = context -> {
            looping.countDown();
            awaitThroughInterrupts(letGo);
            return LOOP_MS;
        };
        Connection conn = connected(PIPE, FakeAgent.accountInfo(NAME, NAME, ACCOUNT, IN_GAME, true));
        ctx.getStatusTracker().refresh(conn);
        ctx.loadScripts().forEach(conn.getRuntime()::registerScript);
        ScriptRunner unloaded = runner(conn, COOK);
        // The real watchdog could cut the held run off on a busy PC.
        unloaded.setWatchdogArmer(null);
        unloaded.start();
        awaitUnchecked(looping);
        conn.getRuntime().stopAll();
        letGo.countDown();
        assertTrue(unloaded.awaitStop(STOP_TIMEOUT_MS));
        save(COOK);

        autoStart.onConnectionEstablished(conn, NAME);

        assertEquals(List.of(COOK), running(conn));
        assertFalse(unloaded.isRunning());
    }
}
