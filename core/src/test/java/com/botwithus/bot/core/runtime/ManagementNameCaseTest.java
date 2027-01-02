package com.botwithus.bot.core.runtime;

import com.botwithus.bot.api.ScriptManifest;
import com.botwithus.bot.api.script.ManagementContext;
import com.botwithus.bot.api.script.ManagementScript;
import com.botwithus.bot.core.config.ManagementSettingsStore;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * Two management scripts whose names differ only in case: the one named exactly is the
 * one acted on, whichever loaded first. A name in another case still finds a script.
 */
class ManagementNameCaseTest {

    private static final String UPPER = "Chief";
    private static final String LOWER = "chief";
    private static final int LOOP_MS = 20;

    /** Runs until stopped. */
    abstract static class Looping implements ManagementScript {
        @Override public void onStart(ManagementContext ctx) { }
        @Override public int onLoop() { return LOOP_MS; }
        @Override public void onStop() { }
    }

    @ScriptManifest(name = UPPER, version = "1.0", author = "test")
    static final class CapitalChief extends Looping { }

    @ScriptManifest(name = LOWER, version = "1.0", author = "test")
    static final class SmallChief extends Looping { }

    @TempDir
    Path dir;

    private ManagementScriptRuntime runtime;

    @BeforeAll
    static void loadRunner() {
        ScriptWaits.loadManagementRunner();
    }

    @BeforeEach
    void setUp() {
        runtime = new ManagementScriptRuntime(mock(ManagementContext.class), RunnerListener.NONE,
                new ManagementSettingsStore(dir, Runnable::run));
    }

    @AfterEach
    void stopScripts() {
        runtime.stopAll();
    }

    private ManagementScriptRunner load(String name) {
        return runtime.registerScript(UPPER.equals(name) ? new CapitalChief() : new SmallChief());
    }

    @ParameterizedTest
    @CsvSource({UPPER + "," + LOWER, LOWER + "," + UPPER})
    void findRunner_exactName_findsThatScript(String loadedFirst, String loadedSecond) {
        ManagementScriptRunner first = load(loadedFirst);
        ManagementScriptRunner second = load(loadedSecond);

        assertAll(
                () -> assertSame(first, runtime.findRunner(loadedFirst)),
                () -> assertSame(second, runtime.findRunner(loadedSecond)));
    }

    @ParameterizedTest
    @CsvSource({UPPER + "," + LOWER, LOWER + "," + UPPER})
    void stopScript_exactName_stopsThatScriptOnly(String loadedFirst, String loadedSecond) {
        ManagementScriptRunner first = load(loadedFirst);
        ManagementScriptRunner second = load(loadedSecond);
        first.start();
        second.start();

        boolean hasStopped = runtime.stopScript(loadedSecond);

        assertAll(
                () -> assertTrue(hasStopped),
                () -> assertTrue(first.isRunning(), "the other script carries on"),
                () -> assertFalse(second.isRunning(), "the one named is stopped"));
    }

    @ParameterizedTest
    @CsvSource({UPPER + "," + LOWER, LOWER + "," + UPPER})
    void removeScript_exactName_removesThatScriptOnly(String loadedFirst, String loadedSecond) {
        ManagementScriptRunner first = load(loadedFirst);
        ManagementScriptRunner second = load(loadedSecond);

        boolean hasRemoved = runtime.removeScript(loadedSecond);

        assertAll(
                () -> assertTrue(hasRemoved),
                () -> assertEquals(1, runtime.getRunners().size()),
                () -> assertSame(first, runtime.getRunners().getFirst()),
                () -> assertTrue(second.isDisposed()));
    }

    @Test
    void findRunner_noExactName_findsTheFirstLoadedInAnyCase() {
        ManagementScriptRunner first = load(LOWER);
        load(UPPER);

        assertAll(
                () -> assertSame(first, runtime.findRunner("CHIEF")),
                () -> assertNull(runtime.findRunner("Chie")),
                () -> assertNull(runtime.findRunner(null)));
    }

    @Test
    void stopScript_nameInAnotherCase_stopsTheOnlyScript() {
        ManagementScriptRunner only = load(UPPER);
        only.start();

        assertAll(
                () -> assertNotNull(runtime.findRunner(LOWER)),
                () -> assertTrue(runtime.stopScript(LOWER)),
                () -> assertFalse(only.isRunning()));
    }
}
