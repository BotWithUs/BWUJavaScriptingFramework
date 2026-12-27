package com.botwithus.bot.cli.gui.usermode.board;

import com.botwithus.bot.cli.events.ClientKey;

import java.util.List;

/**
 * The data behind Normal mode. The live implementation reads the host's client
 * registry; the dev-only preview supplies fixtures through the same seam, so both
 * render through exactly the same UI code.
 */
public interface ClientBoard {

    /**
     * Starts a frame: until {@link #endFrame()}, {@link #clients()} may answer every
     * caller with one reading. The shell calls both, around everything it draws. A
     * board whose reading is free, such as a fixture, need not override either.
     */
    default void beginFrame() { }

    /** Ends the frame: from here on {@link #clients()} reads afresh on every call. */
    default void endFrame() { }

    /**
     * One card per client, in the order each was first seen. Called several times a
     * frame. Within a frame the answer may not show an action taken earlier in it;
     * the next frame's does.
     */
    List<ClientView> clients();

    BoardStatus status();

    /** The installed scripts. Called once when the picker opens, not per frame. */
    List<ScriptEntry> catalog();

    /**
     * The picker's "Your subscriptions" group as seen from {@code client}: which
     * subscribed scripts exist, and whether each is installed there. Called every
     * frame while the picker is open, so install progress shows as it happens.
     */
    SubscriptionGroup subscriptions(ClientKey client);

    ClientActions actions();
}
