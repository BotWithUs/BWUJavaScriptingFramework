package com.botwithus.bot.cli;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Two calls on one connection, the second arriving while the first is looking. The
 * second runs inside the first's look, which fixes the order without a sleep.
 * {@link StoreInstallsStickTest} covers the rest over real collaborators.
 */
class StoreWaitsTest {

    private static final String FIRST = "First";
    private static final String SECOND = "Second";
    private static final String ACCOUNT_NAME = "Zezima";

    private final CliContext ctx = mock(CliContext.class);
    private final Connection conn = mock(Connection.class);
    /** Each look's names, and "end" when it is over, in the order they happened. */
    private final List<String> looks = new ArrayList<>();
    private Runnable duringFirstLook = () -> { };
    private boolean isFailing;
    private final StoreWaits waits = new StoreWaits(ctx, this::look);

    @BeforeEach
    void setUp() {
        when(ctx.storeRestorer()).thenReturn(Optional.empty());
        when(ctx.getConnections()).thenReturn(List.of(conn));
        when(ctx.out()).thenReturn(new PrintStream(OutputStream.nullOutputStream()));
    }

    private List<String> look(Connection on, List<String> names, String displayName) {
        looks.addAll(names);
        if (names.contains(FIRST)) {
            duringFirstLook.run();
        }
        looks.add("end");
        if (isFailing) {
            throw new IllegalStateException("look failed for " + names);
        }
        return List.of();
    }

    private void call(String name) {
        waits.startOrWait(conn, List.of(name), ACCOUNT_NAME);
    }

    /** Fails if two threads may look at once (the looks nest) or if the note is ignored (one look). */
    @Test
    void aCallDuringALook_waitsForItsEnd_thenGetsItsOwn() {
        duringFirstLook = () -> call(SECOND);

        call(FIRST);

        assertEquals(List.of(FIRST, "end", SECOND, "end"), looks);
    }

    /** Fails if a look that throws takes the note down with it, or if a failing starter is retried for good. */
    @Test
    void aCallDuringALookThatThrows_stillGetsItsOwn_andTheFirstFailureIsThrown() {
        duringFirstLook = () -> call(SECOND);
        isFailing = true;

        IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> call(FIRST));

        assertEquals("look failed for [" + FIRST + "]", thrown.getMessage());
        assertEquals(1, thrown.getSuppressed().length);
        assertEquals(List.of(FIRST, "end", SECOND, "end"), looks);
        isFailing = false;
        call(SECOND);
        assertEquals(List.of(FIRST, "end", SECOND, "end", SECOND, "end"), looks, "the wait is free again");
    }

    /** Fails without the check: the look runs and the closed connection keeps a wait nothing will end. */
    @Test
    void aConnectionClosedBeforeItsWaitWasInPlace_isNotLookedAt() {
        when(ctx.getConnections()).thenReturn(List.of());

        call(FIRST);

        assertEquals(List.of(), looks);
        assertEquals(List.of(), waits.awaited(conn));
    }
}
