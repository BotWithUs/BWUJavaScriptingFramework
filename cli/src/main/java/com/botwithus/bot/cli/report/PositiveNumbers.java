package com.botwithus.bot.cli.report;

import java.util.OptionalLong;

/** Reads the website's numbers (script ids, build numbers), all of which are positive. */
final class PositiveNumbers {

    private PositiveNumbers() {
    }

    /** The number {@code text} is; empty when it is not one, or not positive. */
    static OptionalLong parse(String text) {
        try {
            long value = Long.parseLong(text.strip());
            return value > 0 ? OptionalLong.of(value) : OptionalLong.empty();
        } catch (NumberFormatException e) {
            return OptionalLong.empty();
        }
    }
}
