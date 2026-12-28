package com.botwithus.bot.core.impl;

import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a script is told when its host has no cache. */
class NoCacheMessageTest {

    private static final String START = "Config-type lookup requires NXTCache, and this host failed to open one. ";

    @Test
    void aWorkingDll_isNotBlamedForTheMissingCache() {
        String message = GameAPIImpl.noCacheMessage(Optional.empty());

        assertTrue(message.startsWith(START + "NXTCache.dll itself works; the game cache is what is missing"), message);
        assertTrue(message.contains("start the game once on this PC"), message);
    }

    @Test
    void aBrokenDll_isTheOnlyReasonGiven() {
        String message = GameAPIImpl.noCacheMessage(Optional.of("the DLL's fault"));

        assertEquals(START + "the DLL's fault", message);
        assertFalse(message.contains("start the game"), message);
    }
}
