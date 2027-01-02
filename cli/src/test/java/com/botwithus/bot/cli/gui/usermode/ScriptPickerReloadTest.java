package com.botwithus.bot.cli.gui.usermode;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.ScriptCategory;
import com.botwithus.bot.api.ScriptContext;
import com.botwithus.bot.api.ScriptManifest;
import com.botwithus.bot.cli.CliContext;
import com.botwithus.bot.cli.gui.usermode.board.LiveClientBoard;
import com.botwithus.bot.cli.gui.usermode.board.ScriptEntry;
import com.botwithus.bot.cli.gui.usermode.board.SubscriptionGroup;
import com.botwithus.bot.core.sdn.InstalledScriptsLedger;
import com.botwithus.bot.core.sdn.SdnCatalogueEntry;
import com.botwithus.bot.core.sdn.SdnCatalogueRefresher;
import com.botwithus.bot.core.sdn.SdnCatalogueResult;
import com.botwithus.bot.core.sdn.SdnInstaller;

import imgui.flag.ImGuiKey;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.nio.file.Path;
import java.time.Clock;
import java.time.InstantSource;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;

import static com.botwithus.bot.cli.gui.usermode.PickerRig.script;
import static com.botwithus.bot.cli.gui.usermode.PickerRig.subscription;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The scripts folder changes while the picker is open. Opening the picker reloads the
 * scripts, and the picker keeps the list it was opened with, so that list must go on
 * showing every script once. The real board loads the scripts and lists the subscription.
 */
class ScriptPickerReloadTest {

    private static final double MID_JITTER = 0.5;
    private static final String DEEP_MINER = "41";
    private static final int COOK = 0;
    private static final int MINER = 1;
    private static final int SMITH = 2;

    /** A script that does nothing. */
    private interface Idle extends BotScript {
        @Override default void onStart(ScriptContext ctx) { }
        @Override default int onLoop() { return -1; }
        @Override default void onStop() { }
    }

    @ScriptManifest(name = "Archer")
    private static final class Archer implements Idle { }

    @ScriptManifest(name = "Cook")
    private static final class Cook implements Idle { }

    /** The local copy of the subscription, which has another name in the store. */
    @ScriptManifest(name = "Miner", category = ScriptCategory.MINING)
    private static final class Miner implements Idle { }

    /** A script of the user's own with the same name, in a category that is listed earlier. */
    @ScriptManifest(name = "Miner", category = ScriptCategory.SKILLING)
    private static final class OwnMiner implements Idle { }

    @ScriptManifest(name = "Smith", category = ScriptCategory.MINING)
    private static final class Smith implements Idle { }

    /** What the folder held when the picker opened, what it holds after, and the rows to list all along. */
    private enum Change {
        NOTHING(List.of(new Cook(), new Miner(), new Smith()),
                List.of(new Cook(), new Miner(), new Smith()), script(COOK), script(SMITH)),
        SCRIPT_ADDED_BEFORE_THE_COPY(List.of(new Cook(), new Miner(), new Smith()),
                List.of(new Archer(), new Cook(), new Miner(), new Smith()), script(COOK), script(SMITH)),
        SCRIPT_REMOVED_BEFORE_THE_COPY(List.of(new Cook(), new Miner(), new Smith()),
                List.of(new Miner(), new Smith()), script(COOK), script(SMITH)),
        COPY_ADDED(List.of(new Cook(), new Smith()),
                List.of(new Miner(), new Cook(), new Smith()), script(0), script(1)),
        NOTHING_WITH_TWO_OF_ONE_NAME(List.of(new OwnMiner(), new Miner(), new Smith()),
                List.of(new OwnMiner(), new Miner(), new Smith()), script(0), script(2)),
        SCRIPTS_ADDED_WITH_TWO_OF_ONE_NAME(List.of(new Miner(), new OwnMiner()),
                List.of(new Archer(), new Cook(), new Miner(), new OwnMiner()), script(1));

        private final List<BotScript> before;
        private final List<BotScript> after;
        private final List<String> rows;

        Change(List<BotScript> before, List<BotScript> after, String... localRows) {
            this.before = before;
            this.after = after;
            this.rows = new ArrayList<>(List.of(subscription(DEEP_MINER)));
            rows.addAll(List.of(localRows));
        }
    }

    @TempDir
    Path home;

    private final Queue<Runnable> loads = new ArrayDeque<>();
    private final CliContext ctx = mock(CliContext.class);

    private LiveClientBoard boardWith(List<BotScript> scripts) {
        when(ctx.loadScripts()).thenReturn(scripts);
        SdnCatalogueEntry entry = new SdnCatalogueEntry(DEEP_MINER, "Deep Miner", "author", "me", "1.0", "2", "", "",
                Miner.class.getName(), false, true, true, false, null, null, null);
        SdnCatalogueRefresher store = new SdnCatalogueRefresher(
                () -> new SdnCatalogueResult.Delivered(List.of(entry), false), Runnable::run,
                InstantSource.system(), () -> MID_JITTER);
        store.requestNow();
        LiveClientBoard board = new LiveClientBoard(ctx, client -> { }, Clock.systemUTC(), store,
                new SdnInstaller(home, new InstalledScriptsLedger(home, InstantSource.system())), loads::add);
        finishLoad();
        return board;
    }

    private void finishLoad() {
        while (!loads.isEmpty()) {
            loads.remove().run();
        }
    }

    /** The open picker's list and the subscriptions around one reload that opening it queued. */
    private record Reload(List<ScriptEntry> opened, SubscriptionGroup before, SubscriptionGroup after) { }

    private Reload reload(Change change) {
        LiveClientBoard board = boardWith(change.before);
        List<ScriptEntry> opened = board.catalog();
        SubscriptionGroup before = board.subscriptions(PickerRig.CLIENT);
        when(ctx.loadScripts()).thenReturn(change.after);
        finishLoad();
        SubscriptionGroup after = board.subscriptions(PickerRig.CLIENT);
        List<ScriptEntry> reloaded = board.catalog();
        assertEquals(change.after.stream().map(ScriptPickerReloadTest::nameOf).toList(),
                reloaded.stream().map(entry -> entry.info().name()).toList(), "the scripts the board knows now");
        // Every load makes a new list, so this tells even when the folder did not change.
        assertNotSame(opened, reloaded, "opening the picker must reload the scripts");
        return new Reload(opened, before, after);
    }

    private static String nameOf(BotScript script) {
        return script.getClass().getAnnotation(ScriptManifest.class).name();
    }

    /** The rows a picker opened before the reload lists once {@code shown} is the group, each found by starting it. */
    private static List<String> rows(Reload reload, SubscriptionGroup shown) {
        List<String> rows = new ArrayList<>();
        while (true) {
            try (PickerRig rig = new PickerRig(reload.opened(), reload.before())) {
                rig.openAfterWait();
                rig.show(shown);
                rig.frames(1);
                for (int i = 0; i < rows.size(); i++) {
                    rig.key(ImGuiKey.DownArrow);
                }
                if (rig.drawnHighlight() != rows.size()) {
                    return rows;
                }
                rig.key(ImGuiKey.Enter);
                rows.addAll(rig.started());
            }
        }
    }

    @ParameterizedTest
    @EnumSource
    void everyScriptStaysListedOnce(Change change) {
        Reload reload = reload(change);
        assertEquals(change.rows, rows(reload, reload.before()), "before the reload");
        assertEquals(change.rows, rows(reload, reload.after()), "after the reload");
    }

    @Test
    void enterInTheFrameAReloadLands_startsTheHighlightedScript() {
        Reload reload = reload(Change.SCRIPT_ADDED_BEFORE_THE_COPY);
        try (PickerRig rig = new PickerRig(reload.opened(), reload.before())) {
            rig.openAfterWait();
            rig.key(ImGuiKey.DownArrow);
            rig.key(ImGuiKey.DownArrow);
            rig.show(reload.after());
            rig.key(ImGuiKey.Enter);
            assertEquals(List.of(script(SMITH)), rig.started());
        }
    }

    @Test
    void doubleClick_withAReloadBetweenItsClicks_startsTheClickedScript() {
        Reload reload = reload(Change.SCRIPT_ADDED_BEFORE_THE_COPY);
        try (PickerRig rig = new PickerRig(reload.opened(), reload.before())) {
            rig.toRow(script(SMITH));
            rig.openAfterWait();
            rig.mouse().click();
            rig.show(reload.after());
            rig.mouse().click();
            assertEquals(1, rig.mouse().doubleClicks());
            assertEquals(List.of(script(SMITH)), rig.started());
        }
    }
}
