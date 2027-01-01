package com.botwithus.bot.core.runtime;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.module.Configuration;
import java.lang.module.ModuleFinder;
import java.lang.ref.WeakReference;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PreviousLoaderTrackerTest {

    private static final String MARKER = "marker.txt";

    /** A pinned layer keeps its JAR open for good, so what is in use is left behind. */
    @TempDir(cleanup = CleanupMode.NEVER)
    Path tempDir;

    /**
     * Every loader a test opened. A loader still in use deliberately survives
     * {@code closeUnused}, and on Windows a loader that has opened its JAR keeps a
     * handle on it — which would then defeat {@code @TempDir}'s cleanup.
     * Closing them here is the test harness doing what production deliberately
     * does not.
     */
    private final List<URLClassLoader> opened = new ArrayList<>();

    @AfterEach
    void closeLoaders() throws IOException {
        for (URLClassLoader loader : opened) {
            loader.close();
        }
        GcWaits.deleteUnused(tempDir);
    }

    /** A one-entry JAR, so a loader over it has something real to resolve. */
    private Path writeJar(String name) throws IOException {
        Path jar = tempDir.resolve(name);
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new JarEntry(MARKER));
            out.write("x".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        return jar;
    }

    private URLClassLoader loaderOver(String jarName) throws IOException {
        URLClassLoader loader = new URLClassLoader(new URL[]{writeJar(jarName).toUri().toURL()});
        opened.add(loader);
        return loader;
    }

    /**
     * A closed {@link URLClassLoader} can no longer resolve resources it
     * defines, so a null lookup for a name we know is in the JAR means closed.
     */
    private static boolean canStillRead(URLClassLoader loader) {
        return loader.findResource(MARKER) != null;
    }

    /** What a layer with no modules is defined from; only its reachability matters here. */
    private static Configuration resolved() {
        return ModuleLayer.boot().configuration().resolve(ModuleFinder.of(), ModuleFinder.of(), List.of());
    }

    @Test
    @DisplayName("a loader stays open while its layer is in use, and is closed after")
    void closesALoaderOnceItsLayerIsGone() throws IOException {
        PreviousLoaderTracker tracker = new PreviousLoaderTracker();
        URLClassLoader loader = loaderOver("used.jar");
        List<Configuration> inUse = new ArrayList<>(List.of(resolved()));
        WeakReference<Configuration> gone = new WeakReference<>(resolved());
        tracker.add(loader, inUse.getFirst());

        assertTrue(GcWaits.isCollected(gone));
        tracker.closeUnused();
        assertTrue(canStillRead(loader), "its layer is still in use");

        inUse.clear();
        assertTrue(GcWaits.until(() -> {
            tracker.closeUnused();
            return !canStillRead(loader);
        }), "nothing uses it any more");
    }

    @Test
    @DisplayName("pinning a script's loader keeps that loader's parent open")
    void pinKeepsTheParentOpen() throws Exception {
        PreviousLoaderTracker tracker = new PreviousLoaderTracker();
        Path modules = Files.createDirectories(tempDir.resolve("modules"));
        LibraryJars.library(modules, tempDir.resolve("work"), 1);
        URLClassLoader pinned = loaderOver("pinned.jar");
        URLClassLoader ordinary = loaderOver("ordinary.jar");
        tracker.pin(scriptLoaderOver(modules, pinned, tracker));
        scriptLoaderOver(modules, ordinary, tracker);

        assertTrue(GcWaits.until(() -> {
            tracker.closeUnused();
            return !canStillRead(ordinary);
        }), "nothing uses the ordinary one any more");

        assertTrue(canStillRead(pinned), "a script thread that cannot be killed may still use it");
    }

    /** The loader of a layer like a script's, with a class loaded, whose parent {@code tracker} holds. */
    private static ClassLoader scriptLoaderOver(Path modules, URLClassLoader parent, PreviousLoaderTracker tracker)
            throws ClassNotFoundException {
        Configuration resolved = ModuleLayer.boot().configuration()
                .resolve(ModuleFinder.of(modules), ModuleFinder.of(), List.of("pantry"));
        tracker.add(parent, resolved);
        return ModuleLayer.boot().defineModulesWithOneLoader(resolved, parent)
                .findLoader("pantry").loadClass("pantry.Pantry").getClassLoader();
    }

    @Test
    @DisplayName("pinning null is a no-op")
    void pinToleratesNull() {
        PreviousLoaderTracker tracker = new PreviousLoaderTracker();
        assertDoesNotThrow(() -> tracker.pin(null));
    }
}
