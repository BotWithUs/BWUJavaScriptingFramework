package com.botwithus.bot.cli;

import com.botwithus.bot.core.shm.SharedRegion;

import java.util.OptionalLong;
import java.util.function.LongPredicate;

/**
 * The game process behind one connection, named by the pid in its pipe's name: whether it
 * has ended and, if the host was told, whether it crashed.
 */
final class GameProcess {

    private final OptionalLong pid;
    private final LongPredicate isAlive;
    private volatile LongPredicate hasCrashed = pid -> false;
    /** Once ended, always ended: the system may give the pid to another process. */
    private volatile boolean hasEnded;

    GameProcess(String pipeName) {
        this(SharedRegion.parsePid(pipeName), pid -> ProcessHandle.of(pid).isPresent());
    }

    GameProcess(OptionalLong pid, LongPredicate isAlive) {
        this.pid = pid;
        this.isAlive = isAlive;
    }

    /** Sets what knows which game processes crashed; until then none is known to have. */
    void setCrashes(LongPredicate hasCrashed) {
        this.hasCrashed = hasCrashed;
    }

    /** Whether the process has ended. {@code false} when the pipe's name carries no pid. */
    boolean hasEnded() {
        if (!hasEnded && pid.isPresent() && !isAlive.test(pid.getAsLong())) {
            hasEnded = true;
        }
        return hasEnded;
    }

    /** Whether the process has ended by a crash, as far as the host was told. */
    boolean hasCrashed() {
        return hasEnded() && hasCrashed.test(pid.getAsLong());
    }
}
