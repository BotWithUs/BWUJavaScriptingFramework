package com.botwithus.bot.core.runtime;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.script.ManagementScript;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntSupplier;
import java.util.function.ToIntFunction;

import javax.tools.ToolProvider;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Scripts that keep part of their code in a library JAR, compiled at test time.
 *
 * <p>A script here first uses its library in {@code onLoop}, never while it is being
 * loaded. So the library JAR is staged but not open until the test runs a loop.</p>
 */
final class LibraryJars {

    /** The client script's name. */
    static final String COOK = "Library Cook";
    /** The name of the script {@link #throwingScript} adds. */
    static final String THROWER = "Library Thrower";

    private static final String LOOP_KEY = "library.jars.loop";
    private static final String THROW_KEY = "library.jars.throw";
    private static final String LIBRARY_JAR = "pantry.jar";
    private static final String LIBRARY = """
            package pantry;
            public class Pantry { public static int shelf() { return %d; } }
            """;
    private static final String SCRIPT = """
            package cook;
            import com.botwithus.bot.api.*;
            import java.util.function.*;
            @ScriptManifest(name = "%s")
            public class Cook implements BotScript {
                public void onStart(ScriptContext context) { }
                @SuppressWarnings("unchecked")
                public int onLoop() {
                    IntSupplier library = () -> pantry.Pantry.shelf();
                    return System.getProperties().get("%s") instanceof ToIntFunction<?> loop
                            ? ((ToIntFunction<IntSupplier>) loop).applyAsInt(library) : library.getAsInt();
                }
                public void onStop() { }
            }
            """;
    private static final String MANAGER = """
            package manager;
            import com.botwithus.bot.api.script.*;
            public class Manager implements ManagementScript {
                public void onStart(ManagementContext context) { }
                public int onLoop() { return pantry.Pantry.shelf(); }
                public void onStop() { }
            }
            """;
    private static final String THROWS_WHEN_ASKED = """
            package thrower;
            import com.botwithus.bot.api.*;
            @ScriptManifest(name = "%s")
            public class Thrower implements BotScript {
                public Thrower() {
                    if (System.getProperties().get("%s") instanceof Runnable made) { made.run(); }
                }
                public void onStart(ScriptContext context) { }
                public int onLoop() { return -1; }
                public void onStop() { }
            }
            """;

    private LibraryJars() {}

    /** Writes the client script and a library that answers {@code answer}. */
    static void clientScript(Path dir, Path work, int answer) throws IOException {
        library(dir, work, answer);
        script(dir.resolve("cook.jar"), work, "cook.Cook", BotScript.class.getName(), SCRIPT.formatted(COOK, LOOP_KEY));
    }

    /** Writes a management script and a library that answers {@code answer}. */
    static void managementScript(Path dir, Path work, int answer) throws IOException {
        library(dir, work, answer);
        script(dir.resolve("manager.jar"), work, "manager.Manager", ManagementScript.class.getName(), MANAGER);
    }

    /** Adds a script whose constructor runs what {@link #whenTheThrowerIsMade} was given. */
    static void throwingScript(Path dir, Path work) throws IOException {
        script(dir.resolve("thrower.jar"), work, "thrower.Thrower", BotScript.class.getName(),
                THROWS_WHEN_ASKED.formatted(THROWER, THROW_KEY));
    }

    /** Writes the library JAR, replacing the one in {@code dir}. */
    static void library(Path dir, Path work, int answer) throws IOException {
        Path classes = compile(work, "pantry.Pantry", LIBRARY.formatted(answer), List.of());
        TestModules.jar(dir.resolve(LIBRARY_JAR), classes);
    }

    /** Hands every later loop of the client script, with its library, to {@code loop}. */
    static void whenTheCookLoops(ToIntFunction<IntSupplier> loop) {
        System.getProperties().put(LOOP_KEY, loop);
    }

    static void whenTheThrowerIsMade(Runnable action) {
        System.getProperties().put(THROW_KEY, action);
    }

    /** Undoes {@link #whenTheCookLoops} and {@link #whenTheThrowerIsMade}. */
    static void forgetHooks() {
        System.getProperties().remove(LOOP_KEY);
        System.getProperties().remove(THROW_KEY);
    }

    private static void script(Path jar, Path work, String className, String service, String source)
            throws IOException {
        Path library = work.resolve("pantry.Pantry");
        Path classes = compile(work, className, source, List.of(library));
        Path services = Files.createDirectories(classes.resolve("META-INF").resolve("services"));
        Files.writeString(services.resolve(service), className);
        TestModules.jar(jar, classes);
    }

    private static Path compile(Path work, String className, String source, List<Path> libraries)
            throws IOException {
        Path classes = Files.createDirectories(work.resolve(className));
        String simpleName = className.substring(className.indexOf('.') + 1);
        Path file = Files.createDirectories(work.resolve("src")).resolve(simpleName + ".java");
        Files.writeString(file, source);
        List<String> classPath = new ArrayList<>(List.of(System.getProperty("java.class.path")));
        libraries.forEach(library -> classPath.add(library.toString()));
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-proc:none",
                "-d", classes.toString(), "-cp", String.join(System.getProperty("path.separator"), classPath),
                file.toString()), "the script must compile");
        return classes;
    }
}
