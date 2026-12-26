package com.botwithus.bot.core.runtime;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.ScriptContext;
import com.botwithus.bot.api.script.ManagementContext;
import com.botwithus.bot.api.script.ManagementScript;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

/**
 * Script threads, and the threads they start, run at normal priority. A lower one lets a
 * PC with every core busy starve a script thread, and the whole host waits for it.
 */
class ScriptThreadPriorityTest {

    /** Only a thread that never runs takes this long. */
    private static final long LIMIT_SECONDS = 120;
    /** Any other than normal; above it, because a lower one could starve this test. */
    private static final int OTHER_PRIORITY = Thread.NORM_PRIORITY + 1;
    private static final Priorities NORMAL = new Priorities(Thread.NORM_PRIORITY, Thread.NORM_PRIORITY);

    /** What a script's own thread and a thread it started ran at. */
    private record Priorities(int script, int startedByScript) { }

    private final CompletableFuture<Priorities> seen = new CompletableFuture<>();

    @Test
    void scriptThread_andAThreadItStarts_runAtNormalPriority() throws Exception {
        scriptRunner().start();

        assertEquals(NORMAL, seen.get(LIMIT_SECONDS, TimeUnit.SECONDS));
    }

    @Test
    void managementScriptThread_andAThreadItStarts_runAtNormalPriority() throws Exception {
        managementRunner().start();

        assertEquals(NORMAL, seen.get(LIMIT_SECONDS, TimeUnit.SECONDS));
    }

    @Test
    void scriptStartedFromAThreadOfAnotherPriority_runsAtNormalPriority() throws Exception {
        Thread.ofPlatform().priority(OTHER_PRIORITY).start(scriptRunner()::start);

        assertEquals(NORMAL, seen.get(LIMIT_SECONDS, TimeUnit.SECONDS));
    }

    @Test
    void managementScriptStartedFromAThreadOfAnotherPriority_runsAtNormalPriority() throws Exception {
        Thread.ofPlatform().priority(OTHER_PRIORITY).start(managementRunner()::start);

        assertEquals(NORMAL, seen.get(LIMIT_SECONDS, TimeUnit.SECONDS));
    }

    private ScriptRunner scriptRunner() {
        return new ScriptRunner(new BotScript() {
            @Override public void onStart(ScriptContext ctx) { recordPriorities(); }
            @Override public int onLoop() { return -1; }
            @Override public void onStop() { }
        }, mock(ScriptContext.class));
    }

    private ManagementScriptRunner managementRunner() {
        return new ManagementScriptRunner(new ManagementScript() {
            @Override public void onStart(ManagementContext ctx) { recordPriorities(); }
            @Override public int onLoop() { return -1; }
            @Override public void onStop() { }
        }, mock(ManagementContext.class));
    }

    /** On the script's thread. */
    private void recordPriorities() {
        int script = Thread.currentThread().getPriority();
        Thread.ofPlatform().start(() ->
                seen.complete(new Priorities(script, Thread.currentThread().getPriority())));
    }
}
