package com.botwithus.bot.cli.gui.usermode.board;

import com.botwithus.bot.cli.sdn.StoreRegistrar;
import com.botwithus.bot.core.sdn.StoreShelf;
import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.ScriptContext;
import com.botwithus.bot.api.ScriptManifest;
import com.botwithus.bot.cli.Connection;
import com.botwithus.bot.core.impl.ScriptManagerImpl;
import com.botwithus.bot.core.pipe.PipeClient;
import com.botwithus.bot.core.rpc.RpcClient;
import com.botwithus.bot.core.runtime.ClientLoss;
import com.botwithus.bot.core.runtime.RunnerListener;
import com.botwithus.bot.core.runtime.ScriptRunner;
import com.botwithus.bot.core.runtime.ScriptRuntime;
import com.botwithus.bot.core.sdn.InstalledScriptsLedger;
import com.botwithus.bot.core.sdn.SdnCatalogueEntry;
import com.botwithus.bot.core.sdn.SdnCatalogueRefresher;
import com.botwithus.bot.core.sdn.SdnCatalogueResult;
import com.botwithus.bot.core.sdn.SdnInstallResult;
import com.botwithus.bot.core.sdn.SdnReasonText;
import com.botwithus.bot.core.sdn.StoreCopies;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.InstantSource;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Drives the picker's install-and-start path through a real {@link ScriptRuntime},
 * because the defect it guards lives in how the runtime keys runners by name.
 * The launcher is replaced by an install function that hands back a delivery.
 */
class LiveSubscriptionsTest {

    private static final String CLIENT = "BotWithUs_1";
    private static final String SCRIPT_ID = "41";
    private static final String SHARED_NAME = "Woodcutting";
    private static final double MID_JITTER = 0.5;
    private static final int INSTALLED_BUILD = 6;
    private static final int STORE_BUILD = 7;
    private static final Instant INSTALLED_AT = Instant.parse("2026-09-01T10:00:00Z");

    /** A local script the user installed themselves, under the same name as the subscription. */
    @ScriptManifest(name = SHARED_NAME)
    static final class LocalWoodcutting implements BotScript {
        @Override public void onStart(ScriptContext ctx) { }
        @Override public int onLoop() { return -1; }
        @Override public void onStop() { }
    }

    /** What the launcher delivers for the subscription. */
    @ScriptManifest(name = SHARED_NAME)
    static final class DeliveredWoodcutting implements BotScript {
        @Override public void onStart(ScriptContext ctx) { }
        @Override public int onLoop() { return -1; }
        @Override public void onStop() { }
    }

    @TempDir
    Path home;

    private ScriptRuntime runtime;
    private Connection conn;
    private InstalledScriptsLedger ledger;

    @BeforeEach
    void setUp() {
        PipeClient pipe = mock(PipeClient.class);
        when(pipe.isOpen()).thenReturn(true);
        runtime = new ScriptRuntime(mock(ScriptContext.class));
        conn = new Connection(CLIENT, pipe, mock(RpcClient.class), runtime, new ScriptManagerImpl(runtime));
        ledger = new InstalledScriptsLedger(home, InstantSource.fixed(INSTALLED_AT));
    }

    @AfterEach
    void tearDown() {
        runtime.stopAll();
    }

    private static SdnCatalogueEntry entry(String scriptClass) {
        return entry(scriptClass, null);
    }

    private static SdnCatalogueEntry entry(String scriptClass, Integer currentBuild) {
        return new SdnCatalogueEntry(SCRIPT_ID, SHARED_NAME, "author", "me", "1.0", "2", "", "", scriptClass,
                false, true, true, false, null, null, currentBuild);
    }

    private static SdnCatalogueRefresher catalogue(SdnCatalogueEntry entry) {
        SdnCatalogueRefresher refresher = new SdnCatalogueRefresher(
                () -> new SdnCatalogueResult.Delivered(List.of(entry), false), Runnable::run,
                InstantSource.system(), () -> MID_JITTER);
        refresher.requestNow();
        return refresher;
    }

    private static Function<List<SdnCatalogueEntry>, SdnInstallResult> delivers(BotScript script) {
        // As the installer does: the one jar requested is paired with its entry.
        return entries -> new SdnInstallResult.Installed(List.of(script),
                Map.of(entries.getFirst().id(), List.of(script)));
    }

    private LiveSubscriptions subscriptions(Supplier<? extends Collection<Connection>> connections,
                                            SdnCatalogueEntry entry, BotScript delivery,
                                            List<LocalScript> locals) {
        return new LiveSubscriptions(connections, catalogue(entry), delivers(delivery),
                new StoreRegistrar(new StoreShelf()), StoreCopies.of(ledger),
                () -> locals, Runnable::run);
    }

    private static SubscriptionEntry onlyRow(LiveSubscriptions subs) {
        List<SubscriptionEntry> rows = subs.group(CLIENT).entries();
        assertEquals(1, rows.size());
        return rows.get(0);
    }

    // ── Fix 1: a same-named script already loaded is never started instead ──

    @Test
    void start_deliveryNamedLikeALoadedLocalScript_doesNotStartTheLocalOne() {
        ScriptRunner local = runtime.registerScript(new LocalWoodcutting());
        LiveSubscriptions subs = subscriptions(() -> List.of(conn),
                entry(DeliveredWoodcutting.class.getName()), new DeliveredWoodcutting(), List.of());

        subs.start(CLIENT, SCRIPT_ID);

        assertNull(local.lastStartedAt(), "the local script the user did not pick must not start");
        SubscriptionState.Failed failed = assertInstanceOf(SubscriptionState.Failed.class, onlyRow(subs).state(),
                "the row must leave Installing so the picker stops waiting");
        assertTrue(failed.message().contains("A different script named " + SHARED_NAME),
                () -> "calm, specific message; was: " + failed.message());
    }

    @Test
    void start_deliveryWithNoNameClash_startsTheDeliveredScript() {
        DeliveredWoodcutting delivered = new DeliveredWoodcutting();
        LiveSubscriptions subs = subscriptions(() -> List.of(conn),
                entry(DeliveredWoodcutting.class.getName()), delivered, List.of());

        subs.start(CLIENT, SCRIPT_ID);

        ScriptRunner runner = runtime.findRunner(SHARED_NAME);
        assertNotNull(runner);
        assertSame(delivered, runner.getScript());
        assertNotNull(runner.lastStartedAt(), "the delivered script starts on the picked client");
        assertInstanceOf(SubscriptionState.Installed.class, onlyRow(subs).state());
    }

    @Test
    void start_onAClientThatClosedDuringTheInstall_isRefusedAloud_notDroppedSilently() {
        List<String> refused = new CopyOnWriteArrayList<>();
        runtime.setRunnerListener(new RunnerListener() {
            @Override
            public void startRefused(String connectionName, String scriptName, ClientLoss why) {
                refused.add(scriptName);
            }
        });
        when(conn.getPipe().isOpen()).thenReturn(false);
        LiveSubscriptions subs = subscriptions(() -> List.of(conn),
                entry(DeliveredWoodcutting.class.getName()), new DeliveredWoodcutting(), List.of());

        subs.start(CLIENT, SCRIPT_ID);

        assertEquals(List.of(SHARED_NAME), refused);
        assertNull(runtime.findRunner(SHARED_NAME).lastStartedAt());
    }

    /** The client's connection has left the table by the time the delivery arrives. */
    @Test
    void start_onAClientThatLeftDuringTheInstall_logsThatAConnectingClientIsGivenTheScript() {
        // rule-exception: {rule:no-casts} - attaching an appender needs logback's own Logger,
        // which the SLF4J facade cannot express.
        Logger logger = (Logger) LoggerFactory.getLogger(LiveSubscriptions.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        try {
            subscriptions(List::of, entry(DeliveredWoodcutting.class.getName()), new DeliveredWoodcutting(),
                    List.of()).start(CLIENT, SCRIPT_ID);
        } finally {
            logger.detachAppender(logs);
        }

        String line = logs.list.stream().map(ILoggingEvent::getFormattedMessage)
                .filter(m -> m.contains("no longer connected")).findFirst().orElseThrow();
        assertTrue(line.contains("Each client that connects is given it"), line);
    }

    // ── Fix 2: a blank scriptClass never adopts a same-named local script ──

    @Test
    void group_blankScriptClass_doesNotTreatASameNamedLocalScriptAsInstalled() {
        List<LocalScript> locals = List.of(new LocalScript(0, new LocalWoodcutting(), SHARED_NAME));
        runtime.registerScript(new LocalWoodcutting());
        LiveSubscriptions subs = subscriptions(() -> List.of(conn), entry(""), new DeliveredWoodcutting(), locals);

        SubscriptionEntry row = onlyRow(subs);

        assertInstanceOf(SubscriptionState.NotInstalled.class, row.state());
        assertTrue(row.localKey().isEmpty(), "the local row must stay visible under its own category");
    }

    // ── Fix 3: a throw after the install still settles the row ─────────────

    @Test
    void start_throwAfterInstall_failsTheRowInsteadOfLeavingItInstalling() {
        AtomicInteger calls = new AtomicInteger();
        int throwingCall = 2;
        Supplier<List<Connection>> flaky = () -> {
            if (calls.incrementAndGet() == throwingCall) {
                throw new IllegalStateException("connection list unavailable");
            }
            return List.of(conn);
        };
        LiveSubscriptions subs = subscriptions(flaky, entry(DeliveredWoodcutting.class.getName()),
                new DeliveredWoodcutting(), List.of());

        subs.start(CLIENT, SCRIPT_ID);

        SubscriptionState.Failed failed = assertInstanceOf(SubscriptionState.Failed.class, onlyRow(subs).state());
        assertTrue(failed.message().contains("connection list unavailable"));
    }

    // ── Update badge: the ledger's build against the catalogue's ───────────

    /** The Store delivered build {@code installedBuild} of the script earlier, and the client holds it. */
    private void storeCopyLoaded(Integer installedBuild) throws IOException {
        ledger.record(Map.of(DeliveredWoodcutting.class.getName(),
                entry(DeliveredWoodcutting.class.getName(), installedBuild)));
        runtime.registerScript(new DeliveredWoodcutting());
    }

    @Test
    void group_storeCopyOlderThanTheCatalogueBuild_isUpdateAvailableFromTo() throws IOException {
        storeCopyLoaded(INSTALLED_BUILD);
        LiveSubscriptions subs = subscriptions(() -> List.of(conn),
                entry(DeliveredWoodcutting.class.getName(), STORE_BUILD), new DeliveredWoodcutting(), List.of());

        assertEquals(new SubscriptionState.UpdateAvailable(INSTALLED_BUILD, STORE_BUILD), onlyRow(subs).state());
    }

    @Test
    void group_storeCopyAtTheCatalogueBuild_isInstalled() throws IOException {
        storeCopyLoaded(STORE_BUILD);
        LiveSubscriptions subs = subscriptions(() -> List.of(conn),
                entry(DeliveredWoodcutting.class.getName(), STORE_BUILD), new DeliveredWoodcutting(), List.of());

        assertInstanceOf(SubscriptionState.Installed.class, onlyRow(subs).state());
    }

    @Test
    void group_catalogueReportsNoBuild_isInstalledWithNoBadge() throws IOException {
        storeCopyLoaded(INSTALLED_BUILD);
        LiveSubscriptions subs = subscriptions(() -> List.of(conn),
                entry(DeliveredWoodcutting.class.getName(), null), new DeliveredWoodcutting(), List.of());

        assertInstanceOf(SubscriptionState.Installed.class, onlyRow(subs).state());
    }

    @Test
    void group_loadedCopyTheStoreNeverInstalled_isInstalledWithNoBadge() {
        runtime.registerScript(new DeliveredWoodcutting());
        LiveSubscriptions subs = subscriptions(() -> List.of(conn),
                entry(DeliveredWoodcutting.class.getName(), STORE_BUILD), new DeliveredWoodcutting(), List.of());

        assertInstanceOf(SubscriptionState.Installed.class, onlyRow(subs).state(),
                "a script installed before builds were recorded must not claim to be out of date");
    }

    /** A local JAR of the same class is the user's own build; a Store record does not describe it. */
    @Test
    void group_localCopyWithAnOldStoreRecord_isInstalledWithNoBadge() throws IOException {
        storeCopyLoaded(INSTALLED_BUILD);
        List<LocalScript> locals = List.of(new LocalScript(0, new DeliveredWoodcutting(), SHARED_NAME));
        LiveSubscriptions subs = subscriptions(() -> List.of(conn),
                entry(DeliveredWoodcutting.class.getName(), STORE_BUILD), new DeliveredWoodcutting(), locals);

        assertInstanceOf(SubscriptionState.Installed.class, onlyRow(subs).state());
    }

    @Test
    void start_updateAvailable_startsTheInstalledCopyWithoutInstalling() throws IOException {
        storeCopyLoaded(INSTALLED_BUILD);
        AtomicInteger installs = new AtomicInteger();
        LiveSubscriptions subs = new LiveSubscriptions(() -> List.of(conn),
                catalogue(entry(DeliveredWoodcutting.class.getName(), STORE_BUILD)),
                entries -> {
                    installs.incrementAndGet();
                    return new SdnInstallResult.Installed(List.of(), Map.of());
                },
                new StoreRegistrar(new StoreShelf()), StoreCopies.of(ledger), List::of, Runnable::run);

        subs.start(CLIENT, SCRIPT_ID);

        assertEquals(0, installs.get(), "an update is never installed behind the user's back");
        assertNotNull(runtime.findRunner(SHARED_NAME).lastStartedAt());
    }
    /**
     * Fails at the base: the picker caught only RuntimeException, so an Error left
     * the row on "Installing" for good, with nothing on the row to say why.
     */
    @Test
    void start_installThatThrowsAnError_leavesInstallingWithAMessage() {
        LiveSubscriptions subs = new LiveSubscriptions(() -> List.of(conn),
                catalogue(entry(DeliveredWoodcutting.class.getName())), entries -> {
                    throw new NoClassDefFoundError("com/example/Missing");
                }, new StoreRegistrar(new StoreShelf()), StoreCopies.of(ledger), List::of, Runnable::run);

        subs.start(CLIENT, SCRIPT_ID);

        SubscriptionState.Failed failed = assertInstanceOf(SubscriptionState.Failed.class, onlyRow(subs).state());
        assertTrue(failed.message().contains("com/example/Missing"), failed::message);
    }

    /** The last guard: an installer that answers nothing the picker knows still settles the row. */
    @Test
    void start_installThatReturnsNull_stillLeavesInstalling() {
        LiveSubscriptions subs = new LiveSubscriptions(() -> List.of(conn),
                catalogue(entry(DeliveredWoodcutting.class.getName())), entries -> null,
                new StoreRegistrar(new StoreShelf()), StoreCopies.of(ledger), List::of, Runnable::run);

        subs.start(CLIENT, SCRIPT_ID);

        assertInstanceOf(SubscriptionState.Failed.class, onlyRow(subs).state());
    }
    /** A partial delivery without this script fails the row with the launcher's reason, in the user's words. */
    @Test
    void start_partialDeliveryWithoutThisScript_failsTheRowWithItsReason() {
        String text = "Subscription needed: your account doesn't have " + SHARED_NAME + ".";
        LiveSubscriptions subs = new LiveSubscriptions(() -> List.of(conn),
                catalogue(entry(DeliveredWoodcutting.class.getName())),
                entries -> new SdnInstallResult.Installed(List.of(), Map.of(), List.of(
                        new SdnInstallResult.ScriptRefusal(Optional.of(SCRIPT_ID),
                                Optional.of(SdnReasonText.NOT_ENTITLED), text))),
                new StoreRegistrar(new StoreShelf()), StoreCopies.of(ledger), List::of, Runnable::run);

        subs.start(CLIENT, SCRIPT_ID);

        assertEquals(new SubscriptionState.Failed(text), onlyRow(subs).state());
    }
}
