package com.botwithus.bot.core.runtime;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.ScriptContext;
import com.botwithus.bot.api.ScriptManifest;
import com.botwithus.bot.core.impl.ScriptManagerImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** A start is logged as one only when it started a run. */
class ScriptStartLogTest {

    private static final int LOOP_DELAY_MS = 50;
    private static final String NAME = "Logged";
    private static final Map<String, Object> CONFIG = Map.of("fish", "trout");

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    // rule-exception: {rule:no-casts} - attaching an appender needs logback's own Logger,
    // which the SLF4J facade cannot express; same exception as UiEventDispatcherTest.
    private final List<Logger> loggers = Stream.of(ScriptManagerImpl.class, ScriptRuntime.class)
            .map(type -> (Logger) LoggerFactory.getLogger(type)).toList();

    private final LoggedScript script = new LoggedScript();
    private ScriptRuntime runtime;
    private ScriptManagerImpl manager;
    private ScriptRunner runner;

    @ScriptManifest(name = NAME, version = "1.0", author = "test")
    private static final class LoggedScript implements BotScript {
        @Override public void onStart(ScriptContext ctx) { }
        @Override public int onLoop() { return LOOP_DELAY_MS; }
        @Override public void onStop() { }
    }

    @BeforeEach
    void setUp() {
        logs.start();
        loggers.forEach(logger -> {
            logger.setLevel(Level.INFO);
            logger.addAppender(logs);
        });
        runtime = new ScriptRuntime(mock(ScriptContext.class));
        manager = new ScriptManagerImpl(runtime);
        runner = runtime.registerScript(script);
    }

    @AfterEach
    void tearDown() {
        manager.shutdown();
        runtime.stopAll();
        loggers.forEach(logger -> {
            logger.detachAppender(logs);
            logger.setLevel(null);
        });
    }

    // ── Nothing started ────────────────────────────────────────────────────────

    @Test
    void start_refused_isNotLoggedAsStarted() {
        runner.livenessState().markRevoked();

        assertTrue(manager.start(NAME));

        assertNothingStarted();
    }

    @Test
    void startWithConfig_refused_isNotLoggedAsStarted() {
        runner.livenessState().markRevoked();

        assertTrue(manager.start(NAME, CONFIG));

        assertNothingStarted();
    }

    @Test
    void restart_refused_isNotLoggedAsRestarted() {
        runner.livenessState().markRevoked();

        assertTrue(manager.restart(NAME));

        assertNothingStarted();
    }

    @Test
    void startScript_refused_isNotLoggedAsStarted() {
        runner.livenessState().markRevoked();

        runtime.startScript(script);

        assertNothingStarted();
    }

    @Test
    void startScript_alreadyRunning_isLoggedOnce() {
        runtime.startScript(script);
        runtime.startScript(script);

        assertEquals(List.of("Started script: Logged"), startLines());
    }

    // ── A run that is over before the start is logged ──────────────────────────

    @Test
    void start_runAlreadyOver_isLogged() {
        // The armer is the last thing a start calls, so each run is over before its start returns.
        runner.setWatchdogArmer(() -> {
            runner.stop();
            assertTrue(runner.awaitStop(ScriptWaits.LIMIT_MS));
        });

        assertTrue(manager.start(NAME));
        assertTrue(manager.start(NAME, CONFIG));
        assertTrue(manager.restart(NAME));
        runtime.startScript(script);

        assertFalse(runner.isRunning());
        assertEquals(List.of("Started: Logged", "Started: Logged with 1 config values",
                "Restarted: Logged", "Started script: Logged"), startLines());
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    private void assertNothingStarted() {
        assertFalse(runner.isRunning());
        assertEquals(List.of(), startLines());
    }

    private List<String> startLines() {
        return logs.list.stream()
                .map(ILoggingEvent::getFormattedMessage)
                .filter(line -> line.startsWith("Started") || line.startsWith("Restarted"))
                .toList();
    }
}
