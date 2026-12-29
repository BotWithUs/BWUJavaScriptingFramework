package com.botwithus.bot.cli.report;

import com.botwithus.bot.core.runtime.ClientLoss;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * What a report will carry, as the dialog lists it before the user sends it.
 *
 * @param scriptName the script it is about
 * @param crashLine  the error the script stopped with, if it crashed
 * @param logFiles   the script's own run logs the launcher will include, newest first
 * @param hasLogs    whether the host has a run log for the script at all; without one
 *                   there is nothing to send, and the dialog says so instead of asking
 * @param clientLoss why the script's game client was lost, if that is what ended its last run
 */
public record ReportPreview(String scriptName, Optional<String> crashLine, List<String> logFiles,
                            boolean hasLogs, Optional<ClientLoss> clientLoss) {

    /** How many of a script's run logs a report carries. */
    public static final int LOGS_SENT = 3;
    private static final String LOG_SUFFIX = ".log";
    private static final String NOT_A_CRASH =
            " The script did not crash. Send a report only if it did something wrong before that.";

    public ReportPreview {
        Objects.requireNonNull(scriptName, "scriptName");
        Objects.requireNonNull(crashLine, "crashLine");
        logFiles = List.copyOf(logFiles);
        Objects.requireNonNull(clientLoss, "clientLoss");
    }

    /** A preview for a script whose last run did not end by losing its client. */
    public ReportPreview(String scriptName, Optional<String> crashLine, List<String> logFiles, boolean hasLogs) {
        this(scriptName, crashLine, logFiles, hasLogs, Optional.empty());
    }

    /** What to tell the user before they write a report, when the last run ended because the client went. */
    public Optional<String> clientLossNote() {
        return clientLoss.map(loss -> loss.stoppedText() + NOT_A_CRASH);
    }

    /**
     * The names of the newest run logs in {@code dir}. Their names start with
     * the run's start time, so the name order is the age order. Empty when the
     * directory cannot be read.
     */
    static List<String> newestLogs(Path dir) {
        try (Stream<Path> files = Files.list(dir)) {
            return files.map(p -> p.getFileName().toString())
                    .filter(n -> n.endsWith(LOG_SUFFIX))
                    .sorted(Comparator.reverseOrder())
                    .limit(LOGS_SENT)
                    .toList();
        } catch (IOException e) {
            return List.of();
        }
    }
}
