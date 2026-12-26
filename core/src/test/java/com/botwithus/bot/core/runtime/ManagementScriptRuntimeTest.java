package com.botwithus.bot.core.runtime;

import com.botwithus.bot.api.ScriptManifest;
import com.botwithus.bot.api.config.ConfigField;
import com.botwithus.bot.api.runtime.Liveness;
import com.botwithus.bot.api.config.ScriptConfig;
import com.botwithus.bot.api.script.ManagementContext;
import com.botwithus.bot.api.script.ManagementScript;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ManagementScriptRuntimeTest {

    private ManagementContext ctx;
    private ManagementScriptRuntime runtime;

    @ScriptManifest(name = "AlphaScript", version = "1.0", author = "test")
    static class AlphaScript implements ManagementScript {
        @Override public void onStart(ManagementContext ctx) {}
        @Override public int onLoop() { return 100; }
        @Override public void onStop() {}
    }

    @ScriptManifest(name = "BetaScript", version = "2.0", author = "test")
    static class BetaScript implements ManagementScript {
        @Override public void onStart(ManagementContext ctx) {}
        @Override public int onLoop() { return 100; }
        @Override public void onStop() {}
    }

    /**
     * Gives itself normal priority: {@code stopAll} keeps a script that has not ended within
     * two seconds, and on a busy PC a thread at script priority may get no CPU for that long.
     */
    private static final class Prompt implements ManagementScript {
        private final CountDownLatch inLoop = new CountDownLatch(1);

        @Override public void onStart(ManagementContext ctx) {
            Thread.currentThread().setPriority(Thread.NORM_PRIORITY);
        }
        @Override public int onLoop() {
            inLoop.countDown();
            return 100;
        }
        @Override public void onStop() {}
    }

    @BeforeAll
    static void loadRunner() {
        ScriptWaits.loadManagementRunner();
    }

    @BeforeEach
    void setUp() {
        ctx = mock(ManagementContext.class);
        runtime = new ManagementScriptRuntime(ctx);
    }

    @Nested
    class Registration {

        @Test
        void registerScriptAddsRunner() {
            ManagementScriptRunner runner = runtime.registerScript(new AlphaScript());
            assertNotNull(runner);
            assertEquals(1, runtime.getRunners().size());
            assertFalse(runner.isRunning());
        }

        @Test
        void registerMultipleScripts() {
            runtime.registerScript(new AlphaScript());
            runtime.registerScript(new BetaScript());
            assertEquals(2, runtime.getRunners().size());
        }

        @Test
        void getRunnersReturnsDefensiveCopy() {
            runtime.registerScript(new AlphaScript());
            List<ManagementScriptRunner> runners = runtime.getRunners();
            assertEquals(1, runners.size());
            assertThrows(UnsupportedOperationException.class, () -> runners.add(null));
        }
    }

    @Nested
    class FindRunner {

        @Test
        void findsByName() {
            runtime.registerScript(new AlphaScript());
            assertNotNull(runtime.findRunner("AlphaScript"));
        }

        @Test
        void findIsCaseInsensitive() {
            runtime.registerScript(new AlphaScript());
            assertNotNull(runtime.findRunner("alphascript"));
            assertNotNull(runtime.findRunner("ALPHASCRIPT"));
        }

        @Test
        void returnsNullForUnknown() {
            assertNull(runtime.findRunner("NonExistent"));
        }
    }

    @Nested
    class StartStop {

        @Test
        void startScriptRegistersAndStarts() throws Exception {
            runtime.startScript(new AlphaScript());
            assertEquals(1, runtime.getRunners().size());
            assertTrue(runtime.getRunners().get(0).isRunning());

            runtime.stopAll();
            Thread.sleep(100);
        }

        @Test
        void stopScriptByName() throws Exception {
            runtime.startScript(new AlphaScript());
            assertTrue(runtime.stopScript("AlphaScript"));
            Thread.sleep(100);
            assertFalse(runtime.getRunners().get(0).isRunning());
        }

        @Test
        void stopScriptReturnsFalseForUnknown() {
            assertFalse(runtime.stopScript("NonExistent"));
        }

        @Test
        void stopScriptReturnsFalseIfNotRunning() {
            runtime.registerScript(new AlphaScript());
            assertFalse(runtime.stopScript("AlphaScript"));
        }

        @Test
        void stopAllClearsRunners() throws Exception {
            Prompt first = new Prompt();
            Prompt second = new Prompt();
            runtime.startScript(first);
            runtime.startScript(second);
            assertEquals(2, runtime.getRunners().size());
            assertTrue(first.inLoop.await(ScriptWaits.LIMIT_MS, TimeUnit.MILLISECONDS));
            assertTrue(second.inLoop.await(ScriptWaits.LIMIT_MS, TimeUnit.MILLISECONDS));

            runtime.stopAll();
            assertEquals(0, runtime.getRunners().size());
        }
    }

    @Nested
    class RemoveScript {

        @Test
        void removeStoppedScript() {
            runtime.registerScript(new AlphaScript());
            assertTrue(runtime.removeScript("AlphaScript"));
            assertEquals(0, runtime.getRunners().size());
        }

        @Test
        void cannotRemoveRunningScript() throws Exception {
            runtime.startScript(new AlphaScript());
            assertFalse(runtime.removeScript("AlphaScript"));
            assertEquals(1, runtime.getRunners().size());

            runtime.stopAll();
            Thread.sleep(100);
        }

        @Test
        void removeNonExistentReturnsFalse() {
            assertFalse(runtime.removeScript("NonExistent"));
        }
    }

    @Nested
    class StateChangeCallback {

        @Test
        void startScriptFiresCallback() throws Exception {
            AtomicInteger callCount = new AtomicInteger(0);
            runtime.setOnStateChange(callCount::incrementAndGet);

            runtime.startScript(new AlphaScript());
            assertEquals(1, callCount.get());

            runtime.stopAll();
            Thread.sleep(100);
        }

        @Test
        void stopScriptFiresCallback() throws Exception {
            AtomicInteger callCount = new AtomicInteger(0);
            runtime.startScript(new AlphaScript());

            runtime.setOnStateChange(callCount::incrementAndGet);
            runtime.stopScript("AlphaScript");
            assertEquals(1, callCount.get());

            Thread.sleep(100);
        }

        @Test
        void stopAllFiresCallback() throws Exception {
            AtomicInteger callCount = new AtomicInteger(0);
            runtime.startScript(new AlphaScript());

            runtime.setOnStateChange(callCount::incrementAndGet);
            runtime.stopAll();
            assertEquals(1, callCount.get());

            Thread.sleep(100);
        }

        @Test
        void noCallbackDoesNotThrow() {
            assertDoesNotThrow(() -> runtime.startScript(new AlphaScript()));
            runtime.stopAll();
        }

        @Test
        void callbackExceptionSwallowed() throws Exception {
            runtime.setOnStateChange(() -> { throw new RuntimeException("boom"); });
            assertDoesNotThrow(() -> runtime.startScript(new AlphaScript()));

            runtime.stopAll();
            Thread.sleep(100);
        }
    }

    @Nested
    class StallThreshold {

        private static final long SHORT_STALL_MS = 20_000L;
        private static final long PAST_MS = 500L;

        /** Parks inside one onLoop until the test releases it. */
        @ScriptManifest(name = "Parked", version = "1.0", author = "test")
        final class Parked implements ManagementScript {
            private final CountDownLatch inLoop = new CountDownLatch(1);
            private final CountDownLatch release = new CountDownLatch(1);

            @Override public void onStart(ManagementContext ctx) {}
            @Override public int onLoop() {
                inLoop.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return -1;
            }
            @Override public void onStop() {}
        }

        @Test
        void configuredThresholdFlagsALongLoop() throws Exception {
            AtomicLong threshold = new AtomicLong(SHORT_STALL_MS * 3);
            runtime.setStallThreshold(threshold::get);
            Parked script = new Parked();
            runtime.startScript(script);
            try {
                assertTrue(script.inLoop.await(ScriptWaits.LIMIT_MS, TimeUnit.MILLISECONDS));
                ManagementScriptRunner runner = runtime.findRunner("Parked");
                long looping = System.nanoTime();

                runtime.sweep(looping + TimeUnit.MILLISECONDS.toNanos(SHORT_STALL_MS + PAST_MS));
                assertEquals(Liveness.LIVE, runner.liveness());

                threshold.set(SHORT_STALL_MS);
                runtime.sweep(looping + TimeUnit.MILLISECONDS.toNanos(SHORT_STALL_MS + PAST_MS));
                assertEquals(Liveness.STALLED, runner.liveness());
            } finally {
                script.release.countDown();
                runtime.stopAll();
            }
        }
    }

    @Nested
    class ContextPerScript {

        @Test
        void eachRunner_isStartedWithTheContextBuiltForItsName() throws Exception {
            ManagementContext alphaContext = mock(ManagementContext.class);
            ManagementContext betaContext = mock(ManagementContext.class);
            List<String> askedFor = new CopyOnWriteArrayList<>();
            runtime.setContextFactory(name -> {
                askedFor.add(name);
                return name.equals("AlphaScript") ? alphaContext : betaContext;
            });
            AtomicReference<ManagementContext> alphaSaw = new AtomicReference<>();
            CountDownLatch started = new CountDownLatch(1);
            ManagementScript alpha = new Capturing(alphaSaw, started);

            runtime.registerScript(new BetaScript());
            ManagementScriptRunner runner = runtime.registerScript(alpha);
            runner.start();

            assertTrue(started.await(ScriptWaits.LIMIT_MS, TimeUnit.MILLISECONDS));
            assertAll(
                    () -> assertEquals(List.of("BetaScript", "AlphaScript"), askedFor),
                    () -> assertSame(alphaContext, alphaSaw.get()));
            runtime.stopAll();
        }

        @Test
        void withNoFactory_everyRunnerGetsTheRuntimesContext() throws Exception {
            AtomicReference<ManagementContext> saw = new AtomicReference<>();
            CountDownLatch started = new CountDownLatch(1);
            runtime.registerScript(new Capturing(saw, started)).start();

            assertTrue(started.await(ScriptWaits.LIMIT_MS, TimeUnit.MILLISECONDS));
            assertSame(ctx, saw.get());
            runtime.stopAll();
        }
    }

    @ScriptManifest(name = "AlphaScript", version = "1.0", author = "test")
    static final class Capturing implements ManagementScript {
        private final AtomicReference<ManagementContext> saw;
        private final CountDownLatch started;

        Capturing(AtomicReference<ManagementContext> saw, CountDownLatch started) {
            this.saw = saw;
            this.started = started;
        }

        @Override
        public void onStart(ManagementContext context) {
            saw.set(context);
            started.countDown();
        }

        @Override
        public int onLoop() {
            return -1;
        }

        @Override
        public void onStop() {
        }
    }
}
