package com.botwithus.bot.cli.gui.pages.groups;

import com.botwithus.bot.api.ScriptCategory;
import com.botwithus.bot.cli.groups.ClientGroup;
import com.botwithus.bot.cli.gui.usermode.board.ScriptEntry;
import com.botwithus.bot.cli.gui.usermode.board.ScriptInfo;

import imgui.ImGui;
import imgui.flag.ImGuiKey;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/**
 * The script list of the Start script dialog above its "What happens" block, whose
 * text depends on the highlighted script: the first click of a double click must not
 * move the list, or the second lands on the block or on another script.
 *
 * <p>One of the group's two clients runs a script. The block is taller for every
 * other script, for which it asks what to do about the busy client.</p>
 */
class StartScriptDialogListHeightTest {

    private static final int LONG_LIST = 30;
    private static final int SHORT_LIST = 9;
    private static final String FIRST = "Script 0";
    /** Three points in each row. */
    private static final float LIST_STEP = 12f;
    private static final float CHOICE_STEP = 6f;
    private static final float TO_THE_END = -100f;
    private static final int SCROLL_FRAMES = 30;
    /** Less than the block's height, so that none of it is a click on the list. */
    private static final float CHOICE_REACH = 100f;
    /** Fewer than the points on a script in every setup, so that a test that finds none cannot pass. */
    private static final int ENOUGH_POINTS = 10;

    /** What the dialog shows when it is clicked. */
    private enum Setup {
        /** The block grows when another script is highlighted, over the last of the scripts on show. */
        GROWS(SHORT_LIST, FIRST, false),
        GROWS_LONG_LIST(LONG_LIST, FIRST, false),
        GROWS_AT_THE_END(LONG_LIST, FIRST, true),
        /** The block shrinks when the last script is highlighted, and a list at its end moves down. */
        SHRINKS_AT_THE_END(LONG_LIST, "Script " + (LONG_LIST - 1), true);

        private final int scripts;
        private final String running;
        private final boolean isAtTheEnd;

        Setup(int scripts, String running, boolean isAtTheEnd) {
            this.scripts = scripts;
            this.running = running;
            this.isAtTheEnd = isAtTheEnd;
        }
    }

    @ParameterizedTest
    @EnumSource(Setup.class)
    void aDoubleClick_startsTheScriptOneClickHighlights_whereverTheListIsClicked(Setup setup) {
        int compared = 0;
        for (float y = 0f; y < listToFooter(); y += LIST_STEP) {
            Optional<String> clicked = startedAt(setup, y, Open::clickThenEnter);
            if (clicked.isPresent()) {
                assertEquals(clicked, startedAt(setup, y, Open::doubleClick), "at " + y);
                compared++;
            }
        }
        assertTrue(compared > ENOUGH_POINTS, "points compared: " + compared);
    }

    /** The layout itself: a second click, too slow for a double click, still finds the script it was on. */
    @ParameterizedTest
    @EnumSource(Setup.class)
    void highlightingAScript_leavesItUnderThePointer(Setup setup) {
        for (float y = 0f; y < listToFooter(); y += LIST_STEP) {
            Optional<String> clicked = startedAt(setup, y, Open::clickThenEnter);
            if (clicked.isPresent()) {
                assertEquals(clicked, startedAt(setup, y, Open::clickAgainFromAnotherScript), "at " + y);
            }
        }
    }

    @Test
    void withNoScriptHighlighted_aDoubleClickStartsTheScriptToo() {
        float lastRow = SHORT_LIST - 1f;
        for (int row = 0; row < lastRow; row++) {
            Optional<String> once = withNothingHighlighted(row, Open::clickThenEnter);
            assertEquals(once, withNothingHighlighted(row, Open::doubleClick), "row " + row);
        }
    }

    @Test
    void doubleClicksOnTheBlock_makeTheChoice_andStartNothing() {
        try (Open open = new Open(Setup.GROWS)) {
            open.press(ImGuiKey.DownArrow);
            for (float up = 0f; up < CHOICE_REACH; up += CHOICE_STEP) {
                open.mouse.toChoice(up);
                open.doubleClick();
                open.mouse.waitOutDoubleClick();
            }
            assertEquals(List.of(), open.started);

            open.press(ImGuiKey.Enter);
            assertEquals(List.of("Script 1"), open.started);
            assertEquals(List.of(BusyChoice.ALSO_START), open.choices);
        }
    }

    /**
     * The script started by {@code clicks}, made {@code y} pixels below the top of the
     * list; empty when that is the one highlighted from the start, as it is for a click
     * that lands on no row.
     */
    private static Optional<String> startedAt(Setup setup, float y, Consumer<Open> clicks) {
        try (Open open = new Open(setup)) {
            open.mouse.toRowEdge(0, y);
            if (setup.isAtTheEnd) {
                ImGui.getIO().addMouseWheelEvent(0f, TO_THE_END);
                open.frames(SCROLL_FRAMES);
            }
            clicks.accept(open);
            assertTrue(open.started.size() <= 1, "starts " + open.started);
            assertTrue(open.choices.stream().allMatch(BusyChoice.SWITCH::equals), "the choice is not touched");
            return open.started.stream().filter(script -> !script.equals(FIRST)).findFirst();
        }
    }

    /** As {@link #startedAt}, on a row of a list whose highlighted script a load has just taken away. */
    private static Optional<String> withNothingHighlighted(int row, Consumer<Open> clicks) {
        try (Open open = new Open(Setup.GROWS)) {
            open.catalog = open.catalog.subList(1, open.catalog.size());
            open.frames(2);
            open.mouse.toRow(row);
            clicks.accept(open);
            return open.started.stream().findFirst();
        }
    }

    private static float listToFooter() {
        try (Open open = new Open(Setup.GROWS)) {
            return open.mouse.listToFooter();
        }
    }

    /** A dialog open on the two clients, and what it has started. */
    private static final class Open implements AutoCloseable {

        private final HeadlessImGui imgui = new HeadlessImGui();
        private final StartDialogMouse mouse = new StartDialogMouse(imgui.controls(), this::frame);
        private final List<String> started = new ArrayList<>();
        private final List<BusyChoice> choices = new ArrayList<>();
        private final StartScriptDialog dialog;
        private final GroupsSnapshot snapshot;
        private List<ScriptEntry> catalog;

        Open(Setup setup) {
            GroupsModel model = mock(GroupsModel.class);
            doAnswer(call -> {
                started.add(call.getArgument(1));
                return choices.add(call.getArgument(2));
            }).when(model).startScript(any(), any(), any());
            ClientGroup group = GroupFixtures.group("Woodcutters", GroupFixtures.OAK, GroupFixtures.HOLLOW);
            snapshot = GroupFixtures.snapshot(List.of(group),
                    GroupFixtures.connected(GroupFixtures.OAK, "Oakheart",
                            GroupFixtures.fact(setup.running, ScriptState.RUNNING)),
                    GroupFixtures.connected(GroupFixtures.HOLLOW, "Hollow"));
            catalog = IntStream.range(0, setup.scripts)
                    .mapToObj(i -> new ScriptEntry(i, new ScriptInfo("Script " + i, "", "1.0",
                            ScriptCategory.UNCATEGORIZED, "", 0, false)))
                    .toList();
            dialog = new StartScriptDialog(new GroupWidgets(imgui.controls()), model);
            dialog.open(group.id());
            frames(2);
        }

        void clickThenEnter() {
            mouse.click();
            mouse.waitOutDoubleClick();
            press(ImGuiKey.Enter);
        }

        void doubleClick() {
            mouse.click();
            mouse.click();
        }

        /** Clicks, highlights the script above with the key, then clicks the same point again. */
        void clickAgainFromAnotherScript() {
            mouse.click();
            mouse.waitOutDoubleClick();
            press(ImGuiKey.UpArrow);
            clickThenEnter();
        }

        void press(int key) {
            ImGui.getIO().addKeyEvent(key, true);
            frame();
            ImGui.getIO().addKeyEvent(key, false);
            frame();
        }

        void frames(int count) {
            for (int i = 0; i < count; i++) {
                frame();
            }
        }

        private void frame() {
            imgui.frame(() -> dialog.render(snapshot, catalog));
        }

        @Override
        public void close() {
            imgui.close();
        }
    }
}
