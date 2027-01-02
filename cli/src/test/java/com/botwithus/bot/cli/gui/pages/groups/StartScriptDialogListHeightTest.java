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
import java.util.Arrays;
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
 * <p>In most tests one of the group's two clients runs a script. The block is taller for every
 * other script, for which it asks what to do about the busy client.</p>
 */
class StartScriptDialogListHeightTest {

    private static final int LONG_LIST = 30;
    private static final int SHORT_LIST = 9;
    private static final String FIRST = "Script 0";
    /** A window too small for the block of a big group and the list both. */
    private static final float SMALL_WIDTH = 640f;
    private static final float SMALL_HEIGHT = 400f;
    private static final float MEDIUM_HEIGHT = 500f;
    private static final int BIG_GROUP = 20;
    private static final int ROWS_KEPT = 3;
    /** In the names of more scripts than the list has room for. */
    private static final String SEARCH = "1";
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
        try (Open open = Open.on(Setup.GROWS)) {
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

    @Test
    void inASmallWindowWithABigGroup_theListKeepsRowsToClick() {
        for (int row = 1; row < ROWS_KEPT; row++) {
            try (Open open = Open.onBigGroup(MEDIUM_HEIGHT)) {
                open.mouse.toRow(row);
                open.clickThenEnter();

                assertEquals(List.of("Script " + row), open.started);
            }
        }
    }

    /** Keeping rows must not cut into the text and the choice of the highlighted script itself. */
    @Test
    void inASmallWindowWithABigGroup_theHighlightedScriptsBlockComesBeforeTheList() {
        try (Open open = Open.onBigGroup(SMALL_HEIGHT)) {
            open.press(ImGuiKey.DownArrow);
            open.mouse.toRow(ROWS_KEPT - 1);
            open.clickThenEnter();

            assertEquals(List.of("Script 1"), open.started);
        }
    }

    @Test
    void aSearchThatHidesTheScriptWithTheTallestBlock_leavesTheListAsHighAsItWas() {
        assertEquals(lowestPointOnAScript(""), lowestPointOnAScript(SEARCH));
    }

    /** How far down the list a script can still be clicked, with {@code search} typed. All it finds are running. */
    private static float lowestPointOnAScript(String search) {
        float lowest = 0f;
        for (float y = 0f; y < listToFooter(); y += LIST_STEP) {
            ScriptFact[] running = IntStream.range(0, LONG_LIST)
                    .mapToObj(i -> "Script " + i)
                    .filter(name -> name.contains(SEARCH))
                    .map(name -> GroupFixtures.fact(name, ScriptState.RUNNING))
                    .toArray(ScriptFact[]::new);
            try (Open open = new Open(new HeadlessImGui(), LONG_LIST,
                    GroupFixtures.connected(GroupFixtures.OAK, "Oakheart", running),
                    GroupFixtures.connected(GroupFixtures.HOLLOW, "Hollow"))) {
                ImGui.getIO().addInputCharactersUTF8(search);
                open.frames(2);
                open.mouse.toRowEdge(0, y);
                open.doubleClick();
                lowest = open.started.isEmpty() ? lowest : y;
            }
        }
        return lowest;
    }

    /**
     * The script started by {@code clicks}, made {@code y} pixels below the top of the
     * list; empty when that is the one highlighted from the start, as it is for a click
     * that lands on no row.
     */
    private static Optional<String> startedAt(Setup setup, float y, Consumer<Open> clicks) {
        try (Open open = Open.on(setup)) {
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
        try (Open open = Open.on(Setup.GROWS)) {
            open.catalog = open.catalog.subList(1, open.catalog.size());
            open.frames(2);
            open.mouse.toRow(row);
            clicks.accept(open);
            return open.started.stream().findFirst();
        }
    }

    private static float listToFooter() {
        try (Open open = Open.on(Setup.GROWS)) {
            return open.mouse.listToFooter();
        }
    }

    /** A dialog open on a group of clients, and what it has started. */
    private static final class Open implements AutoCloseable {

        private final HeadlessImGui imgui;
        private final StartDialogMouse mouse;
        private final List<String> started = new ArrayList<>();
        private final List<BusyChoice> choices = new ArrayList<>();
        private final StartScriptDialog dialog;
        private final GroupsSnapshot snapshot;
        private List<ScriptEntry> catalog;

        static Open on(Setup setup) {
            return new Open(new HeadlessImGui(), setup.scripts,
                    GroupFixtures.connected(GroupFixtures.OAK, "Oakheart",
                            GroupFixtures.fact(setup.running, ScriptState.RUNNING)),
                    GroupFixtures.connected(GroupFixtures.HOLLOW, "Hollow"));
        }

        /** In a small window, on many clients that all run the first script. */
        static Open onBigGroup(float windowHeight) {
            MemberFacts[] clients = IntStream.range(0, BIG_GROUP)
                    .mapToObj(i -> GroupFixtures.connected("account-" + i, "Client " + i,
                            GroupFixtures.fact(FIRST, ScriptState.RUNNING)))
                    .toArray(MemberFacts[]::new);
            return new Open(new HeadlessImGui(SMALL_WIDTH, windowHeight), SHORT_LIST, clients);
        }

        Open(HeadlessImGui imgui, int scripts, MemberFacts... clients) {
            this.imgui = imgui;
            mouse = new StartDialogMouse(imgui.controls(), this::frame);
            GroupsModel model = mock(GroupsModel.class);
            doAnswer(call -> {
                started.add(call.getArgument(1));
                return choices.add(call.getArgument(2));
            }).when(model).startScript(any(), any(), any());
            ClientGroup group = GroupFixtures.group("Woodcutters",
                    Arrays.stream(clients).map(MemberFacts::uuid).toArray(String[]::new));
            snapshot = GroupFixtures.snapshot(List.of(group), clients);
            catalog = IntStream.range(0, scripts)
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
