package com.botwithus.bot.core.runtime;

import com.botwithus.bot.api.runtime.Liveness;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What {@link RunTurns} decides at the edges of a run, without a script around it. */
@Timeout(value = 5, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class RunTurnsTest {

    /** Too short only makes a test miss its fault; it cannot fail a correct build. */
    private static final long SETTLE_MS = 300;

    private final RunnerLiveness liveness = new RunnerLiveness();
    private final AtomicBoolean running = new AtomicBoolean();
    private final List<Thread> made = new CopyOnWriteArrayList<>();
    private final AtomicInteger armed = new AtomicInteger();
    /** Ends every run's body. */
    private final CountDownLatch end = new CountDownLatch(1);
    private final CountDownLatch bodyOver = new CountDownLatch(1);
    /** Lets the threads die; open unless a test needs one to outlive its body. */
    private volatile CountDownLatch mayDie = new CountDownLatch(0);
    private volatile Runnable beforeStart = () -> { };
    /** Runs as a stop interrupts a run's thread, on the thread that stops it. */
    private volatile Runnable onInterrupt = () -> { };
    private final RunTurns turns = new RunTurns(() -> "Turns", this::untilEnd, running, liveness,
            new RunTurns.Starter(this::make, () -> beforeStart.run(), armed::incrementAndGet));

    private Thread make(Runnable body) {
        Thread thread = new Thread(() -> {
            body.run();
            bodyOver.countDown();
            awaitThroughInterrupts(mayDie);
        }) {
            @Override public void interrupt() {
                onInterrupt.run();
                super.interrupt();
            }
        };
        thread.setDaemon(true);
        made.add(thread);
        return thread;
    }

    private static boolean isStarted(StartOutcome outcome) {
        return outcome.equals(new StartOutcome.Started());
    }

    private void untilEnd() {
        awaitThroughInterrupts(end);
        running.set(false);
    }

    private static void awaitThroughInterrupts(CountDownLatch latch) {
        while (latch.getCount() > 0) {
            try {
                latch.await();
            } catch (InterruptedException e) {
                // Stays, as a script that swallows its interrupt does.
            }
        }
    }

    @AfterEach
    void endAll() {
        turns.cancelWaiting();
        end.countDown();
        mayDie.countDown();
    }

    // ── The lock ──────────────────────────────────────────────────────────────
    // RunnerLiveness.resetForRestart takes the liveness object's monitor, so holding that
    // stops a start between its checks and its writes.

    private static void untilBlockedOrDone(Thread thread) throws InterruptedException {
        ScriptWaits.until(() -> thread.getState() == Thread.State.BLOCKED
                || thread.getState() == Thread.State.TERMINATED, "neither blocked nor done");
    }

    @Test
    @DisplayName("two starts at the same moment make one run")
    void twoStartsAtOnce_makeOneRun() throws Exception {
        Thread first;
        Thread second;
        synchronized (liveness) {
            first = Thread.ofPlatform().daemon().start(turns::start);
            second = Thread.ofPlatform().daemon().start(turns::start);
            untilBlockedOrDone(first);
            untilBlockedOrDone(second);
        }
        first.join();
        second.join();

        assertEquals(1, made.size());
    }

    @Test
    @DisplayName("a stop that comes while a waiting start takes its turn is not lost")
    void stopWhileAWaitingStartTakesItsTurn_isNotLost() throws Exception {
        turns.start();
        turns.stopRun();
        turns.start();
        Thread stopper;
        synchronized (liveness) {
            end.countDown();
            made.getFirst().join();
            // The waiting thread is out of reach, so this gives it time to get to the monitor.
            Thread.sleep(SETTLE_MS);
            stopper = Thread.ofPlatform().daemon().start(() -> {
                turns.cancelWaiting();
                turns.stopRun();
            });
            untilBlockedOrDone(stopper);
        }
        stopper.join();
        Thread.sleep(SETTLE_MS);

        assertFalse(turns.isWaiting());
        assertFalse(running.get(), "a run began after the stop that should have taken it back");
    }

    // ── What counts as over, and what never starts again ──────────────────────

    @ParameterizedTest
    @EnumSource(value = Liveness.class, names = {"REVOKED", "ABANDONED"})
    @DisplayName("a start on a cut-off run whose thread still lives is refused, not kept for later")
    void startOnACutOffLivingRun_isRefused(Liveness cutOff) throws Exception {
        assertTrue(isStarted(turns.start()));
        turns.stopRun();
        if (cutOff == Liveness.REVOKED) {
            liveness.markRevoked();
        } else {
            liveness.markAbandoned();
        }

        assertFalse(isStarted(turns.start()));

        assertFalse(turns.isWaiting(), "it must not begin once the thread has died");
        end.countDown();
        made.getFirst().join();
        assertFalse(isStarted(turns.start()), "nor may a later one");
        assertEquals(1, made.size());
        assertFalse(running.get());
    }

    @Test
    @DisplayName("a run is over once its thread has died, not when its code has ended")
    void runIsOver_onlyOnceItsThreadHasDied() throws Exception {
        mayDie = new CountDownLatch(1);
        assertTrue(isStarted(turns.start()));
        end.countDown();
        assertTrue(bodyOver.await(ScriptWaits.LIMIT_MS, TimeUnit.MILLISECONDS));

        assertFalse(turns.awaitEnd(1));
        assertFalse(isStarted(turns.start()));
        assertTrue(turns.isWaiting());
        assertEquals(1, made.size());

        mayDie.countDown();
        ScriptWaits.until(() -> made.size() == 2, "the waiting start was never made");
    }

    @Test
    @DisplayName("a start that fails leaves nothing running and lets the next one through")
    void failedStart_letsTheNextOneThrough() {
        beforeStart = () -> {
            throw new IllegalStateException("the host failed");
        };
        assertThrows(IllegalStateException.class, turns::start);
        assertFalse(running.get());

        beforeStart = () -> { };

        assertTrue(isStarted(turns.start()), "the failed run counts as over");
        assertTrue(running.get());
    }

    @Test
    @DisplayName("a start that waited arms the watchdog like any other")
    void waitedStart_armsTheWatchdog() throws Exception {
        turns.start();
        turns.stopRun();
        turns.start();
        assertEquals(1, armed.get());

        end.countDown();

        ScriptWaits.until(() -> armed.get() == 2, "the watchdog was not armed for the second run");
    }

    // ── Disposed ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("a disposed runner refuses a start while its old thread lives, and after")
    void startOnceDisposed_isRefused_whetherTheOldThreadLivesOrNot() throws Exception {
        turns.start();
        turns.dispose();

        StartOutcome whileAlive = turns.start();
        boolean isKeptForLater = turns.isWaiting();
        end.countDown();
        made.getFirst().join();

        assertAll(
                () -> assertEquals(new StartOutcome.Removed(true), whileAlive),
                () -> assertFalse(isKeptForLater),
                () -> assertEquals(new StartOutcome.Removed(false), turns.start()),
                () -> assertEquals(1, made.size()),
                () -> assertFalse(running.get()));
    }

    @Test
    @DisplayName("a runner disposed before its first run refuses that one too")
    void firstStartOnceDisposed_isRefused() {
        turns.dispose();

        assertEquals(new StartOutcome.Removed(false), turns.start());
        assertEquals(0, made.size());
    }

    @Test
    @DisplayName("a start that waits when the runner is disposed is never made")
    void disposeWhileAStartWaits_dropsIt() throws Exception {
        turns.start();
        turns.stopRun();
        assertEquals(new StartOutcome.Waiting(), turns.start());

        turns.dispose();

        assertFalse(turns.isWaiting(), "the start was not taken back");
        end.countDown();
        made.getFirst().join();
        assertEquals(new StartOutcome.Removed(false), turns.start());
        assertEquals(1, made.size());
    }

    @Test
    @DisplayName("a disposed runner that was cut off is still said to have been cut off")
    void startOnceDisposedAndCutOff_saysCutOff() {
        turns.start();
        turns.dispose();
        liveness.markRevoked();

        assertEquals(new StartOutcome.CutOff(), turns.start());
    }

    @Test
    @DisplayName("a dispose that comes while a start takes its turn stops that run")
    void disposeWhileAStartTakesItsTurn_stopsTheRun() throws Exception {
        Thread starter;
        Thread disposer;
        synchronized (liveness) {
            starter = Thread.ofPlatform().daemon().start(turns::start);
            untilBlockedOrDone(starter);
            disposer = Thread.ofPlatform().daemon().start(turns::dispose);
            untilBlockedOrDone(disposer);
        }
        starter.join();
        disposer.join();

        assertAll(
                () -> assertEquals(1, made.size(), "the start came first"),
                () -> assertFalse(running.get(), "the run outlived the dispose"),
                () -> assertTrue(liveness.isStopRequested()));
    }

    @Test
    @DisplayName("no start gets in between the end of the last run and the dispose that ends it")
    void dispose_refusesStartsBeforeItStopsTheRun() {
        List<StartOutcome> meanwhile = new CopyOnWriteArrayList<>();
        turns.start();
        onInterrupt = () -> meanwhile.add(turns.start());

        turns.dispose();

        assertEquals(List.of(new StartOutcome.Removed(true)), meanwhile);
    }

    @RepeatedTest(200)
    @DisplayName("a start and a dispose at the same moment end refused, or started and then stopped")
    void startAndDisposeAtOnce_leaveNothingRunning() throws Exception {
        CyclicBarrier together = new CyclicBarrier(2);
        AtomicReference<StartOutcome> outcome = new AtomicReference<>();
        Thread starter = Thread.ofPlatform().daemon().start(() -> {
            awaitAll(together);
            outcome.set(turns.start());
        });
        awaitAll(together);
        turns.dispose();
        starter.join();

        boolean isMade = !made.isEmpty();
        assertAll(
                () -> assertFalse(running.get(), "a run outlived the dispose"),
                () -> assertFalse(turns.isWaiting()),
                () -> assertEquals(isMade ? new StartOutcome.Started() : new StartOutcome.Removed(false),
                        outcome.get()),
                () -> assertEquals(isMade, liveness.isStopRequested() && turns.thread() != null));
    }

    private static void awaitAll(CyclicBarrier barrier) {
        try {
            barrier.await();
        } catch (InterruptedException | BrokenBarrierException e) {
            throw new IllegalStateException(e);
        }
    }
}
