package com.botwithus.bot.core.impl;

import com.botwithus.bot.api.input.KeyResult;
import com.botwithus.bot.api.runtime.ScriptRevokedException;
import com.botwithus.bot.core.rpc.RpcClient;
import com.botwithus.bot.core.rpc.RpcException;
import com.botwithus.bot.core.runtime.ManagementCallerTag;
import com.botwithus.bot.core.runtime.ScriptGate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Whose key it is. The agent knows only the pipe, which every script on a client
 * shares, so the host has to keep one script from releasing another's key and has to
 * release a key whose script is gone.
 */
class KeyHoldOwnershipTest {

    private static final String KEY_DOWN = "key_down";
    private static final String KEY_UP = "key_up";
    private static final String ALPHA = "Alpha";
    private static final String BETA = "Beta";
    private static final int VK_1 = 0x31;
    private static final int CAP_MS = 2_000;
    private static final long FIRST_RUN = 1L;
    private static final long SECOND_RUN = 2L;

    private final ScriptGate gate = new ScriptGate();
    private final ManagementCallerTag managementTag = new ManagementCallerTag();
    private RpcClient rpc;
    private GameAPIImpl api;

    @BeforeEach
    void build() {
        rpc = mock(RpcClient.class);
        when(rpc.callSync(eq(KEY_DOWN), anyMap())).thenReturn(Map.of("held", true));
        when(rpc.callSync(eq(KEY_UP), anyMap())).thenReturn(Map.of("released", true));
        api = new GameAPIImpl(rpc);
        api.setScriptGate(gate);
        api.setManagementCallerTag(managementTag);
    }

    private <T> T as(String script, Supplier<T> call) {
        gate.enter(script);
        try {
            return call.get();
        } finally {
            gate.exit();
        }
    }

    private KeyResult holdAs(String script) {
        return as(script, () -> api.holdKey(VK_1, CAP_MS));
    }

    private void verifyKeyUps(int count) {
        verify(rpc, times(count)).callSync(KEY_UP, Map.of());
    }

    @Test
    @DisplayName("a script cannot release a key another script holds; the holder still can")
    void releaseKey_byAnotherScript_leavesTheKeyDown() {
        holdAs(ALPHA);

        assertFalse(as(BETA, api::releaseKey));
        verifyKeyUps(0);
        assertTrue(as(ALPHA, api::releaseKey));
        verifyKeyUps(1);
    }

    @Test
    @DisplayName("a hold the agent refused does not take over the record of the one in place")
    void refusedHold_keepsTheHolder() {
        holdAs(ALPHA);
        when(rpc.callSync(eq(KEY_DOWN), anyMap())).thenReturn(Map.of("held", false));

        assertEquals(KeyResult.NOT_SENT, holdAs(BETA));

        assertFalse(as(BETA, api::releaseKey));
        assertTrue(as(ALPHA, api::releaseKey));
    }

    @Test
    @DisplayName("a hold after an earlier one ended by itself belongs to the new holder")
    void newHold_replacesAnExpiredOne() {
        holdAs(ALPHA);
        holdAs(BETA);

        api.releaseGameUi(ALPHA);
        verifyKeyUps(0);
        assertTrue(as(BETA, api::releaseKey));
    }

    @Test
    @DisplayName("a script's end releases its own key, once")
    void release_releasesTheOwnersKeyOnce() {
        holdAs(ALPHA);

        api.releaseGameUi(BETA);
        verifyKeyUps(0);
        api.releaseGameUi(ALPHA);
        api.releaseGameUi(ALPHA);
        verifyKeyUps(1);
    }

    @Test
    @DisplayName("a script that released its key, or never held one, costs no call when it ends")
    void release_withoutAHold_sendsNothing() {
        holdAs(ALPHA);
        as(ALPHA, api::releaseKey);

        api.releaseGameUi(ALPHA);

        verifyKeyUps(1);
    }

    @Test
    @DisplayName("the late cleanup of an old run leaves the key of the run that replaced it")
    void release_ofAnOldRun_isIgnored() {
        api.openGameUi(ALPHA, FIRST_RUN);
        api.openGameUi(ALPHA, SECOND_RUN);
        holdAs(ALPHA);

        api.releaseGameUi(ALPHA, FIRST_RUN);
        verifyKeyUps(0);
        api.releaseGameUi(ALPHA, SECOND_RUN);
        verifyKeyUps(1);
    }

    @Test
    @DisplayName("a thread left behind by an ended run cannot press a key, until the script runs again")
    void holdKey_afterTheRunEnded_isRefused() {
        api.openGameUi(ALPHA, FIRST_RUN);
        api.releaseGameUi(ALPHA, FIRST_RUN);

        assertThrows(IllegalStateException.class, () -> holdAs(ALPHA));
        verify(rpc, never()).callSync(eq(KEY_DOWN), anyMap());

        api.openGameUi(ALPHA, SECOND_RUN);
        assertEquals(KeyResult.SENT, holdAs(ALPHA));
    }

    @Test
    @DisplayName("a revoked script's key is released as the host, which the gate lets through")
    void release_ofARevokedScript_runsUntagged() {
        holdAs(ALPHA);
        gate.revoke(ALPHA);
        when(rpc.callSync(eq(KEY_UP), anyMap())).thenAnswer(call -> {
            assertNull(gate.current(), "the gate would refuse a call tagged as the revoked script");
            return Map.of("released", true);
        });

        gate.enter(ALPHA);
        api.releaseGameUi(ALPHA);

        assertEquals(ALPHA, gate.current(), "the thread's own tag is put back");
        verifyKeyUps(1);
        assertThrows(ScriptRevokedException.class, () -> holdAs(ALPHA));
    }

    @Test
    @DisplayName("a failed release does not stop the rest of the script's cleanup")
    void release_whenKeyUpFails_doesNotThrow() {
        holdAs(ALPHA);
        when(rpc.callSync(eq(KEY_UP), anyMap())).thenThrow(new RpcException("pipe gone"));

        assertDoesNotThrow(() -> api.releaseGameUi(ALPHA));
    }

    @Test
    @DisplayName("a management script owns its key like any script, and cannot press one once revoked")
    void managementScript_ownsItsKey() {
        String owner = ManagementCallerTag.ownerOf("Manager", FIRST_RUN);
        managementTag.enter(owner);
        try {
            api.holdKey(VK_1, CAP_MS);
            assertFalse(as(ALPHA, api::releaseKey));

            api.releaseGameUi(owner, FIRST_RUN);
            verifyKeyUps(1);

            String revoked = ManagementCallerTag.ownerOf("Manager", SECOND_RUN);
            managementTag.enter(revoked);
            managementTag.revoke(revoked);
            assertThrows(IllegalStateException.class, () -> api.holdKey(VK_1, CAP_MS));
        } finally {
            managementTag.exit();
        }
        verify(rpc, times(1)).callSync(eq(KEY_DOWN), anyMap());
    }
}
