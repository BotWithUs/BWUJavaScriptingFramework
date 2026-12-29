package com.botwithus.bot.cli.command.impl;

import com.botwithus.bot.api.snapshot.LocalPlayer;
import com.botwithus.bot.api.snapshot.Orientation;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** {@code player} prints the follow target with its kind, since an index alone is ambiguous. */
class PlayerCommandFollowingTest {

    private static final int NPC_BIT = 1 << 2;
    private static final int PLAYER_BIT = 1 << 3;
    private static final int HIGH_NPC_INDEX = 40000;
    private static final int PLAYER_INDEX = 325;
    private static final int NONE = -1;

    @Test
    void label_namesTheKind() {
        assertEquals("npc 40000", PlayerCommand.followingLabel(self(NPC_BIT, HIGH_NPC_INDEX)));
        assertEquals("player 325", PlayerCommand.followingLabel(self(PLAYER_BIT, PLAYER_INDEX)));
    }

    @Test
    void label_none_andKindUnknown() {
        assertEquals("none", PlayerCommand.followingLabel(self(0, NONE)));
        assertEquals("325 (kind unknown)", PlayerCommand.followingLabel(self(0, PLAYER_INDEX)));
    }

    private static LocalPlayer self(int flags, int followingIndex) {
        return new LocalPlayer(1, 3, 3200, 3200, 0, flags, followingIndex, NONE, 0, NONE, 0,
                false, NONE, LocalPlayer.HEALTH_UNKNOWN, LocalPlayer.HEALTH_UNKNOWN, List.of(),
                Orientation.unknown());
    }
}
