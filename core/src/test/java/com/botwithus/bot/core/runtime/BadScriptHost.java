package com.botwithus.bot.core.runtime;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

/**
 * The host half of {@link BadScriptModuleTest}: {@link HostJvm} runs it in a JVM whose
 * host module is a real one, as in the shipped host.
 *
 * <p>It loads each folder of scripts it is given and prints what came of it, one line
 * for each result. Standard output is its reply to the test, not logging.</p>
 */
public final class BadScriptHost {

    /** Starts every line of the reply; then come the folder's path from the root, and the result. */
    static final String REPLY_PREFIX = "bad-script ";
    /** Separates the folder from the result. */
    static final String SEPARATOR = " | ";

    private BadScriptHost() {}

    /** @param args a folder with one folder for each {@link ScriptKind}, each of those with script folders */
    public static void main(String[] args) throws IOException {
        Path root = Path.of(args[0]);
        for (ScriptKind kind : ScriptKind.values()) {
            ScriptJarStaging staging = new ScriptJarStaging(kind.name());
            try (Stream<Path> folders = Files.list(root.resolve(kind.name()))) {
                for (Path folder : folders.sorted().toList()) {
                    String name = REPLY_PREFIX + kind + "/" + folder.getFileName() + SEPARATOR;
                    load(kind, folder, staging).forEach(line -> System.out.println(name + line));
                }
            }
        }
    }

    private static List<String> load(ScriptKind kind, Path folder, ScriptJarStaging staging) {
        try {
            return kind.describeLoad(folder, staging);
        } catch (Throwable thrown) {
            return List.of("the load threw " + thrown);
        }
    }
}
