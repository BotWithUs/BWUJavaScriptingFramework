package com.botwithus.bot.core.cache;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Pins the precedence a shipped host resolves its cache source by, and the
 * predicate discovery gates on.
 *
 * <p>Every case injects its own property reader and candidate list, so nothing
 * here reads or mutates process-global state and the suite is order
 * independent. That is the reason {@link CacheSourceResolver} takes both as
 * constructor arguments rather than reading {@code System} directly.</p>
 */
class CacheSourceResolverTest {

    private static final Map<String, String> NO_PROPERTIES = Map.of();

    /** An id no real cache would use; only its name matters to the glob. */
    private static final String AN_INDEX_FILE = "js5-7.jcache";

    private static CacheSourceResolver resolver(List<Path> candidates, Map<String, String> properties) {
        UnaryOperator<String> reader = properties::get;
        return new CacheSourceResolver(candidates, reader);
    }

    /** Resolver whose running-client tier answers with {@code fromClient}. */
    private static CacheSourceResolver resolver(List<Path> candidates, Map<String, String> properties,
                                                Path fromClient) {
        UnaryOperator<String> reader = properties::get;
        return new CacheSourceResolver(candidates, reader, () -> Optional.ofNullable(fromClient)
                .map(directory -> new CacheSource.LocalDirectory(directory, false)));
    }

    // ------------------------------------------------------- The predicate

    @Test
    void aDirectoryHoldingAnIndexFileIsAGameCache(@TempDir Path dir) throws IOException {
        Files.createFile(dir.resolve(AN_INDEX_FILE));
        assertTrue(CacheSourceResolver.holdsGameCache(dir));
    }

    @Test
    void anEmptyDirectoryIsNotAGameCache(@TempDir Path dir) {
        assertFalse(CacheSourceResolver.holdsGameCache(dir),
                "existence alone must not qualify — the Jagex launcher creates this "
                        + "directory before any archive is downloaded");
    }

    @Test
    void aDirectoryOfOnlyClientSettingsIsNotAGameCache(@TempDir Path dir) throws IOException {
        Files.createFile(dir.resolve("GlobalSettings.jcache"));
        Files.createFile(dir.resolve("ObjCache.jcache"));
        Files.createFile(dir.resolve("ShaderManager.jcache"));
        assertFalse(CacheSourceResolver.holdsGameCache(dir),
                "these three sit beside the real cache and carry no decodable archive");
    }

    @Test
    void anAbsentDirectoryIsNotAGameCache(@TempDir Path dir) {
        assertFalse(CacheSourceResolver.holdsGameCache(dir.resolve("never-created")));
    }

    @Test
    void aFolderWhoseListingFailsPartWayIsNotAGameCache() throws IOException {
        assertFalse(CacheSourceResolver.holdsGameCache(FailingFolder.listing()));
    }

    // ------------------------------------------------------- The precedence

    @Test
    void thePathOverrideWinsOverAPopulatedCandidate(@TempDir Path dir) throws IOException {
        Files.createFile(dir.resolve(AN_INDEX_FILE));
        Path named = cacheDirectory(dir.resolve("somewhere-else"));

        CacheSource source = resolver(List.of(dir),
                Map.of(CacheSourceResolver.PATH_PROPERTY, named.toString())).resolve();

        assertEquals(new CacheSource.LocalDirectory(named, true), source,
                "the dev override must beat discovery, or a dev cannot point the host "
                        + "at a patched cache any more");
    }

    @Test
    void aBlankPathOverrideIsIgnored(@TempDir Path dir) throws IOException {
        Files.createFile(dir.resolve(AN_INDEX_FILE));

        CacheSource source = resolver(List.of(dir),
                Map.of(CacheSourceResolver.PATH_PROPERTY, "   ")).resolve();

        assertEquals(new CacheSource.LocalDirectory(dir, false), source);
    }

    @Test
    void theLiveSwitchIsRefusedEvenWithAPopulatedCandidate(@TempDir Path dir) throws IOException {
        Files.createFile(dir.resolve(AN_INDEX_FILE));

        CacheSource source = resolver(List.of(dir),
                Map.of(CacheSourceResolver.LIVE_PROPERTY, "true")).resolve();

        CacheSource.Unavailable refused = assertUnavailable(source);
        assertTrue(refused.isExplicit(), "the operator's own switch caused this");
        assertTrue(refused.reason().contains("-D" + CacheSourceResolver.LIVE_PROPERTY),
                "the refusal must name the property, so the operator knows what to remove: "
                        + refused.reason());
    }

    @Test
    void theLiveSwitchIsRefusedEvenWithAPathOverride(@TempDir Path dir) {
        CacheSource source = resolver(List.of(), Map.of(
                CacheSourceResolver.PATH_PROPERTY, dir.toString(),
                CacheSourceResolver.LIVE_PROPERTY, "true")).resolve();

        assertTrue(assertUnavailable(source).isExplicit(),
                "an operator asking for the network is told no, not quietly given a local cache");
    }

    @Test
    void aFalseLiveSwitchIsNotARefusal(@TempDir Path dir) throws IOException {
        Files.createFile(dir.resolve(AN_INDEX_FILE));

        CacheSource source = resolver(List.of(), Map.of(
                CacheSourceResolver.PATH_PROPERTY, dir.toString(),
                CacheSourceResolver.LIVE_PROPERTY, "false")).resolve();

        assertEquals(new CacheSource.LocalDirectory(dir, true), source);
    }

    @Test
    void aPopulatedCandidateIsDiscoveredWithNoPropertySet(@TempDir Path dir) throws IOException {
        Files.createFile(dir.resolve(AN_INDEX_FILE));

        CacheSource source = resolver(List.of(dir), NO_PROPERTIES).resolve();

        assertEquals(new CacheSource.LocalDirectory(dir, false), source,
                "this is the whole point: a shipped install with no -D flag");
    }

    @Test
    void discoveryTakesTheFirstCandidateThatHoldsACache(@TempDir Path dir) throws IOException {
        Path bare = Files.createDirectory(dir.resolve("bare"));
        Path populated = Files.createDirectory(dir.resolve("populated"));
        Files.createFile(populated.resolve(AN_INDEX_FILE));

        CacheSource source = resolver(List.of(dir.resolve("absent"), bare, populated), NO_PROPERTIES)
                .resolve();

        assertEquals(new CacheSource.LocalDirectory(populated, false), source);
    }

    // ------------------------------------------- An override that is no cache

    @Test
    void anOverrideThatDoesNotExistIsRefused(@TempDir Path dir) throws IOException {
        Path missing = dir.resolve("missing");
        assertOverrideRefused(dir, missing.toString(), missing + " does not exist");
    }

    @Test
    void anOverrideThatIsAFileIsRefused(@TempDir Path dir) throws IOException {
        Path file = Files.createFile(dir.resolve(AN_INDEX_FILE));
        assertOverrideRefused(dir, file.toString(), file + " is not a folder");
    }

    @Test
    void anEmptyOverrideIsRefused(@TempDir Path dir) throws IOException {
        Path empty = Files.createDirectory(dir.resolve("empty"));
        assertOverrideRefused(dir, empty.toString(), empty + " holds no js5-*.jcache file");
    }

    @Test
    void anOverrideHoldingOnlyClientSettingsIsRefused(@TempDir Path dir) throws IOException {
        Path settings = Files.createDirectory(dir.resolve("settings"));
        Files.createFile(settings.resolve("GlobalSettings.jcache"));
        assertOverrideRefused(dir, settings.toString(), settings + " holds no js5-*.jcache file");
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void anOverrideThatCannotBeListedIsRefused(@TempDir Path dir) throws IOException {
        Path locked = cacheDirectory(dir.resolve("locked"));
        AclFileAttributeView view = Files.getFileAttributeView(locked, AclFileAttributeView.class);
        List<AclEntry> original = view.getAcl();
        List<AclEntry> denied = new ArrayList<>(original);
        denied.addFirst(AclEntry.newBuilder().setType(AclEntryType.DENY).setPrincipal(view.getOwner())
                .setPermissions(AclEntryPermission.LIST_DIRECTORY).build());
        view.setAcl(denied);
        try {
            assertOverrideRefused(dir, locked.toString(), locked + " cannot be listed");
        } finally {
            view.setAcl(original);
        }
    }

    /** NUL is in no path on any platform; a stray quote is the likely slip on Windows. */
    @Test
    void anOverrideThatIsNotAPathIsRefused(@TempDir Path dir) throws IOException {
        String text = dir + "\0";
        String reason = assertThrows(InvalidPathException.class, () -> Path.of(text)).getReason();
        assertOverrideRefused(dir, text, text + " is not a valid path: " + reason);
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void anOverrideWithAStrayQuoteIsRefused(@TempDir Path dir) throws IOException {
        String text = "\"" + dir;
        assertOverrideRefused(dir, text, text + " is not a valid path");
    }

    @Test
    void aRelativeOverrideIsNamedByItsAbsolutePath(@TempDir Path dir) throws IOException {
        Path relative = Path.of("no-such-cache-folder");
        assertOverrideRefused(dir, relative.toString(), relative.toAbsolutePath() + " does not exist");
    }

    /**
     * Refused, naming the property and {@code problem}, although the running client and
     * a known location both have a good cache: a typo must never silently resolve to a
     * cache other than the one asked for.
     */
    private static void assertOverrideRefused(Path dir, String override, String problem) throws IOException {
        Path fromClient = cacheDirectory(dir.resolve("the-clients-own-cache"));
        Path candidate = cacheDirectory(dir.resolve("a-known-install-location"));

        CacheSource source = resolver(List.of(candidate),
                Map.of(CacheSourceResolver.PATH_PROPERTY, override), fromClient).resolve();

        CacheSource.Unavailable refused = assertUnavailable(source);
        assertTrue(refused.isExplicit(), "the operator's own setting caused this");
        String expected = "-D" + CacheSourceResolver.PATH_PROPERTY + "=" + problem;
        assertTrue(refused.reason().startsWith(expected), () -> expected + " <- " + refused.reason());
        assertTrue(refused.reason().endsWith(". Correct or remove it; no other cache is used in its place"),
                refused::reason);
    }

    // --------------------------------------------- The running-client tier

    @Test
    void theRunningClientBeatsAPopulatedCandidate(@TempDir Path dir) throws IOException {
        Path candidate = Files.createDirectory(dir.resolve("a-known-install-location"));
        Files.createFile(candidate.resolve(AN_INDEX_FILE));
        Path fromClient = Files.createDirectory(dir.resolve("where-the-client-actually-reads"));
        Files.createFile(fromClient.resolve(AN_INDEX_FILE));

        CacheSource source = resolver(List.of(candidate), NO_PROPERTIES, fromClient).resolve();

        assertEquals(new CacheSource.LocalDirectory(fromClient, false), source,
                "a user who relocated their cache has a populated cache at a location the "
                        + "candidate list also matches; the client's own answer is the only "
                        + "one that stays right, so it must win");
    }

    @Test
    void aRunningClientThatAnswersNothingFallsThroughToTheCandidates(@TempDir Path dir)
            throws IOException {
        Files.createFile(dir.resolve(AN_INDEX_FILE));

        CacheSource source = resolver(List.of(dir), NO_PROPERTIES, null).resolve();

        assertEquals(new CacheSource.LocalDirectory(dir, false), source,
                "the pid tier can be present but fruitless — an exited client, an "
                        + "unreadable exe path, a cache_folder naming a deleted directory — "
                        + "and the candidate list is what covers that failure");
    }

    @Test
    void thePathOverrideWinsOverTheRunningClient(@TempDir Path dir) throws IOException {
        Path fromClient = Files.createDirectory(dir.resolve("the-clients-own-cache"));
        Files.createFile(fromClient.resolve(AN_INDEX_FILE));
        Path named = cacheDirectory(dir.resolve("what-the-dev-asked-for"));

        CacheSource source = resolver(List.of(), Map.of(
                CacheSourceResolver.PATH_PROPERTY, named.toString()), fromClient).resolve();

        assertEquals(new CacheSource.LocalDirectory(named, true), source,
                "an explicit override still beats the authoritative answer — a dev "
                        + "pointing at a patched cache outranks the running client");
    }

    @Test
    void theLiveSwitchIsRefusedEvenWithARunningClientCache(@TempDir Path dir) throws IOException {
        Files.createFile(dir.resolve(AN_INDEX_FILE));

        CacheSource source = resolver(List.of(), Map.of(
                CacheSourceResolver.LIVE_PROPERTY, "true"), dir).resolve();

        assertTrue(assertUnavailable(source).isExplicit());
    }

    @Test
    void anOverrideResolvesWithoutConsultingTheRunningClient(@TempDir Path dir) {
        AtomicBoolean consulted = new AtomicBoolean();
        CacheSourceResolver resolver = new CacheSourceResolver(List.of(),
                Map.of(CacheSourceResolver.PATH_PROPERTY, dir.toString())::get,
                () -> {
                    consulted.set(true);
                    return Optional.of(new CacheSource.LocalDirectory(dir, false));
                });

        resolver.resolve();

        assertFalse(consulted.get(),
                "the running-client tier is a Supplier so that naming -Dnxtcache.path "
                        + "costs no process inspection; an eager lookup would reintroduce "
                        + "the side effect the override leg is meant to avoid");
    }

    @Test
    void noPropertyAndNoPopulatedCandidateIsUnavailableNotTheNetwork(@TempDir Path dir) {
        Path absent = dir.resolve("absent");
        CacheSource source = resolver(List.of(dir, absent), NO_PROPERTIES).resolve();

        CacheSource.Unavailable unavailable = assertUnavailable(source);
        assertFalse(unavailable.isExplicit(), "nothing the operator set caused this");
        assertTrue(unavailable.reason().contains(absent.toString()),
                "the reason lists where the host looked: " + unavailable.reason());
        assertTrue(unavailable.reason().contains("-D" + CacheSourceResolver.PATH_PROPERTY),
                "the reason names the override that fixes it: " + unavailable.reason());
    }

    /** Creates {@code directory} holding one index file, which makes it a cache. */
    private static Path cacheDirectory(Path directory) throws IOException {
        Files.createDirectory(directory);
        Files.createFile(directory.resolve(AN_INDEX_FILE));
        return directory;
    }

    private static CacheSource.Unavailable assertUnavailable(CacheSource source) {
        return switch (source) {
            case CacheSource.Unavailable unavailable -> unavailable;
            case CacheSource.LocalDirectory local -> fail("expected no cache, got " + local);
        };
    }
}
