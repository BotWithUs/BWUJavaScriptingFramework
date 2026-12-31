package com.botwithus.bot.cli.scripts;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.cli.StartRefusal;
import com.botwithus.bot.api.script.ManagementScript;
import com.botwithus.bot.core.runtime.ManagementScriptRunner;
import com.botwithus.bot.core.runtime.ManagementScriptRuntime;
import com.botwithus.bot.core.runtime.ScriptRunner;
import com.botwithus.bot.core.runtime.ScriptRuntime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * The one reload path for script JARs: the {@code reload} command, the Reload
 * buttons and the folder watcher all go through it.
 *
 * <p>A reload of clients runs in phases. It first notes which scripts each
 * client is running, then stops every client, then loads a fresh set of
 * scripts per client and registers it, and only then starts what
 * {@link AfterReload} asks for. Stopping every client before the first load
 * matters: a load closes the class loaders of the previous one, so no script
 * may still be running when it happens.</p>
 *
 * <p>Every client gets its own instances: a script object holds per-run
 * state, so one instance registered on two clients would share it.</p>
 *
 * <p>A Store script that no new instance could be made of stays on a client that has
 * it: the client keeps the instance it had, as a stop and start would, unless that
 * instance's last run did not end.</p>
 */
public final class ScriptReloader {

    private static final Logger log = LoggerFactory.getLogger(ScriptReloader.class);

    private final Supplier<List<BotScript>> loadScripts;
    private final Predicate<Class<?>> isStoreScript;
    private final Supplier<List<ManagementScript>> loadManagementScripts;

    /**
     * @param loadScripts           one load pass over {@code scripts/}; called once per client
     * @param isStoreScript         whether a class is a script the host's Store shelf holds
     * @param loadManagementScripts one load pass over {@code scripts/management/}
     */
    public ScriptReloader(Supplier<List<BotScript>> loadScripts, Predicate<Class<?>> isStoreScript,
                          Supplier<List<ManagementScript>> loadManagementScripts) {
        this.loadScripts = loadScripts;
        this.isStoreScript = isStoreScript;
        this.loadManagementScripts = loadManagementScripts;
    }

    /**
     * Reloads {@code targets}. With no targets it still runs one load pass,
     * so the failed-load list and the catalogue reflect the folder.
     */
    public ReloadSummary reload(List<ReloadTarget> targets, AfterReload after) {
        List<RunningPair> wasRunning = runningOn(targets);
        List<Stopped> stopped = new ArrayList<>();
        targets.forEach(target -> stopped.add(stop(target)));
        if (targets.isEmpty()) {
            loadScripts.get();
            return new ReloadSummary(after, List.of(), List.of(), List.of(), List.of(), List.of());
        }
        List<ReloadSummary.ClientReload> clients = new ArrayList<>();
        Map<String, Map<String, ScriptRunner>> registered = new HashMap<>();
        List<RunningPair> kept = new ArrayList<>();
        List<RunningPair> lost = new ArrayList<>();
        for (Stopped client : stopped) {
            ReloadTarget target = client.target();
            List<BotScript> scripts = withKept(client, loadScripts.get(), kept, lost);
            clients.add(new ReloadSummary.ClientReload(target.connection(), scripts.size()));
            registered.put(target.connection(), install(target.runtime(), scripts, after));
        }
        if (after != AfterReload.RESTART_RUNNING) {
            return new ReloadSummary(after, clients, List.of(), List.of(), kept, lost);
        }
        Restarts restarts = restart(wasRunning, registered);
        return new ReloadSummary(after, clients, restarts.restarted(), restarts.missing(), kept, lost);
    }

    /**
     * A client after its scripts were stopped.
     *
     * @param had   the runners it had, in order; none is registered any more
     * @param stuck those whose run did not end
     */
    private record Stopped(ReloadTarget target, List<ScriptRunner> had, List<ScriptRunner> stuck) {

        /** Whether nothing runs {@code runner}'s script object, so another runner may. */
        boolean hasEnded(ScriptRunner runner) {
            return !stuck.contains(runner) && !runner.isRunning() && !runner.isThreadAlive();
        }
    }

    private static Stopped stop(ReloadTarget target) {
        ScriptRuntime runtime = target.runtime();
        List<ScriptRunner> alreadyStuck = runtime.getQuarantined();
        List<ScriptRunner> had = runtime.getRunners().stream().filter(r -> !alreadyStuck.contains(r)).toList();
        runtime.stopAll();
        return new Stopped(target, had, runtime.getQuarantined());
    }

    /**
     * {@code fresh}, plus the instance {@code client} had of each Store script that is not
     * among them, in the place it had. Adds what was kept and lost to the two lists.
     */
    private List<BotScript> withKept(Stopped client, List<BotScript> fresh,
                                     List<RunningPair> kept, List<RunningPair> lost) {
        List<BotScript> scripts = new ArrayList<>(fresh);
        int next = 0;
        for (ScriptRunner old : client.had()) {
            int at = indexOf(scripts, old.getScriptName());
            if (at >= 0) {
                next = at + 1;
            } else if (isNotRemade(old.getScript(), fresh)) {
                RunningPair pair = new RunningPair(client.target().connection(), old.getScriptName());
                if (client.hasEnded(old)) {
                    scripts.add(next++, old.getScript());
                    kept.add(pair);
                    log.warn("{} keeps its loaded copy of Store script {}: a new one could not be made",
                            pair.connection(), pair.script());
                } else {
                    lost.add(pair);
                    log.warn("{} lost Store script {}: a new copy could not be made and its last run has not ended",
                            pair.connection(), pair.script());
                }
            }
        }
        return scripts;
    }

    /** Whether {@code old} is a script the Store shelf holds, with no build of it in {@code fresh}. */
    private boolean isNotRemade(BotScript old, List<BotScript> fresh) {
        String className = old.getClass().getName();
        return isStoreScript.test(old.getClass()) && fresh.stream().map(BotScript::getClass)
                .noneMatch(made -> made.getName().equals(className) && isStoreScript.test(made));
    }

    /** Where the script called {@code name} is in {@code scripts}; -1 if it is not there. */
    private static int indexOf(List<BotScript> scripts, String name) {
        return scripts.stream().map(ScriptRuntime::resolveScriptName).map(ScriptReloader::key).toList()
                .indexOf(key(name));
    }

    /** Reloads the management runtime, restarting as {@code after} says. */
    public ManagementReload reloadManagement(ManagementScriptRuntime runtime, AfterReload after) {
        List<String> wasRunning = runtime.getRunners().stream()
                .filter(runner -> runner.isStartWaiting() || runner.isRunning())
                .map(ManagementScriptRunner::getScriptName)
                .toList();
        runtime.stopAll();
        List<ManagementScript> scripts = loadManagementScripts.get();
        Map<String, ManagementScriptRunner> byName = new LinkedHashMap<>();
        for (ManagementScript script : scripts) {
            ManagementScriptRunner runner = runtime.registerScript(script);
            byName.putIfAbsent(key(runner.getScriptName()), runner);
        }
        List<String> toStart = switch (after) {
            case REGISTER_ONLY -> List.of();
            case RESTART_RUNNING -> wasRunning;
            case START_ALL -> byName.values().stream().map(ManagementScriptRunner::getScriptName).toList();
        };
        List<String> started = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        for (String name : toStart) {
            ManagementScriptRunner runner = byName.get(key(name));
            if (runner == null) {
                missing.add(name);
            } else {
                runner.start();
                started.add(name);
            }
        }
        List<String> restarted = after == AfterReload.RESTART_RUNNING ? started : List.of();
        return new ManagementReload(after, scripts.size(), restarted, missing);
    }

    private static List<RunningPair> runningOn(List<ReloadTarget> targets) {
        List<RunningPair> running = new ArrayList<>();
        for (ReloadTarget target : targets) {
            for (ScriptRunner runner : target.runtime().getRunners()) {
                if (runner.isStartWaiting() || runner.isRunning()) {
                    running.add(new RunningPair(target.connection(), runner.getScriptName()));
                }
            }
        }
        return running;
    }

    /** Registers {@code scripts} on {@code runtime}, starting them all for {@link AfterReload#START_ALL}. */
    private static Map<String, ScriptRunner> install(ScriptRuntime runtime, List<BotScript> scripts,
                                                     AfterReload after) {
        if (after == AfterReload.START_ALL) {
            runtime.startAll(scripts);
            return Map.of();
        }
        Map<String, ScriptRunner> byName = new HashMap<>();
        for (BotScript script : scripts) {
            ScriptRunner runner = runtime.registerScript(script);
            if (runner != null) {
                byName.putIfAbsent(key(runner.getScriptName()), runner);
            }
        }
        return byName;
    }

    private record Restarts(List<RunningPair> restarted, List<RunningPair> missing) {}

    private static Restarts restart(List<RunningPair> wasRunning,
                                    Map<String, Map<String, ScriptRunner>> registered) {
        List<RunningPair> restarted = new ArrayList<>();
        List<RunningPair> missing = new ArrayList<>();
        for (RunningPair pair : wasRunning) {
            ScriptRunner runner = registered.getOrDefault(pair.connection(), Map.of()).get(key(pair.script()));
            if (runner == null) {
                missing.add(pair);
            } else {
                if (StartRefusal.of(runner.requestStart()).isEmpty()) {
                    restarted.add(pair);
                }
            }
        }
        return new Restarts(restarted, missing);
    }

    /** Runtimes match script names case-insensitively; so does the restart. */
    private static String key(String scriptName) {
        return scriptName.toLowerCase(Locale.ROOT);
    }
}
