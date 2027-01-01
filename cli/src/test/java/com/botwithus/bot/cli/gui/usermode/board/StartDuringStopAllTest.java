package com.botwithus.bot.cli.gui.usermode.board;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.ScriptContext;
import com.botwithus.bot.api.ScriptManifest;
import com.botwithus.bot.cli.CliContext;
import com.botwithus.bot.cli.ClientManager;
import com.botwithus.bot.cli.Connection;
import com.botwithus.bot.cli.HeldScript;
import com.botwithus.bot.cli.TestContexts;
import com.botwithus.bot.cli.command.CommandParser;
import com.botwithus.bot.cli.command.impl.ClientCommand;
import com.botwithus.bot.cli.events.ClientKey;
import com.botwithus.bot.core.runtime.ScriptRunner;
import com.botwithus.bot.core.runtime.ScriptRuntime;
import com.botwithus.bot.core.sdn.InstalledScriptsLedger;
import com.botwithus.bot.core.sdn.SdnCatalogueRefresher;
import com.botwithus.bot.core.sdn.SdnCatalogueResult;
import com.botwithus.bot.core.sdn.SdnInstaller;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Clock;
import java.time.InstantSource;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

/**
 * The picker starts a script on the render thread, while {@code client stopall} waits for the
 * scripts of the same client on the command thread: nothing keeps the two apart.
 */
class StartDuringStopAllTest {

    private static final String PIPE = "BotWithUs_1";
    private static final String ACCOUNT = "0123456789abcdef0123456789abcdef";
    private static final String PICKED = "Picked";
    private static final double MID_JITTER = 0.5;
    private static final int LOOP_MS = 20;
    private static final long LIMIT_MS = 60_000;
    private static final long POLL_MS = 5;

    @ScriptManifest(name = PICKED)
    static final class Picked implements BotScript {
        @Override public void onStart(ScriptContext ctx) { }

        @Override public int onLoop() {
            return LOOP_MS;
        }

        @Override public void onStop() { }
    }

    @TempDir
    Path tempDir;

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    @DisplayName("a script picked while 'client stopall' waits stays listed and can be stopped from its card")
    void pickedDuringClientStopAll_staysOnTheCard() throws Exception {
        CliContext ctx = spy(TestContexts.inDirInLine(tempDir, new PrintStream(OutputStream.nullOutputStream())));
        doReturn(new ClientManager(ctx)).when(ctx).getClientManager();
        doReturn(List.of(new Picked())).when(ctx).loadScripts();
        doReturn(List.of()).when(ctx).loadBlueprints();
        ScriptRuntime runtime = TestContexts.runtime(PIPE);
        Connection conn = TestContexts.connectIdentified(ctx, PIPE, ACCOUNT, "Player", runtime);
        LiveClientBoard board = boardOf(ctx);
        HeldScript held = new HeldScript();
        ScriptRunner before = held.restartedOn(runtime);

        Thread command = Thread.ofPlatform().name("test-cmd")
                .start(() -> new ClientCommand().execute(CommandParser.parse("client stopall --all"), ctx));
        awaitWaiting(command, before);
        board.actions().startScript(ClientKey.account(ACCOUNT), board.catalog().getFirst());
        held.letGo();
        command.join(LIMIT_MS);

        assertFalse(command.isAlive(), "the stop-all did not finish");
        // On a PC that stalls, the held one may not end in time and is then kept as quarantined.
        List<ScriptRunner> quarantined = runtime.getQuarantined();
        assertEquals(List.of(PICKED), conn.getRuntime().getRunners().stream()
                .filter(runner -> !quarantined.contains(runner)).map(ScriptRunner::getScriptName).toList());
        ScriptRunner picked = conn.getRuntime().findRunner(PICKED);
        assertTrue(picked.isRunning());
        board.actions().stopScript(ClientKey.account(ACCOUNT), PICKED);
        assertFalse(picked.isRunning());
        assertTrue(picked.awaitStop(LIMIT_MS));
    }

    private LiveClientBoard boardOf(CliContext ctx) {
        SdnCatalogueRefresher catalogue = new SdnCatalogueRefresher(
                () -> new SdnCatalogueResult.Delivered(List.of(), false), Runnable::run,
                InstantSource.system(), () -> MID_JITTER);
        return new LiveClientBoard(ctx, id -> { }, Clock.systemUTC(), catalogue,
                new SdnInstaller(tempDir, new InstalledScriptsLedger(tempDir, InstantSource.system())), Runnable::run);
    }

    /** Waits until the stop-all on {@code command} has stopped {@code runner} and waits for it to end. */
    private static void awaitWaiting(Thread command, ScriptRunner runner) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(LIMIT_MS);
        while (command.isAlive() && !(runner.isDisposed() && command.getState() == Thread.State.TIMED_WAITING)) {
            assertTrue(System.nanoTime() < deadline, "the stop-all never waited");
            Thread.sleep(POLL_MS);
        }
    }
}
