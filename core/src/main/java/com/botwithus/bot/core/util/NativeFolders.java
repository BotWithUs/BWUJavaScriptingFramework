package com.botwithus.bot.core.util;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * The folders the launcher's files are read from, in the order they are searched.
 *
 * <p>First {@code ~/.botwithus/native/}. When {@code user.home} has been pointed somewhere
 * else, that folder is not the launcher's. The Java runtime the launcher installed still
 * shows where its folder is, because it sits inside it, so that folder comes second. A
 * host on any other runtime searches the first folder only.</p>
 *
 * <p>Each file is looked for on its own, so a home folder that holds one of them does not
 * hide the others.</p>
 *
 * <p><b>For reading only.</b> What the host writes stays under {@code user.home}, at
 * {@link NativeCache#cacheDir()}, so a run with a throwaway home changes nothing in the
 * real one.</p>
 */
public final class NativeFolders {

    /** Where the launcher installs the runtime, relative to the user's profile. */
    private static final Path INSTALLED_RUNTIME =
            Path.of(NativeCache.CONFIG_DIR_NAME, NativeCache.NATIVE_SUBDIR, "runtime");

    private final Path home;
    private final List<Path> folders;

    /**
     * @param home     the folder under {@code user.home}, searched first
     * @param javaHome the folder of the running Java runtime
     */
    NativeFolders(Path home, Path javaHome) {
        this.home = home;
        List<Path> found = new ArrayList<>(List.of(home));
        if (javaHome.endsWith(INSTALLED_RUNTIME) && !javaHome.getParent().equals(home)) {
            found.add(javaHome.getParent());
        }
        this.folders = List.copyOf(found);
    }

    /** The folders for this process, from {@code user.home} and {@code java.home} as they are now. */
    public static NativeFolders current() {
        return new NativeFolders(new NativeCache().cacheDir(), Path.of(System.getProperty("java.home")));
    }

    /** Every path {@link #locate} tries for {@code filename}, in order. */
    public List<Path> candidates(String filename) {
        return folders.stream().map(folder -> folder.resolve(filename)).toList();
    }

    /** The first folder's copy of {@code filename}, else the next one's; empty when none has it. */
    public Optional<Path> locate(String filename) {
        return candidates(filename).stream().filter(Files::isRegularFile).findFirst();
    }

    /** As {@link #locate}, or where the file would be under {@code user.home} when no folder has it. */
    public Path locateOrHome(String filename) {
        return locate(filename).orElseGet(() -> home.resolve(filename));
    }

    /** The first folder holding any of {@code filenames}, or the one under {@code user.home} when none does. */
    Path folderWithAny(String... filenames) {
        return folders.stream()
                .filter(folder -> Stream.of(filenames).map(folder::resolve).anyMatch(Files::isRegularFile))
                .findFirst().orElse(home);
    }
}
