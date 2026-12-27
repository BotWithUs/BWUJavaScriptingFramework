package com.botwithus.bot.core.rpc;

import com.botwithus.bot.core.msgpack.MessagePackCodec;
import com.botwithus.bot.core.pipe.PipeClient;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The deadline of a call given extra reply time, over a real byte-mode named pipe.
 *
 * <p>The agent's reply is split into three writes with a pause between them, so
 * the call completes only once both pauses are over. Two writes would not do for
 * the timeouts: closing a pipe on Windows waits for the read already in progress,
 * so a call whose last read was pending at its deadline still gets its reply.
 * With three, a read is left to fail after the pipe was closed.</p>
 */
@EnabledOnOs(OS.WINDOWS)
class RpcClientExtraReplyTimeTest {

    private static final String METHOD = "send_key";
    private static final int FIRST_CALL_ID = 1;
    /** Both inside the reply's body, so the first two writes end mid-frame. */
    private static final int FIRST_SPLIT = 6;
    private static final int SECOND_SPLIT = 9;

    private static final long BASE_TIMEOUT_MS = 300L;
    /** One pause between writes; already well past the base timeout. */
    private static final int PAUSE_MS = 1_200;
    /** Generous, so a slow machine does not fail the call that must succeed. */
    private static final long AMPLE_EXTRA_MS = 10_000L;
    /** Base plus this still ends well before the first pause does. */
    private static final long SHORT_EXTRA_MS = 200L;

    private static ScriptedAgentPipe startLateAgent() throws Exception {
        byte[] reply = ScriptedAgentPipe.frame(MessagePackCodec.encode(
                Map.of("id", FIRST_CALL_ID, "result", Map.of("sent_vk", true))));
        List<List<byte[]>> script = List.of(List.of(
                ScriptedAgentPipe.slice(reply, 0, FIRST_SPLIT),
                ScriptedAgentPipe.slice(reply, FIRST_SPLIT, SECOND_SPLIT),
                ScriptedAgentPipe.slice(reply, SECOND_SPLIT, reply.length)));
        String name = "BotWithUs_test_extra_" + ProcessHandle.current().pid() + "_" + System.nanoTime();
        return ScriptedAgentPipe.start(name, script, PAUSE_MS);
    }

    private static RpcClient clientOn(PipeClient pipe) {
        RpcClient rpc = new RpcClient(pipe);
        rpc.setTimeout(BASE_TIMEOUT_MS);
        return rpc;
    }

    @Test
    @DisplayName("a reply later than the timeout but inside timeout + extra succeeds, and the timeout is unchanged")
    void callSync_replyInsideExtraTime_succeeds() throws Exception {
        try (ScriptedAgentPipe agent = startLateAgent();
             PipeClient pipe = new PipeClient(agent.pipeName());
             RpcClient rpc = clientOn(pipe)) {
            Map<String, Object> reply = rpc.callSync(METHOD, Map.of(), AMPLE_EXTRA_MS);

            assertEquals(true, reply.get("sent_vk"));
            assertTrue(pipe.isOpen(), "the watchdog must not have closed the pipe");
            assertEquals(BASE_TIMEOUT_MS, rpc.getTimeout());
        }
    }

    @Test
    @DisplayName("a reply later than timeout + extra times out, and the exception names that deadline")
    void callSync_replyPastExtraTime_timesOut() throws Exception {
        try (ScriptedAgentPipe agent = startLateAgent();
             PipeClient pipe = new PipeClient(agent.pipeName());
             RpcClient rpc = clientOn(pipe)) {
            RpcTimeoutException timeout = assertThrows(RpcTimeoutException.class,
                    () -> rpc.callSync(METHOD, Map.of(), SHORT_EXTRA_MS));

            assertEquals(BASE_TIMEOUT_MS + SHORT_EXTRA_MS, timeout.getTimeoutMs());
        }
    }

    @Test
    @DisplayName("without extra time the same late reply times out at the configured timeout")
    void callSync_noExtraTime_timesOutAtTheConfiguredTimeout() throws Exception {
        try (ScriptedAgentPipe agent = startLateAgent();
             PipeClient pipe = new PipeClient(agent.pipeName());
             RpcClient rpc = clientOn(pipe)) {
            RpcTimeoutException timeout = assertThrows(RpcTimeoutException.class,
                    () -> rpc.callSync(METHOD, Map.of()));

            assertEquals(BASE_TIMEOUT_MS, timeout.getTimeoutMs());
        }
    }

    @Test
    void callSync_negativeExtraTime_isRefusedWithoutACall() throws Exception {
        try (ScriptedAgentPipe agent = startLateAgent();
             PipeClient pipe = new PipeClient(agent.pipeName());
             RpcClient rpc = clientOn(pipe)) {
            assertThrows(IllegalArgumentException.class, () -> rpc.callSync(METHOD, Map.of(), -1L));
            assertEquals(true, rpc.callSync(METHOD, Map.of(), AMPLE_EXTRA_MS).get("sent_vk"),
                    "the refused call must not have used the first id");
        }
    }
}
