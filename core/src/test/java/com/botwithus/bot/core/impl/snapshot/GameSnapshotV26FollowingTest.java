package com.botwithus.bot.core.impl.snapshot;

import com.botwithus.bot.api.snapshot.Direction;
import com.botwithus.bot.api.snapshot.FollowingType;
import com.botwithus.bot.api.snapshot.GameSnapshot;
import com.botwithus.bot.api.snapshot.LocalPlayer;
import com.botwithus.bot.api.snapshot.Npc;
import com.botwithus.bot.api.snapshot.Player;
import com.botwithus.bot.core.shm.Layout;
import com.botwithus.bot.core.shm.OrientationWireDecoder;
import com.botwithus.bot.core.shm.SnapshotView;
import org.junit.jupiter.api.Test;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Wire v26 {@code followingIndex} (i32) and follow-target kind, decoded end to end through
 * {@link GameSnapshotImpl}.
 *
 * <p>Bytes are written at <b>literal</b> offsets from the v26 wire, not through {@link Layout}: a
 * fixture written through the reader's own constants would round-trip whatever they said. Every
 * row also carries a facing at the new orientation offset, and no row's followingIndex fits in
 * an i16, so a reader left on the v25 offsets or the v25 width reads the wrong number. Each case
 * writes more than one row, so the stride is pinned with the fields.</p>
 */
class GameSnapshotV26FollowingTest {

    private static final long GAME_STATE = 8;
    private static final long OWN_INDEX = 12;
    private static final long SELF = 24;
    private static final long NPC_COUNT = 592;
    private static final long NPCS = 596;
    private static final long NPC_STRIDE = 48;
    private static final long PLAYER_COUNT = 49748;
    private static final long PLAYERS = 49752;
    private static final long PLAYER_STRIDE = 56;

    private static final long NPC_FLAGS = 13;
    private static final long NPC_ORIENTATION = 14;
    private static final long NPC_ANIMATION = 16;
    private static final long NPC_FOLLOWING = 36;
    private static final long NPC_ACTIVE_TYPE = 40;
    private static final long PLAYER_FLAGS = 9;
    private static final long PLAYER_ORIENTATION = 10;
    private static final long PLAYER_ANIMATION = 12;
    private static final long PLAYER_FOLLOWING = 28;
    private static final long SELF_FLAGS = 13;
    private static final long SELF_ORIENTATION = 14;
    private static final long SELF_ANIMATION = 16;
    private static final long SELF_FOLLOWING = 32;
    private static final long SELF_SKILL_COUNT = 36;

    private static final int FLAG_MOVING = 1;
    private static final int FLAG_FOLLOWING_NPC = 1 << 2;
    private static final int FLAG_FOLLOWING_PLAYER = 1 << 3;
    private static final int NONE = -1;

    /** Above {@code Short.MAX_VALUE}: an i16 read sign-wraps it to -25536. */
    private static final int HIGH_NPC_INDEX = 40000;
    /**
     * The top of the NPC range, {@code 0xFFFF}: the bit pattern v25 used for "none". A reader that
     * decodes the low 16 bits with that sentinel turns a real follow target into -1.
     */
    private static final int MAX_NPC_INDEX = 65535;
    private static final int PLAYER_INDEX = 325;
    private static final int EAST = 12288;
    private static final int WEST = 4096;
    private static final int SOUTH = 0;
    private static final int ANIMATION = 808;
    private static final int ACTIVE_TYPE = 1265;
    private static final int OWN_SERVER_INDEX = 7;
    private static final int IN_GAME = 30;

    @Test
    void npcRows_readTheI32Index_theKind_andTheMovedFacing() {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment seg = arena.allocate(Layout.SNAPSHOT_SIZE, Long.BYTES);
            seg.set(ValueLayout.JAVA_INT, NPC_COUNT, 3);
            writeNpc(seg, 0, FLAG_FOLLOWING_NPC | FLAG_MOVING, HIGH_NPC_INDEX, EAST);
            writeNpc(seg, 1, FLAG_FOLLOWING_PLAYER, PLAYER_INDEX, WEST);
            writeNpc(seg, 2, 0, NONE, SOUTH);
            List<Integer> badFacings = new ArrayList<>();

            GameSnapshot snap = new GameSnapshotImpl(
                    new SnapshotView(seg, new OrientationWireDecoder(badFacings::add)));
            Npc followsNpc = snap.npcs().at(0);
            Npc followsPlayer = snap.npcs().at(1);
            Npc idle = snap.npcs().at(2);

            assertEquals(HIGH_NPC_INDEX, followsNpc.followingIndex(), "an i16 read gives -25536");
            assertTrue(followsNpc.isFollowing());
            assertEquals(Optional.of(FollowingType.NPC), followsNpc.followingType());
            assertTrue(followsNpc.isFollowingNpc());
            assertFalse(followsNpc.isFollowingPlayer());
            assertTrue(followsNpc.isMoving(), "bit 0 still decodes beside the new bits");
            assertEquals(Optional.of(Direction.EAST), followsNpc.orientation().compass());

            assertEquals(PLAYER_INDEX, followsPlayer.followingIndex());
            assertEquals(Optional.of(FollowingType.PLAYER), followsPlayer.followingType());
            assertTrue(followsPlayer.isFollowingPlayer());
            assertFalse(followsPlayer.isFollowingNpc());
            assertFalse(followsPlayer.isMoving());
            assertEquals(Optional.of(Direction.WEST), followsPlayer.orientation().compass());

            assertEquals(NONE, idle.followingIndex());
            assertFalse(idle.isFollowing());
            assertEquals(Optional.empty(), idle.followingType());
            assertEquals(Optional.of(Direction.SOUTH), idle.orientation().compass());

            assertEquals(ANIMATION, followsNpc.animationId(), "neighbours of the swap did not move");
            assertEquals(ACTIVE_TYPE, followsNpc.activeTypeId(), "neighbours of the swap did not move");
            assertEquals(List.of(), badFacings, "no facing was read out of followingIndex");
        }
    }

    @Test
    void npcRow_topOfTheNpcRange_isAnIndexNotNone() {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment seg = arena.allocate(Layout.SNAPSHOT_SIZE, Long.BYTES);
            seg.set(ValueLayout.JAVA_INT, NPC_COUNT, 1);
            writeNpc(seg, 0, FLAG_FOLLOWING_NPC, MAX_NPC_INDEX, EAST);

            Npc npc = new GameSnapshotImpl(new SnapshotView(seg)).npcs().at(0);

            assertEquals(MAX_NPC_INDEX, npc.followingIndex(), "an i16 or u16-with-sentinel read gives -1");
            assertTrue(npc.isFollowing());
            assertTrue(npc.isFollowingNpc());
        }
    }

    @Test
    void playerRow_followingTheTopNpcIndex_isAnIndexNotNone() {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment seg = arena.allocate(Layout.SNAPSHOT_SIZE, Long.BYTES);
            seg.set(ValueLayout.JAVA_INT, PLAYER_COUNT, 1);
            writePlayer(seg, 0, FLAG_FOLLOWING_NPC, MAX_NPC_INDEX, EAST);

            Player player = new GameSnapshotImpl(new SnapshotView(seg)).players().at(0);

            assertEquals(MAX_NPC_INDEX, player.followingIndex(), "an i16 or u16-with-sentinel read gives -1");
            assertTrue(player.isFollowing());
            assertTrue(player.isFollowingNpc());
        }
    }

    @Test
    void self_followingTheTopNpcIndex_isAnIndexNotNone() {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment seg = inWorld(arena);
            seg.set(ValueLayout.JAVA_BYTE, SELF + SELF_FLAGS, (byte) FLAG_FOLLOWING_NPC);
            seg.set(ValueLayout.JAVA_INT, SELF + SELF_FOLLOWING, MAX_NPC_INDEX);

            LocalPlayer self = new GameSnapshotImpl(new SnapshotView(seg)).self();

            assertEquals(MAX_NPC_INDEX, self.followingIndex(), "an i16 or u16-with-sentinel read gives -1");
            assertTrue(self.isFollowing());
            assertTrue(self.isFollowingNpc());
        }
    }

    @Test
    void playerRows_readTheI32Index_theKind_andTheMovedFacing() {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment seg = arena.allocate(Layout.SNAPSHOT_SIZE, Long.BYTES);
            seg.set(ValueLayout.JAVA_INT, PLAYER_COUNT, 3);
            writePlayer(seg, 0, FLAG_FOLLOWING_NPC, HIGH_NPC_INDEX, WEST);
            writePlayer(seg, 1, FLAG_FOLLOWING_PLAYER | FLAG_MOVING, PLAYER_INDEX, EAST);
            writePlayer(seg, 2, 0, NONE, SOUTH);

            GameSnapshot snap = new GameSnapshotImpl(new SnapshotView(seg));
            Player followsNpc = snap.players().at(0);
            Player followsPlayer = snap.players().at(1);
            Player idle = snap.players().at(2);

            assertEquals(HIGH_NPC_INDEX, followsNpc.followingIndex());
            assertEquals(Optional.of(FollowingType.NPC), followsNpc.followingType());
            assertTrue(followsNpc.isFollowingNpc());
            assertEquals(Optional.of(Direction.WEST), followsNpc.orientation().compass());

            assertEquals(PLAYER_INDEX, followsPlayer.followingIndex());
            assertEquals(Optional.of(FollowingType.PLAYER), followsPlayer.followingType());
            assertTrue(followsPlayer.isFollowingPlayer());
            assertTrue(followsPlayer.isMoving());
            assertFalse(followsPlayer.isNameTruncated(), "the new bits are not bit 1");
            assertEquals(Optional.of(Direction.EAST), followsPlayer.orientation().compass());

            assertFalse(idle.isFollowing());
            assertEquals(Optional.empty(), idle.followingType());
            assertEquals(ANIMATION, followsNpc.animationId(), "neighbours of the swap did not move");
        }
    }

    @Test
    void self_readsTheI32Index_theKind_andTheMovedFacing() {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment seg = inWorld(arena);
            seg.set(ValueLayout.JAVA_BYTE, SELF + SELF_FLAGS, (byte) FLAG_FOLLOWING_NPC);
            seg.set(ValueLayout.JAVA_INT, SELF + SELF_FOLLOWING, HIGH_NPC_INDEX);
            seg.set(ValueLayout.JAVA_SHORT, SELF + SELF_ORIENTATION, (short) WEST);
            seg.set(ValueLayout.JAVA_INT, SELF + SELF_ANIMATION, ANIMATION);
            seg.set(ValueLayout.JAVA_INT, SELF + SELF_SKILL_COUNT, 0);

            LocalPlayer self = new GameSnapshotImpl(new SnapshotView(seg)).self();

            assertEquals(HIGH_NPC_INDEX, self.followingIndex());
            assertEquals(Optional.of(FollowingType.NPC), self.followingType());
            assertTrue(self.isFollowingNpc());
            assertFalse(self.isFollowingPlayer());
            assertEquals(Optional.of(Direction.WEST), self.orientation().compass());
            assertEquals(ANIMATION, self.animationId());
            assertEquals(Optional.of(FollowingType.NPC), self.withHealth(1, 2).followingType(),
                    "withHealth keeps the flags the kind is read from");
        }
    }

    @Test
    void self_followingAPlayer_andFollowingNothing() {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment seg = inWorld(arena);
            seg.set(ValueLayout.JAVA_BYTE, SELF + SELF_FLAGS, (byte) FLAG_FOLLOWING_PLAYER);
            seg.set(ValueLayout.JAVA_INT, SELF + SELF_FOLLOWING, PLAYER_INDEX);

            LocalPlayer following = new GameSnapshotImpl(new SnapshotView(seg)).self();
            seg.set(ValueLayout.JAVA_BYTE, SELF + SELF_FLAGS, (byte) 0);
            seg.set(ValueLayout.JAVA_INT, SELF + SELF_FOLLOWING, NONE);
            LocalPlayer idle = new GameSnapshotImpl(new SnapshotView(seg)).self();

            assertEquals(PLAYER_INDEX, following.followingIndex());
            assertEquals(Optional.of(FollowingType.PLAYER), following.followingType());
            assertTrue(following.isFollowingPlayer());
            assertEquals(NONE, idle.followingIndex());
            assertFalse(idle.isFollowing());
            assertEquals(Optional.empty(), idle.followingType());
        }
    }

    private static MemorySegment inWorld(Arena arena) {
        MemorySegment seg = arena.allocate(Layout.SNAPSHOT_SIZE, Long.BYTES);
        seg.set(ValueLayout.JAVA_INT, GAME_STATE, IN_GAME);
        seg.set(ValueLayout.JAVA_INT, OWN_INDEX, OWN_SERVER_INDEX);
        seg.set(ValueLayout.JAVA_INT, SELF, OWN_SERVER_INDEX);
        return seg;
    }

    private static void writeNpc(MemorySegment seg, int row, int flags, int following, int facing) {
        long base = NPCS + row * NPC_STRIDE;
        seg.set(ValueLayout.JAVA_BYTE, base + NPC_FLAGS, (byte) flags);
        seg.set(ValueLayout.JAVA_SHORT, base + NPC_ORIENTATION, (short) facing);
        seg.set(ValueLayout.JAVA_INT, base + NPC_ANIMATION, ANIMATION);
        seg.set(ValueLayout.JAVA_INT, base + NPC_FOLLOWING, following);
        seg.set(ValueLayout.JAVA_INT, base + NPC_ACTIVE_TYPE, ACTIVE_TYPE);
    }

    private static void writePlayer(MemorySegment seg, int row, int flags, int following, int facing) {
        long base = PLAYERS + row * PLAYER_STRIDE;
        seg.set(ValueLayout.JAVA_BYTE, base + PLAYER_FLAGS, (byte) flags);
        seg.set(ValueLayout.JAVA_SHORT, base + PLAYER_ORIENTATION, (short) facing);
        seg.set(ValueLayout.JAVA_INT, base + PLAYER_ANIMATION, ANIMATION);
        seg.set(ValueLayout.JAVA_INT, base + PLAYER_FOLLOWING, following);
    }
}
