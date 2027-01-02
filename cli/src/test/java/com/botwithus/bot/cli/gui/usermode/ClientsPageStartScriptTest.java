package com.botwithus.bot.cli.gui.usermode;

import com.botwithus.bot.cli.events.ClientKey;
import com.botwithus.bot.cli.gui.HeadlessUi;
import com.botwithus.bot.cli.gui.inspector.InspectorState;
import com.botwithus.bot.cli.gui.usermode.board.ClientActions;
import com.botwithus.bot.cli.gui.usermode.board.ClientBoard;
import com.botwithus.bot.cli.gui.usermode.board.ClientState;
import com.botwithus.bot.cli.gui.usermode.board.ClientView;
import com.botwithus.bot.cli.gui.usermode.board.ResumeSwitch;
import com.botwithus.bot.cli.gui.usermode.board.ScriptEntry;
import com.botwithus.bot.cli.gui.usermode.board.SubscriptionGroup;

import imgui.ImGui;
import imgui.ImGuiIO;
import imgui.flag.ImGuiKey;
import imgui.flag.ImGuiPopupFlags;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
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
 * The real Clients page with enough clients that a card's Start script button lies
 * where a script of the picker it opens will be.
 */
class ClientsPageStartScriptTest {

    private static final int CLIENTS = 12;
    private static final List<ScriptEntry> SCRIPTS = List.of(PickerRig.script(0, "Cook"),
            PickerRig.script(1, "Fisher"), PickerRig.script(2, "Miner"), PickerRig.script(3, "Smith"),
            PickerRig.script(4, "Tailor"), PickerRig.script(5, "Walker"));
    private static final int SCAN_X = 20;
    private static final int SCAN_Y = 8;
    /** How far inside the page's bottom right corner to click, where no card is. */
    private static final float CORNER_PX = 10f;
    /** More Tab presses than it takes to reach the second card's button. */
    private static final int MOST_TABS = 30;
    /** From where the keyboard is once the picker has closed to the button that opened it. */
    private static final int TABS_BACK_TO_THE_BUTTON = 1;
    /** Two seconds of frames: well past the delay after which a held key repeats. */
    private static final int HELD_FRAMES = 120;
    private static final float HOLD_SECONDS = 0.8f;

    private record Point(int x, int y) { }

    /** One page, freshly drawn, and what was started from it. */
    private static final class Page implements AutoCloseable {

        private final ClientBoard board = mock(ClientBoard.class);
        private final ClientActions actions = mock(ClientActions.class);
        private final HeadlessUi screen;
        private final PickerMouse mouse;

        Page() {
            this(SCRIPTS);
        }

        Page(List<ScriptEntry> scripts) {
            when(board.clients()).thenReturn(IntStream.rangeClosed(1, CLIENTS).mapToObj(Page::client).toList());
            when(board.catalog()).thenReturn(scripts);
            when(board.subscriptions(any())).thenReturn(new SubscriptionGroup.Hidden());
            when(board.actions()).thenReturn(actions);
            screen = new HeadlessUi(controls -> {
                UserModeRenderer page = new UserModeRenderer(controls, new InspectorState(Clock.systemUTC()));
                return () -> draw(page);
            });
            mouse = new PickerMouse(screen::frame);
            mouse.waitOutDoubleClick();
        }

        private static ClientView client(int number) {
            return new ClientView(ClientKey.account(String.format("%032x", number)),
                    Optional.of("BotWithUs_" + number), Optional.of("Acc" + number), OptionalInt.empty(),
                    new ClientState.Connected(Duration.ZERO, OptionalDouble.empty()), List.of(),
                    new ResumeSwitch.Available(false));
        }

        private void draw(UserModeRenderer page) {
            mouse.watch();
            page.render(board);
        }

        boolean isPickerOpen() {
            return ImGui.isPopupOpen("", ImGuiPopupFlags.AnyPopup);
        }

        void key(int key) {
            press(key);
            release(key);
        }

        void press(int key) {
            ImGui.getIO().addKeyEvent(key, true);
            screen.frame();
        }

        void type(String text) {
            ImGui.getIO().addInputCharactersUTF8(text);
            screen.frame();
            screen.frame();
        }

        void frames(int count) {
            for (int i = 0; i < count; i++) {
                screen.frame();
            }
        }

        void release(int key) {
            ImGui.getIO().addKeyEvent(key, false);
            screen.frame();
        }

        /** Clicks an empty part of the page, which takes the keyboard to the cards, and presses Tab. */
        void tabIntoTheCards(int times) {
            ImGuiIO io = ImGui.getIO();
            mouse.to(io.getDisplaySizeX() - CORNER_PX, io.getDisplaySizeY() - CORNER_PX);
            mouse.click();
            tab(times);
        }

        void tab(int times) {
            for (int i = 0; i < times; i++) {
                key(ImGuiKey.Tab);
            }
        }

        /** The clients something was started on, in order. */
        List<ClientKey> startedOn() {
            ArgumentCaptor<ClientKey> clients = ArgumentCaptor.forClass(ClientKey.class);
            verify(actions, atLeast(0)).startScript(clients.capture(), any());
            return clients.getAllValues();
        }

        /** The names of the scripts started, in order. */
        List<String> started() {
            ArgumentCaptor<ScriptEntry> started = ArgumentCaptor.forClass(ScriptEntry.class);
            verify(actions, atLeast(0)).startScript(any(), started.capture());
            return started.getAllValues().stream().map(entry -> entry.info().name()).toList();
        }

        @Override
        public void close() {
            screen.close();
        }
    }

    /** What a click that opens the picker, a slow second click and Enter start at {@code point}. */
    private static List<String> startedSlowly(Point point) {
        try (Page page = new Page()) {
            page.mouse.to(point.x(), point.y());
            page.mouse.click();
            if (!page.isPickerOpen()) {
                return List.of();
            }
            page.mouse.waitOutDoubleClick();
            page.mouse.click();
            assertEquals(0, page.mouse.doubleClicks());
            page.key(ImGuiKey.Enter);
            return page.started();
        }
    }

    /** A point on a Start script button with a script other than the first under it once the picker is open. */
    private static Point buttonOverAScript() {
        try (Page page = new Page()) {
            for (int y = SCAN_Y; y < ImGui.getIO().getDisplaySizeY(); y += SCAN_Y) {
                for (int x = SCAN_X; x < ImGui.getIO().getDisplaySizeX() / 2; x += SCAN_X) {
                    page.mouse.to(x, y);
                    page.mouse.click();
                    page.mouse.waitOutDoubleClick();
                    if (page.isPickerOpen()) {
                        page.mouse.click();
                        page.key(ImGuiKey.Enter);
                        List<String> started = page.started();
                        page.mouse.waitOutDoubleClick();
                        if (!started.isEmpty() && !started.getLast().equals(SCRIPTS.getFirst().info().name())) {
                            return new Point(x, y);
                        }
                    }
                }
            }
        }
        throw new AssertionError("no Start script button lies over a script of the picker");
    }

    /** How many Tab presses from a fresh page focus each Start script button; Space says which do. */
    private static List<Integer> tabsToStartButtons() {
        return IntStream.rangeClosed(1, MOST_TABS).filter(tabs -> {
            try (Page page = new Page()) {
                page.tabIntoTheCards(tabs);
                page.key(ImGuiKey.Space);
                return page.isPickerOpen();
            }
        }).boxed().toList();
    }

    /** Opens the picker with {@code key} on the focused button and holds the key down. */
    private static void assertOpensAndStartsNothing(Page page, int key) {
        int before = page.started().size();
        page.press(key);
        assertEquals(before, page.started().size(), "started by the key that opens the picker: " + page.started());
        assertTrue(page.isPickerOpen());
        for (int i = 0; i < HELD_FRAMES; i++) {
            page.press(key);
        }
        page.release(key);
        assertEquals(before, page.started().size(), "started by holding the key: " + page.started());
        assertTrue(page.isPickerOpen());
    }

    @ParameterizedTest
    @ValueSource(ints = {ImGuiKey.Space, ImGuiKey.Enter, ImGuiKey.KeypadEnter})
    void keyOnTheStartScriptButton_opensThePicker_andTheNextEnterStarts(int key) {
        int tabs = tabsToStartButtons().getFirst();
        try (Page page = new Page()) {
            page.tabIntoTheCards(tabs);
            assertOpensAndStartsNothing(page, key);

            page.key(ImGuiKey.DownArrow);
            page.key(key == ImGuiKey.KeypadEnter ? key : ImGuiKey.Enter);

            assertEquals(List.of("Fisher"), page.started());
            assertFalse(page.isPickerOpen());
        }
    }

    @Test
    void enterOnTheStartScriptButton_startsNothing_eachTimeThePickerOpens() {
        List<Integer> tabs = tabsToStartButtons();
        try (Page page = new Page()) {
            page.tabIntoTheCards(tabs.get(0));
            assertOpensAndStartsNothing(page, ImGuiKey.Enter);
            page.key(ImGuiKey.Escape);
            page.tab(TABS_BACK_TO_THE_BUTTON);
            assertOpensAndStartsNothing(page, ImGuiKey.Enter);
            page.key(ImGuiKey.Enter);
            assertEquals(List.of("Cook"), page.started());

            page.tab(TABS_BACK_TO_THE_BUTTON + tabs.get(1) - tabs.get(0));
            assertOpensAndStartsNothing(page, ImGuiKey.Enter);
            page.key(ImGuiKey.Enter);

            assertEquals(List.of("Cook", "Cook"), page.started());
            assertEquals(List.of(Page.client(1).id(), Page.client(2).id()), page.startedOn());
        }
    }

    /** 0.1, 0.3, 0.8 and 2 seconds. The name is typed in two parts: the second must not replace the first. */
    @ParameterizedTest
    @CsvSource({"6, false", "18, false", "48, false", "120, false", "6, true", "18, true", "48, true", "120, true"})
    void nameTypedAfterHoldingTheKeyThatOpensThePicker_isSearchedFor(int frames, boolean isKeypad) {
        int key = isKeypad ? ImGuiKey.KeypadEnter : ImGuiKey.Enter;
        int tabs = tabsToStartButtons().getFirst();
        try (Page page = new Page()) {
            page.tabIntoTheCards(tabs);
            hold(page, key, frames);
            page.release(key);
            page.type("mi");
            page.type("ner");
            page.key(key);
            assertEquals(List.of("Miner"), page.started());
        }
    }

    /** One letter, typed in each frame of the hold in turn. If it is lost, the first script starts instead. */
    @ParameterizedTest
    @ValueSource(ints = {30, 60, 144})
    void letterTypedWhileHoldingTheKeyThatOpensThePicker_isSearchedFor_inEveryFrame(int framesPerSecond) {
        int tabs = tabsToStartButtons().getFirst();
        try (Page page = new Page()) {
            page.tabIntoTheCards(tabs);
            ImGui.getIO().setDeltaTime(1f / framesPerSecond);
            List<Integer> lost = new ArrayList<>();
            for (int frame = 0; frame < framesPerSecond * HOLD_SECONDS; frame++) {
                page.press(ImGuiKey.Enter);
                assertTrue(page.isPickerOpen());
                page.frames(1 + frame);
                ImGui.getIO().addInputCharactersUTF8("m");
                page.frames(framesPerSecond / 2);
                page.release(ImGuiKey.Enter);
                page.key(ImGuiKey.Enter);
                if (!page.started().getLast().equals("Miner")) {
                    lost.add(frame);
                }
                page.tab(TABS_BACK_TO_THE_BUTTON);
            }
            assertEquals(List.of(), lost, "frames of the hold in which a letter was lost");
        }
    }

    /** The whole name, one letter a frame, begun in each frame of the hold in turn. */
    @ParameterizedTest
    @ValueSource(ints = {30, 60, 144})
    void nameTypedWhileHoldingTheKeyThatOpensThePicker_isSearchedFor(int framesPerSecond) {
        int tabs = tabsToStartButtons().getFirst();
        try (Page page = new Page(List.of(PickerRig.script(0, "Cook"), PickerRig.script(1, "iner mner mier minr"),
                PickerRig.script(2, "Miner")))) {
            page.tabIntoTheCards(tabs);
            ImGui.getIO().setDeltaTime(1f / framesPerSecond);
            for (int frame = 0; frame < framesPerSecond * HOLD_SECONDS; frame++) {
                page.press(ImGuiKey.Enter);
                page.frames(1 + frame);
                for (String letter : List.of("m", "i", "n", "e", "r")) {
                    ImGui.getIO().addInputCharactersUTF8(letter);
                    page.frames(1);
                }
                page.release(ImGuiKey.Enter);
                page.key(ImGuiKey.Enter);
                assertEquals("Miner", page.started().getLast(), "begun in frame " + frame);
                page.tab(TABS_BACK_TO_THE_BUTTON);
            }
        }
    }

    private static void hold(Page page, int key, int frames) {
        for (int i = 0; i < frames; i++) {
            page.press(key);
        }
        assertTrue(page.isPickerOpen());
        assertEquals(List.of(), page.started());
    }

    @Test
    void secondFastClick_onTheStartScriptButton_startsNothing() {
        Point point = buttonOverAScript();
        List<String> underThePointer = startedSlowly(point);
        assertEquals(1, underThePointer.size());

        try (Page page = new Page()) {
            page.mouse.to(point.x(), point.y());
            page.mouse.click();
            assertTrue(page.isPickerOpen());
            page.mouse.click();
            assertEquals(1, page.mouse.doubleClicks(), "ImGui reported a double click");
            assertEquals(List.of(), page.started(), "under the pointer: " + underThePointer);
            page.key(ImGuiKey.Enter);
            assertEquals(underThePointer, page.started());
        }
    }
}
