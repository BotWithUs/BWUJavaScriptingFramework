package com.botwithus.bot.core.runtime;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.GameAPI;
import com.botwithus.bot.api.ScriptContext;
import com.botwithus.bot.api.ScriptManifest;
import com.botwithus.bot.api.config.ScriptConfig;
import com.botwithus.bot.api.domain.KeyboardAPI;
import com.botwithus.bot.api.event.TickEvent;
import com.botwithus.bot.api.gameui.CanvasProps;
import com.botwithus.bot.api.gameui.GameUi;
import com.botwithus.bot.api.runtime.ScriptRevokedException;
import com.botwithus.bot.api.script.ManagementContext;
import com.botwithus.bot.api.script.ManagementScript;
import com.botwithus.bot.api.voice.Heard;
import com.botwithus.bot.api.voice.VoiceInput;
import com.botwithus.bot.api.voice.VoiceSession;
import com.botwithus.bot.core.impl.EventBusImpl;
import com.botwithus.bot.core.impl.GameAPIImpl;
import com.botwithus.bot.core.impl.MessageBusImpl;
import com.botwithus.bot.core.impl.ScriptContextImpl;
import com.botwithus.bot.core.rpc.RpcClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The wiring test for a script's callbacks: each kind the runtime hands out runs as the
 * script, on a thread that is not the script's, so a key held there is released when the
 * script stops.
 *
 * <p>The timeout runs each test on a thread of its own: an interrupt does not free a thread
 * that waits for a monitor, so with the default mode a deadlock would hang the build.</p>
 */
@Timeout(value = 3, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ScriptCallbackOwnershipTest {

    private static final String NAME = "Listener";
    private static final String OTHER = "Other Script";
    private static final String CHANNEL = "keys";
    private static final int VK_1 = 0x31;
    private static final int CAP_MS = 120_000;
    private static final long MARGIN_MS = 1_000;
    private static final int LOOP_DELAY_MS = 10;
    private static final int IFACE = 1477;
    private static final int COMP = 61;
    private static final long JAGEX_HANDLE = 10L;
    private static final long CREATED = 100L;
    /** Refused calls in one callback; at the gate's normal wait they would take ten seconds. */
    private static final int REFUSED_CALLS = 40;
    private static final long WAITED_MS = 5_000L;

    /** Registers what the test wants in {@code onStart} and idles. */
    @ScriptManifest(name = NAME, version = "1.0", author = "test", description = "listens")
    private static final class Listener implements BotScript {
        private final CountDownLatch looping = new CountDownLatch(1);
        private final Consumer<ScriptContext> onStart;
        private final Consumer<ScriptConfig> onConfig;

        Listener(Consumer<ScriptContext> onStart, Consumer<ScriptConfig> onConfig) {
            this.onStart = onStart;
            this.onConfig = onConfig;
        }

        @Override public void onStart(ScriptContext context) {
            onStart.accept(context);
        }

        @Override public int onLoop() {
            looping.countDown();
            return LOOP_DELAY_MS;
        }

        @Override public void onConfigUpdate(ScriptConfig config) {
            onConfig.accept(config);
        }

        @Override public void onStop() {}
    }

    @ScriptManifest(name = "Manager", version = "1.0", author = "test", description = "holds a key")
    private record Manager(KeyboardAPI keys) implements ManagementScript {
        @Override public void onStart(ManagementContext context) {}

        @Override public int onLoop() {
            return LOOP_DELAY_MS;
        }

        @Override public void onConfigUpdate(ScriptConfig config) {
            keys.holdKey(VK_1, CAP_MS);
        }

        @Override public void onStop() {}
    }

    /** Hands the test the callback a script listens with. */
    private static final class FakeVoice implements VoiceInput {
        private final AtomicReference<Consumer<Heard>> onHeard = new AtomicReference<>();

        @Override public boolean available() {
            return true;
        }

        @Override public VoiceSession listen(List<String> phrases, Consumer<Heard> listener) {
            onHeard.set(listener);
            return () -> { };
        }
    }

    /** A voice gate that lets every script listen. */
    private record OpenVoice(VoiceInput shared) implements ScriptVoice {
        @Override public boolean available() {
            return shared.available();
        }

        @Override public VoiceSession listen(List<String> phrases, Consumer<Heard> onHeard) {
            return shared.listen(phrases, onHeard);
        }

        @Override public void openForRun() {}

        @Override public void closeAll() {}
    }

    private final EventBusImpl events = new EventBusImpl();
    private final MessageBusImpl messages = new MessageBusImpl();
    private final FakeVoice voice = new FakeVoice();
    private final ScriptGate gate = new ScriptGate();
    private RpcClient rpc;
    private GameAPIImpl api;
    private ScriptRuntime runtime;

    @BeforeAll
    static void loadRunner() {
        ScriptWaits.loadScriptRunner();
        ScriptWaits.loadManagementRunner();
    }

    @BeforeEach
    void setUp() {
        rpc = mock(RpcClient.class);
        when(rpc.callSync(eq("key_down"), anyMap())).thenReturn(Map.of("held", true));
        when(rpc.callSync(eq("key_up"), anyMap())).thenReturn(Map.of("released", true));
        api = new GameAPIImpl(rpc);
        runtime = new ScriptRuntime(new ScriptContextImpl(api, events, messages).withVoiceInput(voice));
        runtime.setVoiceGate((shared, script) -> new OpenVoice(shared));
        // After the runtime exists and, in start(), before any script does; as the host wires it.
        runtime.setScriptGate(gate);
        api.setScriptGate(gate);
        runtime.setGameUiLifecycle(api.gameUiLifecycle());
    }

    @AfterEach
    void tearDown() {
        runtime.stopAll();
    }

    private static void holdKey(GameAPI keys) {
        keys.holdKey(VK_1, CAP_MS);
    }

    private ScriptRunner start(Consumer<ScriptContext> onStart, Consumer<ScriptConfig> onConfig) throws Exception {
        Listener script = new Listener(onStart, onConfig);
        runtime.startScript(script);
        assertTrue(script.looping.await(ScriptWaits.LIMIT_MS, TimeUnit.MILLISECONDS), "the script never looped");
        return runtime.findRunner(NAME);
    }

    private ScriptRunner start(Consumer<ScriptContext> onStart) throws Exception {
        return start(onStart, config -> { });
    }

    /** The key is down, and stopping the script is what releases it. */
    private void assertReleasedByStopping(ScriptRunner runner) {
        verify(rpc, timeout(ScriptWaits.LIMIT_MS)).callSync(eq("key_down"), anyMap());
        verify(rpc, never()).callSync(eq("key_up"), anyMap());
        runner.stop();
        assertTrue(runner.awaitStop(ScriptWaits.LIMIT_MS));
        verify(rpc).callSync("key_up", Map.of());
    }

    @Test
    @DisplayName("a key held from an event listener is released when the script stops")
    void eventListener() throws Exception {
        ScriptRunner runner = start(ctx -> ctx.getEventBus().subscribe(TickEvent.class,
                e -> holdKey(ctx.getGameAPI())));

        events.publish(new TickEvent(1));

        assertReleasedByStopping(runner);
    }

    @Test
    @DisplayName("releaseKey in an event listener releases the key the script's own thread holds")
    void eventListener_releasesTheScriptsKey() throws Exception {
        CompletableFuture<Boolean> released = new CompletableFuture<>();
        start(ctx -> {
            holdKey(ctx.getGameAPI());
            ctx.getEventBus().subscribe(TickEvent.class, e -> released.complete(ctx.getGameAPI().releaseKey()));
        });

        events.publish(new TickEvent(1));

        assertTrue(released.get(ScriptWaits.LIMIT_MS, TimeUnit.MILLISECONDS));
        verify(rpc).callSync("key_up", Map.of());
    }

    @Test
    @DisplayName("plugin UI made in an event listener is destroyed when the script stops")
    void eventListener_pluginUi() throws Exception {
        when(rpc.callSync(eq("ui.get_component"), anyMap())).thenReturn(handle(JAGEX_HANDLE, "layer", true));
        when(rpc.callSync(eq("ui.create"), anyMap())).thenReturn(handle(CREATED, "canvas", false));
        when(rpc.callSync(eq("ui.destroy"), anyMap())).thenReturn(Map.of("freed", true));
        ScriptRunner runner = start(ctx -> ctx.getEventBus().subscribe(TickEvent.class, e -> {
            GameUi ui = ctx.getGameAPI().gameUi();
            ui.createCanvas(ui.component(IFACE, COMP), new CanvasProps().size(1, 1));
        }));

        events.publish(new TickEvent(1));
        runner.stop();

        assertTrue(runner.awaitStop(ScriptWaits.LIMIT_MS));
        verify(rpc).callSync("ui.destroy", Map.of("handle", CREATED));
    }

    private static Map<String, Object> handle(long handle, String type, boolean isJagex) {
        return Map.of("handle", handle, "type_name", type, "iface", (long) IFACE, "comp", (long) COMP, "key", -1L,
                "parent", isJagex ? 0L : JAGEX_HANDLE, "jagex", isJagex, "quarantined", false);
    }

    @Test
    @DisplayName("a key held from a message handler is the receiver's, whoever sent the message")
    void messageHandler() throws Exception {
        ScriptRunner runner = start(ctx -> ctx.getMessageBus().subscribe(CHANNEL, m -> holdKey(ctx.getGameAPI())));

        gate.runAs(OTHER, () -> messages.publish(CHANNEL, OTHER, "go"));

        assertReleasedByStopping(runner);
    }

    @Test
    @DisplayName("a key held from a voice callback is released when the script stops")
    void voiceCallback() throws Exception {
        ScriptRunner runner = start(ctx -> ctx.getVoiceInput().listen(List.of("hold"),
                heard -> holdKey(ctx.getGameAPI())));

        voice.onHeard.get().accept(mock(Heard.class));

        assertReleasedByStopping(runner);
    }

    @Test
    @DisplayName("a revoked script's voice callback is not called any more")
    void voiceCallback_ofARevokedScript_isSkipped() throws Exception {
        AtomicInteger heardCount = new AtomicInteger();
        start(ctx -> ctx.getVoiceInput().listen(List.of("hold"), heard -> heardCount.incrementAndGet()));
        gate.revoke(NAME);

        voice.onHeard.get().accept(mock(Heard.class));

        assertEquals(0, heardCount.get());
    }

    /** What a script does that is revoked while the host's thread is in its code, and keeps trying. */
    private void beRevokedAndRetry() {
        gate.revoke(NAME);
        for (int i = 0; i < REFUSED_CALLS; i++) {
            assertThrows(ScriptRevokedException.class, gate::checkCaller);
        }
    }

    private static void assertDoesNotWait(Runnable hostCall) {
        long startNanos = System.nanoTime();
        hostCall.run();
        long tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        assertTrue(tookMs < WAITED_MS, "took " + tookMs + " ms");
    }

    @Test
    @DisplayName("refused calls in a voice callback do not hold up the thread every script's callbacks share")
    void voiceCallback_refusedCallsDoNotWait() throws Exception {
        CountDownLatch retried = new CountDownLatch(1);
        start(ctx -> ctx.getVoiceInput().listen(List.of("hold"), heard -> {
            beRevokedAndRetry();
            retried.countDown();
        }));

        assertDoesNotWait(() -> voice.onHeard.get().accept(mock(Heard.class)));

        assertEquals(0, retried.getCount());
    }

    @Test
    @DisplayName("refused calls in onConfigUpdate do not hold up the thread that applies the settings")
    void configUpdate_refusedCallsDoNotWait() throws Exception {
        CountDownLatch retried = new CountDownLatch(1);
        ScriptRunner runner = start(ctx -> { }, config -> {
            beRevokedAndRetry();
            retried.countDown();
        });

        assertDoesNotWait(() -> runner.applyConfig(new ScriptConfig(Map.of())));

        assertEquals(0, retried.getCount());
    }

    @Test
    @DisplayName("refused calls in a script's UI do not hold up the thread that draws it")
    void hostRunCode_refusedCallsDoNotWait() throws Exception {
        ScriptRunner runner = start(ctx -> { });

        assertDoesNotWait(() -> runner.runAsScript(this::beRevokedAndRetry));
    }

    @Test
    @DisplayName("a key held from onConfigUpdate is released when the script stops")
    void configUpdate() throws Exception {
        ScriptRunner runner = start(ctx -> { }, config -> holdKey(api));

        runner.applyConfig(new ScriptConfig(Map.of()));

        assertReleasedByStopping(runner);
    }

    @Test
    @DisplayName("a key held from script code the host runs for it, as its UI, is released when the script stops")
    void hostRunCode() throws Exception {
        ScriptRunner runner = start(ctx -> { });

        runner.runAsScript(() -> holdKey(api));

        assertReleasedByStopping(runner);
    }

    @Test
    @DisplayName("a key held from a management script's onConfigUpdate is released when that script stops")
    void managementConfigUpdate() throws Exception {
        ManagementCallerTag tag = new ManagementCallerTag();
        api.setManagementCallerTag(tag);
        ManagementScriptRuntime management = new ManagementScriptRuntime(mock(ManagementContext.class));
        management.setCallerTag(tag);
        management.setGameUiLifecycle(api.gameUiLifecycle());
        ManagementScriptRunner runner = management.registerScript(new Manager(api));
        runner.start();
        ScriptWaits.until(() -> runner.uiOwner() != null, "the management script never started");

        runner.runAsScript(() -> assertEquals(runner.uiOwner(), tag.current()));
        runner.runAsScript(() -> holdKey(api));
        runner.stop();

        assertTrue(runner.awaitStop(ScriptWaits.LIMIT_MS));
        verify(rpc).callSync("key_up", Map.of());
    }

    @Test
    @DisplayName("a stopped script has a second more than the longest sendKey before it is revoked")
    void stopGrace_isTheSendKeyCapAndAMargin() {
        assertEquals(KeyboardAPI.MAX_HOLD_MS + MARGIN_MS, LivenessWatchdog.REVOKE_GRACE_MS);
    }
}
