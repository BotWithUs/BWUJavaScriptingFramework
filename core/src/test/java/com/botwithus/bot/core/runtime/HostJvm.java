package com.botwithus.bot.core.runtime;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs a test's driver class in a JVM of its own, where the host is a real named module.
 *
 * <p>The host module's jar and its dependencies are on the module path, as in the shipped
 * host, and the driver is patched into that module. The test JVM itself runs the host on
 * the class path, where no module boundary exists.</p>
 */
final class HostJvm {

    private static final String HOST_JAR = "botwithus.test.hostJar";
    private static final String HOST_MODULE_PATH = "botwithus.test.hostModulePath";
    private static final String HOST_PATCH = "botwithus.test.hostPatch";
    private static final long TIMEOUT_SECONDS = 120;

    private HostJvm() {}

    /** The host module's jar. */
    static Path hostJar() {
        return Path.of(required(HOST_JAR));
    }

    /** What the host module needs to run, the api among it. */
    static List<Path> hostDependencies() {
        return Arrays.stream(required(HOST_MODULE_PATH).split(File.pathSeparator)).map(Path::of).toList();
    }

    /**
     * Runs {@code driver} to its end and returns everything it printed.
     *
     * @param tmp     where its home folder and its output go
     * @param extra   module JARs to add to the host's
     * @param options JVM options, such as the modules to add
     */
    static String run(Class<?> driver, Path tmp, List<Path> extra, List<String> options, Path argument)
            throws IOException, InterruptedException {
        List<Path> modulePath = new ArrayList<>(List.of(hostJar()));
        modulePath.addAll(extra);
        modulePath.addAll(hostDependencies());
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Duser.home=" + Files.createDirectories(tmp.resolve("home")),
                "--patch-module", HostInternalsCheck.HOST_MODULE + "=" + required(HOST_PATCH),
                "--module-path", String.join(File.pathSeparator, modulePath.stream().map(Path::toString).toList())));
        command.addAll(options);
        command.addAll(List.of("--module", HostInternalsCheck.HOST_MODULE + "/" + driver.getName(),
                argument.toString()));
        Path output = tmp.resolve("host-output.txt");
        Process host = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile()).start();
        boolean exited = host.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        if (!exited) {
            host.destroyForcibly();
        }
        String text = Files.readString(output, StandardCharsets.UTF_8);
        assertTrue(exited, () -> "the host did not exit: " + text);
        assertEquals(0, host.exitValue(), () -> "the host failed: " + text);
        return text;
    }

    private static String required(String property) {
        String value = System.getProperty(property);
        assertNotNull(value, property + " is set by the Gradle test task; run this test through it");
        return value;
    }
}
