package com.botwithus.bot.core.runtime;

import com.botwithus.bot.core.pipe.CorruptFrameException;
import com.botwithus.bot.core.pipe.PipeException;
import com.botwithus.bot.core.rpc.RpcException;
import com.botwithus.bot.core.rpc.RpcRemoteException;
import com.botwithus.bot.core.rpc.RpcTimeoutException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which exceptions say that the client's pipe closed: decided by type, never by message. */
class ClientLossTest {

    private static final long DEADLINE_MS = 10_000;
    private static final PipeException CLOSED = new PipeException("closed");

    static List<Throwable> closedPipes() {
        return List.of(
                CLOSED,
                new RpcException("RPC call failed: get_varp", CLOSED),
                new IllegalStateException("a script's own wrapper", new RpcException("call failed", CLOSED)));
    }

    static List<Throwable> faults() {
        RpcTimeoutException timeout = new RpcTimeoutException("get_varp", DEADLINE_MS);
        // A timeout closes the pipe itself, so a closed pipe may well be in its chain.
        timeout.initCause(CLOSED);
        return List.of(
                timeout,
                new IllegalStateException("wrapped", timeout),
                new RpcTimeoutException("get_varp", DEADLINE_MS),
                new RpcRemoteException("get_varp", "Pipe is closed"),
                new RpcException("Pipe is closed"),
                new RpcException("call failed", new CorruptFrameException("Invalid message length: -1")),
                new RpcException("call failed", new PipeException("Pipe is closed",
                        new RpcTimeoutException("get_health", DEADLINE_MS))),
                new NullPointerException("The pipe is being closed"));
    }

    @ParameterizedTest
    @MethodSource("closedPipes")
    void aPipeExceptionAnywhereInTheChain_isAClosedPipe(Throwable error) {
        assertTrue(ClientLoss.isClosedPipe(error));
    }

    @ParameterizedTest
    @MethodSource("faults")
    void timeoutsAgentErrorsAndTheScriptsOwnBugs_areNot_whateverTheySay(Throwable error) {
        assertFalse(ClientLoss.isClosedPipe(error));
    }

    @Test
    void aCauseChainThatLoops_isStillJudged() {
        IllegalStateException first = new IllegalStateException("first");
        first.initCause(new IllegalStateException("second", first));

        assertFalse(assertTimeoutPreemptively(Duration.ofSeconds(10), () -> ClientLoss.isClosedPipe(first)));
    }
}
