package com.botwithus.bot.cli;

import java.io.IOException;
import java.nio.file.Path;

/** A real process that lives until the test ends it: the game behind a pipe, as far as its pid goes. */
public final class HeldProcess implements AutoCloseable {

    private final Process process;

    private HeldProcess(Process process) {
        this.process = process;
    }

    public static HeldProcess start() throws IOException {
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        return new HeldProcess(new ProcessBuilder(java.toString(), "-cp",
                System.getProperty("java.class.path"), HeldProcess.class.getName()).start());
    }

    /** Lives until its input closes, so it cannot outlive the test's own process either. */
    public static void main(String[] args) throws IOException {
        System.in.transferTo(System.out);
    }

    /** The name an agent in this process would give its pipe. */
    public String pipeName() {
        return "BotWithUs_" + process.pid();
    }

    /** Ends the process and waits until it is gone. */
    public void end() throws InterruptedException {
        process.destroyForcibly().waitFor();
    }

    @Override
    public void close() {
        process.destroyForcibly();
    }
}
