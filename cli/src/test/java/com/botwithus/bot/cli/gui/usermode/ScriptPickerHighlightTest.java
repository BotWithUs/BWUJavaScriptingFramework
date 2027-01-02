package com.botwithus.bot.cli.gui.usermode;

import com.botwithus.bot.api.ScriptCategory;
import com.botwithus.bot.cli.gui.usermode.board.ScriptEntry;
import com.botwithus.bot.cli.gui.usermode.board.SubscriptionEntry;
import com.botwithus.bot.cli.gui.usermode.board.SubscriptionGroup;
import com.botwithus.bot.cli.gui.usermode.board.SubscriptionState;

import imgui.flag.ImGuiKey;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static com.botwithus.bot.cli.gui.usermode.PickerRig.NO_ROW;
import static com.botwithus.bot.cli.gui.usermode.PickerRig.installedCopy;
import static com.botwithus.bot.cli.gui.usermode.PickerRig.listed;
import static com.botwithus.bot.cli.gui.usermode.PickerRig.script;
import static com.botwithus.bot.cli.gui.usermode.PickerRig.subscription;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The script picker's highlight while subscriptions come and go, which they may do in
 * any frame. They are listed above the local scripts, in the order given here.
 */
class ScriptPickerHighlightTest {

    private static final SubscriptionGroup NO_SUBSCRIPTIONS = new SubscriptionGroup.Hidden();
    private static final int COOK = 0;
    private static final int FISHER = 1;
    private static final int MINER = 2;
    private static final List<ScriptEntry> SCRIPTS = List.of(script(COOK, "Cook", ScriptCategory.COMBAT, 0),
            script(FISHER, "Fisher", ScriptCategory.MINING, 0), script(MINER, "Miner", ScriptCategory.MINING, 0));
    private static final SubscriptionEntry ALPHA = subscription("a", "Alpha", new SubscriptionState.Installed());
    private static final SubscriptionEntry BETA = subscription("b", "Beta", new SubscriptionState.Installed());
    /** Half a second: past the delay after which a held key repeats. */
    private static final int HELD_FRAMES = 30;

    /** The ways to start the highlighted script. */
    private enum Start {
        ENTER, KEYPAD_ENTER, BUTTON;

        void on(PickerRig rig) {
            switch (this) {
                case ENTER -> rig.key(ImGuiKey.Enter);
                case KEYPAD_ENTER -> rig.key(ImGuiKey.KeypadEnter);
                case BUTTON -> {
                    rig.toStartButton();
                    rig.mouse().click();
                }
            }
        }
    }

    /** Opens the picker and takes the highlight down to {@code row}. */
    private static PickerRig open(SubscriptionGroup group, int row) {
        PickerRig rig = new PickerRig(SCRIPTS, group);
        rig.openAfterWait();
        for (int i = 0; i < row; i++) {
            rig.key(ImGuiKey.DownArrow);
        }
        assertEquals(row, rig.drawnHighlight());
        return rig;
    }

    private static void change(PickerRig rig, SubscriptionGroup group) {
        rig.show(group);
        rig.frames(1);
    }

    // ── Rows come and go around the highlighted one ────────────────────────

    @ParameterizedTest
    @EnumSource(Start.class)
    void unchangedList_startsTheHighlightedScript(Start start) {
        try (PickerRig rig = open(NO_SUBSCRIPTIONS, MINER)) {
            rig.frames(1);
            start.on(rig);
            assertEquals(List.of(script(MINER)), rig.started());
        }
    }

    @ParameterizedTest
    @EnumSource(Start.class)
    void rowsArrivingAbove_leaveTheHighlightOnItsScript(Start start) {
        try (PickerRig rig = open(NO_SUBSCRIPTIONS, MINER)) {
            change(rig, listed(ALPHA, BETA));
            assertEquals(2 + MINER, rig.drawnHighlight());
            start.on(rig);
            assertEquals(List.of(script(MINER)), rig.started());
        }
    }

    @ParameterizedTest
    @EnumSource(Start.class)
    void rowsLeavingAbove_leaveTheHighlightOnItsScript(Start start) {
        try (PickerRig rig = open(listed(ALPHA, BETA), 2 + COOK)) {
            change(rig, NO_SUBSCRIPTIONS);
            assertEquals(COOK, rig.drawnHighlight());
            start.on(rig);
            assertEquals(List.of(script(COOK)), rig.started());
        }
    }

    @Test
    void rowsArrivingAndLeavingBelow_leaveTheHighlightOnItsScript() {
        try (PickerRig rig = open(listed(ALPHA), 0)) {
            change(rig, listed(ALPHA, BETA));
            assertEquals(0, rig.drawnHighlight());
            change(rig, listed(ALPHA));
            assertEquals(0, rig.drawnHighlight());
            rig.key(ImGuiKey.Enter);
            assertEquals(List.of(subscription("a")), rig.started());
        }
    }

    @Test
    void enterInTheFrameRowsArrive_startsTheHighlightedScript() {
        try (PickerRig rig = open(NO_SUBSCRIPTIONS, MINER)) {
            rig.show(listed(ALPHA, BETA));
            rig.key(ImGuiKey.Enter);
            assertEquals(List.of(script(MINER)), rig.started());
        }
    }

    // ── The highlighted one goes ───────────────────────────────────────────

    @ParameterizedTest
    @EnumSource(Start.class)
    void highlightedRowLeaving_highlightsNothing_untilItComesBack(Start start) {
        try (PickerRig rig = open(listed(ALPHA, BETA), 1)) {
            change(rig, listed(ALPHA));
            assertEquals(NO_ROW, rig.drawnHighlight());
            start.on(rig);
            assertEquals(List.of(), rig.started());
            assertTrue(rig.isOpen());

            change(rig, listed(ALPHA, BETA));
            assertEquals(1, rig.drawnHighlight());
            start.on(rig);
            assertEquals(List.of(subscription("b")), rig.started());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {ImGuiKey.DownArrow, ImGuiKey.UpArrow})
    void arrowWithNothingHighlighted_goesToTheFirstRow(int arrow) {
        try (PickerRig rig = open(listed(ALPHA, BETA), 1)) {
            change(rig, listed(ALPHA));
            rig.key(arrow);
            assertEquals(0, rig.drawnHighlight());
            rig.key(ImGuiKey.Enter);
            assertEquals(List.of(subscription("a")), rig.started());
        }
    }

    @Test
    void downAndEnterInOneFrame_withNothingHighlighted_startTheFirstRow() {
        try (PickerRig rig = open(listed(ALPHA, BETA), 1)) {
            change(rig, listed(ALPHA));
            rig.keysInOneFrame(ImGuiKey.DownArrow, ImGuiKey.Enter);
            assertEquals(List.of(subscription("a")), rig.started());
        }
    }

    @Test
    void clickWithNothingHighlighted_highlightsTheRowUnderThePointer() {
        try (PickerRig rig = new PickerRig(SCRIPTS, NO_SUBSCRIPTIONS)) {
            rig.toRow(script(MINER));
            rig.show(listed(ALPHA));
            rig.openAfterWait();
            change(rig, NO_SUBSCRIPTIONS);
            assertEquals(NO_ROW, rig.drawnHighlight());
            rig.mouse().click();
            assertEquals(MINER, rig.drawnHighlight());
            change(rig, listed(ALPHA, BETA));
            rig.key(ImGuiKey.Enter);
            assertEquals(List.of(script(MINER)), rig.started());
        }
    }

    @Test
    void searchAfterAnEnterThatStartedNothing_startsAtTheFirstMatch() {
        try (PickerRig rig = open(listed(ALPHA, BETA), 1)) {
            change(rig, listed(ALPHA));
            rig.key(ImGuiKey.Enter);
            rig.type("er");
            assertEquals(0, rig.drawnHighlight());
            rig.key(ImGuiKey.Enter);
            assertEquals(List.of(script(FISHER)), rig.started());
        }
    }

    @Test
    void firstRowArrivingInTheFrameOfEnter_isNotStarted() {
        try (PickerRig rig = new PickerRig(List.of(), NO_SUBSCRIPTIONS)) {
            rig.openAfterWait();
            rig.show(listed(ALPHA));
            rig.key(ImGuiKey.Enter);
            assertEquals(List.of(), rig.started());
            assertEquals(0, rig.drawnHighlight());
            rig.key(ImGuiKey.Enter);
            assertEquals(List.of(subscription("a")), rig.started());
        }
    }

    // ── One script, two kinds of row ───────────────────────────────────────

    @Test
    void localScriptBecomingASubscriptionAndBack_keepsTheHighlight() {
        try (PickerRig rig = open(NO_SUBSCRIPTIONS, MINER)) {
            change(rig, listed(ALPHA, installedCopy("m", "Miner", MINER)));
            assertEquals(1, rig.drawnHighlight());
            change(rig, NO_SUBSCRIPTIONS);
            assertEquals(MINER, rig.drawnHighlight());
            rig.key(ImGuiKey.Enter);
            assertEquals(List.of(script(MINER)), rig.started());
        }
    }

    @Test
    void enterInTheFrameALocalScriptBecomesASubscription_startsThatSubscription() {
        try (PickerRig rig = open(NO_SUBSCRIPTIONS, MINER)) {
            rig.show(listed(ALPHA, installedCopy("m", "Miner", MINER)));
            rig.key(ImGuiKey.Enter);
            assertEquals(List.of(subscription("m")), rig.started());
        }
    }

    /** A reload of the scripts can give the key of one to another while the picker is open. */
    @Test
    void subscriptionWithTheHighlightedScriptsKeyButAnotherName_doesNotTakeTheHighlight() {
        try (PickerRig rig = open(NO_SUBSCRIPTIONS, MINER)) {
            change(rig, listed(installedCopy("a", "Alpha", MINER)));
            assertEquals(NO_ROW, rig.drawnHighlight());
            rig.key(ImGuiKey.Enter);
            assertEquals(List.of(), rig.started());
        }
    }

    // ── Search and category ────────────────────────────────────────────────

    @Test
    void search_startsAtTheFirstMatch_whenRowsArriveRightBeforeIt() {
        try (PickerRig rig = open(NO_SUBSCRIPTIONS, MINER)) {
            rig.show(listed(ALPHA, subscription("h", "Herder", new SubscriptionState.Installed())));
            rig.type("er");
            assertEquals(0, rig.drawnHighlight());
            rig.key(ImGuiKey.Enter);
            assertEquals(List.of(subscription("h")), rig.started());
        }
    }

    @Test
    void search_keepsItsFirstMatch_whenRowsArriveRightAfterIt() {
        try (PickerRig rig = open(NO_SUBSCRIPTIONS, MINER)) {
            rig.type("er");
            assertEquals(0, rig.drawnHighlight());
            change(rig, listed(ALPHA, subscription("h", "Herder", new SubscriptionState.Installed())));
            assertEquals(1, rig.drawnHighlight());
            rig.key(ImGuiKey.Enter);
            assertEquals(List.of(script(FISHER)), rig.started());
        }
    }

    @Test
    void category_startsAtItsFirstScript_whenTheHighlightedRowLeavesRightBeforeIt() {
        try (PickerRig rig = open(listed(ALPHA, BETA), 1)) {
            change(rig, NO_SUBSCRIPTIONS);
            assertEquals(NO_ROW, rig.drawnHighlight());
            rig.toPill("Mining", "All", "Combat");
            rig.mouse().click();
            assertEquals(0, rig.drawnHighlight());
            change(rig, listed(ALPHA, BETA));
            rig.key(ImGuiKey.Enter);
            assertEquals(List.of(script(FISHER)), rig.started());
        }
    }

    // ── The key that opened the picker, held down ──────────────────────────

    @Test
    void clickWhileTheOpeningEnterIsHeld_keepsTheKeyboardFromTheSearchBox() {
        try (PickerRig rig = new PickerRig(SCRIPTS, NO_SUBSCRIPTIONS)) {
            rig.open();
            rig.press(ImGuiKey.Enter);
            rig.frames(HELD_FRAMES);
            rig.toPill("Mining", "All", "Combat");
            rig.mouse().click();
            rig.frames(HELD_FRAMES);
            rig.type("miner");
            rig.key(ImGuiKey.Enter);
            rig.key(ImGuiKey.Enter);
            assertEquals(List.of(script(FISHER)), rig.started(), "the first of the category the user went to");
        }
    }
}
