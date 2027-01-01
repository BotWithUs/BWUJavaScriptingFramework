package com.botwithus.bot.core.runtime;

import com.botwithus.bot.core.runtime.ScriptJarStaging.Staged;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.module.Configuration;
import java.lang.module.ModuleFinder;
import java.lang.module.ModuleReference;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The contract staging exists for: a scripter can rebuild a JAR that the host
 * has already loaded.
 */
class ScriptJarStagingTest {

    private static final String LABEL = "scripts";
    private static final String OTHER_LABEL = "management";
    private static final long OWN_PID = ProcessHandle.current().pid();
    private static final int OVERLAPPING_LOADS = 8;
    private static final int LOADS = 200;

    /**
     * Never cleaned up. {@link #sourceStaysRebuildableAfterItsCopyIsLoaded}
     * deliberately leaves an undeletable JAR handle inside this root — that
     * leak is the behaviour under test — so cleanup would fail the test it is
     * proving. The leftovers are staging directories, which the next run's
     * dead-pid sweep removes.
     */
    @TempDir(cleanup = CleanupMode.NEVER)
    Path stagingRoot;

    @TempDir
    Path scriptsDir;

    private ScriptJarStaging staging;

    @BeforeEach
    void createStaging() {
        staging = new ScriptJarStaging(LABEL, stagingRoot);
    }

    /**
     * The invariant staging exists to hold, on every platform: the file a
     * module layer is defined over — and therefore the file whose handle can
     * never be closed — is the copy, never the JAR the scripter rebuilds.
     */
    @Test
    @DisplayName("the layer is defined over the staged copy, not the source JAR")
    void loadsFromTheStagedCopyNotTheSource() throws Exception {
        Path source = compileModuleJar();
        Staged staged = staging.stage(List.of(source), scriptsDir);

        Path loaded = loadOneClassFrom(staged.dir());

        assertEquals(staged.dir().resolve(source.getFileName().toString()), loaded);
        assertTrue(loaded.startsWith(stagingRoot), "loaded from staging, not from " + scriptsDir);
    }

    /**
     * The regression this whole mechanism exists for, asserted where it bites.
     * Defining a module layer over a JAR and loading one class from it opens a
     * handle nothing can close, and on Windows an open handle denies delete —
     * which is exactly what Gradle's {@code Copy} does to install a rebuilt
     * JAR. POSIX unlinks an open file happily, so only Windows can tell the
     * two files apart.
     */
    @Test
    @EnabledOnOs(OS.WINDOWS)
    @DisplayName("on Windows the staged copy locks and the source stays rebuildable")
    void onWindowsOnlyTheStagedCopyLocks() throws Exception {
        Path source = compileModuleJar();
        Staged staged = staging.stage(List.of(source), scriptsDir);
        Path copy = staged.dir().resolve(source.getFileName().toString());

        loadOneClassFrom(staged.dir());

        assertThrows(IOException.class, () -> Files.delete(copy),
                "sanity: loading a module layer over a JAR really does lock it, "
                        + "so this test has teeth");
        assertDoesNotThrow(() -> Files.delete(source),
                "the JAR the scripter rebuilds must never be the one holding the handle");
    }

    @Test
    @DisplayName("a staged copy maps back to the JAR the scripter built")
    void sourceOfMapsCopyBackToTheBuiltJar() throws IOException {
        Path source = writeJar("named.jar", "x");
        Staged staged = staging.stage(List.of(source), scriptsDir);

        assertEquals(source, staged.sourceOf(staged.dir().resolve("named.jar")),
                "errors must name the path the user recognises, not the copy");
    }

    @Test
    @DisplayName("a JAR that cannot be copied is reported, not dropped")
    void uncopyableJarIsReported() throws IOException {
        Path vanished = scriptsDir.resolve("gone.jar");
        Staged staged = staging.stage(List.of(vanished), scriptsDir);

        assertEquals(Set.of(vanished), staged.failures().keySet());
        assertTrue(staged.sourceByFileName().isEmpty());
    }

    @Test
    @DisplayName("leftovers from a dead process are swept, whatever their label")
    void sweepsDeadProcesses() throws IOException {
        // pid 0 is never a live Windows or Linux user process, so this stands in
        // for a host that exited without cleaning up after itself.
        Path dead = leftover(LABEL + "-0-1");
        Path deadOtherLabel = leftover(OTHER_LABEL + "-0-1");
        Path unparseable = leftover("not-a-generation");

        Staged staged = staging.stage(List.of(), scriptsDir);

        assertFalse(Files.exists(dead), "a dead process's staging directory is swept");
        assertFalse(Files.exists(deadOtherLabel), "so is one of another label");
        assertTrue(Files.exists(unparseable), "an unrecognised directory is left alone");
        assertTrue(Files.isDirectory(staged.dir()), "the new generation is created after the sweep");
    }

    @Test
    @DisplayName("another live process's copies are left alone")
    void sparesALiveProcess() throws IOException {
        long livePid = ProcessHandle.allProcesses().filter(ProcessHandle::isAlive).mapToLong(ProcessHandle::pid)
                .filter(pid -> pid != OWN_PID && ProcessHandle.of(pid).isPresent()).findFirst().orElseThrow();
        Path live = leftover(LABEL + "-" + livePid + "-1");

        staging.stage(List.of(), scriptsDir);

        assertTrue(Files.exists(live));
    }

    @Test
    @DisplayName("of this process, only its own label's unknown directories are swept")
    void sweepsUnknownDirectoriesOfItsOwnLabelOnly() throws IOException {
        // As after a crash, when a later host is given the same pid.
        Path unknown = leftover(LABEL + "-" + OWN_PID + "-99");
        Path otherLabel = leftover(OTHER_LABEL + "-" + OWN_PID + "-99");
        Path longerLabel = leftover("my-" + LABEL + "-" + OWN_PID + "-99");

        staging.stage(List.of(), scriptsDir);

        assertFalse(Files.exists(unknown));
        assertTrue(Files.exists(otherLabel), "only the other staging area knows whether it is needed");
        assertTrue(Files.exists(longerLabel));
    }

    @Test
    @DisplayName("the copies of a load that is not over are kept, and go once it is")
    void keepsTheCopiesOfAnUnfinishedLoad() throws IOException {
        Path source = writeJar("one.jar", "first build");
        Staged unfinished = staging.stage(List.of(source), scriptsDir);

        writeJar("one.jar", "second build");
        staging.stage(List.of(source), scriptsDir).close();
        assertTrue(Files.exists(unfinished.copyOf(source)));

        unfinished.close();
        staging.stage(List.of(source), scriptsDir).close();
        assertFalse(Files.exists(unfinished.dir()));
    }

    @Test
    @DisplayName("copies nothing was resolved over go at the next load, without a collection")
    void sweepsCopiesNothingWasResolvedOver() throws IOException {
        Path source = writeJar("one.jar", "first build");
        Staged first = staging.stage(List.of(source), scriptsDir);
        first.close();

        writeJar("one.jar", "second build");
        staging.stage(List.of(source), scriptsDir);

        assertFalse(Files.exists(first.dir()));
    }

    @Test
    @DisplayName("an unchanged folder is loaded from the same copies")
    void usesTheNewestCopiesAgain() throws IOException {
        List<Path> jars = List.of(writeJar("one.jar", "one"), writeJar("two.jar", "two"));
        Staged first = staging.stage(jars, scriptsDir);
        first.close();

        Staged again = staging.stage(jars, scriptsDir);

        assertEquals(first.dir(), again.dir());
        assertTrue(Files.exists(again.copyOf(jars.getFirst())), "used again, not swept");
        assertEquals(jars.getFirst(), again.sourceOf(again.copyOf(jars.getFirst())));
    }

    @Test
    @DisplayName("copies shared by two loads are kept until both are over")
    void keepsSharedCopiesUntilBothLoadsAreOver() throws IOException {
        Path source = writeJar("one.jar", "first build");
        Staged first = staging.stage(List.of(source), scriptsDir);
        Staged second = staging.stage(List.of(source), scriptsDir);
        assertEquals(first.dir(), second.dir());

        writeJar("one.jar", "second build");
        first.close();
        staging.stage(List.of(source), scriptsDir).close();
        assertTrue(Files.exists(second.copyOf(source)));

        writeJar("one.jar", "third build");
        second.close();
        staging.stage(List.of(source), scriptsDir);
        assertFalse(Files.exists(second.dir()));
    }

    @Test
    @DisplayName("a changed, added, removed or renamed JAR gets fresh copies")
    void copiesAgainWhenTheFolderDiffers() throws IOException {
        Path one = writeJar("one.jar", "one");
        Path two = writeJar("two.jar", "two");
        Set<Path> dirs = new HashSet<>();
        dirs.add(staging.stage(List.of(one), scriptsDir).dir());

        Staged added = staging.stage(List.of(one, two), scriptsDir);
        dirs.add(added.dir());
        dirs.add(staging.stage(List.of(two), scriptsDir).dir());
        writeJar("two.jar", "owt");
        Staged changed = staging.stage(List.of(two), scriptsDir);
        dirs.add(changed.dir());
        Path renamed = Files.move(two, scriptsDir.resolve("three.jar"));
        dirs.add(staging.stage(List.of(renamed), scriptsDir).dir());

        assertEquals(5, dirs.size());
        assertEquals(-1, Files.mismatch(renamed, changed.copyOf(two)), "the changed JAR is what was copied");
    }

    @Test
    @DisplayName("copies that were damaged are not used again")
    void copiesAgainWhenACopyIsGone() throws IOException {
        Path source = writeJar("one.jar", "one");
        Staged first = staging.stage(List.of(source), scriptsDir);
        Files.delete(first.copyOf(source));

        Staged second = staging.stage(List.of(source), scriptsDir);

        assertTrue(Files.exists(second.copyOf(source)));
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    @DisplayName("a directory that cannot be deleted yet is tried again")
    void triesALockedDirectoryAgain() throws IOException {
        Path source = writeJar("one.jar", "first build");
        Staged first = staging.stage(List.of(source), scriptsDir);
        first.close();
        writeJar("one.jar", "second build");

        try (JarFile open = new JarFile(first.copyOf(source).toFile())) {
            staging.stage(List.of(source), scriptsDir).close();
            assertTrue(Files.exists(Path.of(open.getName())), "sanity: an open JAR cannot be deleted");
        }
        staging.stage(List.of(source), scriptsDir);

        assertFalse(Files.exists(first.dir()));
    }

    @Test
    @DisplayName("loads that overlap never share a fresh directory or fail")
    void overlappingLoadsEachGetTheirFiles() throws Exception {
        Path other = Files.createDirectories(scriptsDir.resolve("other"));
        Path one = writeJar("one.jar", "one");
        Path two = Files.move(writeJar("two.jar", "two"), other.resolve("one.jar"));
        try (ExecutorService loads = Executors.newFixedThreadPool(OVERLAPPING_LOADS)) {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < LOADS; i++) {
                Path source = i % 2 == 0 ? one : two;
                results.add(loads.submit(() -> {
                    try (Staged staged = staging.stage(List.of(source), source.getParent())) {
                        return staged.failures().isEmpty() && Files.mismatch(source, staged.copyOf(source)) < 0;
                    }
                }));
            }
            for (Future<Boolean> result : results) {
                assertTrue(result.get());
            }
        }
    }

    private Path leftover(String name) throws IOException {
        return Files.createDirectories(stagingRoot.resolve(name));
    }

    /**
     * Loads exactly one class out of {@code dir}, the way LocalScriptLoader
     * does, and returns the JAR the layer was defined over.
     */
    private static Path loadOneClassFrom(Path dir) throws Exception {
        ModuleFinder finder = ModuleFinder.of(dir);
        ModuleReference ref = finder.findAll().iterator().next();
        String name = ref.descriptor().name();
        ModuleLayer boot = ModuleLayer.boot();
        Configuration cfg = boot.configuration()
                .resolve(finder, ModuleFinder.of(), Set.of(name));
        URL jarUrl = ref.location().orElseThrow().toURL();
        try (URLClassLoader parent = new URLClassLoader(new URL[]{jarUrl})) {
            ModuleLayer layer = boot.defineModulesWithOneLoader(cfg, parent);
            layer.findLoader(name).loadClass("staged.Probe");
        }
        return Path.of(ref.location().orElseThrow());
    }

    /**
     * Compiles a self-contained module JAR into the scripts directory. It
     * depends on nothing, so the test needs no module path beyond the JDK.
     */
    private Path compileModuleJar() throws IOException {
        Path src = Files.createDirectories(scriptsDir.resolve("src").resolve("staged"));
        Files.writeString(src.getParent().resolve("module-info.java"),
                "module staged.probe { exports staged; }", StandardCharsets.UTF_8);
        Files.writeString(src.resolve("Probe.java"),
                "package staged; public class Probe { }", StandardCharsets.UTF_8);

        Path classes = scriptsDir.resolve("classes");
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        assertEquals(0, javac.run(null, null, null,
                        "-d", classes.toString(),
                        src.getParent().resolve("module-info.java").toString(),
                        src.resolve("Probe.java").toString()),
                "the probe module must compile");

        Path jar = scriptsDir.resolve("probe.jar");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            addEntry(out, classes, "module-info.class");
            addEntry(out, classes, "staged/Probe.class");
        }
        return jar;
    }

    private static void addEntry(JarOutputStream out, Path classes, String name) throws IOException {
        out.putNextEntry(new JarEntry(name));
        out.write(Files.readAllBytes(classes.resolve(name)));
        out.closeEntry();
    }

    private Path writeJar(String name, String content) throws IOException {
        Path jar = scriptsDir.resolve(name);
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new JarEntry("marker.txt"));
            out.write(content.getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        return jar;
    }
}
