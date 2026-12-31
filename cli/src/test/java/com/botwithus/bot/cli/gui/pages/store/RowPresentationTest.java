package com.botwithus.bot.cli.gui.pages.store;

import com.botwithus.bot.api.ScriptCategory;
import com.botwithus.bot.core.sdn.SdnCatalogueEntry.Pricing;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a Store row says about a script that is not on any connected client, and what its button does. */
class RowPresentationTest {

    private static final RowState NEVER_INSTALLED = new RowState.NotInstalled(false);
    private static final RowState NOT_LOADED = new RowState.NotInstalled(true);

    private static StoreRow row(RowState state) {
        return new StoreRow("7", "Woodcutting", "", "", "", ScriptCategory.WOODCUTTING, Pricing.FREE, "", "1.0",
                "", true, false, false, state, false, false);
    }

    @Test
    void aScriptInstalledEarlier_saysNotLoaded_everywhereOnThePage() {
        StoreRow row = row(NOT_LOADED);

        assertEquals(new RowPresentation.StateLabel("Not loaded", RowPresentation.Tone.MUTED),
                RowPresentation.state(row));
        assertEquals("Not loaded · Free", RowPresentation.tileLine(row));
        assertEquals("not loaded", RowPresentation.onThisPc(row));
    }

    @Test
    void aScriptNeverInstalled_saysNotInstalled_everywhereOnThePage() {
        StoreRow row = row(NEVER_INSTALLED);

        assertEquals(new RowPresentation.StateLabel("Not installed", RowPresentation.Tone.MUTED),
                RowPresentation.state(row));
        assertEquals("Not installed · Free", RowPresentation.tileLine(row));
        assertEquals("not installed", RowPresentation.onThisPc(row));
    }

    @Test
    void theTabThatListsAScriptInstalledEarlier_readsAsItsRowDoes() {
        String row = RowPresentation.state(row(NOT_LOADED)).text();

        assertTrue(StoreTab.NOT_INSTALLED.admits(NOT_LOADED));
        assertEquals(row, StoreTab.NOT_INSTALLED.label());
        assertEquals(row, StoreTab.NOT_INSTALLED.heading());
    }

    @Test
    void bothStillOfferInstall() {
        assertEquals(RowPresentation.Action.INSTALL, RowPresentation.action(row(NOT_LOADED)));
        assertEquals(RowPresentation.Action.INSTALL, RowPresentation.action(row(NEVER_INSTALLED)));
    }

    @Test
    void theNotLoadedNote_saysTheHostTriesAgain_andNamesNoSingleCause() {
        String note = StoreDetail.NOT_LOADED_NOTE;

        assertTrue(note.contains("After a restart the host tries to get it again"), note);
        assertTrue(note.contains("each client that connects"), note);
        assertFalse(note.contains("until the host closes"), note);
    }

    @Test
    void theHeader_saysAnInstallIsKept() {
        assertEquals("Installs are kept for every client", StoreHeader.WHERE_INSTALLS_GO);
    }

    @Test
    void withNoCatalogue_onlyLoadedScriptsAreSaidToWork() {
        assertTrue(StoreNotice.STILL_WORK.contains("already loaded"), StoreNotice.STILL_WORK);
    }
}
