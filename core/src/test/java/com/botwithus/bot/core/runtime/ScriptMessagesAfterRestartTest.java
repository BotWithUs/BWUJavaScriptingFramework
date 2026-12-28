package com.botwithus.bot.core.runtime;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.GameAPI;
import com.botwithus.bot.api.ScriptContext;
import com.botwithus.bot.api.ScriptManifest;
import com.botwithus.bot.api.isc.MessageBus;
import com.botwithus.bot.api.isc.ScriptMessage;
import com.botwithus.bot.core.impl.EventBusImpl;
import com.botwithus.bot.core.impl.ScriptContextImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * A script's messages across a stop and a start without a reload, which reuse the runner
 * and the context it was registered with. Every test goes through a real runtime, runner
 * and context: with a mocked context the script never gets a scoped bus.
 */
@Timeout(value = 5, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ScriptMessagesAfterRestartTest {

    private static final String NAME = "Talker";
    private static final String CHANNEL = "restart.in";
    private static final String OUT = "restart.out";
    private static final long REQUEST_TIMEOUT_MS = 1_000;

    /** Calls nobody by itself, so a test decides when a message it was given reaches a handler. */
    private static final class ManualBus implements MessageBus {
        private final List<Consumer<ScriptMessage>> handlers = new CopyOnWriteArrayList<>();
        private final List<Object> sent = new CopyOnWriteArrayList<>();

        @Override public void subscribe(String channel, Consumer<ScriptMessage> handler) {
            handlers.add(handler);
        }

        @Override public void unsubscribe(String channel, Consumer<ScriptMessage> handler) {
            handlers.remove(handler);
        }

        @Override public void publish(String channel, String sender, Object payload) {
            sent.add(payload);
        }

        @Override public CompletableFuture<ScriptMessage> request(String channel, String sender, Object payload,
                                                                  long timeoutMs) {
            sent.add(payload);
            return new CompletableFuture<>();
        }

        @Override public void respond(String requestId, String channel, String sender, Object payload) {
            sent.add(payload);
        }
    }

    /** One run of the script: its thread, what its handler heard, and the loop it stays in until let go. */
    private static final class Run {
        private final Thread thread = Thread.currentThread();
        private final List<Object> heard = new CopyOnWriteArrayList<>();
        private final CountDownLatch looping = new CountDownLatch(1);
        private final CountDownLatch letGo = new CountDownLatch(1);

        /** Like a full-length key press: an interrupt does not end it, and is still set afterwards. */
        private void stayInLoop() {
            looping.countDown();
            boolean isInterrupted = false;
            while (letGo.getCount() > 0) {
                try {
                    letGo.await();
                } catch (InterruptedException e) {
                    isInterrupted = true;
                }
            }
            if (isInterrupted) {
                Thread.currentThread().interrupt();
            }
        }

        private void end() throws InterruptedException {
            letGo.countDown();
            thread.join(ScriptWaits.LIMIT_MS);
            assertFalse(thread.isAlive(), "the run did not end");
        }
    }

    @ScriptManifest(name = NAME, version = "1.0", author = "test", description = "listens in every run")
    private static final class Talker implements BotScript {
        private final List<Run> runs = new CopyOnWriteArrayList<>();
        private final ThreadLocal<Run> current = new ThreadLocal<>();
        private volatile MessageBus bus;

        @Override public void onStart(ScriptContext context) {
            bus = context.getMessageBus();
            Run run = new Run();
            current.set(run);
            bus.subscribe(CHANNEL, message -> run.heard.add(message.payload()));
            runs.add(run);
        }

        @Override public int onLoop() {
            current.get().stayInLoop();
            return 1;
        }

        @Override public void onStop() {}
    }

    private final ManualBus shared = new ManualBus();
    private final Talker script = new Talker();
    private final ScriptRunner runner = new ScriptRuntime(
            new ScriptContextImpl(mock(GameAPI.class), new EventBusImpl(), shared)).registerScript(script);

    @BeforeAll
    static void loadRunnerClasses() {
        ScriptWaits.loadScriptRunner();
    }

    @AfterEach
    void endEveryRun() {
        runner.stop();
        script.runs.forEach(run -> run.letGo.countDown());
    }

    @Test
    @DisplayName("after stop and start the script hears, publishes, requests and responds again")
    void restartedScript_hasItsMessagesBack() throws Exception {
        Run first = startRun();
        stop(first);
        Run second = startRun();

        deliver("hello");
        script.bus.publish(OUT, NAME, "published");
        CompletableFuture<ScriptMessage> reply = script.bus.request(OUT, NAME, "asked", REQUEST_TIMEOUT_MS);
        script.bus.respond("id", OUT, NAME, "answered");

        assertAll(
                () -> assertEquals(List.of("hello"), second.heard),
                () -> assertEquals(List.of(), first.heard),
                () -> assertEquals(List.of("published", "asked", "answered"), shared.sent),
                () -> assertFalse(reply.isDone(), "the request waits for its answer"));
    }

    @Test
    @DisplayName("a message picked up in the first run does not reach its handler after the restart")
    void messageInFlightAcrossARestart_isDropped() throws Exception {
        Run first = startRun();
        List<Consumer<ScriptMessage>> pickedUp = new ArrayList<>(shared.handlers);
        assertEquals(1, pickedUp.size());
        stop(first);
        Run second = startRun();

        pickedUp.forEach(handler -> handler.accept(message("late")));

        assertAll(
                () -> assertEquals(List.of(), first.heard),
                () -> assertEquals(List.of(), second.heard));
    }

    @Test
    @DisplayName("a stopped script that is not restarted neither hears nor sends")
    void stoppedScript_staysClosed() throws Exception {
        Run first = startRun();
        List<Consumer<ScriptMessage>> pickedUp = new ArrayList<>(shared.handlers);
        stop(first);

        pickedUp.forEach(handler -> handler.accept(message("late")));
        script.bus.subscribe(CHANNEL, message -> first.heard.add(message.payload()));
        script.bus.publish(OUT, NAME, "published");
        script.bus.respond("id", OUT, NAME, "answered");
        CompletableFuture<ScriptMessage> refused = script.bus.request(OUT, NAME, "asked", REQUEST_TIMEOUT_MS);

        assertAll(
                () -> assertEquals(List.of(), first.heard),
                () -> assertEquals(List.of(), shared.handlers),
                () -> assertEquals(List.of(), shared.sent),
                () -> assertTrue(refused.isCompletedExceptionally()));
    }

    @Test
    @DisplayName("a run started while the first is finishing has its messages, and the first none of them")
    void runStartedWhileTheFirstFinishes_hasItsMessages() throws Exception {
        Run first = startRun();
        runner.stop();
        assertFalse(runner.tryStart(), "it waits for the first run to end");

        first.end();
        Run second = awaitRun(1);
        deliver("hello");
        script.bus.publish(OUT, NAME, "published");

        assertAll(
                () -> assertEquals(List.of(), first.heard),
                () -> assertEquals(List.of("hello"), second.heard),
                () -> assertEquals(List.of("published"), shared.sent));

        runner.stop();
        second.end();
        assertEquals(List.of(), shared.handlers, "the second run's own end takes its handler off");
    }

    /** Starts the script and waits until this run is inside its loop. */
    private Run startRun() throws InterruptedException {
        int before = script.runs.size();
        assertTrue(runner.tryStart());
        return awaitRun(before);
    }

    private Run awaitRun(int index) throws InterruptedException {
        ScriptWaits.until(() -> script.runs.size() > index, "onStart never ran");
        Run run = script.runs.get(index);
        assertTrue(run.looping.await(ScriptWaits.LIMIT_MS, TimeUnit.MILLISECONDS), "onLoop never ran");
        return run;
    }

    private void stop(Run run) throws InterruptedException {
        runner.stop();
        run.end();
    }

    private void deliver(Object payload) {
        shared.handlers.forEach(handler -> handler.accept(message(payload)));
    }

    private static ScriptMessage message(Object payload) {
        return new ScriptMessage(CHANNEL, "someone-else", payload, 0L);
    }
}
