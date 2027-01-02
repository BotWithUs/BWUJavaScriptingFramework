package com.botwithus.bot.cli.gui.inspector;

import org.junit.jupiter.api.Test;

import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** What a script's own code can throw when it is asked for its settings or UI, and what the page then gets. */
class ScriptCodeTest {

    private static final String SCRIPT = "Woodcutting";
    private static final String NONE = "none";

    /** An exception that fails again when anything asks for its text. */
    private static final class Unprintable extends RuntimeException {
        private static final long serialVersionUID = 1L;

        @Override
        public String getMessage() {
            throw new IllegalStateException("no text");
        }

        @Override
        public String toString() {
            throw new IllegalStateException("no text");
        }
    }

    @Test
    void anExceptionWhoseOwnTextThrows_readsAsNone() {
        assertEquals(NONE, answerOf(() -> {
            throw new Unprintable();
        }));
    }

    @Test
    void endlessRecursion_readsAsNone() {
        assertEquals(NONE, answerOf(() -> endless("")));
    }

    @Test
    void anyOtherErrorOfTheJvm_isLetThrough() {
        assertThrows(InternalError.class, () -> answerOf(() -> {
            throw new InternalError("never");
        }));
    }

    private static String answerOf(Supplier<String> call) {
        return ScriptCode.answer(call, NONE, SCRIPT);
    }

    private static String endless(String text) {
        return endless(text).trim();
    }
}
