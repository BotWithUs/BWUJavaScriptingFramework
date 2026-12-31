package com.botwithus.bot.cli.scripts;

import java.util.List;
import java.util.stream.Stream;

/**
 * What a reload of client scripts did.
 *
 * @param after     what it started afterwards
 * @param clients   each reloaded client with the number of scripts it loaded, in reload order
 * @param restarted the pairs started again under {@link AfterReload#RESTART_RUNNING}
 * @param missing   the pairs that were running but could not be started again,
 *                  because the reload no longer yields a script by that name
 * @param kept      the Store scripts no new copy could be made of, whose client kept the
 *                  copy it had
 * @param lost      the Store scripts no new copy could be made of, whose client lost them
 *                  because the last run of the copy it had did not end
 */
public record ReloadSummary(AfterReload after, List<ClientReload> clients,
                            List<RunningPair> restarted, List<RunningPair> missing,
                            List<RunningPair> kept, List<RunningPair> lost) {

    public ReloadSummary {
        clients = List.copyOf(clients);
        restarted = List.copyOf(restarted);
        missing = List.copyOf(missing);
        kept = List.copyOf(kept);
        lost = List.copyOf(lost);
    }

    /**
     * One reloaded client.
     *
     * @param connection the client's connection name
     * @param loaded     how many scripts the reload registered on it
     */
    public record ClientReload(String connection, int loaded) {
    }

    /** One line per Store script no new copy could be made of, for a console. */
    public List<String> notRemadeLines() {
        return Stream.concat(
                kept.stream().map(p -> "[" + p.connection() + "] Kept the loaded copy of " + p.script()
                        + ": a new one could not be made."),
                lost.stream().map(p -> "[" + p.connection() + "] Lost " + p.script()
                        + ": a new copy could not be made and its last run has not ended.")).toList();
    }

    /** One line per pair that could not be restarted, for a console; {@link #lost} ones have theirs. */
    public List<String> missingLines() {
        return missing.stream().filter(p -> !lost.contains(p))
                .map(p -> "[" + p.connection() + "] Not restarted: " + p.script()
                        + " is no longer in the scripts folder.")
                .toList();
    }
}
