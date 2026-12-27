package com.botwithus.bot.core.window;

import java.util.List;
import java.util.OptionalLong;

/**
 * A visible top-level window of a game's process that no other window owns, so
 * one that may be the game's. The game's process can show others: Windows
 * itself puts some there, such as an input indicator of no size.
 *
 * @param handle      the Win32 window
 * @param isMinimised whether it is minimised, when its client area is empty whatever its size
 * @param area        how many pixels it draws into, or where that is none, as for a minimised one, how many
 *                    it covers when neither minimised nor maximised
 */
record CandidateWindow(long handle, boolean isMinimised, long area) {

    /**
     * The largest of {@code windows}, the first of them where several are, or
     * empty when none can be the game's. A window of no size shows nothing, so
     * it is not the game's, unless it is minimised: Windows may not know the
     * size of that one, so it is taken when there is no other.
     */
    static OptionalLong largest(List<CandidateWindow> windows) {
        CandidateWindow best = null;
        for (CandidateWindow window : windows) {
            boolean canBeGame = window.isMinimised() || window.area() > 0;
            if (canBeGame && (best == null || window.area() > best.area())) {
                best = window;
            }
        }
        return best == null ? OptionalLong.empty() : OptionalLong.of(best.handle());
    }
}
