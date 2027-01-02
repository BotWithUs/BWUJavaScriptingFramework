package com.botwithus.bot.cli.gui.usermode;

import com.botwithus.bot.api.ScriptCategory;
import com.botwithus.bot.cli.gui.usermode.board.ScriptEntry;
import com.botwithus.bot.cli.gui.usermode.board.SubscriptionEntry;
import com.botwithus.bot.cli.gui.usermode.board.SubscriptionGroup;
import com.botwithus.bot.cli.gui.usermode.board.SubscriptionState;

import imgui.ImGui;
import imgui.flag.ImGuiKey;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;

import static com.botwithus.bot.cli.gui.usermode.PickerRig.NO_ROW;
import static com.botwithus.bot.cli.gui.usermode.PickerRig.installedCopy;
import static com.botwithus.bot.cli.gui.usermode.PickerRig.listed;
import static com.botwithus.bot.cli.gui.usermode.PickerRig.script;
import static com.botwithus.bot.cli.gui.usermode.PickerRig.subscription;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
    private static final List<ScriptEntry> WITH_SETTINGS = List.of(script(COOK, "Cook", ScriptCategory.COMBAT, 1),
            script(FISHER, "Fisher", ScriptCategory.MINING, 1), script(MINER, "Miner", ScriptCategory.MINING, 1));
    private static final SubscriptionEntry ALPHA = subscription("a", "Alpha", new SubscriptionState.Installed());
    private static final SubscriptionEntry BETA = subscription("b", "Beta", new SubscriptionState.Installed());
    /** Half a second: past the delay after which a held key repeats. */
    private static final int HELD_FRAMES = 30;
    private static final float HOLD_SECONDS = 0.6f;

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

    /** The subscription stands for the highlighted script, but only their names tell, and those differ. */
    @Test
    void subscriptionWithTheHighlightedScriptsKeyButAnotherName_doesNotTakeTheHighlight() {
        try (PickerRig rig = open(NO_SUBSCRIPTIONS, MINER)) {
            change(rig, listed(installedCopy("a", "Alpha", MINER, "Miner")));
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

    // ── What else shows the highlighted script ─────────────────────────────

    @Test
    void details_areShownOnlyWhileAScriptIsHighlighted() {
        try (PickerRig rig = open(listed(BETA), 0)) {
            change(rig, NO_SUBSCRIPTIONS);
            assertEquals(NO_ROW, rig.drawnHighlight());
            assertFalse(rig.isLocalDetailDrawn());
            rig.key(ImGuiKey.DownArrow);
            assertTrue(rig.isLocalDetailDrawn());
        }
    }

    @Test
    void startButtonPressedInTheFrameTheFirstRowArrives_startsNothing() {
        try (PickerRig rig = new PickerRig(List.of(), NO_SUBSCRIPTIONS)) {
            rig.openAfterWait();
            rig.toStartButton();
            rig.show(listed(ALPHA));
            rig.mouse().click();
            assertEquals(List.of(), rig.started());
            rig.mouse().click();
            assertEquals(List.of(subscription("a")), rig.started());
        }
    }

    // ── Rows that look alike ───────────────────────────────────────────────

    private static List<SubscriptionGroup> alike() {
        return List.of(listed(ALPHA, ALPHA),
                listed(installedCopy("a", "Miner", MINER), installedCopy("b", "Miner", MINER)));
    }

    @ParameterizedTest
    @MethodSource("alike")
    void arrows_getPastTwoRowsThatLookAlike(SubscriptionGroup group) {
        try (PickerRig rig = open(group, 0)) {
            for (int row : List.of(1, 2)) {
                rig.key(ImGuiKey.DownArrow);
                assertEquals(row, rig.drawnHighlight());
            }
            for (int row : List.of(1, 0)) {
                rig.key(ImGuiKey.UpArrow);
                assertEquals(row, rig.drawnHighlight());
            }
        }
    }

    @Test
    void click_onTheSecondOfTwoSubscriptionsWithOneLocalCopy_staysThere() {
        try (PickerRig rig = new PickerRig(SCRIPTS, alike().getLast())) {
            rig.toRow(subscription("b"));
            rig.openAfterWait();
            rig.mouse().click();
            rig.frames(1);
            assertEquals(1, rig.drawnHighlight());
        }
    }

    /** The subscription stays highlighted, not the local script it was before. */
    @Test
    void subscriptionThatLosesItsLocalCopy_keepsTheHighlight() {
        try (PickerRig rig = open(NO_SUBSCRIPTIONS, MINER)) {
            change(rig, listed(installedCopy("m", "Miner", MINER)));
            change(rig, listed(subscription("m", "Miner", new SubscriptionState.NotInstalled())));
            assertEquals(0, rig.drawnHighlight());
        }
    }

    // ── The search box after an Enter that leaves the picker open ──────────

    private static List<SubscriptionState> notReady() {
        return List.of(new SubscriptionState.NotInstalled(), new SubscriptionState.Installing());
    }

    @ParameterizedTest
    @MethodSource("notReady")
    void enterOnASubscriptionThatIsNotInstalled_leavesTheKeyboardWithTheSearchBox(SubscriptionState state) {
        for (int frames : List.of(1, HELD_FRAMES)) {
            try (PickerRig rig = open(listed(subscription("a", "Alpha", state)), 0)) {
                rig.press(ImGuiKey.Enter);
                rig.frames(frames);
                rig.release(ImGuiKey.Enter);
                change(rig, listed(subscription("a", "Alpha", new SubscriptionState.Failed("no"))));
                rig.type("miner");
                rig.key(ImGuiKey.Enter);
                assertEquals(script(MINER), rig.started().getLast());
            }
        }
    }

    @Test
    void enterHeldWithNoMatch_leavesTheKeyboardWithTheSearchBox() {
        try (PickerRig rig = open(NO_SUBSCRIPTIONS, 0)) {
            rig.type("#");
            rig.press(ImGuiKey.Enter);
            rig.frames(HELD_FRAMES);
            rig.release(ImGuiKey.Enter);
            rig.key(ImGuiKey.Backspace);
            rig.type("miner");
            rig.key(ImGuiKey.Enter);
            assertEquals(List.of(script(MINER)), rig.started());
        }
    }

    // ── The key that opened the picker, held down ──────────────────────────

    /** What can be clicked in the picker, and how to tell that one click did its work. */
    private enum Target {
        CATEGORY, ROW, REVIEW, START;

        void pointAt(PickerRig rig) {
            switch (this) {
                case CATEGORY -> rig.toPill("Mining", "All", "Combat");
                case ROW -> rig.toRow(script(MINER));
                case REVIEW -> rig.toReview();
                case START -> rig.toStartButton();
            }
        }

        boolean isDone(PickerRig rig, int startedBefore) {
            return switch (this) {
                case CATEGORY -> {
                    rig.key(ImGuiKey.Enter);
                    yield rig.started().getLast().equals(script(FISHER));
                }
                case ROW -> rig.drawnHighlight() == MINER;
                case REVIEW -> {
                    rig.key(ImGuiKey.Enter);
                    yield rig.picks().getLast().reviewSettings();
                }
                case START -> rig.started().size() == startedBefore + 1;
            };
        }
    }

    @ParameterizedTest
    @CsvSource({"CATEGORY, 30", "CATEGORY, 60", "CATEGORY, 144", "ROW, 30", "ROW, 60", "ROW, 144",
            "REVIEW, 30", "REVIEW, 60", "REVIEW, 144", "START, 30", "START, 60", "START, 144"})
    void firstClickWhileTheOpeningEnterIsHeld_works_inEveryFrame(Target target, int framesPerSecond) {
        try (PickerRig rig = new PickerRig(WITH_SETTINGS, NO_SUBSCRIPTIONS)) {
            target.pointAt(rig);
            ImGui.getIO().setDeltaTime(1f / framesPerSecond);
            List<Integer> lost = new ArrayList<>();
            for (int frame = 0; frame < framesPerSecond * HOLD_SECONDS; frame++) {
                int before = rig.started().size();
                rig.mouse().waitOutDoubleClick();
                rig.open();
                rig.press(ImGuiKey.Enter);
                rig.frames(1);
                if (target == Target.REVIEW) {
                    target.pointAt(rig);
                }
                rig.frames(frame);
                rig.mouse().click();
                rig.release(ImGuiKey.Enter);
                if (!target.isDone(rig, before)) {
                    lost.add(frame);
                }
                if (rig.isOpen()) {
                    rig.key(ImGuiKey.Escape);
                }
            }
            assertEquals(List.of(), lost, "frames of the hold in which a click was lost");
        }
    }

    @Test
    void holdingEnter_leavesTheKeyRepeatAsItWas_alsoWhenThePickerCloses() {
        try (PickerRig rig = new PickerRig(SCRIPTS, NO_SUBSCRIPTIONS)) {
            float delay = ImGui.getIO().getKeyRepeatDelay();
            rig.open();
            rig.press(ImGuiKey.Enter);
            for (int i = 0; i < HELD_FRAMES; i++) {
                rig.frames(1);
                assertEquals(delay, ImGui.getIO().getKeyRepeatDelay());
            }
            rig.press(ImGuiKey.Escape);
            assertFalse(rig.isOpen());
            assertEquals(delay, ImGui.getIO().getKeyRepeatDelay());
            rig.release(ImGuiKey.Escape);
            rig.release(ImGuiKey.Enter);

            rig.openAfterWait();
            rig.press(ImGuiKey.Enter);
            assertFalse(rig.isOpen());
            assertEquals(delay, ImGui.getIO().getKeyRepeatDelay());
        }
    }

    @Test
    void arrowHeldTogetherWithEnter_stillRepeats() {
        try (PickerRig rig = new PickerRig(SCRIPTS, NO_SUBSCRIPTIONS)) {
            rig.open();
            rig.press(ImGuiKey.Enter);
            rig.press(ImGuiKey.DownArrow);
            rig.frames(HELD_FRAMES);
            assertEquals(MINER, rig.drawnHighlight());
        }
    }
}
