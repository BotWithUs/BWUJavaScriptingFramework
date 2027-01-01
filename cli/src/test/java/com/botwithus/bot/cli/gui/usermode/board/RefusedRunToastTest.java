package com.botwithus.bot.cli.gui.usermode.board;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.cli.CliContext;
import com.botwithus.bot.cli.Connection;
import com.botwithus.bot.cli.HeldScript;
import com.botwithus.bot.cli.TestContexts;
import com.botwithus.bot.cli.events.ClientKey;
import com.botwithus.bot.cli.gui.notify.ClickedStart;
import com.botwithus.bot.cli.gui.notify.HostToasts;
import com.botwithus.bot.cli.gui.notify.Notification;
import com.botwithus.bot.cli.gui.notify.Notification.Kind;
import com.botwithus.bot.cli.gui.notify.NotificationOverlay;
import com.botwithus.bot.cli.gui.pages.installed.LiveInstalledModel;
import com.botwithus.bot.cli.sdn.StoreRegistrar;
import com.botwithus.bot.cli.settings.HostSettings;
import com.botwithus.bot.cli.settings.NotificationKind;
import com.botwithus.bot.cli.settings.SettingKeys;
import com.botwithus.bot.core.runtime.ScriptRunner;
import com.botwithus.bot.core.runtime.ScriptRuntime;
import com.botwithus.bot.core.runtime.StartOutcome;
import com.botwithus.bot.core.sdn.InstalledScriptsLedger;
import com.botwithus.bot.core.sdn.SdnCatalogueEntry;
import com.botwithus.bot.core.sdn.SdnCatalogueRefresher;
import com.botwithus.bot.core.sdn.SdnCatalogueResult;
import com.botwithus.bot.core.sdn.SdnInstallResult;
import com.botwithus.bot.core.sdn.SdnInstaller;
import com.botwithus.bot.core.sdn.StoreCopies;
import com.botwithus.bot.core.sdn.StoreShelf;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * What the window shows when a start the user clicked is refused: one toast that names the
 * script and the client and says why. Real models, runtime, host event bus and toasts; only
 * the client's pipe and the scripts folder are stand-ins.
 */
@Timeout(value = 5, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class RefusedRunToastTest {

    private static final String PIPE = "BotWithUs_5005";
    private static final String ACCOUNT = "0123456789abcdef0123456789abcdef";
    private static final ClientKey CLIENT = ClientKey.account(ACCOUNT);
    private static final String ACCOUNT_NAME = "Oakheart";
    private static final String STORE_ID = "41";
    private static final String TITLE = HeldScript.NAME + " did not start on " + ACCOUNT_NAME;
    private static final String CUT_OFF =
            "its last run ignored Stop and was cut off. Restart BotWithUs to use it again.";
    private static final String STILL_ENDING = "its last run has not ended yet. Try again in a moment.";
    private static final String UNLOADED =
            "this copy of the script was unloaded. Pick it again under Start a script, or reload scripts.";
    private static final double MID_JITTER = 0.5;
    private static final long LIMIT_MS = 120_000;

    /** Where the user can click to start a script. */
    private enum Route { CARD_RUN, PICKER, PICKER_STORE_SCRIPT, INSTALLED_PAGE }

    @TempDir
    Path dir;

    private final ByteArrayOutputStream console = new ByteArrayOutputStream();
    private final List<HeldScript> copies = new ArrayList<>();
    private final ScriptRuntime runtime = TestContexts.runtime(PIPE);
    private final HeldScript held = new HeldScript();
    private final NotificationOverlay overlay = new NotificationOverlay(Clock.systemUTC());
    private CliContext ctx;
    private Connection conn;
    private HostSettings settings;
    private InstalledScriptsLedger ledger;
    private LiveClientBoard board;
    /** What happens between a click on the Installed page and the work it queued. */
    private Runnable meanwhile = () -> { };

    @BeforeEach
    void setUp() {
        ctx = spy(TestContexts.inDirInLine(dir, new PrintStream(console, true, StandardCharsets.UTF_8)));
        doAnswer(ignored -> folder()).when(ctx).loadScripts();
        doAnswer(ignored -> List.of()).when(ctx).loadBlueprints();
        settings = HostSettings.open(dir.resolve("settings"));
        ctx.setSettings(settings);
        HostToasts.attach(ctx, overlay);
        conn = TestContexts.connectIdentified(ctx, PIPE, ACCOUNT, ACCOUNT_NAME, runtime);
        ledger = new InstalledScriptsLedger(dir, InstantSource.system());
        board = new LiveClientBoard(ctx, id -> { }, Clock.systemUTC(), catalogue(),
                new SdnInstaller(dir, ledger), Runnable::run);
    }

    @AfterEach
    void endEveryRun() {
        held.letGo();
        copies.forEach(HeldScript::letGo);
        runtime.stopAll();
        TestContexts.flush(ctx);
        settings.close();
    }

    private List<BotScript> folder() {
        HeldScript copy = new HeldScript();
        copy.letGo();
        copies.add(copy);
        return List.of(copy);
    }

    private static SdnCatalogueRefresher catalogue() {
        SdnCatalogueRefresher refresher = new SdnCatalogueRefresher(
                () -> new SdnCatalogueResult.Delivered(List.of(storeEntry()), false), Runnable::run,
                InstantSource.system(), () -> MID_JITTER);
        refresher.requestNow();
        return refresher;
    }

    private static SdnCatalogueEntry storeEntry() {
        return new SdnCatalogueEntry(STORE_ID, HeldScript.NAME, "author", "me", "1.0", "2", "", "",
                HeldScript.class.getName(), false, true, true, false, null, null, null);
    }

    // ── The clicks ─────────────────────────────────────────────────────────

    private void click(Route route) {
        switch (route) {
            case CARD_RUN -> board.actions().runScript(CLIENT, HeldScript.NAME);
            case PICKER -> board.actions().startScript(CLIENT, board.catalog().getFirst());
            case PICKER_STORE_SCRIPT -> board.actions().startSubscription(CLIENT, STORE_ID);
            case INSTALLED_PAGE -> new LiveInstalledModel(new LiveInstalledModel.Deps(ctx, ledger,
                    Optional::empty, request -> { }, this::afterTheClick, folder -> { }, Clock.systemUTC(), dir,
                    "scripts/", Duration.ZERO)).run(HeldScript.NAME, PIPE);
        }
    }

    private void afterTheClick(Runnable work) {
        meanwhile.run();
        work.run();
    }

    private List<Notification> toasts() {
        TestContexts.flush(ctx);
        overlay.update();
        return overlay.active();
    }

    private void assertOneToast(String why) {
        List<Notification> shown = toasts();
        assertEquals(List.of(Kind.START_REFUSED), shown.stream().map(Notification::kind).toList());
        Notification only = shown.getFirst();
        assertAll(
                () -> assertEquals(TITLE, only.title()),
                () -> assertEquals("Can't start: " + why, only.message()),
                () -> assertEquals(Optional.of(CLIENT), only.client()));
    }

    private String said() {
        return console.toString(StandardCharsets.UTF_8).strip();
    }

    // ── What refuses ───────────────────────────────────────────────────────

    /** The script runs, is asked to stop, and does not. */
    private ScriptRunner stuckAfterStop() throws InterruptedException {
        ScriptRunner runner = held.restartedOn(runtime);
        runner.cancelWaitingStart();
        return runner;
    }

    /** What the watchdog does to a script that ignored Stop for too long. */
    private ScriptRunner cutOff() throws InterruptedException {
        ScriptRunner runner = stuckAfterStop();
        runner.livenessState().markRevoked();
        return runner;
    }

    /** As a reload leaves it while it waits for the runs to end: disposed and still registered. */
    private ScriptRunner beingUnloaded() throws InterruptedException {
        ScriptRunner runner = stuckAfterStop();
        runner.dispose();
        return runner;
    }

    private void endHeldRun(ScriptRunner runner) {
        held.letGo();
        assertTrue(runner.awaitStop(LIMIT_MS));
    }

    @ParameterizedTest
    @EnumSource(Route.class)
    void aScriptThatWasCutOff(Route route) throws Exception {
        cutOff();

        click(route);

        assertOneToast(CUT_OFF);
        assertEquals("Can't start " + HeldScript.NAME + " on " + PIPE + ": " + CUT_OFF, said());
    }

    @ParameterizedTest
    @EnumSource(Route.class)
    void aCopyBeingUnloaded_whoseRunHasNotEnded(Route route) throws Exception {
        beingUnloaded();

        click(route);

        assertOneToast(STILL_ENDING);
    }

    @ParameterizedTest
    @EnumSource(Route.class)
    void aCopyBeingUnloaded_whoseRunHasEnded(Route route) throws Exception {
        endHeldRun(beingUnloaded());

        click(route);

        assertOneToast(UNLOADED);
    }

    /** A reload that gave up on the script, whose JAR is gone: the card keeps its row, with Run. */
    @ParameterizedTest
    @EnumSource(value = Route.class, names = {"CARD_RUN", "INSTALLED_PAGE"})
    void aCopyThatAReloadGaveUpOn(Route route) throws Exception {
        doAnswer(ignored -> List.of()).when(ctx).loadScripts();
        ScriptRunner old = stuckAfterStop();
        runtime.stopAll();
        assertEquals(List.of(old), runtime.getQuarantined());

        click(route);
        assertOneToast(STILL_ENDING);

        endHeldRun(old);
        assertEquals(new ScriptState.Stopped(), board.clients().getFirst().scripts().getFirst().state());
        click(route);
        assertEquals(List.of("Can't start: " + STILL_ENDING, "Can't start: " + UNLOADED),
                toasts().stream().map(Notification::message).toList());
    }

    /** The script was not there at the click; by the end of the install it is, and was cut off. */
    @Test
    void aStoreScriptThatWasCutOffDuringItsInstall() {
        LiveSubscriptions subscriptions = new LiveSubscriptions(ctx::getConnections, catalogue(), entries -> {
            registerCutOff();
            BotScript delivered = folder().getFirst();
            return new SdnInstallResult.Installed(List.of(delivered), Map.of(STORE_ID, List.of(delivered)));
        }, new StoreRegistrar(new StoreShelf()), StoreCopies.of(ledger), List::of,
                new ClickedStart(ctx, Clock.systemUTC()), Runnable::run);

        subscriptions.start(PIPE, STORE_ID);

        assertOneToast(CUT_OFF);
    }

    private void registerCutOff() {
        runtime.registerScript(held).livenessState().markRevoked();
    }

    // ── What already worked, and what must stay quiet ──────────────────────

    /** The Installed page queues a start on a client it knows is closed, so there it closes after the click. */
    @ParameterizedTest
    @EnumSource(Route.class)
    void aClosedClient_isStillSaidOnce(Route route) {
        runtime.registerScript(held);
        if (route == Route.INSTALLED_PAGE) {
            meanwhile = this::closeClient;
        } else {
            closeClient();
        }

        click(route);

        assertEquals(List.of(Kind.START_REFUSED), toasts().stream().map(Notification::kind).toList());
        assertEquals(TITLE, toasts().getFirst().title());
    }

    @ParameterizedTest
    @EnumSource(Route.class)
    void aStart_aSecondClick_andAStartThatWaits_raiseNone(Route route) throws Exception {
        ScriptRunner runner = stuckAfterStop();
        click(route);
        assertTrue(runner.isStartWaiting());

        runner.cancelWaitingStart();
        endHeldRun(runner);
        click(route);
        assertTrue(runner.isRunning());
        click(route);

        assertEquals(List.of(), toasts());
        assertEquals("", said());
    }

    private void closeClient() {
        when(conn.getPipe().isOpen()).thenReturn(false);
    }

    /** What auto-start, a reload, a queued start and a script that starts another all do. */
    @Test
    void aRefusedStartNobodyClicked_raisesNone() throws Exception {
        ScriptRunner runner = cutOff();
        assertEquals(new StartOutcome.CutOff(), runner.requestStart());
        assertEquals(new StartOutcome.CutOff(), runtime.startScript(held));
        runner.dispose();
        assertEquals(new StartOutcome.CutOff(), runner.requestStart());

        assertEquals(List.of(), toasts());
    }

    @Test
    void aRefusedStartOfAnUnloadedCopyNobodyClicked_raisesNone() throws Exception {
        ScriptRunner runner = beingUnloaded();

        assertEquals(new StartOutcome.Removed(true), runner.requestStart());

        assertEquals(List.of(), toasts());
    }

    @ParameterizedTest
    @EnumSource(Route.class)
    void withThatNotificationSwitchedOff_raisesNone(Route route) throws Exception {
        settings.set(SettingKeys.notifyEnabled(NotificationKind.SCRIPT_CRASH), false);
        cutOff();

        click(route);

        assertEquals(List.of(), toasts());
    }
}
