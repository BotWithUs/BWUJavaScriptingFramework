package com.botwithus.bot.core.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/** What is said about a library that does not load. Windows' answers are made up here. */
class LibraryFaultTest {

    private static final int MODULE_NOT_FOUND = 126;
    private static final LibraryProbe NOT_ASKED = library -> fail("the file was given to Windows: " + library);

    @TempDir
    Path dir;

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
        assertContains(new LibraryFault(NOT_ASKED).explain(write(new byte[0])), "empty (0 bytes)", "Delete it");
    }

    @Test
    void aFileThatIsNoLibrary() throws IOException {
        assertContains(new LibraryFault(NOT_ASKED).explain(write("<html>not found</html>".getBytes())),
                "not a Windows library", "Delete it");
    }

    @Test
    void halfAFile() throws IOException {
        byte[] whole = TestLibrary.of(PeImage.MACHINE_X64, "KERNEL32.dll");
        int half = TestLibrary.BYTES - 100;

        assertContains(new LibraryFault(NOT_ASKED).explain(write(Arrays.copyOf(whole, half))),
                "incomplete", "has " + half + " bytes", "at least " + TestLibrary.BYTES, "Delete it");
    }

    @ParameterizedTest
    @CsvSource({"0x014C, 32-bit (x86)", "0xAA64, ARM64", "0x0200, another processor (0x200)"})
    void aLibraryForAnotherProcessor(String machine, String name) throws IOException {
        assertContains(new LibraryFault(NOT_ASKED).explain(write(TestLibrary.of(Integer.decode(machine)))),
                "built for " + name, "64-bit (x64)");
    }

    @Test
    void aFileThatCannotBeRead() {
        assertContains(new LibraryFault(NOT_ASKED).explain(dir), "cannot be read");
    }

    @Test
    void aMissingRuntimeLibrary_isNamedAloneWithWhatToInstall() throws IOException {
        Path file = write(TestLibrary.of(PeImage.MACHINE_X64, "KERNEL32.dll", "MSVCP140_ATOMIC_WAIT.dll"));
        Map<String, Integer> answers = Map.of("KERNEL32.dll", LibraryProbe.LOADED);

        String reason = new LibraryFault(name -> answers.getOrDefault(name, MODULE_NOT_FOUND)).explain(file);

        assertContains(reason, "it needs MSVCP140_ATOMIC_WAIT.dll, which", "Visual C++ Redistributable (x64)");
        assertFalse(reason.contains("KERNEL32"), reason);
    }

    @Test
    void aMissingLibraryThatIsNotTheRuntime_isNamedWithoutTheRuntimeAdvice() throws IOException {
        Path file = write(TestLibrary.of(PeImage.MACHINE_X64, "other.dll"));

        String reason = new LibraryFault(name -> MODULE_NOT_FOUND).explain(file);

        assertContains(reason, "it needs other.dll, which");
        assertFalse(reason.contains("Redistributable"), reason);
    }

    @ParameterizedTest
    @CsvSource({
            "0, loaded when tried a second time",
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

        assertContains(new LibraryFault(name -> error).explain(file), expected);
    }

    @Test
    void aFolderJavaCannotNameToWindows() throws IOException {
        Path folder = Files.createDirectories(dir.resolve("\u4e2d\u6587"));
        Path file = Files.write(folder.resolve("a.dll"), TestLibrary.of(PeImage.MACHINE_X64));

        assertContains(new LibraryFault(name -> LibraryProbe.LOADED).explain(file), "the file is fine",
                "folder's name");
    }

    @Test
    void aChecksum_isMentionedOnlyWhenItDoesNotMatch() throws IOException, NoSuchAlgorithmException {
        Path file = write(TestLibrary.of(PeImage.MACHINE_X64));
        Path sidecar = dir.resolve("a.dll.sha256");
        LibraryFault fault = new LibraryFault(name -> MODULE_NOT_FOUND);
        assertFalse(fault.explain(file).contains("checksum"));

        Files.writeString(sidecar, "00".repeat(32));
        assertContains(fault.explain(file), "Windows error 126", "does not match its checksum");

        Files.writeString(sidecar, sha256(file).toUpperCase(Locale.ROOT) + "  a.dll\n");
        assertFalse(fault.explain(file).contains("checksum"));
    }

    @Test
    void theHeaders_giveTheProcessorTheLengthAndTheImports() {
        assertEquals(Optional.of(new PeImage(PeImage.MACHINE_X64, TestLibrary.BYTES, List.of("a.dll", "b.dll"))),
                PeImage.parse(TestLibrary.of(PeImage.MACHINE_X64, "a.dll", "b.dll")));
        assertEquals(List.of("c.dll"),
                PeImage.parse(TestLibrary.of(PeImage.MACHINE_X86, "c.dll")).orElseThrow().imports());
    }

    /** No length of a file cut short may throw: each is either no library or an incomplete one. */
    @Test
    void anyCutOffFile_isReadWithoutFailing() {
        byte[] whole = TestLibrary.of(PeImage.MACHINE_X64, "a.dll");
        for (int length = 0; length < whole.length; length++) {
            byte[] cut = Arrays.copyOf(whole, length);
            assertTrue(PeImage.parse(cut).map(image -> image.minimumBytes() > cut.length).orElse(true),
                    "read as whole at " + length + " bytes");
        }
    }
}
