package com.botwithus.bot.core.runtime;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.GameAPI;
import com.botwithus.bot.api.ScriptContext;
import com.botwithus.bot.api.ScriptManifest;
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

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The wiring test for held keys: every way a script ends releases the key it left
 * down. {@code KeyHoldOwnershipTest} covers whose key is released.
 */
class ScriptKeyReleaseTest {

    private static final String NAME = "Key Holder";
    private static final int VK_1 = 0x31;
    private static final int CAP_MS = 30_000;
    private static final int LOOP_DELAY_MS = 10;

    /** Holds a key in {@code onStart}, never releases it, and does what the test says in {@code onLoop}. */
    @ScriptManifest(name = NAME, version = "1.0", author = "test", description = "holds a key")
    private static final class KeyHolder implements BotScript {
        private final CountDownLatch looping = new CountDownLatch(1);
        private final IntSupplier loop;

        KeyHolder(IntSupplier loop) {
            this.loop = loop;
        }

        @Override public void onStart(ScriptContext context) {
            GameAPI api = context.getGameAPI();
            api.holdKey(VK_1, CAP_MS);
        }

        @Override public int onLoop() {
            looping.countDown();
            return loop.getAsInt();
        }

        @Override public void onStop() {}
    }

    private final CountDownLatch letGo = new CountDownLatch(1);
    private RpcClient rpc;
    private ScriptRuntime runtime;

    @BeforeAll
    static void loadRunner() {
        ScriptWaits.loadScriptRunner();
    }

    @BeforeEach
    void setUp() {
        rpc = mock(RpcClient.class);
        when(rpc.callSync(eq("key_down"), anyMap())).thenReturn(Map.of("held", true));
        when(rpc.callSync(eq("key_up"), anyMap())).thenReturn(Map.of("released", true));
        GameAPIImpl gameAPI = new GameAPIImpl(rpc);
        ScriptGate gate = new ScriptGate();
        runtime = new ScriptRuntime(new ScriptContextImpl(gameAPI, new EventBusImpl(), new MessageBusImpl()));
        runtime.setScriptGate(gate);
        gameAPI.setScriptGate(gate);
        runtime.setGameUiLifecycle(gameAPI.gameUiLifecycle());
    }

    @AfterEach
    void tearDown() {
        letGo.countDown();
        runtime.stopAll();
    }

    private void startAndAwaitLoop(IntSupplier loop) throws InterruptedException {
        KeyHolder script = new KeyHolder(loop);
        runtime.startScript(script);
        assertTrue(script.looping.await(ScriptWaits.LIMIT_MS, TimeUnit.MILLISECONDS), "the script never looped");
    }

    private void assertKeyReleased() {
        verify(rpc, timeout(ScriptWaits.LIMIT_MS)).callSync("key_up", Map.of());
    }

    @Test
    @DisplayName("stopping a script releases the key it holds, and not before")
    void stop_releasesTheKey() throws Exception {
        startAndAwaitLoop(() -> LOOP_DELAY_MS);
        verify(rpc, never()).callSync(eq("key_up"), anyMap());

        runtime.findRunner(NAME).stop();

        assertKeyReleased();
    }

    @Test
    @DisplayName("a script that crashes releases the key it holds")
    void crash_releasesTheKey() throws Exception {
        startAndAwaitLoop(() -> {
            throw new IllegalStateException("deliberate crash");
        });

        assertKeyReleased();
    }

    @Test
    @DisplayName("a revoked script, which never reaches its own cleanup, has its key released")
    void revoke_releasesTheKey() throws Exception {
        startAndAwaitLoop(() -> {
            while (letGo.getCount() > 0) {
                Thread.onSpinWait();
            }
            return -1;
        });

        runtime.findRunner(NAME).revokeAccess();

        assertKeyReleased();
    }
}
