package com.botwithus.bot.cli.gui.usermode.board;

import com.botwithus.bot.api.BotScript;

import java.io.File;
import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassTransform;
import java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.ServiceLoader;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

import javax.tools.ToolProvider;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Real scripts, compiled by the test, some against an API that differs from the host's own.
 *
 * <p>The JARs have no module-info, because the test JVM has the API on its class path,
 * where a named module cannot read it. Java resolves such JARs together, so with several
 * in the folder a load finds every script once per JAR.</p>
 */
public final class BuiltScripts {

    public static final String AUTHOR = "Ada";
    public static final String VERSION = "2.5";
    public static final String DESCRIPTION = "Does things";

    private static final String CLASS_NAME = "Script";
    private static final String CLASS_PATH = System.getProperty("java.class.path");
    private static final String MANIFEST = """
            @ScriptManifest(name = "%s", author = "%s", version = "%s", description = "%s", \
            category = ScriptCategory.%s)""";
    private static final String SCRIPT = """
            package %s;
            import com.botwithus.bot.api.*;
            import com.botwithus.bot.api.config.*;
            import com.botwithus.bot.api.ui.*;
            %s
            public class Script implements BotScript {
                public void onStart(ScriptContext context) { }
                public int onLoop() { return 20; }
                public void onStop() { }
                %s
            }
            """;
    private static final String RUNTIME =
            "@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) ";

    private final Path scripts;
    private final Path work;
    private int builds;

    /**
     * @param scripts the folder the host loads JARs from
     * @param work    where the sources and classes go
     */
    public BuiltScripts(Path scripts, Path work) {
        this.scripts = scripts;
        this.work = work;
    }

    /** Puts a script in the folder that this host can read in full. */
    public void put(String name) throws IOException {
        putWith(name, "");
    }

    /** As {@link #put}, with a category that only a later API has. */
    public void putWithLaterCategory(String name) throws IOException {
        String later = withApiType("api", "ScriptCategory", "public enum ScriptCategory { UNCATEGORIZED, LATER }");
        jar(name, compiled(name, manifest(name, "LATER"), "", later));
    }

    /** As {@link #put}, whose settings and UI call what only a later API has, so asking for either fails to link. */
    public void putWithLaterSettingsAndUi(String name) throws IOException {
        String later = withApiType("api.config", "ConfigField",
                "public interface ConfigField { static ConfigField later() { return null; } }")
                + File.pathSeparator + withApiType("api.ui", "LaterUi",
                "public interface LaterUi { static ScriptUI create() { return null; } }");
        jar(name, compiled(name, manifest(name, "MINING"), """
                public java.util.List<ConfigField> getConfigFields() { return java.util.List.of(ConfigField.later()); }
                public ScriptUI getUI() { return LaterUi.create(); }
                """, later));
    }

    /** As {@link #put}, with {@code members} in the body of its class. */
    public void putWith(String name, String members) throws IOException {
        jar(name, compiled(name, manifest(name, "MINING"), members, CLASS_PATH));
    }

    /** As {@link #put}, with an author that is a number, which the host's manifest does not allow. */
    public void putWithUnreadableAuthor(String name) throws IOException {
        String other = withApiType("api", "ScriptManifest",
                RUNTIME + "public @interface ScriptManifest { String name(); int author(); }");
        jar(name, compiled(name, "@ScriptManifest(name = \"" + name + "\", author = 7)", "", other));
    }

    public void remove(String name) throws IOException {
        Files.delete(jarOf(name));
    }

    /** A script whose manifest has no name, so reading the name fails. */
    BotScript withoutName(String name) throws IOException {
        String other = withApiType("api", "ScriptManifest", RUNTIME + "public @interface ScriptManifest { }");
        return instanceIn(compiled(name, "@ScriptManifest", "", other));
    }

    /** A script with its manifest on it twice, which no compiler writes, so none of it can be read. */
    BotScript withTwoManifests(String name) throws IOException {
        Path classes = compiled(name, manifest(name, "MINING"), "", CLASS_PATH);
        Path script = classes.resolve(packageOf(name)).resolve(CLASS_NAME + ".class");
        ClassFile format = ClassFile.of();
        ClassTransform twice = (builder, element) -> {
            switch (element) {
                case RuntimeVisibleAnnotationsAttribute found -> builder.with(RuntimeVisibleAnnotationsAttribute.of(
                        Stream.concat(found.annotations().stream(), found.annotations().stream()).toList()));
                default -> builder.with(element);
            }
        };
        Files.write(script, format.transformClass(format.parse(script), twice));
        return instanceIn(classes);
    }

    /** The full name of the class of the script called {@code name}. */
    public static String classNameOf(String name) {
        return packageOf(name) + "." + CLASS_NAME;
    }

    /** From the folder of classes, not a JAR: a JAR would stay open and the test's folder could not be deleted. */
    private static BotScript instanceIn(Path classes) throws IOException {
        URLClassLoader loader = new URLClassLoader(new URL[] {classes.toUri().toURL()},
                BotScript.class.getClassLoader());
        return ServiceLoader.load(BotScript.class, loader).stream()
                .filter(provider -> provider.type().getClassLoader() == loader)
                .findFirst().orElseThrow().get();
    }

    private static String manifest(String name, String category) {
        return MANIFEST.formatted(name, AUTHOR, VERSION, DESCRIPTION, category);
    }

    private static String packageOf(String name) {
        return name.toLowerCase(Locale.ROOT);
    }

    private Path jarOf(String name) {
        return scripts.resolve(packageOf(name) + ".jar");
    }

    /** The class path with the API type {@code type} replaced or added, for compiling only. */
    private String withApiType(String subPackage, String type, String declaration) throws IOException {
        Path root = newBuild();
        compile(write(root, type + ".java", "package com.botwithus.bot." + subPackage + "; " + declaration),
                root, CLASS_PATH);
        return root + File.pathSeparator + CLASS_PATH;
    }

    /** A new folder with the classes of a script, and the file that names it as one. */
    private Path compiled(String name, String manifest, String members, String classPath) throws IOException {
        Path root = newBuild();
        Path source = write(work, CLASS_NAME + ".java", SCRIPT.formatted(packageOf(name), manifest, members));
        compile(source, root, classPath);
        write(root, "META-INF/services/" + BotScript.class.getName(), classNameOf(name));
        return root;
    }

    private Path newBuild() throws IOException {
        builds++;
        return Files.createDirectories(work.resolve("build-" + builds));
    }

    private static Path write(Path root, String name, String text) throws IOException {
        Path file = root.resolve(name);
        Files.createDirectories(file.getParent());
        return Files.writeString(file, text);
    }

    private static void compile(Path source, Path into, String classPath) {
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "-d", into.toString(), "-cp", classPath, source.toString()), "the script must compile");
    }

    private void jar(String name, Path classes) throws IOException {
        Files.createDirectories(scripts);
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jarOf(name)));
             Stream<Path> files = Files.walk(classes)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                out.putNextEntry(new JarEntry(classes.relativize(file).toString().replace('\\', '/')));
                out.write(Files.readAllBytes(file));
                out.closeEntry();
            }
        }
    }
}
