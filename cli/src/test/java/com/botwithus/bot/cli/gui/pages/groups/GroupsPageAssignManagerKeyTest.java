package com.botwithus.bot.cli.gui.pages.groups;

import com.botwithus.bot.cli.groups.ClientGroup;

import imgui.ImGui;
import imgui.flag.ImGuiConfigFlags;
import imgui.flag.ImGuiKey;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The key that opens the Assign manager dialog assigns nothing; the next Enter does.
 * The real Groups page, drawn headless, with its button focused and pressed by real keys.
 */
class GroupsPageAssignManagerKeyTest {

    private static final String BOSS = "Boss";
    private static final String CHIEF = "Chief";
    private static final ClientGroup UNMANAGED = GroupFixtures.group("Woodcutters", GroupFixtures.OAK);
    private static final ClientGroup MANAGED = GroupFixtures.managed(UNMANAGED, BOSS, false);
    /** More Tab presses than it takes to reach the button. */
    private static final int MOST_TABS = 30;
    /** Two seconds of frames: well past the delay after which a held key repeats. */
    private static final int HELD_FRAMES = 120;

    /** A manager the page asked for, and whether it was to start at once. */
    private record Assigned(String script, boolean isStartNow) {
    }

    /** The Groups page, showing one group with one connected client; two management scripts are loaded. */
    private static final class Page implements AutoCloseable {

        private final GroupsModel model = mock(GroupsModel.class);
        private final HeadlessImGui imgui = new HeadlessImGui();
        private final GroupsPage page;
        private boolean isDialogOpen;

        Page(ClientGroup group) {
            when(model.snapshot()).thenReturn(GroupFixtures.snapshot(List.of(group),
                    GroupFixtures.connected(GroupFixtures.OAK, "Oakheart")));
            when(model.managers()).thenReturn(List.of(new ManagerChoice(BOSS, "1.0", "", List.of()),
                    new ManagerChoice(CHIEF, "1.0", "", List.of())));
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
}
