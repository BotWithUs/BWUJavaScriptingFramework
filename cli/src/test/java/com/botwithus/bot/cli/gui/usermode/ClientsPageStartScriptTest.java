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
import imgui.flag.ImGuiKey;
import imgui.flag.ImGuiPopupFlags;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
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

    private record Point(int x, int y) { }

    /** One page, freshly drawn, and what was started from it. */
    private static final class Page implements AutoCloseable {

        private final ClientBoard board = mock(ClientBoard.class);
        private final ClientActions actions = mock(ClientActions.class);
        private final HeadlessUi screen;
        private final PickerMouse mouse;

        Page() {
            when(board.clients()).thenReturn(IntStream.rangeClosed(1, CLIENTS).mapToObj(Page::client).toList());
            when(board.catalog()).thenReturn(SCRIPTS);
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
            ImGui.getIO().addKeyEvent(key, true);
            screen.frame();
            ImGui.getIO().addKeyEvent(key, false);
            screen.frame();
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
