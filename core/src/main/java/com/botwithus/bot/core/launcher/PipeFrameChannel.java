package com.botwithus.bot.core.launcher;

import com.botwithus.bot.core.pipe.PipeClient;
import com.botwithus.bot.core.pipe.PipeException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * A {@link FrameChannel} over one of the launcher service's pipes, with the
 * protocol's 1 MiB frame cap. The framing ({@code [u32 LE length][body]}) is the
 * agent pipe's (ADR 2.3).
 *
 * <p><b>This is the only way to the launcher's pipes.</b> The opener verifies the
 * pipe's server on the handle it has just opened, before the channel exists
 * ({@link PipeServerIdentity} has the rule). The agent's pipe has its own client,
 * {@link PipeClient}.</p>
 */
public final class PipeFrameChannel implements FrameChannel {

    private static final Logger log = LoggerFactory.getLogger(PipeFrameChannel.class);

    /** Reads the identity of the pipe behind an open handle. */
    @FunctionalInterface
    interface IdentityQuery {

        /** @throws IOException if any part of the identity cannot be read */
        PipeServerIdentity identify(MemorySegment handle) throws IOException;
    }

    private final WindowsPipe pipe;

    private PipeFrameChannel(WindowsPipe pipe) {
        this.pipe = pipe;
    }

    /**
     * @param pipeName the pipe's name, without the pipe namespace prefix
     * @return an opener for that pipe, which refuses a server that is not the
     *         current user's launcher service
     */
    public static FrameChannel.Opener opener(String pipeName) {
        WindowsPipeApi api = new WindowsPipeApi();
        String userSid = ServiceScope.current().sid();
        return opener(api, pipeName, api::identify, () -> userSid);
    }

    /** Package-private for {@code PipeFrameChannelTest}, which stands in for the query and the user. */
    static FrameChannel.Opener opener(WindowsPipeApi api, String pipeName, IdentityQuery query,
                                      Supplier<String> userSid) {
        Objects.requireNonNull(query, "query");
        Objects.requireNonNull(userSid, "userSid");
        return () -> {
            WindowsPipe pipe;
            try {
                pipe = WindowsPipe.open(api, pipeName);
            } catch (IOException e) {
                throw new ChannelClosedException("cannot open " + pipeName, e);
            }
            verify(pipe, query, userSid);
            return new PipeFrameChannel(pipe);
        };
    }

    /** Returns only when the server is verified; otherwise closes {@code pipe} and throws. */
    private static void verify(WindowsPipe pipe, IdentityQuery query, Supplier<String> userSid) {
        Optional<String> refusal;
        try {
            refusal = pipe.use(query::identify).refusal(userSid.get());
        } catch (IOException | RuntimeException e) {
            closeQuietly(pipe);
            throw new ServerRefusedException("its server could not be verified (" + e.getMessage() + ")", e);
        }
        if (refusal.isPresent()) {
            closeQuietly(pipe);
            throw new ServerRefusedException(refusal.get(), null);
        }
    }

    @Override
    public void send(byte[] body) {
        if (body.length > LauncherProtocol.MAX_BODY_BYTES) {
            throw new IllegalArgumentException("frame body of " + body.length + " bytes is over the 1 MiB cap");
        }
        byte[] frame = ByteBuffer.allocate(Integer.BYTES + body.length).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(body.length).put(body).array();
        try {
            pipe.write(frame);
        } catch (IOException e) {
            throw new ChannelClosedException("send failed", e);
        }
    }

    @Override
    public int available() {
        try {
            return pipe.available();
        } catch (IOException e) {
            return 0;
        }
    }

    @Override
    public byte[] read() {
        try {
            return PipeClient.readFrame(pipe::read, LauncherProtocol.MAX_BODY_BYTES);
        } catch (IOException | PipeException e) {
            throw new ChannelClosedException("read failed", e);
        }
    }

    @Override
    public boolean isOpen() {
        return pipe.isOpen();
    }

    @Override
    public void close() {
        closeQuietly(pipe);
    }

    private static void closeQuietly(WindowsPipe pipe) {
        try {
            pipe.close();
        } catch (IOException e) {
            log.debug("Pipe close failed", e);
        }
    }
}
