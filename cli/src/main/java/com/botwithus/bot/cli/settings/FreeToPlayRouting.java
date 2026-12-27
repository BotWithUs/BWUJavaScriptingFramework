package com.botwithus.bot.cli.settings;

/**
 * Whether the world walker plans as a free-to-play account ({@code walking.freeToPlay}).
 *
 * <p>On by default. It makes no difference to a members account: the restriction
 * applies only to a walk that starts while the account reads as not a member. A
 * saved {@link #OFF} is a choice someone made, and stays.</p>
 */
public enum FreeToPlayRouting {
    /** Plan every walk as a member, whatever the account is. */
    OFF,
    /** Keep a free-to-play account off members routes and members land. */
    RESTRICT_WHEN_FREE_TO_PLAY;

    /** Whether walks are restricted when the account is free-to-play. */
    public boolean isRestricting() {
        return this == RESTRICT_WHEN_FREE_TO_PLAY;
    }
}
