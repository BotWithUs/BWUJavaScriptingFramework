package com.botwithus.bot.cli.gui.pages.installed;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.ScriptContext;
import com.botwithus.bot.api.ScriptManifest;
import com.botwithus.bot.api.runtime.Liveness;
import com.botwithus.bot.cli.CliContext;
import com.botwithus.bot.cli.Connection;
import com.botwithus.bot.cli.TestContexts;
import com.botwithus.bot.core.runtime.ScriptRunner;
import com.botwithus.bot.core.runtime.ScriptRuntime;
import com.botwithus.bot.core.runtime.WatchdogSweeps;
import com.botwithus.bot.core.sdn.InstalledScriptsLedger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A script that would not stop, and was cut off, shows its client once on the Installed
 * scripts page. Over the real model, context and script runtimes, with a script that is
 * really stuck: a runtime made up by the test could list its runners differently.
 */
class CutOffInstalledScriptTest {

    private static final String DIGGER = "Digger";
    private static final String FIRST_PIPE = "BotWithUs_14208";
    private static final String SECOND_PIPE = "BotWithUs_14209";
    private static final String FIRST_UUID = "0123456789abcdef0123456789abcdef";
    private static final String SECOND_UUID = "fedcba9876543210fedcba9876543210";
    /** Script threads run below normal priority, so on a busy PC they can wait long for a turn. */
    private static final long SCRIPT_WAIT_MS = 120_000;
    private static final int LOOP_DELAY_MS = 20;

    /** Every loop waits until {@code gate} opens, whatever it is asked meanwhile. */
    @ScriptManifest(name = DIGGER, version = "1.0")
    private static final class Digger implements BotScript {
        private final CountDownLatch inLoop = new CountDownLatch(1);
        private final CountDownLatch gate;

        private Digger(CountDownLatch gate) {
            this.gate = gate;
        }

        @Override
        public void onStart(ScriptContext context) { }

        @Override
        public int onLoop() {
            inLoop.countDown();
            while (gate.getCount() > 0) {
                try {
                    gate.await();
                } catch (InterruptedException ignored) {
                    // Refusing to stop is the point of this script.
                }
            }
            return LOOP_DELAY_MS;
        }

        @Override
        public void onStop() { }
    }

    /** What one client's line says. */
    private record Line(String clientId, RunnerState state) {}

    @TempDir
    Path dir;

    private final CountDownLatch stuckUntilTheEnd = new CountDownLatch(1);
    private final CountDownLatch open = new CountDownLatch(0);
    private CliContext ctx;
    private LiveInstalledModel model;

    @BeforeEach
    void openTheHost() {
        ctx = TestContexts.inDirInLine(dir, new PrintStream(OutputStream.nullOutputStream()));
        Clock clock = Clock.systemUTC();
        model = new LiveInstalledModel(new LiveInstalledModel.Deps(ctx, new InstalledScriptsLedger(dir, clock),
                Optional::empty, request -> { }, Runnable::run, folder -> { }, clock, dir, "scripts/",
                Duration.ZERO));
    }

    @AfterEach
    void endEveryScript() {
        stuckUntilTheEnd.countDown();
        for (Connection conn : ctx.getConnections()) {
            ScriptRuntime runtime = conn.getRuntime();
            for (ScriptRunner runner : runtime.getRunners()) {
                runner.stop();
                assertTrue(runner.awaitStop(SCRIPT_WAIT_MS), "the script's thread must end with the test");
                runtime.removeScript(DIGGER);
            }
            runtime.stopAll();
        }
    }

    @Test
    void aCutOffScript_showsItsClientOnce() throws InterruptedException {
        Connection conn = TestContexts.connectIdentified(ctx, FIRST_PIPE, FIRST_UUID, "Oakheart");
        cutOff(conn);

        InstalledScript row = row();

        assertAll(
                () -> assertEquals(List.of(new Line(FIRST_PIPE, RunnerState.CUT_OFF)), lines(row)),
                () -> assertEquals(1, row.count(RunnerState.CUT_OFF)),
                () -> assertTrue(row.hasProblem()),
                () -> assertEquals("0 of 1 running · 1 cut off", row.summary().text()));
    }

    /** The cut-off one still executes, so hiding it would hide a script that is at work. */
    @Test
    void aCutOffScript_andANewerCopyThatRuns_showOneLineEach() throws InterruptedException {
        Connection conn = TestContexts.connectIdentified(ctx, FIRST_PIPE, FIRST_UUID, "Oakheart");
        cutOff(conn);
        start(conn, open);

        InstalledScript row = row();

        assertAll(
                () -> assertEquals(List.of(new Line(FIRST_PIPE, RunnerState.RUNNING),
                        new Line(FIRST_PIPE, RunnerState.CUT_OFF)), lines(row)),
                () -> assertEquals("1 of 2 running · 1 cut off", row.summary().text()));
    }

    @Test
    void aScriptCutOffOnOneClient_andRunningOnAnother_showsEachClientOnce() throws InterruptedException {
        cutOff(TestContexts.connectIdentified(ctx, FIRST_PIPE, FIRST_UUID, "Oakheart"));
        start(TestContexts.connectIdentified(ctx, SECOND_PIPE, SECOND_UUID, "Wrenfield"), open);

        InstalledScript row = row();

        assertAll(
                () -> assertEquals(List.of(new Line(FIRST_PIPE, RunnerState.CUT_OFF),
                        new Line(SECOND_PIPE, RunnerState.RUNNING)), lines(row)),
                () -> assertEquals("1 of 2 running · 1 cut off", row.summary().text()));
    }

    /** Starts the script on {@code conn}, has it refuse a stop, and lets the runtime give up on it. */
    private void cutOff(Connection conn) throws InterruptedException {
        ScriptRunner runner = start(conn, stuckUntilTheEnd);
        conn.getRuntime().stopAll();
        WatchdogSweeps.pastEveryGrace(conn.getRuntime());
        assertEquals(Liveness.ABANDONED, runner.liveness());
    }

    private static ScriptRunner start(Connection conn, CountDownLatch gate) throws InterruptedException {
        Digger script = new Digger(gate);
        ScriptRunner runner = conn.getRuntime().registerScript(script);
        runner.start();
        assertTrue(script.inLoop.await(SCRIPT_WAIT_MS, TimeUnit.MILLISECONDS), "the script never looped");
        return runner;
    }

    private InstalledScript row() {
        return model.view().find(DIGGER).orElseThrow();
    }

    private static List<Line> lines(InstalledScript row) {
        return row.runs().stream().map(run -> new Line(run.clientId(), run.state())).toList();
    }
}
