package com.botwithus.bot.api.world;

import com.botwithus.bot.api.GameAPI;
import com.botwithus.bot.api.gameval.GamevalIndex;
import com.botwithus.bot.api.inventory.ActionTypes;
import com.botwithus.bot.api.model.Component;
import com.botwithus.bot.api.model.ComponentOp;
import com.botwithus.bot.api.model.ComponentOps;
import com.botwithus.bot.api.model.ComponentScroll;
import com.botwithus.bot.api.model.ComponentVisibility;
import com.botwithus.bot.api.model.GameAction;
import com.botwithus.bot.api.snapshot.GameSnapshot;
import com.botwithus.bot.api.snapshot.LocalPlayer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link TutorialHint} as {@link LodestoneNetwork} uses it, with fallback ids. The fake game
 * keeps the hint up until its Close is clicked, so a press that skips the hint, or clicks the
 * wrong thing in it, shows in the recorded clicks.
 */
class TutorialHintTest {

    private static final int HINT = 955;
    private static final int CLOSE = 20;
    private static final int CONTINUE = 17;
    private static final int MINIMAP = 1465;
    private static final int HOME = 34;
    // Not the number the game uses today: the click has to follow the live list.
    private static final int LIVE_CLOSE_OP = 4;

    private static final GameAction CLICK_CLOSE =
            new GameAction(ActionTypes.COMPONENT, LIVE_CLOSE_OP, -1, (HINT << 16) | CLOSE);
    private static final GameAction CLICK_HOME =
            new GameAction(ActionTypes.COMPONENT, 1, -1, (MINIMAP << 16) | HOME);
    private static final GameAction CLICK_PREVIOUS =
            new GameAction(ActionTypes.COMPONENT, 2, -1, (MINIMAP << 16) | HOME);

    private final GameAPI api = mock(GameAPI.class);
    private final List<GameAction> clicks = new ArrayList<>();
    private final List<Long> waits = new ArrayList<>();
    private boolean isHintOpen;
    private boolean isCloseWorking = true;

    @BeforeEach
    void setUp() {
        when(api.gamevals()).thenReturn(GamevalIndex.empty());
        when(api.isInterfaceOpen(HINT)).thenAnswer(inv -> isHintOpen);
        when(api.getComponentOps(MINIMAP, HOME, -1)).thenReturn(new ComponentOps(0, List.of(
                new ComponentOp(1, "Lodestone Network", true),
                new ComponentOp(2, "Teleport Burthorpe", true))));
        when(api.getComponentOps(HINT, CLOSE, -1)).thenReturn(new ComponentOps(0, List.of(
                new ComponentOp(1, "Something else", true),
                new ComponentOp(LIVE_CLOSE_OP, "Close", true))));
        doAnswer(inv -> {
            GameAction click = inv.getArgument(0);
            clicks.add(click);
            if (click.equals(CLICK_CLOSE) && isCloseWorking) {
                isHintOpen = false;
            }
            return null;
        }).when(api).queueAction(any());
    }

    @AfterEach
    void clearInterrupt() {
        Thread.interrupted();
    }

    @Test
    void open_hintShowing_clicksItsLiveCloseOpThenHome() {
        showHint();

        assertTrue(new LodestoneNetwork(api).open());

        assertEquals(List.of(CLICK_CLOSE, CLICK_HOME), clicks);
    }

    @Test
    void teleportToPrevious_hintShowing_isClosedFirstToo() {
        showHint();
        GameSnapshot snapshot = mock(GameSnapshot.class);
        when(api.snapshot()).thenReturn(snapshot);
        when(snapshot.gameState()).thenReturn(GameSnapshot.GAME_STATE_IN_GAME);
        when(snapshot.self()).thenReturn(new LocalPlayer(7, 90, 3222, 3218, 0, 0, -1, -1, -1, -1,
                0, true, -1, 990, 990, List.of()));

        // No time to arrive: only the clicks are under test.
        assertEquals(LodestoneNetwork.Result.TIMED_OUT, new LodestoneNetwork(api).teleportToPrevious(0));

        assertEquals(List.of(CLICK_CLOSE, CLICK_PREVIOUS), clicks);
    }

    @Test
    void open_hintClosed_clicksHomeOnceAndReadsNothingInTheHint() {
        assertTrue(new LodestoneNetwork(api).open());

        assertEquals(List.of(CLICK_HOME), clicks);
        verify(api, never()).getComponent(anyInt(), anyInt());
        verify(api, never()).getComponentOps(eq(HINT), anyInt(), anyInt());
    }

    @Test
    void open_hintWindowOpenWithCloseHidden_clicksOnlyHome() {
        isHintOpen = true;
        setOnScreen(CLOSE, false);
        setOnScreen(CONTINUE, true);

        assertTrue(new LodestoneNetwork(api).open());

        assertEquals(List.of(CLICK_HOME), clicks);
    }

    @Test
    void open_closeVisibleByItsOwnFlagUnderAHiddenParent_clicksOnlyHome() {
        isHintOpen = true;
        Component underHiddenParent = new Component(HINT, CLOSE, -1, 0, 0, 0, 0, 1, 1, 0, 0, 0, 0,
                0, 0, 0, 0, 0, "", 0, -1, -1, -1, List.of(), Component.NO_PARENT,
                new ComponentVisibility(true, false, ComponentVisibility.NO_SLOT), ComponentScroll.NONE);
        when(api.getComponent(HINT, CLOSE)).thenReturn(underHiddenParent);

        assertTrue(new LodestoneNetwork(api).open());

        assertEquals(List.of(CLICK_HOME), clicks);
    }

    @Test
    void open_closeButtonMissing_clicksOnlyHome() {
        isHintOpen = true;

        assertTrue(new LodestoneNetwork(api).open());

        assertEquals(List.of(CLICK_HOME), clicks);
    }

    @Test
    void open_closeButtonListsNoClose_clicksOnlyHome() {
        showHint();
        when(api.getComponentOps(HINT, CLOSE, -1)).thenReturn(ComponentOps.NONE);

        assertTrue(new LodestoneNetwork(api).open());

        assertEquals(List.of(CLICK_HOME), clicks);
    }

    @Test
    void open_closeHasNoEffect_waitsOnceWithTheLimitThenClicksHome() {
        showHint();
        isCloseWorking = false;

        assertTrue(new LodestoneNetwork(api, hint()).open());

        assertEquals(List.of(TutorialHint.CLOSE_TIMEOUT_MS), waits);
        assertEquals(List.of(CLICK_CLOSE, CLICK_HOME), clicks);
    }

    @Test
    void open_closeButtonGoesButWindowStaysOpen_countsAsClosed() {
        isCloseWorking = false;
        isHintOpen = true;
        Component shown = component(CLOSE, true);
        Component hidden = component(CLOSE, false);
        when(api.getComponent(HINT, CLOSE)).thenAnswer(inv -> clicks.isEmpty() ? shown : hidden);
        List<Boolean> outcomes = new ArrayList<>();
        TutorialHint hint = hint((condition, timeoutMs) -> {
            outcomes.add(condition.getAsBoolean());
            return outcomes.getLast();
        });

        assertTrue(new LodestoneNetwork(api, hint).open());

        assertEquals(List.of(true), outcomes);
        assertEquals(List.of(CLICK_CLOSE, CLICK_HOME), clicks);
    }

    @Test
    void open_scriptStoppedDuringTheWait_sendsNoHomeClick() {
        showHint();
        isCloseWorking = false;
        TutorialHint hint = hint((condition, timeoutMs) -> {
            Thread.currentThread().interrupt();
            return false;
        });

        assertFalse(new LodestoneNetwork(api, hint).open());

        assertEquals(List.of(CLICK_CLOSE), clicks);
    }

    private void showHint() {
        isHintOpen = true;
        setOnScreen(CLOSE, true);
    }

    private void setOnScreen(int comp, boolean isOnScreen) {
        Component component = component(comp, isOnScreen);
        when(api.getComponent(HINT, comp)).thenReturn(component);
    }

    private static Component component(int comp, boolean isOnScreen) {
        return new Component(HINT, comp, -1, 0, 0, 0, 0, 1, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, "",
                isOnScreen ? 0 : 1, -1, -1, -1, List.of());
    }

    /** A hint whose wait looks once, records its limit and never sleeps. */
    private TutorialHint hint() {
        return hint(this::lookOnce);
    }

    private TutorialHint hint(TutorialHint.Wait wait) {
        return new TutorialHint(api, click -> {
            api.queueAction(click);
            return true;
        }, wait, () -> Thread.currentThread().isInterrupted());
    }

    private boolean lookOnce(BooleanSupplier condition, long timeoutMs) {
        waits.add(timeoutMs);
        return condition.getAsBoolean();
    }
}
