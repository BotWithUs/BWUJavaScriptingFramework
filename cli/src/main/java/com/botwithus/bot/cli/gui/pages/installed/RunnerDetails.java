package com.botwithus.bot.cli.gui.pages.installed;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.runtime.ReconnectState;
import com.botwithus.bot.cli.Connection;
import com.botwithus.bot.cli.gui.inspector.ScriptCode;
import com.botwithus.bot.cli.gui.runners.CrashText;
import com.botwithus.bot.cli.gui.runners.RunnerReading;
import com.botwithus.bot.cli.gui.runners.RunnerStatus;
import com.botwithus.bot.core.runtime.ScriptRunner;

import java.time.Duration;
import java.time.Instant;

/**
 * Reads one runner, and its client, into what the page shows: the facts its
 * state is derived from, and the line under the client's name.
 */
final class RunnerDetails {

    private static final String SEP = " · ";

    private RunnerDetails() {}

    static RunnerFacts factsOf(Connection conn, ScriptRunner runner) {
        return new RunnerFacts(conn.isAlive(), RunnerReading.of(runner));
    }

    /** The account playing on {@code conn}, or its connection name while that is unknown. */
    static String clientName(Connection conn) {
        String account = conn.getAccountName();
        return account != null && !account.isBlank() ? account : conn.getName();
    }

    /** Why {@code conn} is not connected, in two words. */
    static String offlineNote(Connection conn) {
        ReconnectState state = conn.currentReconnectState();
        if (state == null) {
            return "not connected";
        }
        return switch (state) {
            case ReconnectState.Reconnecting ignored -> "reconnecting";
            case ReconnectState.GivingUp ignored -> "gave up reconnecting";
            case ReconnectState.Connected ignored -> "not connected";
            case ReconnectState.Disconnected ignored -> "not connected";
        };
    }

    /** The line under the client's name in the Clients tab. */
    static String detail(RunnerState state, RunnerFacts facts, ScriptRunner runner, Connection conn, Instant now) {
        return switch (state) {
            case RUNNING -> running(facts, runner, now);
            case STALLED -> "Stalled" + SEP + "inside onLoop()";
            case CRASHED -> "Crashed" + SEP + facts.currentCrash().map(CrashText::summary).orElse("error");
            case CUT_OFF -> "Cut off" + SEP + "would not stop";
            case START_WAITING -> RunnerStatus.START_WAITING_TEXT;
            case STOPPED -> facts.reading().stoppedText();
            case OFFLINE -> facts.reading().status() == RunnerStatus.CLIENT_LOST
                    ? facts.reading().stoppedText() : "Waiting" + SEP + offlineNote(conn);
        };
    }

    private static String running(RunnerFacts facts, ScriptRunner runner, Instant now) {
        StringBuilder out = new StringBuilder("Running");
        facts.lastStartedAt().ifPresent(started ->
                out.append(SEP).append(WhenText.uptime(Duration.between(started, now))));
        double avg = runner.getProfiler().avgLoopMs();
        if (avg > 0) {
            out.append(SEP).append(Math.round(avg)).append(" ms");
        }
        return out.toString();
    }

    /** How many settings fields {@code script} declares; script code, so a throw reads as none. */
    static int settingsCount(BotScript script) {
        return ScriptCode.fields(script::getConfigFields, script.getClass().getName()).size();
    }

    /** Whether {@code script} draws its own UI; script code, so a throw reads as no. */
    static boolean hasUi(BotScript script) {
        return ScriptCode.ui(script::getUI, script.getClass().getName()) != null;
    }
}
