package com.botwithus.bot.core.cache;

import java.io.IOException;

/**
 * No local game cache could be opened, so the host has no cache at all. The
 * host never substitutes the network for a missing local cache; this is what
 * it reports instead.
 */
public final class NoLocalCacheException extends IOException {

    private static final long serialVersionUID = 1L;

    private final boolean isExplicit;
    private final boolean isBetaClient;

    /** @param source why no local cache is available */
    public NoLocalCacheException(CacheSource.Unavailable source) {
        super("no local game cache: " + source.reason());
        this.isExplicit = source.isExplicit();
        this.isBetaClient = source.isBetaClient();
    }

    /** {@code true} when the operator's own {@code -D} setting caused this. */
    public boolean isExplicit() {
        return isExplicit;
    }

    /** {@code true} when the client is the beta client; see {@link CacheSource.Unavailable#isBetaClient()}. */
    public boolean isBetaClient() {
        return isBetaClient;
    }
}
