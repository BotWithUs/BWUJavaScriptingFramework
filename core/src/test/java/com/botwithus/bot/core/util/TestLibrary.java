package com.botwithus.bot.core.util;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/** Builds the bytes of a small Windows library that has headers and an import table and nothing to run. */
final class TestLibrary {

    private static final int PE = 0x80;
    private static final int OPTIONAL_BYTES = 240;
    private static final int SECTION = PE + 24 + OPTIONAL_BYTES;
    private static final int CONTENT_OFFSET = 0x200;
    private static final int CONTENT_BYTES = 0x200;
    private static final int CONTENT_ADDRESS = 0x1000;
    private static final int NAMES = 0x100;
    private static final int NAME_BYTES = 0x20;
    private static final int IMPORT_BYTES = 20;

    static final int BYTES = CONTENT_OFFSET + CONTENT_BYTES;

    private TestLibrary() {
    }

    /** A 64-bit library with {@code count} imports that all share one copy of {@code name}. */
    static byte[] withRepeatedImport(int count, String name) {
        int nameOffset = (count + 1) * IMPORT_BYTES;
        int content = nameOffset + name.length() + 1;
        ByteBuffer b = ByteBuffer.allocate(CONTENT_OFFSET + content).order(ByteOrder.LITTLE_ENDIAN);
        b.put(of(PeImage.MACHINE_X64), 0, CONTENT_OFFSET);
        b.putInt(SECTION + 8, content).putInt(SECTION + 16, content);
        for (int i = 0; i < count; i++) {
            b.putInt(CONTENT_OFFSET + i * IMPORT_BYTES + 12, CONTENT_ADDRESS + nameOffset);
        }
        b.put(CONTENT_OFFSET + nameOffset, name.getBytes(StandardCharsets.US_ASCII));
        return b.array();
    }

    static byte[] of(int machine, String... imports) {
        ByteBuffer b = ByteBuffer.allocate(BYTES).order(ByteOrder.LITTLE_ENDIAN);
        boolean is32Bit = machine == PeImage.MACHINE_X86;
        b.putShort(0, (short) 0x5A4D).putInt(0x3C, PE).putInt(PE, 0x4550);
        b.putShort(PE + 4, (short) machine).putShort(PE + 6, (short) 1).putShort(PE + 20, (short) OPTIONAL_BYTES);
        b.putShort(PE + 24, (short) (is32Bit ? 0x10B : 0x20B));
        b.putInt(PE + 24 + (is32Bit ? 104 : 120), CONTENT_ADDRESS);
        b.putInt(SECTION + 8, CONTENT_BYTES).putInt(SECTION + 12, CONTENT_ADDRESS)
                .putInt(SECTION + 16, CONTENT_BYTES).putInt(SECTION + 20, CONTENT_OFFSET);
        for (int i = 0; i < imports.length; i++) {
            int name = NAMES + i * NAME_BYTES;
            b.putInt(CONTENT_OFFSET + i * IMPORT_BYTES + 12, CONTENT_ADDRESS + name);
            b.put(CONTENT_OFFSET + name, imports[i].getBytes(StandardCharsets.US_ASCII));
        }
        return b.array();
    }
}
