package com.botwithus.bot.core.cache;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NxtCacheLibraryTest {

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

    @Test
    void aWrongVersion_isForTheLauncherToUpdateUnlessTheOverrideNamesIt() throws IOException {
        Path file = Files.createFile(dir.resolve("old.dll"));
        String start = file + " loaded, but it is not a version this host can use (it has no nxt_free).";

        assertEquals(start + " Start the BotWithUs launcher and let it update, then restart the host.",
                NxtCacheLibrary.wrongVersion(file, "nxt_free", ""));
        assertEquals(start + " This is the file -Dnxtcache.dll names; remove that setting to use the launcher's "
                        + "copy, then restart the host.",
                NxtCacheLibrary.wrongVersion(file, "nxt_free", file.toString()));
    }

    @Test
    void lookingForTheReason_mayFailInAnyWay() {
        assertEquals("fine", NxtCacheLibrary.faultOf(dir, file -> "fine"));
        for (Supplier<String> failing : List.<Supplier<String>>of(
                () -> {
                    throw new OutOfMemoryError("Java heap space");
                },
                () -> {
                    throw new IllegalStateException("broken");
                })) {
            String fault = NxtCacheLibrary.faultOf(dir, file -> failing.get());
            assertTrue(fault.startsWith("it does not load, and looking for the reason failed (java.lang."), fault);
        }
    }

    /** A binding missing from the list would be reported only as a class that failed to initialise. */
    @Test
    void theRequiredFunctions_areThoseNxtCacheBinds() throws IOException {
        List<String> bound = Pattern.compile("\\bdl\\(\"(\\w+)\"").matcher(nxtCacheSource()).results()
                .map(match -> match.group(1)).toList();

        assertEquals(bound, NxtCacheLibrary.REQUIRED);
    }

    /** A load of its own would take a DLL that strict checking refused, and still log the refusal. */
    @Test
    void nxtCache_loadsNoLibraryItself() throws IOException {
        assertFalse(nxtCacheSource().contains("libraryLookup("));
    }

    private static String nxtCacheSource() throws IOException {
        return Files.readString(Path.of(System.getProperty("botwithus.test.repoRoot"),
                "core/src/main/java/com/botwithus/bot/core/cache/NXTCache.java"));
    }
}
