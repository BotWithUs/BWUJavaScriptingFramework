package com.botwithus.bot.api.snapshot;

import java.util.Optional;

/**
 * Snapshot of one player at the producer's current tick.
 *
 * @param serverIndex    server-side player slot
 * @param tileX          absolute world tile X
 * @param tileY          absolute world tile Y
 * @param plane          {@code 0..3}
 * @param flags          bitset; bit 0 = moving (see {@link #isMoving()}), bits 2 and 3 = the kind
 *                       of follow target (see {@link #followingType()})
 * @param followingIndex server index of the follow target, or {@code -1} when none. An NPC index
 *                       can be anything in {@code 0..65534}; {@link #followingType()} says
 *                       whether it is an NPC or a player index
 * @param animationId    current animation id, or {@code -1}
 * @param stanceId       current stance id
 * @param combatLevel    combat level, or {@code 0} if not computed
 * @param spotAnimId     first active spot anim (graphic) id, or {@code -1} if none
 * @param orientation    rendered facing (wire v21); {@link Orientation#unknown()} when not read
 * @param name           display name (wire v24), never {@code null}, exactly as the client holds
 *                       it (it can contain U+00A0, a no-break space, where the account name has
 *                       a space). <b>Empty means the name is not known yet</b>, not that the
 *                       player has none: the client writes the name while it decodes the
 *                       player's appearance, so a player who has only just come into view reads
 *                       {@code ""} for a while. When {@link #isNameTruncated()} is true this is
 *                       a prefix of the real name.
 * @param serverTileX    tile X the server last sent this player towards (wire v25), or
 *                       {@link #SERVER_TILE_UNKNOWN}. {@link #tileX()} is where the player is
 *                       <b>drawn</b>; this is where it is <b>going</b>. It leads during a walk (1 to
 *                       3 tiles on a running player) and both end on the same tile. Do not assume
 *                       they are equal on an idle player: forced movement moves this one first
 * @param serverTileY    tile Y, as {@link #serverTileX()}
 * @param serverPlane    plane of that tile (wire v25), or {@link #SERVER_TILE_UNKNOWN}. Only plane
 *                       0 has been read live
 */
public record Player(
        int serverIndex,
        int tileX,
        int tileY,
        int plane,
        int flags,
        int followingIndex,
        int animationId,
        int stanceId,
        int combatLevel,
        int spotAnimId,
        Orientation orientation,
        String name,
        int serverTileX,
        int serverTileY,
        int serverPlane
) {

    private static final int FLAG_MOVING = 1;

    /** Bit 1 of {@link #flags()}; mirrors {@code kFlagNameTruncated} on the wire. */
    private static final int FLAG_NAME_TRUNCATED = 1 << 1;

    /** {@link #name()} when the name is not known yet. */
    public static final String NAME_UNKNOWN = "";

    /**
     * {@link #serverTileX()}, {@link #serverTileY()} and {@link #serverPlane()} with no reading.
     * On the beta client channel it
     * is always this: a normal result, not a fault.
     */
    public static final int SERVER_TILE_UNKNOWN = -1;

    public Player {
        if (name == null) {
            name = NAME_UNKNOWN;
        }
    }

    /** Builds a row with an unknown facing and name; kept so pre-v21 callers compile unchanged. */
    public Player(int serverIndex, int tileX, int tileY, int plane, int flags,
                  int followingIndex, int animationId, int stanceId, int combatLevel,
                  int spotAnimId) {
        this(serverIndex, tileX, tileY, plane, flags, followingIndex, animationId, stanceId,
                combatLevel, spotAnimId, Orientation.unknown());
    }

    /** Builds a row with an unknown name; kept so pre-v24 callers compile unchanged. */
    public Player(int serverIndex, int tileX, int tileY, int plane, int flags,
                  int followingIndex, int animationId, int stanceId, int combatLevel,
                  int spotAnimId, Orientation orientation) {
        this(serverIndex, tileX, tileY, plane, flags, followingIndex, animationId, stanceId,
                combatLevel, spotAnimId, orientation, NAME_UNKNOWN);
    }

    /** Builds a row with an unknown server tile; kept so pre-v25 callers compile unchanged. */
    public Player(int serverIndex, int tileX, int tileY, int plane, int flags,
                  int followingIndex, int animationId, int stanceId, int combatLevel,
                  int spotAnimId, Orientation orientation, String name) {
        this(serverIndex, tileX, tileY, plane, flags, followingIndex, animationId, stanceId,
                combatLevel, spotAnimId, orientation, name, SERVER_TILE_UNKNOWN,
                SERVER_TILE_UNKNOWN, SERVER_TILE_UNKNOWN);
    }

    /** True when {@link #serverTileX()}, {@link #serverTileY()} and {@link #serverPlane()} are a real reading. */
    public boolean hasServerTile() {
        return serverTileX != SERVER_TILE_UNKNOWN && serverTileY != SERVER_TILE_UNKNOWN
                && serverPlane != SERVER_TILE_UNKNOWN;
    }

    /** True when the name is known, i.e. {@link #name()} is not empty. */
    public boolean hasName() {
        return !name.isEmpty();
    }

    /**
     * True when {@link #name()} is a prefix: the client's name was longer than the 15 bytes the
     * wire carries. RS3 display names are at most 12 bytes, so this means something unusual. A
     * truncated name never matches an exact-name filter.
     */
    public boolean isNameTruncated() {
        return (flags & FLAG_NAME_TRUNCATED) != 0;
    }

    public boolean isMoving() {
        return (flags & FLAG_MOVING) != 0;
    }

    /** True when this player is following something: {@link #followingIndex()} is not {@code -1}. */
    public boolean isFollowing() {
        return followingIndex != FollowingType.NO_TARGET;
    }

    /**
     * The kind of entity this player is following (wire v26), or empty when it follows nothing.
     * {@link #followingIndex()} is an NPC index for {@link FollowingType#NPC} and a player
     * index for {@link FollowingType#PLAYER}. Empty while {@link #isFollowing()} is true only
     * when the producer named no single kind; see {@link FollowingType#of}.
     */
    public Optional<FollowingType> followingType() {
        return FollowingType.of(flags, followingIndex);
    }

    /** True when this player is following an NPC; {@link #followingIndex()} is then an NPC index. */
    public boolean isFollowingNpc() {
        return followingType().filter(FollowingType.NPC::equals).isPresent();
    }

    /** True when this player is following a player; {@link #followingIndex()} is then a player index. */
    public boolean isFollowingPlayer() {
        return followingType().filter(FollowingType.PLAYER::equals).isPresent();
    }
}
