package com.botwithus.bot.cli.gui.usermode.board;

import com.botwithus.bot.core.runtime.ScriptRunner;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;

/**
 * Each runner's script details, for its card row. Reading them runs script code
 * ({@code getConfigFields()} and {@code getUI()}), which is too much to do on
 * every frame, so a runner is read again only when its script starts or stops
 * and otherwise once per {@link #REFRESH}. The refresh matters: a runner is
 * reused across restarts, and a script may build its settings or its UI in
 * {@code onStart}, which finishes some time after the script counts as running.
 * Render thread only.
 */
final class RunnerInfos {

    /** How long a runner's details are shown before they are read again. */
    static final Duration REFRESH = Duration.ofSeconds(1);

    /** Which run a runner is in; {@code startedAt} is null before its first. */
    private record Run(boolean isRunning, Instant startedAt) {
        static Run of(ScriptRunner runner) {
            return new Run(runner.isRunning(), runner.lastStartedAt());
        }
    }

    private record Cached(ScriptInfo info, Run run, Instant at) {
        /** A clock set back also makes the details due, or they would wait for it to catch up. */
        boolean isDue(Run current, Instant now) {
            return !run.equals(current) || now.isBefore(at) || !now.isBefore(at.plus(REFRESH));
        }
    }

    private final Map<ScriptRunner, Cached> byRunner = new HashMap<>();

    /**
     * The details of {@code runner}'s script.
     *
     * @param read reads them from the script; called only when due
     */
    ScriptInfo of(ScriptRunner runner, Function<ScriptRunner, ScriptInfo> read, Instant now) {
        Run run = Run.of(runner);
        Cached cached = byRunner.get(runner);
        if (cached == null || cached.isDue(run, now)) {
            cached = new Cached(read.apply(runner), run, now);
            byRunner.put(runner, cached);
        }
        return cached.info();
    }

    /** Drops every runner not in {@code runners}. */
    void retain(Collection<ScriptRunner> runners) {
        byRunner.keySet().retainAll(runners);
    }
}
