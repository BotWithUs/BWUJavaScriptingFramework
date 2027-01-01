package com.botwithus.bot.core.runtime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.module.Configuration;
import java.lang.ref.WeakReference;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Holds the {@link URLClassLoader} each module layer was given as its parent, and
 * closes it once no script of that layer is left.
 *
 * <p>A script still uses this loader after it has loaded: its own loader passes on a
 * lookup by {@link ClassLoader#getResource} of a file in a package the script's module
 * does not open, and only the parent finds it. So a later load must not close the
 * loaders of scripts that are still listed or running. As with the copies in
 * {@link ScriptJarStaging}, a layer is in use while the {@link Configuration} it was
 * defined from is reachable.</p>
 *
 * <p>Closing them does <em>not</em> release the script JARs, and never did.
 * These loaders are only the <em>parent</em> of the loader a child
 * {@code ModuleLayer} defines; the JAR handle belongs to that inner loader's
 * module reader, which is unreachable and uncloseable. Keeping the scripts
 * directory rebuildable is {@link ScriptJarStaging}'s job — this class cannot
 * do it and should not be asked to.</p>
 *
 * <p>Each script loader owns its own tracker — there is no cross-loader
 * shared state. Loads can overlap, and {@link #pin} is called from the runtime's
 * watchdog thread, so every method is safe to call from any thread.</p>
 */
final class PreviousLoaderTracker {

    private static final Logger log = LoggerFactory.getLogger(PreviousLoaderTracker.class);

    /** A loader and what the layer over it was defined from. */
    private record Parent(URLClassLoader loader, WeakReference<Configuration> resolved) {
    }

    /** Guarded by this. */
    private final List<Parent> parents = new ArrayList<>();
    /**
     * Loaders belonging to abandoned script threads. Identity-based (ClassLoader
     * doesn't override equals), and never emptied — see {@link #pin}.
     */
    private final Set<ClassLoader> pinned =
            Collections.newSetFromMap(new ConcurrentHashMap<>());

    /** Adds the parent of a layer defined from {@code resolved}, to be closed when that is unreachable. */
    synchronized void add(URLClassLoader loader, Configuration resolved) {
        parents.add(new Parent(loader, new WeakReference<>(resolved)));
    }

    /**
     * Keeps a script's loader for the life of the process, because a script thread
     * it defined is still running and cannot be killed.
     *
     * <p>The script's classes lead to its configuration, so this also keeps the
     * loader's parent open and its staged copies on disk. That is affordable
     * precisely because they are copies: the scripter's own JAR is never the
     * file left open.</p>
     */
    void pin(ClassLoader loader) {
        if (loader != null) {
            pinned.add(loader);
        }
    }

    /** Closes and forgets every tracked loader whose layer is gone. */
    synchronized void closeUnused() {
        parents.removeIf(parent -> {
            boolean isUnused = parent.resolved().refersTo(null);
            if (isUnused) {
                close(parent.loader());
            }
            return isUnused;
        });
    }

    private static void close(URLClassLoader loader) {
        try {
            loader.close();
        } catch (IOException e) {
            log.error("Failed to close previous classloader: {}", e.getMessage());
        }
    }
}
