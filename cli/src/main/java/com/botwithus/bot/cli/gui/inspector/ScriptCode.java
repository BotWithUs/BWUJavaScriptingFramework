package com.botwithus.bot.cli.gui.inspector;

import com.botwithus.bot.api.config.ConfigField;
import com.botwithus.bot.api.ui.ScriptUI;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * Calls into script code on the render thread. A script's {@code getConfigFields()}
 * or {@code getUI()} that throws reads as "none" instead of taking the frame down.
 */
public final class ScriptCode {

    private static final Logger log = LoggerFactory.getLogger(ScriptCode.class);

    private ScriptCode() {}

    /**
     * A copy of the script's fields, empty when it declares none or the call throws. A copy,
     * so that a list of the script's own that throws when it is read does so here as well.
     */
    public static List<ConfigField> fields(Supplier<List<ConfigField>> call, String scriptName) {
        return answer(() -> {
            List<ConfigField> fields = call.get();
            return fields != null ? new ArrayList<>(fields) : List.of();
        }, List.of(), scriptName);
    }

    /** The script's own UI, or {@code null} when it has none or the call throws. */
    public static ScriptUI ui(Supplier<ScriptUI> call, String scriptName) {
        return answer(call, null, scriptName);
    }

    /**
     * What {@code call} returns, or {@code ifThrown} whatever the script throws: an error, or a
     * checked exception it does not declare, as well. That includes a {@link StackOverflowError},
     * which is the script calling itself without end. Any other {@link VirtualMachineError} gets
     * through, because the JVM is then not in a state to go on.
     */
    public static <T> T answer(Supplier<T> call, T ifThrown, String scriptName) {
        try {
            return call.get();
        } catch (StackOverflowError e) {
            logThrown(scriptName, e);
            return ifThrown;
        } catch (VirtualMachineError e) {
            throw e;
        } catch (Throwable e) {
            logThrown(scriptName, e);
            return ifThrown;
        }
    }

    /** Names the type only: the text of an exception is script code too, and can throw as well. */
    private static void logThrown(String scriptName, Throwable thrown) {
        log.debug("Asking {} for its settings or UI threw {}", scriptName, thrown.getClass().getName());
    }
}
