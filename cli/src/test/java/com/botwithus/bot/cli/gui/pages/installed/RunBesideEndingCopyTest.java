package com.botwithus.bot.cli.gui.pages.installed;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.cli.AutoStartManager;
import com.botwithus.bot.cli.CliContext;
import com.botwithus.bot.cli.Connection;
import com.botwithus.bot.cli.FakeAgent;
import com.botwithus.bot.cli.HeldScript;
import com.botwithus.bot.cli.TestContexts;
import com.botwithus.bot.cli.groups.StartWhenBackDrain;
import com.botwithus.bot.cli.groups.StartWhenBackQueue;
import com.botwithus.bot.cli.settings.HostSettings;
import com.botwithus.bot.core.config.ScriptProfileStore;
import com.botwithus.bot.core.runtime.ScriptRunner;
import com.botwithus.bot.core.runtime.ScriptRuntime;
import com.botwithus.bot.core.sdn.InstalledScriptsLedger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

/**
 * A stop-all gave up waiting for a script whose run has still not ended. Whatever would load
 * a new copy must not do so yet: it would run beside the old one, and be barred from the
 * game with it if that is cut off. Once the run has ended, a new copy is loaded and started.
 */
@Timeout(value = 5, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class RunBesideEndingCopyTest {

    private static final String PIPE = "BotWithUs_5005";
    private static final String ACCOUNT = "0123456789abcdef0123456789abcdef";
    private static final String DISPLAY_NAME = "Oakheart";
    private static final String STILL_ENDING = "its last run has not ended yet. Try again in a moment.";
    private static final int IN_GAME = 30;
    private static final long LIMIT_MS = 120_000;

    @TempDir
    Path dir;

    private final ByteArrayOutputStream output = new ByteArrayOutputStream();
    private final List<HeldScript> copies = new ArrayList<>();
    private final ScriptRuntime runtime = TestContexts.runtime(PIPE);
    private final HeldScript first = new HeldScript();
    private CliContext ctx;
    private Connection client;
    private HostSettings settings;
    private ScriptRunner old;

    @BeforeEach
    void aStopAllGivesUpOnTheFirstCopy() throws Exception {
        ctx = spy(TestContexts.inDirInLine(dir, new PrintStream(output, true, StandardCharsets.UTF_8)));
        doAnswer(ignored -> freshCopy()).when(ctx).loadScripts();
        doAnswer(ignored -> List.of()).when(ctx).loadBlueprints();
        client = new FakeAgent().reply(FakeAgent.GET_ACCOUNT_INFO,
                FakeAgent.accountInfo(DISPLAY_NAME, DISPLAY_NAME, ACCOUNT, IN_GAME, true)).world(1)
                .connection(PIPE, runtime);
        TestContexts.register(ctx, client);
        ctx.getStatusTracker().refresh(client);
        settings = HostSettings.open(dir.resolve("settings"));
        old = first.restartedOn(runtime);
        runtime.stopAll();
        assertEquals(List.of(old), runtime.getQuarantined());
        assertTrue(old.isThreadAlive());
    }

    @AfterEach
    void endEveryRun() {
        first.letGo();
        copies.forEach(HeldScript::letGo);
        runtime.stopAll();
        TestContexts.flush(ctx);
        settings.close();
    }

    private List<BotScript> freshCopy() {
        HeldScript copy = new HeldScript();
        copy.letGo();
        copies.add(copy);
        return List.of(copy);
    }

    private void runOnTheInstalledPage() {
        new LiveInstalledModel(new LiveInstalledModel.Deps(ctx, new InstalledScriptsLedger(dir, Clock.systemUTC()),
                Optional::empty, request -> { }, Runnable::run, folder -> { }, Clock.systemUTC(), dir, "scripts/",
                Duration.ZERO)).run(HeldScript.NAME, PIPE);
    }

    private void autoStart() {
        ScriptProfileStore profiles = new ScriptProfileStore(dir.resolve("home"));
        profiles.setAccountScripts(ACCOUNT, List.of(HeldScript.NAME));
        new AutoStartManager(ctx, profiles, settings, prefix -> List.of())
                .onConnectionEstablished(client, DISPLAY_NAME);
    }

    private StartWhenBackQueue queued() {
        StartWhenBackQueue queue = new StartWhenBackQueue(dir.resolve(StartWhenBackQueue.FILE_NAME));
        queue.enqueue(ACCOUNT, HeldScript.NAME, Instant.EPOCH);
        return queue;
    }

    private void drain(StartWhenBackQueue queue) {
        new StartWhenBackDrain(queue, pipe -> Optional.of(runtime), this::freshCopy, Runnable::run,
                line -> ctx.out().println(line)).drain(PIPE, ACCOUNT);
    }

    private String said() {
        return output.toString(StandardCharsets.UTF_8).strip();
    }

    private void endOldRun() {
        first.letGo();
        assertTrue(old.awaitStop(LIMIT_MS));
    }

    private void assertNothingRunsBesideTheOldCopy() {
        assertAll(
                () -> assertTrue(old.isThreadAlive()),
                () -> assertEquals(List.of(old), runtime.getRunners()),
                () -> assertFalse(old.isStartWaiting()));
    }

    private void assertOnlyANewCopyRuns() {
        assertAll(
                () -> assertFalse(old.isRunning()),
                () -> assertTrue(runtime.findRunner(HeldScript.NAME).isRunning()));
    }

    @Test
    void runOnTheInstalledPage_startsACopyOnlyOnceTheOldRunEnded() {
        runOnTheInstalledPage();
        assertNothingRunsBesideTheOldCopy();
        assertEquals("Can't start " + HeldScript.NAME + " on " + PIPE + ": " + STILL_ENDING, said());

        endOldRun();
        runOnTheInstalledPage();
        assertOnlyANewCopyRuns();
    }

    @Test
    void autoStart_startsACopyOnlyOnceTheOldRunEnded() {
        autoStart();
        assertNothingRunsBesideTheOldCopy();
        assertEquals("[AutoStart] Can't start " + HeldScript.NAME + ": " + STILL_ENDING, said());

        endOldRun();
        autoStart();
        assertOnlyANewCopyRuns();
    }

    @Test
    void aQueuedStart_staysQueued_untilTheOldRunEnded() {
        StartWhenBackQueue queue = queued();
        drain(queue);
        assertNothingRunsBesideTheOldCopy();
        assertEquals(1, queue.all().size());
        assertEquals("[StartWhenBack] Still waiting to start " + HeldScript.NAME + " on " + PIPE
                + ": its last run has not ended yet.", said());

        endOldRun();
        drain(queue);
        assertOnlyANewCopyRuns();
        assertTrue(queue.all().isEmpty());
    }
}
