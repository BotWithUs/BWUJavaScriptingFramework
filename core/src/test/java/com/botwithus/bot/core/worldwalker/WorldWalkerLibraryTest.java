package com.botwithus.bot.core.worldwalker;

import com.botwithus.bot.core.util.NativeCache;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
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
    private static final String CAUSED_BY = "Caused by: ";
    /** How a load that was tried and failed is reported. */
    private static final String LOAD_FAILED = "Cannot open library";

    @TempDir
    Path dir;

    @Test
    void withNoDll_theFailureSaysHowToSupplyIt() throws Exception {
        String failure = openAWalker("-Dworldwalker.dll=" + dir.resolve("absent.dll"));

        assertTrue(failure.contains("WorldWalker binary not located. Set -Dworldwalker.dll=<path> or place "
                + "worldwalker.dll under ~/.botwithus/native/." + System.lineSeparator()), failure);
        assertFalse(failure.contains("java-rules"), failure);
    }

    /** The file has no digest and is no library either, so trying to load it would fail in another way. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void withStrictChecking_aDllWithNoDigestIsRefusedBeforeItIsLoaded(boolean isInstalled) throws Exception {
        Path nativeDir = Files.createDirectories(dir.resolve("home/.botwithus/native"));
        Path dll = isInstalled ? nativeDir.resolve(NativeCache.WORLDWALKER_DLL_NAME) : dir.resolve("text.dll");
        Files.writeString(dll, "not a library");
        String strict = "-Dbotwithus.native.verify=enforce";

        String failure = isInstalled ? openAWalker(strict) : openAWalker(strict, "-Dworldwalker.dll=" + dll);

        String rootCause = failure.lines().filter(line -> line.startsWith(CAUSED_BY)).toList().getLast();
        assertTrue(rootCause.startsWith(CAUSED_BY + "java.lang.IllegalStateException: no integrity digest "
                + dll.toRealPath()), failure);
        assertFalse(failure.contains(LOAD_FAILED), failure);
    }

    /** The output of a JVM ended by the failure. Its home folder has only the DLL a test puts there. */
    private String openAWalker(String... options) throws IOException, InterruptedException {
        Path output = dir.resolve("walker.log");
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.addAll(List.of(options));
        command.addAll(List.of(
                "--enable-native-access=ALL-UNNAMED",
                "-Duser.home=" + Files.createDirectories(dir.resolve("home")),
                "-Dstdout.encoding=UTF-8",
                "-Dstderr.encoding=UTF-8",
                "-cp", System.getProperty("java.class.path"),
                WorldWalkerOpener.class.getName(), dir.resolve("absent.wwa").toString()));
        Process walker = new ProcessBuilder(command)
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
