package com.botwithus.bot.core.runtime;

import com.botwithus.bot.core.pipe.CorruptFrameException;
import com.botwithus.bot.core.pipe.PipeException;
import com.botwithus.bot.core.rpc.RpcRemoteException;
import com.botwithus.bot.core.rpc.RpcTimeoutException;

/**
 * Why a client's pipe is down, as far as the host can tell, and what the user is told about
 * a script because of it: one that ended with the pipe, and one that cannot start without it.
 * Neither is the script's fault, so neither is a crash.
 */
public enum ClientLoss {

    /** The game process has ended. */
    CLIENT_CLOSED("Stopped: the game client closed.",
            "this game client is closed", "Launch it again, then press Run."),
    /** The game process has ended, and the host was told that it crashed. */
    GAME_CRASHED("Stopped: the game crashed.", CLIENT_CLOSED.whyDown, CLIENT_CLOSED.advice),
    /** The game process is there and the host is trying to reach it again. */
    RECONNECTING("Stopped: lost connection to the game. Relaunch the client if it doesn't come back.",
            "still reconnecting to this game client", "Press Run when it is back."),
    /** The game process is there, but the host is not connected to it and is not retrying. */
    CONNECTION_LOST(RECONNECTING.stoppedText,
            "the connection to this game client is lost", "Relaunch the client if it doesn't come back."),
    /** The host has reached the client again since. Ends a run, but never refuses a start. */
    CONNECTION_BACK("Stopped: the connection to the game was lost. It is back now; press Run.",
            CONNECTION_LOST.whyDown, CONNECTION_LOST.advice);

    /** Longer than any real cause chain; ends the walk of one that loops. */
    private static final int MAX_CAUSES = 32;

    private final String stoppedText;
    private final String whyDown;
    private final String advice;

    ClientLoss(String stoppedText, String whyDown, String advice) {
        this.stoppedText = stoppedText;
        this.whyDown = whyDown;
        this.advice = advice;
    }

    /** What a script that ended this way shows. */
    public String stoppedText() {
        return stoppedText;
    }

    /** What the user is told when a start is refused for this reason. */
    public String startText() {
        return "Can't start: " + startReason();
    }

    /** {@link #startText} for a sentence that already says that the script did not start. */
    public String startReason() {
        return whyDown + ". " + advice;
    }

    /** Why nothing can run on the client now, without advice and without a full stop. */
    public String whyDown() {
        return whyDown;
    }

    /** What {@link #isClosedPipe} makes of one exception in a chain. */
    private enum Sign { CLOSED_PIPE, FAULT, NONE }

    /**
     * Whether {@code error} came from a pipe that was closed or broken, judged by the types
     * in its cause chain and never by a message. A call the agent answered with an error and
     * a call that timed out are faults, even though a timeout closes the pipe as well, and
     * so is a frame that makes no sense.
     */
    static boolean isClosedPipe(Throwable error) {
        boolean isClosed = false;
        Throwable current = error;
        for (int depth = 0; current != null && depth < MAX_CAUSES; depth++) {
            Sign sign = signOf(current);
            if (sign == Sign.FAULT) {
                return false;
            }
            isClosed |= sign == Sign.CLOSED_PIPE;
            current = current.getCause();
        }
        return isClosed;
    }

    private static Sign signOf(Throwable error) {
        // rule-exception: {rule:no-instanceof} — see CLAUDE.md "Java rules exceptions". An
        // exception that crossed script code arrives as a Throwable, and its type is the only
        // thing that tells a closed pipe from a fault.
        return switch (error) {
            case RpcTimeoutException _, RpcRemoteException _, CorruptFrameException _ -> Sign.FAULT;
            case PipeException _ -> Sign.CLOSED_PIPE;
            default -> Sign.NONE;
        };
    }
}
