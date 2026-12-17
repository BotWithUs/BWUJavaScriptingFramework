package com.botwithus.bot.core.shm;

import org.junit.jupiter.api.Test;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * v26 is a hard bump with no dual-version reading: a v25 producer still writes followingIndex as
 * an i16 where v26 has orientation, so binding to it would read wrong numbers, not fail. The
 * versions are literals so the test cannot follow {@link Layout#PROTOCOL_VERSION} wherever it goes.
 */
class SharedRegionVersionTest {

    private static final int V25 = 25;
    private static final int V26 = 26;
    private static final int V27 = 27;

    @Test
    void aV26ProducerIsAccepted() {
        try (Arena arena = Arena.ofConfined()) {
            assertDoesNotThrow(() -> SharedRegion.validateMagicAndVersion(header(arena, V26)));
        }
    }

    @Test
    void aV25ProducerIsRefused() {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment header = header(arena, V25);
            assertThrows(SharedMemoryException.class, () -> SharedRegion.validateMagicAndVersion(header));
        }
    }

    @Test
    void aNewerProducerIsRefused() {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment header = header(arena, V27);
            assertThrows(SharedMemoryException.class, () -> SharedRegion.validateMagicAndVersion(header));
        }
    }

    private static MemorySegment header(Arena arena, int version) {
        MemorySegment header = arena.allocate(Layout.HEADER_SIZE);
        header.set(ValueLayout.JAVA_INT, Layout.HEADER_MAGIC_OFFSET, Layout.MAGIC);
        header.set(ValueLayout.JAVA_INT, Layout.HEADER_VERSION_OFFSET, version);
        header.set(ValueLayout.JAVA_INT, Layout.HEADER_HEADERSIZE_OFFSET, Layout.HEADER_SIZE);
        return header;
    }
}
