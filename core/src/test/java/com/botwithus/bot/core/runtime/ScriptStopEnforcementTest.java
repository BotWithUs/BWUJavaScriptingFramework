package com.botwithus.bot.core.runtime;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.GameAPI;
import com.botwithus.bot.api.Navigation;
import com.botwithus.bot.api.ScriptContext;
import com.botwithus.bot.api.ScriptManifest;
import com.botwithus.bot.api.domain.KeyboardAPI;
import com.botwithus.bot.api.runtime.Liveness;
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

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Covers what happens when a script refuses to stop.
 *
 * <p>The escalation tests drive {@link ScriptRuntime#sweep(long)} with synthetic
 * timestamps rather than sleeping through the real grace windows, so they are
 * deterministic and fast.</p>
 */
class ScriptStopEnforcementTest {

    /** Channel used by the ISC teardown test; nothing else subscribes to it. */
    private static final String ISC_CHANNEL = "test.isc.teardown";

    /**
     * Script threads run below normal priority, so on a PC whose cores are all busy
     * they get a turn only every few seconds. A script that takes longer is stuck, or the
     * PC is busier than any this was measured on.
     */
    private static final long SCRIPT_WAIT_MS = 120_000;

    /**
     * Loads the classes a script run needs at normal priority, which can take minutes on
     * a starved script thread. Proves nothing by itself: every test starts its own.
     * Timed, because this script never ends by itself if {@code run()} starts looping.
     */
    @BeforeAll
    @Timeout(120)
    static void loadRunnerClasses() {
        ScriptRuntime runtime = new ScriptRuntime(new ScriptContextImpl(
                mock(GameAPI.class), new EventBusImpl(), new MessageBusImpl())
                .withVoiceInput(countingListens(new AtomicInteger())));
        runtime.registerScript(listenOnStart(new CountDownLatch(1))).run();
    }

    /**
     * A script that ignores both the running flag and interruption — the exact
     * shape the watchdog exists for.
     *
     * <p>{@link #awaitInLoop()} matters: {@code runLoop} re-checks the running
     * flag at the top of each iteration, so a stop that lands before the thread
     * has entered {@code onLoop} exits cleanly and proves nothing. Tests must
     * wait for the script to actually be spinning before asking it to stop.</p>
     */
    @ScriptManifest(name = "Spinner", version = "1.0", author = "test",
            description = "ignores stop requests")
    private static final class Spinner implements BotScript {
        private final CountDownLatch inLoop = new CountDownLatch(1);
        private final AtomicBoolean release = new AtomicBoolean(false);
        /** The per-run context, kept so a test can drive this script's stopSelf(). */
        private volatile ScriptContext context;

        @Override public void onStart(ScriptContext ctx) {
            this.context = ctx;
        }

        @Override public int onLoop() {
            inLoop.countDown();
            while (!release.get()) {
                Thread.onSpinWait();
            }
            return -1;
        }

        @Override public void onStop() {}

        void awaitInLoop() throws InterruptedException {
            assertTrue(inLoop.await(SCRIPT_WAIT_MS, TimeUnit.MILLISECONDS), "script never entered onLoop()");
        }

        void release() {
            release.set(true);
        }

        void stopSelf() {
            context.stopSelf();
        }
    }

    /** Every spinner started by a test, released in teardown so none outlive it. */
    private final List<Spinner> spinners = new ArrayList<>();

    private Spinner newSpinner() {
        Spinner spinner = new Spinner();
        spinners.add(spinner);
        return spinner;
    }

    @AfterEach
    void releaseSpinners() {
        spinners.forEach(Spinner::release);
    }

    private ScriptContext mockContext() {
        ScriptContext ctx = mock(ScriptContext.class);
        when(ctx.getNavigation()).thenReturn(mock(Navigation.class));
        return ctx;
    }

    /** Starts a spinner on a fresh runtime and returns its runner, already looping. */
    private ScriptRunner startSpinner(ScriptRuntime runtime) throws InterruptedException {
        Spinner spinner = newSpinner();
        runtime.startScript(spinner);
        spinner.awaitInLoop();
        return runtime.findRunner("Spinner");
    }

    @Test
    @DisplayName("runaway scripts cannot starve the rest of the host")
    void runawayScriptsDoNotStarveTheHost() throws Exception {
        // The regression test for the headline bug. On virtual threads, enough
        // CPU-bound scripts occupy every carrier in the shared scheduler — they
        // are never preempted — and no other virtual thread in the JVM runs
        // again, including rpc-reader, which wedges RPC for every client. On
        // platform threads the OS preempts them and the host stays responsive.
        int count = Runtime.getRuntime().availableProcessors() + 2;
        List<ScriptRunner> runners = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            Spinner spinner = newSpinner();
            ScriptRunner runner = new ScriptRunner(spinner, mockContext());
            runner.start();
            runners.add(runner);
        }
        // Waited for only once all are started, so on a busy PC the waits overlap.
        for (Spinner spinner : spinners) {
            spinner.awaitInLoop();
        }

        CountDownLatch ranAnyway = new CountDownLatch(1);
        try (ExecutorService vt = Executors.newVirtualThreadPerTaskExecutor()) {
            vt.submit(ranAnyway::countDown);
            assertTrue(ranAnyway.await(10, TimeUnit.SECONDS),
                    "a virtual thread never got scheduled while " + count
                            + " scripts were spinning — script threads are starving the host");
        }

        releaseSpinners();
        for (ScriptRunner runner : runners) {
            runner.stop();
            assertTrue(runner.awaitStop(SCRIPT_WAIT_MS), "released spinner should drain");
        }
    }

    @Test
    @DisplayName("a script that ignores stop escalates STALLED -> REVOKED -> ABANDONED")
    void unstoppableScriptEscalates() throws Exception {
        ScriptRuntime runtime = new ScriptRuntime(mockContext());
        ScriptRunner runner = startSpinner(runtime);

        runner.stop();
        long stopped = System.nanoTime();

        // Probe just past each production threshold rather than at hardcoded
        // times, so retuning a window can't leave this silently testing a
        // boundary that no longer exists.
        runtime.sweep(stopped + justPast(LivenessWatchdog.STOP_STALL_MS));
        assertEquals(Liveness.STALLED, runner.liveness(),
                "past the stop-stall window the runner should be flagged unresponsive");

        runtime.sweep(stopped + justPast(LivenessWatchdog.REVOKE_GRACE_MS));
        assertEquals(Liveness.REVOKED, runner.liveness(),
                "past the revoke grace the runner should lose access to the game");

        runtime.sweep(stopped + justPast(LivenessWatchdog.ABANDON_GRACE_MS));
        assertEquals(Liveness.ABANDONED, runner.liveness(),
                "past the abandon grace the runner should be written off");
    }

    @Test
    @DisplayName("a script still inside a full-length sendKey when it ends is not revoked, and can start again")
    void stopDuringAFullLengthHold_isNotRevoked() throws Exception {
        ScriptGate gate = new ScriptGate();
        ScriptRuntime runtime = new ScriptRuntime(mockContext());
        runtime.setScriptGate(gate);
        ScriptRunner runner = startSpinner(runtime);
        runner.stop();

        sweepAfterStop(runtime, runner, KeyboardAPI.MAX_HOLD_MS);
        assertEquals(Liveness.STALLED, runner.liveness(), "as the key goes up");
        sweepAfterStop(runtime, runner, LivenessWatchdog.REVOKE_GRACE_MS - 1);
        assertEquals(Liveness.STALLED, runner.liveness(), "until the margin is over");
        assertFalse(gate.isRevoked("Spinner"));

        releaseSpinners();
        assertTrue(runner.awaitStop(SCRIPT_WAIT_MS));
        assertTrue(runner.tryStart(), "a script that stopped as asked can start again");
        runner.stop();
    }

    @Test
    @DisplayName("a script that ignores the stop is revoked as the grace ends, and later abandoned")
    void ignoredStop_isRevokedAtTheGraceAndAbandonedLater() throws Exception {
        ScriptGate gate = new ScriptGate();
        ScriptRuntime runtime = new ScriptRuntime(mockContext());
        runtime.setScriptGate(gate);
        ScriptRunner runner = startSpinner(runtime);
        runner.stop();

        sweepAfterStop(runtime, runner, LivenessWatchdog.REVOKE_GRACE_MS);
        assertEquals(Liveness.REVOKED, runner.liveness());
        assertTrue(gate.isRevoked("Spinner"), "it can make no further call");

        sweepAfterStop(runtime, runner, LivenessWatchdog.ABANDON_GRACE_MS - 1);
        assertEquals(Liveness.REVOKED, runner.liveness());
        sweepAfterStop(runtime, runner, LivenessWatchdog.ABANDON_GRACE_MS);
        assertEquals(Liveness.ABANDONED, runner.liveness());
    }

    /** One sweep at which exactly {@code sinceStopMs} have passed since the stop, however busy the PC is. */
    private static void sweepAfterStop(ScriptRuntime runtime, ScriptRunner runner, long sinceStopMs) {
        long now = System.nanoTime();
        long passedMs = runner.livenessState().millisSinceStopRequested(now);
        runtime.sweep(now + TimeUnit.MILLISECONDS.toNanos(sinceStopMs - passedMs));
    }

    /** A threshold far below the default, so a sweep past it proves the setting was used. */
    private static final long SHORT_STALL_MS = 20_000L;

    @Test
    @DisplayName("a long loop is flagged stalled after the configured threshold, read on every sweep")
    void configuredStallThresholdReachesTheWatchdog() throws Exception {
        ScriptRuntime runtime = new ScriptRuntime(mockContext());
        AtomicLong threshold = new AtomicLong(SHORT_STALL_MS * 3);
        runtime.setStallThreshold(threshold::get);
        ScriptRunner runner = startSpinner(runtime);
        long looping = System.nanoTime();

        runtime.sweep(looping + justPast(SHORT_STALL_MS));
        assertEquals(Liveness.LIVE, runner.liveness(), "still under the configured threshold");

        threshold.set(SHORT_STALL_MS);
        runtime.sweep(looping + justPast(SHORT_STALL_MS));
        assertEquals(Liveness.STALLED, runner.liveness(),
                "a threshold changed while the script runs must apply on the next sweep");
    }

    @Test
    @DisplayName("with no threshold set, a loop is flagged stalled only past the default")
    void defaultStallThresholdApplies() throws Exception {
        ScriptRuntime runtime = new ScriptRuntime(mockContext());
        ScriptRunner runner = startSpinner(runtime);
        long looping = System.nanoTime();

        runtime.sweep(looping + justPast(SHORT_STALL_MS));
        assertEquals(Liveness.LIVE, runner.liveness());

        runtime.sweep(looping + justPast(ScriptRuntime.DEFAULT_STALL_AFTER_MS));
        assertEquals(Liveness.STALLED, runner.liveness());
    }

    /** Nanos corresponding to comfortably past a millisecond threshold. */
    private static long justPast(long thresholdMs) {
        return TimeUnit.MILLISECONDS.toNanos(thresholdMs + 500L);
    }

    @Test
    @DisplayName("the watchdog arms when a script is started directly, not only via startScript")
    void watchdogArmsOnDirectRunnerStart() throws Exception {
        // The CLI and the GUI both start scripts by resolving a runner and
        // calling start() on it. Arming the watchdog from the runtime's
        // startScript() only would leave it dead for every user-initiated
        // start, making the whole escalation path inert in normal use.
        ScriptRuntime runtime = new ScriptRuntime(mockContext());
        Spinner spinner = newSpinner();
        ScriptRunner runner = runtime.registerScript(spinner);
        runner.start();
        spinner.awaitInLoop();
        runner.stop();

        assertTrue(hasWatchdogThread(), "no script-watchdog thread after a direct runner start");
        runtime.sweep(System.nanoTime() + justPast(LivenessWatchdog.ABANDON_GRACE_MS));
        assertEquals(Liveness.ABANDONED, runner.liveness());
    }

    private static boolean hasWatchdogThread() {
        return Thread.getAllStackTraces().keySet().stream()
                .anyMatch(t -> t.getName().startsWith("script-watchdog"));
    }

    @Test
    @DisplayName("restarting a script clears the previous run's stop state")
    void restartClearsStopState() throws Exception {
        // A runner is reused across restarts. Leaving the old stop timestamp in
        // place makes the watchdog see a stop from long ago and quarantine the
        // freshly-started thread — and makes isStopRequested() true on its very
        // first loop, so a well-behaved script exits immediately.
        ScriptRuntime runtime = new ScriptRuntime(mockContext());
        ScriptRunner runner = runtime.registerScript(new BotScript() {
            @Override public void onStart(ScriptContext ctx) {}
            @Override public int onLoop() { return 10; }
            @Override public void onStop() {}
        });
        runner.start();
        runner.stop();
        assertTrue(runner.awaitStop(SCRIPT_WAIT_MS));
        assertTrue(runner.isStopRequested());

        runner.start();

        assertFalse(runner.isStopRequested(), "a restarted run must not inherit the old stop");
        runtime.sweep(System.nanoTime() + justPast(LivenessWatchdog.ABANDON_GRACE_MS));
        assertEquals(Liveness.LIVE, runner.liveness(),
                "a healthy restarted script must not be quarantined");
        runner.stop();
        assertTrue(runner.awaitStop(SCRIPT_WAIT_MS));
    }

    @Test
    @DisplayName("a script that stops normally is never escalated")
    void wellBehavedScriptIsNotEscalated() throws Exception {
        ScriptRuntime runtime = new ScriptRuntime(mockContext());
        ScriptRunner runner = runtime.registerScript(new BotScript() {
            @Override public void onStart(ScriptContext ctx) {}
            @Override public int onLoop() { return 10; }
            @Override public void onStop() {}
        });
        runner.start();
        runner.stop();
        assertTrue(runner.awaitStop(SCRIPT_WAIT_MS));

        // Even far past every grace window: the thread drained, so there is
        // nothing to escalate. Guards against the watchdog flagging scripts
        // that did exactly what they were asked.
        runtime.sweep(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(60_000));
        assertEquals(Liveness.LIVE, runner.liveness());
    }

    @Test
    @DisplayName("a runner that won't drain is quarantined, not dropped")
    void undrainableRunnerIsQuarantined() throws Exception {
        ScriptRuntime runtime = new ScriptRuntime(mockContext());
        ScriptRunner runner = startSpinner(runtime);

        runtime.stopAll();

        // Dropping the reference is what used to make a runaway script
        // invisible while it carried on playing the game.
        assertEquals(List.of(runner), runtime.getQuarantined());
        assertTrue(runtime.getRunners().contains(runner),
                "a quarantined zombie must stay visible to the GUI and CLI");
        assertEquals(runner, runtime.findRunner("Spinner"),
                "a quarantined runner must stay addressable");
    }

    @Test
    @DisplayName("a quarantined script cannot be restarted on top of its live thread")
    void abandonedRunnerRefusesToRestart() throws Exception {
        ScriptRuntime runtime = new ScriptRuntime(mockContext());
        ScriptRunner runner = startSpinner(runtime);
        runner.stop();
        runtime.sweep(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(20_000));
        assertEquals(Liveness.ABANDONED, runner.liveness());

        runner.start();

        assertFalse(runner.isRunning(),
                "starting an abandoned runner would put two copies of the script on one client");
    }

    @Test
    @DisplayName("onStop can still block — teardown does not inherit the stop interrupt")
    void teardownRunsWithoutTheInterruptFlag() throws Exception {
        // stop() interrupts the script thread, so without clearing the flag for
        // the duration of teardown every blocking call in cleanup throws
        // InterruptedException immediately — including the join that waits for
        // the walk executor to quiesce, which is the whole point of the join.
        AtomicBoolean onStopCompleted = new AtomicBoolean(false);
        AtomicBoolean interruptSeen = new AtomicBoolean(false);
        CountDownLatch inLoop = new CountDownLatch(1);

        ScriptRunner runner = new ScriptRunner(new BotScript() {
            @Override public void onStart(ScriptContext ctx) {}
            @Override public int onLoop() {
                inLoop.countDown();
                return 50;
            }
            @Override public void onStop() {
                interruptSeen.set(Thread.currentThread().isInterrupted());
                try {
                    Thread.sleep(20);
                    onStopCompleted.set(true);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }, mockContext());
        runner.start();
        assertTrue(inLoop.await(SCRIPT_WAIT_MS, TimeUnit.MILLISECONDS));

        runner.stop();
        assertTrue(runner.awaitStop(SCRIPT_WAIT_MS));

        assertFalse(interruptSeen.get(), "teardown should not run with the interrupt flag set");
        assertTrue(onStopCompleted.get(), "a blocking call in onStop should not be cut short");
    }

    @Test
    @DisplayName("isStopRequested lets a script bail out from inside onLoop")
    void stopSignalIsVisibleToTheScript() throws Exception {
        AtomicBoolean sawStopRequest = new AtomicBoolean(false);
        CountDownLatch inLoop = new CountDownLatch(1);
        // Needs the real context: isStopRequested() is a default method, so a
        // mock would answer false forever and the script would never exit.
        ScriptRuntime runtime = new ScriptRuntime(new ScriptContextImpl(
                mock(GameAPI.class), new EventBusImpl(), new MessageBusImpl()));

        ScriptRunner runner = runtime.registerScript(new BotScript() {
            private ScriptContext ctx;

            @Override public void onStart(ScriptContext context) { this.ctx = context; }
            @Override public int onLoop() {
                inLoop.countDown();
                while (!ctx.isStopRequested()) {
                    Thread.onSpinWait();
                }
                sawStopRequest.set(true);
                return -1;
            }
            @Override public void onStop() {}
        });
        runner.start();
        assertTrue(inLoop.await(SCRIPT_WAIT_MS, TimeUnit.MILLISECONDS));

        runner.stop();

        assertTrue(runner.awaitStop(SCRIPT_WAIT_MS), "script polling isStopRequested should exit cleanly");
        assertTrue(sawStopRequest.get());
        assertEquals(Liveness.LIVE, runner.liveness(), "a clean exit is not an escalation");
    }

    @Test
    @DisplayName("a stopped script stops handling ISC messages")
    void stoppedScriptStopsHandlingIscMessages() throws Exception {
        // The wiring test for the ISC scope. ScopedMessageBusTest drives that class
        // directly; only this proves the runtime installs it and the runner releases
        // it. Nothing else would catch a dropped hook — the scope logs nothing on
        // teardown, so the failure mode is a script that quietly keeps handling
        // messages after Stop.
        MessageBusImpl shared = new MessageBusImpl();
        ScriptRuntime runtime = new ScriptRuntime(new ScriptContextImpl(
                mock(GameAPI.class), new EventBusImpl(), shared));
        AtomicInteger handled = new AtomicInteger();
        CountDownLatch subscribed = new CountDownLatch(1);
        CountDownLatch firstDelivery = new CountDownLatch(1);

        ScriptRunner runner = runtime.registerScript(new BotScript() {
            @Override public void onStart(ScriptContext context) {
                context.getMessageBus().subscribe(ISC_CHANNEL, message -> {
                    handled.incrementAndGet();
                    firstDelivery.countDown();
                });
                subscribed.countDown();
            }
            @Override public int onLoop() { return 10; }
            @Override public void onStop() {}
        });
        runner.start();
        // onStart runs on the script's own thread, so publishing before it has
        // subscribed would prove nothing.
        assertTrue(subscribed.await(SCRIPT_WAIT_MS, TimeUnit.MILLISECONDS), "onStart never ran");
        shared.publish(ISC_CHANNEL, "someone-else", "while-running");
        assertTrue(firstDelivery.await(5, TimeUnit.SECONDS),
                "a running script must receive ISC messages");

        runner.stop();
        assertTrue(runner.awaitStop(SCRIPT_WAIT_MS));

        assertEquals(0, shared.getSubscriptionInfo().getOrDefault(ISC_CHANNEL, 0),
                "stopping the script must take its handler off the shared bus");
        // Deterministic given the assertion above: with no handlers left, publish
        // returns without dispatching, so there is no race to wait out.
        int afterStop = handled.get();
        shared.publish(ISC_CHANNEL, "someone-else", "after-stop");
        assertEquals(afterStop, handled.get(), "a stopped script's handler must not fire");
    }

    @Test
    @DisplayName("a stopped script's voice sessions are closed")
    void stoppedScriptHasItsVoiceSessionsClosed() throws Exception {
        // The wiring test for the voice scope, as the ISC test above is for the
        // message bus: ScopedVoiceInputTest drives the class, only this proves the
        // runtime installs it and the runner releases it on stop.
        AtomicInteger closed = new AtomicInteger();
        VoiceInput host = new VoiceInput() {
            @Override public boolean available() { return true; }
            @Override public VoiceSession listen(List<String> phrases, Consumer<Heard> onHeard) {
                return closed::incrementAndGet;
            }
        };
        ScriptRuntime runtime = new ScriptRuntime(new ScriptContextImpl(
                mock(GameAPI.class), new EventBusImpl(), new MessageBusImpl()).withVoiceInput(host));
        CountDownLatch listening = new CountDownLatch(1);
        BotScript script = listenOnStart(listening);
        VoiceConsentStore store = VoiceConsentStore.inMemory();
        store.save(new StoredConsent(ScriptIdentity.of(script.getClass(), "listener").key(), "listener",
                MicrophoneDecision.ALLOWED));
        runtime.setVoiceGate(new VoiceConsent(store));

        ScriptRunner runner = runtime.registerScript(script);
        runner.start();
        assertTrue(listening.await(SCRIPT_WAIT_MS, TimeUnit.MILLISECONDS), "onStart never ran");
        assertEquals(0, closed.get(), "a running script's session must stay open");

        runner.stop();
        assertTrue(runner.awaitStop(SCRIPT_WAIT_MS));

        assertEquals(1, closed.get(), "stopping the script must close the session it left open");
    }

    @Test
    @DisplayName("a runtime with no voice gate installed never opens the microphone")
    void defaultVoiceGateRefusesEveryScript() throws Exception {
        // Requirement: consent is enforced in core, so a host that wires no prompt and no
        // gate cannot leak. Nothing below calls setVoiceGate.
        AtomicInteger listens = new AtomicInteger();
        VoiceInput host = countingListens(listens);
        ScriptRuntime runtime = new ScriptRuntime(new ScriptContextImpl(
                mock(GameAPI.class), new EventBusImpl(), new MessageBusImpl()).withVoiceInput(host));
        CountDownLatch listening = new CountDownLatch(1);

        ScriptRunner runner = runtime.registerScript(listenOnStart(listening));
        runner.start();
        assertTrue(listening.await(SCRIPT_WAIT_MS, TimeUnit.MILLISECONDS), "onStart never ran");
        runner.stop();
        assertTrue(runner.awaitStop(SCRIPT_WAIT_MS));

        assertEquals(0, listens.get(), "the host's voice input must not be reached without consent");
    }

    @Test
    @DisplayName("a script's first listen waits for the user, without blocking the script")
    void firstListenAsksAndDoesNotBlock() throws Exception {
        AtomicInteger listens = new AtomicInteger();
        ScriptRuntime runtime = new ScriptRuntime(new ScriptContextImpl(
                mock(GameAPI.class), new EventBusImpl(), new MessageBusImpl())
                .withVoiceInput(countingListens(listens)));
        VoiceConsent consent = new VoiceConsent(VoiceConsentStore.inMemory());
        consent.attachPrompt();
        runtime.setVoiceGate(consent);
        CountDownLatch listening = new CountDownLatch(1);

        ScriptRunner runner = runtime.registerScript(listenOnStart(listening));
        runner.start();
        assertTrue(listening.await(SCRIPT_WAIT_MS, TimeUnit.MILLISECONDS), "listen blocked the script's onStart");
        assertEquals(0, listens.get(), "nothing is heard before the user answers");

        ConsentRequest asked = consent.current().orElseThrow();
        assertTrue(asked.scriptKey().startsWith(ScriptIdentity.UNNAMED_MODULE + "/"), asked.scriptKey());
        assertTrue(consent.answer(asked, ConsentAnswer.ALLOW));
        assertEquals(1, listens.get(), "Allow starts the session the script is holding");

        runner.stop();
        assertTrue(runner.awaitStop(SCRIPT_WAIT_MS));
    }

    @Test
    @DisplayName("a script's identity is its module and class")
    void scriptIdentityIsModuleAndClass() {
        assertEquals(ScriptIdentity.UNNAMED_MODULE + "/" + ScriptStopEnforcementTest.class.getName(),
                ScriptIdentity.of(ScriptStopEnforcementTest.class, "shown").key());
        assertEquals("java.base/java.lang.String", ScriptIdentity.of(String.class, "shown").key());
    }

    private static VoiceInput countingListens(AtomicInteger listens) {
        return new VoiceInput() {
            @Override public boolean available() { return true; }
            @Override public VoiceSession listen(List<String> phrases, Consumer<Heard> onHeard) {
                listens.incrementAndGet();
                return () -> { };
            }
        };
    }

    private static BotScript listenOnStart(CountDownLatch listening) {
        return new BotScript() {
            @Override public void onStart(ScriptContext context) {
                context.getVoiceInput().listen(List.of("stop"), heard -> { });
                listening.countDown();
            }
            @Override public int onLoop() { return 10; }
            @Override public void onStop() {}
        };
    }

    @Test
    @DisplayName("a quarantined zombie does not shadow a rebuilt script of the same name")
    void quarantinedRunnerDoesNotShadowAReload() throws Exception {
        // Every reload path is stopAll() then registerScript() per script. A
        // spinner never drains, so it is quarantined rather than dropped — and
        // registerScript is idempotent by name. Matching the zombie there would
        // hand the reload its own zombie back and discard the freshly built
        // instance: the scripter rebuilds, the UI says "reloaded", and the old
        // bytecode carries on running.
        ScriptRuntime runtime = new ScriptRuntime(mockContext());
        ScriptRunner zombie = startSpinner(runtime);

        runtime.stopAll();
        assertEquals(List.of(zombie), runtime.getQuarantined(),
                "sanity: the spinner should have been quarantined, not drained");

        ScriptRunner rebuilt = runtime.registerScript(newSpinner());

        assertNotSame(zombie, rebuilt, "a reload must register the freshly built script");
        assertSame(rebuilt, runtime.findRunner("Spinner"),
                "the fresh runner must be the one every consumer resolves by name");
        assertTrue(runtime.getRunners().contains(zombie),
                "the zombie stays visible for as long as its thread is alive");
    }

    @Test
    @DisplayName("a quarantined zombie's stopSelf() cannot stop its replacement")
    void zombieStopSelfDoesNotStopItsReplacement() throws Exception {
        // stopSelf() resolves its target by name at call time, and a name can
        // outlive the run that held it: a zombie is still executing, can still
        // reach stopSelf(), and by then a reload may have registered a fresh
        // runner under that name. Without an identity check the zombie stops
        // its own replacement.
        //
        // A real ScriptContextImpl, not the shared mock: only the real one gets
        // a per-script stop callback wired, so a mock context would make this
        // pass without testing anything.
        ScriptRuntime runtime = new ScriptRuntime(new ScriptContextImpl(
                mock(GameAPI.class), new EventBusImpl(), new MessageBusImpl()));
        Spinner zombieScript = newSpinner();
        runtime.startScript(zombieScript);
        zombieScript.awaitInLoop();
        runtime.stopAll();
        assertEquals(1, runtime.getQuarantined().size(),
                "sanity: the spinner should have been quarantined, not drained");

        Spinner replacementScript = newSpinner();
        ScriptRunner replacement = runtime.registerScript(replacementScript);
        replacement.start();
        replacementScript.awaitInLoop();

        zombieScript.stopSelf();

        assertFalse(replacement.isStopRequested(),
                "the zombie's stopSelf() must not reach the runner that replaced it");
        assertTrue(replacement.isRunning(), "the replacement must still be running");
    }
}
