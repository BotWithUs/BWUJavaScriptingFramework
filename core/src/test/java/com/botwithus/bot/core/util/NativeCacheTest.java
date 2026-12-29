package com.botwithus.bot.core.util;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Where native files are looked for when an override is not a valid path. Nothing is loaded. */
class NativeCacheTest {

    private static final String DLL_PROPERTY = "nxtcache.dll";
    private static final String GAMEVAL_PROPERTY = "botwithus.gameval";
    private static final String WALKER_DLL_PROPERTY = "worldwalker.dll";
    private static final String WALKER_ARTIFACT_PROPERTY = "worldwalker.artifact";
    private static final String TELEPORTS_PROPERTY = "worldwalker.teleports";
    private static final String HOME_PROPERTY = "user.home";
    /** Not a valid path on any platform; a stray quote is one only on Windows. */
    private static final String MALFORMED = "native\0file";

    @TempDir
    Path home;

    private final Map<String, String> previousProperties = new HashMap<>();
    private Path nativeDir;

    @BeforeEach
    void setUp() throws IOException {
        for (String property : List.of(DLL_PROPERTY, GAMEVAL_PROPERTY, WALKER_DLL_PROPERTY,
                WALKER_ARTIFACT_PROPERTY, TELEPORTS_PROPERTY, HOME_PROPERTY)) {
            previousProperties.put(property, System.getProperty(property));
        }
        System.setProperty(HOME_PROPERTY, home.toString());
        nativeDir = new NativeCache().ensureExists();
    }

    @AfterEach
    void tearDown() {
        previousProperties.forEach((property, value) -> {
            if (value == null) {
                System.clearProperty(property);
            } else {
                System.setProperty(property, value);
            }
        });
    }

    @Test
    void aMalformedDllOverride_isPassedOverLikeOneThatNamesNoFile() throws IOException {
        System.setProperty(DLL_PROPERTY, MALFORMED);
        assertEquals(Optional.empty(), NativeCache.locateNxtCacheDll());

        Path deployed = Files.createFile(nativeDir.resolve(NativeCache.NXTCACHE_DLL_NAME));

        assertEquals(Optional.of(deployed), NativeCache.locateNxtCacheDll());
    }

    @Test
    void aMalformedGamevalOverride_isPassedOverLikeOneThatNamesNoFile() throws IOException {
        System.setProperty(GAMEVAL_PROPERTY, MALFORMED);
        assertEquals(Optional.empty(), NativeCache.locateGamevalDb());

        Path deployed = Files.createFile(nativeDir.resolve(NativeCache.GAMEVAL_DB_NAME));

        assertEquals(Optional.of(deployed), NativeCache.locateGamevalDb());
    }

    @Test
    void aMalformedWalkerDllOverride_isPassedOverLikeOneThatNamesNoFile() throws IOException {
        System.setProperty(WALKER_DLL_PROPERTY, MALFORMED);
        assertEquals(Optional.empty(), NativeCache.locateWorldWalkerDll());

        Path deployed = Files.createFile(nativeDir.resolve(NativeCache.WORLDWALKER_DLL_NAME));

        assertEquals(Optional.of(deployed), NativeCache.locateWorldWalkerDll());
    }

    @Test
    void aMalformedWalkerArtifactOverride_isPassedOverLikeOneThatNamesNoFile() throws IOException {
        System.setProperty(WALKER_ARTIFACT_PROPERTY, MALFORMED);
        assertEquals(Optional.empty(), NativeCache.locateWorldWalkerArtifact());

        Path deployed = Files.createFile(nativeDir.resolve(NativeCache.WORLDWALKER_ARTIFACT_NAME));

        assertEquals(Optional.of(deployed), NativeCache.locateWorldWalkerArtifact());
    }

    @Test
    void aMalformedTeleportsOverride_isPassedOverLikeOneThatNamesNoDirectory() throws IOException {
        System.setProperty(TELEPORTS_PROPERTY, MALFORMED);
        assertEquals(nativeDir, NativeCache.locateTeleportsDir());

        System.setProperty(TELEPORTS_PROPERTY, Files.createFile(home.resolve("file")).toString());
        assertEquals(nativeDir, NativeCache.locateTeleportsDir());
    }

    @Test
    void aTeleportsOverrideThatNamesADirectory_wins() throws IOException {
        Path named = Files.createDirectory(home.resolve("teleports"));
        System.setProperty(TELEPORTS_PROPERTY, named.toString());

        assertEquals(named, NativeCache.locateTeleportsDir());
    }

    @Test
    void anOverrideThatNamesAFile_wins() throws IOException {
        Files.createFile(nativeDir.resolve(NativeCache.NXTCACHE_DLL_NAME));
        Files.createFile(nativeDir.resolve(NativeCache.GAMEVAL_DB_NAME));
        Files.createFile(nativeDir.resolve(NativeCache.WORLDWALKER_DLL_NAME));
        Files.createFile(nativeDir.resolve(NativeCache.WORLDWALKER_ARTIFACT_NAME));
        Path named = Files.createFile(home.resolve("named"));
        System.setProperty(DLL_PROPERTY, named.toString());
        System.setProperty(GAMEVAL_PROPERTY, named.toString());
        System.setProperty(WALKER_DLL_PROPERTY, named.toString());
        System.setProperty(WALKER_ARTIFACT_PROPERTY, named.toString());

        assertEquals(Optional.of(named), NativeCache.locateNxtCacheDll());
        assertEquals(Optional.of(named), NativeCache.locateGamevalDb());
        assertEquals(Optional.of(named), NativeCache.locateWorldWalkerDll());
        assertEquals(Optional.of(named), NativeCache.locateWorldWalkerArtifact());
    }
}
