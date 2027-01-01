package com.botwithus.bot.cli;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.ScriptContext;
import com.botwithus.bot.api.ScriptManifest;
import com.botwithus.bot.api.event.ReconnectStateChangedEvent;
import com.botwithus.bot.api.runtime.ReconnectState;
import com.botwithus.bot.cli.log.LogBuffer;
import com.botwithus.bot.cli.log.LogCapture;
import com.botwithus.bot.cli.scripts.AfterReload;
import com.botwithus.bot.cli.settings.HostSettings;
import com.botwithus.bot.core.config.ScriptProfileStore;
import com.botwithus.bot.core.impl.ScriptManagerImpl;
import com.botwithus.bot.core.pipe.PipeException;
import com.botwithus.bot.core.rpc.PipeResolution;
import com.botwithus.bot.core.rpc.RpcClient;
import com.botwithus.bot.core.runtime.PipeLink;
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
import com.botwithus.bot.core.sdn.StoreRestorer;
import com.botwithus.bot.core.sdn.StoreShelf;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Auto-start waits for a Store script, the client's pipe drops, the launcher delivers the
 * script while it is down, and the pipe comes back on the same {@link Connection}.
 *
 * <p>The host, installer, restorer, auto-start, script runtimes and reconnect controller
 * are real, and the controller is armed by the host's own wiring. Stood in for: the
 * launcher, the pipe with its RPC transport, and the {@code scripts/} folder. Restores
 * and the host's background work run when the test says so, so nothing depends on timing.
 */
@Timeout(LateStoreScriptAutoStartTest.LIMIT_SECONDS)
class LateStoreScriptAutoStartTest {

    static final long LIMIT_SECONDS = 60;
    private static final Instant NOW = Instant.parse("2026-10-23T12:00:00Z");
    private static final String WOODCUTTER = "Store Woodcutter";
    private static final String FISHER = "Store Fisher";
    private static final String WOODCUTTER_ID = "42";
    private static final String FISHER_ID = "43";
    private static final String BOT_1 = "BotWithUs_1";
    private static final String BOT_2 = "BotWithUs_2";
    private static final String ACCOUNT_1 = "0123456789abcdef0123456789abcdef";
    private static final String ACCOUNT_2 = "fedcba9876543210fedcba9876543210";
    private static final String NAME = "Tester";
    private static final String GROUP = "Everyone";
    private static final String OTHER_GROUP = "Others";
    private static final String TYPO = "Store Woodcuter";
    private static final String STARTED = "[AutoStart] Started 1 script(s) for " + NAME + ".";
    private static final String NOT_FOUND = "Script not found";
    private static final int BUILD = 3;
    private static final int LOOP_MS = 20;
    private static final double MID_JITTER = 0.5;

    @TempDir
    Path tmp;

    private final ByteArrayOutputStream output = new ByteArrayOutputStream();
    private final BlockingQueue<Runnable> background = new LinkedBlockingQueue<>();
    private final BlockingQueue<Runnable> restores = new LinkedBlockingQueue<>();
    private final List<Client> clients = new ArrayList<>();
    private final Set<String> refused = ConcurrentHashMap.newKeySet();
    /** One permit per run of a woodcutter that got as far as its onStart, on any client. */
    private final Semaphore woodcutterStarts = new Semaphore(0);
    private final AtomicInteger made = new AtomicInteger();
    /** Runs once, inside the next constructor of a woodcutter. */
    private final AtomicReference<Runnable> whileMaking = new AtomicReference<>(() -> { });
    /** Runs once, after a delivery was handed to the live clients and before the restore settles. */
    private final AtomicReference<Runnable> beforeSettling = new AtomicReference<>(() -> { });
    private final AtomicReference<Instant> now = new AtomicReference<>(NOW);
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
    private volatile String asked = WOODCUTTER_ID;
    private CliContext ctx;
    private HostSettings settings;
    private StoreRestorer restorer;
    private ScriptProfileStore profiles;
    private AutoStartManager autoStart;

    @ScriptManifest(name = WOODCUTTER)
    public static final class Woodcutter implements BotScript {
        private final Semaphore starts;

        Woodcutter(Semaphore starts) {
            this.starts = starts;
        }

        @Override public void onStart(ScriptContext context) {
            starts.release();
        }

        @Override public int onLoop() {
            return LOOP_MS;
        }

        @Override public void onStop() { }
    }

    /** Fails in its loop when told to, as a script does whose client's pipe broke. */
    @ScriptManifest(name = FISHER)
    public static final class Fisher implements BotScript {
        private final AtomicBoolean isPipeNeeded = new AtomicBoolean();
        private final CountDownLatch hasEnded = new CountDownLatch(1);

        @Override public void onStart(ScriptContext context) { }

        @Override public int onLoop() {
            if (isPipeNeeded.get()) {
                throw new PipeException("the pipe broke");
            }
            return LOOP_MS;
        }

        @Override public void onStop() {
            hasEnded.countDown();
        }
    }

    /** One client of the host, whose pipe the test drops and brings back. */
    private final class Client {
        private final Connection conn;
        private final AtomicBoolean isOpen = new AtomicBoolean(true);
        private final Semaphore pipeIsBack = new Semaphore(0);
        private final BlockingQueue<ReconnectState> states = new LinkedBlockingQueue<>();
        private final Consumer<Throwable> onDisconnect;

        Client(String pipe, String account) {
            Map<String, Object> info = FakeAgent.accountInfo(NAME, NAME, account,
                    GameState.IN_GAME.wireCode(), true);
            conn = new FakeAgent().reply(FakeAgent.GET_ACCOUNT_INFO, info)
                    .connection(pipe, TestContexts.runtime(pipe));
            RpcClient rpc = conn.getRpc();
            when(conn.getPipe().isOpen()).thenAnswer(ignored -> isOpen.get());
            doAnswer(ignored -> {
                isOpen.set(true);
                return null;
            }).when(rpc).reconnect(anyString());
            conn.getEventBus().subscribe(ReconnectStateChangedEvent.class, event -> states.add(event.state()));
            ctx.armReconnect(conn, attempt -> {
                pipeIsBack.acquireUninterruptibly();
                return new PipeResolution.Found(pipe);
            });
            onDisconnect = disconnectHandlerOf(rpc);
            TestContexts.register(ctx, conn);
            ctx.getStatusTracker().refresh(conn);
            TestContexts.flush(ctx);
            clients.add(this);
        }

        ScriptRuntime runtime() {
            return conn.getRuntime();
        }

        /** Auto-start's turn, once the client is identified. */
        Client identified() {
            autoStart.onConnectionEstablished(conn, NAME);
            return this;
        }

        void drop() {
            isOpen.set(false);
            onDisconnect.accept(new PipeException("the pipe broke"));
        }

        /** Returns once the pipe is back; what the host does in the background then is left to the test. */
        void recover() throws InterruptedException {
            pipeIsBack.release();
            conn.getReconnectController().retryNow();
            boolean isBack = false;
            while (!isBack) {
                isBack = switch (states.take()) {
                    case ReconnectState.Connected _ -> true;
                    case ReconnectState.Disconnected _, ReconnectState.Reconnecting _,
                         ReconnectState.GivingUp _ -> false;
                };
            }
        }

        /** As {@link #recover}, for a callback that may not throw. */
        void recoverUnchecked() {
            try {
                recover();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }

        ScriptRunner runner(String name) {
            ScriptRunner runner = runtime().findRunner(name);
            assertNotNull(runner, name + " is not on " + conn.getName());
            return runner;
        }

        boolean isRunning(String name) {
            ScriptRunner runner = runtime().findRunner(name);
            return runner != null && runner.isRunning();
        }

        List<String> scripts() {
            return runtime().getRunners().stream().map(ScriptRunner::getScriptName).toList();
        }
    }

    @SuppressWarnings("unchecked")
    private static Consumer<Throwable> disconnectHandlerOf(RpcClient rpc) {
        ArgumentCaptor<Consumer<Throwable>> handler = ArgumentCaptor.captor();
        verify(rpc).setDisconnectHandler(handler.capture());
        return handler.getValue();
    }

    @BeforeEach
    void startHost() {
        PrintStream ps = new PrintStream(output, true, StandardCharsets.UTF_8);
        LogBuffer logBuffer = new LogBuffer();
        ctx = spy(new CliContext(logBuffer, new LogCapture(logBuffer, ps, ps), tmp.resolve("groups.json"),
                background::add));
        settings = HostSettings.open(tmp.resolve("settings"));
        ctx.setSettings(settings);
        doReturn(List.of()).when(ctx).loadScripts();
        doReturn(List.of()).when(ctx).loadBlueprints();
        profiles = spy(new ScriptProfileStore(tmp.resolve("profiles")));
        listed(ACCOUNT_1, WOODCUTTER);
        listed(ACCOUNT_2, WOODCUTTER);
        autoStart = new AutoStartManager(ctx, profiles, settings, prefix -> List.of());
        ctx.setAutoStartManager(autoStart);
        InstalledScriptsLedger ledger = new InstalledScriptsLedger(tmp.resolve("home"), InstantSource.fixed(NOW));
        // An earlier run of the host installed both, so this one has both to restore.
        SdnInstaller earlier = installer(ledger, new StoreShelf());
        catalogue().forEach(entry -> ask(earlier, entry));
        restorer = restorer(ledger, installer(ledger, ctx.storeShelf()));
        ctx.setStoreRestorer(restorer);
        made.set(0);
        logged.start();
        autoStartLog().addAppender(logged);
    }

    @AfterEach
    void stopHost() {
        autoStartLog().detachAppender(logged);
        for (Client client : clients) {
            client.conn.getReconnectController().close();
            client.pipeIsBack.release();
            client.runtime().stopAll();
        }
        settings.close();
    }

    private static Logger autoStartLog() {
        // rule-exception: {rule:no-casts} - SLF4J hands out its interface; appenders are Logback's.
        return (Logger) LoggerFactory.getLogger(AutoStartManager.class);
    }

    private void listed(String account, String... names) {
        profiles.setAutoStart(account, true);
        profiles.setAccountScripts(account, List.of(names));
    }

    private static List<SdnCatalogueEntry> catalogue() {
        return List.of(entry(WOODCUTTER_ID, WOODCUTTER, Woodcutter.class), entry(FISHER_ID, FISHER, Fisher.class));
    }

    private static SdnCatalogueEntry entry(String id, String name, Class<? extends BotScript> script) {
        return new SdnCatalogueEntry(id, name, "author", "me", "1.0", "2", "", "",
                script.getName(), false, true, true, false, null, null, BUILD);
    }

    private BotScript makeWoodcutter() {
        made.incrementAndGet();
        whileMaking.getAndSet(() -> { }).run();
        return new Woodcutter(woodcutterStarts);
    }

    private SdnDelivery deliverAsked() {
        Supplier<BotScript> maker = asked.equals(WOODCUTTER_ID) ? this::makeWoodcutter : Fisher::new;
        return new SdnDelivery(1, List.of(new SdnDelivery.Jar(0, List.of(maker.get()), List.of(maker))));
    }

    private SdnInstaller installer(InstalledScriptsLedger ledger, StoreShelf shelf) {
        return new SdnInstaller(tmp.resolve("rendezvous"), () -> true, this::deliverAsked, SdnPipeRoute.none(),
                ledger, shelf);
    }

    private SdnInstallResult ask(SdnInstaller installer, SdnCatalogueEntry entry) {
        asked = entry.id();
        return refused.contains(asked) ? new SdnInstallResult.Failed("the server failed")
                : installer.install(List.of(entry));
    }

    private StoreRestorer restorer(InstalledScriptsLedger ledger, SdnInstaller installer) {
        SdnCatalogueRefresher shown = new SdnCatalogueRefresher(
                () -> new SdnCatalogueResult.Delivered(catalogue(), false), Runnable::run,
                InstantSource.fixed(NOW), () -> MID_JITTER);
        shown.requestNow();
        return new StoreRestorer(new StoreRestorer.Deps(ledger, installer.shelf(), shown::shown,
                installer::isDeliveryEnabled, entries -> ask(installer, entries.getFirst()), delivered -> {
                    ctx.registerStoreScriptsOnLiveClients(delivered);
                    beforeSettling.getAndSet(() -> { }).run();
                }, restores::add, now::get));
    }

    /** Asks for whatever is pending, long enough after the last attempt that it is due, and settles. */
    private void restore() {
        now.set(now.get().plus(StoreRestorer.MAX_RETRY_AFTER));
        restorer.request();
        runAll(restores);
    }

    /** Runs what the host has put in the background so far, and what that adds. */
    private void runBackground() {
        runAll(background);
    }

    private static void runAll(BlockingQueue<Runnable> tasks) {
        for (Runnable task = tasks.poll(); task != null; task = tasks.poll()) {
            task.run();
        }
    }

    private String output() {
        return output.toString(StandardCharsets.UTF_8);
    }

    private long linesWith(String text) {
        return output().lines().filter(line -> line.contains(text)).count();
    }

    /** A client auto-start wants the woodcutter on, whose pipe then drops. */
    private Client waitingThenDropped() {
        Client client = new Client(BOT_1, ACCOUNT_1).identified();
        assertEquals(List.of(), client.scripts());
        client.drop();
        return client;
    }

    /** As {@link #waitingThenDropped}, with everything restored while the pipe was down, and the pipe back. */
    private Client deliveredWhileDown() throws InterruptedException {
        Client client = waitingThenDropped();
        restore();
        assertTrue(restorer.pending().isEmpty());
        client.recover();
        return client;
    }

    /** The woodcutter started once on {@code client} and never again: stops everything to be sure. */
    private void assertStartedOnce(Client client) throws InterruptedException {
        assertTrue(client.isRunning(WOODCUTTER), "it runs");
        woodcutterStarts.acquire();
        assertEquals(1, linesWith(STARTED), output());
        client.runtime().stopAll();
        assertEquals(0, woodcutterStarts.availablePermits(), "no second start");
    }

    private void assertLoadedButNeverStarted(Client client) {
        assertFalse(client.runner(WOODCUTTER).isRunning(), "it does not run");
        assertNeverStarted(client);
    }

    private void assertNeverStarted(Client client) {
        client.runtime().stopAll();
        assertEquals(0, woodcutterStarts.availablePermits(), "it never ran");
        assertEquals(0, linesWith(STARTED), output());
    }

    // ── It starts, once ─────────────────────────────────────────────────────

    /** Nothing is left to restore, so no later restore would look for it. */
    @Test
    void theLastRestoreSettledWhileThePipeWasDown_itStartsOnceThePipeIsBack() throws Exception {
        Client client = deliveredWhileDown();

        runBackground();

        assertStartedOnce(client);
        assertEquals(0, linesWith(NOT_FOUND), output());
    }

    @Test
    void anotherScriptIsStillPending_itStartsOnceThePipeIsBack_andNotAgainWhenTheOtherArrives() throws Exception {
        Client client = waitingThenDropped();
        refused.add(FISHER_ID);
        restore();
        assertEquals(Set.of(FISHER_ID), restorer.pending());
        client.recover();
        runBackground();
        assertTrue(client.isRunning(WOODCUTTER));

        refused.clear();
        restore();

        assertStartedOnce(client);
        assertFalse(client.isRunning(FISHER), "nobody asked for it");
    }

    /** The client was handed the script, so the recovery has none to hand over, but nobody looked. */
    @Test
    void thePipeDroppedBetweenTheHandOverAndTheLook_itStartsOnceThePipeIsBack() throws Exception {
        Client client = new Client(BOT_1, ACCOUNT_1).identified();
        beforeSettling.set(client::drop);
        restore();
        assertFalse(client.runner(WOODCUTTER).isRunning());
        client.recover();
        int madeBefore = made.get();

        runBackground();

        assertStartedOnce(client);
        assertEquals(madeBefore, made.get(), "the loaded copy was used");
    }

    @Test
    void aSecondDropAndRecovery_doesNotStartItAgain() throws Exception {
        Client client = deliveredWhileDown();
        client.drop();
        client.recover();
        runBackground();
        client.drop();
        client.recover();
        runBackground();

        assertStartedOnce(client);
    }

    /** Whatever tells auto-start of the client has begun its own look; the recovery's comes in the middle. */
    @Test
    void aClientProbedAtTheSameMoment_startsItOnce() throws Exception {
        Client client = deliveredWhileDown();
        whileMaking.set(this::runBackground);

        client.identified();

        assertStartedOnce(client);
    }

    /** As above, with a restore settling. */
    @Test
    void aRestoreSettlingAtTheSameMoment_startsItOnce() throws Exception {
        Client client = waitingThenDropped();
        refused.add(FISHER_ID);
        restore();
        client.recover();
        refused.clear();
        whileMaking.set(this::runBackground);

        restore();

        assertStartedOnce(client);
    }

    /** The recovery finds the pipe down again, or loses it while the script is being made. */
    @Test
    void thePipeDropsAgainWhileTheScriptIsMade_itStartsAfterTheNextRecovery() throws Exception {
        Client client = deliveredWhileDown();
        whileMaking.set(client::drop);
        runBackground();
        ScriptRunner loaded = client.runner(WOODCUTTER);
        assertFalse(loaded.isRunning());
        assertFalse(loaded.isCutOff(), "no start was tried, so none was refused");

        client.recover();
        runBackground();

        assertStartedOnce(client);
    }

    /** A reload unloads every script to load it again; that is nobody asking for them to stop. */
    @Test
    void aReloadWhileItWaited_doesNotKeepItFromStarting() throws Exception {
        Client client = new Client(BOT_1, ACCOUNT_1).identified();
        ctx.reloadScripts(List.of(client.conn), AfterReload.RESTART_RUNNING);
        client.drop();
        restore();
        client.recover();

        runBackground();

        assertStartedOnce(client);
    }

    /** Starting a script is quick, but making one is not, and the look must not run ahead of that. */
    @Test
    void theRecoveryThreadStartsNothing() throws Exception {
        Client client = deliveredWhileDown();

        assertEquals(List.of(), client.scripts());
        assertEquals(0, woodcutterStarts.availablePermits());
        runBackground();
        assertStartedOnce(client);
    }

    @Test
    void aFailureOnOneClient_isLogged_andTheNextClientStillGetsItsScript() throws Exception {
        Client failing = new Client(BOT_1, ACCOUNT_1).identified();
        Client other = new Client(BOT_2, ACCOUNT_2).identified();
        failing.drop();
        other.drop();
        restore();
        doThrow(new IllegalStateException("the profile could not be read")).when(profiles).isAutoStart(ACCOUNT_1);
        failing.recover();
        other.recover();

        runBackground();

        assertFalse(failing.isRunning(WOODCUTTER));
        assertEquals(1, logged.list.stream().filter(e -> e.getLevel() == Level.WARN)
                .filter(e -> e.getFormattedMessage().contains(BOT_1)).count());
        assertStartedOnce(other);
    }

    /** Two late scripts on one client: the account cannot be read for the first. */
    @Test
    void aFailureOnOneScript_doesNotCostTheNextItsStart() throws Exception {
        listed(ACCOUNT_1, FISHER, WOODCUTTER);
        Client client = deliveredWhileDown();
        doThrow(new IllegalStateException("the profile could not be read")).doReturn(true)
                .when(profiles).isAutoStart(ACCOUNT_1);

        runBackground();

        assertFalse(client.isRunning(FISHER));
        assertStartedOnce(client);
    }

    // ── What the user decided ───────────────────────────────────────────────

    @Test
    void takenOffTheListWhileThePipeWasDown_itIsLoadedOnly() throws Exception {
        Client client = waitingThenDropped();
        restore();
        autoStart.stopWaiting(ACCOUNT_1, WOODCUTTER);
        client.recover();

        runBackground();

        assertLoadedButNeverStarted(client);
    }

    /** The look has found the loaded script and is asking whether it may start it. */
    @Test
    void takenOffTheListDuringTheLook_itIsLoadedOnly() throws Exception {
        Client client = deliveredWhileDown();
        doAnswer(call -> {
            autoStart.stopWaiting(ACCOUNT_1, WOODCUTTER);
            return true;
        }).when(profiles).isAutoStart(ACCOUNT_1);

        runBackground();

        assertLoadedButNeverStarted(client);
    }

    @Test
    void autoStartTurnedOffMeanwhile_itIsLoadedOnly_andStaysOnTheList() throws Exception {
        Client client = waitingThenDropped();
        restore();
        profiles.setAutoStart(ACCOUNT_1, false);
        client.recover();

        runBackground();

        assertLoadedButNeverStarted(client);
        assertEquals(List.of(WOODCUTTER), profiles.getAccountScripts(ACCOUNT_1));
    }

    @Test
    void startedAndStoppedByHandBeforeTheLook_itIsNotStartedAgain() throws Exception {
        Client client = deliveredWhileDown();
        ctx.registerStoreScriptsOnLiveClients(ctx.storeShelf().freshCopies());
        client.runner(WOODCUTTER).start();
        woodcutterStarts.acquire();
        client.runtime().stopScript(WOODCUTTER);

        runBackground();

        assertLoadedButNeverStarted(client);
        assertEquals(List.of(), profiles.getAccountScripts(ACCOUNT_1));
    }

    /** The probe's look began while the script was wanted; by the time it finds it, the user has had enough. */
    @Test
    void stoppedByHandWhileAnotherLookIsUnderWay_itIsNotStartedAgain() throws Exception {
        Client client = deliveredWhileDown();
        whileMaking.set(() -> {
            runBackground();
            woodcutterStarts.acquireUninterruptibly();
            assertTrue(client.runtime().stopScript(WOODCUTTER));
        });

        client.identified();

        assertFalse(client.isRunning(WOODCUTTER));
        client.runtime().stopAll();
        assertEquals(0, woodcutterStarts.availablePermits(), "no second start");
    }

    /** A start refused because the pipe is down leaves the script wanted, until the user stops it. */
    @Test
    void stoppedByHandAfterARefusedStart_itIsNotStarted() throws Exception {
        Client client = new Client(BOT_1, ACCOUNT_1).identified();
        beforeSettling.set(client::drop);
        restore();
        client.runner(WOODCUTTER).start();
        assertTrue(client.runner(WOODCUTTER).isCutOff());
        client.runtime().stopScript(WOODCUTTER);
        client.recover();

        runBackground();

        assertLoadedButNeverStarted(client);
        assertEquals(List.of(), profiles.getAccountScripts(ACCOUNT_1));
    }

    // ── A stop-all holds ────────────────────────────────────────────────────

    @Test
    void aStopAllWhileItStillWaited_holdsAfterTheRecovery() throws Exception {
        Client client = new Client(BOT_1, ACCOUNT_1).identified();
        ctx.getClientManager().stopAllScriptsOnAll();
        client.drop();
        restore();
        client.recover();

        runBackground();

        assertLoadedButNeverStarted(client);
    }

    /** One client's own script manager, as a script has it. */
    @Test
    void aStopAllThroughTheClientsScriptManager_holdsAfterTheRecovery() throws Exception {
        Client client = new Client(BOT_1, ACCOUNT_1).identified();
        new ScriptManagerImpl(client.runtime()).stopAll();
        client.drop();
        restore();
        client.recover();

        runBackground();

        assertLoadedButNeverStarted(client);
    }

    @Test
    void aStopAllWhileThePipeWasDown_holdsAfterTheRecovery() throws Exception {
        Client client = waitingThenDropped();
        ctx.getClientManager().stopAllScriptsOnAll();
        restore();
        client.recover();

        runBackground();

        assertLoadedButNeverStarted(client);
    }

    /** Both ways to stop a group: the one that unloads its scripts and the one that leaves them loaded. */
    @Test
    void aStopAllOnItsGroupWhileThePipeWasDown_holdsAfterTheRecovery() throws Exception {
        TestContexts.createGroup(ctx, GROUP);
        TestContexts.addMember(ctx, GROUP, ACCOUNT_1);
        TestContexts.createGroup(ctx, OTHER_GROUP);
        TestContexts.addMember(ctx, OTHER_GROUP, ACCOUNT_2);
        Client first = new Client(BOT_1, ACCOUNT_1).identified();
        Client second = new Client(BOT_2, ACCOUNT_2).identified();
        first.drop();
        second.drop();
        ctx.getClientManager().stopAllScriptsOnGroup(GROUP);
        ctx.getClientManager().stopRunningOnGroup(OTHER_GROUP);
        restore();
        first.recover();
        second.recover();

        runBackground();

        assertLoadedButNeverStarted(first);
        assertLoadedButNeverStarted(second);
    }

    /** As above, on a client that is there, where only running scripts are stopped one by one. */
    @Test
    void aStopAllThatLeavesScriptsLoaded_holdsAfterTheRecovery() throws Exception {
        TestContexts.createGroup(ctx, GROUP);
        TestContexts.addMember(ctx, GROUP, ACCOUNT_1);
        Client client = new Client(BOT_1, ACCOUNT_1).identified();
        ctx.getClientManager().stopRunningOnGroup(GROUP);
        client.drop();
        restore();
        client.recover();

        runBackground();

        assertLoadedButNeverStarted(client);
    }

    @Test
    void aStopAllOnItsGroup_duringWhichItRecovers_holds() throws Exception {
        assertHoldsForAMemberThatRecoversDuring(() -> ctx.getClientManager().stopAllScriptsOnGroup(GROUP));
    }

    @Test
    void aStopAllThatLeavesScriptsLoaded_duringWhichItRecovers_holds() throws Exception {
        assertHoldsForAMemberThatRecoversDuring(() -> ctx.getClientManager().stopRunningOnGroup(GROUP));
    }

    /** One member is down when the stop-all begins, and is back before the other's scripts are stopped. */
    private void assertHoldsForAMemberThatRecoversDuring(Runnable stopAll) throws Exception {
        TestContexts.createGroup(ctx, GROUP);
        TestContexts.addMember(ctx, GROUP, ACCOUNT_1);
        TestContexts.addMember(ctx, GROUP, ACCOUNT_2);
        Client down = waitingThenDropped();
        restore();
        Client up = new Client(BOT_2, ACCOUNT_2);
        up.runtime().registerScript(new Fisher()).start();
        AtomicBoolean isBack = new AtomicBoolean();
        up.runtime().setOnStateChange(() -> {
            if (isBack.compareAndSet(false, true)) {
                down.recoverUnchecked();
            }
        });

        stopAll.run();
        assertTrue(isBack.get(), "it recovered during the stop-all");
        runBackground();

        assertLoadedButNeverStarted(down);
    }

    /** It is found down, and is back with its script started before the stop-all goes on. */
    @Test
    void aStopAllOnEveryClient_duringWhichItRecovers_holds() throws Exception {
        Client client = waitingThenDropped();
        restore();
        AtomicBoolean isAsked = new AtomicBoolean();
        when(client.conn.getPipe().isOpen()).thenAnswer(ignored -> {
            boolean isOpen = client.isOpen.get();
            if (isAsked.compareAndSet(false, true)) {
                client.recover();
                runBackground();
            }
            return isOpen;
        });

        ctx.getClientManager().stopAllScriptsOnAll();

        assertTrue(isAsked.get(), "it recovered during the stop-all");
        assertLoadedButNeverStarted(client);
    }

    @Test
    void aStopAllOnAnotherGroup_doesNotKeepItFromStarting() throws Exception {
        TestContexts.createGroup(ctx, GROUP);
        TestContexts.addMember(ctx, GROUP, ACCOUNT_2);
        Client client = waitingThenDropped();
        ctx.getClientManager().stopAllScriptsOnGroup(GROUP);
        restore();
        client.recover();

        runBackground();

        assertStartedOnce(client);
    }

    /** It lands before the copy is registered, so there is a loaded script to find afterwards. */
    @Test
    void aStopAllWhileTheRecoveryMakesTheScript_holds() throws Exception {
        Client client = deliveredWhileDown();
        whileMaking.set(() -> ctx.getClientManager().stopAllScriptsOnAll());

        runBackground();

        assertLoadedButNeverStarted(client);
    }

    /** It lands between the registration and the look: the script is gone, and no new copy is made. */
    @Test
    void aStopAllAfterTheScriptWasLoaded_holds_andMakesNoCopy() throws Exception {
        Client client = deliveredWhileDown();
        ctx.registerStoreScriptsOnLiveClients(ctx.storeShelf().freshCopies());
        ctx.getClientManager().stopAllScriptsOnAll();
        int madeBefore = made.get();

        runBackground();

        assertEquals(List.of(), client.scripts());
        assertEquals(madeBefore, made.get());
        assertNeverStarted(client);
    }

    /** The look has found the loaded script and is asking whether it may start it. */
    @Test
    void aStopAllDuringTheLook_holds() throws Exception {
        Client client = deliveredWhileDown();
        doAnswer(call -> {
            ctx.getClientManager().stopAllScriptsOnAll();
            return true;
        }).when(profiles).isAutoStart(ACCOUNT_1);

        runBackground();

        assertEquals(List.of(), client.scripts());
        assertNeverStarted(client);
    }

    /** Auto-start's turn on the client comes anew: what was stopped before that no longer counts. */
    @Test
    void autoStartBegunAgainAfterAStopAll_startsItAfterTheRecovery() throws Exception {
        Client client = new Client(BOT_1, ACCOUNT_1).identified();
        ctx.getClientManager().stopAllScriptsOnAll();
        client.identified().drop();
        restore();
        client.recover();

        runBackground();

        assertStartedOnce(client);
    }

    /**
     * The start is already being decided, and the script does not count as running yet, so a
     * stop-all that leaves scripts loaded finds nothing to stop. The list ends as it does when
     * a user stops the script.
     */
    @Test
    void aStopAllThatLeavesScriptsLoaded_duringTheStart_holds() throws Exception {
        TestContexts.createGroup(ctx, GROUP);
        TestContexts.addMember(ctx, GROUP, ACCOUNT_1);
        Client client = deliveredWhileDown();
        AtomicInteger linkReads = new AtomicInteger();
        // Read first when the start is decided, just before the script counts as running.
        client.runtime().setPipeLink(() -> {
            if (linkReads.getAndIncrement() == 0) {
                assertFalse(client.isRunning(WOODCUTTER));
                ctx.getClientManager().stopRunningOnGroup(GROUP);
            }
            return new PipeLink(true, 0);
        });

        runBackground();

        assertEquals(Optional.empty(), client.runner(WOODCUTTER).requestFirstStart(), "it has had its first start");
        assertFalse(client.isRunning(WOODCUTTER));
        assertFalse(client.runner(WOODCUTTER).isDisposed(), "it is still loaded");
        assertEquals(0, linesWith(STARTED), output());
        assertEquals(List.of(), profiles.getAccountScripts(ACCOUNT_1));
    }

    @Test
    void aStopAllAfterItStarted_holdsOverTheNextRecovery() throws Exception {
        Client client = deliveredWhileDown();
        runBackground();
        assertTrue(client.isRunning(WOODCUTTER));
        woodcutterStarts.acquire();
        ctx.getClientManager().stopAllScriptsOnAll();
        client.drop();
        client.recover();

        runBackground();

        assertEquals(List.of(), client.scripts());
        assertEquals(0, woodcutterStarts.availablePermits());
    }

    // ── What stays as it was ────────────────────────────────────────────────

    @Test
    void aScriptTheDropEnded_staysEnded_whileTheLateOneStarts() throws Exception {
        listed(ACCOUNT_1, WOODCUTTER, FISHER);
        Client client = new Client(BOT_1, ACCOUNT_1).identified();
        refused.add(WOODCUTTER_ID);
        restore();
        assertTrue(client.isRunning(FISHER));
        Fisher fisher = assertInstanceOf(Fisher.class, client.runner(FISHER).getScript());
        client.drop();
        fisher.isPipeNeeded.set(true);
        fisher.hasEnded.await();
        assertTrue(client.runner(FISHER).awaitStop(TimeUnit.SECONDS.toMillis(LIMIT_SECONDS)));
        refused.clear();
        restore();
        client.recover();

        runBackground();

        assertTrue(client.isRunning(WOODCUTTER));
        assertTrue(client.runner(FISHER).isCutOff());
        assertEquals(Set.of(WOODCUTTER, FISHER), Set.copyOf(profiles.getAccountScripts(ACCOUNT_1)));
    }

    /** The shelf is full and auto-start still wants a name, but the pipe only blinked. */
    @Test
    void aRecoveryWithNothingMissed_makesNoCopy_andSaysNothing() throws Exception {
        listed(ACCOUNT_1, WOODCUTTER, TYPO);
        refused.add(FISHER_ID);
        Client client = new Client(BOT_1, ACCOUNT_1).identified();
        restore();
        assertTrue(client.isRunning(WOODCUTTER));
        int madeBefore = made.get();
        String saidBefore = output();
        client.drop();
        client.recover();

        runBackground();

        assertEquals(madeBefore, made.get());
        assertEquals(saidBefore, output());
        assertStartedOnce(client);
    }

    /** A name that did not come is left as it was: still wanted, still listed, and nothing false is said of it. */
    @Test
    void aNameThatIsStillMissing_staysOnTheList_andIsNotReported() throws Exception {
        listed(ACCOUNT_1, TYPO, WOODCUTTER);
        Client client = deliveredWhileDown();

        runBackground();

        autoStart.saveState(client.conn);
        assertEquals(Set.of(TYPO, WOODCUTTER), Set.copyOf(profiles.getAccountScripts(ACCOUNT_1)));
        assertEquals(0, linesWith(NOT_FOUND), output());
        assertStartedOnce(client);
    }

    @Test
    void theSavedListKeepsTheName_atEveryStep() throws Exception {
        List<List<String>> lists = new ArrayList<>();
        Client client = waitingThenDropped();
        restore();
        lists.add(profiles.getAccountScripts(ACCOUNT_1));
        client.recover();
        lists.add(profiles.getAccountScripts(ACCOUNT_1));
        whileMaking.set(() -> {
            autoStart.saveState(client.conn);
            lists.add(profiles.getAccountScripts(ACCOUNT_1));
        });
        runBackground();
        lists.add(profiles.getAccountScripts(ACCOUNT_1));
        autoStart.saveState(client.conn);
        lists.add(profiles.getAccountScripts(ACCOUNT_1));

        assertEquals(Collections.nCopies(lists.size(), List.of(WOODCUTTER)), lists);
        assertStartedOnce(client);
    }
}
