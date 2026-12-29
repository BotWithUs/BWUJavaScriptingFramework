package com.botwithus.bot.core.pipe;

/** A frame whose length cannot be right. The pipe is there, but what comes over it makes no sense. */
public final class CorruptFrameException extends PipeException {

    private static final long serialVersionUID = 1L;

    public CorruptFrameException(String message) { super(message); }
}
