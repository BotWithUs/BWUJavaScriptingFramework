package com.botwithus.bot.core.runtime;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.ScriptContext;
import com.botwithus.bot.api.ScriptManifest;
import com.botwithus.bot.api.config.ConfigField;
import com.botwithus.bot.api.config.ScriptConfig;
import com.botwithus.bot.core.runlog.AgentIdentity;
import com.botwithus.bot.core.runlog.AgentInfoProbe;
import com.botwithus.bot.core.runlog.HostIdentity;
import com.botwithus.bot.core.runlog.KnownNames;
import com.botwithus.bot.core.runlog.RunLogs;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * A run that opens while {@code rpc.agent_info} is still on its way, which is
 * what "Resume after restart" does: the script starts the moment the client
 * connects. The header waits for the answer, but never past
 * {@link AgentInfoProbe#HEADER_WAIT}.
 */
class ScriptRunnerAgentIdentityTest {

    private static final String SENTINEL = "deadb51d000000000000000000000001";
    private static final String CONNECTION = "conn";
    private static final long ANSWER_DELAY_MS = 200;
    /** For a wait whose length is not what is being tested. */
    private static final Duration PATIENT = Duration.ofMillis(ScriptWaits.LIMIT_MS);
    /** Scheduling slack on top of the bound, for a thread at normal priority. */
    private static final long SLACK_MS = 1_000;
    /** How far under the bound a wait may finish: timer granularity, not a lower bound on the wait. */
    private static final long EARLY_MS = 100;

    @TempDir
    Path root;

    private RunLogs logs;
    /** Released when the run asks for the agent's identity, which is where it waits. */
    private final CountDownLatch asked = new CountDownLatch(1);
    private volatile Instant askedAt;

    @BeforeAll
    static void loadRunner() {
        ScriptWaits.loadScriptRunner();
    }

    @BeforeEach
    void setUp() {
        logs = new RunLogs(root, HostIdentity.current(ScriptRunner.class), Clock.systemUTC());
    }

    @ScriptManifest(name = "Quick Script")
    static final class QuickScript implements BotScript {
        @Override public void onStart(ScriptContext ctx) {}
        @Override public int onLoop() { return -1; }
        @Override public void onStop() {}
        @Override public List<ConfigField> getConfigFields() { return List.of(); }
        @Override public void onConfigUpdate(ScriptConfig config) {}
    }

    @Test
    void anAnswer200msAway_isWaitedFor_andTheHeaderCarriesIt() throws Exception {
        String header = runAndReadHeader(() -> AgentInfoProbe.start(() -> {
            await(asked);
            sleep(ANSWER_DELAY_MS);
            return Map.of("build_id", SENTINEL, "game_build", "950-1");
        }, PATIENT), PATIENT);

        assertAll(
                () -> assertTrue(AgentInfoProbe.HEADER_WAIT.toMillis() > ANSWER_DELAY_MS, "the real bound covers it"),
                () -> assertTrue(header.contains("\nagent_build: " + SENTINEL + "\n"), header),
                () -> assertTrue(header.contains("\ngame_revision: 950-1\n"), header));
    }

    @Test
    void anAnswerThatNeverComes_isUnknown_andTheRunOpensWithinTheBound() throws Exception {
        CountDownLatch never = new CountDownLatch(1);
        try {
            String header = runAndReadHeader(() -> AgentInfoProbe.start(() -> {
                await(never);
                return Map.of("build_id", SENTINEL, "game_build", "950-1");
            }, Duration.ofMinutes(1)), AgentInfoProbe.HEADER_WAIT);
            Instant startedAt = Instant.parse(field(header, "started_at"));
            long openedAfterMs = Duration.between(askedAt, startedAt).toMillis();
            long boundMs = AgentInfoProbe.HEADER_WAIT.toMillis();
            assertAll(
                    () -> assertTrue(header.contains("\nagent_build: unknown\n"), header),
                    () -> assertTrue(header.contains("\ngame_revision: unknown\n"), header),
                    () -> assertTrue(openedAfterMs <= boundMs + SLACK_MS,
                            "run opened " + openedAfterMs + " ms after it asked, bound " + boundMs),
                    () -> assertTrue(openedAfterMs >= boundMs - EARLY_MS,
                            "run opened after " + openedAfterMs + " ms: it did not wait at all"));
        } finally {
            never.countDown();
        }
    }

    /** Starts the probe and the run back to back, as a client that connects and resumes its scripts does. */
    private String runAndReadHeader(Supplier<AgentInfoProbe.Pending> probe, Duration bound) throws Exception {
        ScriptRunner runner = new ScriptRunner(new QuickScript(), mock(ScriptContext.class),
                n -> { }, () -> { }, e -> { });
        runner.setConnectionName(CONNECTION);
        Supplier<AgentIdentity> answer = probe.get().waitingAtMost(bound);
        runner.setRunLogging(() -> new RunLogging(logs, () -> KnownNames.NONE, 1, () -> ask(answer)));
        long waitsBefore = waitsOfThisThread();
        runner.start();
        assertEquals(waitsBefore, waitsOfThisThread(), "start() must hand off to the script thread, not wait");
        assertTrue(runner.awaitStop(ScriptWaits.LIMIT_MS), "runner did not stop");
        Path file = logs.currentOrLastLog(CONNECTION, "Quick Script").orElseThrow();
        String text = Files.readString(file);
        return text.substring(0, text.indexOf("\n---\n") + 1);
    }

    /**
     * Runs on the script thread. Timed from here and at normal priority, so what is measured is
     * the header's own wait and not how long a low-priority thread went without CPU.
     */
    private AgentIdentity ask(Supplier<AgentIdentity> answer) {
        Thread.currentThread().setPriority(Thread.NORM_PRIORITY);
        askedAt = Instant.now();
        asked.countDown();
        return answer.get();
    }

    /** How often this thread has waited or slept. Unlike a time, it does not grow while the PC is busy. */
    private static long waitsOfThisThread() {
        return ManagementFactory.getThreadMXBean().getThreadInfo(Thread.currentThread().threadId()).getWaitedCount();
    }

    private static String field(String header, String key) {
        return header.lines().filter(l -> l.startsWith(key + ": ")).findFirst().orElseThrow()
                .substring(key.length() + 2);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
