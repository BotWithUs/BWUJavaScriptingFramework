package com.botwithus.bot.cli.gui.pages.installed;

import com.botwithus.bot.api.ScriptCategory;
import com.botwithus.bot.cli.gui.HeadlessUi;
import com.botwithus.bot.cli.gui.ImGuiTheme;
import com.botwithus.bot.cli.gui.TimedMouse;
import com.botwithus.bot.cli.gui.TimedMouse.Spot;
import com.botwithus.bot.cli.gui.nav.SecondLine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Optional;

import static com.botwithus.bot.cli.gui.TimedMouse.PAUSE;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The Installed page's stop question is about the run it was asked for, not a later one. */
@Timeout(60)
class StopQuestionClosesTest {

    private static final float PAGE_WIDTH = 1200f;
    private static final float PAGE_HEIGHT = 800f;
    /** The detail pane's width, as the page lays it out. */
    private static final float DETAIL_EM = 22.667f;
    private static final String COOK = "Cook";

    private final InstalledModel model = mock(InstalledModel.class);

    private void showScript(RunnerState state) {
        when(model.view()).thenReturn(new InstalledView(
                new InstalledHeader("scripts/", Optional.empty(), false, false, false),
                List.of(Rows.local(COOK, ScriptCategory.UTILITY, "cook.jar", Rows.run("1", state))),
                List.of(), List.of()));
    }

    @Test
    void aQuestionLeftOpen_closesWhenTheScriptEnds() {
        showScript(RunnerState.RUNNING);
        try (HeadlessUi screen = new HeadlessUi(ui -> new InstalledPage(ui, model,
                new SecondLine.FolderPath("scripts/"), id -> { }, key -> { })::render)) {
            screen.frame();
            TimedMouse mouse = new TimedMouse(screen);
            Spot stop = footerStop(screen);
            mouse.click(stop, PAUSE);
            showScript(RunnerState.STOPPED);
            screen.frame();
            showScript(RunnerState.RUNNING);
            mouse.click(stop, PAUSE);
            verify(model, never()).stopEverywhere(anyString());

            mouse.click(stop, PAUSE);
            verify(model).stopEverywhere(COOK);
        }
    }

    /** Inside Stop on all, and inside the confirm that takes its place. */
    private static Spot footerStop(HeadlessUi screen) {
        ImGuiTheme.Metrics m = screen.ui().m();
        float detailLeft = PAGE_WIDTH - new InstalledWidgets(screen.ui()).fs() * DETAIL_EM;
        return new Spot(detailLeft + m.u(4) * 2f, PAGE_HEIGHT - m.u(3) - m.controlHeight() * 0.5f);
    }
}
