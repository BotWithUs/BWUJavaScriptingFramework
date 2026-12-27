package com.botwithus.bot.core.runtime;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ManagementCallerTagTest {

    private static final String FIRST = ManagementCallerTag.ownerOf("First", 1L);
    private static final String SECOND = ManagementCallerTag.ownerOf("Second", 1L);

    private final ManagementCallerTag tag = new ManagementCallerTag();

    @Test
    @DisplayName("runAs puts the thread's previous management script back")
    void runAs_restoresThePreviousOwner() {
        tag.enter(FIRST);

        tag.runAs(SECOND, () -> assertEquals(SECOND, tag.current()));

        assertEquals(FIRST, tag.current());
    }

    @Test
    @DisplayName("runAs leaves a host thread untagged, also when the callback throws")
    void runAs_restoresTheHost() {
        assertThrows(IllegalStateException.class, () -> tag.runAs(SECOND, () -> {
            throw new IllegalStateException("script bug");
        }));

        assertNull(tag.current());
    }
}
