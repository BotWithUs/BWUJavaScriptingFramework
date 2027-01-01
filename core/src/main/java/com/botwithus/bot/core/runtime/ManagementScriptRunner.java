package com.botwithus.bot.core.runtime;

import com.botwithus.bot.api.ScriptManifest;
import com.botwithus.bot.api.config.ConfigField;
import com.botwithus.bot.api.config.ScriptConfig;
import com.botwithus.bot.api.runtime.LastCrash;
import com.botwithus.bot.api.runtime.Liveness;
import com.botwithus.bot.api.runtime.Phase;
import com.botwithus.bot.api.runtime.ScriptHealth;
import com.botwithus.bot.api.script.ManagementContext;
import com.botwithus.bot.api.script.ManagementScript;
import com.botwithus.bot.core.config.ManagementSettingsStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Runs a single {@link ManagementScript} on its own platform thread.
 * Mirrors {@link ScriptRunner} but uses {@link ManagementContext} instead of
 * {@link com.botwithus.bot.api.ScriptContext}.
 */
public class ManagementScriptRunner implements Runnable, LivenessWatchdog.Subject {

    private static final Logger log = LoggerFactory.getLogger(ManagementScriptRunner.class);

    private final ManagementScript script;
    private final ManagementContext context;
    /** Where the script's defaults, the config {@code onConfigUpdate} receives, are kept. */
    private final ManagementSettingsStore settings;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicReference<ScriptConfig> currentConfig = new AtomicReference<>();
    private final AtomicReference<ScriptHealth> healthRef =
            new AtomicReference<>(ScriptHealth.HEALTHY);
    private final RunnerLiveness livenessState = new RunnerLiveness();
    private final AtomicLong loopCount = new AtomicLong();
    private final ScriptProfiler profiler = new ScriptProfiler();
    private volatile Instant lastStartedAt;
    private volatile Runnable watchdogArmer;
    /** Tags this script's thread for plugin-UI ownership; null in test seams. */
    private volatile ManagementCallerTag callerTag;
    private volatile ScriptUiLifecycle uiLifecycle = ScriptUiLifecycle.NONE;
    /** The plugin-UI run id of the current or last run. */
    private volatile long uiRunId;
    /** The owner the current or last run's components are recorded under; one per run. */
    private volatile String uiOwner;

    /**
     * Installs the process-wide tag this runner marks its thread with, so the
     * plugin-UI components the script makes on any connection are recorded as its
     * own (under {@link ManagementCallerTag#ownerOf}). Set by
     * {@link ManagementScriptRuntime#registerScript}.
     */
    public void setCallerTag(ManagementCallerTag callerTag) {
        this.callerTag = callerTag;
    }

    /**
     * Installs the plugin-UI hooks, called with this script's owner name: opened
     * before {@code onStart}, released when the run ends and again if the watchdog
     * revokes it. The host fans both out over every connection.
     */
    public void setUiLifecycle(ScriptUiLifecycle uiLifecycle) {
        this.uiLifecycle = uiLifecycle != null ? uiLifecycle : ScriptUiLifecycle.NONE;
    }

    /**
     * The owner the current or last run's plugin-UI components are recorded under,
     * or {@code null} before the first run. One per run, not per name: a management
     * script draws on every connection, including ones added mid-run that never saw
     * the run open, so a per-name owner would let a quarantined old run's late
     * release reach a fresh run's components there.
     */
    public String uiOwner() {
        return uiOwner;
    }

    /**
     * Installs the hook that starts the owning runtime's watchdog. See
     * {@link ScriptRunner#setWatchdogArmer} — the CLI and GUI start management
     * scripts by resolving a runner directly, so this must fire from
     * {@link #start()} rather than from the runtime.
     */
    public void setWatchdogArmer(Runnable watchdogArmer) {
        this.watchdogArmer = watchdogArmer;
    }
    private final RunTurns turns = new RunTurns(this::getScriptName, this, running, livenessState,
            new RunTurns.Starter(this::prepareRun, () -> { }, this::armWatchdog));

    @FunctionalInterface
    public interface ErrorHandler {
        void onError(String scriptName, String phase, Throwable error);
    }

    private ErrorHandler errorHandler;
    private volatile RunnerListener runnerListener = RunnerListener.NONE;

    public void setErrorHandler(ErrorHandler errorHandler) {
        this.errorHandler = errorHandler;
    }

    /**
     * Installs the host's observer, told about every crash. Set by
     * {@link ManagementScriptRuntime#registerScript}; {@link RunnerListener#NONE} until then.
     */
    public void setRunnerListener(RunnerListener runnerListener) {
        this.runnerListener = runnerListener != null ? runnerListener : RunnerListener.NONE;
    }

    /** A runner keeping the script's defaults under the user's home folder. */
    public ManagementScriptRunner(ManagementScript script, ManagementContext context) {
        this(script, context, ManagementSettingsStore.inUserHome());
    }

    /**
     * @param settings where the script's defaults are read and saved; the host
     *                 passes the store its per-target settings use, so both see
     *                 the same values
     */
    public ManagementScriptRunner(ManagementScript script, ManagementContext context,
                                  ManagementSettingsStore settings) {
        this.script = script;
        this.context = context;
        this.settings = Objects.requireNonNull(settings, "settings");
    }

    /** Starts a run, or has it wait for the previous one to end; see {@link ScriptRunner#tryStart}. */
    public void start() {
        requestStart();
    }

    /** As {@link #start()}, saying what became of the request. */
    public StartOutcome requestStart() {
        return turns.start();
    }

    /** As {@link ScriptRunner}: all of this belongs to the actual start, not to the request. */
    private Thread prepareRun(Runnable body) {
        lastStartedAt = Instant.now();
        // rule-exception: {rule:prefer-virtual-threads} — same reasoning as
        // ScriptRunner.prepareRun(); see CLAUDE.md "Java rules exceptions".
        // Management scripts are the more privileged (cross-client) runner,
        // so the containment argument applies to them at least as strongly.
        return Thread.ofPlatform()
                .name("mgmt-script-" + getScriptName())
                .daemon(true)
                .priority(ScriptRunner.SCRIPT_THREAD_PRIORITY)
                .unstarted(body);
    }

    private void armWatchdog() {
        Runnable armer = this.watchdogArmer;
        if (armer != null) {
            armer.run();
        }
    }

    /** Stops the current run and takes back a start that waits for it to end. */
    public void stop() {
        turns.cancelWaiting();
        turns.stopRun();
    }

    /** Whether a start waits for the previous run to end; see {@link ScriptRunner#isStartWaiting}. */
    public boolean isStartWaiting() {
        return turns.isWaiting();
    }

    /**
     * Returns the latest {@link ScriptHealth} snapshot. Never {@code null};
     * {@link ScriptHealth#HEALTHY} when the script has never crashed.
     */
    public ScriptHealth health() {
        return healthRef.get();
    }

    /** Returns how responsive this runner is, as judged by the watchdog. */
    public Liveness liveness() {
        return livenessState.get();
    }

    /** The mutable liveness state the watchdog drives. */
    @Override
    public RunnerLiveness livenessState() {
        return livenessState;
    }

    /** {@code true} once {@link #stop()} has been called on the current run. */
    public boolean isStopRequested() {
        return livenessState.isStopRequested();
    }

    /** {@code true} while the script thread exists and has not yet terminated. */
    @Override
    public boolean isThreadAlive() {
        return turns.isThreadAlive();
    }

    /**
     * No-op: revocation is enforced by the per-connection {@code ScriptGate} at
     * the RPC choke point, and a management script is cross-client by design, so
     * there is no single gate to close. The REVOKED flag is observational here —
     * it surfaces the state without enforcing it.
     */
    @Override
    public void revokeAccess() {
        log.warn("Management script {} ignored stop and cannot be cut off "
                + "(cross-client, no per-connection gate)", getScriptName());
        // Its plugin UI can be taken back, though: the release marks the owner closed,
        // so anything it creates from here on is destroyed as soon as it is made.
        // Off the watchdog thread, because the release makes RPC calls.
        String owner = uiOwner();
        if (owner == null) {
            return;
        }
        ManagementCallerTag tag = this.callerTag;
        if (tag != null) {
            // Refuses this run's creates on every connection, including ones added
            // after this point, which the release below never reaches.
            tag.revoke(owner);
        }
        ScriptUiLifecycle lifecycle = this.uiLifecycle;
        long run = this.uiRunId;
        Thread.ofVirtual().name("ui-release-" + getScriptName())
                .start(() -> releaseUi(lifecycle, owner, run));
    }

    private static void releaseUi(ScriptUiLifecycle lifecycle, String owner, long run) {
        if (owner == null) {
            return;
        }
        try {
            lifecycle.released().accept(owner, run);
        } catch (RuntimeException e) {
            log.debug("Plugin UI release of {} failed: {}", owner, e.getMessage());
        }
    }

    /** Keeps this script's classes loaded for as long as its thread runs. */
    @Override
    public void pinClassLoader() {
        ManagementScriptLoader.pinLoaderOf(script);
    }

    /** No debug channel on this runner, so the transition itself is logged by the watchdog only. */
    @Override
    public void onLivenessChanged(Liveness to) {
        if (to.isTerminal()) {
            turns.onCutOff();
        }
    }

    /** Stops this runner as {@link #stop()} does; it never starts again. */
    public void dispose() {
        turns.dispose();
    }

    public boolean isDisposed() {
        return turns.isDisposed();
    }

    public boolean awaitStop(long timeoutMs) {
        return turns.awaitEnd(timeoutMs);
    }

    public boolean isRunning() {
        return running.get();
    }

    /** How long each {@code onLoop()} took, over every run of this runner. */
    public ScriptProfiler getProfiler() {
        return profiler;
    }

    /** When the current or last run was started; {@code null} if it never was. */
    public Instant lastStartedAt() {
        return lastStartedAt;
    }

    public ManagementScript getScript() {
        return script;
    }

    public ScriptManifest getManifest() {
        return script.getClass().getAnnotation(ScriptManifest.class);
    }

    public String getScriptName() {
        ScriptManifest manifest = getManifest();
        return manifest != null ? manifest.name() : script.getClass().getSimpleName();
    }

    public List<ConfigField> getConfigFields() {
        return script.getConfigFields();
    }

    public ScriptConfig getCurrentConfig() {
        return currentConfig.get();
    }

    /**
     * Saves {@code config} as the script's defaults and hands it to
     * {@code onConfigUpdate}. The store writes the file off this thread.
     */
    public void applyConfig(ScriptConfig config) {
        currentConfig.set(config);
        settings.saveDefaults(getScriptName(), config.asMap());
        try {
            runAsScript(() -> script.onConfigUpdate(config));
        } catch (Exception e) {
            log.error("Error in onConfigUpdate for {}: {}", getScriptName(), e.getMessage());
        }
    }

    /**
     * Runs {@code callback}, a piece of this script's code such as its UI, on the calling
     * host thread as the script's current or last run. As the host if it never ran.
     */
    public void runAsScript(Runnable callback) {
        ManagementCallerTag tag = this.callerTag;
        String owner = uiOwner();
        if (tag == null || owner == null) {
            callback.run();
        } else {
            tag.runAs(owner, callback);
        }
    }

    @Override
    public void run() {
        String name = getScriptName();
        MDC.put("script.name", name);
        enterUiScope();
        boolean started = false;
        try {
            started = runOnStart(name);
            if (started) {
                loadPersistedConfig(name);
                runLoopReportingCrash(name);
            }
        } finally {
            // Also after a failed onStart. Mirrors ScriptRunner.run.
            cleanup(name, started);
        }
    }

    /** Tags this thread for plugin-UI ownership and reopens the owner after an earlier run. */
    private void enterUiScope() {
        ScriptUiLifecycle lifecycle = this.uiLifecycle;
        long run = lifecycle.runIds().getAsLong();
        String owner = ManagementCallerTag.ownerOf(getScriptName(), run);
        this.uiRunId = run;
        this.uiOwner = owner;
        ManagementCallerTag tag = this.callerTag;
        if (tag != null) {
            tag.enter(owner);
        }
        try {
            lifecycle.opened().accept(owner, run);
        } catch (RuntimeException e) {
            log.debug("Plugin UI open of {} failed: {}", owner, e.getMessage());
        }
    }

    /**
     * Runs {@code onStart}. A throw is recorded as this run's one crash; the
     * caller still owes the run its cleanup.
     */
    private boolean runOnStart(String name) {
        try {
            script.onStart(context);
            return true;
        } catch (Exception e) {
            log.error("onStart error in {}: {}", name, e.getMessage());
            notifyError(name, Phase.ON_START, e);
            return false;
        }
    }

    private void runLoopReportingCrash(String name) {
        try {
            runLoop();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.error("onLoop error in {}: {}", name, e.getMessage());
            notifyError(name, Phase.ON_LOOP, e);
        }
    }

    private void loadPersistedConfig(String name) {
        try {
            List<ConfigField> fields = script.getConfigFields();
            if (fields != null && !fields.isEmpty()) {
                ScriptConfig config = settings.defaults(name, fields);
                currentConfig.set(config);
                script.onConfigUpdate(config);
            }
        } catch (Exception e) {
            log.error("Config load error in {}: {}", name, e.getMessage());
        }
    }

    private void runLoop() throws InterruptedException {
        while (running.get() && !Thread.currentThread().isInterrupted()) {
            long loopStart = System.nanoTime();
            livenessState.enterLoop();
            int delay;
            try {
                delay = script.onLoop();
            } finally {
                // Also clears an advisory stall; terminal states stick.
                livenessState.exitLoop();
            }
            profiler.recordLoop(System.nanoTime() - loopStart);
            loopCount.incrementAndGet();
            if (delay < 0) {
                break;
            }
            // Always sleep >=1 ms so interruption is observed each iteration;
            // an onLoop()==0 loop that swallows interruption would otherwise
            // never notice the stop. Blocking *inside* onLoop() can't be killed
            // — ManagementScriptRuntime's watchdog escalates that case instead.
            Thread.sleep(Math.max(1, delay));
        }
    }

    /**
     * Ends a run, whether or not it got past {@code onStart}. Only a run that
     * {@code started} is handed {@code onStop}; one whose {@code onStart} threw
     * has already been reported as a crash.
     */
    private void cleanup(String name, boolean started) {
        running.set(false);
        // Clear the interrupt for teardown, then restore it — stop() interrupts
        // the thread, so any blocking call in onStop would otherwise throw
        // InterruptedException immediately. Mirrors ScriptRunner.cleanup.
        boolean wasInterrupted = Thread.interrupted();
        try {
            if (started) {
                runOnStop(name);
            }
            releaseUi(uiLifecycle, uiOwner(), uiRunId);
        } finally {
            ManagementCallerTag tag = this.callerTag;
            if (tag != null) {
                tag.exit();
            }
            MDC.clear();
            if (wasInterrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void runOnStop(String name) {
        try {
            script.onStop();
        } catch (Exception e) {
            log.error("onStop error in {}: {}", name, e.getMessage());
            notifyError(name, Phase.ON_STOP, e);
        }
    }

    /**
     * Records the failure into {@link #health()} and forwards it to the error
     * handler and the host's {@link RunnerListener}. Brings this runner up to
     * {@link ScriptRunner}'s telemetry: it is the more privileged, cross-client
     * runner, so having *less* visibility than a plain script was the wrong way
     * round (audit L14).
     */
    private void notifyError(String scriptName, Phase phase, Throwable error) {
        LastCrash crash = new LastCrash(phase, loopCount.get(), Instant.now(), error);
        healthRef.updateAndGet(h -> h.withCrash(crash));
        ErrorHandler handler = this.errorHandler;
        if (handler != null) {
            try {
                handler.onError(scriptName, phaseLabel(phase), error);
            } catch (Exception e) {
                log.error("Error handler threw for {}/{}: {}", scriptName, phase, e.getMessage());
            }
        }
        try {
            runnerListener.managementScriptCrashed(scriptName, crash);
        } catch (RuntimeException e) {
            log.warn("Runner listener threw for {}/{}: {}", scriptName, phase, e.toString());
        }
    }

    /** Keeps the handler's phase strings exactly as they were before health was added. */
    private static String phaseLabel(Phase phase) {
        return switch (phase) {
            case ON_START         -> "onStart";
            case ON_LOOP          -> "onLoop";
            case ON_STOP          -> "onStop";
            case ON_CONFIG_UPDATE -> "onConfigUpdate";
        };
    }
}
