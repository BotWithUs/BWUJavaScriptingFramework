package com.botwithus.bot.core.util;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

class NativeFoldersTest {

    private static final String A_FILE = "NXTCache.dll";

    @TempDir
    Path dir;

    private Path home;
    private Path installed;
    private NativeFolders folders;

    @BeforeEach
    void setUp() throws IOException {
        home = Files.createDirectories(dir.resolve("home/.botwithus/native"));
        installed = Files.createDirectories(dir.resolve("profile/.botwithus/native"));
        folders = new NativeFolders(home, installed.resolve("runtime"));
    }

    @Test
    void locate_inBothFolders_prefersTheHomeFolder() throws IOException {
        Files.createFile(installed.resolve(A_FILE));
        Path own = Files.createFile(home.resolve(A_FILE));

        assertEquals(Optional.of(own), folders.locate(A_FILE));
    }

    @Test
    void locate_onlyBesideTheRuntime_findsItThereForThatFileAlone() throws IOException {
        Path own = Files.createFile(home.resolve("other.dll"));
        Path fallback = Files.createFile(installed.resolve(A_FILE));

        assertEquals(Optional.of(fallback), folders.locate(A_FILE));
        assertEquals(Optional.of(own), folders.locate("other.dll"));
    }

    @Test
    void locate_nowhere_isEmptyAndNamesBothPaths() {
        assertEquals(Optional.empty(), folders.locate(A_FILE));
        assertEquals(List.of(home.resolve(A_FILE), installed.resolve(A_FILE)), folders.candidates(A_FILE));
        assertEquals(home.resolve(A_FILE), folders.locateOrHome(A_FILE));
    }

    @Test
    void aRuntimeTheLauncherDidNotInstall_addsNoFolder() throws IOException {
        Files.createFile(installed.resolve(A_FILE));

        for (String runtime : List.of("jdk-25", "native/runtime", ".botwithus/native/runtime/bin",
                "xbotwithus/native")) {
            NativeFolders others = new NativeFolders(home, dir.resolve("profile").resolve(runtime));
            assertEquals(List.of(home.resolve(A_FILE)), others.candidates(A_FILE), runtime);
        }
    }

    @Test
    void theUsualInstall_isSearchedOnce() {
        NativeFolders usual = new NativeFolders(installed, installed.resolve("runtime"));

        assertEquals(List.of(installed.resolve(A_FILE)), usual.candidates(A_FILE));
    }

    @Test
    void folderWithAny_takesTheFirstFolderHoldingOne() throws IOException {
        assertEquals(home, folders.folderWithAny("a.json", "b.json"));

        Files.createFile(installed.resolve("b.json"));
        assertEquals(installed, folders.folderWithAny("a.json", "b.json"));

        Files.createFile(home.resolve("a.json"));
        assertEquals(home, folders.folderWithAny("a.json", "b.json"));
    }
}
