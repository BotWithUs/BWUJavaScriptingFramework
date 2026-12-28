package com.botwithus.bot.core.runtime;

import com.botwithus.bot.api.voice.VoiceInput;

/**
 * The voice input one script sees, which the runtime can release when the script stops.
 */
public interface ScriptVoice extends VoiceInput {

    /**
     * Opens the voice input for a new run of the script, with nothing left of an earlier one.
     * Called at the start of every run, before any of the script's code.
     */
    void openForRun();

    /**
     * Closes the session the script left open and withdraws any question it is waiting on.
     * Until the next {@link #openForRun} the script cannot open the microphone or ask to.
     * Called from the runner's cleanup; repeatable.
     */
    void closeAll();
}
