package com.botwithus.bot.core.launcher;

/**
 * A length-framed, duplex byte channel to the service: one frame per
 * {@link #send}, one per {@link #read}. Production is a named pipe
 * ({@link PipeFrameChannel}); tests use an in-memory peer.
 *
 * <p>Like the pipe it wraps, a channel may not be read and written at the same
 * time from two threads. {@link ServiceSession} serialises access, and reads
 * only when {@link #available()} says a read will not block.</p>
 */
public interface FrameChannel extends AutoCloseable {

    /**
     * Sends one frame body.
     *
     * @throws ChannelClosedException if the channel is closed or broken
     */
    void send(byte[] body);

    /** @return bytes readable without blocking; 0 when none or closed */
    int available();

    /**
     * Reads one frame body, blocking until the whole frame has arrived.
     *
     * @throws ChannelClosedException if the channel is closed, broken, or the frame is malformed
     */
    byte[] read();

    /** @return whether the channel is still open */
    boolean isOpen();

    @Override
    void close();

    /** Opens a channel to the service. */
    @FunctionalInterface
    interface Opener {

        /**
         * @return an open channel
         * @throws ChannelClosedException when the service's pipe cannot be opened
         * @throws ServerRefusedException when the pipe opened, but its server is not
         *                                verified as the current user's launcher service;
         *                                nothing was sent to it
         */
        FrameChannel open();
    }

    /** The pipe's server is not verified as the current user's launcher service, so it was not used. */
    final class ServerRefusedException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        /** @param cause why the server could not be verified, or {@code null} when it was and failed */
        public ServerRefusedException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** The channel is closed, broken, or could not be opened. */
    final class ChannelClosedException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        /** Whether the service was there but did not answer in time, rather than gone. */
        private final boolean isTimeout;

        public ChannelClosedException(String message) {
            this(message, null, false);
        }

        public ChannelClosedException(String message, Throwable cause) {
            this(message, cause, false);
        }

        /** @param isTimeout whether a call went unanswered for its whole timeout */
        public ChannelClosedException(String message, Throwable cause, boolean isTimeout) {
            super(message, cause);
            this.isTimeout = isTimeout;
        }

        /** @return whether a call went unanswered for its whole timeout */
        public boolean isTimeout() {
            return isTimeout;
        }
    }
}
