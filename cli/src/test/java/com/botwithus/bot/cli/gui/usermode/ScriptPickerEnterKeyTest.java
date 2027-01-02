package com.botwithus.bot.cli.gui.usermode;

import com.botwithus.bot.cli.gui.usermode.board.ScriptEntry;
import com.botwithus.bot.cli.gui.usermode.board.SubscriptionGroup;
import com.botwithus.bot.cli.gui.usermode.board.SubscriptionState;

import imgui.flag.ImGuiKey;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static com.botwithus.bot.cli.gui.usermode.PickerRig.listed;
import static com.botwithus.bot.cli.gui.usermode.PickerRig.script;
import static com.botwithus.bot.cli.gui.usermode.PickerRig.subscription;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Enter in the script picker, pressed in the same frame as an arrow key or as the
 * picker opening. A slow frame gathers keys that were pressed one after the other.
 */
class ScriptPickerEnterKeyTest {

    private static final SubscriptionGroup NO_SUBSCRIPTIONS = new SubscriptionGroup.Hidden();
    private static final SubscriptionState INSTALLED = new SubscriptionState.Installed();
    private static final int COOK = 0;
    private static final int FISHER = 1;
    private static final int MINER = 2;
    /** In the picker each script's row number is its key. */
    private static final List<ScriptEntry> SCRIPTS =
            List.of(script(COOK, "Cook"), script(FISHER, "Fisher"), script(MINER, "Miner"));

    private static PickerRig open(SubscriptionGroup group) {
        PickerRig rig = new PickerRig(SCRIPTS, group);
        rig.openAfterWait();
        return rig;
    }

    @ParameterizedTest
    @CsvSource({"0, 1", "1, 2", "2, 2"})
    void downAndEnterInOneFrame_startTheRowBelow(int row, int started) {
        assertArrowAndEnterStart(ImGuiKey.DownArrow, row, started);
    }

    @ParameterizedTest
    @CsvSource({"2, 1", "1, 0", "0, 0"})
    void upAndEnterInOneFrame_startTheRowAbove(int row, int started) {
        assertArrowAndEnterStart(ImGuiKey.UpArrow, row, started);
    }

    private static void assertArrowAndEnterStart(int arrow, int row, int started) {
        try (PickerRig rig = open(NO_SUBSCRIPTIONS)) {
            for (int i = 0; i < row; i++) {
                rig.key(ImGuiKey.DownArrow);
            }
            rig.keysInOneFrame(arrow, ImGuiKey.Enter);
            assertEquals(List.of(script(started)), rig.started());
            assertFalse(rig.isOpen());
        }
    }

    @Test
    void downAndEnterInOneFrame_inAFilteredList_startTheNextMatch() {
        try (PickerRig rig = open(NO_SUBSCRIPTIONS)) {
            rig.type("er");
            rig.keysInOneFrame(ImGuiKey.DownArrow, ImGuiKey.Enter);
            assertEquals(List.of(script(MINER)), rig.started(), "the second of Fisher and Miner");
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {ImGuiKey.DownArrow, ImGuiKey.UpArrow})
    void arrowAndEnterInOneFrame_inAnEmptyList_startNothing(int arrow) {
        try (PickerRig rig = open(NO_SUBSCRIPTIONS)) {
            rig.search("no such script");
            rig.keysInOneFrame(arrow, ImGuiKey.Enter);
            assertEquals(List.of(), rig.started());
            rig.search("");
            rig.key(ImGuiKey.Enter);
            assertEquals(List.of(script(COOK)), rig.started());
        }
    }

    @Test
    void downAndEnterInOneFrame_ontoASubscription_startIt() {
        try (PickerRig rig = open(listed(subscription("a", "Alpha", INSTALLED), subscription("b", "Beta", INSTALLED)))) {
            rig.keysInOneFrame(ImGuiKey.DownArrow, ImGuiKey.Enter);
            assertEquals(List.of(subscription("b")), rig.started());
        }
    }

    @Test
    void downAndEnterInOneFrame_ontoASubscriptionBeingInstalled_startNothing() {
        try (PickerRig rig = open(listed(subscription("a", "Alpha", INSTALLED),
                subscription("b", "Beta", new SubscriptionState.Installing())))) {
            rig.keysInOneFrame(ImGuiKey.DownArrow, ImGuiKey.Enter);
            assertEquals(List.of(), rig.started());
            assertTrue(rig.isOpen());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {ImGuiKey.Enter, ImGuiKey.KeypadEnter})
    void enterInTheFrameThePickerOpens_startsNothing_andTheNextEnterStarts(int key) {
        try (PickerRig rig = new PickerRig(SCRIPTS, NO_SUBSCRIPTIONS)) {
            rig.open();
            rig.key(key);
            assertEquals(List.of(), rig.started());
            assertTrue(rig.isOpen());
            rig.key(key);
            assertEquals(List.of(script(COOK)), rig.started());
        }
    }
}
