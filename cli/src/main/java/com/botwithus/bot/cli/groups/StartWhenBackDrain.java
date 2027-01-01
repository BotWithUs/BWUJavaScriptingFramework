package com.botwithus.bot.cli.groups;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.cli.StartRefusal;
import com.botwithus.bot.core.runtime.JarLoadOutcome;
import com.botwithus.bot.core.runtime.ScriptRunner;
import com.botwithus.bot.core.runtime.ScriptRuntime;
import com.botwithus.bot.core.runtime.StartOutcome;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Starts what the {@link StartWhenBackQueue} holds for a client once it is back.
 *
 * <p>The host calls {@link #clientBack} every time it reads the account of a
 * client, so a queued start happens when the client is identified on a new
 * pipe, when its pipe recovers from a drop, and, for a script that was not
 * installed at those moments, on a later read once it is.</p>
 *
 * <p>A start is dequeued once the script has been started on the client, was already
 * running there, or waits there for its last run to end. A script that is not installed,
 * or that cannot start because the client has gone again, stays queued. So does one that was
 * unloaded: a later read finds or loads another copy, once the last run of this one has
 * ended. One that was cut off is dequeued, since it cannot start again.</p>
 */
public final class StartWhenBackDrain {

    private static final String PREFIX = "[StartWhenBack] ";

    private final StartWhenBackQueue queue;
    private final Function<String, Optional<ScriptRuntime>> runtimeOnPipe;
    private final Supplier<List<BotScript>> loadScripts;
    private final Executor executor;
    private final Consumer<String> report;

    /**
     * @param runtimeOnPipe the script runtime of the live connection on a pipe
     * @param loadScripts   loads the installed scripts; called only when a
     *                      queued script is not registered on the client yet
     * @param executor      runs each drain; it may block while scripts load
     * @param report        told, in words for the user, what a drain did
     */
    public StartWhenBackDrain(StartWhenBackQueue queue, Function<String, Optional<ScriptRuntime>> runtimeOnPipe,
                              Supplier<List<BotScript>> loadScripts, Executor executor, Consumer<String> report) {
        this.queue = queue;
        this.runtimeOnPipe = runtimeOnPipe;
        this.loadScripts = loadScripts;
        this.executor = executor;
        this.report = report;
    }

    /**
     * The client on {@code pipe} was read and is on account {@code accountUuid}.
     * Drains what is queued for it on the executor. Returns at once, and does
     * nothing when nothing is queued for the account.
     */
    public void clientBack(String pipe, String accountUuid) {
        if (queue.forAccount(accountUuid).isEmpty()) {
            return;
        }
        executor.execute(() -> drain(pipe, accountUuid));
    }

    /**
     * Starts every script queued for {@code accountUuid} on the client on
     * {@code pipe}, now, on this thread.
     *
     * @return the starts that were made and dequeued
     */
    public List<QueuedStart> drain(String pipe, String accountUuid) {
        List<QueuedStart> pending = queue.forAccount(accountUuid);
        Optional<ScriptRuntime> runtime = pending.isEmpty() ? Optional.empty() : runtimeOnPipe.apply(pipe);
        if (runtime.isEmpty()) {
            return List.of();
        }
        Supplier<List<BotScript>> scripts = once(loadScripts);
        List<QueuedStart> started = new ArrayList<>();
        for (QueuedStart entry : pending) {
            Optional<ScriptRunner> runner = findOrRegister(runtime.get(), entry.script(), scripts);
            if (runner.isEmpty()) {
                report.accept(PREFIX + entry.script() + " is not installed; still waiting to start it on "
                        + pipe + ".");
                continue;
            }
            StartOutcome outcome = runner.get().requestStart();
            report.accept(PREFIX + wordsFor(outcome, runner.get().getScriptName(), pipe));
            if (staysQueued(outcome)) {
                continue;
            }
            queue.dequeue(accountUuid, entry.script());
            if (StartRefusal.of(outcome).isEmpty()) {
                started.add(entry);
            }
        }
        return started;
    }

    /**
     * Only while the client is gone or the script was unloaded. A start that waits
     * for the last run is left to the runner: were it queued as well, a stop meanwhile
     * would be undone by the next drain.
     */
    private static boolean staysQueued(StartOutcome outcome) {
        return switch (outcome) {
            case StartOutcome.ClientDown _, StartOutcome.Removed _ -> true;
            case StartOutcome.Started _, StartOutcome.Waiting _, StartOutcome.AlreadyRunning _,
                 StartOutcome.CutOff _ -> false;
        };
    }

    private static String wordsFor(StartOutcome outcome, String script, String pipe) {
        return switch (outcome) {
            case StartOutcome.Started _ -> "Started " + script + " on " + pipe + ".";
            case StartOutcome.Waiting _ -> script + " starts on " + pipe + " once its last run has ended.";
            case StartOutcome.AlreadyRunning _ -> script + " is already running on " + pipe + ".";
            case StartOutcome.ClientDown down -> "Still waiting to start " + script + " on " + pipe + ": "
                    + down.why().whyDown() + ".";
            case StartOutcome.Removed removed -> "Still waiting to start " + script + " on " + pipe
                    + (removed.isStillEnding() ? ": its last run has not ended yet."
                            : ": its scripts were just unloaded.");
            case StartOutcome.CutOff _ -> "Not starting " + script + " on " + pipe + ": "
                    + StartRefusal.reasonOf(outcome).orElseThrow();
        };
    }

    private static Optional<ScriptRunner> findOrRegister(ScriptRuntime runtime, String script,
                                                         Supplier<List<BotScript>> scripts) {
        Optional<ScriptRunner> runner = loaded(runtime, script);
        if (runner.isPresent()) {
            return runner;
        }
        // Only this one: another may have a copy here that was unloaded and has not ended yet.
        scripts.get().stream()
                .filter(copy -> JarLoadOutcome.nameOf(copy).equalsIgnoreCase(script))
                .forEach(runtime::registerScript);
        return loaded(runtime, script);
    }

    /** Passes over a copy that was unloaded and has ended but is still listed. */
    private static Optional<ScriptRunner> loaded(ScriptRuntime runtime, String script) {
        return Optional.ofNullable(runtime.findRunner(script)).filter(runner -> !runner.needsNewCopy());
    }

    /** {@code source}, asked at most once however often the result is. */
    private static Supplier<List<BotScript>> once(Supplier<List<BotScript>> source) {
        List<List<BotScript>> loaded = new ArrayList<>(1);
        return () -> {
            if (loaded.isEmpty()) {
                loaded.add(source.get());
            }
            return loaded.getFirst();
        };
    }
}
