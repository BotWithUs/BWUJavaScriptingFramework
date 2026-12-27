package com.botwithus.bot.core.shm;

import org.junit.jupiter.api.Test;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The six entity-index reads go through {@link EntityIndexWire} so a server
 * index past {@link Short#MAX_VALUE} survives the trip: an unsigned read turns
 * a stored {@code 37244} into {@code 37244}, a signed short would hand back
 * {@code -28292}, which never equals {@code Npc.serverIndex()}.
 *
 * <p>{@link EntityIndexWireTest} already covers the decoder in isolation. This
 * class covers the call sites: each test writes {@code 37244} at ONE field of a
 * fresh zeroed snapshot segment — the row count the accessor bounds-checks
 * included — and asserts the view accessor returns it. Every other field stays
 * zero, so a read of a neighbouring field fails too.</p>
 */
class EntityIndexViewTest {

    /** A server index past {@link Short#MAX_VALUE}: a signed read turns it negative. */
    private static final int SERVER_INDEX = 37244;

    /** The producer's "no entity" sentinel, stored as {@code 0xFFFF}. */
    private static final int NONE = -1;

    @Test
    void selfFollowingIndex_readsAnIndexPastShortMax() {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment seg = emptySnapshot(arena);
            writeIndex(seg, Layout.SNAP_SELF_OFFSET + Layout.LP_FOLLOWINGINDEX_OFFSET);

            assertEquals(SERVER_INDEX, new SnapshotView(seg).self().followingIndex());
        }
    }

    @Test
    void selfTargetIndex_readsAnIndexPastShortMax() {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment seg = emptySnapshot(arena);
            writeIndex(seg, Layout.SNAP_SELF_OFFSET + Layout.LP_TARGETINDEX_OFFSET);

            assertEquals(SERVER_INDEX, new SnapshotView(seg).self().targetIndex());
        }
    }

    @Test
    void selfTargetIndex_readsTheNoneSentinelAsMinusOne() {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment seg = emptySnapshot(arena);
            writeNone(seg, Layout.SNAP_SELF_OFFSET + Layout.LP_TARGETINDEX_OFFSET);

            assertEquals(NONE, new SnapshotView(seg).self().targetIndex());
        }
    }

    @Test
    void npcFollowingIndex_readsAnIndexPastShortMax() {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment seg = emptySnapshot(arena);
            seg.set(ValueLayout.JAVA_INT, Layout.SNAP_NPCCOUNT_OFFSET, 1);
            writeIndex(seg, Layout.SNAP_NPCS_OFFSET + Layout.NPC_FOLLOWINGINDEX_OFFSET);

            assertEquals(SERVER_INDEX, new SnapshotView(seg).npcAt(0).followingIndex());
        }
    }

    @Test
    void playerFollowingIndex_readsAnIndexPastShortMax() {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment seg = emptySnapshot(arena);
            seg.set(ValueLayout.JAVA_INT, Layout.SNAP_PLAYERCOUNT_OFFSET, 1);
            writeIndex(seg, Layout.SNAP_PLAYERS_OFFSET + Layout.PLAYER_FOLLOWINGINDEX_OFFSET);

            assertEquals(SERVER_INDEX, new SnapshotView(seg).playerAt(0).followingIndex());
        }
    }

    @Test
    void projectileSourceIndex_readsAnIndexPastShortMax() {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment seg = emptySnapshot(arena);
            seg.set(ValueLayout.JAVA_INT, Layout.SNAP_PROJECTILECOUNT_OFFSET, 1);
            writeIndex(seg, Layout.SNAP_PROJECTILES_OFFSET + Layout.PROJECTILE_SOURCEINDEX_OFFSET);

            assertEquals(SERVER_INDEX, new SnapshotView(seg).projectileAt(0).sourceIndex());
        }
    }

    @Test
    void projectileTargetIndex_readsAnIndexPastShortMax() {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment seg = emptySnapshot(arena);
            seg.set(ValueLayout.JAVA_INT, Layout.SNAP_PROJECTILECOUNT_OFFSET, 1);
            writeIndex(seg, Layout.SNAP_PROJECTILES_OFFSET + Layout.PROJECTILE_TARGETINDEX_OFFSET);

            assertEquals(SERVER_INDEX, new SnapshotView(seg).projectileAt(0).targetIndex());
        }
    }

    @Test
    void projectileSourceIndex_readsTheNoneSentinelAsMinusOne() {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment seg = emptySnapshot(arena);
            seg.set(ValueLayout.JAVA_INT, Layout.SNAP_PROJECTILECOUNT_OFFSET, 1);
            writeNone(seg, Layout.SNAP_PROJECTILES_OFFSET + Layout.PROJECTILE_SOURCEINDEX_OFFSET);

            assertEquals(NONE, new SnapshotView(seg).projectileAt(0).sourceIndex());
        }
    }

    @Test
    void projectileTargetIndex_readsTheNoneSentinelAsMinusOne() {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment seg = emptySnapshot(arena);
            seg.set(ValueLayout.JAVA_INT, Layout.SNAP_PROJECTILECOUNT_OFFSET, 1);
            writeNone(seg, Layout.SNAP_PROJECTILES_OFFSET + Layout.PROJECTILE_TARGETINDEX_OFFSET);

            assertEquals(NONE, new SnapshotView(seg).projectileAt(0).targetIndex());
        }
    }

    /** A snapshot segment big enough for the accessors, zeroed; the counts stay 0. */
    private static MemorySegment emptySnapshot(Arena arena) {
        return arena.allocate(Layout.SNAPSHOT_SIZE, Long.BYTES);
    }

    /** Stores {@link #SERVER_INDEX} at {@code offset} as the producer's u16 field. */
    private static void writeIndex(MemorySegment seg, long offset) {
        seg.set(ValueLayout.JAVA_SHORT, offset, (short) SERVER_INDEX);
    }

    /** Stores the producer's "no entity" sentinel at {@code offset}. */
    private static void writeNone(MemorySegment seg, long offset) {
        seg.set(ValueLayout.JAVA_SHORT, offset, (short) NONE);
    }
}