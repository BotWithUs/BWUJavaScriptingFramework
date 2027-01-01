package com.botwithus.bot.cli.gui.notify;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.cli.CliContext;
import com.botwithus.bot.cli.Connection;
import com.botwithus.bot.cli.StartRefusal;
import com.botwithus.bot.cli.events.ClientRef;
import com.botwithus.bot.cli.events.HostEvent.ScriptStartRefused;
import com.botwithus.bot.core.runtime.JarLoadOutcome;
import com.botwithus.bot.core.runtime.ScriptRunner;
import com.botwithus.bot.core.runtime.StartOutcome;

import java.time.Clock;

/**
 * Starts a script because the user clicked it, and tells them if that is refused: on the
 * console, and with a toast through the host event bus.
 *
 * <p>Only for clicks. Auto-start, reloads and queued starts ask the runner themselves, or
 * they would raise a toast each time they try.</p>
 *
 * <p>Callable from any thread. Nothing here waits: the bus only queues the event.</p>
 */
public final class ClickedStart {

    private final CliContext ctx;
    private final Clock clock;

    /** @param clock stamps the refusals */
    public ClickedStart(CliContext ctx, Clock clock) {
        this.ctx = ctx;
        this.clock = clock;
    }

    /** Starts {@code runner}, which is on {@code conn}. */
    public void run(Connection conn, ScriptRunner runner) {
        tell(runner.requestStart(), runner.getScriptName(), conn.getName());
    }

    /** Registers {@code script} on {@code conn} unless one of that name is there, and starts it. */
    public void start(Connection conn, BotScript script) {
        tell(conn.getRuntime().startScript(script), JarLoadOutcome.nameOf(script), conn.getName());
    }

    private void tell(StartOutcome outcome, String script, String pipe) {
        StartRefusal.of(outcome, script, pipe).ifPresent(line -> ctx.out().println(line));
        if (isUnpublished(outcome)) {
            StartRefusal.of(outcome).ifPresent(why -> ctx.getHostEvents().publish(new ScriptStartRefused(
                    new ClientRef(ctx.clientKeyOf(pipe), pipe), script, why, clock.instant())));
        }
    }

    /** Whether {@code outcome} is a refusal the runner does not report to the host by itself. */
    private static boolean isUnpublished(StartOutcome outcome) {
        return switch (outcome) {
            case StartOutcome.CutOff _, StartOutcome.Removed _ -> true;
            case StartOutcome.ClientDown _, StartOutcome.Started _, StartOutcome.Waiting _,
                 StartOutcome.AlreadyRunning _ -> false;
        };
    }
}
