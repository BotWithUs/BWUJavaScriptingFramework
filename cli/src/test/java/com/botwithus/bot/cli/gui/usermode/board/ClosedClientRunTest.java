package com.botwithus.bot.cli.gui.usermode.board;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.ScriptContext;
import com.botwithus.bot.api.ScriptManifest;
import com.botwithus.bot.cli.CliContext;
import com.botwithus.bot.cli.Connection;
import com.botwithus.bot.cli.HeldProcess;
import com.botwithus.bot.cli.TestContexts;
import com.botwithus.bot.cli.events.ClientKey;
import com.botwithus.bot.cli.events.HostEvent;
import com.botwithus.bot.core.pipe.PipeException;
import com.botwithus.bot.core.rpc.RpcException;
import com.botwithus.bot.core.runtime.ClientLoss;
import com.botwithus.bot.core.runtime.ScriptRunner;
import com.botwithus.bot.core.sdn.InstalledScriptsLedger;
import com.botwithus.bot.core.sdn.SdnCatalogueRefresher;
import com.botwithus.bot.core.sdn.SdnCatalogueResult;
import com.botwithus.bot.core.sdn.SdnInstaller;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Clock;
import java.time.InstantSource;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

/**
 * The card's Run button and a script's row when the game client closes: a real host
 * context, connection, runtime and event bus. Only the pipe is a mock.
 */
class ClosedClientRunTest {

    private static final String UUID = "3f9a1c2e58b04d7a9e216c0f4b7d2a18";
    private static final String SCRIPT = "Pipe Reader";
    private static final long LIMIT_MS = 120_000;
    private static final int LOOP_MS = 5;
    private static final double MID_JITTER = 0.5;

    @TempDir
    Path dir;

    private final List<HostEvent> events = new CopyOnWriteArrayList<>();
    private final CountDownLatch looping = new CountDownLatch(1);
    private volatile boolean isPipeClosed;
    private HeldProcess game;
    private CliContext ctx;
    private Connection conn;
    private ScriptRunner runner;
    private LiveClientBoard board;

    /** Loops until the pipe closes, then fails as a script that calls the game does. */
    @ScriptManifest(name = SCRIPT)
    private final class PipeReader implements BotScript {
        @Override public void onStart(ScriptContext context) { }
        @Override public int onLoop() {
            looping.countDown();
            if (isPipeClosed) {
                throw new RpcException("RPC call failed: get_varp", new PipeException("the pipe has ended"));
            }
            return LOOP_MS;
        }
        @Override public void onStop() { }
    }

    @BeforeEach
    void setUp() throws IOException {
        game = HeldProcess.start();
        ctx = TestContexts.inDirInLine(dir, new PrintStream(OutputStream.nullOutputStream()));
        ctx.getHostEvents().subscribe(events::add);
        conn = TestContexts.connectIdentified(ctx, game.pipeName(), UUID, "Oakheart");
        runner = conn.getRuntime().registerScript(new PipeReader());
        SdnCatalogueRefresher catalogue = new SdnCatalogueRefresher(
                () -> new SdnCatalogueResult.Delivered(List.of(), false), Runnable::run,
                InstantSource.system(), () -> MID_JITTER);
        board = new LiveClientBoard(ctx, id -> { }, Clock.systemUTC(), catalogue,
                new SdnInstaller(dir, new InstalledScriptsLedger(dir, InstantSource.system())), task -> { });
    }

    @AfterEach
    void tearDown() {
        ctx.disconnectAll(true);
        TestContexts.flush(ctx);
        game.close();
    }

    private void closeClient() throws InterruptedException {
        game.end();
        when(conn.getPipe().isOpen()).thenReturn(false);
        isPipeClosed = true;
    }

    private List<HostEvent> scriptEvents() {
        TestContexts.flush(ctx);
        return events.stream().filter(event -> switch (event) {
            case HostEvent.ScriptStarted _, HostEvent.ScriptStopped _, HostEvent.ScriptCrashed _,
                 HostEvent.ScriptStartRefused _ -> true;
            default -> false;
        }).toList();
    }

    private static List<String> kinds(List<HostEvent> events) {
        return events.stream().map(event -> event.getClass().getSimpleName()).toList();
    }

    @Test
    void runOnAClosedClient_startsNothing_andTheHostIsToldWhy() throws Exception {
        closeClient();

        board.actions().runScript(ClientKey.account(UUID), SCRIPT);

        List<HostEvent> seen = scriptEvents();
        assertEquals(List.of("ScriptStartRefused"), kinds(seen));
        ClientLoss why = switch (seen.getFirst()) {
            case HostEvent.ScriptStartRefused refused -> refused.why();
            default -> throw new AssertionError(seen.toString());
        };
        assertAll(
                () -> assertEquals("Can't start: this game client is closed. Launch it again, then press Run.",
                        why.startText()),
                () -> assertFalse(runner.isRunning()),
                () -> assertTrue(runner.health().lastCrash().isEmpty()));
    }

    @Test
    void aClientThatClosesMidRun_leavesARowThatSaysSo_andNoCrash() throws Exception {
        board.actions().runScript(ClientKey.account(UUID), SCRIPT);
        assertTrue(looping.await(LIMIT_MS, TimeUnit.MILLISECONDS), "onLoop never ran");

        closeClient();

        assertTrue(runner.awaitStop(LIMIT_MS), "the run did not end");
        ScriptRow row = board.clients().getFirst().scripts().stream()
                .filter(shown -> shown.name().equals(SCRIPT)).findFirst().orElseThrow();
        assertAll(
                () -> assertEquals(new ScriptState.ClientLost("Stopped: the game client closed."), row.state()),
                () -> assertEquals(List.of("ScriptStarted", "ScriptStopped"), kinds(scriptEvents())),
                () -> assertTrue(runner.health().lastCrash().isEmpty()));
    }
}
