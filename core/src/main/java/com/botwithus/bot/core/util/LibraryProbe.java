package com.botwithus.bot.core.util;

/**
 * Asks the operating system to load a library and reports its answer as a number, which
 * is the same in every display language. {@link LibraryFault} decides with it.
 */
@FunctionalInterface
interface LibraryProbe {

    /** The library loads. */
    int LOADED = 0;

    /** This operating system gives no answer. */
    int NO_ANSWER = -1;

    /** @return the Windows error of loading {@code library}, a path or a bare name, or a constant above */
    int errorLoading(String library);

    /** The probe for this machine; one with no answers when it is not Windows. */
    static LibraryProbe forThisSystem() {
        if (System.getProperty("os.name").startsWith("Windows")) {
            return new WindowsLibraryProbe();
        }
        return library -> NO_ANSWER;
    }
}
