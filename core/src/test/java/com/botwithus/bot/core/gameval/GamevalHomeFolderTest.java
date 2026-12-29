package com.botwithus.bot.core.gameval;

import com.botwithus.bot.api.gameval.GamevalIndex;
import com.botwithus.bot.api.gameval.GamevalType;
import com.botwithus.bot.core.cache.CacheSource;
import com.botwithus.bot.core.util.NativeCache;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * The gameval index as a host opens it when {@code user.home} is not the profile the
 * launcher installed into: the shipped index is read from there, and a local build is
 * written under {@code user.home} only.
 */
class GamevalHomeFolderTest {

    private static final int SHIPPED = 1;
    private static final int BUILT = 2;
    private static final int LIVE_VERSION = 7;
    private static final Duration BUILD_LIMIT = Duration.ofSeconds(20);
    private static final long POLL_MILLIS = 20;

    private final String userHome = System.getProperty("user.home");
    private final String javaHome = System.getProperty("java.home");

    @TempDir
    Path dir;

    private Path home;
    private Path installed;

    @BeforeEach
    void setUp() throws IOException {
        home = dir.resolve("home/.botwithus/native");
        installed = Files.createDirectories(dir.resolve("profile/.botwithus/native"));
        GamevalFixtures.writeDb(installed.resolve(NativeCache.GAMEVAL_DB_NAME), Optional.empty(), SHIPPED);
        System.setProperty("user.home", dir.resolve("home").toString());
        System.setProperty("java.home", installed.resolve("runtime").toString());
    }

    @AfterEach
    void tearDown() {
        System.setProperty("user.home", userHome);
        System.setProperty("java.home", javaHome);
    }

    private static OptionalInt marker(GamevalIndex index) {
        return index.id(GamevalType.ITEM, GamevalFixtures.MARKER_NAME);
    }

    @Test
    void bothHosts_readTheShippedIndexBesideTheRuntime() {
        GamevalSourceOpener noCache = () -> new GamevalSourceOpener.Opening.Unavailable("no cache in this test");
        try (GamevalIndex single = HostGamevals.reading(noCache).open();
             GamevalIndexes many = GamevalIndexes.forHost(pid -> new CacheSource.Unavailable("no cache", false))) {
            assertEquals(OptionalInt.of(SHIPPED), marker(single));
            assertEquals(OptionalInt.of(SHIPPED), marker(many.forClient(1)));
        }
    }

    @Test
    void aLocalBuild_isWrittenUnderTheHomeFolderOnly() throws IOException {
        GamevalSourceOpener opener = () -> new GamevalSourceOpener.Opening.Opened(
                GamevalFixtures.FakeSource.probing(LIVE_VERSION, BUILT));
        try (GamevalIndex index = HostGamevals.reading(opener).open()) {
            assertTimeoutPreemptively(BUILD_LIMIT, () -> {
                while (!marker(index).equals(OptionalInt.of(BUILT))) {
                    Thread.sleep(POLL_MILLIS);
                }
            });
        }
        assertEquals(List.of(installed.resolve(NativeCache.GAMEVAL_DB_NAME)), entries(installed));
        assertEquals(List.of(home.resolve(LocalGamevalStore.DIR_NAME)), entries(home));
    }

    private static List<Path> entries(Path folder) throws IOException {
        try (Stream<Path> files = Files.list(folder)) {
            return files.toList();
        }
    }
}
