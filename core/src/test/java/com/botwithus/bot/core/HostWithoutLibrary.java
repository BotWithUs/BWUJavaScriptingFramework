package com.botwithus.bot.core;

import com.botwithus.bot.core.gameval.HostGamevals;

/**
 * The two ways the single-client entry point opens a client's cache, in the order that
 * leaves each to meet the DLL afresh. {@link HostWithoutLibraryTest} runs it in a JVM of
 * its own; anything thrown here ends that JVM with a failure.
 */
final class HostWithoutLibrary {

    private HostWithoutLibrary() {
    }

    /** Each argument is the pid of a client to connect to, in turn. */
    public static void main(String[] args) {
        for (String arg : args) {
            long clientPid = Long.parseLong(arg);
            HostGamevals.openForHost(clientPid).close();
            JBotApplication.openNxtCacheOrNull(clientPid);
        }
    }
}
