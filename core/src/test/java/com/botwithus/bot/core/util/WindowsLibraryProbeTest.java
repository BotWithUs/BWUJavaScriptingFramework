package com.botwithus.bot.core.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.SymbolLookup;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The answers of the real Windows. */
@EnabledOnOs(OS.WINDOWS)
class WindowsLibraryProbeTest {

    private static final int MODULE_NOT_FOUND = 126;
    private static final int BAD_IMAGE = 193;

    private final LibraryProbe probe = new WindowsLibraryProbe();

    @Test
    void errorLoading_answersForNamesAndPaths(@TempDir Path dir) throws IOException {
        Path text = Files.writeString(dir.resolve("text.dll"), "not a library");

        assertEquals(LibraryProbe.LOADED, probe.errorLoading("KERNEL32.dll"));
        assertEquals(MODULE_NOT_FOUND, probe.errorLoading("no-such-library-215.dll"));
        assertEquals(BAD_IMAGE, probe.errorLoading(text.toString()));
    }

    /** Java itself fails on such a folder, which is what makes this the reason to give. */
    @Test
    void aFolderOutsideTheSystemsCharacterSet_isTheReasonGiven(@TempDir Path dir) throws IOException {
        Path folder = Files.createDirectories(dir.resolve("\u4e2d\u6587"));
        Path library = Files.copy(Path.of(System.getenv("SystemRoot"), "System32", "version.dll"),
                folder.resolve("a.dll"));

        try (Arena arena = Arena.ofConfined()) {
            assertThrows(IllegalArgumentException.class, () -> SymbolLookup.libraryLookup(library, arena));
        }
        String reason = new LibraryFault(probe).explain(library);
        assertTrue(reason.contains("its folder's name has characters"), reason);
    }
}
