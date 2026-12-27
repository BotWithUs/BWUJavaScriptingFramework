package com.botwithus.bot.core.launcher;

import com.botwithus.bot.core.launcher.PipeServerIdentity.AccessEntry;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.VarHandle;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_SHORT;

/**
 * The Windows calls {@link WindowsPipe} is built on, through Panama: opening a
 * pipe at a chosen security level, reading its identity, and its I/O.
 */
final class WindowsPipeApi {

    /** {@code GENERIC_READ | GENERIC_WRITE}. */
    private static final int ACCESS_READ_WRITE = 0xC0000000;
    private static final int OPEN_EXISTING = 3;
    /** {@code SECURITY_SQOS_PRESENT | SECURITY_IDENTIFICATION}. */
    private static final int IDENTIFICATION_ONLY = 0x00110000;
    private static final long INVALID_HANDLE = -1L;
    private static final int ERROR_BROKEN_PIPE = 109;
    private static final int END_OF_PIPE = -1;

    /** {@code FileFsDeviceInformation}: two 32-bit values, the device type and its characteristics. */
    private static final int FS_DEVICE_INFORMATION = 4;
    private static final int FS_DEVICE_BYTES = 8;
    private static final int IO_STATUS_BYTES = 16;

    private static final int SE_KERNEL_OBJECT = 6;
    /** {@code OWNER | DACL | LABEL _SECURITY_INFORMATION}. */
    private static final int OWNER_ACCESS_AND_LABEL = 0x1 | 0x4 | 0x10;

    /** The {@code ACL} header: size at 2, entry count at 4, entries from 8. */
    private static final int ACL_HEADER_BYTES = 8;
    private static final int ACL_SIZE_OFFSET = 2;
    private static final int ACL_COUNT_OFFSET = 4;
    /** An entry: type at 0, flags at 1, size at 2, mask at 4, and in the types read here the SID at 8. */
    private static final int ACE_FLAGS_OFFSET = 1;
    private static final int ACE_SIZE_OFFSET = 2;
    private static final int ACE_MASK_OFFSET = 4;
    private static final int ACE_SID_OFFSET = 8;

    /** Bound for reading a SID string, which is under 200 characters. */
    private static final int MAX_SID_STRING_BYTES = 1024;

    private static final Linker LINKER = Linker.nativeLinker();
    private static final MemoryLayout CALL_STATE = Linker.Option.captureStateLayout();
    private static final VarHandle LAST_ERROR = CALL_STATE.varHandle(
            MemoryLayout.PathElement.groupElement("GetLastError"));
    private static final Linker.Option CAPTURE = Linker.Option.captureCallState("GetLastError");

    private final MethodHandle createFile;
    private final MethodHandle readFile;
    private final MethodHandle writeFile;
    private final MethodHandle peekNamedPipe;
    private final MethodHandle cancelIo;
    private final MethodHandle closeHandle;
    private final MethodHandle localFree;
    private final MethodHandle queryVolume;
    private final MethodHandle getSecurityInfo;
    private final MethodHandle convertSidToStringSid;

    WindowsPipeApi() {
        Arena arena = Arena.global();
        SymbolLookup kernel32 = SymbolLookup.libraryLookup("kernel32", arena);
        SymbolLookup advapi32 = SymbolLookup.libraryLookup("advapi32", arena);
        SymbolLookup ntdll = SymbolLookup.libraryLookup("ntdll", arena);
        FunctionDescriptor transfer = FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS);
        createFile = LINKER.downcallHandle(kernel32.findOrThrow("CreateFileW"), FunctionDescriptor.of(ADDRESS,
                ADDRESS, JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS), CAPTURE);
        readFile = LINKER.downcallHandle(kernel32.findOrThrow("ReadFile"), transfer, CAPTURE);
        writeFile = LINKER.downcallHandle(kernel32.findOrThrow("WriteFile"), transfer, CAPTURE);
        peekNamedPipe = LINKER.downcallHandle(kernel32.findOrThrow("PeekNamedPipe"), FunctionDescriptor.of(JAVA_INT,
                ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS, ADDRESS), CAPTURE);
        cancelIo = LINKER.downcallHandle(kernel32.findOrThrow("CancelIoEx"),
                FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
        closeHandle = LINKER.downcallHandle(kernel32.findOrThrow("CloseHandle"),
                FunctionDescriptor.of(JAVA_INT, ADDRESS));
        localFree = LINKER.downcallHandle(kernel32.findOrThrow("LocalFree"), FunctionDescriptor.of(ADDRESS, ADDRESS));
        queryVolume = LINKER.downcallHandle(ntdll.findOrThrow("NtQueryVolumeInformationFile"),
                FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, JAVA_INT, JAVA_INT));
        getSecurityInfo = LINKER.downcallHandle(advapi32.findOrThrow("GetSecurityInfo"), FunctionDescriptor.of(
                JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS));
        convertSidToStringSid = LINKER.downcallHandle(advapi32.findOrThrow("ConvertSidToStringSidW"),
                FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS), CAPTURE);
    }

    /** Opens {@code path} for reading and writing, at identification level. */
    MemorySegment open(String path) throws IOException {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment state = arena.allocate(CALL_STATE);
            MemorySegment name = arena.allocateFrom(path, StandardCharsets.UTF_16LE);
            // rule-exception: {rule:no-casts} - invokeExact is signature-polymorphic; the cast declares
            // its return type and converts nothing (the same form core/shm/Kernel32 uses).
            MemorySegment handle = (MemorySegment) createFile.invokeExact(state, name, ACCESS_READ_WRITE, 0,
                    MemorySegment.NULL, OPEN_EXISTING, IDENTIFICATION_ONLY, MemorySegment.NULL);
            if (handle.address() == INVALID_HANDLE) {
                throw failed("CreateFileW", lastError(state));
            }
            return handle;
        } catch (Throwable t) {
            throw asIoException("CreateFileW", t);
        }
    }

    /** @return how many bytes were read, or -1 once the server has gone */
    int read(MemorySegment handle, byte[] into, int offset, int length) throws IOException {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment state = arena.allocate(CALL_STATE);
            MemorySegment buffer = arena.allocate(length);
            MemorySegment count = arena.allocate(JAVA_INT);
            int ok = (int) readFile.invokeExact(state, handle, buffer, length, count, MemorySegment.NULL);
            if (ok == 0) {
                int error = lastError(state);
                if (error == ERROR_BROKEN_PIPE) {
                    return END_OF_PIPE;
                }
                throw failed("ReadFile", error);
            }
            int read = count.get(JAVA_INT, 0);
            MemorySegment.copy(buffer, JAVA_BYTE, 0, into, offset, read);
            return read == 0 ? END_OF_PIPE : read;
        } catch (Throwable t) {
            throw asIoException("ReadFile", t);
        }
    }

    /** Writes all of {@code bytes}, in one call when the pipe takes it whole. */
    void write(MemorySegment handle, byte[] bytes) throws IOException {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment state = arena.allocate(CALL_STATE);
            MemorySegment buffer = arena.allocateFrom(JAVA_BYTE, bytes);
            MemorySegment count = arena.allocate(JAVA_INT);
            int written = 0;
            while (written < bytes.length) {
                int ok = (int) writeFile.invokeExact(state, handle, buffer.asSlice(written), bytes.length - written,
                        count, MemorySegment.NULL);
                if (ok == 0) {
                    throw failed("WriteFile", lastError(state));
                }
                written += count.get(JAVA_INT, 0);
            }
        } catch (Throwable t) {
            throw asIoException("WriteFile", t);
        }
    }

    /** @return how many bytes a read would return without blocking */
    int available(MemorySegment handle) throws IOException {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment state = arena.allocate(CALL_STATE);
            MemorySegment count = arena.allocate(JAVA_INT);
            int ok = (int) peekNamedPipe.invokeExact(state, handle, MemorySegment.NULL, 0, MemorySegment.NULL, count,
                    MemorySegment.NULL);
            if (ok == 0) {
                throw failed("PeekNamedPipe", lastError(state));
            }
            return count.get(JAVA_INT, 0);
        } catch (Throwable t) {
            throw asIoException("PeekNamedPipe", t);
        }
    }

    /** Ends any read or write another thread is waiting in on {@code handle}. */
    void cancel(MemorySegment handle) throws IOException {
        try {
            int ignored = (int) cancelIo.invokeExact(handle, MemorySegment.NULL);
        } catch (Throwable t) {
            throw asIoException("CancelIoEx", t);
        }
    }

    void close(MemorySegment handle) throws IOException {
        try {
            int ignored = (int) closeHandle.invokeExact(handle);
        } catch (Throwable t) {
            throw asIoException("CloseHandle", t);
        }
    }

    /**
     * Reads what Windows knows about the pipe behind {@code handle}.
     *
     * @throws IOException if any part of it cannot be read
     */
    PipeServerIdentity identify(MemorySegment handle) throws IOException {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment device = arena.allocate(FS_DEVICE_BYTES, JAVA_INT.byteAlignment());
            MemorySegment ioStatus = arena.allocate(IO_STATUS_BYTES, ADDRESS.byteAlignment());
            int status = (int) queryVolume.invokeExact(handle, ioStatus, device, FS_DEVICE_BYTES,
                    FS_DEVICE_INFORMATION);
            if (status != 0) {
                throw failed("NtQueryVolumeInformationFile", status);
            }
            return withSecurity(arena, handle, device.getAtIndex(JAVA_INT, 0), device.getAtIndex(JAVA_INT, 1));
        } catch (Throwable t) {
            throw asIoException("reading the pipe's identity", t);
        }
    }

    private PipeServerIdentity withSecurity(Arena arena, MemorySegment handle, int deviceType, int deviceTraits)
            throws Throwable {
        MemorySegment owner = arena.allocate(ADDRESS);
        MemorySegment accessList = arena.allocate(ADDRESS);
        MemorySegment labels = arena.allocate(ADDRESS);
        MemorySegment descriptor = arena.allocate(ADDRESS);
        int error = (int) getSecurityInfo.invokeExact(handle, SE_KERNEL_OBJECT, OWNER_ACCESS_AND_LABEL, owner,
                MemorySegment.NULL, accessList, labels, descriptor);
        if (error != 0) {
            throw failed("GetSecurityInfo", error);
        }
        try {
            return new PipeServerIdentity(deviceType, deviceTraits, sidString(arena, owner.get(ADDRESS, 0)),
                    entries(arena, accessList.get(ADDRESS, 0)),
                    entries(arena, labels.get(ADDRESS, 0)).orElse(List.of()));
        } finally {
            free(descriptor.get(ADDRESS, 0));
        }
    }

    /** @return the list's entries, or empty when there is no list at all */
    private Optional<List<AccessEntry>> entries(Arena arena, MemorySegment list) throws Throwable {
        if (list.address() == 0) {
            return Optional.empty();
        }
        int size = Short.toUnsignedInt(list.reinterpret(ACL_HEADER_BYTES).get(JAVA_SHORT, ACL_SIZE_OFFSET));
        MemorySegment acl = list.reinterpret(size);
        int count = Short.toUnsignedInt(acl.get(JAVA_SHORT, ACL_COUNT_OFFSET));
        List<AccessEntry> entries = new ArrayList<>(count);
        long offset = ACL_HEADER_BYTES;
        for (int i = 0; i < count; i++) {
            MemorySegment entry = acl.asSlice(offset);
            entries.add(entry(arena, entry));
            offset += Short.toUnsignedInt(entry.get(JAVA_SHORT, ACE_SIZE_OFFSET));
        }
        return Optional.of(entries);
    }

    private AccessEntry entry(Arena arena, MemorySegment entry) throws Throwable {
        int type = Byte.toUnsignedInt(entry.get(JAVA_BYTE, 0));
        String sid = switch (type) {
            case AccessEntry.TYPE_ALLOW, AccessEntry.TYPE_LABEL -> sidString(arena, entry.asSlice(ACE_SID_OFFSET));
            default -> "";
        };
        return new AccessEntry(type, Byte.toUnsignedInt(entry.get(JAVA_BYTE, ACE_FLAGS_OFFSET)),
                entry.get(JAVA_INT, ACE_MASK_OFFSET), sid);
    }

    private String sidString(Arena arena, MemorySegment sid) throws Throwable {
        MemorySegment state = arena.allocate(CALL_STATE);
        MemorySegment textOut = arena.allocate(ADDRESS);
        int ok = (int) convertSidToStringSid.invokeExact(state, sid, textOut);
        if (ok == 0) {
            throw failed("ConvertSidToStringSidW", lastError(state));
        }
        MemorySegment text = textOut.get(ADDRESS, 0);
        try {
            return text.reinterpret(MAX_SID_STRING_BYTES).getString(0, StandardCharsets.UTF_16LE);
        } finally {
            free(text);
        }
    }

    private void free(MemorySegment memory) throws Throwable {
        // rule-exception: {rule:no-casts} - invokeExact is signature-polymorphic; the cast declares
        // its return type and converts nothing (the same form core/shm/Kernel32 uses).
        MemorySegment ignored = (MemorySegment) localFree.invokeExact(memory);
    }

    private static int lastError(MemorySegment state) {
        return (int) LAST_ERROR.get(state, 0L);
    }

    private static IOException failed(String call, int error) {
        return new IOException(call + " failed: error " + error);
    }

    /** {@code invokeExact} declares {@code Throwable}; callers see one checked type. */
    private static IOException asIoException(String call, Throwable t) {
        return switch (t) {
            case IOException e -> e;
            default -> new IOException(call + " failed", t);
        };
    }
}
