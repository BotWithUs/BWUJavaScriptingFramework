package com.botwithus.bot.cli.gui.pages.groups;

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
 * Real script JARs in a scripts folder, compiled by the test, one script in each.
 *
 * <p>They have no module-info, because the test JVM has the API on its class path,
 * where a named module cannot read it. Java resolves such JARs together, so with
 * several in the folder a load pass finds every script once per JAR. Real script
 * JARs are named modules and are found once.</p>
 *
 * <p>The {@code unreadable} scripts are never put in the folder, because a loader
 * may refuse them: the test gets an instance and says itself what a load found.</p>
 */
final class FolderScripts {

    /** A category this build of the host does not have. */
    static final String UNKNOWN_CATEGORY = "FROM_A_LATER_VERSION";

    private static final String CLASS_NAME = "Script";
    /** The class that {@link #unreadableNested}'s script is declared in. */
    private static final String OUTER_NAME = "Outer";
    private static final String CLASS_PATH = System.getProperty("java.class.path");
    private static final byte[] NOT_A_ZIP = {1, 2, 3};
    private static final String SCRIPT = """
            package %1$s;
            import com.botwithus.bot.api.*;
            @ScriptManifest(name = "%2$s", version = "%3$s", category = ScriptCategory.%4$s)
            %5$s
            public class Script implements BotScript {
                public void onStart(ScriptContext context) { }
                public int onLoop() { return -1; }
                public void onStop() { }
            %6$s
            }
            """;
    private static final String NESTED_SCRIPT = """
            package %1$s;
            import com.botwithus.bot.api.*;
            public class Outer {
                public static class Script implements BotScript {
                    public void onStart(ScriptContext context) { }
                    public int onLoop() { return -1; }
                    public void onStop() { }
                }
            }
            """;

    /** An annotation of the script's own, whose value cannot be made. */
    private static final String FAILING_ANNOTATION = """
            @Script.Own(Script.Bad.ONE)""";
    private static final String FAILING_TYPES = """
                public enum Bad { ONE; static { if (true) { throw new IllegalStateException("never"); } } }
                @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
                public @interface Own { Bad value(); }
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
        build(name, source(name, version, "UNCATEGORIZED", "", ""), CLASS_PATH);
    }

    /** As {@link #put}, for a script built for a later host: its category is {@link #UNKNOWN_CATEGORY}. */
    void putFromLaterVersion(String name) throws IOException {
        String classPath = withApiType("ScriptCategory",
                "public enum ScriptCategory { UNCATEGORIZED, " + UNKNOWN_CATEGORY + " }");
        build(name, source(name, "1.0", UNKNOWN_CATEGORY, "", ""), classPath);
    }

    /** A script whose manifest has no name, which the host's own manifest type does not allow. */
    BotScript unreadableWithoutName(String name) throws IOException {
        String classPath = withApiType("ScriptManifest",
                "@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) "
                        + "public @interface ScriptManifest { String version(); ScriptCategory category(); }");
        String source = source(name, "1.0", "UNCATEGORIZED", "", "");
        Path classes = compiled(name, CLASS_NAME, source.replace("name = \"" + name + "\", ", ""), classPath);
        return instanceIn(classes);
    }

    /** A script none of whose annotations can be read, because one of them fails to load. */
    BotScript unreadableWithFailingAnnotation(String name) throws IOException {
        String source = source(name, "1.0", "UNCATEGORIZED", FAILING_ANNOTATION, FAILING_TYPES);
        return instanceIn(compiled(name, CLASS_NAME, source, CLASS_PATH));
    }

    /** A script with its manifest on it twice, which no compiler writes. */
    BotScript unreadableWithTwoManifests(String name) throws IOException {
        Path classes = compiled(name, CLASS_NAME, source(name, "1.0", "UNCATEGORIZED", "", ""), CLASS_PATH);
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

    /** A script with no manifest, whose class is declared in one that is missing: it has no simple name. */
    BotScript unreadableNested(String name) throws IOException {
        Path classes = compiled(name, OUTER_NAME + "$" + CLASS_NAME, NESTED_SCRIPT.formatted(packageOf(name)),
                CLASS_PATH);
        Files.delete(classes.resolve(packageOf(name)).resolve(OUTER_NAME + ".class"));
        return instanceIn(classes);
    }

    /** From the folder of classes, not a JAR: a JAR would stay open and the test's folder could not be deleted. */
    private static BotScript instanceIn(Path classes) throws IOException {
        URLClassLoader loader = new URLClassLoader(new URL[] {classes.toUri().toURL()},
                BotScript.class.getClassLoader());
        return ServiceLoader.load(BotScript.class, loader).stream()
                .filter(provider -> provider.type().getClassLoader() == loader)
                .findFirst().orElseThrow().get();
    }

    /** The class path with the API type {@code type} replaced by {@code declaration}, for compiling only. */
    private String withApiType(String type, String declaration) throws IOException {
        Path other = Files.createDirectories(work.resolve("other-" + type));
        Path source = other.resolve(type + ".java");
        Files.writeString(source, "package com.botwithus.bot.api; " + declaration);
        compile(source, other, CLASS_PATH);
        return other + File.pathSeparator + CLASS_PATH;
    }

    private static String source(String name, String version, String category, String annotation, String types) {
        return SCRIPT.formatted(packageOf(name), name, version, category, annotation, types);
    }

    private static String packageOf(String name) {
        return name.toLowerCase(Locale.ROOT);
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

    private void build(String name, String code, String classPath) throws IOException {
        Path root = compiled(name, CLASS_NAME, code, classPath);
        Files.createDirectories(scripts);
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jarOf(name)))) {
            for (Path file : filesIn(root)) {
                out.putNextEntry(new JarEntry(root.relativize(file).toString().replace('\\', '/')));
                out.write(Files.readAllBytes(file));
                out.closeEntry();
            }
        }
    }

    /** A new folder with the classes of {@code code}, naming {@code className} as its script. */
    private Path compiled(String name, String className, String code, String classPath) throws IOException {
        builds++;
        Path root = Files.createDirectories(work.resolve("build-" + builds));
        Path source = work.resolve(className.split("\\$")[0] + ".java");
        Files.writeString(source, code);
        compile(source, root, classPath);
        Path services = Files.createDirectories(root.resolve("META-INF").resolve("services"));
        Files.writeString(services.resolve(BotScript.class.getName()), packageOf(name) + "." + className);
        return root;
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
