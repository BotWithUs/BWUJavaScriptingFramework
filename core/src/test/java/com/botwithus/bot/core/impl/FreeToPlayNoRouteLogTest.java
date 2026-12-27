package com.botwithus.bot.core.impl;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.botwithus.bot.api.snapshot.GameSnapshot;
import com.botwithus.bot.api.snapshot.LocalPlayer;
import com.botwithus.bot.core.rpc.RpcClient;
import com.botwithus.bot.core.worldwalker.DisabledMoves;
import com.botwithus.bot.core.worldwalker.WwGoal;
import com.botwithus.bot.core.worldwalker.WwPathResult;
import com.botwithus.bot.core.worldwalker.WwStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A free account that gets no route is told why in the host log; nobody else is. */
class FreeToPlayNoRouteLogTest {

    private static final String NOTE = "planned for a free account";
    private static final WwGoal GOAL = new WwGoal(2772, 3225, 0, 0);
    private static final WwGoal OTHER_GOAL = new WwGoal(2773, 3225, 0, 0);
    private static final WwPathResult NO_ROUTE = null;

    /**
     * rule-exception: {@code {rule:no-casts}} — attaching an appender needs logback's
     * own {@code Logger}, and SLF4J's facade cannot express it.
     */
    private final Logger target = (Logger) LoggerFactory.getLogger(GameAPIImpl.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private final GameSnapshot snapshot = mock(GameSnapshot.class);
    private final GameAPIImpl api = new GameAPIImpl(mock(RpcClient.class), null, () -> snapshot);

    @BeforeEach
    void listen() {
        LocalPlayer self = player();
        when(snapshot.self()).thenReturn(self);
        appender.start();
        target.addAppender(appender);
    }

    @AfterEach
    void stopListening() {
        target.detachAppender(appender);
        appender.stop();
    }

    @Test
    void aFailedWalk_ofAFreeAccount_saysWhy() {
        walk(WwStatus.FAILED, DisabledMoves.FREE_TO_PLAY);

        assertEquals(1, notes());
    }

    @Test
    void aFailedWalk_ofAMember_saysNothingAboutIt() {
        walk(WwStatus.FAILED, DisabledMoves.NONE);

        assertEquals(0, notes());
    }

    @Test
    void anArrivedOrCancelledWalk_ofAFreeAccount_saysNothingAboutIt() {
        walk(WwStatus.ARRIVED, DisabledMoves.FREE_TO_PLAY);
        walk(WwStatus.CANCELLED, DisabledMoves.FREE_TO_PLAY);

        assertEquals(0, notes());
    }

    @Test
    void aQueryWithNoRoute_saysWhyOncePerGoal() {
        api.reportNoFreeRoute(NO_ROUTE, GOAL, DisabledMoves.FREE_TO_PLAY);
        api.reportNoFreeRoute(NO_ROUTE, GOAL, DisabledMoves.FREE_TO_PLAY);
        api.reportNoFreeRoute(NO_ROUTE, OTHER_GOAL, DisabledMoves.FREE_TO_PLAY);

        assertEquals(2, notes());
    }

    @Test
    void aQuery_withARouteOrForAMember_saysNothingAboutIt() {
        api.reportNoFreeRoute(new WwPathResult(List.of(), 0f), GOAL, DisabledMoves.FREE_TO_PLAY);
        api.reportNoFreeRoute(NO_ROUTE, GOAL, DisabledMoves.NONE);

        assertEquals(0, notes());
    }

    private void walk(WwStatus status, DisabledMoves moves) {
        WalkLease lease = api.acquireWalkLease(api.callerOwner(), GOAL.x(), GOAL.y());
        api.runWalk(() -> status, moves, lease, event -> { }, GOAL.x(), GOAL.y());
    }

    private long notes() {
        return appender.list.stream()
                .map(ILoggingEvent::getFormattedMessage)
                .filter(message -> message.contains(NOTE))
                .count();
    }

    private static LocalPlayer player() {
        return new LocalPlayer(0, 0, 3029, 3217, 0, 0, -1, -1, 0, -1, 0, false, -1,
                LocalPlayer.HEALTH_UNKNOWN, LocalPlayer.HEALTH_UNKNOWN, List.of());
    }
}
