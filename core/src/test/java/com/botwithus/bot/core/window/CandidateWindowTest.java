package com.botwithus.bot.core.window;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.OptionalLong;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Which of the windows a game's process shows is taken for the game's, on any platform. */
class CandidateWindowTest {

    private static final long GAME = 10L;
    private static final long OTHER = 20L;
    private static final long GAME_AREA = 1920L * 1080;
    private static final long SMALL_AREA = 300L * 200;

    @Test
    void largest_noWindow_isEmpty() {
        assertEquals(OptionalLong.empty(), CandidateWindow.largest(List.of()));
    }

    @Test
    void largest_onlyAWindowOfNoSize_isEmpty() {
        assertEquals(OptionalLong.empty(), CandidateWindow.largest(List.of(shown(OTHER, 0))));
    }

    @Test
    void largest_shownGame_isFoundInAnyOrder() {
        assertGameIsFound(shown(GAME, GAME_AREA), shown(OTHER, 0));
        assertGameIsFound(shown(GAME, GAME_AREA), shown(OTHER, SMALL_AREA));
        assertGameIsFound(shown(GAME, 1), shown(OTHER, 0));
    }

    @Test
    void largest_minimisedGame_isFoundInAnyOrder() {
        assertGameIsFound(minimised(GAME, GAME_AREA), shown(OTHER, 0));
        assertGameIsFound(minimised(GAME, GAME_AREA), shown(OTHER, SMALL_AREA));
        assertGameIsFound(minimised(GAME, 0), shown(OTHER, 0));
    }

    @Test
    void largest_minimisedGameOfUnknownSize_isFoundAlone() {
        assertEquals(OptionalLong.of(GAME), CandidateWindow.largest(List.of(minimised(GAME, 0))));
    }

    @Test
    void largest_equalWindows_isTheTopmost() {
        assertEquals(OptionalLong.of(GAME),
                CandidateWindow.largest(List.of(shown(GAME, GAME_AREA), shown(OTHER, GAME_AREA))));
    }

    private static void assertGameIsFound(CandidateWindow game, CandidateWindow other) {
        assertAll(game + " with " + other,
                () -> assertEquals(OptionalLong.of(GAME), CandidateWindow.largest(List.of(game, other))),
                () -> assertEquals(OptionalLong.of(GAME), CandidateWindow.largest(List.of(other, game))));
    }

    private static CandidateWindow shown(long handle, long area) {
        return new CandidateWindow(handle, false, area);
    }

    private static CandidateWindow minimised(long handle, long area) {
        return new CandidateWindow(handle, true, area);
    }
}
