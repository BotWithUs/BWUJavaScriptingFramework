package com.botwithus.bot.core.runtime;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LivenessWatchdogThreadTest {

    private static final long STALL_MS = 1_000L;

    @Test
    @DisplayName("the watchdog does not run as the script whose start of another one armed it")
    void armedByAScript_isTheHosts() throws Exception {
        ScriptGate gate = new ScriptGate();
        CompletableFuture<String> sweptAs = new CompletableFuture<>();
        try (LivenessWatchdog watchdog = new LivenessWatchdog(() -> "watchdog-test", () -> {
            sweptAs.complete(String.valueOf(gate.current()));
            return List.of();
        }, () -> STALL_MS)) {
            gate.runAs("Alpha", watchdog::arm);

            assertEquals("null", sweptAs.get(ScriptWaits.LIMIT_MS, TimeUnit.MILLISECONDS));
        }
    }
}
