package com.botwithus.bot.core.cache;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Warns when a game cache the host opens has damaged files. The library opens such a
 * cache without complaint, and lookups in a damaged file can then find nothing.
 *
 * <p>It only warns: the other files still answer, and refusing the cache could lead the
 * host to a different one. It reads the first bytes of each file, so damage further in
 * goes unseen, and it leaves missing files alone.</p>
 *
 * <p>Several things open the same cache, so the warning belongs to the opener of the
 * handle that config-type lookups read, and to no other: {@link CacheOpening#forHost()}.</p>
 */
final class CacheFileCheck {

    /**
     * The indexes the host reads: 2 (varbits, varps, quests, world map elements), 16
     * (locations), 17 (enums), 18 (NPCs), 19 (items), 20 (sequences), 22 (structs), 41
     * (world map placements) and 67 (gameval names). No others, because the client leaves
     * an empty file for each index it does not use. Add an index here with the first
     * lookup that reads it.
     */
    private static final List<Integer> INDEXES_READ = List.of(2, 16, 17, 18, 19, 20, 22, 41, 67);

    /** What every SQLite database begins with. */
    private static final byte[] SQLITE_HEADER = "SQLite format 3\0".getBytes(StandardCharsets.US_ASCII);

    private static final Logger log = LoggerFactory.getLogger(CacheFileCheck.class);

    private CacheFileCheck() {
    }

    /**
     * {@code opener}, preceded by the check: at most one warning for each open. The check
     * comes first so that the log has it even when the open then fails.
     */
    static <T> CacheOpening.LocalOpener<T> thenOpen(CacheOpening.LocalOpener<T> opener) {
        Objects.requireNonNull(opener, "opener");
        return directory -> {
            warnOfDamage(directory);
            return opener.openLocal(directory);
        };
    }

    private static void warnOfDamage(Path directory) {
        List<String> damaged = new ArrayList<>();
        for (int index : INDEXES_READ) {
            String name = "js5-" + index + ".jcache";
            problemWith(directory.resolve(name)).ifPresent(problem -> damaged.add(name + " " + problem));
        }
        if (!damaged.isEmpty()) {
            log.warn("NXTCache: the game cache at {} has damaged files: {}. Lookups that need them will "
                    + "find nothing or fail.", directory, String.join(", ", damaged));
        }
    }

    /** What is wrong with {@code file}, worded to follow its name; empty when it looks sound or is missing. */
    private static Optional<String> problemWith(Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            byte[] start = in.readNBytes(SQLITE_HEADER.length);
            if (start.length == 0) {
                return Optional.of("is empty");
            }
            return Arrays.equals(start, SQLITE_HEADER) ? Optional.empty()
                    : Optional.of("is not an SQLite database");
        } catch (NoSuchFileException e) {
            return Optional.empty();
        } catch (IOException e) {
            return Optional.of("cannot be read (" + e + ")");
        }
    }
}
