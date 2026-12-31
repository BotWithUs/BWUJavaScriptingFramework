package com.botwithus.bot.core.worldwalker;

import com.botwithus.bot.api.snapshot.DynamicRegion;

import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;
import java.lang.foreign.StructLayout;
import java.lang.foreign.ValueLayout;

/**
 * Panama {@link StructLayout} definitions and shared sentinel constants for the
 * WorldWalker C ABI ({@code worldwalker.dll}). Wire shapes mirror
 * {@code WorldWalker/src/c_api/worldwalker_c.h} byte-for-byte; sizes are pinned
 * by {@code static_assert}s on the C++ side and re-validated below.
 *
 * <p>Callers obtain sized storage with {@code arena.allocate(LAYOUT)} and access
 * fields through the named offset constants on each layout's owner type
 * (e.g. {@link WwPath#STEPS_OFFSET}). The offsets are hand-written rather than
 * derived via {@code VarHandle} to stay grep-friendly with the C header.</p>
 *
 * <p>This class is package-private — public callers go through
 * {@link WorldWalker} or the typed records.</p>
 */
final class WorldWalkerLayouts {

    private WorldWalkerLayouts() {}

    // ── ww_result / WW_STATUS_* / WW_EVENT_* / WW_STEP_KIND_* sentinels ────

    static final int WW_OK            = 0;
    static final int WW_ERR_INVALID   = 1;
    static final int WW_ERR_NOT_FOUND = 2;
    static final int WW_ERR_VERSION   = 3;
    static final int WW_ERR_IO        = 4;
    static final int WW_ERR_INTERNAL  = 5;

    static final int WW_STEP_KIND_WALK       = 0;
    static final int WW_STEP_KIND_TRANSITION = 1;

    static final int WW_STATUS_ARRIVED   = 0;
    static final int WW_STATUS_FAILED    = 1;
    static final int WW_STATUS_CANCELLED = 2;

    // ── Ceilings on native-reported element counts ────────────────────────
    //
    // Every count that arrives from the C side sizes both a reinterpret() view
    // and a Java array. A garbage-but-in-int-range count (~2e9) produces a
    // multi-GB view and a loop that walks off the real buffer before it
    // faults — which takes the whole JVM down, and with it every connected
    // client. Bounding the count turns that into a typed exception on one
    // call. The ceilings are deliberately far above any real value so a
    // legitimate result can never trip them.

    /**
     * Ceiling on {@code WwPath.stepCount}. WALK steps are chunked at 16 tiles
     * ({@code kWalkChunkTiles} in {@code PathAssembler.cpp}) and a world axis is
     * 16384 tiles, so this admits roughly 64 full world crossings — orders of
     * magnitude past any route the planner can assemble, while capping the
     * steps view at 1 MiB.
     */
    static final int MAX_PATH_STEPS = 1 << 16;

    /**
     * Ceiling on the id count of a batched {@code readVarbits} /
     * {@code readItemCounts} upcall. A capability snapshot carries on the order
     * of tens of entries; this caps the pair of views at 256 KiB each.
     */
    static final int MAX_BATCH_IDS = 1 << 16;

    static final int WW_EVENT_STEP_ADVANCED       = 0;
    static final int WW_EVENT_WALKING_TO_INTERACT = 1;
    static final int WW_EVENT_TELEPORT_INITIATED  = 2;
    static final int WW_EVENT_STUCK               = 3;
    static final int WW_EVENT_REPLAN_STARTED      = 4;
    static final int WW_EVENT_ARRIVED             = 5;
    static final int WW_EVENT_FAILED              = 6;

    // ── Struct layouts ─────────────────────────────────────────────────────

    /** {@code WwTile { i32 x, y, plane; }} — 12 bytes. */
    static final StructLayout WW_TILE = MemoryLayout.structLayout(
            ValueLayout.JAVA_INT.withName("x"),
            ValueLayout.JAVA_INT.withName("y"),
            ValueLayout.JAVA_INT.withName("plane")
    );

    /** {@code WwGoal { i32 x, y, plane, radius; }} — 16 bytes. */
    static final StructLayout WW_GOAL = MemoryLayout.structLayout(
            ValueLayout.JAVA_INT.withName("x"),
            ValueLayout.JAVA_INT.withName("y"),
            ValueLayout.JAVA_INT.withName("plane"),
            ValueLayout.JAVA_INT.withName("radius")
    );

    /** {@code WwStep { u8 kind; u8 plane; u16 pad; i32 targetX, targetY; u32 transitionIndex; }} — 16 bytes. */
    static final StructLayout WW_STEP = MemoryLayout.structLayout(
            ValueLayout.JAVA_BYTE.withName("kind"),
            ValueLayout.JAVA_BYTE.withName("plane"),
            ValueLayout.JAVA_SHORT.withName("pad"),
            ValueLayout.JAVA_INT.withName("targetX"),
            ValueLayout.JAVA_INT.withName("targetY"),
            ValueLayout.JAVA_INT.withName("transitionIndex")
    );

    /** {@code WwPath { WwStep* steps; usize stepCount; f32 cost; i32 pad; }} — 24 bytes on 64-bit. */
    static final StructLayout WW_PATH = MemoryLayout.structLayout(
            ValueLayout.ADDRESS.withName("steps"),
            ValueLayout.JAVA_LONG.withName("stepCount"),
            ValueLayout.JAVA_FLOAT.withName("cost"),
            ValueLayout.JAVA_INT.withName("pad")
    );

    /** {@code WwCapabilityEntry { i32 id; i32 value; }} — 8 bytes. */
    static final StructLayout WW_CAPABILITY_ENTRY = MemoryLayout.structLayout(
            ValueLayout.JAVA_INT.withName("id"),
            ValueLayout.JAVA_INT.withName("value")
    );

    /** {@code WwCapabilitySnapshot} — four (ptr, count) runs, 64 bytes on 64-bit. */
    static final StructLayout WW_CAPABILITY_SNAPSHOT = MemoryLayout.structLayout(
            ValueLayout.ADDRESS.withName("skills"),
            ValueLayout.JAVA_LONG.withName("skillCount"),
            ValueLayout.ADDRESS.withName("items"),
            ValueLayout.JAVA_LONG.withName("itemCount"),
            ValueLayout.ADDRESS.withName("varbits"),
            ValueLayout.JAVA_LONG.withName("varbitCount"),
            ValueLayout.ADDRESS.withName("varps"),
            ValueLayout.JAVA_LONG.withName("varpCount")
    );

    /**
     * {@code WwInstanceChunks} — the dynamic-region descriptor grid handed down at
     * every (re-)plan: two origin scalars, two grid dimensions, then a
     * (ptr, count) run over the plane-major descriptor array. 32 bytes on 64-bit
     * (four ints pack into 16, then the pointer aligns at 16).
     *
     * <p>UNITS TRAP: {@code originMapX}/{@code originMapY} are MAPSQUARES while
     * {@code gridW}/{@code gridH} are CHUNKS — the same trap the wire spec and
     * {@link com.botwithus.bot.api.snapshot.DynamicRegion} both call out.</p>
     */
    static final StructLayout WW_INSTANCE_CHUNKS = MemoryLayout.structLayout(
            ValueLayout.JAVA_INT.withName("originMapX"),
            ValueLayout.JAVA_INT.withName("originMapY"),
            ValueLayout.JAVA_INT.withName("gridW"),
            ValueLayout.JAVA_INT.withName("gridH"),
            ValueLayout.ADDRESS.withName("descriptors"),
            ValueLayout.JAVA_LONG.withName("descriptorCount")
    );

    static final long IC_ORIGIN_MAP_X_OFFSET      =  0;
    static final long IC_ORIGIN_MAP_Y_OFFSET      =  4;
    static final long IC_GRID_W_OFFSET            =  8;
    static final long IC_GRID_H_OFFSET            = 12;
    static final long IC_DESCRIPTORS_OFFSET       = 16;
    static final long IC_DESCRIPTOR_COUNT_OFFSET  = 24;

    /** {@code WwEvent { i32 kind; i32 pad; i32 stepIndex; i32 transitionIndex; }} — 16 bytes. */
    static final StructLayout WW_EVENT = MemoryLayout.structLayout(
            ValueLayout.JAVA_INT.withName("kind"),
            ValueLayout.JAVA_INT.withName("pad"),
            ValueLayout.JAVA_INT.withName("stepIndex"),
            ValueLayout.JAVA_INT.withName("transitionIndex")
    );

    /**
     * {@code WwCallbacks} — opaque {@code user} cookie + fourteen function pointers
     * (fifteen 8-byte slots), 120 bytes on 64-bit. Field order is fixed by the C
     * struct in {@code worldwalker_c.h}: any reorder there must reorder both
     * this layout and the offset constants below.
     */
    static final StructLayout WW_CALLBACKS = MemoryLayout.structLayout(
            ValueLayout.ADDRESS.withName("user"),
            ValueLayout.ADDRESS.withName("readPosition"),
            ValueLayout.ADDRESS.withName("readCapability"),
            ValueLayout.ADDRESS.withName("readInstance"),
            ValueLayout.ADDRESS.withName("readItemCount"),
            ValueLayout.ADDRESS.withName("readVarbits"),
            ValueLayout.ADDRESS.withName("readItemCounts"),
            ValueLayout.ADDRESS.withName("isItemWorn"),
            ValueLayout.ADDRESS.withName("isInterfaceOpen"),
            ValueLayout.ADDRESS.withName("walkTo"),
            ValueLayout.ADDRESS.withName("interact"),
            ValueLayout.ADDRESS.withName("runChainStep"),
            ValueLayout.ADDRESS.withName("sleepTicks"),
            ValueLayout.ADDRESS.withName("shouldCancel"),
            ValueLayout.ADDRESS.withName("onEvent")
    );

    // WwCallbacks slot offsets — one pointer wide each, packed at 8B stride.
    static final long CB_USER_OFFSET              =   0;
    static final long CB_READ_POSITION_OFFSET     =   8;
    static final long CB_READ_CAPABILITY_OFFSET   =  16;
    static final long CB_READ_INSTANCE_OFFSET     =  24;
    static final long CB_READ_ITEM_COUNT_OFFSET   =  32;
    static final long CB_READ_VARBITS_OFFSET      =  40;
    static final long CB_READ_ITEM_COUNTS_OFFSET  =  48;
    static final long CB_IS_ITEM_WORN_OFFSET      =  56;
    static final long CB_IS_INTERFACE_OPEN_OFFSET =  64;
    static final long CB_WALK_TO_OFFSET           =  72;
    static final long CB_INTERACT_OFFSET          =  80;
    static final long CB_RUN_CHAIN_STEP_OFFSET    =  88;
    static final long CB_SLEEP_TICKS_OFFSET       =  96;
    static final long CB_SHOULD_CANCEL_OFFSET     = 104;
    static final long CB_ON_EVENT_OFFSET          = 112;

    /** Size of {@code WwTransitionInfo}, of which the host reads one field. */
    static final long WW_TRANSITION_INFO_BYTES = 912;
    /** {@code i32 isRuntimeLoaded}: non-zero when a teleport load appended the transition. */
    static final long TI_IS_RUNTIME_LOADED_OFFSET = 12;

    // Pin layout sizes so a future structLayout typo trips the class loader
    // rather than misreading bytes at runtime.
    static {
        assertSize(WW_TILE,                12, "WwTile");
        assertSize(WW_GOAL,                16, "WwGoal");
        assertSize(WW_STEP,                16, "WwStep");
        assertSize(WW_PATH,                24, "WwPath");
        assertSize(WW_CAPABILITY_ENTRY,     8, "WwCapabilityEntry");
        assertSize(WW_CAPABILITY_SNAPSHOT, 64, "WwCapabilitySnapshot");
        assertSize(WW_EVENT,               16, "WwEvent");
        assertSize(WW_INSTANCE_CHUNKS,     32, "WwInstanceChunks");
        assertSize(WW_CALLBACKS,          120, "WwCallbacks");
    }

    /**
     * Marshal a dynamic-region descriptor grid into a {@code WwInstanceChunks}
     * at {@code view}, allocating the descriptor array from {@code allocator}.
     *
     * <p>The struct is zeroed first, so a null, static, truncated or empty
     * region leaves the native side reading "not an instance" — the ordinary
     * answer for an overworld scene.</p>
     *
     * <p>One implementation for both callers: the executor's {@code readInstance}
     * upcall and the one-shot {@code ww_query_ex} downcall write the identical
     * six fields, and a future field on the C struct must not be able to reach
     * one and miss the other.</p>
     *
     * @return {@code true} when a grid was written, {@code false} when the
     *         struct was left zeroed
     */
    static boolean writeInstanceChunks(SegmentAllocator allocator, MemorySegment view,
                                       DynamicRegion instance) {
        view.fill((byte) 0);
        if (instance == null || !instance.isInstance() || instance.isTruncated()) {
            return false;
        }
        int count = instance.chunkCount();
        if (count <= 0) {
            return false;
        }
        MemorySegment cells = allocator.allocate(ValueLayout.JAVA_INT, count);
        for (int i = 0; i < count; i++) {
            cells.setAtIndex(ValueLayout.JAVA_INT, i, instance.chunkAt(i));
        }
        view.set(ValueLayout.JAVA_INT,  IC_ORIGIN_MAP_X_OFFSET, instance.originMapX());
        view.set(ValueLayout.JAVA_INT,  IC_ORIGIN_MAP_Y_OFFSET, instance.originMapY());
        view.set(ValueLayout.JAVA_INT,  IC_GRID_W_OFFSET, instance.gridW());
        view.set(ValueLayout.JAVA_INT,  IC_GRID_H_OFFSET, instance.gridH());
        view.set(ValueLayout.ADDRESS,   IC_DESCRIPTORS_OFFSET, cells);
        view.set(ValueLayout.JAVA_LONG, IC_DESCRIPTOR_COUNT_OFFSET, count);
        return true;
    }

    /**
     * Validate a native-reported element count against a ceiling and narrow it
     * to {@code int}.
     *
     * <p>Callers must run this <em>before</em> using the count to size a
     * {@code reinterpret()} view or allocate an array — see the ceiling
     * constants above for why an unbounded count is a JVM-lifetime hazard
     * rather than a merely-wrong answer.</p>
     *
     * @param what human-readable name of the count, for the exception message
     * @throws WorldWalkerException when the count is negative or above
     *         {@code ceiling}
     */
    static int boundedCount(long count, int ceiling, String what) {
        if (count < 0 || count > ceiling) {
            throw new WorldWalkerException(
                    what + " out of range: " + count + " (ceiling " + ceiling + ")");
        }
        return (int) count;
    }

    private static void assertSize(MemoryLayout layout, long expected, String name) {
        if (layout.byteSize() != expected) {
            throw new AssertionError(
                    name + " layout size " + layout.byteSize() + " != expected " + expected);
        }
    }
}
