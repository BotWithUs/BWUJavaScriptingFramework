package com.botwithus.bot.core.worldwalker;

import java.io.IOException;
import java.nio.file.Path;

/**
 * Opens a walker, which loads {@code worldwalker.dll} first. {@link WorldWalkerLibraryTest}
 * runs it in a JVM of its own and reads the failure that ends it.
 */
final class WorldWalkerOpener {

    private WorldWalkerOpener() {
    }

    public static void main(String[] args) throws IOException {
        WorldWalker.open(Path.of(args[0]), 1).close();
    }
}
