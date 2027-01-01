package com.botwithus.bot.core.runtime;

/**
 * A script that could not be created, or whose name could not be read. The message names
 * the script's class and says why in one line, which is what the host's pages show of it;
 * the cause has the rest.
 */
final class ScriptLoadException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** @param script the script's class */
    ScriptLoadException(String script, ScriptErrorCopy cause) {
        super(script + " could not be loaded: " + cause.reason(), cause);
    }
}
