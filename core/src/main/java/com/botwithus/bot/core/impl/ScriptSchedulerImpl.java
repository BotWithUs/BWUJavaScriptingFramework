package com.botwithus.bot.core.impl;

import com.botwithus.bot.api.script.ScriptManager;
import com.botwithus.bot.api.script.ScriptScheduler;
import com.botwithus.bot.core.runtime.ConnectionContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * Scheduler implementation backed by a single-thread {@link ScheduledExecutorService}.
 * Each schedule entry gets a virtual-thread task that delegates to {@link ScriptManager}.
 */
public class ScriptSchedulerImpl implements ScriptScheduler {

    private static final Logger log = LoggerFactory.getLogger(ScriptSchedulerImpl.class);
    private static final int SCHEDULE_ID_LENGTH = 8;
    private final ScriptManager manager;
    /** Whether a script runs or is about to, by name: what a stop timer has to stop. */
    private final Predicate<String> isRunningOrStarting;
    private final ScheduledExecutorService executor;
    private final ConcurrentHashMap<String, ScheduleState> schedules = new ConcurrentHashMap<>();

    private record ScheduleState(
            String scriptName,
            Duration interval,
            Duration maxDuration,
            ScheduledFuture<?> future,
            ScheduledFuture<?> stopFuture
    ) {
        /** Asked of the executor, which moves it on after every tick, also a failed or a late one. */
        Instant nextRun() {
            return Instant.now().plusNanos(future.getDelay(TimeUnit.NANOSECONDS));
        }

        void cancelStopTimer() {
            if (stopFuture != null) {
                stopFuture.cancel(false);
            }
        }
    }

    public ScriptSchedulerImpl(ScriptManager manager) {
        this(manager, manager::isRunning);
    }

    ScriptSchedulerImpl(ScriptManager manager, Predicate<String> isRunningOrStarting) {
        this.manager = manager;
        this.isRunningOrStarting = isRunningOrStarting;
        ScheduledThreadPoolExecutor pool =
                new ScheduledThreadPoolExecutor(1, ScriptSchedulerImpl::newSchedulerThread);
        pool.setRemoveOnCancelPolicy(true);
        this.executor = pool;
    }

    /**
     * The first schedule creates the thread, often from a script. It takes over only the
     * connection its output is logged under: the later schedules are not that script's.
     */
    private static Thread newSchedulerThread(Runnable worker) {
        String connection = ConnectionContext.get();
        return Thread.ofPlatform().daemon().name("script-scheduler").inheritInheritableThreadLocals(false)
                .unstarted(() -> {
                    if (connection != null) {
                        ConnectionContext.set(connection);
                    }
                    worker.run();
                });
    }

    @Override
    public String runAfter(String scriptName, Duration delay) {
        return runAfter(scriptName, delay, null);
    }

    @Override
    public String runAfter(String scriptName, Duration delay, Map<String, Object> config) {
        String id = newId();
        // Queued inside the map operation: a start due at once must not finish before its entry exists.
        schedules.compute(id, (key, none) -> new ScheduleState(scriptName, null, null,
                executor.schedule(() -> runOnce(id, scriptName, config), delay.toMillis(), TimeUnit.MILLISECONDS),
                null));
        log.info("Scheduled '{}' to run after {} (id={})", scriptName, delay, id);
        return id;
    }

    private void runOnce(String id, String scriptName, Map<String, Object> config) {
        try {
            boolean wasStarted = config != null
                    ? manager.start(scriptName, config)
                    : manager.start(scriptName);
            if (!wasStarted) {
                logNotStarted(id, scriptName);
            }
        } catch (Throwable t) {
            // Nobody reads the future, so an Error that got past here would be lost as well.
            log.error("Error running '{}' (id={}): {}", scriptName, id, t.getMessage());
        } finally {
            schedules.remove(id);
        }
    }

    /** A script that is there was refused because its game client is gone or it was unloaded: no fault. */
    private void logNotStarted(String id, String scriptName) {
        if (manager.getInfo(scriptName) == null) {
            log.error("Error running '{}' (id={}): no such script", scriptName, id);
        } else {
            log.info("Did not run '{}' (id={}): its game client is closed or it was unloaded",
                    scriptName, id);
        }
    }

    @Override
    public String runAt(String scriptName, Instant at) {
        Duration delay = Duration.between(Instant.now(), at);
        if (delay.isNegative()) {
            delay = Duration.ZERO;
        }
        return runAfter(scriptName, delay);
    }

    @Override
    public String runEvery(String scriptName, Duration interval) {
        return runEvery(scriptName, interval, null);
    }

    @Override
    public String runEvery(String scriptName, Duration interval, Duration maxDuration) {
        String id = newId();
        // Queued inside the map operation: a first tick that came before the entry would set no stop timer.
        schedules.compute(id, (key, none) -> new ScheduleState(scriptName, interval, maxDuration,
                executor.scheduleAtFixedRate(() -> recurringTick(id, scriptName, maxDuration),
                        interval.toMillis(), interval.toMillis(), TimeUnit.MILLISECONDS),
                null));
        if (maxDuration != null) {
            log.info("Scheduled '{}' every {} (max {} per run) (id={})", scriptName, interval, maxDuration, id);
        } else {
            log.info("Scheduled '{}' every {} (id={})", scriptName, interval, id);
        }
        return id;
    }

    private void recurringTick(String id, String scriptName, Duration maxDuration) {
        try {
            boolean isStarted = manager.isRunning(scriptName)
                    ? manager.restart(scriptName)
                    : manager.start(scriptName);
            // Otherwise the old run may still be going, and keeps its stop timer.
            if (isStarted && maxDuration != null) {
                replaceStopTimer(id, scriptName, maxDuration);
            }
        } catch (Throwable t) {
            // An Error that got past here would end the repetition without a word.
            log.error("Error running '{}': {}", scriptName, t.getMessage());
        }
    }

    /** The old timer belonged to the run that this tick has replaced. */
    private void replaceStopTimer(String id, String scriptName, Duration maxDuration) {
        // One map operation, so a schedule cancelled meanwhile neither comes back nor gets a stop timer.
        schedules.computeIfPresent(id, (key, old) -> {
            old.cancelStopTimer();
            return new ScheduleState(old.scriptName, old.interval, old.maxDuration, old.future,
                    executor.schedule(() -> autoStop(id, scriptName, maxDuration),
                            maxDuration.toMillis(), TimeUnit.MILLISECONDS));
        });
    }

    /**
     * The time counts from the tick, so a start that is still waiting when it is up is taken
     * back; left alone, it would become a run that nothing stops.
     */
    private void autoStop(String id, String scriptName, Duration maxDuration) {
        if (isRunningOrStarting.test(scriptName)) {
            manager.stop(scriptName);
            log.info("Auto-stopped '{}' after {} (id={})", scriptName, maxDuration, id);
        }
    }

    @Override
    public boolean cancel(String scheduleId) {
        ScheduleState state = schedules.remove(scheduleId);
        if (state == null) {
            return false;
        }

        state.future.cancel(false);
        state.cancelStopTimer();
        log.info("Cancelled schedule for '{}' (id={})", state.scriptName, scheduleId);
        return true;
    }

    @Override
    public void cancelAll() {
        for (String id : List.copyOf(schedules.keySet())) {
            cancel(id);
        }
    }

    @Override
    public List<ScheduledEntry> listScheduled() {
        return schedules.entrySet().stream()
                .map(e -> new ScheduledEntry(
                        e.getKey(),
                        e.getValue().scriptName,
                        e.getValue().nextRun(),
                        e.getValue().interval,
                        e.getValue().maxDuration))
                .toList();
    }

    /**
     * Shuts down the scheduler. Called when the runtime is closing.
     */
    public void shutdown() {
        cancelAll();
        executor.shutdownNow();
    }

    private static String newId() {
        return UUID.randomUUID().toString().substring(0, SCHEDULE_ID_LENGTH);
    }
}
