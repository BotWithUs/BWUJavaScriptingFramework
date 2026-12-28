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
import java.util.function.Function;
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

    private static final String NAMED_BY_OVERRIDE = " This is the file -D" + OVERRIDE_PROPERTY
            + " names; remove that setting to use the launcher's copy, then restart the host.";

    /**
     * The functions {@link NXTCache} cannot do without. They are checked here because it
     * reports a missing one only by failing to initialise. {@code NxtCacheLibraryTest}
     * keeps the list the same as its bindings.
     */
    static final List<String> REQUIRED = List.of("nxt_cache_open_local", "nxt_cache_close", "nxt_last_error",
            "nxt_free", "nxt_read_file_raw", "nxt_get_json", "nxt_dump_all_json", "nxt_get_npc_json",
            "nxt_get_item_json", "nxt_get_loc_json", "nxt_get_seq_json", "nxt_get_varbit_json", "nxt_get_enum_json",
            "nxt_get_struct_json", "nxt_get_inv_json", "nxt_get_param_json", "nxt_get_quest_json",
            "nxt_get_underlay_json", "nxt_get_overlay_json", "nxt_get_worldmap_json", "nxt_get_dbrow_json");

    /** The one attempt; immutable, and the same for every user of the DLL, as the loaded DLL itself is. */
    private static final Attempt ATTEMPT = load();

    /** What came of loading the DLL. */
    private sealed interface Attempt {

        /** It is loaded and has every function in {@link #REQUIRED}. */
        record Loaded(SymbolLookup symbols) implements Attempt {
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
            case Attempt.Loaded loaded -> Optional.empty();
        };
    }

    /** What to log for {@code failure}, thrown while opening a cache: the DLL's fault first, never null. */
    public static String reasonFor(Throwable failure) {
        return unusableReason().orElseGet(
                () -> failure.getMessage() == null ? failure.toString() : failure.getMessage());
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
        } catch (Error e) {
            // Not left to fail this class's initialisation, which would lose the reason and stop the host.
            return new Attempt.Failed(NativeCache.NXTCACHE_DLL_NAME + " could not be loaded (" + e + ").");
        }
    }

    private static Attempt open(Path file, String override) {
        log.debug("Loading {} from {}", NativeCache.NXTCACHE_DLL_NAME, file);
        SymbolLookup symbols;
        try {
            symbols = SymbolLookup.libraryLookup(file, Arena.ofShared());
        } catch (IllegalArgumentException e) {
            return new Attempt.Failed(doesNotLoad(file,
                    faultOf(file, library -> LibraryFault.forThisSystem().explain(library)), override));
        }
        return REQUIRED.stream().filter(name -> symbols.find(name).isEmpty()).findFirst()
                .<Attempt>map(name -> new Attempt.Failed(wrongVersion(file, name, override)))
                .orElseGet(() -> new Attempt.Loaded(symbols));
    }

    /** What {@code explain} says of {@code file}, or that it could not say, whatever it throws. */
    static String faultOf(Path file, Function<Path, String> explain) {
        try {
            return explain.apply(file);
        } catch (RuntimeException | Error e) {
            // An Error too: a damaged file must not end the host because finding out why ran out of memory.
            return "it does not load, and looking for the reason failed (" + e + "). Delete it, start the BotWithUs "
                    + "launcher so that it downloads the file again, then restart the host.";
        }
    }

    /** The reason for a DLL that loads but has no function called {@code missing}. */
    static String wrongVersion(Path file, String missing, String override) {
        return file + " loaded, but it is not a version this host can use (it has no " + missing + ")."
                + (isNamedBy(override) ? NAMED_BY_OVERRIDE
                : " Start the BotWithUs launcher and let it update, then restart the host.");
    }

    /** The reason for a DLL that is there but does not load; {@code fault} says what is wrong with it. */
    static String doesNotLoad(Path file, String fault, String override) {
        String reason = "Cannot open library: " + file + ": " + fault;
        return isNamedBy(override) ? reason + NAMED_BY_OVERRIDE : reason;
    }

    /** Whether the DLL in use is the one the override names. */
    private static boolean isNamedBy(String override) {
        return !override.isBlank() && !isIgnored(override);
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
