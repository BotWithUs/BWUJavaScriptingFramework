package com.botwithus.bot.cli;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.ScriptContext;
import com.botwithus.bot.api.ScriptManifest;
import com.botwithus.bot.cli.scripts.AfterReload;
import com.botwithus.bot.cli.settings.HostSettings;
import com.botwithus.bot.core.config.ScriptProfileStore;
import com.botwithus.bot.core.runtime.ScriptRunner;
import com.botwithus.bot.core.runtime.ScriptRuntime;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;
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

    /** Runs and does nothing. */
    public abstract static class IdleScript implements BotScript {
        @Override public void onStart(ScriptContext context) { }

        @Override public int onLoop() {
            return LOOP_MS;
        }

        @Override public void onStop() { }
    }

    @ScriptManifest(name = COOK)
    public static final class LocalCook extends IdleScript { }

    @ScriptManifest(name = MINER)
    public static final class LocalMiner extends IdleScript { }

    @BeforeEach
    void setUp() {
        ctx = spy(TestContexts.inDirInLine(tmp, new PrintStream(OutputStream.nullOutputStream())));
        doAnswer(ignored -> List.of(new LocalCook(), new LocalMiner())).when(ctx).loadScripts();
        doAnswer(ignored -> List.of()).when(ctx).loadBlueprints();
        settings = HostSettings.open(tmp.resolve("settings"));
        profiles = spy(new ScriptProfileStore(tmp.resolve("home")));
        autoStart = new AutoStartManager(ctx, profiles, settings, prefix -> List.of());
        ctx.setProfileStore(profiles);
        ctx.setAutoStartManager(autoStart);
    }

    @AfterEach
    void tearDown() {
        runtimes.forEach(ScriptRuntime::stopAll);
        // The host's event thread writes the remembered clients into tmp.
        TestContexts.flush(ctx);
        settings.close();
    }

    // ── Fixture ─────────────────────────────────────────────────────────────

    /** A client the host has connected to and not yet probed. */
    private Connection connected(String pipe, Map<String, Object> accountInfo) {
        ScriptRuntime runtime = TestContexts.runtime(pipe);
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

    /** The pipe breaks, and every script ends by itself for want of it: nobody stopped them. */
    private static void breakPipe(Connection conn) {
        when(conn.getPipe().isOpen()).thenReturn(false);
        for (ScriptRunner runner : conn.getRuntime().getRunners()) {
            runner.stop();
            assertTrue(runner.awaitStop(STOP_TIMEOUT_MS));
        }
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
        Connection conn = client(PIPE);
        when(conn.getPipe().isOpen()).thenReturn(false);

        assertTrue(conn.getRuntime().stopScript(COOK));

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

        closed.getRuntime().startScript(new LocalMiner());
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
}
