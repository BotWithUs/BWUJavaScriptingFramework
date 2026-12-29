package com.botwithus.bot.cli.launcher;

import com.botwithus.bot.api.script.ClientLauncher;
import com.botwithus.bot.api.script.LaunchedClient;
import com.botwithus.bot.api.script.LauncherEvent;
import com.botwithus.bot.api.script.LauncherEvent.ExitReason;
import com.botwithus.bot.api.script.LauncherException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Which exits the launcher reports count as a crash of which process. */
class GameExitsTest {

    private static final String CLIENT = "client-1";
    private static final long PID = 14_208;
    private static final long NEXT_PID = 20_004;
    private static final long ACCESS_VIOLATION = 0xC000_0005L;

    private final ClientLauncher launcher = mock(ClientLauncher.class);
    private final GameExits exits = new GameExits();

    private static LaunchedClient client(long pid, OptionalLong restartOf, LaunchedClient.State state) {
        return new LaunchedClient(CLIENT, pid, "account", "name", 0, LaunchedClient.Kind.JAGEX,
                LaunchedClient.Origin.UI, Optional.empty(), restartOf, state, 0L, "", false,
                new LaunchedClient.Licence(LaunchedClient.LicenceState.OK, 0, Optional.empty()));
    }

    private void exit(long code, ExitReason reason) {
        exits.listener(launcher).accept(new LauncherEvent.ClientExited(CLIENT, code, reason));
    }

    private void exited(long code, ExitReason reason) {
        when(launcher.clients()).thenReturn(List.of(client(PID, OptionalLong.empty(),
                LaunchedClient.State.EXITED)));
        exit(code, reason);
    }

    // Access violation, fail-fast, breakpoint, and an access violation whose sign was extended.
    @ParameterizedTest
    @ValueSource(longs = {ACCESS_VIOLATION, 0xC000_0409L, 0x8000_0003L, 0xFFFF_FFFF_C000_0005L})
    void aCrashCode_isACrashOfThatProcess(long code) {
        exited(code, ExitReason.UNKNOWN);

        assertTrue(exits.hasCrashed(PID));
        assertFalse(exits.hasCrashed(NEXT_PID));
    }

    // A clean exit, an ordinary failure code, the window closed, ended from outside.
    @ParameterizedTest
    @ValueSource(longs = {0, 1, 0xC000_013AL, 0xFFFF_FFFFL, -1})
    void anyOtherCode_isNoCrash(long code) {
        exited(code, ExitReason.UNKNOWN);

        assertFalse(exits.hasCrashed(PID));
    }

    @Test
    void aClientThatWasStopped_didNotCrash_whateverItsCode() {
        exited(ACCESS_VIOLATION, ExitReason.STOPPED);

        assertFalse(exits.hasCrashed(PID));
    }

    @Test
    void aClientThatIsAlreadyRestarted_countsAgainstTheProcessThatExited() {
        when(launcher.clients()).thenReturn(List.of(client(NEXT_PID, OptionalLong.of(PID),
                LaunchedClient.State.INJECTED)));

        exit(ACCESS_VIOLATION, ExitReason.UNKNOWN);

        assertTrue(exits.hasCrashed(PID));
        assertFalse(exits.hasCrashed(NEXT_PID));
    }

    @Test
    void aPidThatIsUsedAgain_andExitsCleanly_isNoCrashAnyMore() {
        exited(ACCESS_VIOLATION, ExitReason.UNKNOWN);
        exited(0, ExitReason.UNKNOWN);

        assertFalse(exits.hasCrashed(PID));
    }

    @Test
    void aPidTheHostConnectsToAnew_isAnotherProcess_soItsCrashIsForgotten() {
        exited(ACCESS_VIOLATION, ExitReason.UNKNOWN);
        assertTrue(exits.hasCrashed(PID));

        exits.forget(PID);

        assertFalse(exits.hasCrashed(PID));
    }

    @Test
    void aLauncherThatCannotSayWhichProcess_leavesItUnknown() {
        when(launcher.clients()).thenThrow(mock(LauncherException.class));

        assertDoesNotThrow(() -> exit(ACCESS_VIOLATION, ExitReason.UNKNOWN));

        assertFalse(exits.hasCrashed(PID));
    }
}
