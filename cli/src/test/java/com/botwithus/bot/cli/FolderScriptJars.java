package com.botwithus.bot.cli;

import com.botwithus.bot.api.BotScript;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

import javax.tools.ToolProvider;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Real script JARs, compiled by the test, for the folder {@code LocalScriptLoader} reads. */
final class FolderScriptJars {

    static final String COOK = "Folder Cook";
    static final String MINER = "Folder Miner";
    /** What the cook answers when it can use its library. */
    static final String LIBRARY_ANSWER = "from the library";

    private static final String COOK_CLASS = "Cook";
    private static final String CLASS_PATH = System.getProperty("java.class.path");
    private static final String SCRIPT = """
            package folder;
            import com.botwithus.bot.api.*;
            @ScriptManifest(name = "%1$s")
            public class %2$s implements BotScript, java.util.function.Supplier<String> {
                public %2$s() {
                    if (System.getProperties().get("%2$s") instanceof Runnable made) { made.run(); }
                }
                public void onStart(ScriptContext context) { }
                public int onLoop() { return 20; }
                public void onStop() { }
                public String get() { return %3$s; }
            }
            """;

    private FolderScriptJars() {}

    /** Runs {@code action} in the constructor of every {@link #COOK} made until {@link #forgetActions}. */
    static void whenACookIsMade(Runnable action) {
        System.getProperties().put(COOK_CLASS, action);
    }

    static void forgetActions() {
        System.getProperties().remove(COOK_CLASS);
    }

    /** One JAR with {@link #COOK} and {@link #MINER}, which need no other JAR. */
    static void cookAndMiner(Path scripts, Path work) throws IOException {
        Path root = Files.createDirectories(work.resolve("plain"));
        write(root, "folder/Cook.java", SCRIPT.formatted(COOK, COOK_CLASS, "\"\""));
        write(root, "folder/Miner.java", SCRIPT.formatted(MINER, "Miner", "\"\""));
        services(root, "folder.Cook\nfolder.Miner");
        build(root, CLASS_PATH, scripts.resolve("folder-scripts.jar"));
    }

    /** {@link #COOK} in one JAR, which calls a class of a second JAR when asked and not before. */
    static void cookWithLibrary(Path scripts, Path work) throws IOException {
        Path library = Files.createDirectories(work.resolve("library"));
        write(library, "pantry/Pantry.java", "package pantry; public class Pantry { public static String get() "
                + "{ return \"" + LIBRARY_ANSWER + "\"; } }");
        build(library, CLASS_PATH, scripts.resolve("pantry.jar"));
        Path root = Files.createDirectories(work.resolve("cook"));
        write(root, "folder/Cook.java", SCRIPT.formatted(COOK, COOK_CLASS, "pantry.Pantry.get()"));
        services(root, "folder.Cook");
        build(root, CLASS_PATH + File.pathSeparator + library, scripts.resolve("cook.jar"));
    }

    private static void services(Path root, String providers) throws IOException {
        write(root, "META-INF/services/" + BotScript.class.getName(), providers);
    }

    private static void write(Path root, String name, String text) throws IOException {
        Path file = root.resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
    }

    private static void build(Path root, String classPath, Path jar) throws IOException {
        List<String> args = new ArrayList<>(List.of("-proc:none", "-d", root.toString(), "-cp", classPath));
        filesIn(root).stream().map(Path::toString).filter(name -> name.endsWith(".java")).forEach(args::add);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, args.toArray(String[]::new)));
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            for (Path file : filesIn(root)) {
                out.putNextEntry(new JarEntry(root.relativize(file).toString().replace('\\', '/')));
                out.write(Files.readAllBytes(file));
                out.closeEntry();
            }
        }
    }

    private static List<Path> filesIn(Path root) throws IOException {
        try (Stream<Path> files = Files.walk(root)) {
            return files.filter(Files::isRegularFile).toList();
        }
    }
}
