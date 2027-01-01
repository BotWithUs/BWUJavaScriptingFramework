package com.botwithus.bot.cli;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The script names one connection still wants, and what its user has been told about them.
 *
 * <p>State only: it never calls out, so its lock is held for a few instructions at a
 * time. One thread at a time works on a wait ({@link #claim}); a thread that arrives
 * meanwhile leaves a note and the working thread goes round again, so nothing that
 * arrives during a look is missed and no script is looked for by two threads at once.
 */
final class StoreWait {

    /** What a user is told about a name; each at most once per connection. */
    enum Notice {
        /** A restore is on its way. */
        WAITING,
        /** It was not found, but the launcher may still deliver it. */
        NOT_FOUND_YET,
        /** It was not found and nothing is left that could bring it. */
        NOT_FOUND
    }

    /**
     * The names wanted when one round of work began.
     *
     * @param generation which call's names these are; a later call makes the round stale
     */
    record Round(List<String> names, String displayName, int generation) {}

    private record Told(Notice notice, String name) {}

    private final Object lock = new Object();
    // Everything below is guarded by lock.
    private final Set<Told> told = new HashSet<>();
    private List<String> names = List.of();
    private String displayName = "";
    private int generation;
    private boolean isHopeful;
    private boolean isClaimed;
    private boolean isAnotherRoundDue;
    private boolean isStoppedAll;

    /**
     * Wants {@code names} from now on, in place of whatever an earlier call wanted, and
     * whatever was stopped before.
     */
    void replace(List<String> names, String displayName) {
        synchronized (lock) {
            this.names = List.copyOf(names);
            this.displayName = displayName;
            isStoppedAll = false;
            generation++;
        }
    }

    /** Wants nothing any more. What was told stays told. */
    void clear() {
        synchronized (lock) {
            names = List.of();
            generation++;
        }
    }

    /** Takes the wait to work on it; returns false, leaving a note for the holder, when it is taken. */
    boolean claim() {
        synchronized (lock) {
            if (isClaimed) {
                isAnotherRoundDue = true;
                return false;
            }
            isClaimed = true;
            return true;
        }
    }

    /** Ends the claim unless another thread left a note, in which case the holder must go round again. */
    boolean releaseUnlessDue() {
        synchronized (lock) {
            if (isAnotherRoundDue) {
                isAnotherRoundDue = false;
                return false;
            }
            isClaimed = false;
            return true;
        }
    }

    /** Ends the claim whatever was left, for a holder that threw. */
    void abandonClaim() {
        synchronized (lock) {
            isClaimed = false;
            isAnotherRoundDue = false;
        }
    }

    /** Begins a round over the names wanted now. {@code isHopeful}: the Store may still bring some. */
    Round begin(boolean isHopeful) {
        synchronized (lock) {
            this.isHopeful = isHopeful;
            return new Round(names, displayName, generation);
        }
    }

    /** Stops wanting {@code name}, in any letter case, as script names are matched. */
    void drop(String name) {
        synchronized (lock) {
            names = names.stream().filter(wanted -> !wanted.equalsIgnoreCase(name)).toList();
        }
    }

    /**
     * Keeps only {@code stillWanted}, unless a later call has replaced the round's names.
     * It never adds one back: a name dropped during the round stays dropped.
     */
    void narrow(Round round, List<String> stillWanted) {
        synchronized (lock) {
            if (generation == round.generation()) {
                names = names.stream().filter(stillWanted::contains).toList();
            }
        }
    }

    /**
     * Those of {@code candidates} still wanted and not yet told {@code notice}, now
     * marked told; none for a stale round.
     */
    List<String> tellOnce(Round round, Notice notice, List<String> candidates) {
        synchronized (lock) {
            if (generation != round.generation()) {
                return List.of();
            }
            return candidates.stream()
                    .filter(names::contains)
                    .filter(name -> told.add(new Told(notice, name)))
                    .toList();
        }
    }

    /** Every script on the connection was asked to stop; see {@link #isStartable}. */
    void noteStopAll() {
        synchronized (lock) {
            isStoppedAll = true;
        }
    }

    /** The names wanted now, whether or not the Store may still bring them. */
    List<String> wanted() {
        synchronized (lock) {
            return names;
        }
    }

    /** Whether {@code name} is wanted now, in any letter case. */
    boolean isWanted(String name) {
        synchronized (lock) {
            return names.stream().anyMatch(name::equalsIgnoreCase);
        }
    }

    /** Whether {@code name} is wanted now and nobody has stopped all scripts since it was. */
    boolean isStartable(String name) {
        synchronized (lock) {
            return !isStoppedAll && isWanted(name);
        }
    }

    /** Whether all scripts were stopped since names were last wanted, also once none is wanted any more. */
    boolean isStoppedAll() {
        synchronized (lock) {
            return isStoppedAll;
        }
    }

    /** The names the Store may still bring. */
    List<String> awaited() {
        synchronized (lock) {
            return isHopeful ? names : List.of();
        }
    }
}
