package com.botwithus.bot.core.util;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * What the headers of a Windows library say about it, read from the file's bytes without
 * loading it. Works on every operating system.
 *
 * @param machine      the processor it was built for, a {@code MACHINE_} constant or another value
 * @param minimumBytes how long the file must at least be for everything the headers name to be in it
 */
record PeImage(int machine, long minimumBytes) {

    static final int MACHINE_X86 = 0x014C;
    static final int MACHINE_X64 = 0x8664;
    static final int MACHINE_ARM64 = 0xAA64;

    private static final int DOS_SIGNATURE = 0x5A4D;
    private static final int PE_SIGNATURE = 0x0000_4550;
    private static final int PE_OFFSET_FIELD = 0x3C;

    /** Offsets from the PE signature. */
    private static final int MACHINE_FIELD = 4;
    private static final int SECTION_COUNT_FIELD = 6;
    private static final int OPTIONAL_SIZE_FIELD = 20;
    private static final int OPTIONAL_HEADER = 24;

    /** The optional header's own signature for a 64-bit image, and the import table's address in each kind. */
    private static final int MAGIC_64_BIT = 0x020B;
    private static final int IMPORTS_FIELD_64_BIT = 120;
    private static final int IMPORTS_FIELD_32_BIT = 104;

    private static final int SECTION_BYTES = 40;
    private static final int SECTION_VIRTUAL_SIZE = 8;
    private static final int SECTION_VIRTUAL_ADDRESS = 12;
    private static final int SECTION_RAW_SIZE = 16;
    private static final int SECTION_RAW_OFFSET = 20;

    private static final int IMPORT_BYTES = 20;
    private static final int IMPORT_NAME = 12;

    /** More than any real library has. A damaged table can name far more, and each name far longer. */
    static final int MAX_IMPORTS = 256;
    static final int MAX_NAME_BYTES = 260;

    private static final int U16 = 0xFFFF;

    /** Where a part of the image is in memory and in the file. */
    private record Section(long address, long size, long fileOffset, long fileBytes) {

        boolean contains(long wanted) {
            return wanted >= address && wanted < address + Math.max(size, fileBytes);
        }
    }

    /** The headers of {@code file}, or empty when it is no Windows library or stops inside its headers. */
    static Optional<PeImage> parse(byte[] file) {
        ByteBuffer bytes = ByteBuffer.wrap(file).order(ByteOrder.LITTLE_ENDIAN);
        try {
            if ((bytes.getShort(0) & U16) != DOS_SIGNATURE) {
                return Optional.empty();
            }
            int pe = bytes.getInt(PE_OFFSET_FIELD);
            if (bytes.getInt(pe) != PE_SIGNATURE) {
                return Optional.empty();
            }
            long end = sections(bytes, pe).stream().mapToLong(s -> s.fileOffset() + s.fileBytes()).max().orElse(0);
            return Optional.of(new PeImage(bytes.getShort(pe + MACHINE_FIELD) & U16, end));
        } catch (IndexOutOfBoundsException e) {
            return Optional.empty();
        }
    }

    private static List<Section> sections(ByteBuffer bytes, int pe) {
        int count = bytes.getShort(pe + SECTION_COUNT_FIELD) & U16;
        int first = pe + OPTIONAL_HEADER + (bytes.getShort(pe + OPTIONAL_SIZE_FIELD) & U16);
        List<Section> sections = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            int at = first + i * SECTION_BYTES;
            sections.add(new Section(
                    Integer.toUnsignedLong(bytes.getInt(at + SECTION_VIRTUAL_ADDRESS)),
                    Integer.toUnsignedLong(bytes.getInt(at + SECTION_VIRTUAL_SIZE)),
                    Integer.toUnsignedLong(bytes.getInt(at + SECTION_RAW_OFFSET)),
                    Integer.toUnsignedLong(bytes.getInt(at + SECTION_RAW_SIZE))));
        }
        return sections;
    }

    /**
     * The libraries {@code file} needs, as it names them, for a file {@link #parse} accepts.
     * None when the table leads outside the file or passes a limit above: the file is damaged.
     */
    static List<String> imports(byte[] file) {
        ByteBuffer bytes = ByteBuffer.wrap(file).order(ByteOrder.LITTLE_ENDIAN);
        try {
            int pe = bytes.getInt(PE_OFFSET_FIELD);
            return imports(bytes, pe + OPTIONAL_HEADER, sections(bytes, pe));
        } catch (IndexOutOfBoundsException e) {
            return List.of();
        }
    }

    private static List<String> imports(ByteBuffer bytes, int optionalHeader, List<Section> sections) {
        boolean is64Bit = (bytes.getShort(optionalHeader) & U16) == MAGIC_64_BIT;
        int table = bytes.getInt(optionalHeader + (is64Bit ? IMPORTS_FIELD_64_BIT : IMPORTS_FIELD_32_BIT));
        if (table == 0) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        int entry = fileOffset(table, sections);
        for (int name = bytes.getInt(entry + IMPORT_NAME); name != 0; name = bytes.getInt(entry + IMPORT_NAME)) {
            if (names.size() == MAX_IMPORTS) {
                throw new IndexOutOfBoundsException("more than " + MAX_IMPORTS + " imports");
            }
            names.add(text(bytes, fileOffset(name, sections)));
            entry += IMPORT_BYTES;
        }
        return List.copyOf(names);
    }

    private static int fileOffset(int address, List<Section> sections) {
        long wanted = Integer.toUnsignedLong(address);
        return sections.stream().filter(section -> section.contains(wanted)).findFirst()
                .map(section -> (int) (wanted - section.address() + section.fileOffset()))
                .orElseThrow(() -> new IndexOutOfBoundsException("no section holds address " + wanted));
    }

    private static String text(ByteBuffer bytes, int start) {
        int end = start;
        while (bytes.get(end) != 0) {
            end++;
            if (end - start > MAX_NAME_BYTES) {
                throw new IndexOutOfBoundsException("a name longer than " + MAX_NAME_BYTES + " bytes");
            }
        }
        return new String(bytes.array(), start, end - start, StandardCharsets.US_ASCII);
    }
}
