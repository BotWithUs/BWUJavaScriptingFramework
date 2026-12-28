package com.botwithus.bot.core.runtime;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The runs of a test script whose every loop lasts until the test lets that run go. */
final class HeldRuns {

    /** One run: its thread, and the loop it stays in. */
    static final class Run {
        private final Thread thread = Thread.currentThread();
        private final CountDownLatch looping = new CountDownLatch(1);
        private final CountDownLatch letGo = new CountDownLatch(1);

        Thread thread() {
            return thread;
        }

        void letGo() {
            letGo.countDown();
        }

        /** Lets the run go and waits until its thread has died. */
        void end() throws InterruptedException {
            letGo();
            thread.join(ScriptWaits.LIMIT_MS);
            assertFalse(thread.isAlive(), "the run did not end");
        }
    }

    private final List<Run> runs = new CopyOnWriteArrayList<>();
    private final ThreadLocal<Run> current = new ThreadLocal<>();
    private final boolean keepsInterrupt;
    private volatile boolean hasOverlapped;

    /** @param keepsInterrupt whether a loop that was interrupted leaves its thread interrupted */
    HeldRuns(boolean keepsInterrupt) {
        this.keepsInterrupt = keepsInterrupt;
    }

    /** The script's {@code onStart}. */
    void begin() {
        hasOverlapped |= runs.stream().anyMatch(earlier -> earlier.thread.isAlive());
        Run run = new Run();
        current.set(run);
        runs.add(run);
    }

    /** The script's {@code onLoop}: an interrupt does not end it. */
    int loop() {
        Run run = current.get();
        run.looping.countDown();
        boolean isInterrupted = false;
        while (run.letGo.getCount() > 0) {
            try {
                run.letGo.await();
            } catch (InterruptedException e) {
                isInterrupted = true;
            }
        }
        if (isInterrupted && keepsInterrupt) {
            Thread.currentThread().interrupt();
        }
        return 1;
    }

    /** Waits until run number {@code index}, from 0, is inside its loop. */
    Run awaitLooping(int index) throws InterruptedException {
        ScriptWaits.until(() -> runs.size() > index, "run " + index + " never began");
        Run run = runs.get(index);
        assertTrue(run.looping.await(ScriptWaits.LIMIT_MS, TimeUnit.MILLISECONDS), "onLoop never ran");
        return run;
    }

    int count() {
        return runs.size();
    }

    /** Whether a run ever began while the thread of an earlier one was alive. */
    boolean hasOverlapped() {
        return hasOverlapped;
    }

    void letAllGo() {
        runs.forEach(Run::letGo);
    }
}
