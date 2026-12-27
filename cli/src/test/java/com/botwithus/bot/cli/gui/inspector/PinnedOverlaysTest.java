package com.botwithus.bot.cli.gui.inspector;

import com.botwithus.bot.cli.gui.inspector.PinnedOverlays.Applied;
import com.botwithus.bot.cli.gui.inspector.PinnedOverlays.OnGame;
import com.botwithus.bot.cli.gui.inspector.PinnedOverlays.Visibility;
import com.botwithus.bot.core.window.ClientArea;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Whether a pinned window is drawn, hidden or unpinned as its game's window and
 * process come and go, and owned by that window as the game stops and starts
 * responding, frame by frame, on a desktop and a clock the test sets.
 */
class PinnedOverlaysTest {

    private static final String TITLE = "Example Script on Oakheart";
    private static final String OTHER_TITLE = "Example Script on Fernmoss";
    private static final long GAME = 4120L;
    private static final long OTHER_GAME = 9001L;
    private static final long WINDOW = 11L;
    private static final long NEW_WINDOW = 22L;
    private static final long OTHER_WINDOW = 33L;
    private static final long NO_OWNER = 0L;
    /** The pinned window's own OS window, new and with nothing set on it yet. */
    private static final Applied NEW_OVERLAY = new Applied(71L, 72L, false, 1f, NO_OWNER);
    private static final ClientArea AREA = new ClientArea(100, 50, 800, 600);
    private static final long FRAME_NANOS = 16_666_667L;
    /** Just over a second of frames: a change in the game is noticed within this many. */
    private static final int NOTICED_WITHIN = 62;
    private static final int TEN_MINUTES = 36_000;

    private final FakeDesktop desktop = new FakeDesktop();
    private long now;
    /** What the window pinned on each game window was last given. */
    private final Map<Long, Applied> lastOn = new HashMap<>();
    private final PinnedOverlays overlays = new PinnedOverlays(desktop, () -> now);

    /** The windows and processes a test says there are, and how often they were asked about. */
    private static final class FakeDesktop implements PinnedOverlays.GameProbe {

        private final Set<Long> running = new HashSet<>();
        private final Map<Long, Long> windowOf = new HashMap<>();
        private final Set<Long> minimised = new HashSet<>();
        private final Set<Long> hung = new HashSet<>();
        private int lookups;
        private int processChecks;
        /** The window whose client area was last asked for. */
        private long lastPlacedOn;

        @Override
        public OptionalLong mainWindowOf(long pid) {
            lookups++;
            return windowOf.containsKey(pid) ? OptionalLong.of(windowOf.get(pid)) : OptionalLong.empty();
        }

        @Override
        public boolean isWindowOf(long window, long pid) {
            lookups++;
            return windowOf.containsKey(pid) && windowOf.get(pid) == window;
        }

        @Override
        public Optional<ClientArea> shownClientArea(long window) {
            lookups++;
            lastPlacedOn = window;
            return minimised.contains(window) ? Optional.empty() : Optional.of(AREA);
        }

        @Override
        public boolean isHung(long window) {
            return hung.contains(window);
        }

        @Override
        public boolean isAlive(long pid) {
            processChecks++;
            return running.contains(pid);
        }

        void start(long pid) {
            running.add(pid);
        }

        void show(long pid, long window) {
            windowOf.put(pid, window);
        }

        void closeWindow(long pid) {
            windowOf.remove(pid);
        }

        void exit(long pid) {
            windowOf.remove(pid);
            running.remove(pid);
        }
    }

    /** One frame of the window pinned to {@link #GAME}. */
    private Visibility frame() {
        now += FRAME_NANOS;
        overlays.beginFrame();
        return overlays.visibility(TITLE, OptionalLong.of(GAME));
    }

    private void assertEveryFrame(Visibility expected, int frames) {
        for (int i = 0; i < frames; i++) {
            assertEquals(expected, frame(), "frame " + i);
        }
    }

    /** Runs frames, each {@code meanwhile} until the first that is {@code awaited}, which must come in time. */
    private void assertBecomes(Visibility awaited, Visibility meanwhile) {
        for (int i = 0; i < NOTICED_WITHIN; i++) {
            Visibility seen = frame();
            if (seen == awaited) {
                return;
            }
            assertEquals(meanwhile, seen, "frame " + i);
        }
        assertEquals(awaited, frame(), "still not after " + NOTICED_WITHIN + " frames");
    }

    private void assertPinnedOn(long window) {
        assertAll(
                () -> assertEquals(window, desktop.lastPlacedOn),
                () -> assertNotSame(aboveAllClass(), overlays.windowClass(TITLE, false)));
    }

    /** The class of a window pinned above every window: any title not on a game this frame has it. */
    private Object aboveAllClass() {
        return overlays.windowClass("on no game", false);
    }

    /** What a window pinned to the game window {@code game}, letting the mouse through, should have now. */
    private Applied wantedOn(long game) {
        return wantedOn(game, false);
    }

    /** As above, taking the mouse if {@code isInteractive}. Starts from its last result, as the product does. */
    private Applied wantedOn(long game, boolean isInteractive) {
        Applied last = lastOn.getOrDefault(game, NEW_OVERLAY);
        Applied wanted = overlays.wanted(last.handle(), last, true, isInteractive, new OnGame(game, AREA));
        lastOn.put(game, wanted);
        return wanted;
    }

    private void startShowing(long window) {
        desktop.start(GAME);
        desktop.show(GAME, window);
        assertEquals(Visibility.SHOWN, frame());
        assertPinnedOn(window);
    }

    @Test
    void pinnedAboveEveryWindow_isShown_withoutLookingAnythingUp() {
        for (int i = 0; i < NOTICED_WITHIN; i++) {
            now += FRAME_NANOS;
            overlays.beginFrame();
            assertEquals(Visibility.SHOWN, overlays.visibility(TITLE, OptionalLong.empty()));
        }

        assertAll(
                () -> assertEquals(0, desktop.lookups),
                () -> assertEquals(0, desktop.processChecks));
    }

    @Test
    void gameShowing_isShownOnIt_withoutCheckingItsProcess() {
        startShowing(WINDOW);

        assertEveryFrame(Visibility.SHOWN, TEN_MINUTES);

        assertPinnedOn(WINDOW);
        assertEquals(0, desktop.processChecks);
    }

    @Test
    void gameMinimised_isHidden_howeverLong_andShownOnceRestored() {
        startShowing(WINDOW);
        desktop.minimised.add(WINDOW);

        assertEveryFrame(Visibility.HIDDEN, TEN_MINUTES);
        desktop.minimised.clear();

        assertEquals(Visibility.SHOWN, frame());
        assertPinnedOn(WINDOW);
    }

    @Test
    void windowGone_processAlive_isHidden_howeverLong_andFollowsTheNewWindow() {
        startShowing(WINDOW);
        desktop.closeWindow(GAME);

        assertEveryFrame(Visibility.HIDDEN, TEN_MINUTES);
        desktop.show(GAME, NEW_WINDOW);

        assertBecomes(Visibility.SHOWN, Visibility.HIDDEN);
        assertPinnedOn(NEW_WINDOW);
    }

    @Test
    void windowAndProcessGoneTogether_isGameGone_atOnce() {
        startShowing(WINDOW);
        desktop.exit(GAME);

        assertEquals(Visibility.GAME_GONE, frame());
    }

    @Test
    void windowGone_processExitsAFrameLater_isGameGone() {
        startShowing(WINDOW);
        desktop.closeWindow(GAME);
        assertEquals(Visibility.HIDDEN, frame());
        desktop.exit(GAME);

        assertBecomes(Visibility.GAME_GONE, Visibility.HIDDEN);
    }

    @Test
    void windowGone_processExitsMuchLater_isGameGone() {
        startShowing(WINDOW);
        desktop.closeWindow(GAME);
        assertEveryFrame(Visibility.HIDDEN, TEN_MINUTES);
        desktop.exit(GAME);

        assertBecomes(Visibility.GAME_GONE, Visibility.HIDDEN);
    }

    @Test
    void windowReplaced_thenGone_processExitsLater_isGameGone() {
        startShowing(WINDOW);
        desktop.closeWindow(GAME);
        assertEquals(Visibility.HIDDEN, frame());
        desktop.show(GAME, NEW_WINDOW);
        assertBecomes(Visibility.SHOWN, Visibility.HIDDEN);
        desktop.closeWindow(GAME);
        assertEveryFrame(Visibility.HIDDEN, NOTICED_WITHIN);
        desktop.exit(GAME);

        assertBecomes(Visibility.GAME_GONE, Visibility.HIDDEN);
    }

    @Test
    void windowNeverFound_processAlive_isShownAboveEveryWindow_untilTheGameShowsOne() {
        desktop.start(GAME);

        assertEveryFrame(Visibility.SHOWN, TEN_MINUTES);
        assertSame(aboveAllClass(), overlays.windowClass(TITLE, false));
        desktop.show(GAME, WINDOW);
        assertEveryFrame(Visibility.SHOWN, NOTICED_WITHIN);

        assertPinnedOn(WINDOW);
    }

    @Test
    void windowNeverFound_processExits_isGameGone() {
        desktop.start(GAME);
        assertEveryFrame(Visibility.SHOWN, TEN_MINUTES);
        desktop.exit(GAME);

        assertBecomes(Visibility.GAME_GONE, Visibility.SHOWN);
    }

    @Test
    void pinnedAfterTheProcessExited_isGameGone_atOnce() {
        assertEquals(Visibility.GAME_GONE, frame());
    }

    @Test
    void oneGameExiting_leavesAWindowPinnedToAnother() {
        startShowing(WINDOW);
        desktop.start(OTHER_GAME);
        desktop.show(OTHER_GAME, OTHER_WINDOW);
        assertEquals(Visibility.SHOWN, overlays.visibility(OTHER_TITLE, OptionalLong.of(OTHER_GAME)));
        desktop.closeWindow(GAME);
        assertEquals(Visibility.HIDDEN, frame());
        desktop.exit(GAME);

        assertBecomes(Visibility.GAME_GONE, Visibility.HIDDEN);

        assertEquals(Visibility.SHOWN, overlays.visibility(OTHER_TITLE, OptionalLong.of(OTHER_GAME)));
    }

    @Test
    void whileThereIsNoWindow_theProcessIsCheckedAboutOnceASecond() {
        startShowing(WINDOW);
        desktop.closeWindow(GAME);

        assertEveryFrame(Visibility.HIDDEN, TEN_MINUTES);

        int seconds = Math.toIntExact(TEN_MINUTES * FRAME_NANOS / 1_000_000_000L);
        assertTrue(desktop.processChecks > seconds / 2 && desktop.processChecks <= seconds + 1,
                desktop.processChecks + " checks in " + seconds + " seconds");
    }

    @ParameterizedTest(name = "interactive: {0}")
    @ValueSource(booleans = {false, true})
    void gameHung_doesNotOwnItsWindow_untilItHasRespondedForASecond(boolean isInteractive) {
        assertEquals(WINDOW, wantedOn(WINDOW, isInteractive).owner(), "owner while the game responds");
        desktop.hung.add(WINDOW);
        for (int i = 0; i < NOTICED_WITHIN; i++) {
            now += FRAME_NANOS;
            assertEquals(NO_OWNER, wantedOn(WINDOW, isInteractive).owner(), "owner in hung frame " + i);
        }
        desktop.hung.clear();

        now += HungGames.STEADY_NANOS - 1;
        assertEquals(NO_OWNER, wantedOn(WINDOW, isInteractive).owner(), "owner just before a second");
        now++;
        assertEquals(WINDOW, wantedOn(WINDOW, isInteractive).owner(), "owner after a second");
    }

    @Test
    void oneOfTwoGamesHung_onlyThatOneLosesItsWindow() {
        assertEquals(WINDOW, wantedOn(WINDOW).owner());
        assertEquals(OTHER_WINDOW, wantedOn(OTHER_WINDOW).owner());
        desktop.hung.add(WINDOW);

        assertAll(
                () -> assertEquals(NO_OWNER, wantedOn(WINDOW).owner(), "owner on the hung game"),
                () -> assertEquals(OTHER_WINDOW, wantedOn(OTHER_WINDOW).owner(), "owner on the other game"));
    }

    @Test
    void gameHung_windowStaysOnIt_unowned_notTopmost() {
        startShowing(WINDOW);
        assertEquals(WINDOW, wantedOn(WINDOW).owner());
        desktop.hung.add(WINDOW);

        assertEquals(Visibility.SHOWN, frame());

        assertPinnedOn(WINDOW);
        assertEquals(new Applied(NEW_OVERLAY.handle(), NEW_OVERLAY.window(), false,
                PinnedOverlays.PINNED_OPACITY, NO_OWNER), wantedOn(WINDOW));
    }
}
