package com.botwithus.bot.cli;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.ScriptContext;
import com.botwithus.bot.api.runtime.ReconnectState;
import com.botwithus.bot.core.rpc.ReconnectController;
import com.botwithus.bot.core.runtime.ClientLoss;
import com.botwithus.bot.core.runtime.ScriptRunner;
import com.botwithus.bot.core.runtime.ScriptRuntime;
import com.botwithus.bot.core.runtime.StartOutcome;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Why a connection whose pipe is closed says a script cannot start on it. */
class ConnectionLossTest {

    private static final String ALIVE = "BotWithUs_" + ProcessHandle.current().pid();
    private static final long NOW_MS = 1_000;

    private static Connection closed(String pipe) {
        Connection conn = open(pipe);
        when(conn.getPipe().isOpen()).thenReturn(false);
        return conn;
    }

    private static Connection open(String pipe) {
        return new FakeAgent().connection(pipe, TestContexts.runtime(pipe));
    }

    /** A connection to a game that has ended since; its pipe still looks open. */
    private static Connection toEndedGame() throws Exception {
        try (HeldProcess game = HeldProcess.start()) {
            Connection conn = open(game.pipeName());
            game.end();
            return conn;
        }
    }

    private static Connection closedByEndedGame() throws Exception {
        Connection conn = toEndedGame();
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
    void aGameThatHasEnded_isAClosedClient() throws Exception {
        assertRefused(ClientLoss.CLIENT_CLOSED, closedByEndedGame());
    }

    @Test
    void aGameThatHasEnded_isAClosedClient_evenWhileTheHostStillRetries() throws Exception {
        Connection conn = closedByEndedGame();
        inState(conn, new ReconnectState.Reconnecting(NOW_MS, 1, NOW_MS));

        assertRefused(ClientLoss.CLIENT_CLOSED, conn);
    }

    @Test
    void aGameTheHostWasToldCrashed_isACrashedGame() throws Exception {
        Connection conn = closedByEndedGame();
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

    @Test
    void aGameThatHasEnded_refusesAStart_beforeThePipeShowsIt() throws Exception {
        assertRefused(ClientLoss.CLIENT_CLOSED, toEndedGame());
    }

    @Test
    void aGameNothingIsKnownOf_canBeStartedOn_whileItsPipeIsOpen() {
        Connection conn = open("BotWithUs");
        ScriptRunner runner = conn.getRuntime().registerScript(new OneLoop());

        assertEquals(new StartOutcome.Started(), runner.requestStart());
        conn.getRuntime().stopAll();
    }

    private static final class OneLoop implements BotScript {
        @Override public void onStart(ScriptContext ctx) { }
        @Override public int onLoop() { return -1; }
        @Override public void onStop() { }
    }
}
