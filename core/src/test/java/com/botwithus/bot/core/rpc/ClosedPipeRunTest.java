package com.botwithus.bot.core.rpc;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.ScriptContext;
import com.botwithus.bot.core.msgpack.MessagePackCodec;
import com.botwithus.bot.core.pipe.CorruptFrameException;
import com.botwithus.bot.core.pipe.PipeClient;
import com.botwithus.bot.core.pipe.PipeException;
import com.botwithus.bot.core.runlog.HostIdentity;
import com.botwithus.bot.core.runlog.RunLogs;
import com.botwithus.bot.core.runtime.ClientLoss;
import com.botwithus.bot.core.runtime.PipeLink;
import com.botwithus.bot.core.runtime.ScriptRunner;
import com.botwithus.bot.core.runtime.ScriptRuntime;
import com.botwithus.bot.core.runtime.ScriptWaits;
import com.botwithus.bot.core.runtime.StartOutcome;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What ends a run, over a real pipe and the real RPC client. A client that hung up and a
 * call that timed out both leave the pipe closed, and only the first is no crash.
 */
@EnabledOnOs(OS.WINDOWS)
class ClosedPipeRunTest {

    private static final String METHOD = "get_varp";
    private static final long SHORT_DEADLINE_MS = 1_000;
    private static final int NO_PAUSE_MS = 0;
    /** Less than a frame's length prefix, so the reply never completes. */
    private static final byte[] PART_OF_A_REPLY = {1};
    private static final byte[] NEGATIVE_LENGTH = {-1, -1, -1, -1};
    private static final String SWALLOWED_METHOD = "get_health";
    private static final String CONNECTION = "Main";

    @TempDir
    Path logDir;

    private RunLogs logs;

    @BeforeEach
    void openLogs() {
        logs = new RunLogs(logDir, HostIdentity.current(ScriptRunner.class), Clock.systemUTC());
    }

    @BeforeAll
    static void loadRunner() {
        ScriptWaits.loadScriptRunner();
    }

    private static String uniquePipeName() {
        return "BotWithUs_test_" + ProcessHandle.current().pid() + "_" + System.nanoTime();
    }

    /** Loops over {@code body} until it throws. */
    private record Looping(Body body) implements BotScript {
        @Override public void onStart(ScriptContext ctx) { }
        @Override public int onLoop() {
            body.run();
            return 0;
        }
        @Override public void onStop() { }
    }

    @FunctionalInterface
    private interface Body {
        void run();
    }

    private static RpcClient client(PipeClient pipe) {
        RpcClient rpc = new RpcClient(pipe);
        rpc.start();
        return rpc;
    }

    private ScriptRunner runner(PipeClient pipe, Body body) {
        ScriptRuntime runtime = new ScriptRuntime(mock(ScriptContext.class));
        runtime.setConnectionName(CONNECTION);
        runtime.setRunLogs(logs);
        runtime.setPipeLink(() -> new PipeLink(pipe.isOpen(), 0));
        runtime.setLossReason(() -> ClientLoss.CLIENT_CLOSED);
        return runtime.registerScript(new Looping(body));
    }

    private static void runToEnd(ScriptRunner runner) {
        assertEquals(new StartOutcome.Started(), runner.requestStart());
        assertTrue(runner.awaitStop(ScriptWaits.LIMIT_MS), "the run did not end");
    }

    @Test
    void aClientThatHungUp_endsTheRunAsClientClosed_andTheNextStartIsRefused() throws Exception {
        try (FakeAgentPipe agent = FakeAgentPipe.start(uniquePipeName());
             PipeClient pipe = new PipeClient(agent.pipeName());
             RpcClient rpc = client(pipe)) {
            rpc.callSync(METHOD, Map.of("id", 1));
            agent.hangUp();
            ScriptRunner runner = runner(pipe, () -> rpc.callSync(METHOD, Map.of("id", 1)));

            runToEnd(runner);

            assertAll(
                    () -> assertEquals(Optional.of(ClientLoss.CLIENT_CLOSED), runner.clientLoss()),
                    () -> assertTrue(runner.health().lastCrash().isEmpty()),
                    () -> assertEquals(new StartOutcome.ClientDown(ClientLoss.CLIENT_CLOSED),
                            runner.requestStart()));
        }
    }

    @Test
    void aCallThatTimedOut_isACrash_thoughItClosedThePipe() throws Exception {
        try (ScriptedAgentPipe agent = ScriptedAgentPipe.start(uniquePipeName(),
                List.of(List.of(PART_OF_A_REPLY)), NO_PAUSE_MS);
             PipeClient pipe = new PipeClient(agent.pipeName());
             RpcClient rpc = client(pipe)) {
            rpc.setTimeout(SHORT_DEADLINE_MS);
            ScriptRunner runner = runner(pipe, () -> rpc.callSync(METHOD, Map.of("id", 1)));

            runToEnd(runner);

            assertAll(
                    () -> assertFalse(pipe.isOpen(), "the premise: the timeout closed the pipe"),
                    () -> assertEquals(RpcTimeoutException.class,
                            runner.health().lastCrash().orElseThrow().cause().getClass()),
                    () -> assertTrue(runner.clientLoss().isEmpty()));
        }
    }

    /** What a host call that treats every failure as "unknown" does to a timeout. */
    private static void swallowingTimeout(RpcClient rpc) {
        try {
            rpc.callSync(SWALLOWED_METHOD, Map.of());
        } catch (RpcTimeoutException e) {
            // The script never hears of it.
        }
    }

    @Test
    void aTimeoutThatWasSwallowed_makesTheNextCallACrash_andTheRunLogNamesTheCallThatTimedOut() throws Exception {
        try (ScriptedAgentPipe agent = ScriptedAgentPipe.start(uniquePipeName(),
                List.of(List.of(PART_OF_A_REPLY)), NO_PAUSE_MS);
             PipeClient pipe = new PipeClient(agent.pipeName());
             RpcClient rpc = client(pipe)) {
            rpc.setTimeout(SHORT_DEADLINE_MS);
            ScriptRunner runner = runner(pipe, () -> {
                swallowingTimeout(rpc);
                rpc.callSync(METHOD, Map.of("id", 1));
            });

            runToEnd(runner);

            String log = Files.readString(logs.currentOrLastLog(CONNECTION, runner.getScriptName()).orElseThrow());
            assertAll(
                    () -> assertTrue(runner.health().lastCrash().isPresent()),
                    () -> assertTrue(runner.clientLoss().isEmpty()),
                    () -> assertTrue(log.contains("=== CRASH "), log),
                    () -> assertTrue(log.contains("RPC call failed: " + METHOD), log),
                    () -> assertTrue(log.contains("RPC call '" + SWALLOWED_METHOD + "' timed out"), log));
        }
    }

    @Test
    void afterAReopen_anEarlierTimeoutIsForgotten_andAClientThatHangsUpIsClientClosed() throws Exception {
        try (ScriptedAgentPipe hung = ScriptedAgentPipe.start(uniquePipeName(),
                List.of(List.of(PART_OF_A_REPLY)), NO_PAUSE_MS);
             FakeAgentPipe agent = FakeAgentPipe.start(uniquePipeName());
             PipeClient pipe = new PipeClient(hung.pipeName());
             RpcClient rpc = client(pipe)) {
            rpc.setTimeout(SHORT_DEADLINE_MS);
            swallowingTimeout(rpc);
            assertFalse(pipe.isOpen(), "the premise: the timeout closed the pipe");

            rpc.setTimeout(RpcClient.DEFAULT_TIMEOUT_MS);
            rpc.reconnect(agent.pipeName());
            rpc.callSync(METHOD, Map.of("id", 1));
            agent.hangUp();
            ScriptRunner runner = runner(pipe, () -> rpc.callSync(METHOD, Map.of("id", 1)));
            runToEnd(runner);

            assertAll(
                    () -> assertEquals(Optional.of(ClientLoss.CLIENT_CLOSED), runner.clientLoss()),
                    () -> assertTrue(runner.health().lastCrash().isEmpty()));
        }
    }

    @Test
    void aReplyThatIsNoFrame_isACrash_notALostClient() throws Exception {
        try (ScriptedAgentPipe agent = ScriptedAgentPipe.start(uniquePipeName(),
                List.of(List.of(NEGATIVE_LENGTH)), NO_PAUSE_MS);
             PipeClient pipe = new PipeClient(agent.pipeName());
             RpcClient rpc = client(pipe)) {
            ScriptRunner runner = runner(pipe, () -> rpc.callSync(METHOD, Map.of("id", 1)));

            runToEnd(runner);

            assertAll(
                    () -> assertEquals(CorruptFrameException.class,
                            runner.health().lastCrash().orElseThrow().cause().getCause().getClass()),
                    () -> assertTrue(runner.clientLoss().isEmpty()));
        }
    }

    /** The reader has found the pipe broken but not closed it yet when a script's call fails too. */
    @Test
    void aCallThatFailsWhileTheReaderIsStillClosingThePipe_leavesItClosed() throws Exception {
        PipeClient pipe = mock(PipeClient.class);
        AtomicBoolean isOpen = new AtomicBoolean(true);
        CountDownLatch readerIsClosing = new CountDownLatch(1);
        CountDownLatch mayClose = new CountDownLatch(1);
        when(pipe.isOpen()).thenAnswer(ignored -> isOpen.get());
        when(pipe.available()).thenThrow(new PipeException("the pipe has ended"));
        doThrow(new PipeException("the pipe has ended")).when(pipe).send(any());
        doAnswer(ignored -> {
            if (Thread.currentThread().getName().equals("rpc-reader")) {
                readerIsClosing.countDown();
                mayClose.await();
            }
            isOpen.set(false);
            return null;
        }).when(pipe).close();
        try (RpcClient rpc = client(pipe)) {
            assertTrue(readerIsClosing.await(ScriptWaits.LIMIT_MS, TimeUnit.MILLISECONDS));

            assertThrows(RpcException.class, () -> rpc.callSync(METHOD, Map.of("id", 1)));

            assertFalse(pipe.isOpen(), "the script would be told that its client is still there");
        } finally {
            mayClose.countDown();
        }
    }

    @Test
    void anErrorTheAgentAnswered_isACrash() throws Exception {
        byte[] refusal = ScriptedAgentPipe.frame(
                MessagePackCodec.encode(Map.of("id", 1, "error", "The pipe is being closed")));
        try (ScriptedAgentPipe agent = ScriptedAgentPipe.start(uniquePipeName(),
                List.of(List.of(refusal)), NO_PAUSE_MS);
             PipeClient pipe = new PipeClient(agent.pipeName());
             RpcClient rpc = client(pipe)) {
            ScriptRunner runner = runner(pipe, () -> rpc.callSync(METHOD, Map.of("id", 1)));

            runToEnd(runner);

            assertAll(
                    () -> assertEquals(RpcRemoteException.class,
                            runner.health().lastCrash().orElseThrow().cause().getClass()),
                    () -> assertTrue(runner.clientLoss().isEmpty()));
        }
    }
}
