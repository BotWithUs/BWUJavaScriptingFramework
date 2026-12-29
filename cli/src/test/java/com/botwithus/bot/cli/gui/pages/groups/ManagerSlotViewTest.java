package com.botwithus.bot.cli.gui.pages.groups;

import com.botwithus.bot.cli.groups.ClientGroup;
import com.botwithus.bot.cli.groups.GroupId;
import com.botwithus.bot.cli.gui.Controls.Tone;
import com.botwithus.bot.cli.gui.HeadlessUi;
import com.botwithus.bot.cli.gui.ImGuiTheme;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The real manager slot, drawn headless: which button stands left of Change, by the manager's state. */
@Timeout(60)
class ManagerSlotViewTest {

    private static final float X = 20f;
    private static final float Y = 20f;
    private static final float WIDTH = 1100f;

    private final GroupsModel model = mock(GroupsModel.class);
    private final ClientGroup group = GroupFixtures.group("Woodcutters");
    private float height;

    @ParameterizedTest
    @EnumSource(ManagerInfo.State.class)
    void theButtonLeftOfChange_startsAnIdleManager_andStopsOneWhoseStartWaits(ManagerInfo.State state) {
        GroupId id = group.id();
        when(model.manager(id)).thenReturn(Optional.of(new ManagerInfo("Break Scheduler", "1.2", state,
                Optional.empty(), Optional.empty(), false)));
        GroupDetail detail = GroupViews.detail(group, GroupFixtures.snapshot(List.of(group)));
        try (HeadlessUi screen = new HeadlessUi(ui -> {
            ManagerSlotView slot = new ManagerSlotView(new GroupWidgets(ui), model, assigned -> { });
            return () -> height = slot.render(detail, X, Y, WIDTH);
        })) {
            ImGuiTheme.Metrics m = screen.ui().m();
            float change = screen.ui().buttonWidth(null, "Change", Tone.GHOST);
            screen.click(0f, 0f);
            screen.click(X + WIDTH - m.u(3) - change - m.u(1) - m.controlSmallHeight() * 0.5f, Y + height * 0.5f);
        }

        boolean isStart = state == ManagerInfo.State.PAUSED || state == ManagerInfo.State.STOPPED;
        verify(model, isStart ? times(1) : never()).startManager(any());
        verify(model, state == ManagerInfo.State.START_WAITING ? times(1) : never())
                .stopManager(any());
    }
}
