package com.botwithus.bot.core;

import com.botwithus.bot.core.impl.GameAPIImpl;
import com.botwithus.bot.core.util.NativeCache;

/**
 * A host with a client whose cache it cannot use: opens it twice, as for two clients, then
 * makes a script's lookup. {@link NxtCacheLibraryHostTest} runs it in a JVM of its own,
 * because a JVM loads {@code NXTCache.dll} only once.
 */
final class HostOnARuntime {

    static final String LOCATED = "located: ";
    static final String SCRIPT = "script: ";

    private static final long NO_CLIENT = 999_999_989L;

    private HostOnARuntime() {
    }

    public static void main(String[] args) {
        System.out.println(LOCATED + NativeCache.locateNxtCacheDll());
        JBotApplication.openNxtCacheOrNull(NO_CLIENT);
        JBotApplication.openNxtCacheOrNull(NO_CLIENT);
        try {
            new GameAPIImpl(null, null).getItemType(1);
        } catch (IllegalStateException e) {
            System.out.println(SCRIPT + e.getMessage());
        }
    }
}
