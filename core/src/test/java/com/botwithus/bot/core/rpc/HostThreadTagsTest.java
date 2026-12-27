package com.botwithus.bot.core.rpc;

import com.botwithus.bot.core.msgpack.MessagePackCodec;
import com.botwithus.bot.core.pipe.PipeClient;
import com.botwithus.bot.core.pipe.PipeException;
import com.botwithus.bot.core.runtime.ConnectionContext;
import com.botwithus.bot.core.runtime.ScriptGate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The threads the RPC layer starts are the host's, whichever script's call started them.
 * They keep the connection their output is logged under.
 */
@Timeout(value = 3, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class HostThreadTagsTest {

    private static final long WAIT_SECONDS = 60L;
    private static final long SHORT_TIMEOUT_MS = 50L;
    private static final String SCRIPT = "Alpha";
    private static final String CONNECTION = "BotWithUs_1";
    /** No script, and output still attributed to the connection. */
    private static final String HOSTS = "null on " + CONNECTION;

    private final ScriptGate gate = new ScriptGate();
    private final PipeClient pipe = mock(PipeClient.class);
    private final CompletableFuture<String> seen = new CompletableFuture<>();

    private String whoseThread() {
        return gate.current() + " on " + ConnectionContext.get();
    }

    private String seen() throws Exception {
        return seen.get(WAIT_SECONDS, TimeUnit.SECONDS);
    }

    private RpcClient client() {
        RpcClient rpc = new RpcClient(pipe);
        rpc.setConnectionName(CONNECTION);
        rpc.setScriptGate(gate);
        return rpc;
    }

    @Test
    @DisplayName("the disconnect handler does not run as the script whose call found the pipe broken")
    void disconnectHandler() throws Exception {
        doThrow(new PipeException("broken")).when(pipe).send(any());
        try (RpcClient rpc = client()) {
            rpc.setDisconnectHandler(_ -> seen.complete(whoseThread()));

            gate.runAs(SCRIPT, () -> assertThrows(RpcException.class, () -> rpc.callSync("x", Map.of())));

            assertEquals(HOSTS, seen());
        }
    }

    @Test
    @DisplayName("a topic survives a reconnect after the script whose call found the pipe broken was revoked")
    void topicSurvivesTheScriptsRevoke() throws Exception {
        AtomicBoolean isBroken = new AtomicBoolean();
        AtomicReference<Object> id = new AtomicReference<>();
        doAnswer(call -> {
            if (isBroken.get()) {
                throw new PipeException("broken");
            }
            byte[] request = call.getArgument(0);
            id.set(MessagePackCodec.decode(request).get("id"));
            return null;
        }).when(pipe).send(any());
        when(pipe.readMessage()).thenAnswer(
                _ -> MessagePackCodec.encode(Map.of("id", id.get(), "result", Map.of("ok", true))));
        try (RpcClient rpc = client()) {
            AtomicBoolean isLost = new AtomicBoolean();
            CountDownLatch reconnected = new CountDownLatch(1);
            rpc.subscribeTopic("ui.event", _ -> { }, () -> isLost.set(true));
            rpc.setDisconnectHandler(_ -> {
                gate.revoke(SCRIPT);
                isBroken.set(false);
                rpc.reconnect(CONNECTION);
                reconnected.countDown();
            });
            isBroken.set(true);

            gate.runAs(SCRIPT, () -> assertThrows(RpcException.class, () -> rpc.callSync("x", Map.of())));

            assertEquals(true, reconnected.await(WAIT_SECONDS, TimeUnit.SECONDS));
            assertFalse(isLost.get(), "the host's subscription was refused as the revoked script's");
        }
    }

    @Test
    @DisplayName("the reader does not run as the script that started the client")
    void reader() throws Exception {
        when(pipe.isOpen()).thenReturn(true);
        when(pipe.available()).thenAnswer(_ -> {
            seen.complete(whoseThread());
            return 0;
        });
        try (RpcClient rpc = client()) {
            gate.runAs(SCRIPT, rpc::start);

            assertEquals(HOSTS, seen());
        }
    }

    @Test
    @DisplayName("the call deadline's thread does not run as the script that made the first call")
    void callDeadline() throws Exception {
        CountDownLatch closed = new CountDownLatch(1);
        doAnswer(_ -> {
            seen.complete(String.valueOf(gate.current()));
            closed.countDown();
            return null;
        }).when(pipe).close();
        when(pipe.readMessage()).thenAnswer(_ -> {
            closed.await();
            throw new PipeException("closed");
        });
        try (RpcClient rpc = client()) {
            rpc.setTimeout(SHORT_TIMEOUT_MS);

            gate.runAs(SCRIPT, () -> assertThrows(RpcException.class, () -> rpc.callSync("x", Map.of())));

            assertEquals("null", seen());
        }
    }

    @Test
    @DisplayName("a recovery does not run as the script that asked for it")
    void recovery() throws Exception {
        ReconnectController.Reconnector alwaysFails = _ -> {
            if (gate.isRevoked(SCRIPT)) {
                seen.complete(whoseThread());
            }
            throw new PipeException("still down");
        };
        try (ReconnectController controller = new ReconnectController(_ -> { }, alwaysFails,
                _ -> new PipeResolution.Found(CONNECTION), CONNECTION, new ReconnectPolicy(1, 0, 1.0, 0),
                _ -> { }, _ -> { })) {
            controller.onDisconnectSync(new PipeException("drop"));
            gate.revoke(SCRIPT);

            gate.runAs(SCRIPT, controller::retryNow);

            assertEquals(HOSTS, seen());
        }
    }
}
