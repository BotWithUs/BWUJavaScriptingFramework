package com.botwithus.bot.core.runtime;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.GameAPI;
import com.botwithus.bot.api.ScriptContext;
import com.botwithus.bot.api.ScriptManifest;
import com.botwithus.bot.api.isc.MessageBus;
import com.botwithus.bot.api.runtime.Liveness;
import com.botwithus.bot.core.impl.EventBusImpl;
import com.botwithus.bot.core.impl.MessageBusImpl;
import com.botwithus.bot.core.impl.ScriptContextImpl;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/** The two ends of a stopped script: written off if it ignores the stop, heard once more if it does not. */
@Timeout(value = 5, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ScriptWriteOffTest {

    /** Written out rather than read from the watchdog, so that a changed value is noticed. */
    private static final long WRITE_OFF_MS = 15_000;
    private static final String CHANNEL = "goodbye";

    @ScriptManifest(name = "Leaver", version = "1.0", author = "test", description = "says goodbye")
    private static final class Leaver implements BotScript {
        private final CountDownLatch looping = new CountDownLatch(1);
        private final CountDownLatch letGo = new CountDownLatch(1);
        private volatile MessageBus messages;

        @Override public void onStart(ScriptContext context) {
            messages = context.getMessageBus();
        }

        @Override public int onLoop() {
            looping.countDown();
            while (letGo.getCount() > 0) {
                try {
                    letGo.await();
                } catch (InterruptedException e) {
                    // Ignores the stop until the test lets it go.
                }
            }
            return -1;
        }

        @Override public void onStop() {
            messages.publish(CHANNEL, "Leaver", "bye");
        }
    }

    private final Leaver script = new Leaver();

    private ScriptRunner started(ScriptRuntime runtime) throws InterruptedException {
        ScriptRunner runner = runtime.registerScript(script);
        // Swept by hand; the real watchdog could be first on a busy PC.
        runner.setWatchdogArmer(null);
        runner.start();
        assertTrue(script.looping.await(ScriptWaits.LIMIT_MS, TimeUnit.MILLISECONDS), "onLoop never ran");
        return runner;
    }

    @Test
    @DisplayName("a script that ignores Stop is written off 15 seconds after it, not sooner")
    void ignoredStop_isWrittenOffAfterFifteenSeconds() throws Exception {
        ScriptRuntime runtime = new ScriptRuntime(
                new ScriptContextImpl(mock(GameAPI.class), new EventBusImpl(), new MessageBusImpl()));
        ScriptRunner runner = started(runtime);
        try {
            long before = System.nanoTime();
            runner.stop();
            long stopped = System.nanoTime();

            runtime.sweep(before + TimeUnit.MILLISECONDS.toNanos(WRITE_OFF_MS - 1));
            assertEquals(Liveness.REVOKED, runner.liveness());
            runtime.sweep(stopped + TimeUnit.MILLISECONDS.toNanos(WRITE_OFF_MS));
            assertEquals(Liveness.ABANDONED, runner.liveness());
        } finally {
            script.letGo.countDown();
        }
    }

    @Test
    @DisplayName("a script can still send a message from onStop")
    void onStop_canStillSend() throws Exception {
        MessageBus shared = mock(MessageBus.class);
        ScriptRunner runner = started(new ScriptRuntime(
                new ScriptContextImpl(mock(GameAPI.class), new EventBusImpl(), shared)));

        runner.stop();
        script.letGo.countDown();

        assertTrue(runner.awaitStop(ScriptWaits.LIMIT_MS));
        verify(shared).publish(CHANNEL, "Leaver", "bye");
    }
}
