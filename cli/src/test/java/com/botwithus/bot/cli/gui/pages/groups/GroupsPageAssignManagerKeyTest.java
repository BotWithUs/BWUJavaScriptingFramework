package com.botwithus.bot.cli.gui.pages.groups;

import com.botwithus.bot.cli.groups.ClientGroup;
import com.botwithus.bot.cli.gui.ImGuiTheme;

import imgui.ImDrawData;
import imgui.ImGui;
import imgui.ImVec4;
import imgui.flag.ImGuiConfigFlags;
import imgui.flag.ImGuiKey;
import imgui.flag.ImGuiMouseButton;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The key that opens the Assign manager dialog assigns nothing; the next Enter assigns the
 * highlighted manager, also after the mouse was used in the list. The real Groups page, drawn
 * headless, with its button focused and pressed by real keys, and real mouse events.
 */
class GroupsPageAssignManagerKeyTest {

    private static final String BOSS = "Boss";
    private static final String CHIEF = "Chief";
    private static final String DUKE = "Duke";
    private static final List<String> THREE = List.of(BOSS, CHIEF, DUKE);
    /** More managers than the list has room for. */
    private static final List<String> MANY = IntStream.range(0, 15).mapToObj(i -> "Manager " + i).toList();
    private static final List<Integer> ENTER_KEYS = List.of(ImGuiKey.Enter, ImGuiKey.KeypadEnter);
    private static final ClientGroup UNMANAGED = GroupFixtures.group("Woodcutters", GroupFixtures.OAK);
    private static final ClientGroup MANAGED = GroupFixtures.managed(UNMANAGED, BOSS, false);
    /** More Tab presses than it takes to reach the button. */
    private static final int MOST_TABS = 30;
    /** Two seconds of frames: well past the delay after which a held key repeats. */
    private static final int HELD_FRAMES = 120;
    /** Enough to scroll the first rows out of the list. */
    private static final float WHEEL_TURNS = 3f;

    /** A manager the page asked for, and whether it was to start at once. */
    private record Assigned(String script, boolean isStartNow) {
    }

    /**
     * What a user can do in the open dialog, besides Enter. After a click on a row, ImGui's first
     * Tab stays on that row; the second would go to the next.
     */
    private enum Step {
        CLICK_BELOW_THE_ROWS, CLICK_BOSS, CLICK_CHIEF, CLICK_DUKE, DOWN, UP, TAB, SHIFT_TAB, SPACE
    }

    /** A rectangle on the screen, in pixels. */
    private record Area(float left, float top, float right, float bottom) {

        /** ImGui scrolls by whole pixels, and to just short of the last row's bottom edge. */
        private static final float ROUNDING = 2f;

        float height() {
            return bottom - top;
        }

        float centreX() {
            return (left + right) / 2f;
        }

        float centreY() {
            return (top + bottom) / 2f;
        }

        boolean contains(float x, float y) {
            return left < x && x < right && top < y && y < bottom;
        }

        /** Whether all of {@code row} is between the top and the bottom edge. */
        boolean shows(Area row) {
            return row.top >= top - ROUNDING && row.bottom <= bottom + ROUNDING;
        }
    }

    /** The open dialog's list, read from what ImGui drew last: its list is the topmost window. */
    private static final class DrawnList {

        private static final int VERTEX_Y = Float.BYTES;
        private static final int VERTEX_COLOUR = 4 * Float.BYTES;

        private DrawnList() {
        }

        /** The part of the screen the list is drawn in. */
        static Area area() {
            ImDrawData drawn = ImGui.getDrawData();
            ImVec4 clip = drawn.getCmdListCmdBufferClipRect(drawn.getCmdListsCount() - 1, 0);
            return new Area(clip.x, clip.y, clip.z, clip.w);
        }

        /** The row with the highlighted row's background, also when it is scrolled out of the list's area. */
        static Area highlightedRow() {
            ImDrawData drawn = ImGui.getDrawData();
            ByteBuffer vertices = drawn.getCmdListVtxBufferData(drawn.getCmdListsCount() - 1)
                    .order(ByteOrder.nativeOrder());
            int stride = ImDrawData.sizeOfImDrawVert();
            List<Integer> row = IntStream.iterate(0, at -> at + stride <= vertices.limit(), at -> at + stride)
                    .filter(at -> vertices.getInt(at + VERTEX_COLOUR) == ImGuiTheme.COL_BG)
                    .boxed().toList();
            assertFalse(row.isEmpty(), "no row is drawn highlighted");
            List<Float> x = row.stream().map(vertices::getFloat).sorted().toList();
            List<Float> y = row.stream().map(at -> vertices.getFloat(at + VERTEX_Y)).sorted().toList();
            return new Area(x.getFirst(), y.getFirst(), x.getLast(), y.getLast());
        }

        /** The index of the highlighted row, in a list that is not scrolled. */
        static int highlighted() {
            Area row = highlightedRow();
            return Math.round((row.top() - area().top()) / row.height());
        }
    }

    /** The Groups page, showing one group with one connected client; two management scripts are loaded. */
    private static final class Page implements AutoCloseable {

        private final GroupsModel model = mock(GroupsModel.class);
        private final HeadlessImGui imgui = new HeadlessImGui();
        private final GroupsPage page;
        private final List<String> managers;
        private boolean isDialogOpen;
        private boolean isClickInTheList;

        Page(ClientGroup group) {
            this(group, List.of(BOSS, CHIEF));
        }

        Page(ClientGroup group, List<String> managers) {
            this.managers = managers;
            when(model.snapshot()).thenReturn(GroupFixtures.snapshot(List.of(group),
                    GroupFixtures.connected(GroupFixtures.OAK, "Oakheart")));
            when(model.managers()).thenReturn(managers.stream()
                    .map(name -> new ManagerChoice(name, "1.0", "", List.of())).toList());
            page = new GroupsPage(imgui.controls(), model);
            ImGui.getIO().addConfigFlags(ImGuiConfigFlags.NavEnableKeyboard);
            frame();
            frame();
        }

        private void frame() {
            imgui.frame(() -> {
                page.render();
                isDialogOpen = ImGui.isPopupOpen("##group-assign-manager");
            });
        }

        void press(int... keys) {
            for (int key : keys) {
                ImGui.getIO().addKeyEvent(key, true);
            }
            frame();
        }

        void release(int... keys) {
            for (int key : keys) {
                ImGui.getIO().addKeyEvent(key, false);
            }
            frame();
        }

        void key(int key) {
            press(key);
            release(key);
        }

        void tab(int times) {
            for (int i = 0; i < times; i++) {
                key(ImGuiKey.Tab);
            }
        }

        /** Opens the dialog with Space on the button, {@code tabs} Tab presses away. */
        void open(int tabs) {
            tab(tabs);
            key(ImGuiKey.Space);
            assertTrue(isDialogOpen, "the dialog opens");
            // It takes the mouse only from its second frame on.
            frame();
        }

        void does(String steps) {
            Stream.of(steps.split(" ")).filter(step -> !step.isEmpty())
                    .map(Step::valueOf).forEach(this::does);
        }

        private void does(Step step) {
            switch (step) {
                case CLICK_BELOW_THE_ROWS -> clickBelowTheRows();
                case CLICK_BOSS -> clickRow(0);
                case CLICK_CHIEF -> clickRow(1);
                case CLICK_DUKE -> clickRow(2);
                case DOWN -> key(ImGuiKey.DownArrow);
                case UP -> key(ImGuiKey.UpArrow);
                case TAB -> key(ImGuiKey.Tab);
                case SHIFT_TAB -> {
                    press(ImGuiKey.ModShift, ImGuiKey.Tab);
                    release(ImGuiKey.ModShift, ImGuiKey.Tab);
                }
                case SPACE -> key(ImGuiKey.Space);
            }
        }

        private void clickBelowTheRows() {
            Area list = DrawnList.area();
            float rowHeight = DrawnList.highlightedRow().height();
            float y = list.bottom() - rowHeight / 2f;
            assertTrue(y > list.top() + managers.size() * rowHeight, "there is empty space below the rows");
            mouseDown(y);
            mouseUp();
        }

        private void clickRow(int index) {
            mouseDownOnRow(index);
            mouseUp();
            // In the frame of the release, the row highlighted before may already be drawn as such.
            frame();
            assertEquals(index, DrawnList.highlighted(), "a click highlights the row");
        }

        /** Presses the left button on row {@code index}, in a list that is not scrolled, and holds it. */
        void mouseDownOnRow(int index) {
            mouseDown(DrawnList.area().top() + (index + 0.5f) * DrawnList.highlightedRow().height());
        }

        private void mouseDown(float y) {
            Area list = DrawnList.area();
            mouseTo(y);
            isClickInTheList = false;
            ImGui.getIO().addMouseButtonEvent(ImGuiMouseButton.Left, true);
            imgui.frame(() -> {
                page.render();
                isClickInTheList = ImGui.isMouseClicked(ImGuiMouseButton.Left)
                        && list.contains(ImGui.getMousePosX(), ImGui.getMousePosY());
            });
            assertTrue(isClickInTheList, "the click lands in the list");
        }

        void mouseUp() {
            ImGui.getIO().addMouseButtonEvent(ImGuiMouseButton.Left, false);
            frame();
            assertFalse(ImGui.isMouseDown(ImGuiMouseButton.Left), "the button is released");
        }

        private void mouseTo(float y) {
            ImGui.getIO().addMousePosEvent(DrawnList.area().centreX(), y);
            frame();
        }

        /** Turns the mouse wheel down over the list. */
        void wheelDown() {
            mouseTo(DrawnList.area().centreY());
            ImGui.getIO().addMouseWheelEvent(0f, -WHEEL_TURNS);
            frame();
            frame();
        }

        boolean isDialogOpen() {
            return isDialogOpen;
        }

        List<Assigned> assigned() {
            ArgumentCaptor<String> scripts = ArgumentCaptor.forClass(String.class);
            ArgumentCaptor<Boolean> starts = ArgumentCaptor.forClass(Boolean.class);
            verify(model, atLeast(0)).assignManager(any(), scripts.capture(), starts.capture());
            return IntStream.range(0, scripts.getAllValues().size())
                    .mapToObj(i -> new Assigned(scripts.getAllValues().get(i), starts.getAllValues().get(i)))
                    .toList();
        }

        @Override
        public void close() {
            imgui.close();
        }
    }

    /**
     * How many Tab presses focus the button once {@code before} has run; Space, which only opens,
     * says so. Call it with no other page open: ImGui draws in one context at a time.
     */
    private static int tabsToTheButton(ClientGroup group, Consumer<Page> before) {
        return IntStream.rangeClosed(0, MOST_TABS).filter(tabs -> {
            try (Page page = new Page(group)) {
                before.accept(page);
                page.tab(tabs);
                page.key(ImGuiKey.Space);
                return page.isDialogOpen();
            }
        }).findFirst().orElseThrow();
    }

    private static int tabsToTheButton(ClientGroup group) {
        return tabsToTheButton(group, _ -> { });
    }

    /** Opens the dialog with {@code keys} on the focused button and holds them down. */
    private static void assertOpensAndAssignsNothing(Page page, int... keys) {
        page.press(keys);
        assertEquals(List.of(), page.assigned(), "assigned by the key that opens the dialog");
        assertTrue(page.isDialogOpen(), "the dialog opens");
        for (int i = 0; i < HELD_FRAMES; i++) {
            page.press(keys);
        }
        page.release(keys);
        assertEquals(List.of(), page.assigned(), "assigned by holding the key");
        assertTrue(page.isDialogOpen(), "the dialog stays open");
    }

    private static void assertAssigns(Page page, int key, String script) {
        page.key(key);
        assertEquals(List.of(new Assigned(script, true)), page.assigned());
        assertFalse(page.isDialogOpen(), "the dialog closes");
    }

    @ParameterizedTest
    @CsvSource({ImGuiKey.Space + ", " + ImGuiKey.Enter, ImGuiKey.Enter + ", " + ImGuiKey.Enter,
            ImGuiKey.KeypadEnter + ", " + ImGuiKey.KeypadEnter})
    void keyOnTheButton_opensTheDialog_andTheNextEnterAssigns(int opening, int enter) {
        int tabs = tabsToTheButton(UNMANAGED);
        try (Page page = new Page(UNMANAGED)) {
            page.tab(tabs);

            assertOpensAndAssignsNothing(page, opening);

            assertAssigns(page, enter, BOSS);
        }
    }

    @Test
    void enterOnTheButton_assignsNothing_whenTheDialogOpensAgain() {
        int tabs = tabsToTheButton(UNMANAGED);
        int tabsBack = tabsToTheButton(UNMANAGED, page -> {
            page.tab(tabs);
            page.key(ImGuiKey.Space);
            page.key(ImGuiKey.Escape);
        });
        try (Page page = new Page(UNMANAGED)) {
            page.tab(tabs);
            assertOpensAndAssignsNothing(page, ImGuiKey.Enter);
            page.key(ImGuiKey.Escape);
            assertFalse(page.isDialogOpen(), "Escape closes the dialog");
            page.tab(tabsBack);

            assertOpensAndAssignsNothing(page, ImGuiKey.Enter);

            assertAssigns(page, ImGuiKey.Enter, BOSS);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {ImGuiKey.Enter, ImGuiKey.KeypadEnter})
    void downAndEnterTogetherOnTheButton_assignNothing_whenTheGroupHasAManager(int enter) {
        int tabs = tabsToTheButton(MANAGED);
        try (Page page = new Page(MANAGED)) {
            page.tab(tabs);

            page.press(ImGuiKey.DownArrow, enter);
            assertEquals(List.of(), page.assigned(), "assigned by the key that opens the dialog");
            assertTrue(page.isDialogOpen(), "the dialog opens");
            page.release(ImGuiKey.DownArrow, enter);

            assertAssigns(page, enter, CHIEF);
        }
    }

    @Test
    void enterOnTheButton_whenTheGroupHasAManager_opensTheDialogOnIt_andAnotherCanBeAssigned() {
        int tabs = tabsToTheButton(MANAGED);
        try (Page page = new Page(MANAGED)) {
            page.tab(tabs);

            assertOpensAndAssignsNothing(page, ImGuiKey.Enter);
            page.key(ImGuiKey.Enter);
            assertEquals(List.of(), page.assigned(), "the group already has the highlighted manager");

            page.key(ImGuiKey.DownArrow);
            assertAssigns(page, ImGuiKey.Enter, CHIEF);
        }
    }

    @ParameterizedTest
    @CsvSource({
        "CLICK_BELOW_THE_ROWS DOWN, Chief",
        "CLICK_BELOW_THE_ROWS DOWN DOWN, Duke",
        "CLICK_BELOW_THE_ROWS DOWN TAB UP TAB, Boss",
        "CLICK_CHIEF, Chief",
        "CLICK_CHIEF TAB TAB, Chief",
        "CLICK_CHIEF SHIFT_TAB, Chief",
        "CLICK_CHIEF TAB TAB UP, Boss",
        "CLICK_CHIEF TAB TAB SPACE, Chief",
        "CLICK_DUKE CLICK_BELOW_THE_ROWS UP SHIFT_TAB, Chief"})
    void enter_afterAClickInTheList_assignsTheHighlightedManager(String steps, String expected) {
        int tabs = tabsToTheButton(UNMANAGED);
        for (int enter : ENTER_KEYS) {
            try (Page page = new Page(UNMANAGED, THREE)) {
                page.open(tabs);

                page.does(steps);

                assertEquals(expected, THREE.get(DrawnList.highlighted()), "drawn highlighted");
                assertAssigns(page, enter, expected);
            }
        }
    }

    @Test
    void enterOnTheCurrentManager_afterAClickInTheList_leavesItHighlighted() {
        int tabs = tabsToTheButton(MANAGED);
        try (Page page = new Page(MANAGED, THREE)) {
            page.open(tabs);
            page.does("CLICK_BOSS TAB TAB");

            for (int enter : ENTER_KEYS) {
                page.key(enter);
                assertEquals(List.of(), page.assigned(), "the group already has the highlighted manager");
                assertEquals(0, DrawnList.highlighted(), "the highlight stays on it");
            }

            page.does("DOWN");
            assertAssigns(page, ImGuiKey.Enter, CHIEF);
        }
    }

    @Test
    void enterInTheFrameARowIsClicked_assignsTheManagerHighlightedBefore() {
        int tabs = tabsToTheButton(UNMANAGED);
        try (Page page = new Page(UNMANAGED, THREE)) {
            page.open(tabs);
            page.mouseDownOnRow(1);
            assertEquals(0, DrawnList.highlighted(), "a row is highlighted when the button is released");

            ImGui.getIO().addKeyEvent(ImGuiKey.Enter, true);
            page.mouseUp();

            assertEquals(List.of(new Assigned(BOSS, true)), page.assigned());
        }
    }

    @Test
    void escape_afterAClickInTheList_closesTheDialogAndAssignsNothing() {
        int tabs = tabsToTheButton(UNMANAGED);
        try (Page page = new Page(UNMANAGED, THREE)) {
            page.open(tabs);
            page.does("CLICK_CHIEF DOWN");

            page.key(ImGuiKey.Escape);

            assertFalse(page.isDialogOpen(), "Escape closes the dialog");
            assertEquals(List.of(), page.assigned());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "CLICK_BOSS"})
    void arrows_inAListLongerThanTheDialog_keepTheHighlightedRowInView(String before) {
        int tabs = tabsToTheButton(UNMANAGED);
        try (Page page = new Page(UNMANAGED, MANY)) {
            page.open(tabs);
            page.does(before);

            for (int row = 1; row < MANY.size(); row++) {
                page.does("DOWN");
                assertHighlightedRowInView("Down to row " + row);
            }
            for (int row = MANY.size() - 2; row >= 0; row--) {
                page.does("UP");
                assertHighlightedRowInView("Up to row " + row);
            }

            page.does("DOWN");
            assertEquals(1, DrawnList.highlighted(), "the list is back at its top");
            assertAssigns(page, ImGuiKey.Enter, MANY.get(1));
        }
    }

    @Test
    void mouseWheel_scrollsTheList_andTheNextArrowBringsTheHighlightedRowBack() {
        int tabs = tabsToTheButton(UNMANAGED);
        try (Page page = new Page(UNMANAGED, MANY)) {
            page.open(tabs);
            page.does("CLICK_BOSS");

            page.wheelDown();
            assertFalse(DrawnList.area().shows(DrawnList.highlightedRow()), "the wheel scrolls the first row away");

            page.does("DOWN");
            assertHighlightedRowInView("Down after the wheel");
            assertAssigns(page, ImGuiKey.Enter, MANY.get(1));
        }
    }

    private static void assertHighlightedRowInView(String when) {
        Area list = DrawnList.area();
        Area row = DrawnList.highlightedRow();
        assertTrue(list.shows(row), () -> when + ": the highlighted row " + row + " is outside the list " + list);
    }
}
