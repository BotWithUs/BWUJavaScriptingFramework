package com.botwithus.bot.cli.gui.usermode;

import com.botwithus.bot.api.ScriptCategory;
import com.botwithus.bot.cli.gui.usermode.board.ScriptEntry;
import com.botwithus.bot.cli.gui.usermode.board.ScriptInfo;
import com.botwithus.bot.cli.gui.usermode.board.SubscriptionEntry;
import com.botwithus.bot.cli.gui.usermode.board.SubscriptionGroup;
import com.botwithus.bot.cli.gui.usermode.board.SubscriptionState;

import imgui.ImGui;
import imgui.flag.ImGuiKey;
import imgui.flag.ImGuiMouseButton;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static com.botwithus.bot.cli.gui.usermode.PickerRig.listed;
import static com.botwithus.bot.cli.gui.usermode.PickerRig.script;
import static com.botwithus.bot.cli.gui.usermode.PickerRig.subscription;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * After a click anywhere in the script picker the user can go on typing, and a click
 * that quickly follows another one still counts.
 *
 * <p>The search text is typed in two halves, one before the click and one after it. Only
 * both together find {@link #MINER}: the first half alone, and the second half alone,
 * both find {@link #MINTER} first.</p>
 */
class ScriptPickerKeyboardAfterClickTest {

    private static final int MINTER = 0;
    private static final int MINER = 1;
    private static final int FISHER = 2;
    private static final int FIRST_OF_MANY = 100;
    private static final int MANY = 30;
    private static final int SETTINGS = 2;
    private static final String FIRST_HALF = "min";
    private static final String SECOND_HALF = "er";
    private static final List<ScriptEntry> SCRIPTS = List.of(script(MINTER, "Minter", ScriptCategory.COMBAT, SETTINGS),
            script(MINER, "Miner", ScriptCategory.COMBAT, SETTINGS),
            script(FISHER, "Fisher", ScriptCategory.MINING, SETTINGS));
    private static final List<ScriptEntry> LONG_LIST = Stream.concat(SCRIPTS.stream(),
            IntStream.range(FIRST_OF_MANY, FIRST_OF_MANY + MANY)
                    .mapToObj(key -> script(key, "Mint " + key, ScriptCategory.COMBAT, 0))).toList();
    private static final List<ScriptEntry> LONG_DETAILS = List.of(new ScriptEntry(MINTER, new ScriptInfo("Minter", "",
                    "1.0", ScriptCategory.COMBAT, "Makes coins. ".repeat(200), 0, false)), SCRIPTS.get(MINER));
    private static final SubscriptionGroup NONE = new SubscriptionGroup.Hidden();
    /** The frames a click takes to give the search box the keyboard. */
    private static final int FOCUS_FRAMES = 2;
    /** More frames than two clicks queued together are spread over. */
    private static final int QUEUE_FRAMES = 20;
    /** Inside the first and the second row of a list with one heading, measured from the list's top. */
    private static final float FIRST_ROW_PX = 50f;
    private static final float SECOND_ROW_PX = 95f;
    /** Inside the line under the heading of the subscriptions. */
    private static final float NOTE_PX = 32f;
    private static final float EMPTY_PX = 250f;
    private static final float DRAG_PX = 60f;

    /** One thing a user does with the mouse, and the picker it is done in. */
    private enum Click {
        SCRIPT_ROW(rig -> click(rig, r -> r.toList(r.listTop() + FIRST_ROW_PX))),
        EMPTY_LIST_SPACE(rig -> click(rig, r -> r.toList(r.listTop() + EMPTY_PX))),
        BESIDE_THE_TITLE(rig -> click(rig, PickerRig::toTitleBar)),
        DETAILS(rig -> click(rig, r -> r.toDetails(r.listTop() + FIRST_ROW_PX))),
        REVIEW_CHECKBOX(rig -> click(rig, PickerRig::toReview)),
        CATEGORY(rig -> click(rig, r -> r.toPill("Combat", "All"))),
        SUBSCRIPTION_ROW(SCRIPTS, subscribed(new SubscriptionState.NotInstalled(), false),
                rig -> click(rig, r -> r.toList(r.listTop() + FIRST_ROW_PX))),
        SUBSCRIPTION_NOTE(SCRIPTS, subscribed(new SubscriptionState.NotInstalled(), true),
                rig -> click(rig, r -> r.toList(r.listTop() + NOTE_PX))),
        DISABLED_START(SCRIPTS, subscribed(new SubscriptionState.Installing(), false),
                rig -> click(rig, PickerRig::toStartButton)),
        LIST_SCROLLBAR(LONG_LIST, NONE, rig -> drag(rig, r -> r.toListScrollbar(0f),
                r -> r.toListScrollbar(DRAG_PX))),
        DETAILS_SCROLLBAR(LONG_DETAILS, NONE, rig -> drag(rig, r -> r.toDetailsScrollbar(0f),
                r -> r.toDetailsScrollbar(DRAG_PX))),
        OFF_A_ROW(rig -> drag(rig, r -> r.toList(r.listTop() + FIRST_ROW_PX), PickerRig::toTitleBar)),
        OFF_A_CATEGORY(rig -> drag(rig, r -> r.toPill("Mining", "All", "Combat"), PickerRig::toTitleBar)),
        OFF_THE_CHECKBOX(rig -> drag(rig, PickerRig::toReview, PickerRig::toTitleBar)),
        OFF_START(rig -> drag(rig, PickerRig::toStartButton, PickerRig::toTitleBar)),
        OFF_CANCEL(rig -> drag(rig, PickerRig::toCancelButton, PickerRig::toTitleBar)),
        OFF_CLOSE(rig -> drag(rig, PickerRig::toCloseButton, PickerRig::toTitleBar)),
        OUT_OF_THE_PICKER(rig -> drag(rig, r -> r.toList(r.listTop() + EMPTY_PX), PickerRig::toOutside)),
        OUT_OF_THE_SEARCH_BOX(rig -> drag(rig, PickerRig::toSearchBox, PickerRig::toOutside)),
        RIGHT_ON_A_ROW(rig -> other(rig, ImGuiMouseButton.Right)),
        MIDDLE_ON_A_ROW(rig -> other(rig, ImGuiMouseButton.Middle));

        private final List<ScriptEntry> scripts;
        private final SubscriptionGroup group;
        private final Consumer<PickerRig> gesture;

        Click(Consumer<PickerRig> gesture) {
            this(SCRIPTS, NONE, gesture);
        }

        Click(List<ScriptEntry> scripts, SubscriptionGroup group, Consumer<PickerRig> gesture) {
            this.scripts = scripts;
            this.group = group;
            this.gesture = gesture;
        }

        private static SubscriptionGroup subscribed(SubscriptionState state, boolean isStale) {
            SubscriptionEntry entry = subscription("a", "Mint alpha", state);
            return isStale ? new SubscriptionGroup.Listed(List.of(entry), true) : listed(entry);
        }

        private static void click(PickerRig rig, Consumer<PickerRig> aim) {
            drag(rig, aim, r -> { });
        }

        private static void drag(PickerRig rig, Consumer<PickerRig> from, Consumer<PickerRig> to) {
            from.accept(rig);
            rig.mouse().press(ImGuiMouseButton.Left);
            to.accept(rig);
            rig.mouse().release(ImGuiMouseButton.Left);
        }

        private static void other(PickerRig rig, int button) {
            rig.toList(rig.listTop() + FIRST_ROW_PX);
            rig.mouse().press(button);
            rig.mouse().release(button);
        }
    }

    /** What the second of two quick clicks lands on. */
    private enum Second {
        START(PickerRig::toStartButton, rig -> assertEquals(List.of(script(MINTER)), rig.started())),
        CANCEL(PickerRig::toCancelButton, rig -> {
            assertFalse(rig.isOpen());
            assertEquals(List.of(), rig.started());
        }),
        CLOSE(PickerRig::toCloseButton, rig -> {
            assertFalse(rig.isOpen());
            assertEquals(List.of(), rig.started());
        }),
        CATEGORY(rig -> rig.toPill("Mining", "All", "Combat"), rig -> {
            rig.key(ImGuiKey.Enter);
            assertEquals(List.of(script(FISHER)), rig.started());
        });

        private final Consumer<PickerRig> aim;
        private final Consumer<PickerRig> check;

        Second(Consumer<PickerRig> aim, Consumer<PickerRig> check) {
            this.aim = aim;
            this.check = check;
        }
    }

    private static PickerRig open(List<ScriptEntry> scripts, SubscriptionGroup group) {
        PickerRig rig = new PickerRig(scripts, group);
        rig.openAfterWait();
        return rig;
    }

    private static PickerRig open() {
        return open(SCRIPTS, NONE);
    }

    private static void clickAt(PickerRig rig, float fromListTop) {
        rig.toList(rig.listTop() + fromListTop);
        rig.mouse().press(ImGuiMouseButton.Left);
        rig.mouse().release(ImGuiMouseButton.Left);
    }

    /** Draws {@code frames} frames and then one with a press at {@code aim}, which stays down. */
    private static void pressAfter(PickerRig rig, int frames, Consumer<PickerRig> aim) {
        rig.frames(frames);
        rig.queue(() -> aim.accept(rig));
        rig.mouse().press(ImGuiMouseButton.Left);
    }

    private static void typeTheRestAndStart(PickerRig rig, int expected) {
        rig.frames(FOCUS_FRAMES);
        rig.type(SECOND_HALF);
        rig.key(ImGuiKey.Enter);
        assertEquals(List.of(script(expected)), rig.started());
    }

    @ParameterizedTest
    @EnumSource(Click.class)
    void typing_afterAClick_addsToTheTextAndStartsThatScript(Click click) {
        try (PickerRig rig = open(click.scripts, click.group)) {
            rig.type(FIRST_HALF);
            click.gesture.accept(rig);
            typeTheRestAndStart(rig, MINER);
        }
    }

    @Test
    void letterTyped_inTheFrameOfAPress_isKept() {
        try (PickerRig rig = open()) {
            rig.type(FIRST_HALF);
            rig.toTitleBar();
            rig.queue(() -> rig.type(SECOND_HALF));
            rig.mouse().press(ImGuiMouseButton.Left);
            rig.key(ImGuiKey.Enter);
            assertEquals(List.of(script(MINER)), rig.started());
        }
    }

    // ── A click outside the picker takes the keyboard, as it always did ────

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void typing_afterAPressOutside_goesNowhere(boolean isReleasedInside) {
        try (PickerRig rig = open()) {
            rig.type(FIRST_HALF);
            rig.toOutside();
            rig.mouse().press(ImGuiMouseButton.Left);
            if (isReleasedInside) {
                rig.toList(rig.listTop() + SECOND_ROW_PX);
            }
            rig.mouse().release(ImGuiMouseButton.Left);
            typeTheRestAndStart(rig, MINTER);
        }
    }

    @Test
    void typing_afterAPressOutsideRightAfterAClickInside_goesNowhere() {
        try (PickerRig rig = open()) {
            rig.type(FIRST_HALF);
            clickAt(rig, FIRST_ROW_PX);
            pressAfter(rig, 0, PickerRig::toOutside);
            rig.toList(rig.listTop() + SECOND_ROW_PX);
            rig.mouse().release(ImGuiMouseButton.Left);
            typeTheRestAndStart(rig, MINTER);
        }
    }

    /** The search box takes the keyboard in the frame of this press, which is not the picker's to keep. */
    @Test
    void typing_afterAPressOutsideTwoFramesAfterACategory_stillWorks() {
        try (PickerRig rig = open()) {
            rig.type(FIRST_HALF);
            Click.CATEGORY.gesture.accept(rig);
            pressAfter(rig, 1, PickerRig::toOutside);
            rig.mouse().release(ImGuiMouseButton.Left);
            typeTheRestAndStart(rig, MINER);
        }
    }

    // ── A click that quickly follows another one ───────────────────────────

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3, 4})
    void doubleClick_onAScript_startsIt(int framesBetween) {
        try (PickerRig rig = open()) {
            clickAt(rig, SECOND_ROW_PX);
            pressAfter(rig, framesBetween, r -> { });
            assertEquals(List.of(script(MINER)), rig.started());
        }
    }

    @Test
    void doubleClick_duringOneSlowFrame_startsTheScript() {
        try (PickerRig rig = open()) {
            rig.toList(rig.listTop() + SECOND_ROW_PX);
            rig.queue(() -> {
                rig.mouse().click();
                rig.mouse().click();
            });
            rig.frames(QUEUE_FRAMES);
            assertEquals(List.of(script(MINER)), rig.started());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3, 4})
    void clicks_onTwoScripts_highlightTheSecond(int framesBetween) {
        try (PickerRig rig = open()) {
            clickAt(rig, FIRST_ROW_PX);
            pressAfter(rig, framesBetween, r -> r.toList(r.listTop() + SECOND_ROW_PX));
            rig.mouse().release(ImGuiMouseButton.Left);
            assertEquals(List.of(), rig.started());
            rig.key(ImGuiKey.Enter);
            assertEquals(List.of(script(MINER)), rig.started());
        }
    }

    /** The search box must not take the movement for a selection, which the next letter would replace. */
    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3, 4})
    void movingTheMouse_duringASecondClick_selectsNoText(int framesBetween) {
        try (PickerRig rig = open()) {
            rig.type(FIRST_HALF);
            clickAt(rig, SECOND_ROW_PX);
            pressAfter(rig, framesBetween, r -> r.toList(r.listTop() + FIRST_ROW_PX));
            rig.toListEdge(rig.listTop() + FIRST_ROW_PX);
            rig.mouse().release(ImGuiMouseButton.Left);
            typeTheRestAndStart(rig, MINER);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3, 4})
    void doubleClick_onTheReviewCheckbox_leavesItAsItWas(int framesBetween) {
        try (PickerRig rig = open()) {
            rig.toReview();
            rig.mouse().press(ImGuiMouseButton.Left);
            rig.mouse().release(ImGuiMouseButton.Left);
            pressAfter(rig, framesBetween, r -> { });
            rig.mouse().release(ImGuiMouseButton.Left);
            rig.key(ImGuiKey.Enter);
            assertFalse(rig.picks().getFirst().reviewSettings());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3, 4})
    void draggingOverTheText_afterAClick_selectsJustThat(int framesBetween) {
        try (PickerRig rig = open()) {
            rig.type(FIRST_HALF + "xx");
            clickAt(rig, FIRST_ROW_PX);
            pressAfter(rig, framesBetween, r -> r.toSearchText(FIRST_HALF + "xx"));
            rig.toSearchText(FIRST_HALF);
            rig.mouse().release(ImGuiMouseButton.Left);
            typeTheRestAndStart(rig, MINER);
        }
    }

    @ParameterizedTest
    @EnumSource(Second.class)
    void click_afterOneOnAScript_countsInEveryFrame(Second second) {
        for (int framesBetween = 0; framesBetween <= 2 * FOCUS_FRAMES; framesBetween++) {
            try (PickerRig rig = open()) {
                clickAt(rig, FIRST_ROW_PX);
                pressAfter(rig, framesBetween, second.aim);
                rig.mouse().release(ImGuiMouseButton.Left);
                second.check.accept(rig);
            } catch (AssertionError e) {
                throw new AssertionError(framesBetween + " frames between", e);
            }
        }
    }
}
