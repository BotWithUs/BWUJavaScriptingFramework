package com.botwithus.bot.cli;

import com.botwithus.bot.core.msgpack.MessagePackCodec;
import com.botwithus.bot.core.pipe.PipeClient;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/** An agent's pipe for one client that refuses every call at once, so closing the client never waits for a reply. */
final class AnsweringPipe implements AutoCloseable {

    private static final int DUPLEX = 0x3;
    private static final int BUFFER_BYTES = 4096;
    private static final Linker LINKER = Linker.nativeLinker();

    private final Arena arena = Arena.ofShared();
    private final SymbolLookup kernel32 = SymbolLookup.libraryLookup("kernel32", arena);
    private final MethodHandle connect = call("ConnectNamedPipe", ValueLayout.ADDRESS, ValueLayout.ADDRESS);
    private final MethodHandle read = transfer("ReadFile");
    private final MethodHandle write = transfer("WriteFile");
    private final MethodHandle cancel = call("CancelIoEx", ValueLayout.ADDRESS, ValueLayout.ADDRESS);
    private final MethodHandle closeHandle = call("CloseHandle", ValueLayout.ADDRESS);
    private final MemorySegment handle;
    private final Thread server;
    private volatile boolean isClosing;

    /** One of up to {@code instances} servers of the pipe {@code name}. */
    AnsweringPipe(String name, int instances) throws Throwable {
        MethodHandle create = LINKER.downcallHandle(kernel32.findOrThrow("CreateNamedPipeW"),
                FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
        MemorySegment wideName = arena.allocateFrom("\\\\.\\pipe\\" + name, StandardCharsets.UTF_16LE);
        // rule-exception: {rule:no-casts} - invokeExact is signature-polymorphic; the cast declares its return type.
        handle = (MemorySegment) create.invokeExact(wideName, DUPLEX, 0, instances, BUFFER_BYTES, BUFFER_BYTES, 0,
                MemorySegment.NULL);
        if (handle.address() == -1L) {
            throw new IllegalStateException("CreateNamedPipeW failed for " + name);
        }
        server = Thread.ofPlatform().daemon().name("test-agent-" + name).start(this::serve);
    }

    private MethodHandle call(String function, ValueLayout... arguments) {
        return LINKER.downcallHandle(kernel32.findOrThrow(function),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, arguments));
    }

    private MethodHandle transfer(String function) {
        return call(function, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
                ValueLayout.ADDRESS);
    }

    private void serve() {
        try {
            int ignored = (int) connect.invokeExact(handle, MemorySegment.NULL);
            while (!isClosing) {
                Map<String, Object> request = MessagePackCodec.decode(
                        PipeClient.readFrame(this::read, BUFFER_BYTES));
                send(MessagePackCodec.encode(Map.of("id", request.get("id"), "error", "Unknown method")));
            }
        } catch (IOException e) {
            // The client closed its end, or the test is over.
        } catch (Throwable t) {
            throw new IllegalStateException(t);
        }
    }

    private int read(byte[] buffer, int offset, int length) throws IOException {
        try (Arena local = Arena.ofConfined()) {
            MemorySegment bytes = local.allocate(length);
            MemorySegment count = local.allocate(ValueLayout.JAVA_INT);
            if ((int) read.invokeExact(handle, bytes, length, count, MemorySegment.NULL) == 0) {
                return -1;
            }
            int got = count.get(ValueLayout.JAVA_INT, 0);
            MemorySegment.copy(bytes, ValueLayout.JAVA_BYTE, 0, buffer, offset, got);
            return got;
        } catch (Throwable t) {
            throw new IOException(t);
        }
    }

    private void send(byte[] body) throws Throwable {
        try (Arena local = Arena.ofConfined()) {
            int length = Integer.BYTES + body.length;
            MemorySegment frame = local.allocate(length);
            frame.set(ValueLayout.JAVA_INT_UNALIGNED, 0, body.length);
            MemorySegment.copy(body, 0, frame, ValueLayout.JAVA_BYTE, Integer.BYTES, body.length);
            int ignored = (int) write.invokeExact(handle, frame, length, local.allocate(ValueLayout.JAVA_INT),
                    MemorySegment.NULL);
        }
    }

    @Override
    public void close() {
        isClosing = true;
        try {
            while (server.isAlive()) {
                int ignored = (int) cancel.invokeExact(handle, MemorySegment.NULL);
                server.join(1);
            }
            int ignored = (int) closeHandle.invokeExact(handle);
        } catch (Throwable t) {
            throw new IllegalStateException(t);
        }
        arena.close();
    }
}
