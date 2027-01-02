package com.botwithus.bot.cli.gui.pages.installed;

import com.botwithus.bot.api.ScriptCategory;
import com.botwithus.bot.cli.gui.Controls.Tone;
import com.botwithus.bot.cli.gui.HeadlessUi;
import com.botwithus.bot.cli.gui.Icons;
import com.botwithus.bot.cli.gui.ImGuiTheme;
import com.botwithus.bot.cli.gui.nav.SecondLine;
import com.botwithus.bot.cli.gui.pages.installed.InstalledState.DetailTab;

import imgui.ImGui;
import imgui.flag.ImGuiConfigFlags;
import imgui.flag.ImGuiKey;
import imgui.flag.ImGuiMouseButton;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Stop on all asks before it stops, and its confirm appears under the pointer: the rest of a
 * double-click must not answer it. The real page, drawn headless, with real mouse events on
 * frames whose length the test sets.
 */
@Timeout(60)
class StopOnAllDoubleClickTest {

    private static final float PAGE_WIDTH = 1200f;
    private static final float PAGE_HEIGHT = 800f;
    /** The detail pane's width, as the page lays it out. */
    private static final float DETAIL_EM = 22.667f;
    private static final float FRAME = 1f / 60f;
    private static final float SLOW_FRAME = 1f;
    private static final float HOLD = 0.05f;
    private static final float FAST = 0.15f;
    /** Longer than any double-click. */
    private static final float PAUSE = 1f;
    private static final String COOK = "Cook";
    private static final String MINER = "Miner";

    private record Spot(float x, float y) {
        Spot left(float by) {
            return new Spot(x - by, y);
        }
    }

    private final InstalledModel model = mock(InstalledModel.class);
    private final InstalledView view = new InstalledView(
            new InstalledHeader("scripts/", Optional.empty(), false, false, false),
            List.of(running(COOK), running(MINER)), List.of(), List.of());
    private HeadlessUi screen;
    private InstalledPage page;
    private InstalledWidgets w;

    private static InstalledScript running(String name) {
        return Rows.local(name, ScriptCategory.UTILITY, name + ".jar", Rows.run("1", RunnerState.RUNNING),
                Rows.run("2", RunnerState.RUNNING));
    }

    @BeforeEach
    void show() {
        when(model.view()).thenReturn(view);
        screen = new HeadlessUi(ui -> {
            w = new InstalledWidgets(ui);
            page = new InstalledPage(ui, model, new SecondLine.FolderPath("scripts/"), id -> { }, key -> { });
            return page::render;
        });
        page.select(COOK, DetailTab.CLIENTS);
        screen.frame();
    }

    @AfterEach
    void close() {
        screen.close();
    }

    // ── The footer of the detail pane ──────────────────────────────────────

    /** Within ImGui's double-click time, past it, and close to Windows' own. */
    @ParameterizedTest
    @ValueSource(floats = {0.1f, 0.25f, 0.35f, 0.48f})
    void aDoubleClick_onlyAsks_andALaterClickConfirmsOnce(float interval) {
        click(footerStop(), interval);
        click(footerStop(), PAUSE);
        verify(model, never()).stopEverywhere(anyString());

        click(footerStop(), PAUSE);
        verify(model).stopEverywhere(COOK);
    }

    @Test
    void aTripleClick_onlyAsks_howeverSlowItsClicksAre() {
        click(footerStop(), 0.45f);
        click(footerStop(), 0.45f);
        click(footerStop(), PAUSE);

        verify(model, never()).stopEverywhere(anyString());
    }

    @Test
    void aFastSecondPress_heldPastTheWait_doesNotConfirmWhenReleased() {
        click(footerStop(), FAST);
        press();
        pass(PAUSE);
        release();

        verify(model, never()).stopEverywhere(anyString());
    }

    @Test
    void aSecondPressMadeDuringASlowFrame_doesNotConfirm() {
        click(footerStop(), 0f);
        button(true);
        slowFrame();
        release();

        verify(model, never()).stopEverywhere(anyString());
    }

    @Test
    void aWholeDoubleClickQueuedBehindASlowFrame_onlyAsks() {
        pointAt(footerStop());
        button(true);
        button(false);
        button(true);
        button(false);
        slowFrame();
        pass(PAUSE);
        verify(model, never()).stopEverywhere(anyString());

        click(footerStop(), 0f);
        verify(model).stopEverywhere(COOK);
    }

    /** ImGui hands over one step of a button a frame: the slow frame gets the release, the next one the press. */
    @Test
    void aThirdClickMadeWhileTheSecondStalls_doesNotConfirm() {
        click(footerStop(), FAST);
        press();
        button(false);
        button(true);
        slowFrame();
        pass(HOLD);
        release();
        pass(PAUSE);
        verify(model, never()).stopEverywhere(anyString());

        click(footerStop(), 0f);
        verify(model).stopEverywhere(COOK);
    }

    @Test
    void aSecondPressQueuedBehindAScroll_duringASlowFrame_doesNotConfirm() {
        click(footerStop(), 0f);
        ImGui.getIO().addMouseWheelEvent(0f, -1f);
        secondClickDuringASlowFrame();

        verify(model, never()).stopEverywhere(anyString());
    }

    @Test
    void aSecondPressQueuedBehindARightClick_duringASlowFrame_doesNotConfirm() {
        click(footerStop(), 0f);
        ImGui.getIO().addMouseButtonEvent(ImGuiMouseButton.Right, true);
        ImGui.getIO().addMouseButtonEvent(ImGuiMouseButton.Right, false);
        secondClickDuringASlowFrame();

        verify(model, never()).stopEverywhere(anyString());
    }

    @Test
    void aLaterClick_confirmsAfterASlowFrame_onceTheRestOfTheWaitHasPassed() {
        click(footerStop(), 0f);
        slowFrame();
        pass(0.45f);
        click(footerStop(), 0f);

        verify(model).stopEverywhere(COOK);
    }

    @Test
    void cancel_worksWithoutWaiting() {
        click(footerStop(), FAST);
        click(footerCancel(), PAUSE);
        click(footerStop(), PAUSE);

        verify(model, never()).stopEverywhere(anyString());
    }

    @Test
    void theKeyboard_cannotConfirmDuringTheWait() {
        ImGui.getIO().addConfigFlags(ImGuiConfigFlags.NavEnableKeyboard);
        click(footerStop(), FAST);
        key(ImGuiKey.RightArrow);
        key(ImGuiKey.Enter);

        verify(model, never()).stopEverywhere(anyString());
    }

    @Test
    void theKeyboard_confirmsAfterTheWait_onceItReachesTheConfirm() {
        ImGui.getIO().addConfigFlags(ImGuiConfigFlags.NavEnableKeyboard);
        click(footerStop(), PAUSE);
        key(ImGuiKey.Enter);
        key(ImGuiKey.Space);
        verify(model, never()).stopEverywhere(anyString());

        key(ImGuiKey.RightArrow);
        key(ImGuiKey.Enter);
        verify(model).stopEverywhere(COOK);
    }

    // ── The row's stop icon, which shares the armed stop ───────────────────

    /** The row's confirm starts just left of its stop icon, within reach of an unsteady double-click. */
    @Test
    void aDoubleClickOnTheRowsStop_thatSlipsOntoItsConfirm_onlyAsks() {
        Spot edge = rowStopLeftEdge(0);
        float slip = w.m().u(0.5f) + 2f;
        click(edge, FAST);
        click(edge.left(slip), PAUSE);
        verify(model, never()).stopEverywhere(anyString());

        click(edge.left(slip), PAUSE);
        verify(model).stopEverywhere(COOK);
    }

    @Test
    void armingAnotherScript_waitsAgain() {
        click(footerStop(), PAUSE);
        page.select(MINER, DetailTab.CLIENTS);
        click(rowStopLeftEdge(1), FAST);
        click(footerStop(), PAUSE);
        verify(model, never()).stopEverywhere(anyString());

        click(footerStop(), PAUSE);
        verify(model).stopEverywhere(MINER);
    }

    // ── Where things are ───────────────────────────────────────────────────

    private float detailLeft() {
        return PAGE_WIDTH - w.fs() * DETAIL_EM;
    }

    /** Inside Stop on all, and inside the confirm that takes its place. */
    private Spot footerStop() {
        ImGuiTheme.Metrics m = w.m();
        return new Spot(detailLeft() + m.u(4) * 2f, PAGE_HEIGHT - m.u(3) - m.controlHeight() * 0.5f);
    }

    private Spot footerCancel() {
        ImGuiTheme.Metrics m = w.m();
        float confirmW = w.ui().buttonWidth(Icons.STOP, "Confirm: stop on 2", Tone.STOP);
        return new Spot(detailLeft() + m.u(4) + confirmW + m.u(1) * 2f, footerStop().y());
    }

    private Spot rowStopLeftEdge(int row) {
        ImGuiTheme.Metrics m = w.m();
        ScriptRowPainter rows = new ScriptRowPainter(w);
        InstalledHeaderBar header = new InstalledHeaderBar(w);
        ScriptRowPainter.Columns c = rows.columns(m.u(5), detailLeft() - m.u(5) * 2f);
        float listTop = header.headerHeight(view, PAGE_WIDTH - m.u(5) * 2f) + header.filterHeight() + m.u(4);
        return new Spot(c.actions() + c.actionsW() - m.controlSmallHeight() + 1f,
                listTop + rows.headHeight() + rows.rowHeight() * (row + 0.5f));
    }

    // ── Input ──────────────────────────────────────────────────────────────

    /** Presses and releases at {@code at}; the next press can come {@code interval} after this one. */
    private void click(Spot at, float interval) {
        pointAt(at);
        press();
        pass(HOLD);
        release();
        pass(interval - HOLD);
    }

    private void pointAt(Spot at) {
        ImGui.getIO().addMousePosEvent(at.x(), at.y());
        screen.frame();
    }

    private void press() {
        button(true);
        screen.frame();
    }

    private void release() {
        button(false);
        screen.frame();
    }

    /** Sends a button event that the next free frame takes. */
    private static void button(boolean isDown) {
        ImGui.getIO().addMouseButtonEvent(ImGuiMouseButton.Left, isDown);
    }

    private void key(int key) {
        ImGui.getIO().addKeyEvent(key, true);
        screen.frame();
        ImGui.getIO().addKeyEvent(key, false);
        screen.frame();
    }

    private void secondClickDuringASlowFrame() {
        button(true);
        button(false);
        slowFrame();
        pass(PAUSE);
    }

    private void slowFrame() {
        ImGui.getIO().setDeltaTime(SLOW_FRAME);
        screen.frame();
        ImGui.getIO().setDeltaTime(FRAME);
    }

    private void pass(float seconds) {
        for (float t = 0f; t < seconds; t += FRAME) {
            screen.frame();
        }
    }
}
