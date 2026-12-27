package com.botwithus.bot.cli;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StoreWaitTest {

    private static final String COOK = "Cook";
    private static final String MINER = "Miner";
    private static final String ACCOUNT_NAME = "Zezima";

    private final StoreWait wait = new StoreWait();

    private StoreWait.Round beginWith(String... names) {
        wait.replace(List.of(names), ACCOUNT_NAME);
        return wait.begin(true);
    }

    @Test
    void claim_whileTaken_isRefused_andFreeAgainAfterTheRelease() {
        assertTrue(wait.claim());
        assertTrue(wait.releaseUnlessDue());
        assertTrue(wait.claim(), "released, so free");
        assertFalse(wait.claim(), "taken");
    }

    @Test
    void release_afterARefusedClaim_keepsTheClaimForOneMoreRound() {
        wait.claim();
        wait.claim();

        assertFalse(wait.releaseUnlessDue(), "the refused claim left a note");
        assertFalse(wait.claim(), "so the wait is still taken, and this leaves another");
        assertFalse(wait.releaseUnlessDue());
        assertTrue(wait.releaseUnlessDue(), "every note has had its round");
    }

    @Test
    void drop_ignoresCase_andARoundUnderWayDoesNotBringTheNameBack() {
        StoreWait.Round round = beginWith(COOK, MINER);

        wait.drop("cook");
        wait.narrow(round, List.of(COOK, MINER));

        assertEquals(List.of(MINER), wait.awaited());
        assertEquals(List.of(MINER), wait.tellOnce(round, StoreWait.Notice.NOT_FOUND_YET, List.of(COOK, MINER)));
    }

    @Test
    void aStaleRound_neitherNarrowsNorTells() {
        StoreWait.Round stale = beginWith(COOK);
        beginWith(MINER);

        wait.narrow(stale, List.of());

        assertEquals(List.of(MINER), wait.awaited());
        assertEquals(List.of(), wait.tellOnce(stale, StoreWait.Notice.NOT_FOUND, List.of(MINER)));
    }
}
