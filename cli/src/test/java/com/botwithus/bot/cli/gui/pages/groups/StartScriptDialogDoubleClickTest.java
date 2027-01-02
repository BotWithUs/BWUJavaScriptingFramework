package com.botwithus.bot.cli.gui.pages.groups;

import com.botwithus.bot.api.ScriptCategory;
import com.botwithus.bot.cli.groups.ClientGroup;
import com.botwithus.bot.cli.gui.usermode.board.ScriptEntry;
import com.botwithus.bot.cli.gui.usermode.board.ScriptInfo;

import imgui.ImGui;
import imgui.flag.ImGuiKey;
import imgui.flag.ImGuiMouseButton;
import imgui.flag.ImGuiPopupFlags;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * What the mouse starts in the Start script dialog: a double click on one script
 * starts that script, and nothing else does. The real dialog, drawn headless over a
 * page that is one large button, and worked with real mouse events.
 *
 * <p>ImGui tells a double click by time and distance alone, so the tests in which
 * nothing may start also check that ImGui did report one.</p>
 */
class StartScriptDialogDoubleClickTest {

    private static final String COOK = "Cook";
    private static final String MINER = "Miner";
    private static final String SMITH = "Smith";
    private static final float PAGE_WIDTH = 1000f;
    private static final float PAGE_HEIGHT = 700f;
    /** Close enough to a row's edge that a click on each side of it still makes a double click. */
    private static final float NEAR = 2f;
    private static final int LONG_LIST = 30;

    private final GroupsModel model = mock(GroupsModel.class);
    private final ClientGroup group = GroupFixtures.group("Woodcutters", GroupFixtures.OAK);
    private GroupsSnapshot snapshot = running();
    private HeadlessImGui imgui;
    private StartDialogMouse mouse;
    private StartScriptDialog dialog;
    private List<ScriptEntry> catalog = List.of();
    private int pageClicks;
    private Runnable onPageClick = () -> { };

    @BeforeEach
    void openTheDialog() {
        imgui = new HeadlessImGui();
        mouse = new StartDialogMouse(imgui.controls(), this::frame);
        dialog = new StartScriptDialog(new GroupWidgets(imgui.controls()), model);
        dialog.open(group.id());
    }

    @AfterEach
    void closeImGui() {
        imgui.close();
    }

    @Test
    void aSingleClick_highlightsTheScript_andEnterThenStartsIt() {
        show(COOK, MINER, SMITH);
        mouse.toRow(1);

        mouse.click();
        mouse.waitOutDoubleClick();
        verifyNothingStarted();

        press(ImGuiKey.Enter);
        verifyStarted(MINER);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2})
    void aDoubleClick_startsTheScript_andClosesTheDialog(int row) {
        show(COOK, MINER, SMITH);
        mouse.toRow(row);

        mouse.click();
        mouse.click();

        assertEquals(1, mouse.doubleClicks(), "double clicks ImGui reported");
        verifyStarted(List.of(COOK, MINER, SMITH).get(row));
        assertFalse(isDialogOpen(), "the dialog closes");
    }

    @Test
    void aDoubleClick_startsWithTheChoiceShownForABusyClient() {
        snapshot = running(SMITH);
        show(COOK, MINER);
        dialog.choose(0, BusyChoice.ALSO_START);
        frame();
        mouse.toRow(1);

        mouse.click();
        mouse.click();

        verify(model).startScript(group.id(), MINER, BusyChoice.ALSO_START);
    }

    @Test
    void twoSlowClicks_startNothing() {
        show(COOK, MINER);
        mouse.toRow(0);

        mouse.click();
        mouse.waitOutDoubleClick();
        mouse.click();

        assertEquals(0, mouse.doubleClicks());
        verifyNothingStarted();
    }

    @ParameterizedTest
    @ValueSource(ints = {ImGuiMouseButton.Right, ImGuiMouseButton.Middle})
    void aDoubleClickOfAnotherButton_startsNothing(int button) {
        show(COOK, MINER);
        mouse.toRow(0);
        mouse.click();
        mouse.waitOutDoubleClick();

        mouse.click(button);
        mouse.click(button);

        verifyNothingStarted();
        assertTrue(isDialogOpen());
    }

    @ParameterizedTest
    @ValueSource(floats = {-NEAR, NEAR})
    void twoClicksOnNeighbouringScripts_startNeither(float firstOffset) {
        show(COOK, MINER);

        mouse.toRowEdge(1, firstOffset);
        mouse.click();
        mouse.toRowEdge(1, -firstOffset);
        mouse.click();

        verifyDoubleClickStartedNothing();
    }

    @Test
    void whenAScriptListedAboveMovesTheClickedOneDown_theSecondClickStartsNothing() {
        show(COOK, MINER);
        mouse.toRow(0);
        mouse.click();

        list(SMITH, COOK, MINER);
        mouse.click();

        verifyDoubleClickStartedNothing();
    }

    @Test
    void whenTheClickedScriptGoes_theSecondClickStartsNothing() {
        show(COOK, MINER);
        mouse.toRow(0);
        mouse.click();

        list(MINER);
        mouse.click();

        verifyDoubleClickStartedNothing();
    }

    @Test
    void whenTheClickedScriptComesBackAtTheSecondClick_itStartsNothing() {
        show(COOK, MINER);
        mouse.toRow(0);
        mouse.click();
        list(MINER);
        frame();

        list(COOK, MINER);
        mouse.click();

        verifyDoubleClickStartedNothing();
    }

    @Test
    void whenTheListChangesUnderTheFirstClick_theSecondStartsNothing() {
        show(COOK, MINER);
        mouse.toRow(0);
        mouse.press(ImGuiMouseButton.Left);

        list(SMITH, COOK, MINER);
        mouse.release(ImGuiMouseButton.Left);
        mouse.click();

        verifyDoubleClickStartedNothing();
    }

    @Test
    void whenTheListScrollsBetweenTheClicks_theSecondStartsNothing() {
        show(IntStream.range(0, LONG_LIST).mapToObj(i -> "Script " + i).toArray(String[]::new));
        mouse.toRow(1);
        mouse.click();

        ImGui.getIO().addMouseWheelEvent(0f, -1f);
        frame();
        mouse.click();

        verifyDoubleClickStartedNothing();
        press(ImGuiKey.Enter);
        ArgumentCaptor<String> started = ArgumentCaptor.forClass(String.class);
        verify(model).startScript(eq(group.id()), started.capture(), any());
        assertNotEquals("Script 1", started.getValue(), "another script is under the pointer");
    }

    @Test
    void whenTheKeysMoveTheHighlightBetweenTheClicks_theSecondStartsNothing() {
        show(COOK, MINER);
        mouse.toRow(0);
        mouse.click();

        press(ImGuiKey.DownArrow);
        mouse.click();

        verifyDoubleClickStartedNothing();
    }

    @Test
    void whenAKeyMovesTheHighlightInTheFrameOfTheSecondPress_itStartsNothing() {
        show(COOK, MINER);
        mouse.toRow(0);
        mouse.click();

        ImGui.getIO().addKeyEvent(ImGuiKey.DownArrow, true);
        mouse.click();

        verifyDoubleClickStartedNothing();
    }

    @Test
    void aFirstClickAboveTheList_andASecondOnTheHighlightedScript_startNothing() {
        show(COOK, MINER);
        mouse.toRow(0);
        mouse.click();
        mouse.waitOutDoubleClick();

        mouse.toRowEdge(0, -NEAR);
        mouse.click();
        mouse.toRowEdge(0, NEAR);
        mouse.click();

        verifyDoubleClickStartedNothing();
    }

    @Test
    void aDoubleClickOnWhatOpensTheDialog_startsNothing() {
        show(COOK, MINER);
        press(ImGuiKey.Escape);
        onPageClick = () -> dialog.open(group.id());
        mouse.toRow(0);

        mouse.click();
        mouse.click();

        assertEquals(1, pageClicks, "the first click opened the dialog");
        verifyDoubleClickStartedNothing();
    }

    @Test
    void aDoubleClickOnWhatOpensTheDialog_startsNothing_whenTheScriptWasClickedTheLastTime() {
        show(COOK, MINER);
        mouse.toRow(0);
        mouse.click();
        press(ImGuiKey.Escape);
        mouse.waitOutDoubleClick();
        onPageClick = () -> dialog.open(group.id());

        mouse.click();
        mouse.click();

        assertEquals(1, pageClicks, "the first click opened the dialog");
        verifyDoubleClickStartedNothing();
    }

    @Test
    void fourFastClicks_startOnce_evenWhenTheThirdOpensTheDialogAgain() {
        show(COOK, MINER);
        onPageClick = () -> dialog.open(group.id());
        mouse.toRow(0);

        mouse.click();
        mouse.click();
        mouse.click();
        mouse.click();

        verifyStarted(COOK);
        assertEquals(1, pageClicks, "the third click opened the dialog again");
        assertTrue(isDialogOpen());
    }

    @Test
    void theReleaseAfterTheSecondPress_clicksNothingOnThePage() {
        show(COOK, MINER);
        mouse.toRow(0);
        mouse.click();

        mouse.press(ImGuiMouseButton.Left);
        verifyStarted(COOK);
        mouse.release(ImGuiMouseButton.Left);
        frame();
        assertEquals(0, pageClicks);

        mouse.click();
        assertEquals(1, pageClicks, "a click of its own does reach the page");
    }

    @Test
    void whenThePlanCannotStart_aDoubleClickStartsNothing_andTheDialogStays() {
        snapshot = running(COOK);
        show(COOK, MINER);
        mouse.toRow(0);

        mouse.click();
        mouse.click();
        mouse.click();

        verifyDoubleClickStartedNothing();
        press(ImGuiKey.DownArrow);
        press(ImGuiKey.Enter);
        verifyStarted(MINER);
    }

    /** One connected client, running {@code scripts}. */
    private GroupsSnapshot running(String... scripts) {
        ScriptFact[] facts = List.of(scripts).stream()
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
        imgui.frame(() -> {
            mouse.watch();
            if (ImGui.invisibleButton("page", PAGE_WIDTH, PAGE_HEIGHT)) {
                pageClicks++;
                onPageClick.run();
            }
            dialog.render(snapshot, catalog);
        });
    }

    /** Presses {@code key} in the next frame and lets it go in the one after. */
    private void press(int key) {
        ImGui.getIO().addKeyEvent(key, true);
        frame();
        ImGui.getIO().addKeyEvent(key, false);
        frame();
    }

    private static boolean isDialogOpen() {
        return ImGui.isPopupOpen("", ImGuiPopupFlags.AnyPopup);
    }

    private void verifyStarted(String script) {
        verify(model).startScript(group.id(), script, BusyChoice.SWITCH);
    }

    private void verifyNothingStarted() {
        verify(model, never()).startScript(any(), any(), any());
    }

    private void verifyDoubleClickStartedNothing() {
        assertEquals(1, mouse.doubleClicks(), "double clicks ImGui reported");
        verifyNothingStarted();
        assertTrue(isDialogOpen(), "the dialog stays open");
    }
}
