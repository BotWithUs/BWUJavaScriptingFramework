package com.botwithus.bot.core.worldwalker;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * How {@link WorldWalker} fails when {@code worldwalker.dll} is missing or refused. Each case
 * has a JVM of its own: the DLL is loaded when the class is initialised, which a JVM tries
 * once, so a failure in the test JVM would break every later test there that uses a real DLL.
 */
class WorldWalkerLibraryTest {

    private static final long TIMEOUT_SECONDS = 60;

    @TempDir
    Path dir;

    @Test
    void withNoDll_theFailureSaysHowToSupplyIt() throws Exception {
        String failure = openAWalker(dir.resolve("absent.dll"));

        assertTrue(failure.contains("WorldWalker binary not located. Set -Dworldwalker.dll=<path> or place "
                + "worldwalker.dll under ~/.botwithus/native/." + System.lineSeparator()), failure);
        assertFalse(failure.contains("java-rules"), failure);
    }

    /** The file has no digest and is no library either; the refusal shows that the check comes first. */
    @Test
    void withStrictChecking_aDllWithNoDigestIsRefusedBeforeItIsLoaded() throws Exception {
        String failure = openAWalker(Files.writeString(dir.resolve("text.dll"), "not a library"));

        assertTrue(failure.contains("no integrity digest"), failure);
    }

    /** The failure that ends the JVM. Its home folder is empty, so {@code dll} is the only one. */
    private String openAWalker(Path dll) throws IOException, InterruptedException {
        Path output = dir.resolve("walker.log");
        Process walker = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-native-access=ALL-UNNAMED",
                "-Duser.home=" + Files.createDirectories(dir.resolve("home")),
                "-Dworldwalker.dll=" + dll,
                "-Dbotwithus.native.verify=enforce",
                "-Dstdout.encoding=UTF-8",
                "-Dstderr.encoding=UTF-8",
                "-cp", System.getProperty("java.class.path"),
                WorldWalkerOpener.class.getName(), dir.resolve("absent.wwa").toString())
                .redirectErrorStream(true).redirectOutput(output.toFile()).start();
        boolean isDone = walker.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        if (!isDone) {
            walker.destroyForcibly().waitFor();
        }
        String log = Files.readString(output, StandardCharsets.UTF_8);
        assertTrue(isDone, () -> "the walker did not end:\n" + log);
        assertEquals(1, walker.exitValue(), () -> "the walker did not fail:\n" + log);
        return log;
    }
}
