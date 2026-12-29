package com.botwithus.bot.cli.report;

import com.botwithus.bot.core.runlog.RunLogHeader;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.OptionalLong;

/** Reads a value back out of a run log's header, for a run that is no longer open. */
final class RunLogHeaders {

    private static final String RUN_ID_KEY = "run_id";
    private static final String SEPARATOR = ": ";
    /** The header has sixteen keys; stop well past them if the end line is missing. */
    private static final int MAX_HEADER_LINES = 40;

    private RunLogHeaders() {
    }

    /** The {@code run_id} the log's header names; empty when unreadable or absent. */
    static Optional<String> runId(Path log) {
        return value(log, RUN_ID_KEY);
    }

    /**
     * The Store build the run in {@code log} had loaded; empty when the header does not
     * name one, or when the log is some other run's than {@code runId}.
     */
    static OptionalLong runningBuild(Path log, String runId) {
        if (!runId(log).equals(Optional.of(runId))) {
            return OptionalLong.empty();
        }
        return value(log, RunLogHeader.RUNNING_BUILD_KEY).map(PositiveNumbers::parse)
                .orElseGet(OptionalLong::empty);
    }

    /** The header's value for {@code key}; empty when unreadable, absent or {@code unknown}. */
    private static Optional<String> value(Path log, String key) {
        String prefix = key + SEPARATOR;
        try (BufferedReader in = Files.newBufferedReader(log, StandardCharsets.UTF_8)) {
            String line;
            for (int i = 0; i < MAX_HEADER_LINES && (line = in.readLine()) != null; i++) {
                if (line.equals(RunLogHeader.END)) {
                    break;
                }
                if (line.startsWith(prefix)) {
                    String value = line.substring(prefix.length()).strip();
                    return value.isEmpty() || value.equals(RunLogHeader.UNKNOWN) ? Optional.empty()
                            : Optional.of(value);
                }
            }
        } catch (IOException e) {
            return Optional.empty();
        }
        return Optional.empty();
    }
}
