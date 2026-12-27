package com.botwithus.bot.core.runtime;

/**
 * A client's pipe at one moment: whether it is open, and how often it has been reopened.
 * Two of these tell whether the pipe broke in between, even when it is open again.
 *
 * @param isOpen  whether the pipe is open
 * @param reopens how many times it was reopened since the host connected
 */
public record PipeLink(boolean isOpen, int reopens) {

    /** The link of a runner no connection was wired to: never broken. */
    static final PipeLink UNWIRED = new PipeLink(true, 0);

    /** Whether the pipe was down at some time from this moment to {@code later}. */
    boolean brokeBefore(PipeLink later) {
        return !isOpen || !equals(later);
    }
}
