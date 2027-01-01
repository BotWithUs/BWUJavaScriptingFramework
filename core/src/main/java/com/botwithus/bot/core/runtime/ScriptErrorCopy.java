package com.botwithus.bot.core.runtime;

/**
 * The type, message, stack and causes of something a script threw, without the thing itself.
 * Suppressed exceptions are left out.
 *
 * <p>An exception keeps the classes on its stack reachable, and the host keeps load
 * failures to show them. Holding the script's own exception would keep the script's
 * classes, and the staged JARs they load from, for as long. It can also be of a class of
 * the script's, whose methods would then run whenever a page is drawn.</p>
 *
 * <p>Otherwise it prints as the original does.</p>
 */
final class ScriptErrorCopy extends Exception {

    private static final long serialVersionUID = 1L;
    /** Causes can form a ring. */
    private static final int MAX_CAUSES = 20;
    private static final String UNREADABLE = "(reading this error failed too)";

    private final String type;
    private final String reason;

    private ScriptErrorCopy(String type, String message, ScriptErrorCopy cause, StackTraceElement... stack) {
        super(message, cause);
        this.type = type;
        boolean hasMessage = message != null && !message.isBlank();
        this.reason = hasMessage || cause == null ? firstLine(toString()) : cause.reason();
        setStackTrace(stack);
    }

    static ScriptErrorCopy of(Throwable error) {
        return of(error, MAX_CAUSES);
    }

    private static ScriptErrorCopy of(Throwable error, int causesLeft) {
        String type = error.getClass().getName();
        try {
            Throwable cause = error.getCause();
            return new ScriptErrorCopy(type, error.getMessage(),
                    cause == null || causesLeft == 0 ? null : of(cause, causesLeft - 1), error.getStackTrace());
        } catch (RuntimeException | Error e) {
            // These methods can be the script's own.
            return new ScriptErrorCopy(type, UNREADABLE, null);
        }
    }

    /** What went wrong, in one line: this error, or its cause when this one has no message. */
    String reason() {
        return reason;
    }

    @Override
    public String toString() {
        return getMessage() == null ? type : type + ": " + getMessage();
    }

    private static String firstLine(String text) {
        return text.lines().findFirst().orElse("").strip();
    }
}
