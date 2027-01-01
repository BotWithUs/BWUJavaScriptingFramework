package com.botwithus.bot.cli.scripts;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.ScriptContext;
import com.botwithus.bot.api.ScriptManifest;
import com.botwithus.bot.cli.CliContext;
import com.botwithus.bot.cli.Connection;
import com.botwithus.bot.cli.StartRefusal;
import com.botwithus.bot.cli.TestContexts;
import com.botwithus.bot.cli.groups.StartWhenBackDrain;
import com.botwithus.bot.cli.groups.StartWhenBackQueue;
import com.botwithus.bot.core.runtime.ScriptRunner;
import com.botwithus.bot.core.runtime.ScriptRuntime;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * A reload through a real {@link CliContext}, over a real runtime that holds a script a
 * stop-all gave up on. Only the connection and the {@code scripts/} folder are stood in for.
 */
@Timeout(value = 5, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ReloadAfterLateFinishTest {

    private static final String NAME = "Slow";
    private static final String PIPE = "BotWithUs_4004";
    private static final String ACCOUNT = "0123456789abcdef0123456789abcdef";
    private static final int LOOP_MS = 20;
    private static final long LIMIT_MS = 120_000;

    /** Its first loop lasts until the test lets it go, whatever interrupts it; later ones are short. */
    @ScriptManifest(name = NAME, version = "1.0", author = "test")
    public static final class Slow implements BotScript {
        private final CountDownLatch looping = new CountDownLatch(1);
        private final CountDownLatch letGo = new CountDownLatch(1);

        @Override public void onStart(ScriptContext ctx) { }

        @Override public int onLoop() {
            looping.countDown();
            while (letGo.getCount() > 0) {
                try {
                    letGo.await();
                } catch (InterruptedException e) {
                    // Slow to stop, as a long call is.
                }
            }
            return LOOP_MS;
        }

        @Override public void onStop() { }
    }

    private final ScriptRuntime runtime = TestContexts.runtime(PIPE);
    private final Slow first = new Slow();
    private final Connection client = mock(Connection.class);
    private ScriptRunner old;

    @TempDir
    Path dir;

    private static List<BotScript> freshCopy() {
        Slow script = new Slow();
        script.letGo.countDown();
        return List.of(script);
    }

    /** A stop-all gave up waiting for {@link #old}, whose thread is still alive. */
    @BeforeEach
    void stopAllGivesUpOnTheFirstCopy() throws Exception {
        old = runtime.registerScript(first);
        // The real watchdog could cut the held run off on a busy PC.
        old.setWatchdogArmer(null);
        old.start();
        assertTrue(first.looping.await(LIMIT_MS, TimeUnit.MILLISECONDS), "onLoop never ran");
        runtime.stopAll();
        assertEquals(List.of(old), runtime.getQuarantined());
    }

    @AfterEach
    void endEveryRun() {
        first.letGo.countDown();
        old.stop();
        runtime.stopAll();
    }

    private void reloadAndStartAll() {
        when(client.getName()).thenReturn(PIPE);
        when(client.getRuntime()).thenReturn(runtime);
        CliContext ctx = spy(TestContexts.inDir(dir, new PrintStream(OutputStream.nullOutputStream())));
        doAnswer(ignored -> freshCopy()).when(ctx).loadScripts();
        ctx.reloadScripts(List.of(client), AfterReload.START_ALL);
    }

    private void assertOnlyTheNewCopyRuns() {
        ScriptRunner fresh = runtime.findRunner(NAME);
        assertAll(
                () -> assertNotSame(old, fresh),
                () -> assertTrue(fresh.isRunning(), "the new copy does not run"),
                () -> assertFalse(old.isRunning(), "the old copy runs beside the new one"),
                () -> assertFalse(old.isStartWaiting(), "the old copy is about to run"));
    }

    @Test
    void anOldCopyStartedByNameOnceItEnded_doesNotRunBesideTheReloadedOne() {
        first.letGo.countDown();
        assertTrue(old.awaitStop(LIMIT_MS));
        runtime.findRunner(NAME).start();

        reloadAndStartAll();

        assertOnlyTheNewCopyRuns();
    }

    @Test
    void aReloadStartsTheNewCopy_whileTheOldOneIsStillFinishing() {
        reloadAndStartAll();

        assertOnlyTheNewCopyRuns();
        assertTrue(old.isThreadAlive());
    }

    @Test
    void aStartOfTheOldCopy_isRefused_andSaysToReload() {
        first.letGo.countDown();
        assertTrue(old.awaitStop(LIMIT_MS));

        assertEquals(Optional.of("Can't start: this copy of the script was unloaded. Pick it again"
                + " under Start a script, or reload scripts."),
                StartRefusal.of(runtime.findRunner(NAME).requestStart()));
    }

    /** What the user asks for when the client is back is started, though an unloaded copy is still listed. */
    @Test
    void aStartQueuedForTheClientsReturn_startsAFreshCopy() {
        first.letGo.countDown();
        assertTrue(old.awaitStop(LIMIT_MS));
        StartWhenBackQueue queue = new StartWhenBackQueue(dir.resolve(StartWhenBackQueue.FILE_NAME));
        queue.enqueue(ACCOUNT, NAME, Instant.EPOCH);
        List<String> reports = new ArrayList<>();
        StartWhenBackDrain drain = new StartWhenBackDrain(queue, pipe -> Optional.of(runtime),
                ReloadAfterLateFinishTest::freshCopy, Runnable::run, reports::add);

        drain.drain(PIPE, ACCOUNT);

        assertOnlyTheNewCopyRuns();
        assertTrue(queue.all().isEmpty());
        assertEquals(List.of("[StartWhenBack] Started " + NAME + " on " + PIPE + "."), reports);
    }

    /** Its name stays barred from the game on this connection, so a new copy could do nothing. */
    @Test
    void aStartQueuedForACutOffScript_makesNoNewCopy() {
        old.livenessState().markRevoked();
        first.letGo.countDown();
        assertTrue(old.awaitStop(LIMIT_MS));
        StartWhenBackQueue queue = new StartWhenBackQueue(dir.resolve(StartWhenBackQueue.FILE_NAME));
        queue.enqueue(ACCOUNT, NAME, Instant.EPOCH);
        List<String> reports = new ArrayList<>();

        new StartWhenBackDrain(queue, pipe -> Optional.of(runtime), ReloadAfterLateFinishTest::freshCopy,
                Runnable::run, reports::add).drain(PIPE, ACCOUNT);

        assertSame(old, runtime.findRunner(NAME));
        assertEquals(List.of("[StartWhenBack] Not starting " + NAME + " on " + PIPE + ": its last run ignored Stop"
                + " and was cut off. Restart BotWithUs to use it again."), reports);
    }
}
