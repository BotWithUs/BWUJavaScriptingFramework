package com.botwithus.bot.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/**
 * A real process running from a folder a test made, standing in for a game client, so that
 * what is found through its pid is found as it is for one. A test must {@link #stop} it, or
 * its executable, still in use, fails the clean-up of the temporary folder.
 */
final class ClientProcess {

    private static final long RELEASE_TIMEOUT_SECONDS = 60;
    private static final long POLL_MILLIS = 50;

    private final Path executable;
    private final Process process;

    private ClientProcess(Path executable, Process process) {
        this.executable = executable;
        this.process = process;
    }

    /** Starts one from {@code directory}, which is created. It waits on its input, so it cannot outlive this JVM. */
    static ClientProcess startIn(Path directory) throws IOException {
        Path shell = shell();
        Path executable = Files.copy(shell, Files.createDirectories(directory).resolve(shell.getFileName()));
        return new ClientProcess(executable, new ProcessBuilder(executable.toString()).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start());
    }

    private static Path shell() {
        return System.getProperty("os.name").startsWith("Windows")
                ? Path.of(System.getenv("SystemRoot"), "System32", "cmd.exe") : Path.of("/bin/sh");
    }

    long pid() {
        return process.pid();
    }

    /** Ends the process and deletes its executable. */
    void stop() throws IOException, InterruptedException {
        process.destroyForcibly().waitFor();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(RELEASE_TIMEOUT_SECONDS);
        while (!isExecutableDeleted(deadline)) {
            Thread.sleep(POLL_MILLIS);
        }
    }

    /** Windows can keep a program's file in use just after it ends. */
    private boolean isExecutableDeleted(long deadline) throws IOException {
        try {
            Files.deleteIfExists(executable);
            return true;
        } catch (IOException e) {
            if (System.nanoTime() > deadline) {
                throw e;
            }
            return false;
        }
    }
}
