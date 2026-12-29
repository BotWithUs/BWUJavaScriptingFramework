package com.botwithus.bot.core.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/** What is said about a library that does not load. Windows' answers are made up here. */
class LibraryFaultTest {

    private static final int MODULE_NOT_FOUND = 126;
    private static final int MANY_IMPORTS = 100_000;
    private static final int ENDLESS_NAME = 2_000_000;
    private static final LibraryProbe NOT_ASKED = library -> fail("the file was given to Windows: " + library);

    @TempDir
    Path dir;

    private static LibraryFault fault(LibraryProbe probe) {
        return new LibraryFault(probe, StandardCharsets.UTF_8);
    }

    private Path write(byte[] bytes) throws IOException {
        return Files.write(dir.resolve("a.dll"), bytes);
    }

    private static String sha256(Path file) throws IOException, NoSuchAlgorithmException {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
    }

    private static void assertContains(String text, String... parts) {
        for (String part : parts) {
            assertTrue(text.contains(part), () -> "no \"" + part + "\" in: " + text);
        }
    }

    @Test
    void anEmptyFile() throws IOException {
        assertContains(fault(NOT_ASKED).explain(write(new byte[0])), "empty (0 bytes)", "Delete it");
    }

    @Test
    void aFileThatIsNoLibrary() throws IOException {
        assertContains(fault(NOT_ASKED).explain(write("<html>not found</html>".getBytes())),
                "not a Windows library", "Delete it");
    }

    @Test
    void halfAFile() throws IOException {
        byte[] whole = TestLibrary.of(PeImage.MACHINE_X64, "KERNEL32.dll");
        int half = TestLibrary.BYTES - 100;

        assertContains(fault(NOT_ASKED).explain(write(Arrays.copyOf(whole, half))),
                "incomplete", "has " + half + " bytes", "at least " + TestLibrary.BYTES, "Delete it");
    }

    @ParameterizedTest
    @CsvSource({"0x014C, 32-bit (x86)", "0xAA64, ARM64", "0x0200, another processor (0x200)"})
    void aLibraryForAnotherProcessor(String machine, String name) throws IOException {
        assertContains(fault(NOT_ASKED).explain(write(TestLibrary.of(Integer.decode(machine)))),
                "built for " + name, "64-bit (x64)");
    }

    @Test
    void aFileThatCannotBeRead() {
        assertContains(fault(NOT_ASKED).explain(dir), "cannot be read");
    }

    @Test
    void aMissingRuntimeLibrary_isNamedAloneWithWhatToInstall() throws IOException {
        Path file = write(TestLibrary.of(PeImage.MACHINE_X64, "KERNEL32.dll", "MSVCP140_ATOMIC_WAIT.dll"));
        Map<String, Integer> answers = Map.of("KERNEL32.dll", LibraryProbe.LOADED);

        String reason = fault(name -> answers.getOrDefault(name, MODULE_NOT_FOUND)).explain(file);

        assertContains(reason, "it needs MSVCP140_ATOMIC_WAIT.dll, which", "Visual C++ Redistributable (x64)");
        assertFalse(reason.contains("KERNEL32"), reason);
    }

    @Test
    void aMissingLibraryThatIsNotTheRuntime_isNamedWithoutTheRuntimeAdvice() throws IOException {
        Path file = write(TestLibrary.of(PeImage.MACHINE_X64, "other.dll"));

        String reason = fault(name -> MODULE_NOT_FOUND).explain(file);

        assertContains(reason, "it needs other.dll, which");
        assertFalse(reason.contains("Redistributable"), reason);
    }

    @ParameterizedTest
    @CsvSource({
            "0, whatever stopped it has passed. Restart the host.",
            "5, denied access",
            "127, too old",
            "193, is damaged",
            "225, antivirus blocked it",
            "577, security setting",
            "4551, Smart App Control",
            "1114, failed to start",
            "87, error 87",
            "-1, loads only on Windows"})
    void eachAnswerFromWindows(int error, String expected) throws IOException {
        Path file = write(TestLibrary.of(PeImage.MACHINE_X64));

        assertContains(fault(name -> error).explain(file), expected);
    }

    /** The runtime's own copy of a library is used before an installed one, so installing one cannot help. */
    @ParameterizedTest
    @ValueSource(ints = {127, 1114})
    void anOldRuntimeLibrary_isForTheLauncherToUpdate(int error) throws IOException {
        String reason = fault(name -> error).explain(write(TestLibrary.of(PeImage.MACHINE_X64)));

        assertContains(reason, "Start the BotWithUs launcher and let it update");
        assertFalse(reason.contains("Redistributable"), reason);
    }

    /** The second time it loads. Its path is the cause only when Java's character set for paths lacks a letter. */
    @ParameterizedTest
    @CsvSource({
            "windows-1252, Jos\u00e9, false",
            "windows-1252, \u4e2d\u6587, true",
            "windows-1251, Jos\u00e9, true",
            "UTF-8, \u4e2d\u6587, false"})
    void aFolderName_isTheReasonOnlyWhenJavaCannotPassItOn(String charset, String name, boolean isTheReason) {
        // Only the path's text matters here, so the file is one whose folder need not exist on this system.
        byte[] file = TestLibrary.of(PeImage.MACHINE_X64);
        LibraryFault fault = new LibraryFault(library -> LibraryProbe.LOADED, Charset.forName(charset));

        String reason = fault.explain(Path.of(name, "a.dll"), file);

        assertEquals(isTheReason, reason.contains("its path has characters"), reason);
        assertEquals(!isTheReason, reason.contains("whatever stopped it has passed. Restart the host."), reason);
    }

    /** Without a limit each entry would copy the whole text: gigabytes from this small file. */
    @Test
    void anEndlessImportName_isNotCopied() throws IOException {
        byte[] file = TestLibrary.withRepeatedImport(MANY_IMPORTS, "x".repeat(ENDLESS_NAME));

        assertEquals(List.of(), PeImage.imports(file));
        assertContains(fault(name -> MODULE_NOT_FOUND).explain(write(file)), "a library it needs is missing");
    }

    @Test
    void anEndlessImportTable_isNotFollowed() throws IOException {
        AtomicInteger asked = new AtomicInteger();
        byte[] file = TestLibrary.withRepeatedImport(MANY_IMPORTS, "a.dll");

        fault(name -> {
            asked.incrementAndGet();
            return MODULE_NOT_FOUND;
        }).explain(write(file));

        assertEquals(1, asked.get(), "only the file itself is given to Windows");
    }

    @Test
    void eachImportLimit_isReadUpToAndNotPast() {
        String longest = "y".repeat(PeImage.MAX_NAME_BYTES);

        assertEquals(List.of(longest), PeImage.imports(TestLibrary.withRepeatedImport(1, longest)));
        assertEquals(List.of(), PeImage.imports(TestLibrary.withRepeatedImport(1, longest + "y")));
        assertEquals(PeImage.MAX_IMPORTS,
                PeImage.imports(TestLibrary.withRepeatedImport(PeImage.MAX_IMPORTS, "a.dll")).size());
        assertEquals(List.of(),
                PeImage.imports(TestLibrary.withRepeatedImport(PeImage.MAX_IMPORTS + 1, "a.dll")));
    }

    @Test
    void aChecksum_isMentionedOnlyWhenItDoesNotMatch() throws IOException, NoSuchAlgorithmException {
        Path file = write(TestLibrary.of(PeImage.MACHINE_X64));
        Path sidecar = dir.resolve("a.dll.sha256");
        LibraryFault fault = fault(name -> MODULE_NOT_FOUND);
        assertFalse(fault.explain(file).contains("checksum"));

        Files.writeString(sidecar, "00".repeat(32));
        assertContains(fault.explain(file), "Windows error 126", "does not match its checksum");

        Files.writeString(sidecar, sha256(file).toUpperCase(Locale.ROOT) + "  a.dll\n");
        assertFalse(fault.explain(file).contains("checksum"));
    }

    @Test
    void theHeaders_giveTheProcessorTheLengthAndTheImports() {
        byte[] file = TestLibrary.of(PeImage.MACHINE_X64, "a.dll", "b.dll");

        assertEquals(Optional.of(new PeImage(PeImage.MACHINE_X64, TestLibrary.BYTES)), PeImage.parse(file));
        assertEquals(List.of("a.dll", "b.dll"), PeImage.imports(file));
        assertEquals(List.of("c.dll"), PeImage.imports(TestLibrary.of(PeImage.MACHINE_X86, "c.dll")));
    }

    /** No length of a file cut short may throw: each is either no library or an incomplete one. */
    @Test
    void anyCutOffFile_isReadWithoutFailing() {
        byte[] whole = TestLibrary.of(PeImage.MACHINE_X64, "a.dll");
        for (int length = 0; length < whole.length; length++) {
            byte[] cut = Arrays.copyOf(whole, length);
            PeImage.imports(cut);
            assertTrue(PeImage.parse(cut).map(image -> image.minimumBytes() > cut.length).orElse(true),
                    "read as whole at " + length + " bytes");
        }
    }
}
