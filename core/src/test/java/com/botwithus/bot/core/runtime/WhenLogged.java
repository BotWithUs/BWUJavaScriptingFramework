package com.botwithus.bot.core.runtime;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import org.slf4j.LoggerFactory;

/** Runs something on the thread that logs a line, right there: a place for a test to step in. */
final class WhenLogged {

    private WhenLogged() {
    }

    /** Calls {@code during}, and {@code then} each time {@code source} logs {@code line} meanwhile. */
    static void run(Class<?> source, String line, Runnable then, Runnable during) {
        // rule-exception: {rule:no-casts} - attaching an appender needs logback's own Logger,
        // which the SLF4J facade cannot express; same exception as ScriptStartLogTest.
        Logger logger = (Logger) LoggerFactory.getLogger(source);
        Level before = logger.getLevel();
        AppenderBase<ILoggingEvent> appender = new AppenderBase<>() {
            @Override protected void append(ILoggingEvent event) {
                if (event.getFormattedMessage().equals(line)) {
                    then.run();
                }
            }
        };
        appender.start();
        logger.setLevel(Level.INFO);
        logger.addAppender(appender);
        try {
            during.run();
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(before);
        }
    }
}
