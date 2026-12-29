package com.botwithus.bot.core.util;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.VarHandle;
import java.nio.charset.StandardCharsets;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/**
 * {@link LibraryProbe} over {@code LoadLibraryW}. The JVM makes the same call with the path
 * in the system's older character set, so both search the same folders for the libraries a
 * library needs. A library that does load is released again at once.
 */
final class WindowsLibraryProbe implements LibraryProbe {

    private static final MemoryLayout CALL_STATE = Linker.Option.captureStateLayout();
    private static final VarHandle LAST_ERROR = CALL_STATE.varHandle(
            MemoryLayout.PathElement.groupElement("GetLastError"));

    private final MethodHandle loadLibrary;
    private final MethodHandle freeLibrary;

    WindowsLibraryProbe() {
        Linker linker = Linker.nativeLinker();
        SymbolLookup kernel32 = SymbolLookup.libraryLookup("kernel32", Arena.global());
        loadLibrary = linker.downcallHandle(kernel32.findOrThrow("LoadLibraryW"),
                FunctionDescriptor.of(ADDRESS, ADDRESS), Linker.Option.captureCallState("GetLastError"));
        freeLibrary = linker.downcallHandle(kernel32.findOrThrow("FreeLibrary"),
                FunctionDescriptor.of(JAVA_INT, ADDRESS));
    }

    @Override
    public int errorLoading(String library) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment state = arena.allocate(CALL_STATE);
            MemorySegment name = arena.allocateFrom(library, StandardCharsets.UTF_16LE);
            // rule-exception: {rule:no-casts} - invokeExact is signature-polymorphic; the casts here
            // declare its return type and convert nothing (the same form core/shm/Kernel32 uses).
            MemorySegment module = (MemorySegment) loadLibrary.invokeExact(state, name);
            if (module.address() == 0) {
                return (int) LAST_ERROR.get(state, 0L);
            }
            int ignored = (int) freeLibrary.invokeExact(module);
            return LOADED;
        } catch (Throwable t) {
            throw Throwables.rethrow(t, cause -> new IllegalStateException("LoadLibraryW failed", cause));
        }
    }
}
