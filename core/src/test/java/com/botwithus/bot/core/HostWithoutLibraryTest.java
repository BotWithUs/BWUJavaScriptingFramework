package com.botwithus.bot.core;

import com.botwithus.bot.core.cache.GameCacheCandidates;
import com.botwithus.bot.core.util.NativeCache;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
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
 * What the single-client entry point does with a good cache and no usable
 * {@code NXTCache.dll}, or for a beta client with no cache, wired as it ships. The client
 * is a real process running from a made-up install, so its cache is found only through the pid.
 *
 * <p>Each case has a JVM of its own. {@code NXTCache} loads the DLL when its class is
 * initialised, which a JVM tries once, so a failure in the test JVM would break every
 * later test there that uses a real DLL.</p>
 */
class HostWithoutLibraryTest {

    private static final long TIMEOUT_SECONDS = 60;
    private static final long POLL_MILLIS = 50;
    private static final String NAMES = "gameval: reading the shipped index; NXTCache.dll could not be loaded (";
    private static final String UNUSABLE = "NXTCache.dll could not be loaded, config-type lookups will throw";

    /** How a load that was tried and failed is reported. */
    private static final String LOAD_FAILED = "Cannot open library";

    @TempDir
    Path dir;

    private Path cache;
    private Path executable;
    private Process client;

    @BeforeEach
    void startAClientWithADamagedCache() throws IOException {
        cache = Files.createDirectories(dir.resolve(GameCacheCandidates.DEFAULT_GAME_NAME));
        Files.writeString(cache.resolve("js5-2.jcache"), "SQLite format 3\0");
        Files.createFile(cache.resolve("js5-19.jcache"));
        Path launcher = Files.createDirectories(dir.resolve("launcher"));
        Files.writeString(launcher.resolve(GameCacheCandidates.PREFERENCES_FILE), "cache_folder=" + dir);
        startClientIn(launcher);
    }

    private void startClientIn(Path directory) throws IOException {
        executable = Files.copy(shell(), directory.resolve(shell().getFileName()));
        // It waits on its input, so it cannot outlive this JVM.
        client = new ProcessBuilder(executable.toString()).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
    }

    private static Path shell() {
        return System.getProperty("os.name").startsWith("Windows")
                ? Path.of(System.getenv("SystemRoot"), "System32", "cmd.exe") : Path.of("/bin/sh");
    }

    @AfterEach
    void stopTheClient() throws IOException, InterruptedException {
        client.destroyForcibly().waitFor();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        while (!isExecutableDeleted(deadline)) {
            Thread.sleep(POLL_MILLIS);
        }
    }

    /** Windows can keep a program's file in use just after it ends, which would fail the folder's clean-up. */
    private boolean isExecutableDeleted(long deadline) throws IOException {
        try {
            Files.deleteIfExists(executable);
            return true;
        } catch (IOException e) {
            if (System.nanoTime() > deadline) {
                throw e;
            }
            return false;
        }
    }

    @Test
    void withNoDll_theHostCarriesOnAndSaysHowToSupplyIt() throws Exception {
        List<String> log = runHost("-Dnxtcache.dll=" + dir.resolve("absent.dll"));

        assertOneLine(log, "gameval: reading the shipped index; no NXTCache.dll is deployed");
        assertTheDamageIsReported(log);
        String unusable = assertOneLine(log, UNUSABLE);
        Path expected = dir.resolve("home/.botwithus/native").resolve(NativeCache.NXTCACHE_DLL_NAME);
        assertTrue(unusable.contains("NXTCache.dll was not found. Looked for " + expected + "."), unusable);
        assertTrue(unusable.contains("Start the BotWithUs launcher and let it finish downloading"), unusable);
        assertFalse(unusable.contains("java-rules"), unusable);
    }

    @Test
    void withADllThatDoesNotLoad_theHostCarriesOnAndNamesIt() throws Exception {
        Path notALibrary = Files.writeString(dir.resolve("text.dll"), "not a library");

        List<String> log = runHost("-Dnxtcache.dll=" + notALibrary);

        // The real path is logged; a temporary folder can be named by its short Windows form.
        assertOneLine(log, NAMES + LOAD_FAILED + ": " + notALibrary.toRealPath());
        assertTheDamageIsReported(log);
        String unusable = assertOneLine(log, UNUSABLE);
        assertTrue(unusable.contains(notALibrary.toRealPath().toString()), unusable);
        assertTrue(unusable.contains(LOAD_FAILED), unusable);
    }

    /** The file has no digest and is no library either, so trying to load it would fail in another way. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void withStrictChecking_aDllWithNoDigestIsRefusedBeforeItIsLoaded(boolean isInstalled) throws Exception {
        Path nativeDir = Files.createDirectories(dir.resolve("home/.botwithus/native"));
        Path dll = isInstalled ? nativeDir.resolve(NativeCache.NXTCACHE_DLL_NAME) : dir.resolve("text.dll");
        Files.writeString(dll, "not a library");
        String strict = "-Dbotwithus.native.verify=enforce";

        List<String> log = isInstalled ? runHost(strict) : runHost(strict, "-Dnxtcache.dll=" + dll);

        assertOneLine(log, NAMES + "no integrity digest " + dll.toRealPath());
        String unusable = assertOneLine(log, UNUSABLE);
        assertTrue(unusable.contains("no integrity digest " + dll.toRealPath()), unusable);
        assertFalse(String.join("\n", log).contains(LOAD_FAILED), "it was loaded");
    }

    /** By the second client the class has failed, and the JVM reports that in another way than the first time. */
    @Test
    void withASecondClient_bothLinesStillGiveTheReason() throws Exception {
        Path dll = Files.writeString(dir.resolve("text.dll"), "not a library");

        List<String> log = runHost(List.of(client.pid(), client.pid()),
                "-Dbotwithus.native.verify=enforce", "-Dnxtcache.dll=" + dll);

        String reason = "no integrity digest " + dll.toRealPath();
        for (String lead : List.of(NAMES, UNUSABLE)) {
            List<String> lines = log.stream().filter(line -> line.contains(lead)).toList();
            assertEquals(2, lines.size(), () -> String.join("\n", log));
            assertTrue(lines.stream().allMatch(line -> line.contains(reason)), () -> String.join("\n", lines));
        }
    }

    /** The beta client's folder is beside a live cache, which would be reported as damaged if it were opened. */
    @Test
    void aBetaClientWithNoCache_isToldWhyOnceAndReadsNoNames() throws Exception {
        stopTheClient();
        startClientIn(Files.createDirectories(dir.resolve("launcher").resolve("BETA")));

        List<String> log = runHost();

        List<String> shown = log.stream().filter(line -> !line.contains(" DEBUG ")).toList();
        assertEquals(2, shown.size(), () -> String.join("\n", log));
        String names = assertOneLine(shown, "gameval: reading no names; this is the beta client");
        assertTrue(names.contains(" INFO "), names);
        String reason = assertOneLine(shown, "this is the beta client and it has no game cache of its own");
        assertTrue(reason.contains(" WARN ") && reason.contains("-Dnxtcache.path="), reason);
        assertTrue(reason.contains(dir.resolve("RuneScape-BETA").toString()), reason);
    }

    private void assertTheDamageIsReported(List<String> log) {
        assertOneLine(log, "the game cache at " + cache + " has damaged files: js5-19.jcache is empty");
    }

    private static String assertOneLine(List<String> log, String text) {
        List<String> found = log.stream().filter(line -> line.contains(text)).toList();
        assertEquals(1, found.size(), () -> "lines with \"" + text + "\" in:\n" + String.join("\n", log));
        return found.getFirst();
    }

    private List<String> runHost(String... options) throws IOException, InterruptedException {
        return runHost(List.of(client.pid()), options);
    }

    /** What the host logs; it must end normally. Its home folder has only the DLL a test puts there. */
    private List<String> runHost(List<Long> pids, String... options) throws IOException, InterruptedException {
        Path output = dir.resolve("host.log");
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.addAll(List.of(options));
        command.addAll(List.of(
                "--enable-native-access=ALL-UNNAMED",
                "-Duser.home=" + Files.createDirectories(dir.resolve("home")),
                "-Dstdout.encoding=UTF-8",
                "-cp", System.getProperty("java.class.path"),
                HostWithoutLibrary.class.getName()));
        pids.forEach(pid -> command.add(Long.toString(pid)));
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.environment().remove("BOTWITHUS_GAMEVAL");
        Process host = builder.redirectErrorStream(true).redirectOutput(output.toFile()).start();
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
