package com.botwithus.bot.cli.gui.inspector;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Which games may own a pinned overlay as they stop and start responding, frame
 * by frame, on a desktop and a clock the test sets.
 */
class HungGamesTest {

    private static final long GAME = 11L;
    private static final long OTHER_GAME = 22L;
    private static final long NEW_WINDOW = 33L;
    private static final long FRAME_NANOS = 16_666_667L;
    /** More frames than a game must respond for before it may own again. */
    private static final int STEADY_FRAMES = Math.toIntExact(HungGames.STEADY_NANOS / FRAME_NANOS) + 2;
    private static final int MANY_FRAMES = 1_000;

    private final Set<Long> hung = new HashSet<>();
    private long now;
    private final HungGames games = new HungGames(hung::contains, () -> now);

    private boolean frame(long game) {
        now += FRAME_NANOS;
        return games.mayOwn(game);
    }

    /** Runs {@code frames} frames; returns how often the answer changed from {@code before}. */
    private int changesOver(int frames, boolean before) {
        int changes = 0;
        boolean last = before;
        for (int i = 0; i < frames; i++) {
            boolean isAllowed = frame(GAME);
            changes += isAllowed == last ? 0 : 1;
            last = isAllowed;
        }
        return changes;
    }

    @Test
    void respondingGame_ownsFromTheFirstFrame() {
        assertTrue(frame(GAME));
        assertEquals(0, changesOver(MANY_FRAMES, true));
    }

    @Test
    void gameThatHangs_ownsNothing_fromThatFrame_howeverLong() {
        assertTrue(frame(GAME));
        hung.add(GAME);

        assertFalse(frame(GAME));
        assertEquals(0, changesOver(MANY_FRAMES, false));
    }

    @Test
    void pinnedWhileTheGameIsHung_isNotOwned_untilItHasRecovered() {
        hung.add(GAME);
        assertFalse(frame(GAME));
        hung.clear();

        assertEquals(1, changesOver(STEADY_FRAMES, false));
        assertTrue(frame(GAME));
    }

    @Test
    void gameThatRecovers_ownsAgain_onceItHasRespondedForASecond() {
        hung.add(GAME);
        assertFalse(frame(GAME));
        hung.clear();

        now += HungGames.STEADY_NANOS - 1;
        assertFalse(games.mayOwn(GAME));
        now++;
        assertTrue(games.mayOwn(GAME));
        assertEquals(0, changesOver(MANY_FRAMES, true));
    }

    @Test
    void gameGoingInAndOutOfAHang_neverOwns_untilItSettles() {
        assertTrue(frame(GAME));
        hung.add(GAME);
        assertFalse(frame(GAME));

        for (int i = 0; i < MANY_FRAMES; i++) {
            if (i % 2 == 0) {
                hung.remove(GAME);
            } else {
                hung.add(GAME);
            }
            assertFalse(frame(GAME), "frame " + i);
        }
        hung.clear();

        assertEquals(1, changesOver(STEADY_FRAMES, false));
    }

    @Test
    void oneGameHung_leavesTheOthersOwning() {
        hung.add(GAME);

        for (int i = 0; i < MANY_FRAMES; i++) {
            assertAll(
                    () -> assertFalse(frame(GAME)),
                    () -> assertTrue(frame(OTHER_GAME)));
        }
    }

    @Test
    void newWindowOfAGameWhoseOldOneHung_ownsAtOnce() {
        hung.add(GAME);
        assertFalse(frame(GAME));

        assertTrue(frame(NEW_WINDOW));
    }
}
