package com.botwithus.bot.cli;

import com.botwithus.bot.api.runtime.ReconnectState;
import com.botwithus.bot.core.rpc.ReconnectController;
import com.botwithus.bot.core.runtime.ClientLoss;
import com.botwithus.bot.core.runtime.ScriptRuntime;
import com.botwithus.bot.core.runtime.StartOutcome;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Why a connection whose pipe is closed says a script cannot start on it. */
class ConnectionLossTest {

    /** No Windows process has it: they are multiples of four, and far smaller. */
    private static final String GONE = "BotWithUs_2147483645";
    private static final String ALIVE = "BotWithUs_" + ProcessHandle.current().pid();
    private static final long NOW_MS = 1_000;

    private static Connection closed(String pipe) {
        Connection conn = new FakeAgent().connection(pipe, TestContexts.runtime(pipe));
        when(conn.getPipe().isOpen()).thenReturn(false);
        return conn;
    }

    private static void inState(Connection conn, ReconnectState state) {
        ReconnectController controller = mock(ReconnectController.class);
        when(controller.currentState()).thenReturn(state);
        conn.setReconnectController(controller);
    }

    private static void assertRefused(ClientLoss why, Connection conn) {
        ScriptRuntime runtime = conn.getRuntime();
        assertEquals(new StartOutcome.ClientDown(why), runtime.registerScript(new HeldScript()).requestStart());
    }

    @Test
    void aGameThatHasEnded_isAClosedClient() {
        assertRefused(ClientLoss.CLIENT_CLOSED, closed(GONE));
    }

    @Test
    void aGameThatHasEnded_isAClosedClient_evenWhileTheHostStillRetries() {
        Connection conn = closed(GONE);
        inState(conn, new ReconnectState.Reconnecting(NOW_MS, 1, NOW_MS));

        assertRefused(ClientLoss.CLIENT_CLOSED, conn);
    }

    @Test
    void aGameTheHostWasToldCrashed_isACrashedGame() {
        Connection conn = closed(GONE);
        conn.setGameCrashes(pid -> true);

        assertRefused(ClientLoss.GAME_CRASHED, conn);
    }

    @Test
    void aGameThatStillRuns_isReconnecting_whileTheHostRetries() {
        Connection conn = closed(ALIVE);
        conn.setGameCrashes(pid -> true);
        inState(conn, new ReconnectState.Reconnecting(NOW_MS, 1, NOW_MS));

        assertRefused(ClientLoss.RECONNECTING, conn);
    }

    @Test
    void aGameThatStillRuns_withNothingRetrying_isALostConnection() {
        assertRefused(ClientLoss.CONNECTION_LOST, closed(ALIVE));
    }
}
