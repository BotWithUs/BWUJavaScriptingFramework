package com.botwithus.bot.cli.launcher;

import com.botwithus.bot.api.script.ClientLauncher;
import com.botwithus.bot.api.script.LaunchedClient;
import com.botwithus.bot.api.script.LauncherEvent;
import com.botwithus.bot.api.script.LauncherEvent.ExitReason;
import com.botwithus.bot.api.script.LauncherException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Which game processes the launcher reported as crashed. The launcher reports an exit code,
 * and Windows ends a process that crashed with the code of the exception. A client the
 * launcher did not report, or that exited with any other code, is not known to have crashed.
 */
public final class GameExits {

    private static final Logger log = LoggerFactory.getLogger(GameExits.class);

    /** An exit code is 32 bits wide; whatever sent it may have extended its sign. */
    private static final long EXIT_CODE_BITS = 0xFFFF_FFFFL;
    /** The two top bits of a Windows status code, both set for an error. */
    private static final long STATUS_ERROR = 0xC000_0000L;
    /** {@code STATUS_CONTROL_C_EXIT}: what closing the game's window leaves. */
    private static final long STATUS_CONTROL_C_EXIT = 0xC000_013AL;
    /** {@code STATUS_BREAKPOINT}: a failed assertion; the one crash code that is not an error status. */
    private static final long STATUS_BREAKPOINT = 0x8000_0003L;
    /** What {@code Stop-Process} and other tools that end a process leave. */
    private static final long ENDED_FROM_OUTSIDE = 0xFFFF_FFFFL;

    private final Set<Long> crashedPids = ConcurrentHashMap.newKeySet();

    /** Whether the launcher reported that process {@code pid} crashed. */
    public boolean hasCrashed(long pid) {
        return crashedPids.contains(pid);
    }

    /**
     * The host is about to connect to process {@code pid}, so what was known of that pid is
     * about an earlier process.
     */
    public void forget(long pid) {
        crashedPids.remove(pid);
    }

    /**
     * What to give {@link ClientLauncher#onEvent}. It asks {@code launcher} for the client an
     * exit is about, since the event names no process, so it must not run on a thread that
     * the launcher's answers arrive on.
     */
    Consumer<LauncherEvent> listener(ClientLauncher launcher) {
        Objects.requireNonNull(launcher, "launcher");
        return event -> {
            switch (event) {
                case LauncherEvent.ClientExited exited -> note(exited, launcher);
                default -> { }
            }
        };
    }

    private void note(LauncherEvent.ClientExited exited, ClientLauncher launcher) {
        OptionalLong pid = pidOf(exited.clientId(), launcher);
        if (pid.isEmpty()) {
            return;
        }
        if (isCrash(exited)) {
            crashedPids.add(pid.getAsLong());
        } else {
            // A pid is used again, and its new process did not crash.
            crashedPids.remove(pid.getAsLong());
        }
    }

    private static OptionalLong pidOf(String clientId, ClientLauncher launcher) {
        try {
            return launcher.clients().stream()
                    .filter(client -> client.clientId().equals(clientId))
                    .mapToLong(GameExits::exitedPid)
                    .filter(pid -> pid > 0)
                    .findFirst();
        } catch (LauncherException e) {
            log.debug("Could not look up which process of {} exited: {}", clientId, e.getMessage());
            return OptionalLong.empty();
        }
    }

    /** A client that was restarted since is a new process, and names the one that exited. */
    private static long exitedPid(LaunchedClient client) {
        return client.state() == LaunchedClient.State.EXITED
                ? client.pid() : client.restartOf().orElse(client.pid());
    }

    private static boolean isCrash(LauncherEvent.ClientExited exited) {
        long code = exited.exitCode() & EXIT_CODE_BITS;
        if (exited.reason() == ExitReason.STOPPED || code == STATUS_CONTROL_C_EXIT || code == ENDED_FROM_OUTSIDE) {
            return false;
        }
        return (code & STATUS_ERROR) == STATUS_ERROR || code == STATUS_BREAKPOINT;
    }
}
