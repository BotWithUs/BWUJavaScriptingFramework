package com.botwithus.bot.core.launcher;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.VarHandle;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/**
 * The server end of one instance of a real Windows pipe, under a made-up name,
 * with whatever security a test asks for. Never use a launcher pipe's name here.
 */
final class TestLauncherPipe implements AutoCloseable {

    /** What the server end sees of its client. */
    enum Client { WAITING, CONNECTED, LEFT_SENDING_NOTHING, SENT_DATA }

    /** The integrity this process gives the thread that creates the pipe. */
    enum Creator { NORMAL, LOW_INTEGRITY }

    private static final int PIPE_ACCESS_DUPLEX = 0x3;
    private static final int PIPE_REJECT_REMOTE_CLIENTS = 0x8;
    private static final int MAX_INSTANCES = 16;
    private static final int BUFFER_BYTES = 65536;
    private static final int ERROR_BROKEN_PIPE = 109;
    private static final int ERROR_BAD_PIPE = 230;
    private static final int ERROR_PIPE_LISTENING = 536;
    private static final int SDDL_REVISION = 1;
    private static final int TOKEN_ALL_ACCESS = 0xF01FF;
    private static final int TOKEN_QUERY = 0x8;
    private static final int LEVEL_IMPERSONATION = 2;
    private static final int TYPE_IMPERSONATION = 2;
    private static final int CLASS_IMPERSONATION_LEVEL = 9;
    private static final int CLASS_INTEGRITY = 25;
    private static final int SE_GROUP_INTEGRITY = 0x20;
    private static final int POINTER_PAIR_BYTES = 16;
    private static final int SECURITY_ATTRIBUTES_BYTES = 24;
    private static final String LOW_INTEGRITY = "S-1-16-4096";

    private static final Linker LINKER = Linker.nativeLinker();
    private static final MemoryLayout CALL_STATE = Linker.Option.captureStateLayout();
    private static final VarHandle LAST_ERROR = CALL_STATE.varHandle(
            MemoryLayout.PathElement.groupElement("GetLastError"));

    private final Arena arena = Arena.ofShared();
    private final MemorySegment state = arena.allocate(CALL_STATE);
    private final MemorySegment handle;
    private boolean isClosed;

    private TestLauncherPipe(String name, String sddl, Creator creator) throws Throwable {
        if (creator == Creator.LOW_INTEGRITY) {
            startLowIntegrity();
        }
        try {
            handle = create(name, sddl);
        } finally {
            if (creator == Creator.LOW_INTEGRITY) {
                check((int) advapi("RevertToSelf", FunctionDescriptor.of(JAVA_INT)).invokeExact(state),
                        "RevertToSelf");
            }
        }
    }

    /** @return a pipe name no launcher uses */
    static String madeUpName() {
        return "jbot_test_" + UUID.randomUUID().toString().replace("-", "");
    }

    /** @return the security the launcher service sets on its pipes, for {@code sid} */
    static String serviceSecurity(String sid) {
        return "D:P(A;;GRGW;;;" + sid + ")S:(ML;;NW;;;ME)";
    }

    /** A pipe made as the launcher service makes its own. */
    static TestLauncherPipe service(String name) throws Throwable {
        return new TestLauncherPipe(name, serviceSecurity(ServiceScope.current().sid()), Creator.NORMAL);
    }

    /** A pipe with the given security, made by a thread of the given integrity. */
    static TestLauncherPipe with(String name, String sddl, Creator creator) throws Throwable {
        return new TestLauncherPipe(name, sddl, creator);
    }

    /** What the server end sees now. Unread data shows as sent even after the client has gone. */
    Client client() throws Throwable {
        MemorySegment waiting = arena.allocate(JAVA_INT);
        int ok = (int) kernel("PeekNamedPipe", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS,
                ADDRESS, ADDRESS)).invokeExact(state, handle, MemorySegment.NULL, 0, MemorySegment.NULL, waiting,
                MemorySegment.NULL);
        if (ok != 0) {
            return waiting.get(JAVA_INT, 0) == 0 ? Client.CONNECTED : Client.SENT_DATA;
        }
        int error = lastError();
        return switch (error) {
            case ERROR_PIPE_LISTENING, ERROR_BAD_PIPE -> Client.WAITING;
            case ERROR_BROKEN_PIPE -> Client.LEFT_SENDING_NOTHING;
            default -> throw new IllegalStateException("PeekNamedPipe failed: " + error);
        };
    }

    MemorySegment handle() {
        return handle;
    }

    /** Reports the security level the client opened the pipe with. Read from the client first. */
    int impersonationLevel() throws Throwable {
        check((int) advapi("ImpersonateNamedPipeClient", FunctionDescriptor.of(JAVA_INT, ADDRESS))
                .invokeExact(state, handle), "ImpersonateNamedPipeClient");
        try {
            MemorySegment token = arena.allocate(ADDRESS);
            check((int) advapi("OpenThreadToken", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT,
                    ADDRESS)).invokeExact(state, pseudoHandle("GetCurrentThread"), TOKEN_QUERY, 1, token),
                    "OpenThreadToken");
            MemorySegment level = arena.allocate(JAVA_INT);
            MemorySegment needed = arena.allocate(JAVA_INT);
            int size = Math.toIntExact(JAVA_INT.byteSize());
            check((int) advapi("GetTokenInformation", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS,
                    JAVA_INT, ADDRESS)).invokeExact(state, token.get(ADDRESS, 0), CLASS_IMPERSONATION_LEVEL, level,
                    size, needed), "GetTokenInformation");
            closeHandle(token.get(ADDRESS, 0));
            return level.get(JAVA_INT, 0);
        } finally {
            check((int) advapi("RevertToSelf", FunctionDescriptor.of(JAVA_INT)).invokeExact(state), "RevertToSelf");
        }
    }

    @Override
    public void close() {
        if (isClosed) {
            return;
        }
        isClosed = true;
        try {
            closeHandle(handle);
        } catch (Throwable t) {
            throw new IllegalStateException(t);
        } finally {
            arena.close();
        }
    }

    private MemorySegment create(String name, String sddl) throws Throwable {
        MemorySegment descriptor = arena.allocate(ADDRESS);
        check((int) advapi("ConvertStringSecurityDescriptorToSecurityDescriptorW", FunctionDescriptor.of(JAVA_INT,
                ADDRESS, JAVA_INT, ADDRESS, ADDRESS)).invokeExact(state, wide(sddl), SDDL_REVISION, descriptor,
                MemorySegment.NULL), "ConvertStringSecurityDescriptorToSecurityDescriptorW");
        MemorySegment attributes = arena.allocate(SECURITY_ATTRIBUTES_BYTES, ADDRESS.byteAlignment());
        attributes.set(JAVA_INT, 0, SECURITY_ATTRIBUTES_BYTES);
        attributes.set(ADDRESS, ADDRESS.byteSize(), descriptor.get(ADDRESS, 0));
        // rule-exception: {rule:no-casts} - invokeExact is signature-polymorphic; the cast declares its return type.
        MemorySegment pipe = (MemorySegment) kernel("CreateNamedPipeW", FunctionDescriptor.of(ADDRESS, ADDRESS,
                JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS)).invokeExact(state,
                wide(WindowsPipe.PIPE_PREFIX + name), PIPE_ACCESS_DUPLEX, PIPE_REJECT_REMOTE_CLIENTS, MAX_INSTANCES,
                BUFFER_BYTES, BUFFER_BYTES, 0, attributes);
        check(pipe.address() == -1L ? 0 : 1, "CreateNamedPipeW");
        return pipe;
    }

    /** Runs this thread at low integrity until it is reverted. */
    private void startLowIntegrity() throws Throwable {
        MemorySegment own = arena.allocate(ADDRESS);
        MemorySegment low = arena.allocate(ADDRESS);
        MemorySegment sid = arena.allocate(ADDRESS);
        check((int) advapi("OpenProcessToken", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS))
                .invokeExact(state, pseudoHandle("GetCurrentProcess"), TOKEN_ALL_ACCESS, own), "OpenProcessToken");
        check((int) advapi("DuplicateTokenEx", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT,
                JAVA_INT, ADDRESS)).invokeExact(state, own.get(ADDRESS, 0), TOKEN_ALL_ACCESS, MemorySegment.NULL,
                LEVEL_IMPERSONATION, TYPE_IMPERSONATION, low), "DuplicateTokenEx");
        check((int) advapi("ConvertStringSidToSidW", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS))
                .invokeExact(state, wide(LOW_INTEGRITY), sid), "ConvertStringSidToSidW");
        MemorySegment label = arena.allocate(POINTER_PAIR_BYTES, ADDRESS.byteAlignment());
        label.set(ADDRESS, 0, sid.get(ADDRESS, 0));
        label.set(JAVA_INT, ADDRESS.byteSize(), SE_GROUP_INTEGRITY);
        check((int) advapi("SetTokenInformation", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS,
                JAVA_INT)).invokeExact(state, low.get(ADDRESS, 0), CLASS_INTEGRITY, label, POINTER_PAIR_BYTES),
                "SetTokenInformation");
        check((int) advapi("SetThreadToken", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS))
                .invokeExact(state, MemorySegment.NULL, low.get(ADDRESS, 0)), "SetThreadToken");
        closeHandle(own.get(ADDRESS, 0));
        closeHandle(low.get(ADDRESS, 0));
    }

    private MemorySegment pseudoHandle(String function) throws Throwable {
        // rule-exception: {rule:no-casts} - invokeExact is signature-polymorphic; the cast declares its return type.
        return (MemorySegment) kernel(function, FunctionDescriptor.of(ADDRESS)).invokeExact(state);
    }

    private void closeHandle(MemorySegment open) throws Throwable {
        int ignored = (int) kernel("CloseHandle", FunctionDescriptor.of(JAVA_INT, ADDRESS)).invokeExact(state, open);
    }

    private MethodHandle kernel(String function, FunctionDescriptor descriptor) {
        return bind("kernel32", function, descriptor);
    }

    private MethodHandle advapi(String function, FunctionDescriptor descriptor) {
        return bind("advapi32", function, descriptor);
    }

    private static MethodHandle bind(String library, String function, FunctionDescriptor descriptor) {
        return LINKER.downcallHandle(SymbolLookup.libraryLookup(library, Arena.global()).findOrThrow(function),
                descriptor, Linker.Option.captureCallState("GetLastError"));
    }

    private MemorySegment wide(String text) {
        return arena.allocateFrom(text, StandardCharsets.UTF_16LE);
    }

    private int lastError() {
        return (int) LAST_ERROR.get(state, 0L);
    }

    private void check(int result, String call) {
        if (result == 0) {
            throw new IllegalStateException(call + " failed: " + lastError());
        }
    }
}
