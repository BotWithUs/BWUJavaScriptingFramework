package com.botwithus.bot.cli.gui.pages.installed;

import com.botwithus.bot.api.ScriptCategory;

import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What Installed scripts says about a Store script no client has loaded. */
class NotLoadedTextTest {

    private static final InstalledScript NOT_LOADED = Rows.row("Div", ScriptCategory.DIVINATION,
            new Provenance(ScriptSource.STORE, false, Optional.empty(), Optional.empty(), Optional.empty(),
                    Optional.of("div")));

    @Test
    void theRow_saysNoClientHasIt_withoutBlamingARestart() {
        assertEquals("Store · not loaded on any client", ScriptRowPainter.subline(NOT_LOADED));
    }

    @Test
    void theNote_saysTheHostTriesAgain_andWhatToDoIfThatFails() {
        String note = DetailAboutTab.noteFor(NOT_LOADED);

        assertTrue(note.contains("After a restart the host tries to get it again"), note);
        assertTrue(note.endsWith("install it again from the Script Store."), note);
        assertFalse(note.contains("unloads"), note);
    }

    @Test
    void theFile_saysHeldInMemory_onlyWhileTheScriptIsLoaded() {
        Provenance loaded = Rows.store("Div", ScriptCategory.DIVINATION).provenance();

        assertEquals("none", DetailAboutTab.fileOf(NOT_LOADED.provenance(), "scripts/"));
        assertEquals("none: held in memory", DetailAboutTab.fileOf(loaded, "scripts/"));
    }

    @Test
    void aLoadedStoreScript_hasNoSuchNote() {
        assertEquals("", DetailAboutTab.noteFor(Rows.store("Div", ScriptCategory.DIVINATION)));
    }
}
