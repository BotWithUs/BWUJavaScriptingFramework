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
import java.time.Duration;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The user32 bindings against the real desktop: the test JVM shows no window,
 * only creates hidden ones, and Explorer, where it runs, shows its taskbar.
 */
@EnabledOnOs(OS.WINDOWS)
class GameWindowsTest {

    private static final String EXPLORER = "explorer.exe";
    /** {@code WS_POPUP}, without {@code WS_VISIBLE}: a top-level window that is never shown. */
    private static final int WS_POPUP = 0x80000000;
    private static final long TIMEOUT_SECONDS = 10;

    @Test
    void aProcessShowingNoWindow_hasNoGameWindow() {
        long self = ProcessHandle.current().pid();

        assertAll(
                () -> assertEquals(OptionalLong.empty(), GameWindows.mainWindowOf(self)),
                () -> assertFalse(GameWindows.isWindowOf(0L, self)),
                () -> assertFalse(GameWindows.isForeground(0L)),
                () -> assertFalse(GameWindows.isHung(0L)),
                () -> assertFalse(GameWindows.setOwner(0L, 0L)));
    }

    @Test
    void explorersWindow_isFound_belongsToIt_andHasAnArea() {
        Optional<ProcessHandle> explorer = ProcessHandle.allProcesses()
                .filter(p -> p.info().command().map(c -> c.toLowerCase(Locale.ROOT).endsWith(EXPLORER)).orElse(false))
                .filter(p -> GameWindows.mainWindowOf(p.pid()).isPresent())
                .findFirst();
        assumeTrue(explorer.isPresent(), "no Explorer showing a window on this desktop");
        long pid = explorer.get().pid();
        long window = GameWindows.mainWindowOf(pid).orElseThrow();
        Optional<ClientArea> area = GameWindows.shownClientArea(window);

        assertAll(
                () -> assertTrue(GameWindows.isWindowOf(window, pid)),
                () -> assertFalse(GameWindows.isWindowOf(window, ProcessHandle.current().pid())),
                () -> assertTrue(area.isPresent()),
                () -> assertTrue(area.orElseThrow().width() > 0 && area.orElseThrow().height() > 0));
    }

    @Test
    void windowsOwnedAcrossThreads_areDirectlyAboveTheirOwner_andKeepTheirOwnInputQueue() throws Throwable {
        CompletableFuture<Long> created = new CompletableFuture<>();
        CountDownLatch isDone = new CountDownLatch(1);
        // Each new window starts on top of those before it.
        long behind = createHiddenWindow();
        Thread ownerThread = Thread.ofPlatform().start(() -> holdHiddenWindow(created, isDone));
        long owner = created.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        long cover = createHiddenWindow();
        long onTop = createHiddenWindow();
        try {
            assertTrue(isAbove(owner, behind) && isAbove(cover, owner) && isAbove(onTop, cover), "not stacked as made");

            for (long window : new long[]{behind, onTop}) {
                assertTrue(GameWindows.setOwner(window, owner));
                assertFalse(User32.detachThreadInput(User32.threadIdOf(window), User32.threadIdOf(owner)),
                        "still shared an input queue");
            }

            assertAll(
                    () -> assertTrue(isAbove(behind, owner), "the one from behind is above its owner"),
                    () -> assertTrue(isAbove(onTop, owner), "the one from on top is above its owner"),
                    () -> assertTrue(isAbove(cover, behind), "the one from behind is below what covers its owner"),
                    () -> assertTrue(isAbove(cover, onTop), "the one from on top is below what covers its owner"));
        } finally {
            GameWindows.setOwner(behind, 0L);
            GameWindows.setOwner(onTop, 0L);
            isDone.countDown();
            assertTrue(ownerThread.join(Duration.ofSeconds(TIMEOUT_SECONDS)));
            for (long window : new long[]{behind, cover, onTop}) {
                destroyWindow(window);
            }
        }
        for (long window : new long[]{behind, owner, cover, onTop}) {
            assertFalse(User32.isWindow(window));
        }
    }

    /** Creates a window on this thread, and destroys it here once {@code isDone}. */
    private static void holdHiddenWindow(CompletableFuture<Long> created, CountDownLatch isDone) {
        try {
            long window = createHiddenWindow();
            created.complete(window);
            isDone.await();
            destroyWindow(window);
        } catch (Throwable t) {
            created.completeExceptionally(t);
        }
    }

    private static boolean isAbove(long window, long other) {
        long above = User32.windowAbove(other);
        while (above != 0L && above != window) {
            above = User32.windowAbove(above);
        }
        return above == window;
    }

    /** A never shown window of this thread, by {@code CreateWindowExW}. */
    private static long createHiddenWindow() throws Throwable {
        MethodHandle create = user32("CreateWindowExW", FunctionDescriptor.of(ValueLayout.JAVA_LONG,
                ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG));
        try (Arena scratch = Arena.ofConfined()) {
            long window = (long) create.invokeExact(0, scratch.allocateFrom("STATIC", StandardCharsets.UTF_16LE),
                    scratch.allocateFrom("", StandardCharsets.UTF_16LE), WS_POPUP, 0, 0, 1, 1, 0L, 0L, 0L, 0L);
            assertTrue(window != 0L, "no window created");
            return window;
        }
    }

    private static void destroyWindow(long window) throws Throwable {
        MethodHandle destroy = user32("DestroyWindow",
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG));
        assertTrue((int) destroy.invokeExact(window) != 0, "window not destroyed");
    }

    private static MethodHandle user32(String name, FunctionDescriptor descriptor) {
        SymbolLookup library = SymbolLookup.libraryLookup("user32", Arena.global());
        return Linker.nativeLinker().downcallHandle(library.find(name).orElseThrow(), descriptor);
    }
}
