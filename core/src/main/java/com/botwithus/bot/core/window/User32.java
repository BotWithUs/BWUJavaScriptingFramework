package com.botwithus.bot.core.window;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Panama FFM downcall handles for the user32 entrypoints {@link GameWindows}
 * needs. LWJGL's {@code User32} binds none of the ones that find a window by
 * its process or read the foreground window, and the cli module may not make
 * restricted calls itself, so they are bound here, in core, which may.
 *
 * <p>Window handles cross as {@code long}: an {@code HWND} is a pointer-sized
 * value that Windows x64 passes in the same integer registers either way, and
 * a {@code long} keeps the callers free of {@code MemorySegment} casts.</p>
 *
 * <p>Initialised on first use only, which {@link GameWindows} guards to
 * Windows.</p>
 */
final class User32 {

    /** {@code GW_OWNER} for {@code GetWindow}: the window's owner. */
    static final int GW_OWNER = 4;
    /** {@code GW_HWNDPREV} for {@code GetWindow}: the window directly above. */
    private static final int GW_HWNDPREV = 3;
    private static final int SWP_NOSIZE = 0x0001;
    private static final int SWP_NOMOVE = 0x0002;
    private static final int SWP_NOACTIVATE = 0x0010;
    private static final int SWP_NOOWNERZORDER = 0x0200;
    /** Changes only the window's own place in the stack: not its size, position, activation or owner. */
    private static final int SWP_ORDER_ONLY = SWP_NOSIZE | SWP_NOMOVE | SWP_NOACTIVATE | SWP_NOOWNERZORDER;
    /** {@code GWLP_HWNDPARENT}: for a top-level window, its owner. */
    static final int GWLP_HWNDPARENT = -8;
    /** A {@code RECT} is four ints: left, top, right, bottom. */
    private static final int RECT_FIELDS = 4;
    private static final int RECT_RIGHT = 2;
    private static final int RECT_BOTTOM = 3;
    /** A {@code POINT} is two ints: x, y. */
    private static final int POINT_FIELDS = 2;
    /** A {@code WINDOWPLACEMENT} is eleven ints, the last four a {@code RECT}: where the window is when restored. */
    private static final int PLACEMENT_FIELDS = 11;
    private static final int PLACEMENT_RESTORED_RECT = 7;
    /** What an {@code EnumWindows} callback returns to be given the next window. */
    private static final int CONTINUE = 1;

    private static final Linker LINKER = Linker.nativeLinker();
    private static final SymbolLookup USER32 = SymbolLookup.libraryLookup("user32", Arena.global());

    /** {@code BOOL EnumWindows(WNDENUMPROC callback, LPARAM parameter);} */
    private static final MethodHandle ENUM_WINDOWS = handle("EnumWindows",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));
    /** {@code BOOL WNDENUMPROC(HWND, LPARAM parameter);} */
    private static final FunctionDescriptor ENUM_CALLBACK =
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG);
    private static final MethodHandle COLLECT = collectHandle();

    /** {@code DWORD GetWindowThreadProcessId(HWND, LPDWORD processId);} */
    private static final MethodHandle GET_WINDOW_THREAD_PROCESS_ID = handle("GetWindowThreadProcessId",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS));

    /** {@code BOOL IsWindow(HWND);} */
    private static final MethodHandle IS_WINDOW = handle("IsWindow",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG));

    /** {@code BOOL IsWindowVisible(HWND);} */
    private static final MethodHandle IS_WINDOW_VISIBLE = handle("IsWindowVisible",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG));

    /** {@code BOOL IsIconic(HWND);} */
    private static final MethodHandle IS_ICONIC = handle("IsIconic",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG));

    /** {@code HWND GetWindow(HWND, UINT command);} */
    private static final MethodHandle GET_WINDOW = handle("GetWindow",
            FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT));

    /** {@code BOOL GetClientRect(HWND, LPRECT);} */
    private static final MethodHandle GET_CLIENT_RECT = handle("GetClientRect",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS));

    /** {@code BOOL GetWindowPlacement(HWND, WINDOWPLACEMENT *);} */
    private static final MethodHandle GET_WINDOW_PLACEMENT = handle("GetWindowPlacement",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS));

    /** {@code BOOL ClientToScreen(HWND, LPPOINT);} */
    private static final MethodHandle CLIENT_TO_SCREEN = handle("ClientToScreen",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS));

    /** {@code HWND GetForegroundWindow(void);} */
    private static final MethodHandle GET_FOREGROUND_WINDOW = handle("GetForegroundWindow",
            FunctionDescriptor.of(ValueLayout.JAVA_LONG));

    /** {@code LONG_PTR SetWindowLongPtrW(HWND, int index, LONG_PTR value);} */
    private static final MethodHandle SET_WINDOW_LONG_PTR = handle("SetWindowLongPtrW",
            FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_LONG));

    /** {@code LONG_PTR GetWindowLongPtrW(HWND, int index);} */
    private static final MethodHandle GET_WINDOW_LONG_PTR = handle("GetWindowLongPtrW",
            FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT));

    /** {@code BOOL SetWindowPos(HWND, HWND insertAfter, int x, int y, int cx, int cy, UINT flags);} */
    private static final MethodHandle SET_WINDOW_POS = handle("SetWindowPos",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT));

    /** {@code BOOL IsHungAppWindow(HWND);} */
    private static final MethodHandle IS_HUNG_APP_WINDOW = handle("IsHungAppWindow",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG));

    /** {@code BOOL AttachThreadInput(DWORD thread, DWORD toThread, BOOL attach);} */
    private static final MethodHandle ATTACH_THREAD_INPUT = handle("AttachThreadInput",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT));

    private User32() {
    }

    private static MethodHandle handle(String name, FunctionDescriptor descriptor) {
        return LINKER.downcallHandle(USER32.find(name).orElseThrow(), descriptor);
    }

    private static MethodHandle collectHandle() {
        try {
            return MethodHandles.lookup().findStatic(User32.class, "collect",
                    MethodType.methodType(int.class, List.class, long.class, long.class));
        } catch (NoSuchMethodException | IllegalAccessException e) {
            throw new IllegalStateException("the EnumWindows callback is missing", e);
        }
    }

    /** The {@code EnumWindows} callback, once bound to the list it fills. */
    private static int collect(List<Long> windows, long window, long parameter) {
        windows.add(window);
        return CONTINUE;
    }

    /**
     * The top-level windows of desktop programs, topmost first, as they were at
     * one moment. Some of the shell's own are not among them. Windows
     * takes the list before handing any of it out, so a window that is raised
     * meanwhile is still in it. Stepping from each window to the next instead
     * would miss one raised past the step.
     */
    static List<Long> topLevelWindows() {
        List<Long> windows = new ArrayList<>();
        try (Arena scratch = Arena.ofConfined()) {
            MemorySegment callback = LINKER.upcallStub(COLLECT.bindTo(windows), ENUM_CALLBACK, scratch);
            int ignored = (int) ENUM_WINDOWS.invokeExact(callback, 0L);
            return windows;
        } catch (Throwable t) {
            throw new IllegalStateException("EnumWindows invocation failed", t);
        }
    }

    /** The id of the process that created {@code window}, or 0 for no such window. */
    static long processIdOf(long window) {
        try (Arena scratch = Arena.ofConfined()) {
            MemorySegment pid = scratch.allocate(ValueLayout.JAVA_INT);
            int thread = (int) GET_WINDOW_THREAD_PROCESS_ID.invokeExact(window, pid);
            return thread == 0 ? 0L : Integer.toUnsignedLong(pid.get(ValueLayout.JAVA_INT, 0));
        } catch (Throwable t) {
            throw new IllegalStateException("GetWindowThreadProcessId invocation failed", t);
        }
    }

    /** The id of the thread that created {@code window}, or 0 for no such window. */
    static int threadIdOf(long window) {
        try {
            return (int) GET_WINDOW_THREAD_PROCESS_ID.invokeExact(window, MemorySegment.NULL);
        } catch (Throwable t) {
            throw new IllegalStateException("GetWindowThreadProcessId invocation failed", t);
        }
    }

    static boolean isWindow(long window) {
        try {
            return (int) IS_WINDOW.invokeExact(window) != 0;
        } catch (Throwable t) {
            throw new IllegalStateException("IsWindow invocation failed", t);
        }
    }

    static boolean isWindowVisible(long window) {
        try {
            return (int) IS_WINDOW_VISIBLE.invokeExact(window) != 0;
        } catch (Throwable t) {
            throw new IllegalStateException("IsWindowVisible invocation failed", t);
        }
    }

    static boolean isIconic(long window) {
        try {
            return (int) IS_ICONIC.invokeExact(window) != 0;
        } catch (Throwable t) {
            throw new IllegalStateException("IsIconic invocation failed", t);
        }
    }

    /** {@code window}'s owner, or 0 when it has none. */
    static long ownerOf(long window) {
        return related(window, GW_OWNER);
    }

    /** The top-level window directly above {@code window}, or 0 for the topmost one. */
    static long windowAbove(long window) {
        return related(window, GW_HWNDPREV);
    }

    /**
     * Puts {@code window} directly below {@code above}, or on top for 0, without
     * moving, activating or resizing it, or moving its owner in the stack.
     */
    static void placeBelow(long window, long above) {
        try {
            int ignored = (int) SET_WINDOW_POS.invokeExact(window, above, 0, 0, 0, 0, SWP_ORDER_ONLY);
        } catch (Throwable t) {
            throw new IllegalStateException("SetWindowPos invocation failed", t);
        }
    }

    private static long related(long window, int relation) {
        try {
            return (long) GET_WINDOW.invokeExact(window, relation);
        } catch (Throwable t) {
            throw new IllegalStateException("GetWindow invocation failed", t);
        }
    }

    /** {@code window}'s client area in screen pixels, or empty when Windows cannot say. */
    static Optional<ClientArea> clientAreaOnScreen(long window) {
        try (Arena scratch = Arena.ofConfined()) {
            MemorySegment rect = scratch.allocate(ValueLayout.JAVA_INT, RECT_FIELDS);
            if ((int) GET_CLIENT_RECT.invokeExact(window, rect) == 0) {
                return Optional.empty();
            }
            MemorySegment origin = scratch.allocate(ValueLayout.JAVA_INT, POINT_FIELDS);
            if ((int) CLIENT_TO_SCREEN.invokeExact(window, origin) == 0) {
                return Optional.empty();
            }
            int width = rect.getAtIndex(ValueLayout.JAVA_INT, RECT_RIGHT) - rect.getAtIndex(ValueLayout.JAVA_INT, 0);
            int height = rect.getAtIndex(ValueLayout.JAVA_INT, RECT_BOTTOM) - rect.getAtIndex(ValueLayout.JAVA_INT, 1);
            return Optional.of(new ClientArea(origin.getAtIndex(ValueLayout.JAVA_INT, 0),
                    origin.getAtIndex(ValueLayout.JAVA_INT, 1), width, height));
        } catch (Throwable t) {
            throw new IllegalStateException("GetClientRect/ClientToScreen invocation failed", t);
        }
    }

    /** The area in pixels {@code window} covers when neither minimised nor maximised, or 0 when Windows cannot say. */
    static long restoredArea(long window) {
        try (Arena scratch = Arena.ofConfined()) {
            MemorySegment placement = scratch.allocate(ValueLayout.JAVA_INT, PLACEMENT_FIELDS);
            // The structure starts with its own size in bytes.
            placement.setAtIndex(ValueLayout.JAVA_INT, 0, Math.toIntExact(placement.byteSize()));
            if ((int) GET_WINDOW_PLACEMENT.invokeExact(window, placement) == 0) {
                return 0L;
            }
            MemorySegment rect = placement.asSlice(ValueLayout.JAVA_INT.scale(0L, PLACEMENT_RESTORED_RECT));
            long width = rect.getAtIndex(ValueLayout.JAVA_INT, RECT_RIGHT) - rect.getAtIndex(ValueLayout.JAVA_INT, 0);
            long height = rect.getAtIndex(ValueLayout.JAVA_INT, RECT_BOTTOM) - rect.getAtIndex(ValueLayout.JAVA_INT, 1);
            return width * height;
        } catch (Throwable t) {
            throw new IllegalStateException("GetWindowPlacement invocation failed", t);
        }
    }

    static long foregroundWindow() {
        try {
            return (long) GET_FOREGROUND_WINDOW.invokeExact();
        } catch (Throwable t) {
            throw new IllegalStateException("GetForegroundWindow invocation failed", t);
        }
    }

    /** Sets one of {@code window}'s values; returns the one it replaces. */
    static long setWindowLongPtr(long window, int index, long value) {
        try {
            return (long) SET_WINDOW_LONG_PTR.invokeExact(window, index, value);
        } catch (Throwable t) {
            throw new IllegalStateException("SetWindowLongPtrW invocation failed", t);
        }
    }

    /** Whether Windows takes {@code window}'s thread to have stopped handling messages, for about 5 seconds. */
    static boolean isHungAppWindow(long window) {
        try {
            return (int) IS_HUNG_APP_WINDOW.invokeExact(window) != 0;
        } catch (Throwable t) {
            throw new IllegalStateException("IsHungAppWindow invocation failed", t);
        }
    }

    /** Gives two threads that share one input queue a queue each again. Returns whether they shared one. */
    static boolean detachThreadInput(int thread, int otherThread) {
        try {
            return (int) ATTACH_THREAD_INPUT.invokeExact(thread, otherThread, 0) != 0;
        } catch (Throwable t) {
            throw new IllegalStateException("AttachThreadInput invocation failed", t);
        }
    }

    static long windowLongPtr(long window, int index) {
        try {
            return (long) GET_WINDOW_LONG_PTR.invokeExact(window, index);
        } catch (Throwable t) {
            throw new IllegalStateException("GetWindowLongPtrW invocation failed", t);
        }
    }
}
