package com.botwithus.bot.cli;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.ScriptContext;
import com.botwithus.bot.api.ScriptManifest;
import com.botwithus.bot.cli.command.CommandParser;
import com.botwithus.bot.cli.command.impl.AutoStartCommand;
import com.botwithus.bot.cli.log.LogBuffer;
import com.botwithus.bot.cli.log.LogCapture;
import com.botwithus.bot.cli.scripts.AfterReload;
import com.botwithus.bot.cli.settings.HostSettings;
import com.botwithus.bot.core.config.ScriptProfileStore;
import com.botwithus.bot.core.runtime.ScriptRunner;
import com.botwithus.bot.core.runtime.ScriptRuntime;
import com.botwithus.bot.core.runtime.SdnDelivery;
import com.botwithus.bot.core.sdn.InstalledScriptsLedger;
import com.botwithus.bot.core.sdn.SdnCatalogueEntry;
import com.botwithus.bot.core.sdn.SdnCatalogueRefresher;
import com.botwithus.bot.core.sdn.SdnCatalogueResult;
import com.botwithus.bot.core.sdn.SdnInstallResult;
import com.botwithus.bot.core.sdn.SdnInstaller;
import com.botwithus.bot.core.sdn.SdnPipeRoute;
import com.botwithus.bot.core.sdn.SdnReasonText;
import com.botwithus.bot.core.sdn.StoreRestorer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A Store install sticks: it is on a client after the host restarts, after a
 * reload of {@code scripts/}, and on a client that connects after the install, and
 * auto-start finds it after a restart.
 *
 * <p>Built the way the GUI host builds it: a real {@link CliContext} per host
 * process, a real {@link SdnInstaller}, ledger, shelf and {@link StoreRestorer}, and
 * real {@link ScriptRuntime}s. Only the launcher (a delivery source), the pipe (a
 * mocked {@link Connection}) and the {@code scripts/} folder (empty) are stood in for.
 * A "restart" is a second host over the same ledger directory and nothing else.
 */
class StoreInstallsStickTest {

    private static final Instant NOW = Instant.parse("2026-10-23T12:00:00Z");
    private static final String ENTRY_ID = "42";
    private static final String SCRIPT_NAME = "Store Woodcutter";
    private static final String ACCOUNT = "0123456789abcdef0123456789abcdef";
    private static final String DISPLAY_NAME = "Zezima";
    private static final int BUILD = 3;
    private static final int LOOP_MS = 20;
    private static final long START_TIMEOUT_SECONDS = 10;
    private static final double MID_JITTER = 0.5;

    @TempDir
    Path tmp;

    private final List<ScriptRuntime> runtimes = new ArrayList<>();
    private final List<HostSettings> settings = new ArrayList<>();
    private final ByteArrayOutputStream output = new ByteArrayOutputStream();
    private int hosts;
    /** The restorers' clock; a test moves it to let a wait pass. */
    private final AtomicReference<Instant> now = new AtomicReference<>(NOW);

    /** The delivered script. Counts its own starts, which is its per-run state. */
    @ScriptManifest(name = SCRIPT_NAME)
    public static final class StoreWoodcutter implements BotScript {
        private final AtomicInteger starts = new AtomicInteger();

        @Override public void onStart(ScriptContext context) {
            starts.incrementAndGet();
        }

        @Override public int onLoop() {
            return LOOP_MS;
        }

        @Override public void onStop() { }

        int starts() {
            return starts.get();
        }
    }

    private static final String FISHER_ID = "43";
    private static final String FISHER_NAME = "Store Fisher";
    private static final String MINER_ID = "44";
    private static final String MINER_NAME = "Store Miner";
    private static final String LOCAL_NAME = "Local Cook";
    private static final String TYPO = "Store Woodcuter";
    private static final String LATER = "It will start if the launcher delivers it later.";

    /** Another Store script, for a restore that delivers something nobody waits for. */
    @ScriptManifest(name = FISHER_NAME)
    public static final class StoreFisher extends IdleScript { }

    /** A third, so that more than two restores in a row can each deliver something. */
    @ScriptManifest(name = MINER_NAME)
    public static final class StoreMiner extends IdleScript { }

    /** A script from {@code scripts/}, which the launcher has nothing to do with. */
    @ScriptManifest(name = LOCAL_NAME)
    public static final class LocalCook extends IdleScript { }

    /** Runs and does nothing. */
    public abstract static class IdleScript implements BotScript {
        @Override public void onStart(ScriptContext context) { }

        @Override public int onLoop() {
            return LOOP_MS;
        }

        @Override public void onStop() { }
    }

    /** A Store of three scripts whose launcher refuses the ids a test names. */
    private static final class FakeStore {
        private static final Map<String, Supplier<BotScript>> SCRIPTS = Map.of(ENTRY_ID, StoreWoodcutter::new,
                FISHER_ID, StoreFisher::new, MINER_ID, StoreMiner::new);

        private final Set<String> refused = ConcurrentHashMap.newKeySet();
        private final List<SdnCatalogueEntry> catalogue = new CopyOnWriteArrayList<>(List.of(entry(),
                entry(FISHER_ID, FISHER_NAME, StoreFisher.class), entry(MINER_ID, MINER_NAME, StoreMiner.class)));
        private volatile String asked = ENTRY_ID;

        /** The jar for the id asked for last. */
        SdnDelivery deliver() {
            Supplier<BotScript> maker = SCRIPTS.get(asked);
            return new SdnDelivery(1, List.of(new SdnDelivery.Jar(0, List.of(maker.get()), List.of(maker))));
        }

        /** {@code installer} behind a launcher that refuses {@link #refused}. */
        Function<List<SdnCatalogueEntry>, SdnInstallResult> through(SdnInstaller installer) {
            return entries -> {
                asked = entries.getFirst().id();
                return refused.contains(asked) ? new SdnInstallResult.Failed("the server failed")
                        : installer.install(entries);
            };
        }

        void installAll(Host host) {
            for (SdnCatalogueEntry each : catalogue) {
                assertInstanceOf(SdnInstallResult.Installed.class, through(host.installer()).apply(List.of(each)));
            }
        }
    }

    /** What one host process is made of. */
    private record Host(CliContext ctx, SdnInstaller installer, StoreRestorer restorer,
                        List<Runnable> queuedRestores) {

        void runQueuedRestores() {
            List<Runnable> tasks = List.copyOf(queuedRestores);
            queuedRestores.clear();
            tasks.forEach(Runnable::run);
        }
    }

    @AfterEach
    void tearDown() {
        runtimes.forEach(ScriptRuntime::stopAll);
        settings.forEach(HostSettings::close);
    }

    private static SdnCatalogueEntry entry() {
        return entry(ENTRY_ID, SCRIPT_NAME, StoreWoodcutter.class);
    }

    private static SdnCatalogueEntry entry(String id, String name, Class<? extends BotScript> script) {
        return new SdnCatalogueEntry(id, name, "author", "me", "1.0", "2", "", "",
                script.getName(), false, true, true, false, null, null, BUILD);
    }

    /** The launcher: one jar holding the script, with its provider to make more. */
    private static SdnDelivery oneJar() {
        return new SdnDelivery(1, List.of(new SdnDelivery.Jar(0, List.of(new StoreWoodcutter()),
                List.of(StoreWoodcutter::new))));
    }

    private Host host(Supplier<SdnDelivery> launcher, boolean defersRestores) {
        return host(launcher, List.of(entry()), installer -> installer::install, defersRestores);
    }

    /** A host on {@code store} whose restores run when the test says so. */
    private Host host(FakeStore store) {
        return host(store::deliver, store.catalogue, store::through, true);
    }

    private Host host(Supplier<SdnDelivery> launcher, List<SdnCatalogueEntry> entries,
                      Function<SdnInstaller, Function<List<SdnCatalogueEntry>, SdnInstallResult>> asking,
                      boolean defersRestores) {
        hosts++;
        Path dir = tmp.resolve("host" + hosts);
        PrintStream ps = new PrintStream(output, true, StandardCharsets.UTF_8);
        LogBuffer logBuffer = new LogBuffer();
        CliContext ctx = spy(new CliContext(logBuffer, new LogCapture(logBuffer, ps, ps), dir.resolve("groups.json")));
        HostSettings hostSettings = HostSettings.open(dir.resolve("settings"));
        settings.add(hostSettings);
        ctx.setSettings(hostSettings);
        // The scripts folder is empty: only the Store can supply this script.
        doReturn(List.of()).when(ctx).loadScripts();
        doReturn(List.of()).when(ctx).loadBlueprints();
        InstalledScriptsLedger ledger = new InstalledScriptsLedger(tmp.resolve("home"), InstantSource.fixed(NOW));
        SdnInstaller installer = new SdnInstaller(tmp.resolve("rendezvous"), () -> true, launcher,
                SdnPipeRoute.none(), ledger, ctx.storeShelf());
        SdnCatalogueRefresher catalogue = new SdnCatalogueRefresher(
                () -> new SdnCatalogueResult.Delivered(entries, false), Runnable::run,
                InstantSource.fixed(NOW), () -> MID_JITTER);
        catalogue.requestNow();
        List<Runnable> queued = new CopyOnWriteArrayList<>();
        Executor restores = defersRestores ? queued::add : Runnable::run;
        StoreRestorer restorer = new StoreRestorer(new StoreRestorer.Deps(ledger, installer.shelf(),
                catalogue::shown, installer::isDeliveryEnabled, asking.apply(installer),
                ctx::registerStoreScriptsOnLiveClients, restores, now::get));
        ctx.setStoreRestorer(restorer);
        return new Host(ctx, installer, restorer, queued);
    }

    private Host host() {
        return host(StoreInstallsStickTest::oneJar, false);
    }

    private Connection client(Host host, String name) {
        ScriptRuntime runtime = new ScriptRuntime(mock(ScriptContext.class));
        runtimes.add(runtime);
        Connection conn = mock(Connection.class);
        when(conn.getName()).thenReturn(name);
        when(conn.getIdentifiedUuid()).thenReturn(Optional.of(ACCOUNT));
        when(conn.isAlive()).thenReturn(true);
        when(conn.getRuntime()).thenReturn(runtime);
        assertTrue(host.ctx().registerConnection(conn));
        return conn;
    }

    /** The click: the installer asks the launcher, then the delivery goes to every live client. */
    private static void install(Host host) {
        SdnInstallResult result = host.installer().install(List.of(entry()));
        SdnInstallResult.Installed installed = assertInstanceOf(SdnInstallResult.Installed.class, result);
        host.ctx().registerStoreScriptsOnLiveClients(installed.scripts());
    }

    private static ScriptRunner storeRunner(Connection conn) {
        ScriptRunner runner = conn.getRuntime().findRunner(SCRIPT_NAME);
        assertNotNull(runner, "the Store script is not registered on " + conn.getName());
        return runner;
    }

    private static StoreWoodcutter script(Connection conn) {
        return assertInstanceOf(StoreWoodcutter.class, storeRunner(conn).getScript());
    }

    private String output() {
        return output.toString(StandardCharsets.UTF_8);
    }

    /**
     * Restart. The restore runs before any client connects, as the host's start-up
     * timer runs it, so it does not depend on a client connecting to happen.
     * Fails at 5e5a8e1: nothing reads the ledger back, so the new host has nothing.
     */
    @Test
    void installThenRestart_theScriptIsOnTheNewHostsClients() {
        install(host());

        Host restarted = host();
        restarted.restorer().request();
        Connection conn = client(restarted, "BotWithUs_1");

        assertEquals(SCRIPT_NAME, storeRunner(conn).getScriptName());
        assertTrue(restarted.restorer().pending().isEmpty());
    }

    /** Restart, with the client already connected when the restore lands. */
    @Test
    void installThenRestart_aClientConnectedBeforeTheRestoreGetsItToo() {
        install(host());

        Host restarted = host(StoreInstallsStickTest::oneJar, true);
        Connection conn = client(restarted, "BotWithUs_1");
        assertEquals(1, restarted.queuedRestores().size(), "the connect nudged the restorer");
        restarted.runQueuedRestores();

        storeRunner(conn);
    }

    /** Fails at 5e5a8e1: a reload registers only what {@code scripts/} holds. */
    @Test
    void installThenReload_theScriptIsStillRegistered() {
        Host host = host();
        Connection conn = client(host, "BotWithUs_1");
        install(host);
        storeRunner(conn);

        host.ctx().reloadScripts(List.of(conn), AfterReload.REGISTER_ONLY);

        storeRunner(conn);
    }

    /** Fails at 5e5a8e1: a delivery is registered only on the clients live at the click. */
    @Test
    void installThenConnectANewClient_theScriptIsAvailableThere() {
        Host host = host();
        install(host);

        Connection later = client(host, "BotWithUs_2");

        storeRunner(later);
    }

    /**
     * A client whose pipe was down at the install keeps its connection when the pipe
     * recovers, so nothing registers the script on it then. A reload does, which is
     * what the Start-on dialog tells the user to do.
     */
    @Test
    void installWhileAClientsPipeIsDown_aReloadAfterItRecoversLoadsTheScriptThere() {
        Host host = host();
        Connection conn = client(host, "BotWithUs_1");
        when(conn.isAlive()).thenReturn(false);
        install(host);
        when(conn.isAlive()).thenReturn(true);
        assertNull(conn.getRuntime().findRunner(SCRIPT_NAME), "the recovered client was not given the script");

        host.ctx().reloadScripts(List.of(conn), AfterReload.REGISTER_ONLY);

        storeRunner(conn);
    }

    /**
     * Fails at 5e5a8e1: the Store registered its one delivered object on every
     * client, so a start on one client counted on the other's script too.
     */
    @Test
    @Timeout(START_TIMEOUT_SECONDS)
    void twoClients_getTheirOwnInstance_andPerRunStateDoesNotLeak() throws InterruptedException {
        Host host = host();
        Connection bot1 = client(host, "BotWithUs_1");
        Connection bot2 = client(host, "BotWithUs_2");
        install(host);
        assertNotSame(script(bot1), script(bot2));

        storeRunner(bot1).start();
        while (script(bot1).starts() == 0) {
            TimeUnit.MILLISECONDS.sleep(LOOP_MS);
        }

        assertEquals(1, script(bot1).starts());
        assertEquals(0, script(bot2).starts(), "bot2's copy never started");
    }

    /**
     * Auto-start after a restart: the profile names the Store script and the restore
     * has not landed yet. Fails at 5e5a8e1 with "Script not found".
     */
    @Test
    @Timeout(START_TIMEOUT_SECONDS)
    void autoStartAfterRestart_waitsForTheRestoreThenStartsTheScript() {
        install(host());
        Host restarted = host(StoreInstallsStickTest::oneJar, true);
        AutoStartManager autoStart = autoStartFor(restarted);
        Connection conn = client(restarted, "BotWithUs_1");

        autoStart.onConnectionEstablished(conn, DISPLAY_NAME);
        assertTrue(output().contains("Waiting for the launcher"), output());
        restarted.runQueuedRestores();

        assertTrue(storeRunner(conn).isRunning());
        assertFalse(output().contains("Script not found"), output());
    }

    /** When the restore fails, auto-start says why at once rather than waiting forever. */
    @Test
    void autoStartAfterRestart_whenTheRestoreFailed_saysWhyRatherThanWaiting() {
        install(host());
        Host restarted = host(SdnDelivery::none, false);
        restarted.restorer().request();
        AutoStartManager autoStart = autoStartFor(restarted);
        Connection conn = client(restarted, "BotWithUs_1");

        autoStart.onConnectionEstablished(conn, DISPLAY_NAME);

        assertTrue(output().contains("Script not found: " + SCRIPT_NAME + " (Store scripts could not be delivered "
                + "again: " + SCRIPT_NAME + ": " + SdnReasonText.FILE_ROUTE_SILENT_TEXT + "). It will start if the "
                + "launcher delivers it later."), output());
        assertFalse(output().contains("Waiting for the launcher"), output());
    }

    /**
     * S1, end to end: after a restart the first restore fails for want of a game
     * client, then a client connects, which retries at once, and the script starts.
     * Fails if the connect waits out the backoff, or if auto-start gives up after
     * the first failure.
     */
    @Test
    @Timeout(START_TIMEOUT_SECONDS)
    void autoStartAfterRestart_aFailedRestoreThenAConnect_startsTheScript() {
        install(host());
        AtomicInteger launcherCalls = new AtomicInteger();
        Host restarted = host(() -> launcherCalls.getAndIncrement() == 0 ? SdnDelivery.none() : oneJar(), true);
        AutoStartManager autoStart = autoStartFor(restarted);
        restarted.restorer().request();
        restarted.runQueuedRestores();
        assertTrue(restarted.restorer().lastFailure().isPresent(), "the first restore failed");
        now.set(NOW.plus(StoreRestorer.RETRY_AFTER));

        Connection conn = client(restarted, "BotWithUs_1");
        autoStart.onConnectionEstablished(conn, DISPLAY_NAME);
        restarted.runQueuedRestores();

        assertTrue(storeRunner(conn).isRunning());
    }

    // ── One wait per connection ─────────────────────────────────────────────

    /** Installs the whole of {@code store} on one host, then restarts onto a second. */
    private Host restartedWith(FakeStore store) {
        store.installAll(host(store));
        return host(store);
    }

    /** Asks for whatever is pending, long enough after the last attempt that it is due. */
    private void restoreNow(Host host) {
        now.set(now.get().plus(StoreRestorer.MAX_RETRY_AFTER));
        host.restorer().request();
        host.runQueuedRestores();
    }

    private List<String> linesAbout(String name) {
        return output().lines().filter(line -> line.contains("Script not found: " + name)).toList();
    }

    private static boolean isRunning(Connection conn, String name) {
        ScriptRunner runner = conn.getRuntime().findRunner(name);
        return runner != null && runner.isRunning();
    }

    /**
     * A wait per call piled up. Fails before the fix with three looks, one per call.
     */
    @Test
    @Timeout(START_TIMEOUT_SECONDS)
    void establishedThreeTimes_waitsOnce_andLooksOnceOnDelivery() {
        install(host());
        Host restarted = host(StoreInstallsStickTest::oneJar, true);
        AutoStartManager autoStart = autoStartFor(restarted);
        Connection conn = client(restarted, "BotWithUs_1");
        for (int call = 0; call < 3; call++) {
            autoStart.onConnectionEstablished(conn, DISPLAY_NAME);
        }
        clearInvocations(restarted.ctx());

        restarted.runQueuedRestores();

        assertTrue(isRunning(conn, SCRIPT_NAME));
        verify(restarted.ctx(), times(1)).clientScripts();
        assertEquals(1, output().lines().filter(line -> line.contains("Waiting for the launcher")).count(), output());
    }

    /**
     * Three restores in a row each deliver one Store script, and none is the name the
     * profile misspells. Fails before the fix: the "later" line comes back each time.
     */
    @Test
    void aTypo_isReportedOnceWhileMoreMayCome_andOnceWhenNothingWill() {
        FakeStore store = new FakeStore();
        Host restarted = restartedWith(store);
        AutoStartManager autoStart = autoStartFor(restarted, TYPO);
        Connection conn = client(restarted, "BotWithUs_1");
        autoStart.onConnectionEstablished(conn, DISPLAY_NAME);

        store.refused.addAll(List.of(FISHER_ID, MINER_ID));
        restarted.runQueuedRestores();
        store.refused.remove(FISHER_ID);
        restoreNow(restarted);
        assertEquals(1, linesAbout(TYPO).size(), output());
        assertTrue(linesAbout(TYPO).getFirst().endsWith(LATER), output());
        store.refused.clear();
        restoreNow(restarted);
        autoStart.onConnectionEstablished(conn, DISPLAY_NAME);

        assertTrue(restarted.restorer().pending().isEmpty());
        assertEquals(2, linesAbout(TYPO).size(), output());
        assertFalse(linesAbout(TYPO).getLast().contains(LATER), output());
    }

    /**
     * The catalogue no longer lists the one installed script, so its id is set aside
     * and nothing will come. Fails before the fix: the user is told to wait and then
     * nothing more.
     */
    @Test
    void aSetAsideId_endsTheWait_andSaysTheScriptWasNotFound() {
        install(host());
        FakeStore store = new FakeStore();
        store.catalogue.removeIf(e -> e.id().equals(ENTRY_ID));
        Host restarted = host(store);
        AutoStartManager autoStart = autoStartFor(restarted);
        Connection conn = client(restarted, "BotWithUs_1");
        autoStart.onConnectionEstablished(conn, DISPLAY_NAME);

        restarted.runQueuedRestores();

        assertTrue(restarted.restorer().setAside().containsKey(ENTRY_ID));
        assertEquals(List.of("[AutoStart] Script not found: " + SCRIPT_NAME + "."), linesAbout(SCRIPT_NAME));
    }

    /**
     * The same pipe name, a new client. Fails before the fix: the restore still visits
     * the dead connection.
     */
    @Test
    @Timeout(START_TIMEOUT_SECONDS)
    void aReconnectUnderTheSameName_dropsTheDeadConnectionsWait_andTheNewOneGetsTheScript() {
        install(host());
        Host restarted = host(StoreInstallsStickTest::oneJar, true);
        AutoStartManager autoStart = autoStartFor(restarted);
        Connection dead = client(restarted, "BotWithUs_1");
        autoStart.onConnectionEstablished(dead, DISPLAY_NAME);
        restarted.ctx().handleConnectionError("BotWithUs_1");
        clearInvocations(dead);

        Connection fresh = client(restarted, "BotWithUs_1");
        autoStart.onConnectionEstablished(fresh, DISPLAY_NAME);
        restarted.runQueuedRestores();

        verify(dead, never()).isAlive();
        assertFalse(isRunning(dead, SCRIPT_NAME));
        assertTrue(isRunning(fresh, SCRIPT_NAME));
    }

    /**
     * A save keeps a name that still waits. The close ends the wait at once, with no
     * restore in between, and the profile keeps the name for the next connection.
     */
    @Test
    void aSave_keepsAWaitingName_andSoDoesTheClose() {
        install(host());
        Host restarted = host(StoreInstallsStickTest::oneJar, true);
        ScriptProfileStore profiles = profilesOf(SCRIPT_NAME);
        AutoStartManager autoStart = autoStartFor(restarted, profiles);
        Connection conn = client(restarted, "BotWithUs_1");
        when(conn.getAccountUuid()).thenReturn(ACCOUNT);
        autoStart.onConnectionEstablished(conn, DISPLAY_NAME);

        autoStart.saveState(conn);
        assertEquals(List.of(SCRIPT_NAME), profiles.getAccountScripts(ACCOUNT));

        restarted.ctx().handleConnectionError("BotWithUs_1");
        autoStart.saveState(conn);
        assertEquals(List.of(SCRIPT_NAME), profiles.getAccountScripts(ACCOUNT));
        restarted.runQueuedRestores();
        assertFalse(isRunning(conn, SCRIPT_NAME), "the wait ended with the connection");
    }

    /**
     * Starting the local script saves the profile. If that save dropped the Store
     * script, the second call would find nothing missing and end the wait. Regression
     * guard: before the fix the first call's own waiter still started it.
     */
    @Test
    @Timeout(START_TIMEOUT_SECONDS)
    void aSecondCall_afterALocalScriptStarted_stillWaitsForTheStoreScript() {
        install(host());
        Host restarted = host(StoreInstallsStickTest::oneJar, true);
        doReturn(List.of(new LocalCook())).when(restarted.ctx()).loadScripts();
        AutoStartManager autoStart = autoStartFor(restarted, LOCAL_NAME, SCRIPT_NAME);
        Connection conn = client(restarted, "BotWithUs_1");
        when(conn.getAccountUuid()).thenReturn(ACCOUNT);
        autoStart.onConnectionEstablished(conn, DISPLAY_NAME);
        assertTrue(isRunning(conn, LOCAL_NAME));

        autoStart.onConnectionEstablished(conn, DISPLAY_NAME);
        restarted.runQueuedRestores();

        assertTrue(isRunning(conn, SCRIPT_NAME));
    }

    /** Fails before the fix: the first call's waiter starts a script the user has since turned off. */
    @Test
    void autoStartTurnedOff_thenACall_endsTheWait() {
        install(host());
        Host restarted = host(StoreInstallsStickTest::oneJar, true);
        ScriptProfileStore profiles = profilesOf(SCRIPT_NAME);
        AutoStartManager autoStart = autoStartFor(restarted, profiles);
        Connection conn = client(restarted, "BotWithUs_1");
        autoStart.onConnectionEstablished(conn, DISPLAY_NAME);

        profiles.setAutoStart(ACCOUNT, false);
        autoStart.onConnectionEstablished(conn, DISPLAY_NAME);
        restarted.runQueuedRestores();

        assertFalse(storeRunner(conn).isRunning());
    }

    /** As above, for a profile emptied since. */
    @Test
    void scriptsRemovedFromTheProfile_thenACall_endsTheWait() {
        install(host());
        Host restarted = host(StoreInstallsStickTest::oneJar, true);
        ScriptProfileStore profiles = profilesOf(SCRIPT_NAME);
        AutoStartManager autoStart = autoStartFor(restarted, profiles);
        Connection conn = client(restarted, "BotWithUs_1");
        autoStart.onConnectionEstablished(conn, DISPLAY_NAME);

        profiles.setAccountScripts(ACCOUNT, List.of());
        autoStart.onConnectionEstablished(conn, DISPLAY_NAME);
        restarted.runQueuedRestores();

        assertFalse(storeRunner(conn).isRunning());
    }

    /** Regression guard: passes before the fix too. */
    @Test
    @Timeout(START_TIMEOUT_SECONDS)
    void twoClientsWaiting_eachStartsItsOwnCopy() {
        install(host());
        Host restarted = host(StoreInstallsStickTest::oneJar, true);
        AutoStartManager autoStart = autoStartFor(restarted);
        Connection bot1 = client(restarted, "BotWithUs_1");
        Connection bot2 = client(restarted, "BotWithUs_2");
        autoStart.onConnectionEstablished(bot1, DISPLAY_NAME);
        autoStart.onConnectionEstablished(bot2, DISPLAY_NAME);

        restarted.runQueuedRestores();

        assertTrue(isRunning(bot1, SCRIPT_NAME));
        assertTrue(isRunning(bot2, SCRIPT_NAME));
        assertNotSame(script(bot1), script(bot2));
    }

    /** Fails before the fix: the restore still visits the closed client. */
    @Test
    @Timeout(START_TIMEOUT_SECONDS)
    void twoClientsWaiting_closingOneLeavesTheOtherWaiting() {
        install(host());
        Host restarted = host(StoreInstallsStickTest::oneJar, true);
        AutoStartManager autoStart = autoStartFor(restarted);
        Connection closed = client(restarted, "BotWithUs_1");
        Connection open = client(restarted, "BotWithUs_2");
        autoStart.onConnectionEstablished(closed, DISPLAY_NAME);
        autoStart.onConnectionEstablished(open, DISPLAY_NAME);

        restarted.ctx().disconnect("BotWithUs_1", true);
        clearInvocations(closed);
        restarted.runQueuedRestores();

        verify(closed, never()).isAlive();
        assertFalse(isRunning(closed, SCRIPT_NAME));
        assertTrue(isRunning(open, SCRIPT_NAME));
    }

    /**
     * Two failed restores, then one that delivers only another script, then the
     * script. Regression guard for the start, which worked before the fix too.
     */
    @Test
    @Timeout(START_TIMEOUT_SECONDS)
    void aLateArrival_afterFailuresAndAnUnrelatedDelivery_stillStarts() {
        FakeStore store = new FakeStore();
        Host restarted = restartedWith(store);
        AutoStartManager autoStart = autoStartFor(restarted);
        Connection conn = client(restarted, "BotWithUs_1");
        store.refused.addAll(List.of(ENTRY_ID, FISHER_ID, MINER_ID));
        autoStart.onConnectionEstablished(conn, DISPLAY_NAME);
        restarted.runQueuedRestores();
        restoreNow(restarted);
        store.refused.remove(FISHER_ID);
        restoreNow(restarted);
        assertNotNull(conn.getRuntime().findRunner(FISHER_NAME), "the unrelated script arrived");
        assertFalse(isRunning(conn, SCRIPT_NAME));

        store.refused.remove(ENTRY_ID);
        restoreNow(restarted);

        assertTrue(isRunning(conn, SCRIPT_NAME));
        assertFalse(isRunning(conn, FISHER_NAME), "nobody asked for it");
    }

    // ── A script the user started by hand ───────────────────────────────────

    /**
     * Everything is refused, then the user installs the woodcutter from the Store and
     * starts it. The miner has still not arrived, so auto-start has not looked again.
     */
    private Connection withTheWoodcutterStartedByHand(Host restarted, FakeStore store, AutoStartManager autoStart) {
        Connection conn = client(restarted, "BotWithUs_1");
        when(conn.getAccountUuid()).thenReturn(ACCOUNT);
        store.refused.addAll(List.of(ENTRY_ID, FISHER_ID, MINER_ID));
        autoStart.onConnectionEstablished(conn, DISPLAY_NAME);
        restarted.runQueuedRestores();
        store.asked = ENTRY_ID;
        install(restarted);
        storeRunner(conn).start();
        return conn;
    }

    /**
     * The stopped script leaves the profile; the one that has not arrived stays. Fails
     * while a name waits until auto-start itself finds it: the profile keeps both.
     */
    @Test
    void aScriptStartedAndStoppedByHand_leavesTheProfile_andOneNotArrivedStays() {
        FakeStore store = new FakeStore();
        Host restarted = restartedWith(store);
        ScriptProfileStore profiles = profilesOf(SCRIPT_NAME, MINER_NAME);
        AutoStartManager autoStart = autoStartFor(restarted, profiles);
        Connection conn = withTheWoodcutterStartedByHand(restarted, store, autoStart);

        assertTrue(conn.getRuntime().stopScript(SCRIPT_NAME));

        assertEquals(List.of(MINER_NAME), profiles.getAccountScripts(ACCOUNT));
    }

    /** As above through stop-all, which forgets its runners before it saves. */
    @Test
    void aScriptStartedByHand_thenStopAll_leavesTheProfile() {
        FakeStore store = new FakeStore();
        Host restarted = restartedWith(store);
        ScriptProfileStore profiles = profilesOf(SCRIPT_NAME, MINER_NAME);
        AutoStartManager autoStart = autoStartFor(restarted, profiles);
        Connection conn = withTheWoodcutterStartedByHand(restarted, store, autoStart);

        conn.getRuntime().stopAll();

        assertEquals(List.of(MINER_NAME), profiles.getAccountScripts(ACCOUNT));
    }

    /** A later restore of something else must not restart what the user stopped. The old code did too. */
    @Test
    void aScriptStoppedByHand_isNotRestartedByALaterRestore() {
        FakeStore store = new FakeStore();
        Host restarted = restartedWith(store);
        AutoStartManager autoStart = autoStartFor(restarted, SCRIPT_NAME, MINER_NAME);
        Connection conn = withTheWoodcutterStartedByHand(restarted, store, autoStart);
        assertTrue(conn.getRuntime().stopScript(SCRIPT_NAME));

        store.refused.remove(MINER_ID);
        restoreNow(restarted);

        assertTrue(isRunning(conn, MINER_NAME), "the restore did look again");
        assertFalse(isRunning(conn, SCRIPT_NAME));
    }

    // ── A delivery while auto-start is looking ──────────────────────────────

    /** Runs {@code during} once, after auto-start read which scripts exist and before it uses the answer. */
    private static void duringTheNextLook(Host host, Runnable during) {
        AtomicInteger looks = new AtomicInteger();
        doAnswer(ignored -> {
            if (looks.getAndIncrement() == 0) {
                during.run();
            }
            return List.of();
        }).when(host.ctx()).loadBlueprints();
    }

    /**
     * The restore delivers and settles after the Store script was looked for and before
     * the look ends: the profile lists it before a local script, whose start saves the
     * profile, and the restore runs inside that save. Fails before the fix: nothing is
     * pending any more, so the script is reported missing and never starts.
     */
    @Test
    @Timeout(START_TIMEOUT_SECONDS)
    void aRestoreThatLandsDuringTheLook_isNotMissed_andStartsTheScriptOnce() throws InterruptedException {
        install(host());
        Host restarted = host(StoreInstallsStickTest::oneJar, true);
        doReturn(List.of(new LocalCook())).when(restarted.ctx()).loadScripts();
        AutoStartManager autoStart = autoStartFor(restarted, SCRIPT_NAME, LOCAL_NAME);
        Connection conn = client(restarted, "BotWithUs_1");
        when(conn.getAccountUuid()).thenAnswer(ignored -> {
            restarted.runQueuedRestores();
            return ACCOUNT;
        });

        autoStart.onConnectionEstablished(conn, DISPLAY_NAME);

        assertTrue(isRunning(conn, SCRIPT_NAME), output());
        assertTrue(isRunning(conn, LOCAL_NAME));
        assertEquals(List.of(), linesAbout(SCRIPT_NAME));
        while (script(conn).starts() == 0) {
            TimeUnit.MILLISECONDS.sleep(LOOP_MS);
        }
        assertEquals(1, script(conn).starts());
    }

    /**
     * The script reaches the shelf during the look with no restore to settle, as when
     * the user installs it again. Fails before the fix, as above.
     */
    @Test
    @Timeout(START_TIMEOUT_SECONDS)
    void aDeliveryWithoutARestoreDuringTheLook_isNotMissed() {
        install(host());
        FakeStore store = new FakeStore();
        store.refused.add(ENTRY_ID);
        Host restarted = host(store);
        AutoStartManager autoStart = autoStartFor(restarted);
        Connection conn = client(restarted, "BotWithUs_1");
        restarted.runQueuedRestores();
        duringTheNextLook(restarted, () -> restarted.installer().install(List.of(entry())));

        autoStart.onConnectionEstablished(conn, DISPLAY_NAME);

        assertTrue(isRunning(conn, SCRIPT_NAME));
        assertEquals(List.of(), linesAbout(SCRIPT_NAME));
    }

    /**
     * The user installs the last pending script from the Store after a failed restore:
     * no restore will settle for it, so the timer's next request ends the wait. Fails
     * before the fix: the script is registered but the wait goes on for good.
     */
    @Test
    @Timeout(START_TIMEOUT_SECONDS)
    void aDeliveryWithoutARestoreDuringTheWait_startsTheScriptOnTheNextRequest() {
        install(host());
        FakeStore store = new FakeStore();
        store.refused.add(ENTRY_ID);
        Host restarted = host(store);
        AutoStartManager autoStart = autoStartFor(restarted);
        Connection conn = client(restarted, "BotWithUs_1");
        autoStart.onConnectionEstablished(conn, DISPLAY_NAME);
        restarted.runQueuedRestores();
        assertEquals(1, linesAbout(SCRIPT_NAME).size(), output());

        install(restarted);
        restoreNow(restarted);

        assertTrue(isRunning(conn, SCRIPT_NAME));
        assertEquals(1, linesAbout(SCRIPT_NAME).size(), output());
    }

    // ── Taken off the list while awaited ────────────────────────────────────

    /** Waits for the woodcutter, runs {@code edit}, then lets the restore deliver it. */
    private Connection deliveredAfter(BiConsumer<AutoStartCommand, Host> edit) {
        install(host());
        Host restarted = host(StoreInstallsStickTest::oneJar, true);
        ScriptProfileStore profiles = profilesOf(SCRIPT_NAME);
        AutoStartManager autoStart = autoStartFor(restarted, profiles);
        Connection conn = closableClient(restarted, "BotWithUs_1");
        autoStart.onConnectionEstablished(conn, DISPLAY_NAME);

        edit.accept(new AutoStartCommand(profiles, autoStart, settings.getLast()), restarted);
        restarted.runQueuedRestores();

        storeRunner(conn);
        assertFalse(output().contains("Script not found"), output());
        return conn;
    }

    private static void run(AutoStartCommand command, Host host, String line) {
        command.execute(CommandParser.parse(line), host.ctx());
    }

    /** Fails before the fix: the wait still wants it. */
    @Test
    void anAwaitedScriptRemovedFromTheList_doesNotStart() {
        Connection conn = deliveredAfter((command, host) ->
                run(command, host, "autostart remove \"" + SCRIPT_NAME + "\""));

        assertFalse(isRunning(conn, SCRIPT_NAME));
    }

    /** As above. */
    @Test
    void anAwaitedScriptOfAClearedProfile_doesNotStart() {
        Connection conn = deliveredAfter((command, host) -> run(command, host, "autostart clear"));

        assertFalse(isRunning(conn, SCRIPT_NAME));
    }

    /** As above. */
    @Test
    void anAwaitedScript_withAutoStartTurnedOff_doesNotStart() {
        Connection conn = deliveredAfter((command, host) -> run(command, host, "autostart disable"));

        assertFalse(isRunning(conn, SCRIPT_NAME));
    }

    /** Guard: turning it off and on again before the script arrives loses nothing. */
    @Test
    void anAwaitedScript_withAutoStartTurnedOffAndOnAgain_starts() {
        Connection conn = deliveredAfter((command, host) -> {
            run(command, host, "autostart disable");
            run(command, host, "autostart enable");
        });

        assertTrue(isRunning(conn, SCRIPT_NAME));
    }

    /**
     * Guard: another client of the account saves a list without the name, which nobody
     * took off. Fails if the wait is matched against the saved list.
     */
    @Test
    void anAwaitedScript_thatAnotherClientsSaveLeftOut_stillStarts() {
        Connection conn = deliveredAfter((command, host) -> {
            Connection other = closableClient(host, "BotWithUs_2");
            host.ctx().getAutoStartManager().saveState(other);
        });

        assertTrue(isRunning(conn, SCRIPT_NAME));
    }

    // ── A real close while a script is awaited ──────────────────────────────

    /** As {@link #client}, but a real {@link Connection}, whose close stops the real runtime. */
    private Connection closableClient(Host host, String name) {
        ScriptRuntime runtime = TestContexts.runtime(name);
        runtimes.add(runtime);
        Connection conn = new FakeAgent().connection(name, runtime);
        conn.setAccountInfo(Map.of("account_uuid", ACCOUNT, "display_name", DISPLAY_NAME));
        assertTrue(host.ctx().registerConnection(conn));
        return conn;
    }

    /** Fails before the fix: the close empties the profile, so the new connection wants nothing. */
    @Test
    @Timeout(START_TIMEOUT_SECONDS)
    void aConnectionLostWhileWaiting_theNextOneStartsWhatRanAndWhatWasAwaited() {
        install(host());
        Host restarted = host(StoreInstallsStickTest::oneJar, true);
        doAnswer(ignored -> List.of(new LocalCook())).when(restarted.ctx()).loadScripts();
        ScriptProfileStore profiles = profilesOf(LOCAL_NAME, SCRIPT_NAME);
        AutoStartManager autoStart = autoStartFor(restarted, profiles);
        Connection lost = closableClient(restarted, "BotWithUs_1");
        autoStart.onConnectionEstablished(lost, DISPLAY_NAME);
        assertTrue(isRunning(lost, LOCAL_NAME));

        restarted.ctx().handleConnectionError("BotWithUs_1");
        assertEquals(List.of(LOCAL_NAME, SCRIPT_NAME), profiles.getAccountScripts(ACCOUNT));
        Connection fresh = closableClient(restarted, "BotWithUs_1");
        autoStart.onConnectionEstablished(fresh, DISPLAY_NAME);
        assertTrue(isRunning(fresh, LOCAL_NAME));
        restarted.runQueuedRestores();

        assertTrue(isRunning(fresh, SCRIPT_NAME));
        assertFalse(isRunning(lost, SCRIPT_NAME));
    }

    /** Fails before the fix: the name is saved, then erased by the close. */
    @Test
    void aShutdownWhileOnlyWaiting_keepsTheAwaitedName() {
        install(host());
        Host restarted = host(StoreInstallsStickTest::oneJar, true);
        ScriptProfileStore profiles = profilesOf(SCRIPT_NAME);
        AutoStartManager autoStart = autoStartFor(restarted, profiles);
        autoStart.onConnectionEstablished(closableClient(restarted, "BotWithUs_1"), DISPLAY_NAME);

        autoStart.saveAllState();
        restarted.ctx().disconnectAll();

        assertEquals(List.of(), restarted.ctx().getConnections());
        assertEquals(List.of(SCRIPT_NAME), profiles.getAccountScripts(ACCOUNT));
    }

    private AutoStartManager autoStartFor(Host host) {
        return autoStartFor(host, SCRIPT_NAME);
    }

    private AutoStartManager autoStartFor(Host host, String... scriptNames) {
        return autoStartFor(host, profilesOf(scriptNames));
    }

    private AutoStartManager autoStartFor(Host host, ScriptProfileStore profiles) {
        AutoStartManager manager = new AutoStartManager(host.ctx(), profiles, settings.getLast(), prefix -> List.of());
        host.ctx().setAutoStartManager(manager);
        return manager;
    }

    private ScriptProfileStore profilesOf(String... scriptNames) {
        ScriptProfileStore profiles = new ScriptProfileStore(tmp.resolve("profiles" + hosts));
        profiles.setAutoStart(ACCOUNT, true);
        profiles.setAccountScripts(ACCOUNT, List.of(scriptNames));
        return profiles;
    }
}
