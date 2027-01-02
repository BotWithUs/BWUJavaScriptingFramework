package com.botwithus.bot.cli.gui.pages.management;

import com.botwithus.bot.cli.gui.Controls.Tone;
import com.botwithus.bot.cli.gui.HeadlessUi;
import com.botwithus.bot.cli.gui.Icons;
import com.botwithus.bot.cli.gui.TimedMouse;
import com.botwithus.bot.cli.gui.TimedMouse.Spot;
import com.botwithus.bot.cli.gui.nav.SecondLine;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;

import static com.botwithus.bot.cli.gui.TimedMouse.FAST;
import static com.botwithus.bot.cli.gui.TimedMouse.PAUSE;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The Management page asks before Stop all, and its confirm appears partly under the pointer: the
 * rest of a double-click must not answer it. The real page, drawn headless and clicked.
 */
@Timeout(60)
class ManagementStopAllDoubleClickTest {

    private static final float PAGE_WIDTH = 1200f;

    private final ManagementModel model = mock(ManagementModel.class);
    private HeadlessUi screen;
    private ManagementWidgets w;
    private TimedMouse mouse;

    @BeforeEach
    void show() {
        showScript(new RunState.Running(Duration.ZERO));
        screen = new HeadlessUi(ui -> {
            w = new ManagementWidgets(ui);
            return new ManagementPage(ui, model, new SecondLine.FolderPath("scripts/management/"),
                    id -> { })::render;
        });
        mouse = new TimedMouse(screen);
        screen.frame();
    }

    @AfterEach
    void close() {
        screen.close();
    }

    private void showScript(RunState run) {
        ScriptAbout about = new ScriptAbout("Break Scheduler", "1.0", "", "You", "com.example.Breaks", 0, false);
        RunHealth health = new RunHealth(run, OptionalDouble.empty(), 0, 0, Optional.empty());
        when(model.view()).thenReturn(new ManagementView("scripts/management/", false,
                List.of(new ManagementRow(about, List.of(), health, List.of())), List.of(), TargetChoices.NONE));
    }

    /** The script ends, which closes the question, and runs again. */
    private void endAndRunAgain() {
        showScript(new RunState.Stopped());
        screen.frame();
        showScript(new RunState.Running(Duration.ZERO));
        screen.frame();
    }

    /** Within ImGui's double-click time, past it, and close to Windows' own. */
    @ParameterizedTest
    @ValueSource(floats = {0.1f, 0.25f, 0.35f, 0.48f})
    void aDoubleClick_onlyAsks_andALaterClickConfirmsOnce(float interval) {
        mouse.click(stopAll(), interval);
        mouse.click(stopAll(), PAUSE);
        verify(model, never()).stopAll();

        mouse.click(stopAll(), PAUSE);
        verify(model).stopAll();
    }

    @Test
    void aDoubleClickAnywhereOnStopAll_onlyAsks() {
        for (float x = stopAllLeft() + 0.5f; x < right(); x++) {
            Spot at = new Spot(x, buttonsY());
            mouse.click(at, FAST);
            mouse.click(at, PAUSE);
            endAndRunAgain();
        }
        verify(model, never()).stopAll();
    }

    @Test
    void aSlowTripleClick_onlyAsks() {
        mouse.click(stopAll(), 0.45f);
        mouse.click(stopAll(), 0.45f);
        mouse.click(stopAll(), PAUSE);

        verify(model, never()).stopAll();
    }

    @Test
    void aSecondClickMadeDuringASlowFrame_onlyAsks() {
        mouse.click(stopAll(), 0f);
        mouse.clickDuringASlowFrame();

        verify(model, never()).stopAll();
    }

    @Test
    void cancel_worksAtOnce_andAskingAgainWaitsAgain() {
        mouse.click(stopAll(), FAST);
        mouse.click(new Spot(right() - cancelWidth() * 0.5f, buttonsY()), PAUSE);
        mouse.click(stopAll(), FAST);
        mouse.click(stopAll(), PAUSE);
        verify(model, never()).stopAll();

        mouse.click(stopAll(), PAUSE);
        verify(model).stopAll();
    }

    @Test
    void aQuestionLeftOpen_closesWhenTheScriptEnds() {
        mouse.click(stopAll(), PAUSE);
        endAndRunAgain();
        mouse.click(stopAll(), PAUSE);
        verify(model, never()).stopAll();

        mouse.click(stopAll(), PAUSE);
        verify(model).stopAll();
    }

    // ── Where things are ───────────────────────────────────────────────────

    private float right() {
        return PAGE_WIDTH - w.m().u(5);
    }

    private float buttonsY() {
        return w.m().u(4) + w.m().controlHeight() * 0.5f;
    }

    private float stopAllLeft() {
        return right() - w.ui().buttonWidth(Icons.STOP, "Stop all", Tone.STOP);
    }

    private float cancelWidth() {
        return w.linkWidth(null, "Cancel");
    }

    /** Inside Stop all, and inside the confirm that appears over its left part. */
    private Spot stopAll() {
        float confirmRight = right() - cancelWidth() - w.m().u(2);
        return new Spot((stopAllLeft() + confirmRight) * 0.5f, buttonsY());
    }
}
