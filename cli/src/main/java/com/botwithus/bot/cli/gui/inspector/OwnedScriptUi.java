package com.botwithus.bot.cli.gui.inspector;

import com.botwithus.bot.api.ui.ScriptUI;
import com.botwithus.bot.api.ui.ScriptUiHost;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * A script's UI that runs as the script that owns it. The host draws it on a thread of its
 * own, so otherwise a key a button holds, or a walk it starts, would be the host's.
 *
 * @param ui       what the script's {@code getUI()} returned
 * @param asScript runs a piece of the script's code as the script, on the calling thread
 */
record OwnedScriptUi(ScriptUI ui, Consumer<Runnable> asScript) implements ScriptUI {

    /** {@code ui} as {@code asScript} runs it; {@code null} for a script without one. */
    static ScriptUI of(ScriptUI ui, Consumer<Runnable> asScript) {
        return ui == null ? null : new OwnedScriptUi(ui, asScript);
    }

    @Override
    public void render() {
        asScript.accept(ui::render);
    }

    @Override
    public void attach(ScriptUiHost host) {
        asScript.accept(() -> ui.attach(host));
    }

    @Override
    public boolean drawsOwnChrome() {
        AtomicBoolean answer = new AtomicBoolean();
        asScript.accept(() -> answer.set(ui.drawsOwnChrome()));
        return answer.get();
    }
}
