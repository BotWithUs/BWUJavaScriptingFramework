package com.botwithus.bot.core.window;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The user32 bindings, and what the search makes of a window, against real windows of this process, never shown. */
@EnabledOnOs(OS.WINDOWS)
class User32Test {

    /** {@code WS_POPUP}, without {@code WS_VISIBLE}: a top-level window that is never shown. */
    private static final int WS_POPUP = 0x80000000;
    private static final int WS_MINIMIZE = 0x20000000;
    /** A title bar and a sizing border, which Windows keeps room for however small the window is made. */
    private static final int WS_OVERLAPPEDWINDOW = 0x00CF0000;
    /** {@code SWP_NOSIZE | SWP_NOMOVE | SWP_NOACTIVATE}: changes only the window's place in the stack. */
    private static final int SWP_ORDER_ONLY = 0x0013;
    /** Above every ordinary window. Windows ignores a plain raise by a process the user is not working in. */
    private static final long HWND_TOPMOST = -1L;
    private static final long HWND_BOTTOM = 1L;
    private static final int WIDTH = 640;
    private static final int HEIGHT = 480;
    private static final int LOOKS = 300;
    private static final long TIMEOUT_SECONDS = 20;
    private static final MethodHandle SET_WINDOW_POS = user32("SetWindowPos",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT));

    /**
     * Each look races one raise of the window from the bottom of the stack, a
     * little later into the look each time, so that some fall in the middle of it.
     */
    @Test
    void topLevelWindows_windowRaisedMeanwhile_isAlwaysListed() throws Exception {
        int missed = 0;
        long lookNanos = 0;
        // One thread throughout: a window belongs to the thread that creates it.
        try (ExecutorService owner = Executors.newSingleThreadExecutor()) {
            long window = finish(owner.submit(() -> createHiddenWindow(WS_POPUP, WIDTH, HEIGHT)));
            try {
                for (int look = 0; look < LOOKS; look++) {
                    finish(owner.submit(() -> restack(window, HWND_BOTTOM)));
                    long start = System.nanoTime();
                    long raiseAt = start + lookNanos * look / LOOKS;
                    Future<Boolean> raise = owner.submit(() -> raiseAt(window, raiseAt));
                    if (!User32.topLevelWindows().contains(window)) {
                        missed++;
                    }
                    lookNanos = System.nanoTime() - start;
                    assertTrue(finish(raise), "window not raised");
                }
            } finally {
                finish(owner.submit(() -> destroyWindow(window)));
            }
        }
        assertEquals(0, missed, "times of " + LOOKS + " the window was not listed");
    }

    @Test
    void restoredArea_minimisedWindow_isItsSizeWhenRestored() {
        long window = createHiddenWindow(WS_POPUP | WS_MINIMIZE, WIDTH, HEIGHT);
        try {
            assertTrue(User32.isIconic(window));
            assertEquals((long) WIDTH * HEIGHT, User32.restoredArea(window));
        } finally {
            assertTrue(destroyWindow(window));
        }
        assertEquals(0L, User32.restoredArea(window));
    }

    @Test
    void describe_minimisedWindow_countsAtItsRestoredSize() {
        long window = createHiddenWindow(WS_POPUP | WS_MINIMIZE, WIDTH, HEIGHT);
        try {
            assertEquals(new CandidateWindow(window, true, (long) WIDTH * HEIGHT), GameWindows.describe(window));
        } finally {
            assertTrue(destroyWindow(window));
        }
    }

    /** As a window is while it is being minimised or restored. */
    @Test
    void describe_notMinimisedWindowWithNothingToDrawInto_countsAtItsRestoredSize() {
        long window = createHiddenWindow(WS_OVERLAPPEDWINDOW, WIDTH, 0);
        try {
            long restored = User32.restoredArea(window);
            assertEquals(0, User32.clientAreaOnScreen(window).orElseThrow().height());
            assertTrue(restored > 0);
            assertEquals(new CandidateWindow(window, false, restored), GameWindows.describe(window));
        } finally {
            assertTrue(destroyWindow(window));
        }
    }

    @Test
    void describe_windowOfNoSizeAtAll_hasNoArea() {
        long window = createHiddenWindow(WS_POPUP, 0, 0);
        try {
            assertEquals(new CandidateWindow(window, false, 0L), GameWindows.describe(window));
        } finally {
            assertTrue(destroyWindow(window));
        }
    }

    private static <T> T finish(Future<T> task) throws Exception {
        return task.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    /** Puts {@code window} directly below {@code after}, or at one end of the stack. */
    private static boolean restack(long window, long after) {
        try {
            return (int) SET_WINDOW_POS.invokeExact(window, after, 0, 0, 0, 0, SWP_ORDER_ONLY) != 0;
        } catch (Throwable t) {
            throw new IllegalStateException("SetWindowPos invocation failed", t);
        }
    }

    private static boolean raiseAt(long window, long nanoTime) {
        while (System.nanoTime() - nanoTime < 0) {
            Thread.onSpinWait();
        }
        return restack(window, HWND_TOPMOST);
    }

    /** A never shown window of this thread, by {@code CreateWindowExW}. */
    private static long createHiddenWindow(int style, int width, int height) {
        MethodHandle create = user32("CreateWindowExW", FunctionDescriptor.of(ValueLayout.JAVA_LONG,
                ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG));
        try (Arena scratch = Arena.ofConfined()) {
            long window = (long) create.invokeExact(0, scratch.allocateFrom("STATIC", StandardCharsets.UTF_16LE),
                    scratch.allocateFrom("", StandardCharsets.UTF_16LE), style,
                    0, 0, width, height, 0L, 0L, 0L, 0L);
            assertTrue(window != 0L, "no window created");
            return window;
        } catch (Throwable t) {
            throw new IllegalStateException("CreateWindowExW failed", t);
        }
    }

    private static boolean destroyWindow(long window) {
        MethodHandle destroy = user32("DestroyWindow",
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG));
        try {
            return (int) destroy.invokeExact(window) != 0;
        } catch (Throwable t) {
            throw new IllegalStateException("DestroyWindow failed", t);
        }
    }

    private static MethodHandle user32(String name, FunctionDescriptor descriptor) {
        SymbolLookup library = SymbolLookup.libraryLookup("user32", Arena.global());
        return Linker.nativeLinker().downcallHandle(library.find(name).orElseThrow(), descriptor);
    }
}
