package com.botwithus.bot.cli.gui.usermode;

import com.botwithus.bot.api.ScriptCategory;
import com.botwithus.bot.cli.gui.usermode.board.ScriptEntry;
import com.botwithus.bot.cli.gui.usermode.board.SubscriptionGroup;
import com.botwithus.bot.cli.gui.usermode.board.SubscriptionState;

import imgui.flag.ImGuiKey;
import imgui.flag.ImGuiMouseButton;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.stream.IntStream;

import static com.botwithus.bot.cli.gui.usermode.PickerRig.listed;
import static com.botwithus.bot.cli.gui.usermode.PickerRig.script;
import static com.botwithus.bot.cli.gui.usermode.PickerRig.subscription;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A double click in the script picker starts the script both presses landed on, and
 * otherwise nothing. Where nothing may start, the test also checks that ImGui did
 * report a double click: it goes by time and distance alone.
 */
class ScriptPickerDoubleClickTest {

    private static final SubscriptionGroup NO_SUBSCRIPTIONS = new SubscriptionGroup.Hidden();
    private static final int COOK = 10;
    private static final int FISHER = 20;
    private static final int MINER = 30;
    private static final List<ScriptEntry> SCRIPTS =
            List.of(script(COOK, "Cook"), script(FISHER, "Fisher"), script(MINER, "Miner"));
    private static final int LONG_LIST = 20;
    /** Takes the pointer from one script to the middle of another, not into the gap between two. */
    private static final int SCROLL_NOTCHES = 2;
    /** Inside the first row of a list with no headings, measured from the list's top. */
    private static final float FIRST_ROW_PX = 30f;

    private static PickerRig local() {
        return new PickerRig(SCRIPTS, NO_SUBSCRIPTIONS);
    }

    private static SubscriptionState installed() {
        return new SubscriptionState.Installed();
    }

    private static SubscriptionState notInstalled() {
        return new SubscriptionState.NotInstalled();
    }

    /** Nothing started although ImGui reported a double click; the last press highlighted {@code row}. */
    private static void assertOnlyHighlighted(PickerRig rig, String row) {
        assertEquals(1, rig.mouse().doubleClicks(), "ImGui reported a double click");
        assertEquals(List.of(), rig.started());
        assertTrue(rig.isOpen());
        rig.key(ImGuiKey.Enter);
        assertEquals(List.of(row), rig.started(), "the press highlighted the row under the pointer");
    }

    // ── Starts ─────────────────────────────────────────────────────────────

    @ParameterizedTest
    @ValueSource(ints = {COOK, FISHER, MINER})
    void doubleClick_onALocalScript_startsItAndCloses(int key) {
        try (PickerRig rig = local()) {
            rig.toRow(script(key));
            rig.openAfterWait();
            rig.doubleClick();
            assertEquals(List.of(script(key)), rig.started());
            assertEquals(PickerRig.CLIENT, rig.picks().getFirst().client());
            assertFalse(rig.picks().getFirst().reviewSettings());
            assertFalse(rig.isOpen());
        }
    }

    @Test
    void doubleClick_onAnInstalledSubscription_startsItAndCloses() {
        try (PickerRig rig = new PickerRig(SCRIPTS,
                listed(subscription("a", "Alpha", installed()), subscription("b", "Beta", installed())))) {
            rig.toRow(subscription("b"));
            rig.openAfterWait();
            rig.doubleClick();
            assertEquals(List.of(subscription("b")), rig.started());
            assertFalse(rig.isOpen());
        }
    }

    @Test
    void doubleClick_onASubscriptionToInstall_startsItOnceAndStaysOpen() {
        try (PickerRig rig = new PickerRig(SCRIPTS,
                listed(subscription("a", "Alpha", notInstalled()), subscription("b", "Beta", notInstalled())))) {
            rig.toRow(subscription("b"));
            rig.openAfterWait();
            rig.doubleClick();
            assertEquals(List.of(subscription("b")), rig.started());
            assertTrue(rig.isOpen());
            rig.doubleClick();
            assertEquals(List.of(subscription("b")), rig.started(), "a third and a fourth click start nothing more");
        }
    }

    @Test
    void doubleClick_onASubscriptionThatFinishesInstallingBetween_startsIt() {
        try (PickerRig rig = new PickerRig(SCRIPTS,
                listed(subscription("a", "Alpha", installed()), subscription("b", "Beta", notInstalled())))) {
            rig.toRow(subscription("b"));
            rig.openAfterWait();
            rig.mouse().click();
            rig.show(listed(subscription("a", "Alpha", installed()), subscription("b", "Beta", installed())));
            rig.mouse().click();
            assertEquals(List.of(subscription("b")), rig.started());
        }
    }

    @Test
    void doubleClick_withTheHighlightMovedBetween_startsTheScriptUnderThePointer() {
        try (PickerRig rig = local()) {
            rig.toRow(script(COOK));
            rig.openAfterWait();
            rig.mouse().click();
            rig.key(ImGuiKey.DownArrow);
            rig.mouse().click();
            assertEquals(List.of(script(COOK)), rig.started());
        }
    }

    @Test
    void doubleClick_withReviewTicked_passesItOn() {
        try (PickerRig rig = new PickerRig(List.of(script(COOK, "Cook", ScriptCategory.UNCATEGORIZED, 2),
                script(FISHER, "Fisher", ScriptCategory.UNCATEGORIZED, 2)), NO_SUBSCRIPTIONS)) {
            float fisher = rig.topOf(script(FISHER)) + 1f;
            rig.openAfterWait();
            rig.toReview();
            rig.mouse().click();
            rig.toList(fisher);
            rig.doubleClick();
            assertEquals(List.of(script(FISHER)), rig.started());
            assertTrue(rig.picks().getFirst().reviewSettings());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {3, 4, 5})
    void manyFastClicks_onOneScript_startItOnce(int clicks) {
        try (PickerRig rig = local()) {
            rig.toRow(script(FISHER));
            rig.openAfterWait();
            IntStream.range(0, clicks).forEach(i -> rig.mouse().click());
            assertEquals(List.of(script(FISHER)), rig.started());
        }
    }

    // ── Starts nothing: the first press was elsewhere ──────────────────────

    @Test
    void secondClick_ofTheOneThatOpenedThePicker_startsNothing() {
        try (PickerRig rig = local()) {
            float miner = rig.topOf(script(MINER));
            rig.toList(miner);
            rig.mouse().press(ImGuiMouseButton.Left);
            rig.open();
            rig.mouse().release(ImGuiMouseButton.Left);
            rig.toList(miner);
            rig.mouse().click();
            assertOnlyHighlighted(rig, script(MINER));
        }
    }

    @Test
    void fastClicks_onNeighbouringScripts_startNothing() {
        try (PickerRig rig = local()) {
            float fisher = rig.topOf(script(FISHER));
            float cook = rig.lastOf(script(COOK), fisher);
            rig.openAfterWait();
            rig.toList(cook);
            rig.mouse().click();
            rig.toList(fisher);
            rig.mouse().click();
            assertOnlyHighlighted(rig, script(FISHER));
        }
    }

    @Test
    void fastClicks_onNeighbouringScriptsOfOneName_startNothing() {
        try (PickerRig rig = new PickerRig(List.of(script(COOK, "Same"), script(FISHER, "Same")), NO_SUBSCRIPTIONS)) {
            float second = rig.topOf(script(FISHER));
            float first = rig.lastOf(script(COOK), second);
            rig.openAfterWait();
            rig.toList(first);
            rig.mouse().click();
            rig.toList(second);
            rig.mouse().click();
            assertOnlyHighlighted(rig, script(FISHER));
        }
    }

    @Test
    void fastClicks_betweenTwoScriptsAndThenOnOne_startNothing() {
        try (PickerRig rig = local()) {
            float fisher = rig.topOf(script(FISHER));
            rig.openAfterWait();
            rig.toList(fisher - 1f);
            rig.mouse().click();
            rig.toList(fisher);
            rig.mouse().click();
            assertOnlyHighlighted(rig, script(FISHER));
        }
    }

    @Test
    void fastClicks_onTheHeadingAndThenOnAScript_startNothing() {
        try (PickerRig rig = local()) {
            float cook = rig.topOf(script(COOK));
            rig.openAfterWait();
            rig.toList(cook - 1f);
            rig.mouse().click();
            rig.toList(cook);
            rig.mouse().click();
            assertOnlyHighlighted(rig, script(COOK));
        }
    }

    /** A script, then just off it, then the script again: the last two presses are the double click. */
    @Test
    void slowClickOnAScript_thenFastClicksOffItAndOnIt_startNothing() {
        try (PickerRig rig = local()) {
            float fisher = rig.topOf(script(FISHER));
            rig.openAfterWait();
            rig.toList(fisher);
            rig.mouse().click();
            rig.mouse().waitOutDoubleClick();
            rig.toList(fisher - 1f);
            rig.mouse().click();
            rig.toList(fisher);
            rig.mouse().click();
            assertOnlyHighlighted(rig, script(FISHER));
        }
    }

    /** These lie too far from any row for ImGui to report a double click. */
    @Test
    void fastClicks_onTheSearchBoxAndThenOnAScript_startNothing() {
        try (PickerRig rig = local()) {
            float miner = rig.topOf(script(MINER));
            rig.openAfterWait();
            rig.toSearchBox();
            rig.mouse().click();
            rig.toList(miner);
            rig.mouse().click();
            assertEquals(List.of(), rig.started());
            rig.key(ImGuiKey.Enter);
            assertEquals(List.of(script(MINER)), rig.started());
        }
    }

    @Test
    void fastClicks_onACategoryAndThenOnAScript_startNothing() {
        try (PickerRig rig = new PickerRig(List.of(script(COOK, "Cook", ScriptCategory.COMBAT, 0),
                script(FISHER, "Fisher", ScriptCategory.MINING, 0),
                script(MINER, "Miner", ScriptCategory.MINING, 0)), NO_SUBSCRIPTIONS)) {
            rig.openAfterWait();
            rig.toPill("Mining", "All", "Combat");
            rig.mouse().click();
            rig.toList(rig.listTop() + FIRST_ROW_PX);
            rig.mouse().click();
            assertEquals(List.of(), rig.started());
            rig.key(ImGuiKey.Enter);
            assertEquals(List.of(script(FISHER)), rig.started(), "the first of the category, not of the whole list");
        }
    }

    // ── Starts nothing: another script came under the pointer ──────────────

    @Test
    void doubleClick_withTheListFilteredBetween_startsNothing() {
        try (PickerRig rig = local()) {
            rig.toRow(script(COOK));
            rig.openAfterWait();
            rig.mouse().click();
            rig.search("miner");
            rig.mouse().click();
            assertOnlyHighlighted(rig, script(MINER));
        }
    }

    @Test
    void doubleClick_withTheListScrolledBetween_startsNothing() {
        List<ScriptEntry> many = IntStream.range(0, LONG_LIST).mapToObj(i -> script(i, "Script " + i)).toList();
        try (PickerRig rig = new PickerRig(many, NO_SUBSCRIPTIONS)) {
            rig.toRow(script(1));
            rig.openAfterWait();
            rig.mouse().click();
            rig.mouse().wheelDown(SCROLL_NOTCHES);
            rig.mouse().click();
            assertEquals(1, rig.mouse().doubleClicks());
            assertEquals(List.of(), rig.started());
            rig.key(ImGuiKey.Enter);
            assertEquals(1, rig.started().size());
            assertFalse(rig.started().contains(script(1)), "the list had scrolled: " + rig.started());
        }
    }

    @Test
    void doubleClick_withSubscriptionsArrivingBetween_startsNothing() {
        try (PickerRig rig = new PickerRig(SCRIPTS, NO_SUBSCRIPTIONS)) {
            rig.toRow(script(COOK));
            rig.openAfterWait();
            rig.mouse().click();
            rig.show(listed(subscription("a", "Alpha", installed())));
            rig.mouse().click();
            assertOnlyHighlighted(rig, subscription("a"));
        }
    }

    /** A subscription's id and a local script's key are different things, even when they read the same. */
    @Test
    void doubleClick_withASubscriptionReplacedByALocalScriptBetween_startsNothing() {
        SubscriptionGroup subscribed = listed(subscription(String.valueOf(COOK), "Cook", installed()));
        try (PickerRig rig = new PickerRig(SCRIPTS, subscribed)) {
            rig.toRow(subscription(String.valueOf(COOK)));
            rig.openAfterWait();
            rig.mouse().click();
            rig.show(NO_SUBSCRIPTIONS);
            rig.mouse().click();
            assertOnlyHighlighted(rig, script(COOK));
        }
    }

    @Test
    void doubleClick_acrossTwoOpenings_startsNothing() {
        try (PickerRig rig = local()) {
            float fisher = rig.topOf(script(FISHER));
            rig.openAfterWait();
            rig.toList(fisher);
            rig.mouse().click();
            rig.key(ImGuiKey.Escape);
            assertFalse(rig.isOpen());
            rig.open();
            rig.toList(fisher);
            rig.toList(fisher);
            rig.mouse().click();
            assertOnlyHighlighted(rig, script(FISHER));
        }
    }

    @Test
    void doubleClick_onASubscriptionBeingInstalled_startsNothing() {
        try (PickerRig rig = new PickerRig(SCRIPTS,
                listed(subscription("a", "Alpha", installed()), subscription("b", "Beta", installed())))) {
            rig.toRow(subscription("b"));
            rig.show(listed(subscription("a", "Alpha", installed()),
                    subscription("b", "Beta", new SubscriptionState.Installing())));
            rig.openAfterWait();
            rig.doubleClick();
            assertEquals(1, rig.mouse().doubleClicks());
            assertEquals(List.of(), rig.started());
            assertTrue(rig.isOpen());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {ImGuiMouseButton.Right, ImGuiMouseButton.Middle})
    void doubleClick_ofAnotherButton_doesNothing(int button) {
        try (PickerRig rig = local()) {
            rig.toRow(script(MINER));
            rig.openAfterWait();
            rig.mouse().click(button);
            rig.mouse().click(button);
            assertEquals(List.of(), rig.started());
            rig.key(ImGuiKey.Enter);
            assertEquals(List.of(script(COOK)), rig.started(), "the highlight did not move");
        }
    }

    // ── Everything else is as it was ───────────────────────────────────────

    @Test
    void slowClicks_onOneScript_onlyHighlightIt() {
        try (PickerRig rig = local()) {
            rig.toRow(script(MINER));
            rig.openAfterWait();
            rig.mouse().click();
            rig.mouse().waitOutDoubleClick();
            rig.mouse().click();
            assertEquals(0, rig.mouse().doubleClicks());
            assertEquals(List.of(), rig.started());
            rig.toStartButton();
            rig.mouse().click();
            assertEquals(List.of(script(MINER)), rig.started());
            assertFalse(rig.isOpen());
        }
    }

    @Test
    void arrowsAndEnter_startTheHighlightedScript() {
        try (PickerRig rig = local()) {
            rig.openAfterWait();
            rig.key(ImGuiKey.DownArrow);
            rig.key(ImGuiKey.DownArrow);
            rig.key(ImGuiKey.UpArrow);
            rig.key(ImGuiKey.Enter);
            assertEquals(List.of(script(FISHER)), rig.started());
            assertFalse(rig.isOpen());
        }
    }

    @Test
    void searchAndEnter_startTheFirstMatch() {
        try (PickerRig rig = local()) {
            rig.openAfterWait();
            rig.type("miner");
            rig.key(ImGuiKey.Enter);
            assertEquals(List.of(script(MINER)), rig.started());
        }
    }

    @Test
    void escape_closesAndStartsNothing() {
        try (PickerRig rig = local()) {
            rig.toRow(script(MINER));
            rig.openAfterWait();
            rig.mouse().click();
            rig.key(ImGuiKey.Escape);
            assertEquals(List.of(), rig.started());
            assertFalse(rig.isOpen());
        }
    }
}
