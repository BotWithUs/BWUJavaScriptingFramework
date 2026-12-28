package com.botwithus.bot.core.cache;

import com.botwithus.bot.core.util.LibraryFault;
import com.botwithus.bot.core.util.NativeCache;
import com.botwithus.bot.core.util.NativeFolders;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.foreign.Arena;
import java.lang.foreign.SymbolLookup;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Loads {@code NXTCache.dll} for {@link NXTCache}, once in a host's life, and keeps the
 * reason when that fails.
 *
 * <p>The reason is kept here because {@code NXTCache} cannot give it twice: once its
 * class has failed to initialise, the JVM reports only that. This class never fails to
 * initialise, so every later use can still say what is wrong.</p>
 *
 * <p>The reasons are read by users, in the log and in script errors.</p>
 */
public final class NxtCacheLibrary {

    private static final Logger log = LoggerFactory.getLogger(NxtCacheLibrary.class);

    private static final String OVERRIDE_PROPERTY = "nxtcache.dll";

    /** The one attempt; immutable, and the same for every user of the DLL, as the loaded DLL itself is. */
    private static final Attempt ATTEMPT = load();

    /** What came of loading the DLL. */
    private sealed interface Attempt {

        /** It is loaded, from {@code file}. */
        record Loaded(Path file, SymbolLookup symbols) implements Attempt {
        }

        /** It is not loaded; {@code reason} is whole sentences. */
        record Failed(String reason) implements Attempt {
        }
    }

    private NxtCacheLibrary() {
    }

    /**
     * The DLL's functions.
     *
     * @throws IllegalStateException with the reason, when the DLL is not loaded
     */
    static SymbolLookup symbols() {
        return switch (ATTEMPT) {
            case Attempt.Loaded loaded -> loaded.symbols();
            case Attempt.Failed failed -> throw new IllegalStateException(failed.reason());
        };
    }

    /**
     * Why {@code NXTCache.dll} cannot be used, and what to do about it; empty when it can,
     * so that whatever failed was something else. Loads the DLL if nothing has yet.
     */
    public static Optional<String> unusableReason() {
        return switch (ATTEMPT) {
            case Attempt.Failed failed -> Optional.of(failed.reason());
            case Attempt.Loaded loaded -> missingFunction(loaded.file());
        };
    }

    /** What to log for {@code failure}, thrown while opening a cache: the DLL's fault first, never null. */
    public static String reasonFor(Throwable failure) {
        return unusableReason().orElseGet(
                () -> failure.getMessage() == null ? failure.toString() : failure.getMessage());
    }

    /** {@link NXTCache} does not initialise when the loaded DLL lacks a function it needs. */
    private static Optional<String> missingFunction(Path file) {
        try {
            NXTCache.supportsGamevalBuild();
            return Optional.empty();
        } catch (LinkageError e) {
            Throwable root = e;
            while (root.getCause() != null) {
                root = root.getCause();
            }
            // After the first time the JVM puts its own words before the message, which starts with the path.
            String message = String.valueOf(root.getMessage());
            return Optional.of(message.substring(Math.max(0, message.indexOf(file.toString()))));
        }
    }

    /** What to say when the loaded DLL has no function called {@code name}, which the host needs. */
    static String lacks(String name) {
        return switch (ATTEMPT) {
            case Attempt.Loaded loaded -> loaded.file() + " loaded, but it is not a version this host can use (it "
                    + "has no " + name + "). Start the BotWithUs launcher and let it update, then restart the host.";
            case Attempt.Failed failed -> failed.reason();
        };
    }

    private static Attempt load() {
        String override = System.getProperty(OVERRIDE_PROPERTY, "");
        try {
            Optional<Path> located = NativeCache.locateNxtCacheDll();
            if (located.isEmpty()) {
                return new Attempt.Failed(notFound(override,
                        NativeFolders.current().candidates(NativeCache.NXTCACHE_DLL_NAME)));
            }
            Path file = NativeCache.verifyIntegrity(located.get());
            if (isIgnored(override)) {
                log.warn("-D{}={} names no file, so it is ignored; using {}", OVERRIDE_PROPERTY, override, file);
            }
            return open(file, override);
        } catch (InvalidPathException e) {
            return new Attempt.Failed("-D" + OVERRIDE_PROPERTY + "=" + override + " is not a valid path ("
                    + e.getReason() + "). Correct or remove that setting, then restart the host.");
        } catch (RuntimeException e) {
            return new Attempt.Failed(e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    private static Attempt open(Path file, String override) {
        log.debug("Loading {} from {}", NativeCache.NXTCACHE_DLL_NAME, file);
        try {
            return new Attempt.Loaded(file, SymbolLookup.libraryLookup(file, Arena.ofShared()));
        } catch (IllegalArgumentException e) {
            return new Attempt.Failed(doesNotLoad(file, LibraryFault.forThisSystem().explain(file), override));
        }
    }

    /** The reason for a DLL that is there but does not load; {@code fault} says what is wrong with it. */
    static String doesNotLoad(Path file, String fault, String override) {
        String reason = "Cannot open library: " + file + ": " + fault;
        if (override.isBlank() || isIgnored(override)) {
            return reason;
        }
        return reason + " This is the file -D" + OVERRIDE_PROPERTY
                + " names; remove that setting to use the launcher's copy.";
    }

    /** The reason for a DLL that is in none of the places {@code looked} at. */
    static String notFound(String override, List<Path> looked) {
        String places = looked.stream().map(Path::toString).collect(Collectors.joining(" and "));
        String ignored = isIgnored(override)
                ? " -D" + OVERRIDE_PROPERTY + "=" + override + " names no file either." : "";
        return NativeCache.NXTCACHE_DLL_NAME + " was not found. Looked for " + places + "." + ignored
                + " Either it has not been downloaded yet, or antivirus removed it. Start the BotWithUs launcher "
                + "and let it finish downloading, then restart the host. If the file goes missing again, "
                + "allow that folder in your antivirus.";
    }

    /** Whether an override is set and names no file. */
    private static boolean isIgnored(String override) {
        if (override.isBlank()) {
            return false;
        }
        try {
            return !Files.isRegularFile(Path.of(override));
        } catch (InvalidPathException e) {
            return true;
        }
    }
}
