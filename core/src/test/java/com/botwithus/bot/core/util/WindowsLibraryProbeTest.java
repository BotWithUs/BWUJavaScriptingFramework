package com.botwithus.bot.core.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.SymbolLookup;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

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

    /**
     * What is said must match what Java does with that name on this PC, whichever character
     * set it uses. Between them the names give both answers on most.
     */
    @ParameterizedTest
    @ValueSource(strings = {"plain", "Jos\u00e9", "\u0416\u0436", "\u4e2d\u6587"})
    void aFolderName_isTheReasonExactlyWhenJavaCannotLoadFromIt(String name, @TempDir Path dir) throws IOException {
        Path folder = Files.createDirectories(dir.resolve(name));
        Path library = Files.copy(Path.of(System.getenv("SystemRoot"), "System32", "version.dll"),
                folder.resolve("a.dll"));

        boolean isLoadedByJava = isLoadedByJava(library);

        String reason = LibraryFault.forThisSystem().explain(library);
        assertEquals(!isLoadedByJava, reason.contains("its path has characters"), reason);
    }

    private static boolean isLoadedByJava(Path library) {
        try (Arena arena = Arena.ofConfined()) {
            SymbolLookup.libraryLookup(library, arena);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
