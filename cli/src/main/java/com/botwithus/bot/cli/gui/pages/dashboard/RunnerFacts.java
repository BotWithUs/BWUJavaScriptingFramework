package com.botwithus.bot.cli.gui.pages.dashboard;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.config.ConfigField;
import com.botwithus.bot.cli.gui.inspector.ScriptCode;
import com.botwithus.bot.core.runtime.ScriptRunner;

import java.util.List;

/** Whether a script runner has settings the Dashboard can open; its status is {@code RunnerReading}'s. */
final class RunnerFacts {

    private RunnerFacts() {}

    /**
     * Whether the inspector has anything to show for the runner: declared fields
     * or a script UI. Asks the script, so callers cache the answer per runner. A
     * script that throws while answering gets the benefit of the doubt: its
     * Settings button stays enabled and the inspector reports the failure.
     */
    static boolean hasSettings(ScriptRunner runner) {
        return ScriptCode.answer(() -> {
            List<ConfigField> fields = runner.getConfigFields();
            BotScript script = runner.getScript();
            return (fields != null && !fields.isEmpty()) || (script != null && script.getUI() != null);
        }, true, runner.getScriptName());
    }
}
