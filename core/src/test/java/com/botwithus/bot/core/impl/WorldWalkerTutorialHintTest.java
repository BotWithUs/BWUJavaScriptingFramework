package com.botwithus.bot.core.impl;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.botwithus.bot.api.GameAPI;
import com.botwithus.bot.api.gameval.GamevalIndex;
import com.botwithus.bot.api.inventory.ActionTypes;
import com.botwithus.bot.api.model.Component;
import com.botwithus.bot.api.model.ComponentOp;
import com.botwithus.bot.api.model.ComponentOps;
import com.botwithus.bot.api.model.GameAction;
import com.botwithus.bot.api.runtime.SessionPacing;
import com.botwithus.bot.api.snapshot.GameSnapshot;
import com.botwithus.bot.api.snapshot.LocalPlayer;
import com.botwithus.bot.api.world.TutorialHint;
import com.botwithus.bot.core.shm.ActionRefusal;
import com.botwithus.bot.core.worldwalker.ChainStepKind;
import com.botwithus.bot.core.worldwalker.WorldWalkerException;
import com.botwithus.bot.core.worldwalker.WwTile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
 * The walker's lodestone step while the game's tutorial hint is up. Time is fake: a sleep moves
 * the clock and returns, so a wait that ignores its limit would never end rather than pass.
 */
class WorldWalkerTutorialHintTest {

    private static final int HINT = 955;
    private static final int CLOSE = 20;
    private static final int CONTINUE = 17;
    private static final int LIVE_CLOSE_OP = 4;
    private static final int HOME_HASH = (1465 << 16) | 34;
    private static final int LUMBRIDGE_HASH = (1092 << 16) | 17;

    private static final GameAction CLICK_CLOSE =
            new GameAction(ActionTypes.COMPONENT, LIVE_CLOSE_OP, -1, (HINT << 16) | CLOSE);
    private static final GameAction CLICK_HOME =
            new GameAction(ActionTypes.COMPONENT, 1, -1, HOME_HASH);
    private static final GameAction CLICK_LUMBRIDGE =
            new GameAction(ActionTypes.COMPONENT, 1, -1, LUMBRIDGE_HASH);

    private final GameAPI api = mock(GameAPI.class);
    private final AtomicBoolean cancel = new AtomicBoolean();
    private final AtomicLong clock = new AtomicLong();
    private final List<GameAction> clicks = new ArrayList<>();
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    // rule-exception: {rule:no-casts} - attaching an appender needs logback's own Logger, which
    // the SLF4J facade cannot express.
    private final Logger hintLogger = (Logger) LoggerFactory.getLogger(TutorialHint.class);
    private boolean isHintOpen;
    private boolean isCloseWorking = true;

    @BeforeEach
    void setUp() {
        when(api.gamevals()).thenReturn(GamevalIndex.empty());
        when(api.isInterfaceOpen(HINT)).thenAnswer(inv -> isHintOpen);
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
        logs.start();
        hintLogger.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        hintLogger.detachAppender(logs);
        Thread.interrupted();
    }

    @Test
    void homeClick_hintShowing_clicksItsLiveCloseOpFirst() {
        showHint();

        run(bridge(clock::addAndGet), CLICK_HOME);

        assertEquals(List.of(CLICK_CLOSE, CLICK_HOME), clicks);
        assertTrue(logs.list.isEmpty(), "a hint that closed is not a problem");
    }

    @Test
    void homeClick_hintClosed_clicksOnceAndReadsNothingInTheHint() {
        run(bridge(clock::addAndGet), CLICK_HOME);

        assertEquals(List.of(CLICK_HOME), clicks);
        verify(api, never()).getComponent(anyInt(), anyInt());
        verify(api, never()).getComponentOps(anyInt(), anyInt(), anyInt());
    }

    @Test
    void otherClick_hintShowing_isUnchanged() {
        showHint();

        run(bridge(clock::addAndGet), CLICK_LUMBRIDGE);

        assertEquals(List.of(CLICK_LUMBRIDGE), clicks);
        verify(api, never()).getComponent(anyInt(), anyInt());
        verify(api, never()).getComponentOps(eq(HINT), anyInt(), anyInt());
    }

    @Test
    void homeClick_nothingSeenInTheHintWindow_clicksHomeAndClaimsNoHint() {
        isHintOpen = true;
        setOnScreen(CLOSE, false);
        setOnScreen(CONTINUE, false);
        WorldWalkerCallbackBridge bridge = bridge(clock::addAndGet);

        run(bridge, CLICK_HOME);
        run(bridge, CLICK_HOME);

        assertEquals(List.of(CLICK_HOME, CLICK_HOME), clicks);
        assertEquals(List.of(Level.INFO), logLevels());
    }

    @Test
    void homeClick_hintOffersOnlyContinue_clicksHomeAndWarnsOnce() {
        isHintOpen = true;
        setOnScreen(CLOSE, false);
        setOnScreen(CONTINUE, true);
        WorldWalkerCallbackBridge bridge = bridge(clock::addAndGet);

        run(bridge, CLICK_HOME);
        run(bridge, CLICK_HOME);

        assertEquals(List.of(CLICK_HOME, CLICK_HOME), clicks);
        assertEquals(List.of(Level.WARN), logLevels());
        assertTrue(logs.list.getFirst().getFormattedMessage().contains("955"));
    }

    @Test
    void homeClick_closeOpUnavailable_clicksHomeAndWarnsOnceThatCloseCouldNotBeUsed() {
        showHint();
        when(api.getComponentOps(HINT, CLOSE, -1)).thenReturn(ComponentOps.NONE);
        WorldWalkerCallbackBridge bridge = bridge(clock::addAndGet);

        run(bridge, CLICK_HOME);
        run(bridge, CLICK_HOME);

        assertEquals(List.of(CLICK_HOME, CLICK_HOME), clicks);
        assertEquals(List.of(Level.WARN), logLevels());
        assertTrue(logs.list.getFirst().getFormattedMessage().contains("its Close could not be used"));
    }

    @Test
    void homeClick_closeHasNoEffect_waitsUpToTheLimitThenClicksHomeAndWarnsOnce() {
        showHint();
        isCloseWorking = false;
        WorldWalkerCallbackBridge bridge = bridge(clock::addAndGet);

        run(bridge, CLICK_HOME);

        assertEquals(TutorialHint.CLOSE_TIMEOUT_MS, clock.get());
        assertEquals(List.of(CLICK_CLOSE, CLICK_HOME), clicks);

        run(bridge, CLICK_HOME);

        assertEquals(List.of(Level.WARN), logLevels());
        assertTrue(logs.list.getFirst().getFormattedMessage().contains("955"));
    }

    @Test
    void homeClick_closeHasNoEffectAndTheClockStands_stillEnds() {
        showHint();
        isCloseWorking = false;
        AtomicLong slept = new AtomicLong();

        run(bridge(slept::addAndGet), CLICK_HOME);

        assertEquals(TutorialHint.CLOSE_TIMEOUT_MS, slept.get());
        assertEquals(List.of(CLICK_CLOSE, CLICK_HOME), clicks);
    }

    @Test
    void homeClick_cancelledDuringTheWait_stopsAtOnceWithoutAHomeClickOrAWarning() {
        showHint();
        isCloseWorking = false;
        List<Long> sleeps = new ArrayList<>();

        run(bridge(millis -> {
            sleeps.add(millis);
            cancel.set(true);
        }), CLICK_HOME);

        assertEquals(1, sleeps.size());
        assertEquals(List.of(CLICK_CLOSE), clicks);
        assertTrue(logs.list.isEmpty(), "the wait was cut short, so nothing is known to be wrong");
    }

    @Test
    void homeClick_refusedWalkPending_isNotReclickedBetweenCloseAndHome() {
        showHint();
        isCloseWorking = false;
        GameSnapshot snapshot = mock(GameSnapshot.class);
        when(snapshot.gameState()).thenReturn(GameSnapshot.GAME_STATE_IN_GAME);
        when(snapshot.self()).thenReturn(new LocalPlayer(0, 0, 3200, 3200, 0, 0, -1, -1, 0, -1, 0,
                false, -1, LocalPlayer.HEALTH_UNKNOWN, LocalPlayer.HEALTH_UNKNOWN, List.of()));
        when(api.sessionPacing()).thenReturn(SessionPacing.INACTIVE);
        WorldWalkerCallbackBridge bridge = bridge(clock::addAndGet, snapshot);
        bridge.walkTo(new WwTile(3225, 3215, 0));
        bridge.onActionRefused(new ActionRefusal(ActionTypes.WALK, 1, 3225, 3215,
                ActionRefusal.REASON_ANCHOR_TIMEOUT, ActionRefusal.ANCHOR_CAMERA, 0));
        clicks.clear();

        run(bridge, CLICK_HOME);

        assertEquals(List.of(CLICK_CLOSE, CLICK_HOME), clicks);

        bridge.sleepTicks(1);

        assertEquals(ActionTypes.WALK, clicks.getLast().actionId(), "the refusal was really pending");
    }

    @Test
    void homeClick_alreadyCancelled_clicksNothing() {
        showHint();
        cancel.set(true);

        run(bridge(clock::addAndGet), CLICK_HOME);

        assertTrue(clicks.isEmpty());
    }

    @Test
    void homeClick_interruptedDuringTheWait_cancelsTheWalkLikeAnyOtherSleep() {
        showHint();
        isCloseWorking = false;
        WorldWalkerCallbackBridge bridge = bridge(millis -> {
            throw new InterruptedException();
        });

        assertThrows(WorldWalkerException.class, () -> run(bridge, CLICK_HOME));

        assertTrue(cancel.get());
        assertEquals(List.of(CLICK_CLOSE), clicks);
    }

    private WorldWalkerCallbackBridge bridge(WorldWalkerCallbackBridge.Sleeper sleeper) {
        return bridge(sleeper, null);
    }

    private WorldWalkerCallbackBridge bridge(WorldWalkerCallbackBridge.Sleeper sleeper,
                                             GameSnapshot snapshot) {
        return new WorldWalkerCallbackBridge(api, () -> snapshot, cancel, event -> { }, null, List.of(),
                new WorldWalkerCallbackBridge.Pacing(() -> 0L, clock::get, sleeper));
    }

    private static void run(WorldWalkerCallbackBridge bridge, GameAction click) {
        bridge.runChainStep(ChainStepKind.CLICK.wire(), click.actionId(), click.param1(),
                click.param2(), click.param3(), 0, 0, 0, 0, 0);
    }

    private List<Level> logLevels() {
        return logs.list.stream().map(ILoggingEvent::getLevel).toList();
    }

    private void showHint() {
        isHintOpen = true;
        setOnScreen(CLOSE, true);
    }

    private void setOnScreen(int comp, boolean isOnScreen) {
        Component component = new Component(HINT, comp, -1, 0, 0, 0, 0, 1, 1, 0, 0, 0, 0, 0, 0, 0,
                0, 0, "", isOnScreen ? 0 : 1, -1, -1, -1, List.of());
        when(api.getComponent(HINT, comp)).thenReturn(component);
    }
}
