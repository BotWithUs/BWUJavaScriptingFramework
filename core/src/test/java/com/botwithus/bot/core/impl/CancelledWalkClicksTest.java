package com.botwithus.bot.core.impl;

import com.botwithus.bot.api.GameAPI;
import com.botwithus.bot.api.component.ComponentNode;
import com.botwithus.bot.api.component.ComponentQuery;
import com.botwithus.bot.api.component.ComponentType;
import com.botwithus.bot.api.component.Components;
import com.botwithus.bot.api.dialog.Dialog;
import com.botwithus.bot.api.gameval.GamevalIndex;
import com.botwithus.bot.api.inventory.ActionTypes;
import com.botwithus.bot.api.model.Component;
import com.botwithus.bot.api.model.ComponentTreeNode;
import com.botwithus.bot.api.model.GameAction;
import com.botwithus.bot.api.model.StructType;
import com.botwithus.bot.api.runtime.SessionPacing;
import com.botwithus.bot.api.snapshot.GameSnapshot;
import com.botwithus.bot.api.snapshot.LocalPlayer;
import com.botwithus.bot.api.snapshot.Location;
import com.botwithus.bot.api.snapshot.Npc;
import com.botwithus.bot.api.snapshot.Skill;
import com.botwithus.bot.core.shm.ActionRefusal;
import com.botwithus.bot.core.worldwalker.ChainStepKind;
import com.botwithus.bot.core.worldwalker.DialogueAnswerText;
import com.botwithus.bot.core.worldwalker.WwTile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.random.RandomGenerator;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Once a walk is cancelled its callbacks queue nothing more, and its tick sleep ends at once.
 *
 * <p>The native executor looks at the cancel flag only between some of its steps, so the callbacks
 * themselves have to withhold what it still asks for.</p>
 */
class CancelledWalkClicksTest {

    private static final int LOC = 1234;
    private static final int NPC_TYPE = 4650;
    private static final WwTile HERE = new WwTile(3200, 3200, 0);
    /** Reachable by Dive, so a walk to it also tries the ability. */
    private static final WwTile DIVE_HOP = new WwTile(3207, 3203, 0);
    private static final int FAR_X = 3230;
    private static final int MODAL_CHOICE = 720;
    private static final int MODAL_CHOICE_FIRST_LABEL = 14;
    /** On the second page of nine, so choosing it also clicks "next". */
    private static final int SECOND_PAGE_OPTION = 10;
    private static final int DIVE_BAR = 1430;
    private static final int DIVE_SPRITE = 23714;
    private static final int NO_PARENT = -1;
    private static final int LONG_SLEEP_TICKS = 4;
    /** Well under the 2.4 s sleep it is told apart from. */
    private static final long WOKEN_MS = 1_200L;
    /** nextDouble() reads 0.0, so every ability chance roll passes. */
    private static final RandomGenerator ALWAYS_FIRE = () -> 0L;
    /** As above, and nextInt() reads 1, which draws the 2-tick pause after an ability. */
    private static final RandomGenerator TWO_TICK_PAUSE = () -> 1L << Integer.SIZE;
    private static final long ONE_TICK_MS = 600L;
    /** One tick for the select to settle and at least one more, less a little timer slack. */
    private static final long SELECT_TO_CLEANUP_MS = 2 * ONE_TICK_MS - 20;

    private final GameAPI api = mock(GameAPI.class);
    private final GameSnapshot snapshot = mock(GameSnapshot.class);
    private final AtomicBoolean cancel = new AtomicBoolean();
    private final List<WwTile> clicks = new ArrayList<>();
    private final WorldWalkerCallbackBridge bridge = bridge(_ -> { });

    @BeforeEach
    void setUp() {
        when(api.sessionPacing()).thenReturn(SessionPacing.INACTIVE);
        when(api.gamevals()).thenReturn(GamevalIndex.empty());
        when(snapshot.self()).thenReturn(new LocalPlayer(0, 0, HERE.x(), HERE.y(), HERE.plane(), 0,
                -1, -1, 0, -1, 0, false, -1, LocalPlayer.HEALTH_UNKNOWN, LocalPlayer.HEALTH_UNKNOWN,
                List.<Skill>of()));
        GameSnapshot.Locations locations = mock(GameSnapshot.Locations.class);
        when(snapshot.locations()).thenReturn(locations);
        when(locations.stream()).thenAnswer(_ -> Stream.of(
                new Location(LOC, 0, -1, HERE.x(), HERE.y(), HERE.plane(), 0, 0, 0)));
        GameSnapshot.Npcs npcs = mock(GameSnapshot.Npcs.class);
        when(snapshot.npcs()).thenReturn(npcs);
        when(npcs.stream()).thenAnswer(_ -> Stream.of(
                new Npc(1, NPC_TYPE, HERE.x(), HERE.y(), HERE.plane(), 0, -1, -1, -1, 0, 0, -1)));
        when(api.getComponents(any())).thenReturn(List.of(
                text(MODAL_CHOICE, MODAL_CHOICE_FIRST_LABEL, "Yes", NO_PARENT).component()));
    }

    /** Every kind of click the executor can ask for. */
    private enum Click {
        WALK,
        INTERACT,
        CHAIN_CLICK,
        CHAIN_CLICK_ITEM,
        DIALOGUE_BY_INDEX,
        DIALOGUE_BY_TEXT,
        DIALOGUE_ANSWER,
        CLICK_NPC,
        REFUSED_WALK_RETRY
    }

    @ParameterizedTest
    @EnumSource(Click.class)
    void aCancelledWalk_queuesNothing(Click click) {
        openOptionList();
        make(click);
        verify(api, atLeastOnce()).queueAction(any());
        prepare(click);
        clearInvocations(api);
        clicks.clear();

        cancel.set(true);
        ask(click);

        verify(api, never()).queueAction(any());
        assertTrue(clicks.isEmpty(), "a click that is not made must not be reported as one");
    }

    /** Reading a dialogue is a round trip, long enough for the cancel to arrive during it. */
    @Test
    void aCancelDuringTheDialogueRead_withholdsTheAnswer() {
        openOptionList();
        doAnswer(_ -> {
            cancel.set(true);
            return optionList();
        }).when(api).getInterfaceTree(Dialog.MULTI_CHOICE_INTERFACE, 0);

        ask(Click.DIALOGUE_ANSWER);

        verify(api, atLeastOnce()).getInterfaceTree(Dialog.MULTI_CHOICE_INTERFACE, 0);
        verify(api, never()).queueAction(any());
    }

    /** 0 is the executor's "nothing was clicked", so it does not settle for a click never made. */
    @Test
    void aCancelledInteract_answersThatNothingWasClicked() {
        assertEquals(1, bridge.interact(LOC, HERE, 0));
        cancel.set(true);

        assertEquals(0, bridge.interact(LOC, HERE, 0));
    }

    /** The bar scan is several round trips; with nothing selected there is no target mode to clear. */
    @Test
    void aCancelDuringTheAbilityScan_withholdsTheAbilityAndItsCleanup() {
        ComponentQuery hit = diveOnBar();
        ComponentNode node = hit.first();
        when(hit.first()).thenAnswer(_ -> {
            cancel.set(true);
            return node;
        });

        bridge.walkTo(DIVE_HOP);

        verify(api).queueAction(new GameAction(ActionTypes.WALK, 1, DIVE_HOP.x(), DIVE_HOP.y()));
        verify(api, never()).queueAction(new GameAction(ActionTypes.SELECT_COMPONENT, 0, -1,
                (DIVE_BAR << 16) | 1));
        verify(api, never()).getScriptHandle(anyInt());
    }

    /**
     * The select is only queued when the cancel lands. A cleanup that came too soon would find no
     * target mode to clear, and leave the cursor up behind it. Real sleeps: the gap is the point.
     *
     * @param cancelledSleep which of the two sleeps after the select the cancel lands in
     */
    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void aCancelAfterTheAbilitySelect_keepsTheWholeGapBeforeTheCleanup(int cancelledSleep) {
        diveOnBar();
        AtomicLong selectedAt = new AtomicLong();
        AtomicLong cleanedAt = new AtomicLong();
        doAnswer(call -> {
            GameAction action = call.getArgument(0);
            if (action.actionId() == ActionTypes.SELECT_COMPONENT) {
                selectedAt.set(System.nanoTime());
            }
            return null;
        }).when(api).queueAction(any());
        when(api.getScriptHandle(anyInt())).thenAnswer(_ -> {
            cleanedAt.set(System.nanoTime());
            return 0L;
        });

        bridge(new CancellingSleeper(cancelledSleep)).walkTo(DIVE_HOP);

        assertTrue(cancel.get());
        long gapMs = TimeUnit.NANOSECONDS.toMillis(cleanedAt.get() - selectedAt.get());
        assertTrue(gapMs >= SELECT_TO_CLEANUP_MS, "cleaned up " + gapMs + " ms after the select");
    }

    /** A random pause would only make a cancelled walk hold the character longer. */
    @Test
    void aCancelDuringTheAbilitySettle_takesTheShorterPause() {
        diveOnBar();
        List<Long> sleeps = new ArrayList<>();
        WorldWalkerCallbackBridge drawsTwoTicks = bridge(TWO_TICK_PAUSE, millis -> {
            sleeps.add(millis);
            cancel.set(true);
        });

        drawsTwoTicks.walkTo(DIVE_HOP);

        assertEquals(List.of(ONE_TICK_MS, ONE_TICK_MS), sleeps);
        verify(api).getScriptHandle(anyInt());
        verify(api, times(2)).queueAction(any());
    }

    @Test
    void aCancelEndsATickSleepAlreadyUnderWay() throws Exception {
        WorldWalkerCallbackBridge real = new WorldWalkerCallbackBridge(
                api, () -> snapshot, cancel, _ -> { }, null);
        Thread sleeper = Thread.ofPlatform().daemon(true).start(() -> real.sleepTicks(LONG_SLEEP_TICKS));
        while (sleeper.getState() != Thread.State.TIMED_WAITING) {
            assertTrue(sleeper.isAlive());
            Thread.onSpinWait();
        }

        cancel.set(true);

        sleeper.join(WOKEN_MS);
        assertFalse(sleeper.isAlive(), "a cancelled executor must not sleep its ticks out");
        assertFalse(sleeper.isInterrupted());
    }

    @Test
    void aTickSleepAfterTheCancel_returnsAtOnce() {
        WorldWalkerCallbackBridge real = new WorldWalkerCallbackBridge(
                api, () -> snapshot, cancel, _ -> { }, null);
        cancel.set(true);
        long start = System.nanoTime();

        real.sleepTicks(LONG_SLEEP_TICKS);

        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < WOKEN_MS);
    }

    // ============================== Helpers ==============================

    /** Really sleeps, and cancels the walk as the given sleep begins. */
    private final class CancellingSleeper implements WorldWalkerCallbackBridge.Sleeper {

        private final WorldWalkerCallbackBridge.Sleeper real =
                WorldWalkerCallbackBridge.Pacing.system().sleeper();
        private int sleepsLeft;

        CancellingSleeper(int cancelledSleep) {
            sleepsLeft = cancelledSleep;
        }

        @Override
        public void sleep(long millis) throws InterruptedException {
            begin();
            real.sleep(millis);
        }

        @Override
        public void sleepUnless(BooleanSupplier isCancelled, long millis) throws InterruptedException {
            begin();
            real.sleepUnless(isCancelled, millis);
        }

        private void begin() {
            --sleepsLeft;
            if (sleepsLeft == 0) {
                cancel.set(true);
            }
        }
    }

    private WorldWalkerCallbackBridge bridge(WorldWalkerCallbackBridge.Sleeper sleeper) {
        return bridge(ALWAYS_FIRE, sleeper);
    }

    private WorldWalkerCallbackBridge bridge(RandomGenerator rng,
                                             WorldWalkerCallbackBridge.Sleeper sleeper) {
        return new WorldWalkerCallbackBridge(api, () -> snapshot, cancel, _ -> { }, null, List.of(),
                new WorldWalkerCallbackBridge.Pacing(rng, System::currentTimeMillis, sleeper),
                clicks::add);
    }

    private void make(Click click) {
        prepare(click);
        ask(click);
    }

    /** What has to have happened before the executor asks, while the walk is still wanted. */
    private void prepare(Click click) {
        if (click == Click.REFUSED_WALK_RETRY) {
            bridge.walkTo(new WwTile(FAR_X, HERE.y(), HERE.plane()));
            bridge.onActionRefused(new ActionRefusal(ActionTypes.WALK, 1, FAR_X, HERE.y(), 1, 0, 0));
            clearInvocations(api);
        }
    }

    private void ask(Click click) {
        switch (click) {
            case WALK -> bridge.walkTo(new WwTile(HERE.x() + 1, HERE.y(), HERE.plane()));
            case INTERACT -> bridge.interact(LOC, HERE, 0);
            case CHAIN_CLICK -> chain(ChainStepKind.CLICK, ActionTypes.COMPONENT, 1, -1, 1);
            case CHAIN_CLICK_ITEM -> chain(ChainStepKind.CLICK_ITEM, 1, 1, 1, 1);
            case DIALOGUE_BY_INDEX ->
                    chain(ChainStepKind.DIALOGUE_SELECT, MODAL_CHOICE, SECOND_PAGE_OPTION, 9, 44);
            case DIALOGUE_BY_TEXT -> {
                int[] t = pack("Yes");
                bridge.runChainStep(ChainStepKind.DIALOGUE_SELECT.wire(), MODAL_CHOICE, 0, 9, 44, 0,
                        t[0], t[1], t[2], t[3]);
            }
            case DIALOGUE_ANSWER -> {
                int[] t = pack("Yes");
                bridge.runChainStep(ChainStepKind.DIALOGUE_ANSWER.wire(),
                        t[0], t[1], t[2], t[3], t[4], t[5], t[6], t[7], t[8]);
            }
            case CLICK_NPC -> bridge.runChainStep(ChainStepKind.CLICK_NPC.wire(),
                    0, HERE.x(), HERE.y(), HERE.plane(), 1, NPC_TYPE, NPC_TYPE, 0, 0);
            case REFUSED_WALK_RETRY -> bridge.sleepTicks(1);
        }
    }

    private void chain(ChainStepKind kind, int a, int b, int c, int d) {
        bridge.runChainStep(kind.wire(), a, b, c, d, 0, 0, 0, 0, 0);
    }

    /** Dive bound on one bar; the returned query is the one that finds its icon. */
    private ComponentQuery diveOnBar() {
        when(api.getStructType(WorldWalkerCallbackBridge.STRUCT_DIVE)).thenReturn(
                new StructType(WorldWalkerCallbackBridge.STRUCT_DIVE,
                        Map.of(WorldWalkerCallbackBridge.STRUCT_PARAM_ICON_SPRITE, DIVE_SPRITE)));
        Components components = mock(Components.class);
        ComponentQuery none = mock(ComponentQuery.class);
        ComponentQuery bar = mock(ComponentQuery.class);
        ComponentQuery hit = mock(ComponentQuery.class);
        ComponentNode node = mock(ComponentNode.class);
        when(api.components()).thenReturn(components);
        when(components.in(anyInt())).thenReturn(none);
        when(none.withSpriteId(anyInt())).thenReturn(none);
        when(components.in(DIVE_BAR)).thenReturn(bar);
        when(bar.withSpriteId(anyInt())).thenReturn(hit);
        when(hit.first()).thenReturn(node);
        when(node.interfaceId()).thenReturn(DIVE_BAR);
        when(node.componentId()).thenReturn(1);
        return hit;
    }

    private void openOptionList() {
        when(api.components()).thenReturn(new Components(api));
        when(api.getInterfaceTree(Dialog.MULTI_CHOICE_INTERFACE, 0)).thenReturn(optionList());
    }

    private static List<ComponentTreeNode> optionList() {
        int iface = Dialog.MULTI_CHOICE_INTERFACE;
        return List.of(layer(iface, 0, NO_PARENT), layer(iface, 8, 0),
                text(iface, 9, "1.", 1), text(iface, 10, "Yes", 1));
    }

    private static ComponentTreeNode layer(int iface, int comp, int parentIndex) {
        return node(iface, comp, ComponentType.LAYER, null, parentIndex);
    }

    private static ComponentTreeNode text(int iface, int comp, String text, int parentIndex) {
        return node(iface, comp, ComponentType.TEXT, text, parentIndex);
    }

    private static ComponentTreeNode node(int iface, int comp, ComponentType type, String text,
                                          int parentIndex) {
        return new ComponentTreeNode(new Component(iface, comp, -1, 0, type.code(),
                0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, text, 0, -1, -1, -1, List.of()), parentIndex);
    }

    private static int[] pack(String text) {
        ByteBuffer buffer = ByteBuffer.allocate(DialogueAnswerText.MAX_BYTES)
                .order(ByteOrder.LITTLE_ENDIAN);
        buffer.put(text.getBytes(StandardCharsets.UTF_8)).rewind();
        int[] slots = new int[DialogueAnswerText.SLOT_COUNT];
        for (int i = 0; i < slots.length; i++) {
            slots[i] = buffer.getInt();
        }
        return slots;
    }
}
