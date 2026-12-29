package com.botwithus.bot.cli;

import com.botwithus.bot.core.shm.SharedRegion;

import java.util.OptionalLong;
import java.util.function.LongPredicate;

/**
 * The game process behind one connection, named by the pid in its pipe's name: whether it
 * has ended and, if the host was told, whether it crashed. A process that was not there to
 * be seen when the connection was made is unknown, and never said to have ended.
 */
final class GameProcess {

    private final OptionalLong pid;
    private final LongPredicate isAlive;
    private final boolean wasSeen;
    private volatile LongPredicate hasCrashed = pid -> false;
    /** Once ended, always ended: the system may give the pid to another process. */
    private volatile boolean hasEnded;

    GameProcess(String pipeName) {
        this(SharedRegion.parsePid(pipeName), pid -> ProcessHandle.of(pid).isPresent());
    }

    GameProcess(OptionalLong pid, LongPredicate isAlive) {
        this.pid = pid;
        this.isAlive = isAlive;
        this.wasSeen = pid.isPresent() && isAlive.test(pid.getAsLong());
    }

    /** Sets what knows which game processes crashed; until then none is known to have. */
    void setCrashes(LongPredicate hasCrashed) {
        this.hasCrashed = hasCrashed;
    }

    /** Whether the process has ended. {@code false} when it is unknown. */
    boolean hasEnded() {
        if (!hasEnded && wasSeen && !isAlive.test(pid.getAsLong())) {
            hasEnded = true;
        }
        return hasEnded;
    }

    /** Whether the process has ended by a crash, as far as the host was told. */
    boolean hasCrashed() {
        return hasEnded() && hasCrashed.test(pid.getAsLong());
    }
}
