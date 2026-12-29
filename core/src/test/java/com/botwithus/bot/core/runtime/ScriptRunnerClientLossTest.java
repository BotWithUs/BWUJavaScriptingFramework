package com.botwithus.bot.core.runtime;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.ScriptContext;
import com.botwithus.bot.api.ScriptManifest;
import com.botwithus.bot.api.event.GameEvent;
import com.botwithus.bot.api.runtime.LastCrash;
import com.botwithus.bot.api.runtime.Phase;
import com.botwithus.bot.core.impl.ScriptManagerImpl;
import com.botwithus.bot.core.pipe.PipeException;
import com.botwithus.bot.core.rpc.RpcException;
import com.botwithus.bot.core.rpc.RpcRemoteException;
import com.botwithus.bot.core.rpc.RpcTimeoutException;
import com.botwithus.bot.core.runlog.HostIdentity;
import com.botwithus.bot.core.runlog.KnownNames;
import com.botwithus.bot.core.runlog.RunLogs;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** A script whose client's pipe closed: it does not start, and a run that ended by it is no crash. */
@Timeout(value = 5, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ScriptRunnerClientLossTest {

    private static final String CONNECTION = "Main";
    private static final String SCRIPT = "Pipe Script";
    private static final long DEADLINE_MS = 10_000;
    private static final PipeLink OPEN = new PipeLink(true, 0);
    private static final PipeLink CLOSED = new PipeLink(false, 0);
    private static final PipeLink REOPENED = new PipeLink(true, 1);

    @TempDir
    Path root;

    private final List<GameEvent> events = new CopyOnWriteArrayList<>();
    private final List<LastCrash> crashes = new CopyOnWriteArrayList<>();
    private final List<ClientLoss> refusals = new CopyOnWriteArrayList<>();
    private volatile PipeLink link = OPEN;
    private volatile boolean hasClientEnded;
    private volatile ClientLoss reason = ClientLoss.CLIENT_CLOSED;
    private RunLogs logs;

    @BeforeAll
    static void loadRunner() {
        ScriptWaits.loadScriptRunner();
    }

    @BeforeEach
    void setUp() {
        logs = new RunLogs(root, HostIdentity.current(ScriptRunner.class), Clock.systemUTC());
    }

    /** What the RPC client throws for a call on a pipe that closed. */
    private static RpcException closedPipe() {
        return new RpcException("RPC call failed: get_varp", new PipeException("the pipe has ended"));
    }

    private static RpcTimeoutException timeout() {
        return new RpcTimeoutException("get_varp", DEADLINE_MS);
    }

    /** Runs one step per hook; a hook without one does nothing, and the loop ends the run. */
    @ScriptManifest(name = SCRIPT)
    private static final class Steps implements BotScript {
        private volatile Runnable onStart = () -> { };
        private volatile Runnable onLoop = () -> { };
        private volatile Runnable onStop = () -> { };

        @Override public void onStart(ScriptContext ctx) { onStart.run(); }
        @Override public int onLoop() {
            onLoop.run();
            return -1;
        }
        @Override public void onStop() { onStop.run(); }
    }

    private final Steps script = new Steps();

    private ScriptRunner runner() {
        ScriptRunner runner = new ScriptRunner(script, mock(ScriptContext.class), n -> { }, () -> { }, events::add);
        runner.setConnectionName(CONNECTION);
        runner.setPipeLink(() -> link);
        runner.setLossReason(() -> reason);
        runner.setClientEnded(() -> hasClientEnded);
        runner.setErrorHandler(crashes::add);
        runner.setRunLogging(() -> new RunLogging(logs, () -> new KnownNames(List.of(), List.of()), 1, null));
        runner.setRunnerListener(new RunnerListener() {
            @Override
            public void startRefused(String connectionName, String scriptName, ClientLoss why) {
                refusals.add(why);
            }
        });
        return runner;
    }

    /** A hook that finds the pipe closed under it and throws {@code error}. */
    private Runnable closingPipe(RuntimeException error) {
        return () -> {
            link = CLOSED;
            throw error;
        };
    }

    private static void runToEnd(ScriptRunner runner) throws InterruptedException {
        assertEquals(new StartOutcome.Started(), runner.requestStart());
        assertTrue(runner.awaitStop(ScriptWaits.LIMIT_MS), "the run did not end");
    }

    private void assertNoCrash(ScriptRunner runner) {
        assertAll(
                () -> assertTrue(runner.health().lastCrash().isEmpty(), "a crash was recorded"),
                () -> assertEquals(0L, runner.health().totalCrashes()),
                () -> assertEquals(List.of(), crashes),
                () -> assertEquals(List.of(), events, "a crash was published"),
                () -> assertTrue(logs.lastCrash(CONNECTION, SCRIPT).isEmpty(), "a report would carry a crash"));
    }

    private String runLog() throws Exception {
        return Files.readString(logs.currentOrLastLog(CONNECTION, SCRIPT).orElseThrow(), StandardCharsets.UTF_8);
    }

    // ── Starting ──────────────────────────────────────────────────────────────

    @Test
    void aStartOnAClosedPipe_isRefused_andTheScriptNeverRuns() {
        List<String> ran = new CopyOnWriteArrayList<>();
        script.onStart = () -> ran.add("onStart");
        link = CLOSED;
        ScriptRunner runner = runner();

        assertEquals(new StartOutcome.ClientDown(ClientLoss.CLIENT_CLOSED), runner.requestStart());

        assertAll(
                () -> assertFalse(runner.tryStart()),
                () -> assertFalse(runner.isRunning()),
                () -> assertEquals(List.of(), ran),
                () -> assertEquals(List.of(ClientLoss.CLIENT_CLOSED, ClientLoss.CLIENT_CLOSED), refusals),
                () -> assertTrue(runner.isCutOff(), "the account's saved list would lose the script"));
        assertNoCrash(runner);
    }

    @Test
    void aRefusalWhileReconnecting_saysThat_andTheScriptStartsOnceThePipeIsBack() throws Exception {
        link = CLOSED;
        reason = ClientLoss.RECONNECTING;
        ScriptRunner runner = runner();
        assertEquals(new StartOutcome.ClientDown(ClientLoss.RECONNECTING), runner.requestStart());

        link = REOPENED;
        runToEnd(runner);

        assertAll(
                () -> assertTrue(runner.clientLoss().isEmpty()),
                () -> assertFalse(runner.isCutOff()));
    }

    @Test
    void aStartIsRefused_onceTheClientsProcessHasEnded_thoughThePipeStillLooksOpen() throws Exception {
        hasClientEnded = true;
        ScriptRunner runner = runner();

        assertEquals(new StartOutcome.ClientDown(ClientLoss.CLIENT_CLOSED), runner.requestStart());
        assertFalse(runner.isRunning());

        hasClientEnded = false;
        runToEnd(runner);
    }

    @Test
    void aStartThatWaitedForThePreviousRun_isRefusedIfThePipeClosedMeanwhile() throws Exception {
        HeldRuns runs = new HeldRuns(false);
        script.onStart = runs::begin;
        script.onLoop = runs::loop;
        ScriptRunner runner = runner();
        runner.start();
        HeldRuns.Run first = runs.awaitLooping(0);
        runner.stop();
        assertEquals(new StartOutcome.Waiting(), runner.requestStart());

        link = CLOSED;
        first.end();

        ScriptWaits.until(() -> !refusals.isEmpty(), "the waiting start was neither made nor refused");
        assertAll(
                () -> assertEquals(1, runs.count()),
                () -> assertFalse(runner.isStartWaiting()),
                () -> assertFalse(runner.isRunning()));
    }

    @Test
    void theScriptManager_saysAStartDidNotHappen() {
        ScriptRuntime runtime = new ScriptRuntime(mock(ScriptContext.class));
        runtime.setPipeLink(() -> CLOSED);
        ScriptRunner runner = runtime.registerScript(script);
        ScriptManagerImpl manager = new ScriptManagerImpl(runtime);

        assertAll(
                () -> assertFalse(manager.start(SCRIPT)),
                () -> assertFalse(manager.start(SCRIPT, Map.of())),
                () -> assertFalse(runner.isRunning()));
    }

    @Test
    void aRunnerNoPipeWasWiredTo_starts() throws Exception {
        ScriptRunner runner = new ScriptRunner(script, mock(ScriptContext.class));

        runToEnd(runner);

        assertTrue(runner.clientLoss().isEmpty());
    }

    // ── Ending ────────────────────────────────────────────────────────────────

    @Test
    void aLoopThatThrowsBecauseThePipeClosed_endsAsClientClosed_notAsACrash() throws Exception {
        script.onLoop = closingPipe(closedPipe());
        ScriptRunner runner = runner();

        runToEnd(runner);

        assertEquals(Optional.of(ClientLoss.CLIENT_CLOSED), runner.clientLoss());
        assertTrue(runner.isCutOff(), "auto-start would not resume it");
        assertNoCrash(runner);
    }

    @Test
    void anOnStartThatThrowsBecauseThePipeClosed_endsAsClientClosed_notAsACrash() throws Exception {
        script.onStart = closingPipe(new IllegalStateException("the script's own wrapper", closedPipe()));
        ScriptRunner runner = runner();

        runToEnd(runner);

        assertEquals(Optional.of(ClientLoss.CLIENT_CLOSED), runner.clientLoss());
        assertNoCrash(runner);
    }

    @Test
    void theReason_isReadWhenAsked_becauseTheHostLearnsOfACrashLater() throws Exception {
        reason = ClientLoss.CONNECTION_LOST;
        script.onLoop = closingPipe(closedPipe());
        ScriptRunner runner = runner();
        runToEnd(runner);
        assertEquals(Optional.of(ClientLoss.CONNECTION_LOST), runner.clientLoss());

        reason = ClientLoss.GAME_CRASHED;

        assertEquals(Optional.of(ClientLoss.GAME_CRASHED), runner.clientLoss());
    }

    @Test
    void onceTheClientIsBack_theRowSaysSo_andNoLongerWhateverHoldsNow() throws Exception {
        script.onLoop = closingPipe(closedPipe());
        ScriptRunner runner = runner();
        runToEnd(runner);

        link = REOPENED;
        assertEquals(Optional.of(ClientLoss.CONNECTION_BACK), runner.clientLoss());
        assertEquals("Stopped: the connection to the game was lost. It is back now; press Run.",
                ClientLoss.CONNECTION_BACK.stoppedText());

        link = new PipeLink(false, REOPENED.reopens());
        assertEquals(Optional.of(ClientLoss.CONNECTION_LOST), runner.clientLoss(), "gone again");
    }

    @Test
    void anOnStopThatThrowsBecauseThePipeClosed_isNoCrash_norDidItEndTheRun() throws Exception {
        script.onStop = closingPipe(closedPipe());
        ScriptRunner runner = runner();

        runToEnd(runner);

        assertTrue(runner.clientLoss().isEmpty());
        assertNoCrash(runner);
    }

    static List<RuntimeException> faults() {
        return List.of(timeout(), new RpcRemoteException("get_varp", "The pipe is being closed"),
                new NullPointerException("npc"), new IllegalStateException("wrapped", timeout()));
    }

    @ParameterizedTest
    @MethodSource("faults")
    void aFaultWhileThePipeIsClosed_isStillACrash(RuntimeException fault) throws Exception {
        script.onLoop = closingPipe(fault);
        ScriptRunner runner = runner();

        runToEnd(runner);

        LastCrash crash = runner.health().lastCrash().orElseThrow();
        assertAll(
                () -> assertEquals(Phase.ON_LOOP, crash.phase()),
                () -> assertEquals(fault, crash.cause()),
                () -> assertEquals(1, crashes.size()),
                () -> assertEquals(1, events.size()),
                () -> assertTrue(runner.clientLoss().isEmpty()),
                () -> assertTrue(logs.lastCrash(CONNECTION, SCRIPT).isPresent()));
    }

    @Test
    void aPipeExceptionFromSomewhereElse_whileThisPipeStayedOpen_isACrash() throws Exception {
        script.onLoop = () -> {
            throw closedPipe();
        };
        ScriptRunner runner = runner();

        runToEnd(runner);

        assertTrue(runner.health().lastCrash().isPresent());
        assertTrue(runner.clientLoss().isEmpty());
    }

    // ── The run log ───────────────────────────────────────────────────────────

    @Test
    void theRunLog_keepsTheExceptionAndItsCause_underAHeadingOfItsOwn() throws Exception {
        script.onLoop = closingPipe(closedPipe());

        runToEnd(runner());

        String text = runLog();
        assertAll(
                () -> assertTrue(text.contains("=== CLIENT CLOSED phase=on_loop iteration=0 "), text),
                () -> assertTrue(text.contains("RPC call failed: get_varp"), text),
                () -> assertTrue(text.contains("Caused by: " + PipeException.class.getName()
                        + ": the pipe has ended"), text),
                () -> assertFalse(text.contains("=== CRASH "), text));
    }

    @Test
    void anEarlierRunsCrash_isNotReportedForARunThatLostItsClient() throws Exception {
        ScriptRunner runner = runner();
        script.onLoop = () -> {
            throw new IllegalStateException("the first run's own fault");
        };
        runToEnd(runner);
        assertTrue(logs.lastCrash(CONNECTION, SCRIPT).isPresent());

        script.onLoop = closingPipe(closedPipe());
        runToEnd(runner);

        assertTrue(logs.lastCrash(CONNECTION, SCRIPT).isEmpty());
    }

    @Test
    void aCrashOfTheSameRun_isKept_whenItsOnStopThenFindsThePipeClosed() throws Exception {
        script.onLoop = () -> {
            throw new IllegalStateException("the script's own fault");
        };
        script.onStop = closingPipe(closedPipe());
        ScriptRunner runner = runner();

        runToEnd(runner);

        assertAll(
                () -> assertTrue(logs.lastCrash(CONNECTION, SCRIPT).isPresent()),
                () -> assertTrue(runner.clientLoss().isEmpty()),
                () -> assertEquals(1L, runner.health().totalCrashes()));
    }
}
