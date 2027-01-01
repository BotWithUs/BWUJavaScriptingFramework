package com.botwithus.bot.cli.command.impl;

import com.botwithus.bot.cli.CliContext;
import com.botwithus.bot.cli.command.CommandParser;
import com.botwithus.bot.core.runtime.ManagementScriptRunner;
import com.botwithus.bot.core.runtime.ManagementScriptRuntime;
import com.botwithus.bot.core.runtime.StartOutcome;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** What {@code mgmt start} and {@code mgmt restart} print, over a mocked runner. */
class ManagementScriptsCommandTest {

    private static final String NAME = "Balancer";

    private final ByteArrayOutputStream output = new ByteArrayOutputStream();
    private final CliContext ctx = mock(CliContext.class);
    private final ManagementScriptRunner runner = mock(ManagementScriptRunner.class);

    @BeforeEach
    void setUp() {
        ManagementScriptRuntime runtime = mock(ManagementScriptRuntime.class);
        when(ctx.out()).thenReturn(new PrintStream(output, true, StandardCharsets.UTF_8));
        when(ctx.getManagementRuntime()).thenReturn(runtime);
        when(runtime.findRunner(NAME)).thenReturn(runner);
        when(runner.getScriptName()).thenReturn(NAME);
    }

    private String said(String command) {
        new ManagementScriptsCommand().execute(CommandParser.parse(command + " " + NAME), ctx);
        return output.toString(StandardCharsets.UTF_8).strip();
    }

    @ParameterizedTest
    @CsvSource({"mgmt start, Started: Balancer", "mgmt restart, Restarted: Balancer"})
    void aStartThatHappened_isSaidToHave(String command, String line) {
        when(runner.requestStart()).thenReturn(new StartOutcome.Started());

        assertEquals(line, said(command));
    }

    @ParameterizedTest
    @CsvSource({"mgmt start", "mgmt restart"})
    void aCopyThatWasUnloaded_isNotSaidToHaveStarted(String command) {
        when(runner.requestStart()).thenReturn(new StartOutcome.Removed(false));

        assertEquals("Can't start: this copy of the script was unloaded. Pick it again"
                + " under Start a script, or reload scripts.",
                said(command));
    }
}
