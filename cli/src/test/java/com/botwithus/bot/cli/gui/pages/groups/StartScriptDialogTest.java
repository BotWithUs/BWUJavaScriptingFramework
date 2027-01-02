package com.botwithus.bot.cli.gui.pages.groups;

import com.botwithus.bot.api.ScriptCategory;
import com.botwithus.bot.cli.groups.ClientGroup;
import com.botwithus.bot.cli.gui.usermode.board.ScriptEntry;
import com.botwithus.bot.cli.gui.usermode.board.ScriptInfo;

import imgui.ImGui;
import imgui.flag.ImGuiKey;
import imgui.flag.ImGuiPopupFlags;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * Which script the Start script dialog starts when its list changes while it is
 * open, or when an arrow key and Enter arrive in one frame: the one it showed as
 * highlighted, or none. The real dialog, drawn headless and worked with the keyboard.
 */
class StartScriptDialogTest {

    private static final String COOK = "Cook";
    private static final String FIXER = "Fixer";
    private static final String MINER = "Miner";
    private static final String SMITH = "Smith";

    private final GroupsModel model = mock(GroupsModel.class);
    private final ClientGroup group = GroupFixtures.group("Woodcutters", GroupFixtures.OAK);
    private GroupsSnapshot snapshot = running();
    private HeadlessImGui imgui;
    private StartScriptDialog dialog;
    private List<ScriptEntry> catalog = List.of();

    @BeforeEach
    void openTheDialog() {
        imgui = new HeadlessImGui();
        dialog = new StartScriptDialog(new GroupWidgets(imgui.controls()), model);
        dialog.open(group.id());
    }

    @AfterEach
    void closeImGui() {
        imgui.close();
    }

    @Test
    void aScriptListedAboveTheHighlightedOne_doesNotTakeItsPlace() {
        show(COOK);

        list(MINER, COOK);
        press(ImGuiKey.Enter);

        verifyStarted(COOK);
    }

    @Test
    void aScriptPickedWithTheKeys_staysPickedWhenTheListChanges() {
        show(COOK, MINER);
        press(ImGuiKey.DownArrow);

        show(SMITH, COOK, MINER);
        press(ImGuiKey.Enter);

        verifyStarted(MINER);
    }

    @Test
    void whenTheHighlightedScriptGoes_enterStartsNothing_untilAnotherIsPicked() {
        show(COOK, MINER);

        show(MINER);
        press(ImGuiKey.Enter);
        verifyNothingStarted();

        press(ImGuiKey.DownArrow);
        press(ImGuiKey.Enter);
        verifyStarted(MINER);
    }

    @Test
    void whenTheHighlightedScriptComesBack_enterInThatFrameStartsNothing() {
        show(COOK, MINER);
        show(MINER);

        list(COOK, MINER);
        press(ImGuiKey.Enter);
        verifyNothingStarted();

        press(ImGuiKey.Enter);
        verifyStarted(COOK);
    }

    @Test
    void whenTheSearchHidesTheHighlightedScript_theFirstMatchIsHighlighted() {
        show(COOK, MINER, SMITH);

        type("mi");
        press(ImGuiKey.Enter);

        verifyStarted(MINER);
    }

    @Test
    void whenTheSearchStillMatchesTheHighlightedScript_itStaysHighlighted() {
        show(COOK, MINER, SMITH);
        press(ImGuiKey.DownArrow);
        press(ImGuiKey.DownArrow);

        type("i");
        press(ImGuiKey.Enter);

        verifyStarted(SMITH);
    }

    @Test
    void whenALoadAddsTheFirstMatch_itIsHighlighted_andEnterStartsItOnceShown() {
        show(COOK);
        type("mi");

        list(COOK, MINER);
        press(ImGuiKey.Enter);
        verifyNothingStarted();

        press(ImGuiKey.Enter);
        verifyStarted(MINER);
    }

    @Test
    void whenALoadTakesTheSearchedScriptAway_anotherMatchIsNotHighlighted() {
        show(COOK, MINER);
        type("mi");

        show(COOK);
        show(COOK, SMITH);
        press(ImGuiKey.Enter);

        verifyNothingStarted();
    }

    @Test
    void enterInTheFrameTheSearchMovesTheHighlight_startsNothing() {
        show(COOK, MINER);

        // ImGui hands over the letter in one frame and the key in the next, which is the first to be filtered.
        ImGui.getIO().addInputCharacter('m');
        frame();
        press(ImGuiKey.Enter);

        verifyNothingStarted();
    }

    @Test
    void twoScriptsOfOneName_areBothReachable_andTheSecondStaysHighlighted() {
        show(COOK, COOK, MINER);
        press(ImGuiKey.DownArrow);

        show(SMITH, COOK, COOK, MINER);
        press(ImGuiKey.DownArrow);
        press(ImGuiKey.Enter);

        verifyStarted(MINER);
    }

    @Test
    void whenOneOfTwoScriptsOfOneNameGoes_theOtherIsHighlighted() {
        show(COOK, COOK, MINER);
        press(ImGuiKey.DownArrow);

        show(MINER, COOK);
        press(ImGuiKey.Enter);

        verifyStarted(COOK);
    }

    @Test
    void scriptsThatArriveInAnEmptyDialog_areHighlightedFromTheFirst() {
        show();

        show(COOK, MINER);
        press(ImGuiKey.Enter);

        verifyStarted(COOK);
    }

    @Test
    void thePreviewsChoice_highlightsThatRow() {
        show(COOK, MINER, SMITH);

        dialog.choose(1, BusyChoice.SWITCH);
        frame();
        press(ImGuiKey.Enter);

        verifyStarted(MINER);
    }

    @ParameterizedTest
    @CsvSource({"0, Miner", "1, Smith", "2, Smith"})
    void downAndEnterInOneFrame_startTheScriptBelow(int row, String started) {
        assertArrowAndEnterStart(ImGuiKey.DownArrow, row, started);
    }

    @ParameterizedTest
    @CsvSource({"2, Miner", "1, Cook", "0, Cook"})
    void upAndEnterInOneFrame_startTheScriptAbove(int row, String started) {
        assertArrowAndEnterStart(ImGuiKey.UpArrow, row, started);
    }

    private void assertArrowAndEnterStart(int arrow, int row, String started) {
        show(COOK, MINER, SMITH);
        for (int i = 0; i < row; i++) {
            press(ImGuiKey.DownArrow);
        }

        press(arrow, ImGuiKey.Enter);

        verifyStarted(started);
    }

    @Test
    void downAndEnterInOneFrame_inAFilteredList_startTheNextMatch() {
        show(COOK, MINER, SMITH);
        type("mi");

        press(ImGuiKey.DownArrow, ImGuiKey.Enter);

        verifyStarted(SMITH);
    }

    @ParameterizedTest
    @ValueSource(ints = {ImGuiKey.DownArrow, ImGuiKey.UpArrow})
    void arrowAndEnterInOneFrame_inAnEmptyList_startNothing(int arrow) {
        show(COOK, MINER);
        type("x");

        press(arrow, ImGuiKey.Enter);
        verifyNothingStarted();

        show(COOK, MINER, FIXER);
        press(ImGuiKey.Enter);
        verifyStarted(FIXER);
    }

    @Test
    void downAndEnterInOneFrame_ontoAScriptThatCannotStart_startNothing() {
        snapshot = running(MINER);
        show(COOK, MINER, SMITH);

        press(ImGuiKey.DownArrow, ImGuiKey.Enter);

        verifyNothingStarted();
        assertTrue(ImGui.isPopupOpen("", ImGuiPopupFlags.AnyPopup), "the dialog stays open");
    }

    @Test
    void downAndEnterInOneFrame_fromAScriptThatCannotStart_startTheOneBelow() {
        snapshot = running(COOK);
        show(COOK, MINER);

        press(ImGuiKey.DownArrow, ImGuiKey.Enter);

        verifyStarted(MINER);
    }

    @ParameterizedTest
    @ValueSource(ints = {ImGuiKey.Enter, ImGuiKey.KeypadEnter})
    void downAndEnterInTheFrameTheDialogOpens_startNothing_andTheNextEnterStarts(int enter) {
        list(COOK, MINER);

        press(ImGuiKey.DownArrow, enter);
        verifyNothingStarted();

        press(enter);
        verifyStarted(MINER);
    }

    @Test
    void downAndEnterInTheFrameTheHighlightedScriptGoes_startNothing() {
        show(COOK, MINER);

        list(MINER);
        press(ImGuiKey.DownArrow, ImGuiKey.Enter);
        verifyNothingStarted();

        press(ImGuiKey.Enter);
        verifyStarted(MINER);
    }

    /** One connected client, running {@code scripts}. */
    private GroupsSnapshot running(String... scripts) {
        ScriptFact[] facts = Arrays.stream(scripts)
                .map(name -> GroupFixtures.fact(name, ScriptState.RUNNING))
                .toArray(ScriptFact[]::new);
        return GroupFixtures.snapshot(List.of(group), GroupFixtures.connected(GroupFixtures.OAK, "Oakheart", facts));
    }

    /** What the dialog lists from the next frame on. */
    private void list(String... names) {
        List<ScriptEntry> entries = new ArrayList<>();
        for (String name : names) {
            entries.add(new ScriptEntry(entries.size(),
                    new ScriptInfo(name, "", "1.0", ScriptCategory.UNCATEGORIZED, "", 0, false)));
        }
        catalog = entries;
    }

    /** Lists {@code names} and draws them. */
    private void show(String... names) {
        list(names);
        frame();
        frame();
    }

    private void frame() {
        imgui.frame(() -> dialog.render(snapshot, catalog));
    }

    /** Presses {@code keys}, in that order, in the next frame and lets them go in the one after. */
    private void press(int... keys) {
        for (int key : keys) {
            ImGui.getIO().addKeyEvent(key, true);
        }
        frame();
        for (int key : keys) {
            ImGui.getIO().addKeyEvent(key, false);
        }
        frame();
    }

    private void type(String text) {
        for (char c : text.toCharArray()) {
            ImGui.getIO().addInputCharacter(c);
            frame();
        }
        frame();
    }

    private void verifyStarted(String script) {
        verify(model).startScript(group.id(), script, BusyChoice.SWITCH);
    }

    private void verifyNothingStarted() {
        verify(model, never()).startScript(any(), any(), any());
    }
}
