package com.botwithus.bot.core.runtime;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.GameAPI;
import com.botwithus.bot.api.ScriptContext;
import com.botwithus.bot.api.ScriptManifest;
import com.botwithus.bot.api.config.ConfigField;
import com.botwithus.bot.api.config.ScriptConfig;
import com.botwithus.bot.api.debug.ScriptContextPublisher;
import com.botwithus.bot.api.event.GameEvent;
import com.botwithus.bot.api.event.ScriptCrashedEvent;
import com.botwithus.bot.api.runtime.LastCrash;
import com.botwithus.bot.api.runtime.Liveness;
import com.botwithus.bot.api.runtime.Phase;
import com.botwithus.bot.api.runtime.ScriptPause;
import com.botwithus.bot.api.runtime.ScriptHealth;
import com.botwithus.bot.api.runtime.SessionPacing;
import com.botwithus.bot.api.snapshot.GameSnapshot;
import com.botwithus.bot.api.snapshot.LocalPlayer;
import com.botwithus.bot.core.config.ScriptConfigStore;
import com.botwithus.bot.core.impl.ScopedEventBus;
import com.botwithus.bot.core.impl.ScopedMessageBus;
import com.botwithus.bot.core.runlog.CrashPhase;
import com.botwithus.bot.core.runlog.RunLogs;
import com.botwithus.bot.core.runlog.ScriptFrames;
import com.botwithus.bot.core.runlog.ScriptIdentity;
import com.botwithus.bot.core.runlog.ScriptRun;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Runs a single BotScript on its own platform thread (see {@link #start()} for
 * why it isn't a virtual one).
 * Lifecycle: onStart -> loop(onLoop + sleep) -> onStop. A throwing onStart is
 * recorded as a crash and skips both the loop and onStop, but still runs the
 * host-side cleanup and releases {@link #awaitStop}.
 */
public class ScriptRunner implements Runnable, LivenessWatchdog.Subject {

    private static final Logger log = LoggerFactory.getLogger(ScriptRunner.class);

    /** Breadcrumb-only: the state before a run's first {@code STARTING}. */
    private static final String STATE_NEW       = "NEW";
    /** Lifecycle state strings emitted on the {@code script.context} broker topic. */
    private static final String STATE_STARTING  = "STARTING";
    private static final String STATE_RUNNING   = "RUNNING";
    private static final String STATE_STOPPED   = "STOPPED";
    private static final String STATE_CRASHED   = "CRASHED";
    private static final String STATE_STALLED   = "STALLED";
    private static final String STATE_REVOKED   = "REVOKED";
    private static final String STATE_ABANDONED = "ABANDONED";

    /**
     * Normal, and never lower. On a PC whose cores are all busy, Windows can leave a
     * lower-priority thread without CPU for over a minute, and the whole host then waits for
     * it: a garbage collection or JVM exit cannot start until it reaches a safepoint,
     * and it may be holding a lock such as the RPC pipe's. Set explicitly, because a
     * thread otherwise takes the priority of the thread that starts it.
     * Shared with {@link ManagementScriptRunner}.
     */
    static final int SCRIPT_THREAD_PRIORITY = Thread.NORM_PRIORITY;

    private final BotScript script;
    private final ScriptContext context;
    private final Consumer<String> connectionTagger;
    private final Runnable connectionCleaner;
    private final Consumer<GameEvent> eventSink;
    private final ScriptContextPublisher scriptCtxPublisher;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean disposed = new AtomicBoolean(false);
    /**
     * The script's settings and current config, one map. Replaced by the runtime with the
     * instance the script's context holds, so {@code ctx.getSettings()} and the UI's config
     * are the same values.
     */
    private volatile RunnerSettings settings = new RunnerSettings();
    private final AtomicReference<ScriptHealth> healthRef =
            new AtomicReference<>(ScriptHealth.HEALTHY);
    private final RunnerLiveness livenessState;
    private volatile CountDownLatch stopLatch;
    private volatile Thread thread;
    private volatile Instant lastStartedAt;
    private volatile Runnable startHook = () -> { };
    private volatile Supplier<PipeLink> pipeLink = () -> PipeLink.UNWIRED;
    /** The pipe when the current loop began, or when the run did before its first loop. */
    private volatile PipeLink linkAtLoopStart = PipeLink.UNWIRED;
    /** See {@link #isCutOff}. Written before {@link #running} is cleared. */
    private volatile boolean cutOff;
    private String connectionName;
    /** Set from connection probe threads; read by the script thread and the UI. */
    private volatile String accountUuid;

    @FunctionalInterface
    public interface ErrorHandler {
        void onError(LastCrash crash);
    }

    private ErrorHandler errorHandler;
    private final ScriptProfiler profiler = new ScriptProfiler();
    private volatile ScriptGate scriptGate;
    private volatile Runnable eventUnsubscriber;
    private volatile Runnable messageUnsubscriber;
    private volatile Runnable voiceReleaser;
    private volatile ScriptUiLifecycle uiLifecycle = ScriptUiLifecycle.NONE;
    /** The plugin-UI run id of the current or last run; its release names this run only. */
    private volatile long uiRunId;
    private volatile Runnable voiceOpener;
    private volatile Runnable watchdogArmer;
    private volatile RunnerListener runnerListener = RunnerListener.NONE;
    private volatile Supplier<RunLogging> runLogging = RunLogging::fileLess;
    /** The run in progress; null between runs. Read by the UI thread in {@link #applyConfig}. */
    private volatile ScriptRun currentRun;
    /** Last lifecycle state published, for the {@code state A->B} breadcrumb. */
    private volatile String lastState = STATE_NEW;
    /** Last tile recorded as a breadcrumb; only the script thread touches it. */
    private String lastTile;
    private static final String CRUMB_STATE = "state";
    private static final String CRUMB_TILE = "tile";

    /**
     * Installs where this runner's run logs go and what they know about the
     * connection. Read at the start of every run, so a change applies to the
     * next one. Set by {@link ScriptRuntime#registerScript}; a runner left
     * without one keeps breadcrumbs and crash summaries but writes no file.
     */
    public void setRunLogging(Supplier<RunLogging> runLogging) {
        this.runLogging = runLogging != null ? runLogging : RunLogging::fileLess;
    }

    /** The run in progress, if any: its log file and breadcrumbs. */
    public Optional<ScriptRun> currentRun() {
        return Optional.ofNullable(currentRun);
    }

    /**
     * Installs the host's lifecycle observer. Set by
     * {@link ScriptRuntime#registerScript}; {@link RunnerListener#NONE} until then.
     */
    public void setRunnerListener(RunnerListener runnerListener) {
        this.runnerListener = runnerListener != null ? runnerListener : RunnerListener.NONE;
    }

    /**
     * Installs the hook that starts the owning runtime's watchdog. Invoked from
     * {@link #start()} so it fires on every start path — including the CLI and
     * GUI, which start a script by resolving its runner rather than going
     * through {@link ScriptRuntime#startScript}. Null in test seams.
     */
    public void setWatchdogArmer(Runnable watchdogArmer) {
        this.watchdogArmer = watchdogArmer;
    }

    /**
     * Installs the per-connection gate this runner tags its thread with. Set by
     * {@link ScriptRuntime#registerScript}; left null in test seams, where no
     * revocation happens.
     */
    public void setScriptGate(ScriptGate scriptGate) {
        this.scriptGate = scriptGate;
    }

    /**
     * Installs the hook that drops this script's event subscriptions when it
     * stops. Set by {@link ScriptRuntime#registerScript} to the per-script
     * {@link ScopedEventBus}; null in test seams.
     */
    public void setEventUnsubscriber(Runnable eventUnsubscriber) {
        this.eventUnsubscriber = eventUnsubscriber;
    }

    /**
     * Installs the hook that drops this script's ISC subscriptions when it stops.
     * Set by {@link ScriptRuntime#registerScript} to the per-script
     * {@link ScopedMessageBus}; null in test seams.
     */
    public void setMessageUnsubscriber(Runnable messageUnsubscriber) {
        this.messageUnsubscriber = messageUnsubscriber;
    }

    /**
     * Installs the hook that closes this script's voice sessions when it stops.
     * Set by {@link ScriptRuntime#registerScript} to the per-script
     * {@code ScopedVoiceInput}; null in test seams.
     */
    public void setVoiceReleaser(Runnable voiceReleaser) {
        this.voiceReleaser = voiceReleaser;
    }

    /**
     * Installs the hook that opens this script's voice input again at the start of each
     * run, on the script thread before {@code onStart}: the runner is reused across
     * restarts and the hook above closes it. Null in test seams.
     */
    public void setVoiceOpener(Runnable voiceOpener) {
        this.voiceOpener = voiceOpener;
    }

    /**
     * Installs the plugin-UI hooks. {@code opened} runs on the script thread before
     * {@code onStart}, so a script released by an earlier run may create
     * components again. {@code released} destroys this script's components and drops
     * its {@code ui.event} listeners; it runs when the script stops (cleanly, by
     * crash or by an {@code onStart} throw) and again when it is revoked, since a
     * revoked script never reaches its own cleanup. Set by
     * {@link ScriptRuntime#registerScript}; {@link ScriptUiLifecycle#NONE} in test seams.
     */
    public void setUiLifecycle(ScriptUiLifecycle uiLifecycle) {
        this.uiLifecycle = uiLifecycle != null ? uiLifecycle : ScriptUiLifecycle.NONE;
    }

    public void setErrorHandler(ErrorHandler errorHandler) {
        this.errorHandler = errorHandler;
    }

    public ScriptProfiler getProfiler() {
        return profiler;
    }

    /**
     * Returns the latest {@link ScriptHealth} snapshot for this runner. Never
     * {@code null}; {@link ScriptHealth#HEALTHY} when the script has never
     * crashed.
     */
    public ScriptHealth health() {
        return healthRef.get();
    }

    /**
     * Returns how responsive this runner is, as judged by the watchdog. Never
     * {@code null}.
     */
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
        Thread t = this.thread;
        return t != null && t.isAlive();
    }

    /** Cuts this script off from the game; every later RPC from it throws. */
    @Override
    public void revokeAccess() {
        ScriptGate gate = this.scriptGate;
        if (gate != null) {
            gate.revoke(getScriptName());
        }
        releaseUiOfRevoked();
    }

    /**
     * A revoked script's thread never reaches {@link #cleanup}, so its plugin UI is
     * taken back here. Off the caller's thread: the watchdog calls this, and the
     * release makes RPC calls that can wait behind the very script being revoked.
     * The release itself runs as the host whatever thread it is on.
     */
    private void releaseUiOfRevoked() {
        String name = getScriptName();
        ScriptUiLifecycle lifecycle = this.uiLifecycle;
        long run = this.uiRunId;
        Thread.ofVirtual().name("ui-release-" + name)
                .start(() -> release(() -> lifecycle.released().accept(name, run), "Plugin UI", name));
    }

    /** Keeps this script's classes loaded for as long as its thread runs. */
    @Override
    public void pinClassLoader() {
        LocalScriptLoader.pinLoaderOf(script);
    }

    /**
     * Mirrors each watchdog transition onto the {@code script.context} topic, and
     * tells the host listener when the script stalls.
     */
    @Override
    public void onLivenessChanged(Liveness to) {
        switch (to) {
            case STALLED   -> {
                publishState(STATE_STALLED, "unresponsive inside onLoop()");
                tellListener(l -> l.scriptStalled(connectionName, getScriptName()));
            }
            case REVOKED   -> publishState(STATE_REVOKED, "did not stop; cut off from the game");
            case ABANDONED -> publishState(STATE_ABANDONED, "thread survived revocation; quarantined");
            case LIVE      -> { }
        }
    }

    /**
     * Snapshot of where the script thread currently is, for surfacing a stuck
     * runner to the user. Empty when the thread has terminated or never ran.
     */
    public StackTraceElement[] threadStackTrace() {
        Thread t = this.thread;
        return t != null ? t.getStackTrace() : new StackTraceElement[0];
    }

    /**
     * Constructs a runner with an explicit {@link ScriptContextPublisher} to
     * emit lifecycle state changes to. {@code scriptCtxPublisher} may be
     * {@link ScriptContextPublisher#NOOP} (or null, treated as NOOP) when no
     * debugger channel is wired.
     */
    public ScriptRunner(BotScript script, ScriptContext context,
                        Consumer<String> connectionTagger, Runnable connectionCleaner,
                        Consumer<GameEvent> eventSink,
                        ScriptContextPublisher scriptCtxPublisher) {
        this(script, context, connectionTagger, connectionCleaner, eventSink,
                scriptCtxPublisher, new RunnerLiveness());
    }

    /**
     * Canonical constructor, taking the {@link RunnerLiveness} the caller has
     * already created. {@link ScriptRuntime#registerScript} uses this so the
     * script's {@code isStopRequested()} signal can be bound straight to the
     * state object — the context is a constructor argument to this runner, so
     * it cannot reference the runner itself.
     */
    public ScriptRunner(BotScript script, ScriptContext context,
                        Consumer<String> connectionTagger, Runnable connectionCleaner,
                        Consumer<GameEvent> eventSink,
                        ScriptContextPublisher scriptCtxPublisher,
                        RunnerLiveness livenessState) {
        this.script = script;
        this.context = context;
        this.connectionTagger = connectionTagger;
        this.connectionCleaner = connectionCleaner;
        this.eventSink = eventSink;
        this.scriptCtxPublisher = scriptCtxPublisher != null
                ? scriptCtxPublisher : ScriptContextPublisher.NOOP;
        this.livenessState = livenessState != null ? livenessState : new RunnerLiveness();
        this.settings.setPersister(this::persistConfig);
    }

    /**
     * Constructs a runner that tags / clears its thread via the supplied callbacks
     * and publishes {@link ScriptCrashedEvent}s through the supplied sink.
     *
     * <p>None of the arguments may be {@code null}. Wiring code that doesn't want
     * to publish crash events should pass {@code e -> {}} explicitly.</p>
     */
    public ScriptRunner(BotScript script, ScriptContext context,
                        Consumer<String> connectionTagger, Runnable connectionCleaner,
                        Consumer<GameEvent> eventSink) {
        this(script, context, connectionTagger, connectionCleaner, eventSink,
                ScriptContextPublisher.NOOP);
    }

    /**
     * Three-arg variant without an event sink — crashes are still captured into
     * {@link #health()}, but no {@link ScriptCrashedEvent} is published. Kept
     * for wiring code that doesn't have an {@code EventBus} handy yet.
     */
    public ScriptRunner(BotScript script, ScriptContext context,
                        Consumer<String> connectionTagger, Runnable connectionCleaner) {
        this(script, context, connectionTagger, connectionCleaner, e -> {},
                ScriptContextPublisher.NOOP);
    }

    /**
     * Default-wiring constructor for callers that haven't been migrated to pass
     * a tagger / cleaner explicitly. Routes through {@link ConnectionContext} so
     * the CLI's stdout interception keeps seeing the connection tag on script
     * threads.
     */
    public ScriptRunner(BotScript script, ScriptContext context) {
        this(script, context, ConnectionContext::set, ConnectionContext::clear, e -> {},
                ScriptContextPublisher.NOOP);
    }

    /**
     * Called at the start of every run, by whatever path it was started, before its
     * thread exists, so nothing the script does can come first. Must not throw.
     */
    void setStartHook(Runnable startHook) {
        this.startHook = startHook;
    }

    /** Where this runner reads the state of its client's pipe; see {@link #isCutOff}. */
    void setPipeLink(Supplier<PipeLink> pipeLink) {
        this.pipeLink = pipeLink;
    }

    /**
     * Whether the last run ended by itself while its client's pipe was down, or in a
     * loop during which the pipe broke, even if the pipe is back by now. A run that
     * someone stopped was not cut off, nor was one that went on to a further loop after
     * the pipe was back. Cleared by the next start.
     */
    public boolean isCutOff() {
        return cutOff && !running.get();
    }

    /** Has this runner, unless it runs, stand for a cut-off run of the one it replaces in a reload. */
    public void carryCutOff() {
        cutOff = !running.get();
    }

    /** Called as a run ends by itself, before anyone can see it as not running. */
    void noteIfCutOff() {
        if (running.get() && linkAtLoopStart.brokeBefore(pipeLink.get())) {
            cutOff = true;
        }
    }

    public void start() {
        tryStart();
    }

    /**
     * Does what {@link #start()} does.
     *
     * @return whether this call started a run, even one that is already over
     */
    public boolean tryStart() {
        Liveness current = livenessState.get();
        if (current.isTerminal()) {
            // The previous run's thread is still alive and can't be killed.
            // Starting a second one would put two copies of the script on the
            // same client. Guarded here rather than at each call site so every
            // start path (auto-start, CLI, GUI, restart) is covered.
            log.warn("Refusing to start {}: previous run is {} and its thread has not exited",
                    getScriptName(), current);
            return false;
        }
        if (running.compareAndSet(false, true)) {
            // Reset the stop bookkeeping before the thread exists. A runner is
            // reused across restarts, so leaving the previous run's stop
            // timestamp in place would make the watchdog see a stop that
            // happened minutes ago, revoke the freshly-started script and
            // quarantine it — and would make isStopRequested() true on its very
            // first loop. Safe to force LIVE here: terminal states returned above.
            livenessState.resetForRestart();
            lastStartedAt = Instant.now();
            cutOff = false;
            linkAtLoopStart = pipeLink.get();
            startHook.run();
            stopLatch = new CountDownLatch(1);
            String name = getScriptName();
            // rule-exception: {rule:prefer-virtual-threads} — see CLAUDE.md
            // "Java rules exceptions". Virtual threads are never preempted: a
            // script that spins in onLoop() without blocking pins its carrier
            // forever, and availableProcessors() such scripts starve every
            // other virtual thread in the JVM — including rpc-reader, which
            // wedges RPC for every connected client. Script runners are few,
            // long-lived, CPU-active each loop and run untrusted third-party
            // code, so they are the anti-pattern for virtual threads. On a
            // platform thread the OS preempts a runaway script and it costs
            // CPU share and nothing else.
            this.thread = Thread.ofPlatform()
                    .name("script-" + name)
                    .daemon(true)
                    .priority(SCRIPT_THREAD_PRIORITY)
                    .uncaughtExceptionHandler(this::onUncaught)
                    .start(this);
            // Arm the watchdog here, not at the runtime's startScript(): the
            // CLI and GUI both start scripts by resolving a runner and calling
            // this method directly, so arming further up would leave the
            // watchdog unstarted for every user-initiated start.
            Runnable armer = this.watchdogArmer;
            if (armer != null) {
                armer.run();
            }
            return true;
        }
        return false;
    }

    public void stop() {
        running.set(false);
        livenessState.requestStop();
        Thread t = this.thread;
        if (t != null) {
            t.interrupt();
        }
    }

    /**
     * Marks this runner as disposed (removed from the runtime).
     * GUI panels should check {@link #isDisposed()} and close when true.
     */
    public void dispose() {
        disposed.set(true);
        stop();
    }

    public boolean isDisposed() {
        return disposed.get();
    }

    /**
     * Blocks until the script thread has finished, or until the timeout expires.
     *
     * @param timeoutMs maximum time to wait in milliseconds
     * @return {@code true} if the script stopped within the timeout
     */
    public boolean awaitStop(long timeoutMs) {
        long startNanos = System.nanoTime();
        // Both reads up front, so the latch and the thread belong to the same run
        // even if a restart lands mid-call: start() assigns the latch and then the
        // thread, and pairing a stale latch with a fresh thread would join the
        // wrong run for the whole budget.
        CountDownLatch latch = this.stopLatch;
        Thread t = this.thread;
        try {
            if (latch != null && !latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                return false;
            }
            return awaitThreadDeath(t, timeoutMs - elapsedMillis(startNanos));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * Waits out the gap between the stop latch and the thread actually dying.
     * The latch counts down from inside the script thread's own {@code finally},
     * so it is still alive for the instructions between there and termination —
     * yet callers read a {@code true} from {@link #awaitStop} as "finished", and
     * the watchdog spares only a runner whose thread is already gone. Without
     * this a script that stopped exactly as asked can still be quarantined.
     */
    private boolean awaitThreadDeath(Thread t, long remainingMs) throws InterruptedException {
        if (t == null || t == Thread.currentThread()) {
            return true;
        }
        // join(0) waits forever, so never let the remaining budget reach zero.
        t.join(Math.max(1L, remainingMs));
        return !t.isAlive();
    }

    private static long elapsedMillis(long sinceNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - sinceNanos);
    }

    public boolean isRunning() {
        return running.get();
    }

    /**
     * When {@link #start()} last launched a run of this script, or {@code null}
     * if it never has. A runner is reused across restarts, so comparing this with
     * {@link LastCrash#when()} tells a crash of the current run apart from one
     * left over from an earlier run.
     */
    public Instant lastStartedAt() {
        return lastStartedAt;
    }

    public BotScript getScript() {
        return script;
    }

    public ScriptManifest getManifest() {
        return script.getClass().getAnnotation(ScriptManifest.class);
    }

    public String getScriptName() {
        ScriptManifest manifest = getManifest();
        return manifest != null ? manifest.name() : script.getClass().getSimpleName();
    }

    public void setConnectionName(String connectionName) {
        this.connectionName = connectionName;
    }

    public String getConnectionName() {
        return connectionName;
    }

    /**
     * Sets the stable {@code account_uuid} this runner persists its config
     * under. When {@code null}, persistence is skipped (load returns defaults,
     * save is a no-op) — this only happens in test seams where the runner is
     * constructed without going through {@link ScriptRuntime#registerScript}.
     */
    public void setAccountUuid(String accountUuid) {
        this.accountUuid = accountUuid;
    }

    public String getAccountUuid() {
        return accountUuid;
    }

    public List<ConfigField> getConfigFields() {
        return script.getConfigFields();
    }

    /**
     * Binds the settings the script's context hands out, so both sides see one map. Its
     * {@code save()} persists under this runner's script name and account.
     */
    public void setSettings(RunnerSettings settings) {
        settings.setPersister(this::persistConfig);
        this.settings = settings;
    }

    /** The script's settings: its config fields and every key it stored itself. */
    public RunnerSettings getSettings() {
        return settings;
    }

    /**
     * Returns the current config snapshot: every stored value, declared field or not. Empty
     * until loaded or applied.
     */
    public ScriptConfig getCurrentConfig() {
        return settings.current();
    }

    /**
     * Applies a new configuration from the UI thread. Its values are laid over the current
     * ones, so keys the script stored itself survive a UI apply; the result is persisted and
     * handed to the script, which hears of it as itself: what {@code onConfigUpdate} does is
     * the script's, not the host's.
     */
    public void applyConfig(ScriptConfig applied) {
        ScriptConfig config = settings.merge(applied);
        String name = getScriptName();
        Thread.startVirtualThread(() -> persistConfig(config));
        try {
            runAsScript(() -> script.onConfigUpdate(config));
        } catch (Throwable e) {
            log.error("Error in onConfigUpdate for {}", name, e);
            notifyError(Phase.ON_CONFIG_UPDATE, e);
        }
    }

    /**
     * Runs {@code callback}, a piece of this script's code such as its UI, on the calling
     * host thread as the script: a key it holds or plugin UI it makes is the script's and
     * is released when the script stops.
     */
    public void runAsScript(Runnable callback) {
        new ScriptCaller(() -> scriptGate, getScriptName()).runShared(callback);
    }

    /**
     * Pauses the script: {@code onLoop} is not called again, and its {@code Timing} waits
     * hold, until {@link #resume()}. Idempotent; the same switch the script's own
     * {@code ScriptContext.pause()} flips.
     */
    public void pause() {
        livenessState.pauseGate().pause();
        log.info("Paused script {}", getScriptName());
    }

    /** Resumes a paused script. Idempotent. */
    public void resume() {
        livenessState.pauseGate().resume();
        log.info("Resumed script {}", getScriptName());
    }

    public boolean isPaused() {
        return livenessState.isPaused();
    }

    /**
     * Runs the whole lifecycle with the runner's pause switch bound to
     * {@link ScriptPause#CURRENT}, so {@code Timing} on this thread can find it, and the
     * client's session plan bound to {@link SessionPacing#CURRENT}, so {@code Humanize}
     * can step back while the agent owns action timing.
     */
    @Override
    public void run() {
        ScopedValue.where(ScriptPause.CURRENT, livenessState.pauseGate())
                .where(SessionPacing.CURRENT, new SessionPacingSource(context::getGameAPI))
                .run(this::runLifecycle);
    }

    private void runLifecycle() {
        String name = getScriptName();
        RunLogging logging = runLogging.get();
        ScriptRun run = openRun(logging);
        enterScriptThread(name, logging.logs(), run);
        boolean started = false;
        try {
            started = runOnStart(name);
            if (started) {
                loadPersistedConfig(name);
                runLoopReportingCrash(name);
            }
        } catch (Throwable e) {
            // Every lifecycle hook catches its own throw, so this is a failure
            // in the host's handling around them. Recorded here rather than left
            // to the thread's handler, which runs only after the log is closed.
            log.error("Script thread for {} failed outside its lifecycle hooks", name, e);
            run.crash(CrashPhase.OTHER, profiler.getLoopCount(), e);
        } finally {
            // Also after a failed onStart: the script may already have
            // subscribed or started a walk, and awaitStop() waits on the latch
            // this releases.
            cleanup(name, started);
            closeRun(logging.logs(), run);
        }
    }

    /** Opens this run's log on the script thread, so hashing the script jar costs no caller. */
    private ScriptRun openRun(RunLogging logging) {
        Class<?> scriptClass = script.getClass();
        ScriptRun run = logging.logs().open(new RunLogs.RunRequest(ScriptIdentity.of(scriptClass),
                connectionName, logging.slot(), logging.agent().get(), logging.names(),
                ScriptFrames.of(scriptClass)));
        lastTile = null;
        lastState = STATE_NEW;
        this.currentRun = run;
        return run;
    }

    private void closeRun(RunLogs logs, ScriptRun run) {
        run.close();
        logs.exit();
        if (this.currentRun == run) {
            this.currentRun = null;
        }
    }

    /**
     * Last resort for a throw out of {@link #run()} itself, which can only come
     * from its {@code finally}: logged with its full trace rather than printed
     * bare by the JVM.
     */
    private void onUncaught(Thread t, Throwable e) {
        log.error("Uncaught exception on script thread {}", t.getName(), e);
    }

    /** Tags the thread and its log context before any script code runs. */
    private void enterScriptThread(String name, RunLogs logs, ScriptRun run) {
        // Inheritable like the gate's tag below, so a thread the script spawns
        // logs into this run too.
        logs.enter(run);
        if (connectionName != null) {
            connectionTagger.accept(connectionName);
        }
        // The tag is inheritable, so threads the script spawns (notably the
        // walk executor) are attributed back to it and are covered by the same
        // revocation.
        ScriptGate gate = this.scriptGate;
        if (gate != null) {
            gate.enter(name);
        }
        ScriptUiLifecycle lifecycle = this.uiLifecycle;
        long uiRun = lifecycle.runIds().getAsLong();
        this.uiRunId = uiRun;
        release(() -> lifecycle.opened().accept(name, uiRun), "Plugin UI open", name);
        release(this.voiceOpener, "Voice open", name);
        MDC.put("script.name", name);
        if (connectionName != null) {
            MDC.put("connection.name", connectionName);
        }
    }

    /**
     * Runs {@code onStart}. A throw is recorded as this run's one crash; the
     * caller still owes the run its cleanup.
     */
    private boolean runOnStart(String name) {
        publishState(STATE_STARTING, null);
        try {
            script.onStart(context);
            publishState(STATE_RUNNING, null);
            tellListener(l -> l.scriptStarted(connectionName, name));
            return true;
        } catch (Throwable e) {
            log.error("onStart error in {}", name, e);
            notifyError(Phase.ON_START, e);
            return false;
        }
    }

    private void runLoopReportingCrash(String name) {
        try {
            runLoop();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable e) {
            // Throwable, not Exception: a StackOverflowError or an assertion is
            // as much a crash as an NPE. By the time it lands here the stack has
            // unwound, so logging it is safe even after a stack overflow.
            log.error("onLoop error in {}", name, e);
            notifyError(Phase.ON_LOOP, e);
        }
    }

    /**
     * Loads the saved settings, declared fields defaulted. Loaded even for a script with no
     * fields, because its settings may hold keys it stored itself; only a script that
     * declares fields is handed {@code onConfigUpdate}, as before.
     */
    private void loadPersistedConfig(String name) {
        // One read: the check and the load must see the same value.
        String uuid = accountUuid;
        if (uuid == null) {
            log.info("loadPersistedConfig({}): no accountUuid set, using field defaults", name);
            return;
        }
        try {
            List<ConfigField> fields = script.getConfigFields();
            List<ConfigField> declared = fields == null ? List.of() : fields;
            ScriptConfig config = ScriptConfigStore.load(name, uuid, declared);
            settings.replace(config);
            if (!declared.isEmpty()) {
                script.onConfigUpdate(config);
            }
        } catch (Throwable e) {
            log.error("Config load error in {}", name, e);
            notifyError(Phase.ON_CONFIG_UPDATE, e);
        }
    }

    /** Writes {@code config} to this script's per-account file; skipped without an account. */
    private void persistConfig(ScriptConfig config) {
        String name = getScriptName();
        String uuid = accountUuid;
        if (uuid == null) {
            log.info("persistConfig({}): no accountUuid set, skipping persist", name);
            return;
        }
        ScriptConfigStore.save(name, uuid, config);
    }

    private void runLoop() throws InterruptedException {
        GameAPI gameAPI = context.getGameAPI();
        while (running.get() && !Thread.currentThread().isInterrupted()) {
            // Blocks while paused; a stop interrupts the thread, which ends the wait.
            livenessState.pauseGate().awaitResumed();
            recordTile(gameAPI);
            linkAtLoopStart = pipeLink.get();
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
            if (delay < 0) {
                break;
            }
            // Always sleep at least 1 ms so interruption is observed every
            // iteration; a tight onLoop()==0 loop that swallows
            // InterruptedException would otherwise never notice the stop.
            // A script blocking *inside* onLoop() still cannot be force-killed
            // (no safe Thread.stop in modern Java) — that case is handled by
            // ScriptRuntime's watchdog escalating to REVOKED and then
            // ABANDONED, which contains the thread rather than terminating it.
            delay = adjustDelay(delay, gameAPI);
            Thread.sleep(Math.max(1, delay));
        }
    }

    /**
     * Ends a run, whether or not it got past {@code onStart}. Only a run that
     * {@code started} is handed {@code onStop} and reported stopped: one whose
     * {@code onStart} threw has already been reported as a crash, and a
     * started/stopped pair on top of that would tell the host it ran. The
     * host-side teardown and the stop latch are owed either way.
     */
    private void cleanup(String name, boolean started) {
        noteIfCutOff();
        running.set(false);
        // Clear the interrupt for the duration of teardown, then restore it.
        // stop() interrupts the thread, so by the time we get here the flag is
        // almost always set — and every blocking call below (onStop, and the
        // join inside the walk cancel) would throw InterruptedException
        // immediately, skipping the very quiescing this method exists to do.
        boolean wasInterrupted = Thread.interrupted();
        try {
            cleanupPhases(name, started);
        } finally {
            if (wasInterrupted) {
                Thread.currentThread().interrupt();
            }
            CountDownLatch latch = this.stopLatch;
            if (latch != null) {
                latch.countDown();
            }
        }
    }

    private void cleanupPhases(String name, boolean started) {
        if (started) {
            runOnStop(name);
        }
        releaseSubscriptions(name);
        // Cancels *and joins* the walk executor this script started (owner-
        // scoped, so a sibling's walk is left alone). Without the join, stop
        // returns while ww-executor is still queueing actions.
        try {
            context.getNavigation().cleanup();
        } catch (Exception e) {
            log.debug("Navigation cleanup error in {}: {}", name, e.getMessage());
        }
        if (started) {
            publishState(STATE_STOPPED, null);
            tellListener(l -> l.scriptStopped(connectionName, name));
        }
        MDC.clear();
        // Only a clean exit clears the tag. A zombie never reaches here, so it
        // keeps its tag — which is what lets the gate keep rejecting it. Any
        // thread the script spawned holds its own inherited copy and is
        // likewise unaffected, so an outliving walk executor stays revokable.
        ScriptGate gate = this.scriptGate;
        if (gate != null) {
            gate.exit();
        }
        connectionCleaner.run();
    }

    private void runOnStop(String name) {
        try {
            script.onStop();
        } catch (Throwable e) {
            log.error("onStop error in {}", name, e);
            notifyError(Phase.ON_STOP, e);
        }
    }

    /**
     * Hands this script's event and ISC subscriptions and voice sessions back,
     * before anything else is released. Each holds handlers the script registered,
     * and a handler left registered keeps running — and can keep driving the game —
     * long after the script that registered it has stopped: {@code EventBusImpl}
     * dispatches inline on the event-pump thread, {@code MessageBusImpl} on a
     * virtual thread of its own, and the voice input on its callback thread.
     */
    private void releaseSubscriptions(String name) {
        release(this.eventUnsubscriber, "Event", name);
        release(this.messageUnsubscriber, "ISC", name);
        release(this.voiceReleaser, "Voice", name);
        ScriptUiLifecycle lifecycle = this.uiLifecycle;
        long run = this.uiRunId;
        release(() -> lifecycle.released().accept(name, run), "Plugin UI", name);
    }

    private void release(Runnable unsubscriber, String kind, String name) {
        if (unsubscriber == null) {
            return;
        }
        try {
            unsubscriber.run();
        } catch (Exception e) {
            log.debug("{} unsubscribe error in {}: {}", kind, name, e.getMessage());
        }
    }

    private void publishState(String state, String detail) {
        ScriptRun run = currentRun;
        if (run != null) {
            run.crumb(CRUMB_STATE, lastState + "->" + state + (detail == null ? "" : " " + detail));
        }
        lastState = state;
        try {
            if (detail == null) {
                scriptCtxPublisher.state(state);
            } else {
                scriptCtxPublisher.state(state, detail);
            }
        } catch (RuntimeException e) {
            log.debug("script.context state publish threw: {}", e.getMessage());
        }
    }

    /** Calls the host's listener; a listener that throws never reaches the script. */
    private void tellListener(Consumer<RunnerListener> call) {
        try {
            call.accept(runnerListener);
        } catch (RuntimeException e) {
            log.warn("Runner listener threw for {}: {}", getScriptName(), e.toString());
        }
    }

    /**
     * Drops a {@code tile x,y,plane} breadcrumb when the player has moved since
     * the last one. One shared-memory read and no RPC, so it costs the loop
     * nothing worth measuring; skipped quietly whenever there is no snapshot or
     * no player (a mock, the login screen, a lobby).
     */
    private void recordTile(GameAPI gameAPI) {
        ScriptRun run = currentRun;
        if (gameAPI == null || run == null) {
            return;
        }
        try {
            GameSnapshot snapshot = gameAPI.snapshot();
            LocalPlayer self = snapshot != null ? snapshot.self() : null;
            if (self == null) {
                return;
            }
            String tile = self.tileX() + "," + self.tileY() + "," + self.plane();
            if (!tile.equals(lastTile)) {
                lastTile = tile;
                run.crumb(CRUMB_TILE, tile);
            }
        } catch (RuntimeException e) {
            // No snapshot right now; the next loop tries again.
        }
    }

    /**
     * Stub: returns the base delay unchanged. The pre-rewrite implementation
     * called {@code GameAPI.getPersonality()} to scale loop delays by the
     * producer-side humanizer profile. That RPC was dropped in slice 3 —
     * the humanizer state lives in C++ and isn't exposed to hosts yet. Add
     * a snapshot/RPC bridge in a follow-up slice if scripts need this back.
     */
    int adjustDelay(int baseDelay, GameAPI gameAPI) {
        return baseDelay;
    }

    private void notifyError(Phase phase, Throwable error) {
        LastCrash crash = new LastCrash(phase, profiler.getLoopCount(), Instant.now(), error);
        healthRef.updateAndGet(h -> h.withCrash(crash));
        publishState(STATE_CRASHED, phase + ": " + (error != null ? error.getMessage() : "?"));
        ScriptRun run = currentRun;
        if (run != null && error != null) {
            run.crash(CrashPhase.of(phase), crash.iteration(), error);
        }
        ErrorHandler handler = this.errorHandler;
        if (handler != null) {
            try {
                handler.onError(crash);
            } catch (Exception e) {
                log.error("Error handler itself threw for {}/{}: {}",
                        getScriptName(), phase, e.getMessage());
            }
        }
        try {
            eventSink.accept(new ScriptCrashedEvent(getScriptName(), connectionName, crash));
        } catch (Exception e) {
            log.warn("Event sink threw on ScriptCrashedEvent for {}/{}: {}",
                    getScriptName(), phase, e.getMessage());
        }
    }
}
