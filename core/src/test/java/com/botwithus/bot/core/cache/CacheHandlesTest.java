package com.botwithus.bot.core.cache;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which clients share a cache handle, driven with a spy in place of {@code NXTCache.dll}. */
class CacheHandlesTest {

    private static final long FIRST_CLIENT = 1;
    private static final long SECOND_CLIENT = 2;
    private static final Duration ARRIVAL_LIMIT = Duration.ofSeconds(10);
    /** How long an open waits for a second one to start beside it. */
    private static final Duration SECOND_OPEN_WINDOW = Duration.ofMillis(300);

    /** A distinct handle per open, compared by identity. */
    private static final class Handle {
    }

    /** Records every directory it opens. */
    private static final class SpyOpener implements CacheOpening.LocalOpener<Handle> {
        private final List<Path> opened = new CopyOnWriteArrayList<>();

        @Override
        public Handle openLocal(Path directory) {
            opened.add(directory);
            return new Handle();
        }
    }

    @TempDir
    Path dir;

    private final SpyOpener spy = new SpyOpener();

    private static CacheSource local(Path directory) {
        return new CacheSource.LocalDirectory(directory, false);
    }

    private CacheHandles<Handle> handlesFor(Path first, Path second) {
        return new CacheHandles<>(Map.of(FIRST_CLIENT, local(first), SECOND_CLIENT, local(second))::get, spy);
    }

    private Path subdirectory(String name) throws IOException {
        return Files.createDirectories(dir.resolve(name));
    }

    private void assertShared(Path first, Path second) throws IOException {
        CacheHandles<Handle> handles = handlesFor(first, second);

        assertSame(handles.forClient(FIRST_CLIENT), handles.forClient(SECOND_CLIENT));
        assertEquals(List.of(first), spy.opened);
    }

    @Test
    void clientsOnDifferentDirectoriesGetDifferentHandles() throws IOException {
        Path live = subdirectory("RuneScape");
        Path other = subdirectory("other").resolve("RuneScape");
        CacheHandles<Handle> handles = handlesFor(live, other);

        Handle first = handles.forClient(FIRST_CLIENT);

        assertNotSame(first, handles.forClient(SECOND_CLIENT));
        assertSame(first, handles.forClient(FIRST_CLIENT), "the first client's handle stays open");
        assertEquals(List.of(live, other), spy.opened);
    }

    @Test
    void drain_returnsEveryOpenHandleAndForgetsThem() throws IOException {
        CacheHandles<Handle> handles = handlesFor(subdirectory("live"), subdirectory("beta"));
        Handle live = handles.forClient(FIRST_CLIENT);
        Handle beta = handles.forClient(SECOND_CLIENT);

        assertEquals(Set.of(live, beta), Set.copyOf(handles.drain()));
        assertEquals(List.of(), handles.drain());
        assertNotSame(live, handles.forClient(FIRST_CLIENT));
    }

    @Test
    void clientsOnOneDirectoryShareAHandle() throws IOException {
        Path live = subdirectory("RuneScape");

        assertShared(live, live);
    }

    @Test
    void aDirectoryNamedThroughItsParentIsTheSameDirectory() throws IOException {
        Path live = subdirectory("RuneScape");

        assertShared(live.resolve("..").resolve("RuneScape"), live);
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void aDirectoryInAnotherCaseIsTheSameDirectory() throws IOException {
        Path live = subdirectory("RuneScape");

        assertShared(dir.resolve("RuneScape".toUpperCase(Locale.ROOT)), live);
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void aJunctionToADirectoryIsTheSameDirectory() throws Exception {
        Path live = subdirectory("RuneScape");
        Path junction = dir.resolve("junction");
        Process mklink = new ProcessBuilder("cmd.exe", "/c", "mklink", "/J", junction.toString(), live.toString())
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        assertEquals(0, mklink.waitFor(), "the junction could not be made");
        try {
            assertShared(junction, live);
        } finally {
            Files.delete(junction);
        }
    }

    @Test
    void aDirectoryWithNoRealPathIsMatchedByItsNormalizedPath() throws IOException {
        Path missing = dir.resolve("missing");

        assertShared(missing.resolve("..").resolve("missing"), missing);
    }

    @Test
    void aFailedOpenIsTriedAgain() throws IOException {
        List<Path> attempts = new CopyOnWriteArrayList<>();
        CacheHandles<Handle> handles = new CacheHandles<>(pid -> local(dir), directory -> {
            attempts.add(directory);
            if (attempts.size() == 1) {
                throw new IOException("not yet");
            }
            return new Handle();
        });

        assertThrows(IOException.class, () -> handles.forClient(FIRST_CLIENT));
        Handle opened = handles.forClient(SECOND_CLIENT);

        assertSame(opened, handles.forClient(FIRST_CLIENT));
        assertEquals(List.of(dir, dir), attempts, "one failed open, one good one, then sharing");
    }

    @Test
    void aClientWithNoCacheDoesNotDecideForTheNext() throws IOException {
        CacheHandles<Handle> handles = new CacheHandles<>(Map.of(
                FIRST_CLIENT, new CacheSource.Unavailable("nothing here", false),
                SECOND_CLIENT, local(dir))::get, spy);

        assertThrows(NoLocalCacheException.class, () -> handles.forClient(FIRST_CLIENT));
        handles.forClient(SECOND_CLIENT);

        assertEquals(List.of(dir), spy.opened);
    }

    /** The first open is held until both clients have resolved, then gives a second open time to start. */
    @Test
    void clientsConnectingAtOnceOpenTheDirectoryOnce() throws Exception {
        CountDownLatch bothResolved = new CountDownLatch(2);
        CountDownLatch bothOpening = new CountDownLatch(2);
        CacheHandles<Handle> handles = new CacheHandles<>(pid -> {
            bothResolved.countDown();
            return local(dir);
        }, directory -> {
            bothOpening.countDown();
            assertTrue(await(bothResolved, ARRIVAL_LIMIT), "the second client never arrived");
            await(bothOpening, SECOND_OPEN_WINDOW);
            return spy.openLocal(directory);
        });

        CompletableFuture<Handle> first = connect(handles, FIRST_CLIENT);
        CompletableFuture<Handle> second = connect(handles, SECOND_CLIENT);

        assertSame(first.get(ARRIVAL_LIMIT.toSeconds(), TimeUnit.SECONDS),
                second.get(ARRIVAL_LIMIT.toSeconds(), TimeUnit.SECONDS));
        assertEquals(List.of(dir), spy.opened);
    }

    private static CompletableFuture<Handle> connect(CacheHandles<Handle> handles, long client) {
        CompletableFuture<Handle> result = new CompletableFuture<>();
        Thread.ofPlatform().daemon().start(() -> {
            try {
                result.complete(handles.forClient(client));
            } catch (Throwable t) {
                result.completeExceptionally(t);
            }
        });
        return result;
    }

    private static boolean await(CountDownLatch latch, Duration limit) throws IOException {
        try {
            return latch.await(limit.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
    }
}
