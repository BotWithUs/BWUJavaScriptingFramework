package com.botwithus.bot.cli.gui.usermode;

import com.botwithus.bot.api.ScriptCategory;
import com.botwithus.bot.cli.gui.usermode.board.ScriptEntry;
import com.botwithus.bot.cli.gui.usermode.board.SubscriptionGroup;

import imgui.ImGui;
import imgui.flag.ImGuiKey;
import imgui.flag.ImGuiMouseButton;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static com.botwithus.bot.cli.gui.usermode.PickerRig.script;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Typing in the script picker right after a click on a category, without a click on the search box. */
class ScriptPickerTypingAfterClickTest {

    private static final int COOK = 0;
    private static final int FISHER = 1;
    private static final int MINER = 2;
    private static final int IRON_MINER = 3;
    private static final List<ScriptEntry> SCRIPTS = List.of(script(COOK, "Cook", ScriptCategory.COMBAT, 0),
            script(FISHER, "Fisher", ScriptCategory.MINING, 0), script(MINER, "Miner", ScriptCategory.MINING, 0),
            script(IRON_MINER, "Iron miner", ScriptCategory.MINING, 0));
    /** The frames a click takes to give the search box the keyboard. */
    private static final int FOCUS_FRAMES = 2;

    private static PickerRig open() {
        PickerRig rig = new PickerRig(SCRIPTS, new SubscriptionGroup.Hidden());
        rig.openAfterWait();
        return rig;
    }

    private static void clickMining(PickerRig rig) {
        rig.toPill("Mining", "All", "Combat");
        click(rig);
    }

    private static void click(PickerRig rig) {
        rig.mouse().press(ImGuiMouseButton.Left);
        rig.mouse().release(ImGuiMouseButton.Left);
        rig.frames(FOCUS_FRAMES);
    }

    private static void assertEnterStarts(PickerRig rig, int key, int expected) {
        rig.key(key);
        assertEquals(List.of(script(expected)), rig.started());
    }

    @ParameterizedTest
    @ValueSource(ints = {ImGuiKey.Enter, ImGuiKey.KeypadEnter})
    void typing_withNoClick_startsTheScriptTyped(int key) {
        try (PickerRig rig = open()) {
            rig.type("miner");
            assertEnterStarts(rig, key, MINER);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {ImGuiKey.Enter, ImGuiKey.KeypadEnter})
    void typing_afterACategory_startsTheScriptTyped(int key) {
        try (PickerRig rig = open()) {
            clickMining(rig);
            rig.type("miner");
            assertEnterStarts(rig, key, MINER);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {ImGuiKey.Enter, ImGuiKey.KeypadEnter})
    void enter_afterACategory_startsItsFirstScript(int key) {
        try (PickerRig rig = open()) {
            clickMining(rig);
            assertEquals(0, rig.drawnHighlight());
            assertEnterStarts(rig, key, FISHER);
        }
    }

    @Test
    void typing_afterACategoryAndBackToAll_startsTheScriptTyped() {
        try (PickerRig rig = open()) {
            clickMining(rig);
            rig.toPill("All");
            click(rig);
            rig.type("miner");
            assertEnterStarts(rig, ImGuiKey.Enter, MINER);
        }
    }

    @Test
    void typing_afterACategory_addsToTheTextAlreadyThere() {
        try (PickerRig rig = open()) {
            rig.type("min");
            clickMining(rig);
            rig.type("er");
            assertEnterStarts(rig, ImGuiKey.Enter, MINER);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {30, 60, 144})
    void typing_twoFramesAfterACategory_losesNoLetter(int framesPerSecond) {
        try (PickerRig rig = open()) {
            ImGui.getIO().setDeltaTime(1f / framesPerSecond);
            clickMining(rig);
            for (String letter : List.of("m", "i", "n", "e", "r")) {
                ImGui.getIO().addInputCharactersUTF8(letter);
                rig.frames(1);
            }
            assertEnterStarts(rig, ImGuiKey.Enter, MINER);
        }
    }

    /** The second press comes before, while and after the search box takes the keyboard. */
    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2})
    void typing_afterADoubleClickOnACategory_startsTheScriptTyped(int framesBetween) {
        try (PickerRig rig = open()) {
            rig.toPill("Mining", "All", "Combat");
            rig.mouse().press(ImGuiMouseButton.Left);
            rig.mouse().release(ImGuiMouseButton.Left);
            rig.frames(framesBetween);
            click(rig);
            rig.type("miner");
            assertEnterStarts(rig, ImGuiKey.Enter, MINER);
        }
    }

    // ── Text selected with the mouse ───────────────────────────────────────

    @Test
    void typing_overTextSelectedByADrag_replacesJustThat() {
        try (PickerRig rig = open()) {
            clickMining(rig);
            rig.type("minxx");
            rig.toSearchText("minxx");
            rig.mouse().press(ImGuiMouseButton.Left);
            rig.toSearchText("min");
            rig.mouse().release(ImGuiMouseButton.Left);
            rig.frames(FOCUS_FRAMES);
            rig.type("er");
            assertEnterStarts(rig, ImGuiKey.Enter, MINER);
        }
    }

    @Test
    void typing_overAWordSelectedByADoubleClick_replacesJustThat() {
        try (PickerRig rig = open()) {
            clickMining(rig);
            rig.type("iron xx");
            rig.toSearchText("iron x");
            rig.doubleClick();
            rig.frames(FOCUS_FRAMES);
            rig.type("miner");
            assertEnterStarts(rig, ImGuiKey.Enter, IRON_MINER);
        }
    }
}
