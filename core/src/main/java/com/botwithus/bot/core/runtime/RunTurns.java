package com.botwithus.bot.core.runtime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Gives a runner's runs their turns, so that two never overlap: a start that comes while the
 * thread of the previous run is still alive waits, and the new run begins once that thread
 * has died. Shared by {@link ScriptRunner} and {@link ManagementScriptRunner}.
 *
 * <p>Until then the previous run stays the runner's run in every respect: the watchdog looks
 * at its thread and its stop clock, and the runner does not count as running. If it is cut
 * off, the waiting start is dropped, since such a runner never starts again.</p>
 *
 * <p>Every decision is made under one lock, so a start is neither lost nor made twice. The
 * host's callbacks run outside it.</p>
 */
final class RunTurns {

    private static final Logger log = LoggerFactory.getLogger(RunTurns.class);

    /**
     * What a runner does at the start of a run.
     *
     * @param prepare     resets the runner's own state and makes the run's thread, not
     *                    started, around the given body. Under the lock: quick, no host code
     * @param beforeStart tells the host, just before the thread is started
     * @param afterStart  called once the thread was started
     */
    record Starter(Function<Runnable, Thread> prepare, Runnable beforeStart, Runnable afterStart) {}

    /** One run. {@code ended} opens as the last thing its thread does, or if that could not be started. */
    private record Turn(Thread thread, CountDownLatch ended) {

        boolean isOver() {
            return ended.getCount() == 0 && !thread.isAlive();
        }

        /** Waits for the thread too: it lives a moment longer, and the watchdog spares only a dead one. */
        boolean awaitOver(long timeoutMs) {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            try {
                if (!ended.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                    return false;
                }
                // join(0) waits forever, so never let the remaining budget reach zero.
                thread.join(Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())));
                return !thread.isAlive();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    /** Longer than any host runs, and still far from overflowing a nanosecond deadline. */
    private static final long NO_LIMIT_MS = TimeUnit.DAYS.toMillis(36_500);

    private final Supplier<String> name;
    private final Runnable body;
    private final AtomicBoolean running;
    private final RunnerLiveness liveness;
    private final Starter starter;
    private final Object lock = new Object();
    /** The current or last run; null before the first. Written under {@link #lock}. */
    private volatile Turn turn;
    /** The start that waits, told from later ones by identity; null when none does. Written under {@link #lock}. */
    private volatile Object waiting;

    /**
     * @param body    one run of the script
     * @param running the runner's flag, set here as a run takes its turn and cleared by a stop
     *                or by the run as it ends
     */
    RunTurns(Supplier<String> name, Runnable body, AtomicBoolean running, RunnerLiveness liveness,
             Starter starter) {
        this.name = name;
        this.body = body;
        this.running = running;
        this.liveness = liveness;
        this.starter = starter;
    }

    /** @return whether this call started a run; {@code false} also when the start now waits */
    boolean start() {
        Turn next;
        synchronized (lock) {
            if (running.get()) {
                return false;
            }
            if (turn != null && !turn.isOver() && !liveness.get().isTerminal()) {
                waitFor(turn);
                return false;
            }
            next = take();
        }
        return launch(next);
    }

    /** Caller holds {@link #lock}. */
    private void waitFor(Turn previous) {
        if (waiting != null) {
            return;
        }
        Object request = new Object();
        waiting = request;
        log.info("{} starts again once its previous run has ended", name.get());
        // Inherits nothing, and so passes nothing on to the script thread it makes: the
        // caller can be the previous run itself, whose tags are inheritable.
        Thread waiter = Thread.ofVirtual().name("start-wait-" + name.get())
                .inheritInheritableThreadLocals(false).unstarted(() -> startAfter(previous, request));
        waiter.setContextClassLoader(Thread.currentThread().getContextClassLoader());
        waiter.start();
    }

    private void startAfter(Turn previous, Object request) {
        previous.awaitOver(NO_LIMIT_MS);
        Turn next;
        synchronized (lock) {
            if (waiting != request) {
                return;
            }
            next = take();
        }
        if (launch(next)) {
            log.info("Started {}: its previous run has ended", name.get());
        }
    }

    /**
     * Takes the next turn, or null after a run that was cut off. Caller holds {@link #lock};
     * the previous run is over or was cut off.
     */
    private Turn take() {
        if (!liveness.resetForRestart()) {
            waiting = null;
            log.warn("Refusing to start {}: its previous run did not stop and is {}", name.get(), liveness.get());
            return null;
        }
        running.set(true);
        CountDownLatch ended = new CountDownLatch(1);
        turn = new Turn(starter.prepare().apply(() -> {
            try {
                body.run();
            } finally {
                // Also for a run that failed before its own cleanup. No later run has begun yet.
                running.set(false);
                ended.countDown();
            }
        }), ended);
        // After the flag, so that whoever asks for the wait first never sees neither.
        waiting = null;
        return turn;
    }

    private boolean launch(Turn next) {
        if (next == null) {
            return false;
        }
        boolean isStarted = false;
        try {
            starter.beforeStart().run();
            next.thread().start();
            isStarted = true;
        } finally {
            if (!isStarted) {
                running.set(false);
                next.ended().countDown();
            }
        }
        starter.afterStart().run();
        return true;
    }

    /** Stops the current run. A start that waits for it to end still does. */
    void stopRun() {
        synchronized (lock) {
            running.set(false);
            liveness.requestStop();
            if (turn != null) {
                turn.thread().interrupt();
            }
        }
    }

    /** @return whether a start was waiting, which now is not made */
    boolean cancelWaiting() {
        synchronized (lock) {
            boolean wasWaiting = waiting != null;
            waiting = null;
            return wasWaiting;
        }
    }

    /** The current run was cut off, so a start that waits for its end is not made. */
    void onCutOff() {
        if (cancelWaiting()) {
            log.warn("Not starting {} again: its previous run did not stop and is {}", name.get(), liveness.get());
        }
    }

    boolean isWaiting() {
        return waiting != null;
    }

    /** The current or last run's thread; null before the first run. */
    Thread thread() {
        Turn current = turn;
        return current != null ? current.thread() : null;
    }

    boolean isThreadAlive() {
        Thread thread = thread();
        return thread != null && thread.isAlive();
    }

    /** Waits for the run that is current now to end. */
    boolean awaitEnd(long timeoutMs) {
        Turn current = turn;
        return current == null || current.awaitOver(timeoutMs);
    }
}
