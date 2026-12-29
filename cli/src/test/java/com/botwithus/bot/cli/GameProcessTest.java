package com.botwithus.bot.cli;

import org.junit.jupiter.api.Test;

import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Whether the game behind a pipe has ended or crashed. */
class GameProcessTest {

    private static final long PID = 14_208;

    @Test
    void aProcessThatEnded_staysEnded_whenItsPidIsUsedAgain() {
        AtomicBoolean isAlive = new AtomicBoolean(true);
        GameProcess game = new GameProcess(OptionalLong.of(PID), pid -> isAlive.get());
        assertFalse(game.hasEnded());

        isAlive.set(false);
        assertTrue(game.hasEnded());
        isAlive.set(true);

        assertTrue(game.hasEnded());
    }

    @Test
    void aCrash_countsOnlyOnceTheProcessHasEnded_andOnlyForThisPid() {
        AtomicBoolean isAlive = new AtomicBoolean(true);
        GameProcess game = new GameProcess(OptionalLong.of(PID), pid -> isAlive.get());
        game.setCrashes(pid -> pid == PID);
        assertFalse(game.hasCrashed());

        isAlive.set(false);
        assertTrue(game.hasCrashed());

        game.setCrashes(pid -> pid != PID);
        assertFalse(game.hasCrashed());
    }

    @Test
    void aProcessTheHostNeverSaw_isUnknown_notEnded() {
        GameProcess game = new GameProcess(OptionalLong.of(PID), pid -> false);
        game.setCrashes(pid -> true);

        assertAll(() -> assertFalse(game.hasEnded()), () -> assertFalse(game.hasCrashed()));
    }

    @Test
    void aPipeNameWithNoPid_isNeverSaidToHaveEnded() {
        GameProcess game = new GameProcess("BotWithUs");
        game.setCrashes(pid -> true);

        assertAll(() -> assertFalse(game.hasEnded()), () -> assertFalse(game.hasCrashed()));
    }

    @Test
    void theRealCheck_seesThisProcess() {
        assertFalse(new GameProcess("BotWithUs_" + ProcessHandle.current().pid()).hasEnded());
    }
}
