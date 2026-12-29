package com.botwithus.bot.core.rpc;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.ScriptContext;
import com.botwithus.bot.core.msgpack.MessagePackCodec;
import com.botwithus.bot.core.pipe.PipeClient;
import com.botwithus.bot.core.runtime.ClientLoss;
import com.botwithus.bot.core.runtime.PipeLink;
import com.botwithus.bot.core.runtime.ScriptRunner;
import com.botwithus.bot.core.runtime.ScriptRuntime;
import com.botwithus.bot.core.runtime.ScriptWaits;
import com.botwithus.bot.core.runtime.StartOutcome;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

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

    private static ScriptRunner runner(PipeClient pipe, Body body) {
        ScriptRuntime runtime = new ScriptRuntime(mock(ScriptContext.class));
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
