package com.botwithus.bot.cli.gui.pages.groups;

import com.botwithus.bot.cli.groups.ClientGroup;
import com.botwithus.bot.cli.gui.Controls.Tone;
import com.botwithus.bot.cli.gui.HeadlessUi;
import com.botwithus.bot.cli.gui.Icons;
import com.botwithus.bot.cli.gui.TimedMouse;
import com.botwithus.bot.cli.gui.TimedMouse.Spot;
import com.botwithus.bot.cli.gui.pages.groups.GroupsPageState.Confirm;

import imgui.ImGui;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static com.botwithus.bot.cli.gui.TimedMouse.FAST;
import static com.botwithus.bot.cli.gui.TimedMouse.PAUSE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The Groups page asks before Stop all and Delete, and its confirm appears near the button that
 * asked: the rest of a double-click must not answer it. The real page, drawn headless and clicked.
 */
@Timeout(60)
class GroupsStopAllDoubleClickTest {

    private static final float PAGE_WIDTH = 1200f;

    private final ClientGroup woodcutters = GroupFixtures.group("Woodcutters", GroupFixtures.OAK);
    private final ClientGroup diviners = GroupFixtures.group("Diviners", GroupFixtures.WREN);
    private final GroupsModel model = mock(GroupsModel.class);
    private HeadlessUi screen;
    private GroupsPage page;
    private TimedMouse mouse;
    private float right;
    private float buttonsY;

    @BeforeEach
    void show() {
        showScripts(ScriptState.RUNNING);
        screen = new HeadlessUi(ui -> {
            page = new GroupsPage(ui, model);
            return page::render;
        });
        mouse = new TimedMouse(screen);
        page.show(woodcutters.id());
        screen.frame();
        right = PAGE_WIDTH - ImGui.getStyle().getWindowPaddingX() - u(5);
        buttonsY = ImGui.getStyle().getWindowPaddingY() + u(4) + screen.ui().m().controlHeight() * 0.5f;
    }

    @AfterEach
    void close() {
        screen.close();
    }

    private void showScripts(ScriptState state) {
        when(model.snapshot()).thenReturn(GroupFixtures.snapshot(List.of(woodcutters, diviners),
                GroupFixtures.connected(GroupFixtures.OAK, "Oak",
                        GroupFixtures.fact(GroupFixtures.WOODCUTTING, state)),
                GroupFixtures.connected(GroupFixtures.WREN, "Wren",
                        GroupFixtures.fact(GroupFixtures.DIVINATION, state))));
    }

    /** Within ImGui's double-click time, past it, and close to Windows' own. */
    @ParameterizedTest
    @ValueSource(floats = {0.1f, 0.25f, 0.35f, 0.48f})
    void aDoubleClick_onlyAsks_andALaterClickConfirmsOnce(float interval) {
        mouse.click(stopAll(), interval);
        mouse.click(stopAll(), PAUSE);
        verify(model, never()).stopAll(any());

        mouse.click(stopAll(), PAUSE);
        verify(model).stopAll(woodcutters.id());
    }

    @Test
    void aDoubleClickAnywhereOnStopAll_onlyAsks() {
        for (float x = stopAllLeft() + 0.5f; x < stopAllLeft() + stopAllWidth(); x++) {
            Spot at = new Spot(x, buttonsY);
            mouse.click(at, FAST);
            assertEquals(Confirm.STOP_ALL, page.state().confirm(), "the first click asks, at " + at);
            mouse.click(at, PAUSE);
            page.state().ask(Confirm.NONE);
        }
        verify(model, never()).stopAll(any());
    }

    @Test
    void aSlowTripleClick_onlyAsks() {
        mouse.click(stopAll(), 0.45f);
        mouse.click(stopAll(), 0.45f);
        mouse.click(stopAll(), PAUSE);

        verify(model, never()).stopAll(any());
    }

    @Test
    void aSecondClickMadeDuringASlowFrame_onlyAsks() {
        mouse.click(stopAll(), 0f);
        mouse.clickDuringASlowFrame();

        verify(model, never()).stopAll(any());
    }

    @Test
    void cancel_worksAtOnce_andAskingAgainWaitsAgain() {
        mouse.click(stopAll(), FAST);
        mouse.click(cancel(), PAUSE);
        mouse.click(stopAll(), FAST);
        mouse.click(stopAll(), PAUSE);
        verify(model, never()).stopAll(any());

        mouse.click(stopAll(), PAUSE);
        verify(model).stopAll(woodcutters.id());
    }

    @Test
    void askingForAnotherGroup_waitsAgain() {
        mouse.click(stopAll(), PAUSE);
        page.show(diviners.id());
        mouse.click(stopAll(), FAST);
        mouse.click(stopAll(), PAUSE);
        verify(model, never()).stopAll(any());

        mouse.click(stopAll(), PAUSE);
        verify(model).stopAll(diviners.id());
    }

    @Test
    void deleteGroup_waitsInTheSameWay() {
        mouse.click(new Spot(right - screen.ui().m().controlHeight() * 0.5f, buttonsY), FAST);
        mouse.click(confirm("Delete group"), PAUSE);
        verify(model, never()).delete(any());

        mouse.click(confirm("Delete group"), PAUSE);
        verify(model).delete(woodcutters.id());
    }

    @Test
    void aQuestionLeftOpen_closesWhenTheScriptEnds() {
        mouse.click(stopAll(), PAUSE);
        showScripts(ScriptState.STOPPED);
        screen.frame();
        showScripts(ScriptState.RUNNING);
        mouse.click(stopAll(), PAUSE);
        verify(model, never()).stopAll(any());

        mouse.click(stopAll(), PAUSE);
        verify(model).stopAll(woodcutters.id());
    }

    // ── Where things are ───────────────────────────────────────────────────

    private float u(float units) {
        return screen.ui().m().u(units);
    }

    private float stopAllWidth() {
        return screen.ui().buttonWidth(Icons.STOP, "Stop all", Tone.STOP);
    }

    /** Stop all sits before the rename and delete icons. */
    private float stopAllLeft() {
        return right - (screen.ui().m().controlHeight() + u(2)) * 2f - stopAllWidth();
    }

    private float cancelWidth() {
        return screen.ui().buttonWidth(null, "Cancel", Tone.GHOST);
    }

    private float confirmRight() {
        return right - u(1) * 2f - cancelWidth();
    }

    private Spot cancel() {
        return new Spot(right - u(1) - cancelWidth() * 0.5f, buttonsY);
    }

    private Spot confirm(String label) {
        return new Spot(confirmRight() - screen.ui().buttonWidth(null, label, Tone.STOP) * 0.5f, buttonsY);
    }

    /** Inside Stop all, and inside the confirm that appears over it. */
    private Spot stopAll() {
        float confirmLeft = confirmRight() - screen.ui().buttonWidth(null, "Stop all", Tone.STOP);
        float from = Math.max(stopAllLeft(), confirmLeft);
        float to = Math.min(stopAllLeft() + stopAllWidth(), confirmRight());
        return new Spot((from + to) * 0.5f, buttonsY);
    }
}
