package com.botwithus.bot.api.model;

/**
 * A world-anchored spot animation (graphic) currently playing on a tile.
 * Returned by {@link com.botwithus.bot.api.GameAPI#querySpotAnims()}.
 *
 * <p>Only tile-anchored spot animations are reported — graphics attached to
 * an NPC or player are not. There is no name for the id: the API has no
 * {@code SpotAnimType}, so match on {@link #id()}.</p>
 *
 * @param id    spot-anim (graphic) id
 * @param tileX absolute world tile X
 * @param tileY absolute world tile Y
 * @param plane always {@link #UNKNOWN_PLANE}: no plane is reported today. Do not filter on it.
 */
public record SpotAnimation(int id, int tileX, int tileY, int plane) {

    /** The plane value every row carries: no plane is reported today, so {@link #plane()} is
     *  always this. Script authors should not filter spot animations by plane. */
    public static final int UNKNOWN_PLANE = -1;
}
