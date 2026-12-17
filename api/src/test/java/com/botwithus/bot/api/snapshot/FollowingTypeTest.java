package com.botwithus.bot.api.snapshot;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The v26 follow-target kind: {@code followingIndex != -1} is the predicate, the two flag bits
 * only say which kind. Bit values are literals from the wire ({@code kFlagFollowingNpc = 1u << 2},
 * {@code kFlagFollowingPlayer = 1u << 3}).
 */
class FollowingTypeTest {

    private static final int NPC_BIT = 4;
    private static final int PLAYER_BIT = 8;
    private static final int MOVING_BIT = 1;
    private static final int NAME_TRUNCATED_BIT = 2;
    private static final int HIGH_NPC_INDEX = 40000;
    private static final int PLAYER_INDEX = 325;
    private static final int NONE = -1;

    @Test
    void theBitsAreTheWireBits() {
        assertEquals(NPC_BIT, FollowingType.FLAG_FOLLOWING_NPC);
        assertEquals(PLAYER_BIT, FollowingType.FLAG_FOLLOWING_PLAYER);
        assertEquals(NONE, FollowingType.NO_TARGET);
    }

    @Test
    void npcBit_isNpc_andPlayerBit_isPlayer() {
        assertEquals(Optional.of(FollowingType.NPC), FollowingType.of(NPC_BIT, HIGH_NPC_INDEX));
        assertEquals(Optional.of(FollowingType.PLAYER), FollowingType.of(PLAYER_BIT, PLAYER_INDEX));
    }

    @Test
    void theOtherFlagBits_doNotChangeTheKind() {
        int otherBits = MOVING_BIT | NAME_TRUNCATED_BIT;
        assertEquals(Optional.of(FollowingType.NPC), FollowingType.of(otherBits | NPC_BIT, PLAYER_INDEX));
        assertEquals(Optional.empty(), FollowingType.of(otherBits, PLAYER_INDEX));
    }

    /** The index is the predicate: a stray bit beside "none" is not a follow. */
    @Test
    void noTarget_isEmpty_whateverTheBits() {
        for (int flags : List.of(0, NPC_BIT, PLAYER_BIT, NPC_BIT | PLAYER_BIT)) {
            assertEquals(Optional.empty(), FollowingType.of(flags, NONE), "flags " + flags);
        }
    }

    /** Off-contract rows report "following, kind unknown" rather than a guessed kind. */
    @Test
    void anIndexWithNoSingleKind_isEmpty() {
        assertEquals(Optional.empty(), FollowingType.of(0, PLAYER_INDEX));
        assertEquals(Optional.empty(), FollowingType.of(NPC_BIT | PLAYER_BIT, PLAYER_INDEX));
    }

    @Test
    void theRecordsDelegateWithIndexAsThePredicate() {
        Npc npc = new Npc(1, 2, 3, 4, 0, PLAYER_BIT, PLAYER_INDEX, NONE, 0, 1, 1, NONE);
        Player player = new Player(1, 3, 4, 0, NPC_BIT, HIGH_NPC_INDEX, NONE, 0, 3, NONE);
        Npc kindUnknown = new Npc(1, 2, 3, 4, 0, 0, PLAYER_INDEX, NONE, 0, 1, 1, NONE);

        assertTrue(npc.isFollowing());
        assertTrue(npc.isFollowingPlayer());
        assertFalse(npc.isFollowingNpc());
        assertTrue(player.isFollowingNpc());
        assertFalse(player.isFollowingPlayer());
        assertTrue(kindUnknown.isFollowing(), "the index alone decides following");
        assertFalse(kindUnknown.isFollowingNpc());
        assertFalse(kindUnknown.isFollowingPlayer());
    }
}
