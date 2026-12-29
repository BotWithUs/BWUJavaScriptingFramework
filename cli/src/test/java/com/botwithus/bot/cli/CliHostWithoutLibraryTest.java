package com.botwithus.bot.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the CLI host logs for a damaged cache when {@code NXTCache.dll} is missing, wired as
 * it ships. It has a JVM of its own because {@code NXTCache} loads the DLL when its class is
 * initialised, which a JVM tries once: a failure in the test JVM would break every later
 * test there that uses a real DLL. The single-client half is {@code HostWithoutLibraryTest}.
 */
class CliHostWithoutLibraryTest {

    private static final long TIMEOUT_SECONDS = 60;

    @TempDir
    Path dir;

    @Test
    void theDamageAndTheMissingDll_areEachReportedOnce() throws Exception {
        Files.writeString(dir.resolve("js5-2.jcache"), "SQLite format 3\0");
        Files.createFile(dir.resolve("js5-19.jcache"));

        List<String> log = runHost();

        assertOneLine(log, "the game cache at " + dir + " has damaged files: js5-19.jcache is empty");
        assertOneLine(log, "NXTCache.dll could not be loaded, config-type lookups will throw");
    }

    private static void assertOneLine(List<String> log, String text) {
        assertEquals(1, log.stream().filter(line -> line.contains(text)).count(),
                () -> "lines with \"" + text + "\" in:\n" + String.join("\n", log));
    }

    /** What the host logs; it must end normally. Its home folder is empty, so it finds no DLL. */
    private List<String> runHost() throws IOException, InterruptedException {
        Path output = dir.resolve("host.log");
        Process host = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-native-access=ALL-UNNAMED",
                "-Duser.home=" + Files.createDirectories(dir.resolve("home")),
                "-Dnxtcache.path=" + dir,
                "-Dstdout.encoding=UTF-8",
                "-cp", System.getProperty("java.class.path"),
                CliHostWithoutLibrary.class.getName(), dir.resolve("state").toString())
                .redirectErrorStream(true).redirectOutput(output.toFile()).start();
        boolean isDone = host.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        if (!isDone) {
            host.destroyForcibly().waitFor();
        }
        String log = Files.readString(output, StandardCharsets.UTF_8);
        assertTrue(isDone, () -> "the host did not end:\n" + log);
        assertEquals(0, host.exitValue(), () -> "the host failed:\n" + log);
        return log.lines().toList();
    }
}
