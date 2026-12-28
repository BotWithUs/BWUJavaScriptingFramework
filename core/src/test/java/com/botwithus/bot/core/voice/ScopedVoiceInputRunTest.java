package com.botwithus.bot.core.voice;

import com.botwithus.bot.api.voice.Heard;
import com.botwithus.bot.api.voice.VoiceInput;
import com.botwithus.bot.api.voice.VoiceSession;
import com.botwithus.bot.core.runtime.ScriptIdentity;
import com.botwithus.bot.core.runtime.ScriptVoice;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An answer that is already under way when the script is restarted. The answer is taken off
 * the queue first and handed to the script's gate last, with the save in between, so a save
 * that restarts the script puts the restart exactly there.
 */
class ScopedVoiceInputRunTest {

    private static final ScriptIdentity SCRIPT = new ScriptIdentity("wc/com.example.Woodcutter", "Woodcutter");

    private final List<List<String>> opened = new ArrayList<>();
    private final VoiceInput mic = new VoiceInput() {
        @Override public boolean available() {
            return true;
        }

        @Override public VoiceSession listen(List<String> phrases, Consumer<Heard> onHeard) {
            opened.add(phrases);
            return () -> { };
        }
    };
    private Runnable duringSave = () -> { };
    /** Never finds what was saved, so only the answer itself could open the microphone. */
    private final VoiceConsent consent = new VoiceConsent(new VoiceConsentStore() {
        @Override public Optional<StoredConsent> find(String key) {
            return Optional.empty();
        }

        @Override public List<StoredConsent> all() {
            return List.of();
        }

        @Override public void save(StoredConsent decision) {
            duringSave.run();
        }

        @Override public void forget(String key) {}

        @Override public void flush() {}
    });
    private final ScriptVoice gate = consent.forScript(mic, SCRIPT);

    private ConsentRequest showing() {
        return consent.current().orElseThrow(() -> new AssertionError("no question is on screen"));
    }

    @ParameterizedTest
    @EnumSource(value = ConsentAnswer.class, names = {"ALLOW", "DENY"})
    @DisplayName("an answer to the first run's question neither opens nor refuses the second run")
    void lateAnswer_doesNotReachTheNextRun(ConsentAnswer answer) {
        consent.attachPrompt();
        gate.openForRun();
        gate.listen(List.of("first"), heard -> { });
        duringSave = () -> {
            gate.closeAll();
            gate.openForRun();
            gate.listen(List.of("second"), heard -> { });
        };

        assertTrue(consent.answer(showing(), answer));

        assertEquals(List.of(), opened, "the second run was never allowed");
        assertEquals(List.of("second"), showing().phrases(), "the second run has its own question");

        duringSave = () -> { };
        consent.answer(showing(), ConsentAnswer.ALLOW);
        assertEquals(List.of(List.of("second")), opened);
    }

    @Test
    @DisplayName("opening a run closes what an earlier one left open")
    void openForRun_withdrawsAnEarlierQuestion() {
        consent.attachPrompt();
        gate.listen(List.of("first"), heard -> { });

        gate.openForRun();

        assertTrue(consent.current().isEmpty());
    }
}
