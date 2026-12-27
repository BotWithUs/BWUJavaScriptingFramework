package com.botwithus.bot.core.launcher;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * One open client handle to a named pipe on this computer.
 *
 * <p>Reads and writes must come from one thread at a time, as on any pipe opened
 * for synchronous I/O. {@link #close()} may come from any thread: it ends a read
 * or write in progress, and the handle is released once nothing uses it.</p>
 */
final class WindowsPipe implements AutoCloseable {

    static final String PIPE_PREFIX = "\\\\.\\pipe\\";

    /** How long {@link #close()} keeps asking a read or write in progress to end, in steps. */
    private static final int CANCEL_ATTEMPTS = 100;
    private static final long CANCEL_STEP_MS = 10;

    private final WindowsPipeApi api;
    private final MemorySegment handle;
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition idle = lock.newCondition();
    private int callsInProgress;
    private boolean isClosed;

    private WindowsPipe(WindowsPipeApi api, MemorySegment handle) {
        this.api = api;
        this.handle = handle;
    }

    /**
     * @param name the pipe's name, without the pipe namespace prefix
     * @throws IOException if the pipe cannot be opened
     */
    static WindowsPipe open(WindowsPipeApi api, String name) throws IOException {
        if (name.isEmpty() || name.indexOf('\\') >= 0 || name.indexOf('/') >= 0) {
            throw new IllegalArgumentException("not a pipe name: " + name);
        }
        return openPath(api, PIPE_PREFIX + name);
    }

    /** Opens a full path. Package-private for {@code PipeFrameChannelTest}, which opens a plain file. */
    static WindowsPipe openPath(WindowsPipeApi api, String path) throws IOException {
        Objects.requireNonNull(api, "api");
        return new WindowsPipe(api, api.open(path));
    }

    /** What one call does with the handle. */
    @FunctionalInterface
    interface HandleCall<T> {
        T on(MemorySegment handle) throws IOException;
    }

    /**
     * Runs {@code call} with the handle, which stays open until it returns.
     *
     * @throws IOException if the pipe is closed or the call fails
     */
    <T> T use(HandleCall<T> call) throws IOException {
        enter();
        try {
            return call.on(handle);
        } finally {
            leave();
        }
    }

    int read(byte[] into, int offset, int length) throws IOException {
        return use(open -> api.read(open, into, offset, length));
    }

    void write(byte[] bytes) throws IOException {
        use(open -> {
            api.write(open, bytes);
            return bytes.length;
        });
    }

    int available() throws IOException {
        return use(api::available);
    }

    boolean isOpen() {
        lock.lock();
        try {
            return !isClosed;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void close() throws IOException {
        lock.lock();
        try {
            if (isClosed) {
                return;
            }
            isClosed = true;
            if (callsInProgress == 0) {
                api.close(handle);
                return;
            }
            endCallsInProgress();
        } finally {
            lock.unlock();
        }
    }

    /** Asks repeatedly, because a call that has not reached Windows yet cannot be cancelled. */
    private void endCallsInProgress() throws IOException {
        try {
            for (int i = 0; i < CANCEL_ATTEMPTS && callsInProgress > 0; i++) {
                api.cancel(handle);
                boolean ignored = idle.await(CANCEL_STEP_MS, TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void enter() throws IOException {
        lock.lock();
        try {
            if (isClosed) {
                throw new IOException("Pipe is closed");
            }
            callsInProgress++;
        } finally {
            lock.unlock();
        }
    }

    /** The last call out of a closed pipe releases the handle. */
    private void leave() throws IOException {
        lock.lock();
        try {
            callsInProgress--;
            if (isClosed && callsInProgress == 0) {
                api.close(handle);
                idle.signalAll();
            }
        } finally {
            lock.unlock();
        }
    }
}
