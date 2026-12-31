package com.botwithus.bot.cli.gui.usermode;

import com.botwithus.bot.cli.gui.usermode.board.SubscriptionState;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** What the picker says about a subscribed script. */
class SubscriptionRowsTest {

    @Test
    void aScriptThisClientDoesNotHave_isNotLoaded_sinceItMayBeInstalled() {
        assertEquals("not loaded", SubscriptionRows.statusLabel(new SubscriptionState.NotInstalled()));
    }

    @Test
    void aScriptThisClientHas_isInstalled() {
        assertEquals("installed", SubscriptionRows.statusLabel(new SubscriptionState.Installed()));
    }
}
