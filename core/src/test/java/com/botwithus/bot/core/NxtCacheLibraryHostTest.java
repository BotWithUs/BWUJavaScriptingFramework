package com.botwithus.bot.core;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a real host says when {@code NXTCache.dll} is missing or broken, on a runtime laid
 * out as the launcher installs it and with {@code user.home} pointing somewhere else. The
 * startup log, the log for a second client and a script's error must all give the reason.
 *
 * <p>The broken libraries are made here, from the running JDK's and Windows' own.</p>
 */
class NxtCacheLibraryHostTest {

    private static final long TIMEOUT_SECONDS = 120;
    /** More than the heap that test gives the host. */
    private static final long HUGE_BYTES = 200L * 1024 * 1024;
    private static final String DLL = "NXTCache.dll";
    private static final String CHECKSUM = DLL + ".sha256";
    private static final String FAILED = "config-type lookups will throw";
    private static final String LOOKUP = HostOnARuntime.SCRIPT
            + "Config-type lookup requires NXTCache, and this host failed to open one. ";

    /** A runtime takes seconds to link, so the tests share one. Nothing is written into it. */
    @TempDir
    static Path profile;

    private static Path installed;

    @TempDir
    Path dir;

    private Path cache;

    @BeforeAll
    static void linkTheRuntime() throws IOException, InterruptedException {
        // The real path, because the JVM reports its own folder that way.
        installed = Files.createDirectories(profile.toRealPath().resolve(".botwithus/native"));
        run(List.of(Path.of(System.getProperty("java.home"), "bin", "jlink").toString(),
                "--add-modules", "java.se,jdk.unsupported", "--output", installed.resolve("runtime").toString()),
                profile.resolve("jlink.log"));
    }

    @BeforeEach
    void setUp() throws IOException {
        Files.deleteIfExists(installed.resolve(DLL));
        Files.deleteIfExists(installed.resolve(CHECKSUM));
        cache = Files.createDirectories(dir.resolve("cache"));
        Files.writeString(cache.resolve("js5-2.jcache"), "SQLite format 3\0");
    }

    @Test
    void noDll_namesBothFoldersAndTheIgnoredSetting() throws Exception {
        Path home = dir.resolve("home/.botwithus/native").resolve(DLL);
        Path absent = dir.resolve("absent.dll");

        assertReasonEverywhere(host("-Dnxtcache.dll=" + absent),
                "NXTCache.dll was not found. Looked for " + home + " and " + installed.resolve(DLL)
                        + ". -Dnxtcache.dll=" + absent + " names no file either.");
    }

    @Test
    void aDllBesideTheRuntime_isFoundWhenTheHomeFolderIsSomewhereElse() throws Exception {
        Path dll = Files.writeString(installed.resolve(DLL), "not a library");

        List<String> output = host();

        assertTrue(output.contains(HostOnARuntime.LOCATED + "Optional[" + dll + "]"), () -> String.join("\n", output));
        assertReasonEverywhere(output, "Cannot open library: " + dll + ": the file is damaged: it is not a Windows");
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void aMissingRuntimeLibrary_isNamed() throws Exception {
        String text = new String(Files.readAllBytes(runtimeLibrary()), StandardCharsets.ISO_8859_1);
        assertTrue(text.contains("VCRUNTIME140_1.dll"), "the JDK's library no longer needs the one this renames");
        Path dll = Files.writeString(installed.resolve(DLL),
                text.replace("VCRUNTIME140_1.dll", "VCRUNTIME140_9.dll"), StandardCharsets.ISO_8859_1);

        assertReasonEverywhere(host(), "Cannot open library: " + dll + ": it needs VCRUNTIME140_9.dll, which "
                + "Windows could not find or load on this PC. Install the Microsoft Visual C++ Redistributable");
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void halfADll_isCalledIncomplete() throws Exception {
        byte[] whole = Files.readAllBytes(runtimeLibrary());
        Path dll = Files.write(installed.resolve(DLL), Arrays.copyOf(whole, whole.length / 2));

        assertReasonEverywhere(host(), "Cannot open library: " + dll + ": the file is incomplete: it has "
                + whole.length / 2 + " bytes");
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void a32BitDll_isCalledThat() throws Exception {
        Path dll = Files.copy(windows("SysWOW64"), installed.resolve(DLL));

        assertReasonEverywhere(host(), "Cannot open library: " + dll + ": the file is built for 32-bit (x86)");
    }

    /** It loads, so it was really taken from beside the runtime; it just is not the library the host needs. */
    @Test
    @EnabledOnOs(OS.WINDOWS)
    void aDllWithoutTheFunctionsTheHostNeeds_isCalledTheWrongVersion() throws Exception {
        Path dll = Files.copy(windows("System32"), installed.resolve(DLL));

        String reason = dll + " loaded, but it is not a version this host can use (it has no nxt_cache_open_local).";
        List<String> output = host();
        assertReasonEverywhere(output, reason);
        assertFalse(String.join("\n", output).contains("[in thread"), "the JVM's own words are left in");
        assertReasonEverywhere(host("-Dnxtcache.dll=" + dll), reason + " This is the file -Dnxtcache.dll names;");
    }

    /** Finding out why runs out of memory, which must cost the host the reason and nothing else. */
    @Test
    void aFileTooBigToRead_doesNotStopTheHost() throws Exception {
        Path dll = installed.resolve(DLL);
        try (RandomAccessFile file = new RandomAccessFile(dll.toFile(), "rw")) {
            file.setLength(HUGE_BYTES);
        }

        assertReasonEverywhere(host("-Xmx64m"), "Cannot open library: " + dll
                + ": it does not load, and looking for the reason failed (java.lang.OutOfMemoryError");
    }

    /** The file is no library either, so if it were loaded that is what would be said. */
    @Test
    void strictChecking_refusesADllWithTheWrongChecksumBeforeLoadingIt() throws Exception {
        Path dll = Files.writeString(installed.resolve(DLL), "not a library");
        Files.writeString(installed.resolve(CHECKSUM), "00".repeat(32));

        assertReasonEverywhere(host("-Dbotwithus.native.verify=enforce"),
                "SHA-256 integrity check failed for " + dll);
    }

    /** The checksum is not text, and what went wrong with it is known only from the failure's cause. */
    @Test
    void strictChecking_saysWhyAChecksumCannotBeRead() throws Exception {
        Path dll = Files.writeString(installed.resolve(DLL), "not a library");
        Files.write(installed.resolve(CHECKSUM), new byte[] {(byte) 0xFF});

        assertReasonEverywhere(host("-Dbotwithus.native.verify=enforce"), "integrity check error for " + dll
                + " (java.nio.charset.MalformedInputException: Input length = 1)");
    }

    /** Windows allows no such name; elsewhere it only names no file. Either way the launcher's copy is used. */
    @Test
    void aSettingThatIsNotAValidPath_isIgnoredAndNamed() throws Exception {
        Path dll = Files.writeString(installed.resolve(DLL), "not a library");

        List<String> output = host("-Dnxtcache.dll=no|file.dll");

        assertReasonEverywhere(output, "Cannot open library: " + dll + ": the file is damaged");
        assertTrue(output.stream().anyMatch(line -> line.contains(
                "-Dnxtcache.dll=no|file.dll names no file, so it is ignored; using " + dll)),
                () -> String.join("\n", output));
    }

    private static Path runtimeLibrary() {
        return Path.of(System.getProperty("java.home"), "bin", "msvcp140.dll");
    }

    private static Path windows(String folder) {
        return Path.of(System.getenv("SystemRoot"), folder, "version.dll");
    }

    private static void assertReasonEverywhere(List<String> output, String reason) {
        assertEquals(2, output.stream().filter(line -> line.contains(FAILED) && line.contains(reason)).count(),
                () -> "log lines giving \"" + reason + "\" in:\n" + String.join("\n", output));
        assertEquals(1, output.stream().filter(line -> line.startsWith(LOOKUP + reason)).count(),
                () -> "lines with \"" + LOOKUP + reason + "\" in:\n" + String.join("\n", output));
        assertFalse(String.join("\n", output).contains("java-rules"), "an internal rule is named");
    }

    /** The host's output, on the linked runtime and with a home folder that has nothing in it. */
    private List<String> host(String... options) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of(
                installed.resolve("runtime/bin/java").toString(),
                "--enable-native-access=ALL-UNNAMED",
                "-Duser.home=" + Files.createDirectories(dir.resolve("home")),
                "-Dnxtcache.path=" + cache,
                "-Dstdout.encoding=UTF-8",
                "-cp", System.getProperty("java.class.path")));
        command.addAll(List.of(options));
        command.add(HostOnARuntime.class.getName());
        return run(command, dir.resolve("host.log"));
    }

    private static List<String> run(List<String> command, Path output) throws IOException, InterruptedException {
        ProcessBuilder builder = new ProcessBuilder(command);
        List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS").forEach(builder.environment()::remove);
        Process process = builder.redirectErrorStream(true).redirectOutput(output.toFile()).start();
        boolean isDone = process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        if (!isDone) {
            process.destroyForcibly().waitFor();
        }
        String log = Files.readString(output, StandardCharsets.UTF_8);
        assertTrue(isDone, () -> command.getFirst() + " did not end:\n" + log);
        assertEquals(0, process.exitValue(), () -> command.getFirst() + " failed:\n" + log);
        return log.lines().toList();
    }
}
