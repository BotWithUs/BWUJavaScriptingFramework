package com.botwithus.bot.cli;

import com.botwithus.bot.cli.groups.GroupsFile;
import com.botwithus.bot.cli.log.LogBuffer;
import com.botwithus.bot.cli.log.LogCapture;

import java.nio.file.Path;

/**
 * Opens a client's cache as the CLI host does. {@link CliHostWithoutLibraryTest} runs it in
 * a JVM of its own; anything thrown here ends that JVM with a failure.
 */
final class CliHostWithoutLibrary {

    /** Not a real Windows pid (those are multiples of 4). */
    private static final long CLIENT_PID = 999_999_989L;

    private CliHostWithoutLibrary() {
    }

    public static void main(String[] args) {
        LogBuffer logBuffer = new LogBuffer();
        CliContext context = new CliContext(logBuffer, new LogCapture(logBuffer, System.out, System.out),
                Path.of(args[0]).resolve(GroupsFile.FILE_NAME), Runnable::run);
        context.nxtCacheFor(CLIENT_PID);
    }
}
