package com.botwithus.bot.core.runtime;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.ScriptContext;
import com.botwithus.bot.api.script.ManagementContext;
import com.botwithus.bot.api.script.ManagementScript;

import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * Waits for tests that start real script threads. Those run below normal priority, so on a
 * PC whose cores are all busy they get a turn only every few seconds: a test waits for what
 * the script does, never for a time in which it should have done it.
 */
public final class ScriptWaits {

    /** Only a stuck script takes longer, or a PC busier than any this was measured on. */
    public static final long LIMIT_MS = 120_000;

    private static final long POLL_MS = 5;

    private ScriptWaits() {
    }

    /** Sleeps between checks rather than spinning, which would take the CPU the script needs. */
    public static void until(BooleanSupplier condition, String failure) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(LIMIT_MS);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, failure);
            Thread.sleep(POLL_MS);
        }
    }

    /** The live threads called {@code name}. */
    static Set<Thread> threadsNamed(String name) {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(thread -> thread.getName().equals(name)).collect(Collectors.toSet());
    }

    /**
     * Loads what a script run needs on the calling thread, at normal priority: a starved
     * script thread can take minutes over it. Called directly, {@code run()} never enters
     * {@code onLoop}, so the crash comes from {@code onStart}.
     */
    public static void loadScriptRunner() {
        new ScriptRunner(script(() -> { }), mock(ScriptContext.class)).run();
        new ScriptRunner(script(ScriptWaits::crash), mock(ScriptContext.class)).run();
    }

    /** As {@link #loadScriptRunner()}, for management scripts. */
    public static void loadManagementRunner() {
        new ManagementScriptRunner(managementScript(() -> { }), mock(ManagementContext.class)).run();
        new ManagementScriptRunner(managementScript(ScriptWaits::crash), mock(ManagementContext.class)).run();
    }

    private static void crash() {
        throw new IllegalStateException("warm-up");
    }

    private static BotScript script(Runnable onStart) {
        return new BotScript() {
            @Override public void onStart(ScriptContext ctx) { onStart.run(); }
            @Override public int onLoop() { return -1; }
            @Override public void onStop() {}
        };
    }

    private static ManagementScript managementScript(Runnable onStart) {
        return new ManagementScript() {
            @Override public void onStart(ManagementContext ctx) { onStart.run(); }
            @Override public int onLoop() { return -1; }
            @Override public void onStop() {}
        };
    }
}
