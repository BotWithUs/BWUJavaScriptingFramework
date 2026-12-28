package com.botwithus.bot.core.cache;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NxtCacheLibraryMessagesTest {

    @TempDir
    Path dir;

    @Test
    void aMissingDll_namesEveryPathTheLikelyReasonsAndTheNextStep() {
        Path first = dir.resolve("a/NXTCache.dll");
        Path second = dir.resolve("b/NXTCache.dll");

        assertEquals("NXTCache.dll was not found. Looked for " + first + " and " + second + ". Either it has "
                        + "not been downloaded yet, or antivirus removed it. Start the BotWithUs launcher and let it "
                        + "finish downloading, then restart the host. If the file goes missing again, allow that "
                        + "folder in your antivirus.",
                NxtCacheLibrary.notFound("", List.of(first, second)));
    }

    @Test
    void anIgnoredOverride_isNamed() {
        String absent = dir.resolve("absent.dll").toString();

        String reason = NxtCacheLibrary.notFound(absent, List.of(dir));

        assertTrue(reason.contains("-Dnxtcache.dll=" + absent + " names no file either."), reason);
    }

    @Test
    void aDllNamedByTheOverride_saysSoAndAnyOtherDoesNot() throws IOException {
        Path named = Files.createFile(dir.resolve("named.dll"));

        assertTrue(NxtCacheLibrary.doesNotLoad(named, "it is bad.", named.toString())
                .contains("the file -Dnxtcache.dll names"));
        for (String override : List.of("", dir.resolve("absent.dll").toString(), "bad\0path")) {
            String reason = NxtCacheLibrary.doesNotLoad(named, "it is bad.", override);
            assertFalse(reason.contains("-Dnxtcache.dll"), reason);
            assertEquals("Cannot open library: " + named + ": it is bad.", reason);
        }
    }
}
