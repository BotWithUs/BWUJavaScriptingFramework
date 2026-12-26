package com.botwithus.bot.cli;

import com.botwithus.bot.core.shm.Layout;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;

/**
 * The shared memory a connect opens beside the agent's pipe, made by the test:
 * a real named mapping with a valid header and an empty snapshot and event
 * ring. With a {@link TestPipeServer} for the same pid it lets
 * {@link CliContext#connect(String)} build a whole connection with no game
 * client running.
 */
final class TestAgentMapping implements AutoCloseable {

    private static final long INVALID_HANDLE = -1L;
    private static final int PAGE_READWRITE = 0x4;
    private static final int FILE_MAP_WRITE = 0x2;

    private static final int SNAPSHOT_0 = Layout.HEADER_SIZE;
    private static final int SNAPSHOT_1 = SNAPSHOT_0 + Layout.SNAPSHOT_SIZE;
    private static final int RING = SNAPSHOT_1 + Layout.SNAPSHOT_SIZE;
    private static final int RING_SIZE = Layout.RING_SLOTS_OFFSET + Layout.EVENT_RING_SLOTS * Layout.EVENT_SLOT_SIZE;
    private static final int TOTAL_SIZE = RING + RING_SIZE;

    private static final Linker LINKER = Linker.nativeLinker();

    private final Arena arena = Arena.ofShared();
    private final MethodHandle unmapViewOfFile;
    private final MethodHandle closeHandle;
    private final MemorySegment handle;
    private final MemorySegment view;

    /** @param pid the made-up client's process id, which names the mapping */
    TestAgentMapping(long pid) throws Throwable {
        SymbolLookup kernel32 = SymbolLookup.libraryLookup("kernel32", arena);
        MethodHandle createFileMapping = LINKER.downcallHandle(kernel32.findOrThrow("CreateFileMappingW"),
                FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                        ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
        MethodHandle mapViewOfFile = LINKER.downcallHandle(kernel32.findOrThrow("MapViewOfFile"),
                FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG));
        FunctionDescriptor takesOnePointer = FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS);
        unmapViewOfFile = LINKER.downcallHandle(kernel32.findOrThrow("UnmapViewOfFile"), takesOnePointer);
        closeHandle = LINKER.downcallHandle(kernel32.findOrThrow("CloseHandle"), takesOnePointer);
        MemorySegment name = arena.allocateFrom(Layout.MAPPING_NAME_PREFIX + pid, StandardCharsets.UTF_16LE);
        // rule-exception: {rule:no-casts} - invokeExact is signature-polymorphic; the cast declares its return type.
        handle = (MemorySegment) createFileMapping.invokeExact(MemorySegment.ofAddress(INVALID_HANDLE),
                MemorySegment.NULL, PAGE_READWRITE, 0, TOTAL_SIZE, name);
        if (handle.address() == 0) {
            throw new IllegalStateException("CreateFileMappingW failed for pid " + pid);
        }
        // rule-exception: {rule:no-casts} - as above.
        MemorySegment mapped = (MemorySegment) mapViewOfFile.invokeExact(handle, FILE_MAP_WRITE, 0, 0,
                (long) TOTAL_SIZE);
        if (mapped.address() == 0) {
            throw new IllegalStateException("MapViewOfFile failed for pid " + pid);
        }
        view = mapped.reinterpret(TOTAL_SIZE);
        writeHeader(pid);
    }

    private void writeHeader(long pid) {
        view.set(ValueLayout.JAVA_INT, Layout.HEADER_MAGIC_OFFSET, Layout.MAGIC);
        view.set(ValueLayout.JAVA_INT, Layout.HEADER_VERSION_OFFSET, Layout.PROTOCOL_VERSION);
        view.set(ValueLayout.JAVA_INT, Layout.HEADER_HEADERSIZE_OFFSET, Layout.HEADER_SIZE);
        view.set(ValueLayout.JAVA_INT, Layout.HEADER_SNAPSHOTSIZE_OFFSET, Layout.SNAPSHOT_SIZE);
        view.set(ValueLayout.JAVA_INT, Layout.HEADER_SNAPSHOTOFF0_OFFSET, SNAPSHOT_0);
        view.set(ValueLayout.JAVA_INT, Layout.HEADER_SNAPSHOTOFF1_OFFSET, SNAPSHOT_1);
        view.set(ValueLayout.JAVA_INT, Layout.HEADER_RINGOFF_OFFSET, RING);
        view.set(ValueLayout.JAVA_INT, Layout.HEADER_RINGSIZE_OFFSET, RING_SIZE);
        view.set(ValueLayout.JAVA_LONG, Layout.HEADER_TARGETPID_OFFSET, pid);
        view.set(ValueLayout.JAVA_INT, RING + Layout.RING_SLOTCOUNT_OFFSET, Layout.EVENT_RING_SLOTS);
        view.set(ValueLayout.JAVA_INT, RING + Layout.RING_SLOTMASK_OFFSET, Layout.EVENT_RING_SLOTS - 1);
    }

    @Override
    public void close() {
        try {
            int ignoredUnmap = (int) unmapViewOfFile.invokeExact(MemorySegment.ofAddress(view.address()));
            int ignoredClose = (int) closeHandle.invokeExact(handle);
        } catch (Throwable t) {
            throw new IllegalStateException(t);
        } finally {
            arena.close();
        }
    }
}
