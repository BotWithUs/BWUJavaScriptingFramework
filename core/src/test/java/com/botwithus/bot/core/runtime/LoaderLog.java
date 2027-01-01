package com.botwithus.bot.core.runtime;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.encoder.PatternLayoutEncoder;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.OutputStreamAppender;

import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/** The text the script loaders log, as the console shows it, until closed. */
final class LoaderLog implements AutoCloseable {

    /** The end of the host's console pattern; logback adds the throwable to it. */
    private static final String PATTERN = "%-5level %logger{20} - %msg%n";

    private final ByteArrayOutputStream printed = new ByteArrayOutputStream();
    private final OutputStreamAppender<ILoggingEvent> appender = new OutputStreamAppender<>();
    // The API hands out the SLF4J type; appenders are logback's.
    private final Logger logger = (Logger) LoggerFactory.getLogger(LocalScriptLoader.class.getPackageName());

    LoaderLog() {
        PatternLayoutEncoder encoder = new PatternLayoutEncoder();
        encoder.setContext(logger.getLoggerContext());
        encoder.setPattern(PATTERN);
        encoder.start();
        appender.setContext(logger.getLoggerContext());
        appender.setEncoder(encoder);
        appender.setOutputStream(printed);
        appender.start();
        logger.addAppender(appender);
    }

    String text() {
        return printed.toString(StandardCharsets.UTF_8);
    }

    @Override
    public void close() {
        logger.detachAppender(appender);
        appender.stop();
    }
}
