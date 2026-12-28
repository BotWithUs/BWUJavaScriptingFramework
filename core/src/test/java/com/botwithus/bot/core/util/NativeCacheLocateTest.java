package com.botwithus.bot.core.util;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Every {@code locate} method: the override, then the home folder, then the launcher's runtime's folder. */
class NativeCacheLocateTest {

    private static final List<String> PROPERTIES = List.of("user.home", "java.home", "nxtcache.dll",
            "worldwalker.dll", "worldwalker.artifact", "worldwalker.teleports", "botwithus.gameval");

    private final Map<String, String> before = new TreeMap<>();

    @TempDir
    Path dir;

    private Path home;
    private Path installed;

    @BeforeEach
    void setUp() throws IOException {
        for (String property : PROPERTIES) {
            before.put(property, System.getProperty(property, ""));
            System.clearProperty(property);
        }
        home = Files.createDirectories(dir.resolve("home/.botwithus/native"));
        installed = Files.createDirectories(dir.resolve("profile/.botwithus/native"));
        System.setProperty("user.home", dir.resolve("home").toString());
        System.setProperty("java.home", installed.resolve("runtime").toString());
    }

    @AfterEach
    void tearDown() {
        before.forEach((property, value) -> {
            if (value.isEmpty()) {
                System.clearProperty(property);
            } else {
                System.setProperty(property, value);
            }
        });
    }

    private void assertOrder(String property, String filename, Supplier<Optional<Path>> locate) throws IOException {
        assertEquals(Optional.empty(), locate.get(), filename);
        Path beside = Files.createFile(installed.resolve(filename));
        assertEquals(Optional.of(beside), locate.get(), filename);
        Path own = Files.createFile(home.resolve(filename));
        assertEquals(Optional.of(own), locate.get(), filename);
        Path named = Files.createFile(dir.resolve(filename));
        System.setProperty(property, named.toString());
        assertEquals(Optional.of(named), locate.get(), filename);
    }

    @Test
    void everyFile_isLookedForInTheSameOrder() throws IOException {
        assertOrder("nxtcache.dll", NativeCache.NXTCACHE_DLL_NAME, NativeCache::locateNxtCacheDll);
        assertOrder("worldwalker.dll", NativeCache.WORLDWALKER_DLL_NAME, NativeCache::locateWorldWalkerDll);
        assertOrder("worldwalker.artifact", NativeCache.WORLDWALKER_ARTIFACT_NAME,
                NativeCache::locateWorldWalkerArtifact);
        assertOrder("botwithus.gameval", NativeCache.GAMEVAL_DB_NAME, NativeCache::locateGamevalDb);
    }

    @Test
    void theTeleportsFolder_isLookedForInTheSameOrder() throws IOException {
        assertEquals(home, NativeCache.locateTeleportsDir());
        Files.createFile(installed.resolve(NativeCache.WORLDWALKER_ITEM_TELEPORTS_NAME));
        assertEquals(installed, NativeCache.locateTeleportsDir());
        System.setProperty("worldwalker.teleports", dir.toString());
        assertEquals(dir, NativeCache.locateTeleportsDir());
    }
}
