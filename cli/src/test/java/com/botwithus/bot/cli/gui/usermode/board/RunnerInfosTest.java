package com.botwithus.bot.cli.gui.usermode.board;

import com.botwithus.bot.core.runtime.ScriptRunner;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * When a runner's script details are read again. Each reading returns a new
 * settings count, so the count shown says which reading it came from.
 */
class RunnerInfosTest {

    private static final Instant T0 = Instant.parse("2026-09-26T12:00:00Z");
    private static final Instant ALMOST_DUE = T0.plus(RunnerInfos.REFRESH).minusMillis(1);

    private final RunnerInfos infos = new RunnerInfos();
    private int readings;

    // Fails if script code runs every frame (2 on the second line) or never again (1 on the third).
    @Test
    void theDetails_areReusedUntilTheyAreASecondOld() {
        ScriptRunner runner = runner(true, T0);

        assertAll(
                () -> assertEquals(1, shown(runner, T0)),
                () -> assertEquals(1, shown(runner, ALMOST_DUE)),
                () -> assertEquals(2, shown(runner, T0.plus(RunnerInfos.REFRESH))));
    }

    // Fails if a start or a stop waits for the second to pass.
    @Test
    void aStartAndAStop_areEachReadAtOnce() {
        ScriptRunner runner = runner(false, null);
        shown(runner, T0);

        when(runner.isRunning()).thenReturn(true);
        when(runner.lastStartedAt()).thenReturn(T0);
        assertEquals(2, shown(runner, T0));

        when(runner.isRunning()).thenReturn(false);
        assertEquals(3, shown(runner, T0));
    }

    // Fails if only the running flag is compared: a stop and start between two frames leaves it true.
    @Test
    void aRestartBetweenTwoFrames_isReadAtOnce() {
        ScriptRunner runner = runner(true, T0);
        shown(runner, T0);

        when(runner.lastStartedAt()).thenReturn(T0.plusMillis(1));

        assertEquals(2, shown(runner, T0.plusMillis(1)));
    }

    // Fails if the old details stay until the clock catches up with the old reading.
    @Test
    void aClockSetBack_isReadAtOnce() {
        ScriptRunner runner = runner(true, T0);
        shown(runner, T0);

        assertEquals(2, shown(runner, T0.minusSeconds(1)));
    }

    // Fails if a dropped runner is still remembered, or if dropping one forgets the others.
    @Test
    void retain_forgetsOnlyTheRunnersThatAreGone() {
        ScriptRunner kept = runner(true, T0);
        ScriptRunner gone = runner(true, T0);
        shown(kept, T0);
        shown(gone, T0);

        infos.retain(List.of(kept));

        assertAll(
                () -> assertEquals(1, shown(kept, T0)),
                () -> assertEquals(3, shown(gone, T0)));
    }

    private int shown(ScriptRunner runner, Instant now) {
        return infos.of(runner, r -> ScriptInfo.of(null, "Example", ++readings, false), now).settingsCount();
    }

    private static ScriptRunner runner(boolean isRunning, Instant startedAt) {
        ScriptRunner runner = mock(ScriptRunner.class);
        when(runner.isRunning()).thenReturn(isRunning);
        when(runner.lastStartedAt()).thenReturn(startedAt);
        return runner;
    }
}
