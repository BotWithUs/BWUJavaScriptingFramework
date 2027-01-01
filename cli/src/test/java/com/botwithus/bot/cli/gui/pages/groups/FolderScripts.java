package com.botwithus.bot.cli.gui.pages.groups;

import com.botwithus.bot.api.BotScript;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

import javax.tools.ToolProvider;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Real script JARs in a scripts folder, compiled by the test, one script in each.
 *
 * <p>They have no module-info, because the test JVM has the API on its class path,
 * where a named module cannot read it. Java resolves such JARs together, so with
 * several in the folder a load pass finds every script once per JAR. Real script
 * JARs are named modules and are found once.</p>
 */
final class FolderScripts {

    /** A category this build of the host does not have. */
    static final String UNKNOWN_CATEGORY = "FROM_A_LATER_VERSION";

    private static final String CLASS_PATH = System.getProperty("java.class.path");
    private static final byte[] NOT_A_ZIP = {1, 2, 3};
    private static final String SCRIPT = """
            package %1$s;
            import com.botwithus.bot.api.*;
            @ScriptManifest(name = "%2$s", version = "%3$s", category = ScriptCategory.%4$s)
            public class Script implements BotScript {
                public void onStart(ScriptContext context) { }
                public int onLoop() { return -1; }
                public void onStop() { }
            }
            """;

    private final Path scripts;
    private final Path work;
    private int builds;

    FolderScripts(Path scripts, Path work) {
        this.scripts = scripts;
        this.work = work;
    }

    /** Writes the JAR of a script called {@code name}, over the one it had. */
    void put(String name, String version) throws IOException {
        build(name, version, "UNCATEGORIZED", CLASS_PATH);
    }

    /** As {@link #put}, for a script built for a later host: its category is {@link #UNKNOWN_CATEGORY}. */
    void putFromLaterVersion(String name) throws IOException {
        Path later = Files.createDirectories(work.resolve("later"));
        Path source = later.resolve("ScriptCategory.java");
        Files.writeString(source, "package com.botwithus.bot.api; public enum ScriptCategory { UNCATEGORIZED, "
                + UNKNOWN_CATEGORY + " }");
        compile(source, later, CLASS_PATH);
        build(name, "1.0", UNKNOWN_CATEGORY, later + File.pathSeparator + CLASS_PATH);
    }

    void putBroken(String name) throws IOException {
        Files.write(jarOf(name), NOT_A_ZIP);
    }

    void remove(String name) throws IOException {
        Files.delete(jarOf(name));
    }

    private Path jarOf(String name) {
        return scripts.resolve(name.toLowerCase(Locale.ROOT) + ".jar");
    }

    private void build(String name, String version, String category, String classPath) throws IOException {
        builds++;
        Path root = Files.createDirectories(work.resolve("build-" + builds));
        String pkg = name.toLowerCase(Locale.ROOT);
        Path source = work.resolve("Script.java");
        Files.writeString(source, SCRIPT.formatted(pkg, name, version, category));
        compile(source, root, classPath);
        Files.createDirectories(scripts);
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jarOf(name)))) {
            out.putNextEntry(new JarEntry("META-INF/services/" + BotScript.class.getName()));
            out.write((pkg + ".Script").getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
            for (Path file : filesIn(root)) {
                out.putNextEntry(new JarEntry(root.relativize(file).toString().replace('\\', '/')));
                out.write(Files.readAllBytes(file));
                out.closeEntry();
            }
        }
    }

    private static void compile(Path source, Path into, String classPath) {
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "-d", into.toString(), "-cp", classPath, source.toString()), "the script must compile");
    }

    private static List<Path> filesIn(Path root) throws IOException {
        try (Stream<Path> files = Files.walk(root)) {
            return files.filter(Files::isRegularFile).toList();
        }
    }
}
