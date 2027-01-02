package com.botwithus.bot.cli.management;

import com.botwithus.bot.api.ScriptManifest;
import com.botwithus.bot.api.script.ManagementContext;
import com.botwithus.bot.api.script.ManagementScript;
import com.botwithus.bot.cli.CliContext;
import com.botwithus.bot.cli.TestContexts;
import com.botwithus.bot.cli.scripts.AfterReload;
import com.botwithus.bot.cli.scripts.ManagementReload;
import com.botwithus.bot.core.runtime.ManagementScriptRunner;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

/**
 * Two management scripts whose names differ only in case, through the real
 * {@link CliContext}: starting, restarting and reloading act on the one meant.
 * Only the JAR load is stood in for.
 */
class ManagerNameCaseTest {

    private static final String UPPER = "Chief";
    private static final String LOWER = "chief";
    private static final int LOOP_MS = 20;
    private static final long START_TIMEOUT_S = 60;

    /** Counts its starts, and keeps running until stopped. */
    abstract static class Looping implements ManagementScript {
        private final Semaphore starts = new Semaphore(0);
        @Override public void onStart(ManagementContext ctx) { starts.release(); }
        @Override public int onLoop() { return LOOP_MS; }
        @Override public void onStop() { }

        final void awaitStart() throws InterruptedException {
            assertTrue(starts.tryAcquire(START_TIMEOUT_S, TimeUnit.SECONDS), "not started");
        }
    }

    @ScriptManifest(name = UPPER, version = "1.0", author = "test")
    static final class CapitalChief extends Looping { }

    @ScriptManifest(name = LOWER, version = "1.0", author = "test")
    static final class SmallChief extends Looping { }

    @TempDir
    Path dir;

    private CliContext ctx;

    @BeforeEach
    void setUp() {
        ctx = TestContexts.inDirInLine(dir, new PrintStream(OutputStream.nullOutputStream()));
        ctx.initManagementRuntime();
    }

    @AfterEach
    void stopScripts() {
        ctx.getManagementRuntime().stopAll();
    }

    private static Looping script(String name) {
        return UPPER.equals(name) ? new CapitalChief() : new SmallChief();
    }

    private ManagementScriptRunner load(Looping script) {
        return ctx.getManagementRuntime().registerScript(script);
    }

    /**
     * Each load pass yields fresh scripts with these names, in this order. Call it first: it
     * swaps the context for a spy, whose management control still serves the original.
     */
    private void folderHolds(String... names) {
        ctx = spy(ctx);
        doAnswer(invocation -> Arrays.stream(names).map(ManagerNameCaseTest::script).toList())
                .when(ctx).loadManagementScripts();
    }

    /** The names of the scripts loaded now that run, in load order. */
    private List<String> running() {
        return ctx.getManagementRuntime().getRunners().stream()
                .filter(Predicate.not(ManagementScriptRunner::isDisposed))
                .filter(ManagementScriptRunner::isRunning)
                .map(ManagementScriptRunner::getScriptName)
                .toList();
    }

    // ── By name ─────────────────────────────────────────────────────────────

    @ParameterizedTest
    @CsvSource({UPPER + "," + LOWER, LOWER + "," + UPPER})
    void start_exactName_startsThatScriptOnly(String loadedFirst, String loadedSecond) {
        load(script(loadedFirst));
        load(script(loadedSecond));

        assertTrue(ctx.getManagementControl().start(loadedSecond));

        assertEquals(List.of(loadedSecond), running());
    }

    @ParameterizedTest
    @CsvSource({UPPER + "," + LOWER, LOWER + "," + UPPER})
    void restartIfRunning_exactName_restartsThatScript(String loadedFirst, String loadedSecond) throws Exception {
        load(script(loadedFirst));
        Looping second = script(loadedSecond);
        load(second).start();
        second.awaitStart();

        assertTrue(ctx.getManagementControl().restartIfRunning(loadedSecond));

        second.awaitStart();
        assertEquals(List.of(loadedSecond), running());
    }

    @Test
    void start_nameInAnotherCase_startsTheOnlyScript() {
        load(script(UPPER));

        assertTrue(ctx.getManagementControl().start(LOWER));

        assertEquals(List.of(UPPER), running());
    }

    // ── Reload ──────────────────────────────────────────────────────────────

    @ParameterizedTest
    @CsvSource({UPPER + "," + LOWER, LOWER + "," + UPPER})
    void reload_onlyOneRan_restartsThatOne(String loadedFirst, String loadedSecond) {
        folderHolds(loadedFirst, loadedSecond);
        load(script(loadedFirst));
        load(script(loadedSecond)).start();

        ManagementReload reload = ctx.reloadManagementScripts(AfterReload.RESTART_RUNNING);

        assertAll(
                () -> assertEquals(List.of(loadedSecond), running()),
                () -> assertEquals(List.of(loadedSecond), reload.restarted()),
                () -> assertEquals(List.of(), reload.missing()));
    }

    @ParameterizedTest
    @CsvSource({UPPER + "," + LOWER, LOWER + "," + UPPER})
    void reload_bothRan_restartsBoth(String loadedFirst, String loadedSecond) {
        folderHolds(loadedFirst, loadedSecond);
        load(script(loadedFirst)).start();
        load(script(loadedSecond)).start();

        ManagementReload reload = ctx.reloadManagementScripts(AfterReload.RESTART_RUNNING);

        assertAll(
                () -> assertEquals(List.of(loadedFirst, loadedSecond), running()),
                () -> assertEquals(List.of(loadedFirst, loadedSecond), reload.restarted()));
    }

    @ParameterizedTest
    @CsvSource({UPPER + "," + LOWER, LOWER + "," + UPPER})
    void reload_startAll_startsBoth(String loadedFirst, String loadedSecond) {
        folderHolds(loadedFirst, loadedSecond);

        ctx.reloadManagementScripts(AfterReload.START_ALL);

        assertEquals(List.of(loadedFirst, loadedSecond), running());
    }

    @ParameterizedTest
    @ValueSource(strings = {UPPER, LOWER})
    void reload_nameChangedCase_restartsTheScript(String nameBefore) {
        String nameAfter = UPPER.equals(nameBefore) ? LOWER : UPPER;
        folderHolds(nameAfter);
        load(script(nameBefore)).start();

        ManagementReload reload = ctx.reloadManagementScripts(AfterReload.RESTART_RUNNING);

        assertAll(
                () -> assertEquals(List.of(nameAfter), running()),
                () -> assertEquals(List.of(), reload.missing()));
    }

    @Test
    void reload_scriptGone_reportsItMissing() {
        folderHolds();
        load(script(UPPER)).start();

        ManagementReload reload = ctx.reloadManagementScripts(AfterReload.RESTART_RUNNING);

        assertAll(
                () -> assertEquals(List.of(), running()),
                () -> assertEquals(List.of(UPPER), reload.missing()));
    }
}
