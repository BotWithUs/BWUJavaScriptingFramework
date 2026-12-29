package com.botwithus.bot.core.runtime;

import com.botwithus.bot.api.voice.Heard;
import com.botwithus.bot.api.voice.VoiceInput;
import com.botwithus.bot.api.voice.VoiceSession;

import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * A script's voice input whose callbacks run as the script. They arrive on the host's one
 * voice-callback thread, which every script shares.
 */
record CallerVoiceInput(VoiceInput delegate, ScriptCaller caller) implements VoiceInput {

    @Override
    public boolean available() {
        return delegate.available();
    }

    @Override
    public VoiceSession listen(List<String> phrases, Consumer<Heard> onHeard) {
        Objects.requireNonNull(onHeard, "onHeard");
        return delegate.listen(phrases, heard -> {
            if (!caller.isRevoked()) {
                caller.runShared(() -> onHeard.accept(heard));
            }
        });
    }
}
