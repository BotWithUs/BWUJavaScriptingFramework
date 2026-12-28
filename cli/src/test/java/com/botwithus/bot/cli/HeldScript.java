package com.botwithus.bot.cli;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.ScriptContext;
import com.botwithus.bot.api.ScriptManifest;
import com.botwithus.bot.core.runtime.ScriptRunner;
import com.botwithus.bot.core.runtime.ScriptRuntime;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** A script whose loop lasts until the test lets it go, whatever interrupts it. */
@ScriptManifest(name = HeldScript.NAME, version = "1.0", author = "test")
public final class HeldScript implements BotScript {

    public static final String NAME = "Held";
    private static final long LIMIT_SECONDS = 60;
    private static final int LOOP_MS = 20;

    private final CountDownLatch looping = new CountDownLatch(1);
    private final CountDownLatch letGo = new CountDownLatch(1);

    /** Registers this script on {@code runtime}, runs it, and restarts it while it is still in its loop. */
    public ScriptRunner restartedOn(ScriptRuntime runtime) throws InterruptedException {
        ScriptRunner runner = runtime.registerScript(this);
        // The real watchdog could cut the held run off on a busy PC.
        runner.setWatchdogArmer(null);
        runner.start();
        assertTrue(looping.await(LIMIT_SECONDS, TimeUnit.SECONDS), "onLoop never ran");
        runner.stop();
        runner.start();
        assertTrue(runner.isStartWaiting());
        return runner;
    }

    public void letGo() {
        letGo.countDown();
    }

    @Override public void onStart(ScriptContext ctx) { }

    @Override public int onLoop() {
        looping.countDown();
        while (letGo.getCount() > 0) {
            try {
                letGo.await();
            } catch (InterruptedException e) {
                // A long call does not end over a stop either.
            }
        }
        return LOOP_MS;
    }

    @Override public void onStop() { }
}
