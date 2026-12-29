package com.botwithus.bot.core.util;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What strict checking ({@code -Dbotwithus.native.verify=enforce}) refuses. The library is
 * a text file, because nothing is loaded here. That each loader makes this check before it
 * loads is covered by {@code HostWithoutLibraryTest} and {@code WorldWalkerLibraryTest}.
 */
class NativeCacheIntegrityTest {

    private static final String VERIFY_PROPERTY = "botwithus.native.verify";
    private static final byte[] NOT_UTF_8 = {(byte) 0xFF, (byte) 0xFE};

    @TempDir
    Path dir;

    private final String previousMode = System.getProperty(VERIFY_PROPERTY);
    private Path library;
    private Path digest;

    @BeforeEach
    void setUp() throws IOException {
        System.setProperty(VERIFY_PROPERTY, "enforce");
        library = Files.writeString(dir.resolve("some.dll"), "not a library");
        digest = dir.resolve("some.dll.sha256");
    }

    @AfterEach
    void tearDown() {
        if (previousMode == null) {
            System.clearProperty(VERIFY_PROPERTY);
        } else {
            System.setProperty(VERIFY_PROPERTY, previousMode);
        }
    }

    @Test
    void aRightDigest_isAccepted() throws Exception {
        Files.writeString(digest, sha256(library));

        assertEquals(library.toRealPath(), NativeCache.verifyIntegrity(library));
    }

    @Test
    void aRightDigestFollowedByTheFileName_isAccepted() throws Exception {
        Files.writeString(digest, sha256(library) + "  some.dll\n");

        assertEquals(library.toRealPath(), NativeCache.verifyIntegrity(library));
    }

    @Test
    void aMissingDigest_isRefused() {
        assertRefused("no integrity digest");
    }

    @Test
    void aWrongDigest_isRefused() throws Exception {
        Files.writeString(digest, sha256(library));
        Files.writeString(library, "changed since");

        assertRefused("SHA-256 integrity check failed for");
    }

    @Test
    void aMalformedDigest_isRefused() throws IOException {
        Files.writeString(digest, "not a digest");

        assertRefused("malformed integrity digest for");
    }

    @Test
    void anUnreadableDigest_isRefused() throws IOException {
        Files.write(digest, NOT_UTF_8);

        IllegalStateException refusal = assertRefused("integrity check error for");
        assertInstanceOf(CharacterCodingException.class, refusal.getCause());
    }

    @Test
    void aLibraryThatIsNotThere_isRefused() throws IOException {
        Files.delete(library);

        assertRefused("cannot canonicalize native library path");
    }

    private IllegalStateException assertRefused(String reason) {
        IllegalStateException refusal = assertThrows(IllegalStateException.class,
                () -> NativeCache.verifyIntegrity(library));
        assertTrue(refusal.getMessage().startsWith(reason), refusal::getMessage);
        return refusal;
    }

    private static String sha256(Path file) throws IOException, NoSuchAlgorithmException {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
    }
}
