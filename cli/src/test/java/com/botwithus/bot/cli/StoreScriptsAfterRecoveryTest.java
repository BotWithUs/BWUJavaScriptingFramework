package com.botwithus.bot.cli;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.ScriptContext;
import com.botwithus.bot.api.ScriptManifest;
import com.botwithus.bot.api.event.ReconnectStateChangedEvent;
import com.botwithus.bot.api.runtime.ReconnectState;
import com.botwithus.bot.cli.log.LogBuffer;
import com.botwithus.bot.cli.log.LogCapture;
import com.botwithus.bot.core.pipe.PipeException;
import com.botwithus.bot.core.rpc.PipeResolution;
import com.botwithus.bot.core.rpc.RpcClient;
import com.botwithus.bot.core.runtime.ScriptRunner;
import com.botwithus.bot.core.runtime.ScriptRuntime;
import com.botwithus.bot.core.runtime.SdnDelivery;
import com.botwithus.bot.core.sdn.InstalledScriptsLedger;
import com.botwithus.bot.core.sdn.SdnCatalogueEntry;
import com.botwithus.bot.core.sdn.SdnInstallResult;
import com.botwithus.bot.core.sdn.SdnInstaller;
import com.botwithus.bot.core.sdn.SdnPipeRoute;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A client whose pipe drops and comes back on the same {@link Connection} has the
 * Store scripts that were installed while it was away.
 *
 * <p>The host, installer, shelf, script runtimes and reconnect controller are real,
 * and the controller is armed by the host's own wiring. Stood in for: the launcher,
 * the pipe with its RPC transport, and the look for the client's pipe, which finds it
 * when the test says so. Work the host puts in the background waits for the test too,
 * so what a test sees never depends on timing.
 */
@Timeout(StoreScriptsAfterRecoveryTest.LIMIT_SECONDS)
class StoreScriptsAfterRecoveryTest {

    static final long LIMIT_SECONDS = 60;
    private static final Instant NOW = Instant.parse("2026-10-23T12:00:00Z");
    private static final String WOODCUTTER = "Store Woodcutter";
    private static final String FISHER = "Store Fisher";
    private static final String STAYING = "BotWithUs_1";
    private static final String DROPPING = "BotWithUs_2";
    private static final int BUILD = 3;
    private static final int LOOP_MS = 20;

    @TempDir
    Path tmp;

    private final BlockingQueue<Runnable> background = new LinkedBlockingQueue<>();
    private final List<Client> clients = new ArrayList<>();
    private volatile SdnDelivery nextDelivery = SdnDelivery.none();
    private CliContext ctx;
    private SdnInstaller installer;

    /** Counts its own starts, and lets a test wait for the first loop. */
    @ScriptManifest(name = WOODCUTTER)
    public static final class Woodcutter implements BotScript {
        private final AtomicInteger starts = new AtomicInteger();
        private final CountDownLatch looping = new CountDownLatch(1);

        @Override public void onStart(ScriptContext context) {
            starts.incrementAndGet();
        }

        @Override public int onLoop() {
            looping.countDown();
            return LOOP_MS;
        }

        @Override public void onStop() { }
    }

    /** A later build of {@link Woodcutter}: the same script by name, another class. */
    @ScriptManifest(name = WOODCUTTER)
    public static final class NewerWoodcutter extends IdleScript { }

    /** A later build of a script whose first build does not stop. */
    @ScriptManifest(name = HeldScript.NAME)
    public static final class NewerHeld extends IdleScript { }

    @ScriptManifest(name = FISHER)
    public static final class Fisher extends IdleScript { }

    /** Runs and does nothing. */
    public abstract static class IdleScript implements BotScript {
        @Override public void onStart(ScriptContext context) { }

        @Override public int onLoop() {
            return LOOP_MS;
        }

        @Override public void onStop() { }
    }

    /** A Store script whose instances are counted. */
    private static final class Product {
        private final Supplier<BotScript> maker;
        private final AtomicInteger made = new AtomicInteger();

        Product(Supplier<BotScript> maker) {
            this.maker = maker;
        }

        private BotScript make() {
            made.incrementAndGet();
            return maker.get();
        }

        SdnDelivery delivery() {
            return new SdnDelivery(1, List.of(new SdnDelivery.Jar(0, List.of(make()), List.of(this::make))));
        }
    }

    /** A woodcutter whose next instance is made only once something else has happened. */
    private static final class Interruptible {
        private final AtomicReference<Runnable> meanwhile = new AtomicReference<>(() -> { });
        private final Product product = new Product(() -> {
            meanwhile.getAndSet(() -> { }).run();
            return new Woodcutter();
        });
    }

    /** One client of the host, whose pipe the test drops and brings back. */
    private final class Client {
        private final Connection conn;
        private final AtomicBoolean isOpen = new AtomicBoolean(true);
        private final Semaphore pipeIsBack = new Semaphore(0);
        private final BlockingQueue<ReconnectState> states = new LinkedBlockingQueue<>();
        private final Consumer<Throwable> onDisconnect;

        Client(String name) {
            conn = new FakeAgent().connection(name, TestContexts.runtime(name));
            RpcClient rpc = conn.getRpc();
            when(conn.getPipe().isOpen()).thenAnswer(ignored -> isOpen.get());
            doAnswer(ignored -> {
                isOpen.set(true);
                return null;
            }).when(rpc).reconnect(anyString());
            conn.getEventBus().subscribe(ReconnectStateChangedEvent.class, event -> states.add(event.state()));
            ctx.armReconnect(conn, attempt -> {
                pipeIsBack.acquireUninterruptibly();
                return new PipeResolution.Found(name);
            });
            onDisconnect = disconnectHandlerOf(rpc);
            assertTrue(ctx.registerConnection(conn));
            clients.add(this);
        }

        ScriptRuntime runtime() {
            return conn.getRuntime();
        }

        /** As the RPC client reports it: the pipe is closed first. */
        void drop() {
            isOpen.set(false);
            onDisconnect.accept(new PipeException("the pipe broke"));
        }

        /** Returns once the controller has told everyone the pipe is back. */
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

        void dropAndRecover() throws InterruptedException {
            drop();
            recover();
            runBackground();
        }

        List<String> scripts() {
            return runtime().getRunners().stream().map(ScriptRunner::getScriptName).toList();
        }

        BotScript script(String name) {
            ScriptRunner runner = runtime().findRunner(name);
            assertNotNull(runner, name + " is not on " + conn.getName());
            return runner.getScript();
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
        PrintStream quiet = new PrintStream(OutputStream.nullOutputStream());
        LogBuffer logBuffer = new LogBuffer();
        ctx = new CliContext(logBuffer, new LogCapture(logBuffer, quiet, quiet), tmp.resolve("groups.json"),
                background::add);
        installer = new SdnInstaller(tmp.resolve("rendezvous"), () -> true, () -> nextDelivery,
                SdnPipeRoute.none(), new InstalledScriptsLedger(tmp.resolve("home"), InstantSource.fixed(NOW)),
                ctx.storeShelf());
    }

    @AfterEach
    void stopHost() {
        for (Client client : clients) {
            client.conn.getReconnectController().close();
            client.pipeIsBack.release();
            client.runtime().stopAll();
        }
    }

    /** Runs what the host has put in the background so far, and what that adds. */
    private void runBackground() {
        for (Runnable task = background.poll(); task != null; task = background.poll()) {
            task.run();
        }
    }

    /** The launcher delivers {@code product}; no client has been handed it yet. */
    private List<BotScript> deliver(Product product) {
        nextDelivery = product.delivery();
        SdnCatalogueEntry entry = new SdnCatalogueEntry("42", "Store script", "author", "me", "1.0", "2", "", "",
                "store.Script", false, true, true, false, null, null, BUILD);
        return assertInstanceOf(SdnInstallResult.Installed.class, installer.install(List.of(entry))).scripts();
    }

    /** A whole install: the launcher delivers, then every live client is handed it. */
    private void install(Product product) {
        ctx.registerStoreScriptsOnLiveClients(deliver(product));
    }

    @Test
    void aScriptInstalledWhileThePipeWasDown_isThereAfterTheRecovery_asItsOwnInstance() throws Exception {
        Client staying = new Client(STAYING);
        Client dropped = new Client(DROPPING);
        dropped.drop();
        install(new Product(Woodcutter::new));
        assertEquals(List.of(), dropped.scripts());

        dropped.recover();
        runBackground();

        assertEquals(List.of(WOODCUTTER), dropped.scripts());
        assertEquals(List.of(WOODCUTTER), staying.scripts());
        assertNotSame(staying.script(WOODCUTTER), dropped.script(WOODCUTTER));
        assertFalse(dropped.runtime().findRunner(WOODCUTTER).isRunning(), "it is loaded, not started");
    }

    @Test
    void aRunningScript_keepsItsRunnerAndItsRun_whenAMissedOneArrives() throws Exception {
        Client client = new Client(DROPPING);
        install(new Product(Woodcutter::new));
        ScriptRunner running = client.runtime().findRunner(WOODCUTTER);
        Woodcutter woodcutter = assertInstanceOf(Woodcutter.class, running.getScript());
        running.start();
        woodcutter.looping.await();

        client.drop();
        install(new Product(Fisher::new));
        client.recover();
        runBackground();

        assertEquals(List.of(WOODCUTTER, FISHER), client.scripts());
        assertSame(running, client.runtime().findRunner(WOODCUTTER));
        assertTrue(running.isRunning());
        assertEquals(1, woodcutter.starts.get());
    }

    @Test
    void aSecondDropAndRecovery_addsNothing_andMakesNoInstance() throws Exception {
        Client client = new Client(DROPPING);
        Product product = new Product(Woodcutter::new);
        client.drop();
        install(product);
        client.recover();
        runBackground();
        BotScript first = client.script(WOODCUTTER);
        int made = product.made.get();

        client.dropAndRecover();

        assertEquals(List.of(WOODCUTTER), client.scripts());
        assertSame(first, client.script(WOODCUTTER));
        assertEquals(made, product.made.get());
    }

    @Test
    void aRecoveryWithNothingMissed_makesNoInstance() throws Exception {
        Client client = new Client(DROPPING);
        Product product = new Product(Woodcutter::new);
        install(product);
        int made = product.made.get();

        client.dropAndRecover();

        assertEquals(made, product.made.get());
        assertEquals(List.of(WOODCUTTER), client.scripts());
    }

    @Test
    void aFirstConnect_getsEachScriptAtOnce_withOneNewInstance() {
        Product product = new Product(Woodcutter::new);
        install(product);
        int made = product.made.get();

        Client client = new Client(STAYING);

        assertEquals(List.of(WOODCUTTER), client.scripts());
        assertEquals(made + 1, product.made.get());
        runBackground();
        assertEquals(made + 1, product.made.get());
    }

    /** The delivery is made while the pipe is down and handed out once it is back. */
    @Test
    void aDeliveryHandedOutBeforeTheRecoverysWorkRuns_isRegisteredOnce() throws Exception {
        Client client = new Client(DROPPING);
        client.drop();
        List<BotScript> delivered = deliver(new Product(Woodcutter::new));
        client.recover();

        ctx.registerStoreScriptsOnLiveClients(delivered);
        BotScript handedOut = client.script(WOODCUTTER);
        runBackground();

        assertEquals(List.of(WOODCUTTER), client.scripts());
        assertSame(handedOut, client.script(WOODCUTTER));
    }

    /** As above, with the recovery's work first. */
    @Test
    void aDeliveryHandedOutAfterTheRecoverysWorkRan_isRegisteredOnce() throws Exception {
        Client client = new Client(DROPPING);
        client.drop();
        List<BotScript> delivered = deliver(new Product(Woodcutter::new));
        client.recover();
        runBackground();
        BotScript recovered = client.script(WOODCUTTER);

        ctx.registerStoreScriptsOnLiveClients(delivered);

        assertEquals(List.of(WOODCUTTER), client.scripts());
        assertSame(recovered, client.script(WOODCUTTER));
    }

    @Test
    void scriptsUnloadedByAStopAll_doNotComeBackWithThePipe() throws Exception {
        Client client = new Client(DROPPING);
        install(new Product(Woodcutter::new));
        ctx.getClientManager().stopAllScriptsOnAll();
        assertEquals(List.of(), client.scripts());

        client.dropAndRecover();

        assertEquals(List.of(), client.scripts());
    }

    /** An install hands the script out, and a stop-all unloads it, while the recovery makes its copy. */
    @Test
    void aStopAllWhileARecoveryMakesItsCopy_isNotUndone() throws Exception {
        Client client = new Client(DROPPING);
        Interruptible script = new Interruptible();
        client.drop();
        List<BotScript> delivered = deliver(script.product);
        client.recover();
        List<String> beforeStopAll = new ArrayList<>();
        script.meanwhile.set(() -> {
            ctx.registerStoreScriptsOnLiveClients(delivered);
            beforeStopAll.addAll(client.scripts());
            ctx.getClientManager().stopAllScriptsOnAll();
        });

        runBackground();

        assertEquals(List.of(WOODCUTTER), beforeStopAll, "it was there to unload");
        assertEquals(List.of(), client.scripts());
    }

    /** As above, with a second recovery in place of the install. */
    @Test
    void aStopAllBetweenTwoOverlappingRecoveries_isNotUndone() throws Exception {
        Client client = new Client(DROPPING);
        Interruptible script = new Interruptible();
        client.drop();
        install(script.product);
        client.recover();
        client.drop();
        client.recover();
        List<String> beforeStopAll = new ArrayList<>();
        script.meanwhile.set(() -> {
            // The first recovery's work is making its copy; this runs the second's.
            runBackground();
            beforeStopAll.addAll(client.scripts());
            ctx.getClientManager().stopAllScriptsOnAll();
        });

        runBackground();

        assertEquals(List.of(WOODCUTTER), beforeStopAll, "it was there to unload");
        assertEquals(List.of(), client.scripts());
    }

    /** A constructor can block, so the thread that recovers the pipe must not run one. */
    @Test
    void theRecoveryThread_makesNoInstance_andLeavesThatToTheBackground() throws Exception {
        Client client = new Client(DROPPING);
        Product product = new Product(Woodcutter::new);
        client.drop();
        install(product);
        int made = product.made.get();

        client.recover();

        assertEquals(made, product.made.get());
        assertEquals(List.of(), client.scripts());
        runBackground();
        assertEquals(made + 1, product.made.get());
        assertEquals(List.of(WOODCUTTER), client.scripts());
    }

    /** As on a client that never dropped: the loaded build stays until a reload. */
    @Test
    void aNewerBuildInstalledMeanwhile_leavesTheLoadedOne_andIsTriedOnce() throws Exception {
        Client client = new Client(DROPPING);
        install(new Product(Woodcutter::new));
        BotScript loaded = client.script(WOODCUTTER);
        Product newer = new Product(NewerWoodcutter::new);
        client.drop();
        install(newer);
        client.recover();
        runBackground();
        int made = newer.made.get();

        client.dropAndRecover();

        assertEquals(List.of(WOODCUTTER), client.scripts());
        assertSame(loaded, client.script(WOODCUTTER));
        assertEquals(made, newer.made.get());
    }

    /** As on a client that never dropped: a run that will not end does not keep the new build out. */
    @Test
    void aMissedBuildOfAScriptThatWouldNotStop_isLoadedBesideIt() throws Exception {
        Client client = new Client(DROPPING);
        HeldScript held = new HeldScript();
        ScriptRunner stuck = held.restartedOn(client.runtime());
        client.runtime().stopAll();
        assertEquals(List.of(stuck), client.runtime().getQuarantined());
        try {
            client.drop();
            install(new Product(NewerHeld::new));
            client.recover();
            runBackground();

            assertInstanceOf(NewerHeld.class, client.script(HeldScript.NAME));
            assertEquals(List.of(stuck), client.runtime().getQuarantined());
        } finally {
            held.letGo();
        }
    }

    @Test
    void aPipeThatDropsAgainBeforeTheWorkRuns_stillLeavesTheScriptThereOnce() throws Exception {
        Client client = new Client(DROPPING);
        client.drop();
        install(new Product(Woodcutter::new));
        client.recover();
        client.drop();
        runBackground();
        client.recover();
        runBackground();

        assertEquals(List.of(WOODCUTTER), client.scripts());
    }

    @Test
    void aClientClosedBeforeTheWorkRuns_isLeftAlone() throws Exception {
        Client client = new Client(DROPPING);
        client.drop();
        Product product = new Product(Woodcutter::new);
        install(product);
        client.recover();
        int made = product.made.get();

        ctx.disconnect(DROPPING, true);
        runBackground();

        assertEquals(List.of(), client.scripts());
        assertEquals(made, product.made.get());
    }
}
