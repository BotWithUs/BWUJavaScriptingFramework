package com.botwithus.bot.core.runtime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.module.Configuration;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Copies script JARs into a private staging directory so the host never opens
 * a handle on the directory a scripter rebuilds into.
 *
 * <p>This exists because a loaded script JAR cannot be released. Defining a
 * child {@code ModuleLayer} over a JAR makes the layer's internal
 * {@code jdk.internal.loader.Loader} open a {@code ModuleReader} — a
 * {@code JarFile} — on the first class it loads, and that reader has no public
 * close. Closing the {@link java.net.URLClassLoader} handed to
 * {@code defineModulesWithOneLoader} does not help: it is only the layer's
 * <em>parent</em>, and never opened the JAR. The handle is released solely by
 * GC, once the layer, its loader, its classes and every instance of them are
 * unreachable — so any lingering reference (a quarantined runner, a pinned
 * loader) keeps the file open for the life of the process.</p>
 *
 * <p>On Windows an open JAR handle denies delete, which is exactly what
 * Gradle's {@code Copy} does when it installs a rebuilt JAR. Loading a copy
 * instead moves that undeletable handle onto a throwaway file, leaving the
 * scripts directory writable at all times: rebuild, watcher fires, reload
 * stages a fresh copy.</p>
 *
 * <p>Staging lives under {@code ~/.botwithus/}, alongside the scripts
 * directory the loader already treats as trusted, rather than in the shared
 * system temp directory — loaded JARs run as fully-trusted code, so the set of
 * places one can be read from must not widen.</p>
 *
 * <p><b>When copies are deleted.</b> A library JAR is opened when a script first
 * uses it, which can be long after the load, so an unopened copy is not an unused
 * one. Copies are kept while anything can still load a class from them: during the
 * load they were made for, and then for as long as a {@link Configuration} resolved
 * over them is reachable. Every layer keeps its configuration and every class reaches
 * its layer, so a listed script, a running one, a quarantined thread and a layer
 * defined later from the same configuration all keep their files without being
 * registered anywhere. What nothing needs is deleted by a later {@link #stage}, once
 * a garbage collection has noticed.</p>
 *
 * <p>Loading an unchanged folder again uses the newest copies again rather than adding
 * more. When the folder keeps changing, a collection is asked for now and then: a
 * heap with room to spare can otherwise go for hours without unloading old scripts,
 * and every rebuild would add a full set of copies.</p>
 *
 * <p>One instance per label and root in a process: an instance deletes this process's
 * directories of its label that it does not know.</p>
 */
final class ScriptJarStaging {

    private static final Logger log = LoggerFactory.getLogger(ScriptJarStaging.class);
    private static final String USER_CONFIG_DIR_NAME = ".botwithus";
    private static final String STAGING_DIR_NAME = "staged-scripts";

    /**
     * How many sets of copies may pile up before a collection is asked for, and how many
     * new ones must be made before the next. It pauses the host briefly, so not every time.
     */
    private static final int COPIES_PER_COLLECTION = 10;

    private final String label;
    private final Path root;
    private final long pid;
    /** The copies that may still be needed, oldest first. Guarded by this. */
    private final List<Generation> generations = new ArrayList<>();
    private int lastNumber;
    private int madeSinceCollection;

    /**
     * @param label distinguishes one loader's staging directories from
     *              another's within the shared root
     */
    ScriptJarStaging(String label) {
        this(label, Path.of(System.getProperty("user.home"), USER_CONFIG_DIR_NAME, STAGING_DIR_NAME));
    }

    /**
     * Staging under an explicit root. Package-private for
     * {@code ScriptJarStagingTest}, which must not sweep — or leave a leaked
     * JAR handle in — the real {@code ~/.botwithus/staged-scripts} shared with
     * a running host.
     */
    ScriptJarStaging(String label, Path root) {
        this.label = label;
        this.root = root;
        this.pid = ProcessHandle.current().pid();
    }

    /**
     * One staging pass: the directory to load from, how to map a loaded JAR
     * back to the file the user actually built, and the JARs that could not be
     * copied. Close it when the load is over; until then its copies are kept.
     *
     * @param dir              directory the module layer should be resolved against
     * @param sourceByFileName staged file name to the source JAR it was copied from
     * @param failures         source JAR to the error that stopped it being staged
     * @param lease            keeps the copies
     */
    record Staged(Path dir, Map<String, Path> sourceByFileName, Map<Path, IOException> failures,
                  Lease lease) implements AutoCloseable {

        /** Fallback for when no staging directory could be created: load in place. */
        static Staged inPlace(Path dir) {
            return new Staged(dir, Map.of(), Map.of(), Lease.NOTHING_TO_KEEP);
        }

        /**
         * The path to report for {@code staged} — the file the scripter built,
         * so errors name a path they recognise. Returns the argument unchanged
         * when loading in place.
         */
        Path sourceOf(Path staged) {
            return sourceByFileName.getOrDefault(staged.getFileName().toString(), staged);
        }

        /**
         * Where {@code source} was copied to — the inverse of
         * {@link #sourceOf}. The source itself when loading in place.
         */
        Path copyOf(Path source) {
            return dir.resolve(source.getFileName().toString());
        }

        /**
         * Keeps the copies for as long as {@code resolved} is reachable, and returns
         * it. Every configuration a layer is defined from must pass through here.
         */
        Configuration keptFor(Configuration resolved) {
            lease.keepFor(resolved);
            return resolved;
        }

        /** Ends the load. The copies then stay only for what {@link #keptFor} was given. */
        @Override
        public void close() {
            lease.end();
        }
    }

    /** One load's hold on the copies it loads from. */
    interface Lease {

        /** For loading in place, where there are no copies. */
        Lease NOTHING_TO_KEEP = new Lease() {
            @Override
            public void keepFor(Configuration resolved) { }

            @Override
            public void end() { }
        };

        void keepFor(Configuration resolved);

        void end();
    }

    /** One set of copies and what needs it. Guarded by the staging area. */
    private static final class Generation {

        private final Path dir;
        private final Set<String> fileNames;
        private final Set<Lease> loads = new HashSet<>();
        private final List<WeakReference<Configuration>> resolved = new ArrayList<>();

        Generation(Path dir, Set<String> fileNames) {
            this.dir = dir;
            this.fileNames = fileNames;
        }

        boolean isNeeded() {
            resolved.removeIf(reference -> reference.refersTo(null));
            return !loads.isEmpty() || !resolved.isEmpty();
        }

        /** Whether the copies are those of {@code jars}, byte for byte, with none missing or left over. */
        boolean isCopyOf(List<Path> jars) {
            Set<String> names = jars.stream().map(jar -> jar.getFileName().toString()).collect(Collectors.toSet());
            return names.equals(fileNames) && jars.stream().allMatch(this::hasCopyOf);
        }

        private boolean hasCopyOf(Path jar) {
            try {
                return Files.mismatch(jar, dir.resolve(jar.getFileName().toString())) < 0;
            } catch (IOException e) {
                return false;
            }
        }
    }

    /** A load's hold on one generation. */
    private final class GenerationLease implements Lease {

        private final Generation generation;

        GenerationLease(Generation generation) {
            this.generation = generation;
        }

        @Override
        public void keepFor(Configuration resolved) {
            synchronized (ScriptJarStaging.this) {
                generation.resolved.add(new WeakReference<>(resolved));
            }
        }

        @Override
        public void end() {
            synchronized (ScriptJarStaging.this) {
                generation.loads.remove(this);
            }
        }
    }

    /**
     * Copies every JAR in {@code jars} into a fresh generation directory, or
     * uses the newest one again when it already holds exactly these files.
     * Never throws: a JAR that cannot be copied is reported in
     * {@link Staged#failures()}, and a staging root that cannot be created
     * degrades to loading in place from {@code sourceDir}.
     */
    synchronized Staged stage(List<Path> jars, Path sourceDir) {
        // Before the sweep, which would otherwise delete the copies about to be used again.
        Optional<Staged> unchanged = newestIfCopyOf(jars);
        try {
            Files.createDirectories(root);
            sweep();
            if (unchanged.isPresent()) {
                return unchanged.get();
            }
            madeSinceCollection++;
            return copy(jars, nextGenerationDir());
        } catch (IOException e) {
            log.error("Could not create a staging directory under {}: {}", root, e.getMessage());
        }
        log.warn("Staging unavailable; loading JARs in place from {}. "
                + "Rebuilding a loaded script will fail until the host restarts.", sourceDir);
        return Staged.inPlace(sourceDir);
    }

    private Optional<Staged> newestIfCopyOf(List<Path> jars) {
        if (generations.isEmpty() || !generations.getLast().isCopyOf(jars)) {
            return Optional.empty();
        }
        Map<String, Path> sources = jars.stream()
                .collect(Collectors.toMap(jar -> jar.getFileName().toString(), jar -> jar));
        return Optional.of(staged(generations.getLast(), sources, Map.of()));
    }

    private Staged copy(List<Path> jars, Path dir) {
        Map<String, Path> sources = new LinkedHashMap<>();
        Map<Path, IOException> failures = new LinkedHashMap<>();
        for (Path jar : jars) {
            String name = jar.getFileName().toString();
            try {
                Files.copy(jar, dir.resolve(name), StandardCopyOption.REPLACE_EXISTING);
                sources.put(name, jar);
            } catch (IOException e) {
                log.error("Failed to stage {}: {}", name, e.getMessage());
                failures.put(jar, e);
            }
        }
        Generation generation = new Generation(dir, Set.copyOf(sources.keySet()));
        generations.add(generation);
        return staged(generation, sources, failures);
    }

    /** What one load gets of {@code generation}, which it holds until closed. */
    private Staged staged(Generation generation, Map<String, Path> sources, Map<Path, IOException> failures) {
        Lease lease = new GenerationLease(generation);
        generation.loads.add(lease);
        return new Staged(generation.dir, Map.copyOf(sources), Map.copyOf(failures), lease);
    }

    private Path nextGenerationDir() throws IOException {
        lastNumber++;
        return Files.createDirectories(root.resolve(label + "-" + pid + "-" + lastNumber));
    }

    /**
     * Deletes staging directories left by processes that are no longer
     * running, and those of this process and label that nothing needs.
     *
     * <p>Another label's directories belong to another instance, which alone
     * knows whether they are needed. A directory of our own pid and label that
     * this instance does not know is a leftover of an earlier process that had
     * the same pid, or one that could not be deleted before: Windows denies it
     * until the collector has closed the last JAR. Both are tried again on
     * every pass.</p>
     */
    private void sweep() {
        forgetUnneeded();
        if (generations.size() >= COPIES_PER_COLLECTION && madeSinceCollection >= COPIES_PER_COLLECTION) {
            madeSinceCollection = 0;
            System.gc();
            forgetUnneeded();
        }
        Set<Path> needed = generations.stream().map(generation -> generation.dir).collect(Collectors.toSet());
        try (Stream<Path> children = Files.list(root)) {
            children.filter(Files::isDirectory)
                    .filter(dir -> isSweepable(dir, needed))
                    .forEach(ScriptJarStaging::deleteQuietly);
        } catch (IOException e) {
            log.debug("Could not look for unused copies in {}: {}", root, e.getMessage());
        }
    }

    private void forgetUnneeded() {
        generations.removeIf(generation -> !generation.isNeeded());
    }

    private boolean isSweepable(Path dir, Set<Path> needed) {
        return ownerPid(dir)
                .map(owner -> owner == pid
                        ? hasOwnLabel(dir) && !needed.contains(dir)
                        : ProcessHandle.of(owner).isEmpty())
                .orElse(false);
    }

    /** Whether {@code dir}, of this process, was made for this label. */
    private boolean hasOwnLabel(Path dir) {
        String name = dir.getFileName().toString();
        return name.substring(0, name.lastIndexOf('-')).equals(label + "-" + pid);
    }

    /** The pid encoded in a {@code <label>-<pid>-<generation>} directory name. */
    private static Optional<Long> ownerPid(Path dir) {
        String[] parts = dir.getFileName().toString().split("-");
        if (parts.length < 3) {
            return Optional.empty();
        }
        try {
            return Optional.of(Long.parseLong(parts[parts.length - 2]));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    private static void deleteQuietly(Path dir) {
        try (Stream<Path> tree = Files.walk(dir)) {
            // Deepest first, so a directory is empty by the time it is removed.
            tree.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException e) {
                    // Its JAR has not been closed by the collector yet. The
                    // next pass tries again, and so does the next host.
                    log.debug("Staging leftover not deletable yet: {}", path);
                }
            });
        } catch (IOException e) {
            log.debug("Could not sweep staging directory {}: {}", dir, e.getMessage());
        }
    }
}
