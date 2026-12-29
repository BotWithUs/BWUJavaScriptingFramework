package com.botwithus.bot.core.cache;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * Decides which {@link CacheSource} the host should open. Every answer is a
 * <b>local</b> directory or {@link CacheSource.Unavailable}; the host never
 * reads the game cache over the network. In this order:
 *
 * <ol>
 *   <li>{@code -Dnxtcache.live=true} is <b>refused</b>: it resolves to
 *       {@link CacheSource.Unavailable} naming the property, even when a path
 *       is also given, so an operator asking for the network is told no rather
 *       than quietly handed something else.</li>
 *   <li>{@code -Dnxtcache.path=<dir>} — an operator-named local cache, or
 *       {@link CacheSource.Unavailable} saying what is wrong with it.</li>
 *   <li>The cache directory named by the <b>running client's own</b>
 *       {@code preferences.cfg}, when a pid was supplied — see
 *       {@link RunningClientCache}. This is the authoritative answer and it is
 *       the only tier that is right for a user who relocated their cache. For a
 *       beta client it is the last tier too: with no cache of its own the answer is
 *       {@link CacheSource.Unavailable}, because every known location below is the
 *       live game's.</li>
 *   <li>A discovered NXT client cache directory: the first
 *       {@linkplain #defaultCandidates candidate} that actually holds
 *       {@code js5-*.jcache} files.</li>
 *   <li>{@link CacheSource.Unavailable}: no local cache was found. There is
 *       no network fallback.</li>
 * </ol>
 *
 * <p><b>An override that holds no cache is refused, and nothing is tried in its
 * place.</b> A typo'd {@code -Dnxtcache.path} must fail with the path in the
 * message, not silently resolve to a different cache — which is precisely the
 * failure mode that would make a dev spend an afternoon wondering why their
 * patched cache had no effect. It has to be refused here because the library
 * opens a directory that does not exist without complaint.</p>
 *
 * <p><b>Existence of a candidate directory is not the predicate; holding index
 * files is.</b> {@code %ProgramData%\Jagex\RuneScape} is created by the Jagex
 * launcher before the game has ever downloaded an archive, and sits alongside
 * sibling directories ({@code RuneScape-BETA}, {@code Scratch}) with the same
 * shape. Opening an empty one yields a handle that answers "not found" to every
 * lookup — a worse outcome than reporting no cache, because it is silent.</p>
 *
 * <p><b>The running-client tier is a {@link Supplier} rather than a resolved
 * value, and that is load-bearing.</b> It defers the {@link ProcessHandle} call
 * until the override tiers have declined, so naming
 * {@code -Dnxtcache.path} costs no process inspection at all and the override
 * leg stays free of side effects.</p>
 *
 * <p><b>A pid being available is not the same as that tier answering.</b> The
 * client can exit between pipe discovery and this call, its executable path can
 * be unreadable, and its {@code cache_folder} can name a directory that no
 * longer exists — so the candidate list below it covers the running-client
 * tier's <em>failure</em>, not merely its absence.</p>
 *
 * <p>Resolution is pure apart from that probe: the property reader, the
 * candidate list and the running-client lookup are all injected, so the
 * precedence chain is testable without mutating process-global state, owning a
 * game install, or having a client running.</p>
 */
public final class CacheSourceResolver {

    private static final Logger log = LoggerFactory.getLogger(CacheSourceResolver.class);

    /** Operator override naming a local cache directory. */
    public static final String PATH_PROPERTY = "nxtcache.path";

    /**
     * The retired switch that once selected the live JS5 cache. Still read, so
     * that setting it is refused with a message instead of being ignored.
     */
    public static final String LIVE_PROPERTY = "nxtcache.live";

    /**
     * Glob matching the NXT client's per-index cache files. Deliberately narrower
     * than {@code *.jcache}: the client writes {@code GlobalSettings.jcache},
     * {@code ObjCache.jcache} and {@code ShaderManager.jcache} into the same
     * directory, and none of those carry a decodable archive, so matching them
     * would call a settings-only directory a game cache.
     */
    private static final String INDEX_FILE_GLOB = "js5-*.jcache";


    private final List<Path> candidates;
    private final UnaryOperator<String> systemProperties;
    private final Supplier<Optional<CacheSource>> runningClientCache;

    /**
     * Resolver with no running client to ask: overrides, then the platform's
     * standard locations, then {@link CacheSource.Unavailable}. Callers that hold the client's pid should
     * prefer {@link #CacheSourceResolver(long)}, which is strictly better
     * informed.
     */
    public CacheSourceResolver() {
        this(GameCacheCandidates.forEnvironment(System::getenv), System::getProperty,
                Optional::empty);
    }

    /**
     * Resolver that asks the client running as {@code clientPid} where its cache
     * is before falling back to the known locations.
     *
     * @param clientPid the game client's process id, as carried by the agent's
     *                  pipe and shared-memory names
     */
    public CacheSourceResolver(long clientPid) {
        this(GameCacheCandidates.forEnvironment(System::getenv), System::getProperty,
                () -> RunningClientCache.forPid(clientPid));
    }

    /**
     * Resolver over an explicit candidate list and property reader, with no
     * running client to ask.
     *
     * @param candidates       directories to probe, in preference order
     * @param systemProperties reads a system property by name, {@code null} when unset
     */
    public CacheSourceResolver(List<Path> candidates, UnaryOperator<String> systemProperties) {
        this(candidates, systemProperties, Optional::empty);
    }

    /**
     * Resolver over an explicit candidate list, property reader and
     * running-client lookup.
     *
     * @param candidates         directories to probe, in preference order
     * @param systemProperties   reads a system property by name, {@code null} when unset
     * @param runningClientCache what the running client says about its cache, consulted
     *                           only once the overrides have declined. A present answer
     *                           is final; empty leaves it to the candidates
     */
    public CacheSourceResolver(List<Path> candidates, UnaryOperator<String> systemProperties,
                               Supplier<Optional<CacheSource>> runningClientCache) {
        this.candidates = List.copyOf(Objects.requireNonNull(candidates, "candidates"));
        this.systemProperties = Objects.requireNonNull(systemProperties, "systemProperties");
        this.runningClientCache =
                Objects.requireNonNull(runningClientCache, "runningClientCache");
    }

    /** Applies the precedence documented on this class. Never {@code null}. */
    public CacheSource resolve() {
        if (Boolean.parseBoolean(systemProperties.apply(LIVE_PROPERTY))) {
            return new CacheSource.Unavailable("-D" + LIVE_PROPERTY + " is set, and the host "
                    + "never reads the game cache over the network. Remove it, and pass -D"
                    + PATH_PROPERTY + "=<cache dir> if the cache is not found", true);
        }
        String override = systemProperties.apply(PATH_PROPERTY);
        if (override != null && !override.isBlank()) {
            return named(override);
        }
        Optional<CacheSource> fromRunningClient = runningClientCache.get();
        if (fromRunningClient.isPresent()) {
            return fromRunningClient.get();
        }
        for (Path candidate : candidates) {
            if (holdsGameCache(candidate)) {
                log.info("NXTCache: {} is a known install location holding a cache; no running "
                        + "client named one of its own", candidate);
                return new CacheSource.LocalDirectory(candidate, false);
            }
        }
        return new CacheSource.Unavailable("no " + INDEX_FILE_GLOB + " files were found in the "
                + "running client's cache or in " + candidates + ". Pass -D" + PATH_PROPERTY
                + "=<cache dir> to name it", false);
    }

    /** The cache {@code override} names, or a refusal naming the property, the path and the problem. */
    private static CacheSource named(String override) {
        Path directory;
        try {
            directory = Path.of(override);
        } catch (InvalidPathException e) {
            return refused(override, "is not a valid path: " + e.getReason());
        }
        return problemWith(directory)
                .map(problem -> refused(directory.toAbsolutePath().toString(), problem))
                .orElseGet(() -> new CacheSource.LocalDirectory(directory, true));
    }

    private static CacheSource refused(String path, String problem) {
        return new CacheSource.Unavailable("-D" + PATH_PROPERTY + "=" + path + " " + problem
                + ". Correct or remove it; no other cache is used in its place", true);
    }

    /**
     * {@code true} when {@code directory} exists and holds at least one
     * {@code js5-*.jcache} index file.
     */
    public static boolean holdsGameCache(Path directory) {
        Objects.requireNonNull(directory, "directory");
        Optional<String> problem = problemWith(directory);
        problem.ifPresent(why -> log.debug("not an NXT cache: {} {}", directory, why));
        return problem.isEmpty();
    }

    /** Why {@code directory} is not a game cache, worded to follow its path; empty when it is one. */
    private static Optional<String> problemWith(Path directory) {
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory, INDEX_FILE_GLOB)) {
            return entries.iterator().hasNext() ? Optional.empty()
                    : Optional.of("holds no " + INDEX_FILE_GLOB + " file");
        } catch (NoSuchFileException e) {
            return Optional.of("does not exist");
        } catch (NotDirectoryException e) {
            return Optional.of("is not a folder");
        } catch (IOException | DirectoryIteratorException e) {
            return Optional.of("cannot be listed (" + e + ")");
        }
    }

}
