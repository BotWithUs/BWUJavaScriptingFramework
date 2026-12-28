package com.botwithus.bot.core.runtime;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.GameAPI;
import com.botwithus.bot.api.ScriptContext;
import com.botwithus.bot.api.ScriptManifest;
import com.botwithus.bot.api.voice.Heard;
import com.botwithus.bot.api.voice.VoiceInput;
import com.botwithus.bot.api.voice.VoiceSession;
import com.botwithus.bot.core.impl.EventBusImpl;
import com.botwithus.bot.core.impl.MessageBusImpl;
import com.botwithus.bot.core.impl.ScriptContextImpl;
import com.botwithus.bot.core.voice.ConsentAnswer;
import com.botwithus.bot.core.voice.ConsentRequest;
import com.botwithus.bot.core.voice.MicrophoneDecision;
import com.botwithus.bot.core.voice.StoredConsent;
import com.botwithus.bot.core.voice.VoiceConsent;
import com.botwithus.bot.core.voice.VoiceConsentStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * A script's voice input across a stop and a start without a reload, which reuse the runner
 * and the context it was registered with. Every test goes through a real runtime, runner,
 * context and consent; only the microphone and the store are stood in for.
 */
@Timeout(value = 5, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ScriptVoiceAfterRestartTest {

    private static final String NAME = "Listener";
    private static final int LOOP_MS = 10;

    /** The host's microphone: the sessions open on it, each hearing what a test says. */
    private static final class Mic implements VoiceInput {
        private final List<Consumer<Heard>> open = new CopyOnWriteArrayList<>();
        private int opened;

        @Override public boolean available() {
            return true;
        }

        @Override public VoiceSession listen(List<String> phrases, Consumer<Heard> onHeard) {
            opened++;
            Consumer<Heard> session = onHeard::accept;
            open.add(session);
            return () -> open.remove(session);
        }

        private void say(String phrase) {
            open.forEach(session -> session.accept(new Heard(phrase, 1f)));
        }
    }

    /** A store whose saves fail: nothing decided is ever found again. */
    private static final class UnsavingStore implements VoiceConsentStore {
        @Override public Optional<StoredConsent> find(String key) {
            return Optional.empty();
        }

        @Override public List<StoredConsent> all() {
            return List.of();
        }

        @Override public void save(StoredConsent consent) {}

        @Override public void forget(String key) {}

        @Override public void flush() {}
    }

    @ScriptManifest(name = NAME, version = "1.0", author = "test", description = "listens in every run")
    private static final class Listener implements BotScript {
        private final List<List<String>> heardByRun = new CopyOnWriteArrayList<>();
        private volatile VoiceInput voice;

        @Override public void onStart(ScriptContext context) {
            voice = context.getVoiceInput();
            List<String> heard = new CopyOnWriteArrayList<>();
            voice.listen(List.of("chop"), phrase -> heard.add(phrase.phrase()));
            heardByRun.add(heard);
        }

        @Override public int onLoop() {
            return LOOP_MS;
        }

        @Override public void onStop() {}
    }

    private final Mic mic = new Mic();
    private final VoiceConsentStore store = VoiceConsentStore.inMemory();
    private final Listener script = new Listener();
    private VoiceConsent consent;
    private ScriptRunner runner;

    @BeforeAll
    static void loadRunnerClasses() {
        ScriptWaits.loadScriptRunner();
    }

    private void register(VoiceConsentStore decisions) {
        consent = new VoiceConsent(decisions);
        consent.attachPrompt();
        ScriptRuntime runtime = new ScriptRuntime(new ScriptContextImpl(
                mock(GameAPI.class), new EventBusImpl(), new MessageBusImpl()).withVoiceInput(mic));
        runtime.setVoiceGate(consent);
        runner = runtime.registerScript(script);
    }

    @AfterEach
    void stopScript() {
        runner.stop();
    }

    private void remember(MicrophoneDecision decision) {
        store.save(new StoredConsent(ScriptIdentity.of(Listener.class, NAME).key(), NAME, decision));
    }

    /** Starts the script and waits until this run has called {@code listen}. */
    private List<String> startRun() throws InterruptedException {
        int run = script.heardByRun.size();
        assertTrue(runner.tryStart());
        ScriptWaits.until(() -> script.heardByRun.size() > run, "onStart never ran");
        return script.heardByRun.get(run);
    }

    private void stopRun() {
        runner.stop();
        assertTrue(runner.awaitStop(ScriptWaits.LIMIT_MS), "the run did not end");
    }

    private ConsentRequest showing() {
        return consent.current().orElseThrow(() -> new AssertionError("no question is on screen"));
    }

    @Test
    @DisplayName("an allowed script hears again after stop and start, and only in its new run")
    void allowedScript_hearsAgain() throws Exception {
        remember(MicrophoneDecision.ALLOWED);
        register(store);
        List<String> first = startRun();
        mic.say("one");
        stopRun();
        mic.say("two");
        List<String> second = startRun();
        mic.say("three");

        assertEquals(List.of("one"), first);
        assertEquals(List.of("three"), second);
    }

    @Test
    @DisplayName("a stopped script that is not restarted gets a dead session and raises no question")
    void stoppedScript_staysClosed() throws Exception {
        register(store);
        startRun();
        stopRun();

        script.voice.listen(List.of("chop"), phrase -> { });
        remember(MicrophoneDecision.ALLOWED);
        script.voice.listen(List.of("chop"), phrase -> { });

        assertTrue(consent.current().isEmpty());
        assertEquals(0, mic.opened);
    }

    @Test
    @DisplayName("a question dismissed in one run is asked again in the next")
    void dismissedQuestion_isAskedAgain() throws Exception {
        register(store);
        startRun();
        ConsentRequest first = showing();
        assertTrue(consent.answer(first, ConsentAnswer.DISMISS));
        stopRun();
        List<String> second = startRun();

        ConsentRequest again = showing();
        assertNotSame(first, again);
        assertTrue(consent.answer(again, ConsentAnswer.ALLOW));
        mic.say("chop");
        assertEquals(List.of("chop"), second);
    }

    @Test
    @DisplayName("an Allow that could not be saved holds for its own run only")
    void unsavedAllow_isAskedAgain() throws Exception {
        register(new UnsavingStore());
        startRun();
        assertTrue(consent.answer(showing(), ConsentAnswer.ALLOW));
        assertEquals(1, mic.opened);
        stopRun();
        startRun();

        assertEquals(1, mic.opened);
        assertEquals(NAME, showing().scriptName());
    }

    @Test
    @DisplayName("a stored Deny still holds after a restart")
    void storedDeny_holds() throws Exception {
        register(store);
        startRun();
        assertTrue(consent.answer(showing(), ConsentAnswer.DENY));
        stopRun();
        startRun();

        assertTrue(consent.current().isEmpty());
        assertEquals(0, mic.opened);
    }
}
