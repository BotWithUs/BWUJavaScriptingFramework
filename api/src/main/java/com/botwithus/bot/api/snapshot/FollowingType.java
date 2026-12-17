package com.botwithus.bot.api.snapshot;

import java.util.Optional;

/**
 * What kind of entity an NPC or player is following (wire v26). The index alone cannot say: NPC
 * and player server indices are separate number spaces, so "following 325" is a different entity
 * depending on the kind.
 *
 * <p>{@code followingIndex} is the predicate: an entity is following exactly when it is not
 * {@link #NO_TARGET}. The kind comes from two bits of the row's flags byte, which the producer sets
 * only together with a real index. Resolve the target with the matching lookup:
 * {@code GameSnapshot.npcs().byServerIndex(i)} for {@link #NPC},
 * {@code GameSnapshot.players().byServerIndex(i)} for {@link #PLAYER}.</p>
 */
public enum FollowingType {

    /** The follow target is an NPC; its index can be anywhere in {@code 0..65535}. */
    NPC,
    /** The follow target is a player. */
    PLAYER;

    /** {@code followingIndex} when the entity follows nothing. */
    public static final int NO_TARGET = -1;

    /** Bit 2 of an entity row's {@code flags}; mirrors {@code kFlagFollowingNpc} on the wire. */
    public static final int FLAG_FOLLOWING_NPC = 1 << 2;

    /** Bit 3 of an entity row's {@code flags}; mirrors {@code kFlagFollowingPlayer} on the wire. */
    public static final int FLAG_FOLLOWING_PLAYER = 1 << 3;

    /**
     * The kind a row's {@code flags} and {@code followingIndex} describe. Empty when the index is
     * {@link #NO_TARGET}, and also when the bits do not name exactly one kind, which a producer
     * keeping the wire contract never writes: an index with no kind is reported as following an
     * unknown kind rather than guessed.
     *
     * @param flags          the row's flags byte
     * @param followingIndex the row's follow target index, or {@link #NO_TARGET}
     */
    public static Optional<FollowingType> of(int flags, int followingIndex) {
        if (followingIndex == NO_TARGET) {
            return Optional.empty();
        }
        boolean isNpc = (flags & FLAG_FOLLOWING_NPC) != 0;
        boolean isPlayer = (flags & FLAG_FOLLOWING_PLAYER) != 0;
        if (isNpc == isPlayer) {
            return Optional.empty();
        }
        return Optional.of(isNpc ? NPC : PLAYER);
    }
}
