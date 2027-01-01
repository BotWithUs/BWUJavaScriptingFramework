package com.botwithus.bot.core.runtime;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.ScriptContext;
import com.botwithus.bot.api.script.ManagementContext;
import com.botwithus.bot.api.script.ManagementScript;

import java.nio.file.Path;
import java.util.List;

/** The two kinds of script, so one test covers both loaders. */
enum ScriptKind {

    NORMAL(BotScript.class, ScriptContext.class) {
        @Override
        List<? extends JarLoadOutcome> load(Path dir, ScriptJarStaging staging) {
            return LocalScriptLoader.loadReport(dir, staging).results();
        }
    },
    MANAGEMENT(ManagementScript.class, ManagementContext.class) {
        @Override
        List<? extends JarLoadOutcome> load(Path dir, ScriptJarStaging staging) {
            return ManagementScriptLoader.loadReport(dir, staging).results();
        }
    };

    private static final String CAUSED_BY = " <- ";

    private final Class<?> service;
    private final Class<?> context;

    ScriptKind(Class<?> service, Class<?> context) {
        this.service = service;
        this.context = context;
    }

    /** The interface such a script implements. */
    String service() {
        return service.getName();
    }

    /** What its {@code onStart} is given. */
    String context() {
        return context.getName();
    }

    /** One load pass over {@code dir}. */
    abstract List<? extends JarLoadOutcome> load(Path dir, ScriptJarStaging staging);

    /**
     * One load pass, a line for each result: {@code <jar> loaded <script name>}, or
     * {@code <jar> failed <error> <- <its cause> <- ...}.
     */
    List<String> describeLoad(Path dir, ScriptJarStaging staging) {
        return load(dir, staging).stream().map(ScriptKind::describe).toList();
    }

    private static String describe(JarLoadOutcome outcome) {
        String jar = outcome.jar().getFileName().toString();
        return outcome.error().map(error -> jar + " failed " + chainOf(error))
                .orElseGet(() -> jar + " loaded " + outcome.scriptName().orElseThrow());
    }

    private static String chainOf(Throwable error) {
        StringBuilder chain = new StringBuilder(error.toString());
        for (Throwable cause = error.getCause(); cause != null; cause = cause.getCause()) {
            chain.append(CAUSED_BY).append(cause);
        }
        return chain.toString();
    }
}
