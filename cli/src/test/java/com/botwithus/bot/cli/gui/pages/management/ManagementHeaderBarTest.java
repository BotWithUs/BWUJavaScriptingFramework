package com.botwithus.bot.cli.gui.pages.management;

import com.botwithus.bot.cli.gui.HeadlessUi;
import com.botwithus.bot.cli.gui.ImGuiTheme;
import com.botwithus.bot.cli.gui.TimedMouse;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** The real Stop all button of the Management page and its question, drawn headless and clicked. */
@Timeout(60)
class ManagementHeaderBarTest {

    private static final float X = 20f;
    private static final float Y = 20f;
    private static final float WIDTH = 1100f;

    private final ManagementModel model = mock(ManagementModel.class);
    private final ManagementState state = new ManagementState(model, page -> { });
    private ManagementWidgets widgets;
    private HeadlessUi screen;

    private void show(RunState run) {
        ScriptAbout about = new ScriptAbout("Break Scheduler", "1.0", "", "You", "com.example.Breaks", 0, false);
        ManagementView view = new ManagementView("scripts/management/", false, List.of(new ManagementRow(about,
                List.of(), new RunHealth(run, OptionalDouble.empty(), 0, 0, Optional.empty()), List.of())),
                List.of(), TargetChoices.NONE);
        screen = new HeadlessUi(ui -> {
            widgets = new ManagementWidgets(ui);
            ManagementHeaderBar header = new ManagementHeaderBar(widgets);
            return () -> {
                state.passFrame();
                header.render(view, state, X, Y, WIDTH, X, X + WIDTH);
            };
        });
    }

    @AfterEach
    void close() {
        screen.close();
    }

    /** Clicks the button whose right edge is {@code fromRight} left of the header's own. */
    private void click(float fromRight) {
        ImGuiTheme.Metrics m = widgets.m();
        screen.click(X + WIDTH - fromRight - m.u(3), Y + m.u(4) + m.controlHeight() * 0.5f);
    }

    static Stream<RunState> stoppable() {
        return Stream.of(new RunState.Running(Duration.ZERO), new RunState.StartWaiting());
    }

    @ParameterizedTest
    @MethodSource("stoppable")
    void stopAll_asksAndStops_whatRunsAndWhatWaitsToStart(RunState run) {
        show(run);

        click(0f);
        assertTrue(state.isStopAllArmed(), "the button took the click and the question stays up");
        verify(model, never()).stopAll();

        new TimedMouse(screen).pass(TimedMouse.PAUSE);
        click(widgets.linkWidth(null, "Cancel") + widgets.m().u(2));
        verify(model).stopAll();
        assertFalse(state.isStopAllArmed());
    }

    @Test
    void stopAll_withNothingToStop_takesNoClick() {
        show(new RunState.Stopped());

        click(0f);

        assertFalse(state.isStopAllArmed());
    }
}
