package com.botwithus.bot.cli.gui.pages.installed;

import java.util.Objects;
import java.util.Optional;

/**
 * One client in the Start-on dialog, and whether the script can be started there.
 *
 * @param note the short state on the right of the row, such as {@code "stopped here"}
 */
public record StartTarget(String clientId, String name, boolean isConnected, Eligibility eligibility,
                          String note) {

    /** Why a client can or cannot be ticked. */
    public enum Eligibility {

        /** Tickable. */
        AVAILABLE(""),

        /** It is already running there. */
        ALREADY_RUNNING(""),

        /** Its last run there would not stop; that thread has to exit first. */
        SHUTTING_DOWN("Its last run here would not stop. It can start again once that thread exits."),

        /**
         * Connected, but without this Store script. Every client is given the host's
         * Store scripts when it connects, so this is the exception: its connection was
         * down when the script arrived, or its copy could not be made. A new connection
         * tries again, unless making a copy stalled: then the host makes no more copies
         * of that delivery, and only a new one, as after a host restart, brings it back.
         * A reload is not suggested, because after a stall it would also take the script
         * off the clients that have it.
         */
        NOT_INSTALLED_HERE("This script is not loaded on this client. Disconnect the client, which stops "
                + "its scripts, and connect it again. If that does not load it, restart BotWithUs."),

        /**
         * The client is not connected, and the host remembers its account: the
         * script starts when it is back. Tickable.
         */
        WHEN_BACK(""),

        /** Not connected, and the host never read an account for it, so it cannot tell when it is back. */
        OFFLINE_NO_ACCOUNT("The host never read an account for this client, so it cannot tell when "
                + "it is back. Start the script once it is connected."),

        /**
         * Not connected, and it was a second client open on an account at the same
         * time: only the first is remembered, so nothing can wait for this one.
         */
        OFFLINE_SECOND_CLIENT("This was a second client on an account that was already open. Only the "
                + "first is remembered, so a start cannot wait for this one."),

        /** Not connected, and the script is a Store delivery, a start of which is not queued. */
        OFFLINE_STORE_SCRIPT("A Store script cannot wait for a client that is not connected. "
                + "Start it here once this client is connected.");

        private final String tooltip;

        Eligibility(String tooltip) {
            this.tooltip = tooltip;
        }

        /** Why the row is disabled, shown on hover; empty for a tickable or self-explanatory row. */
        public Optional<String> tooltip() {
            return tooltip.isEmpty() ? Optional.empty() : Optional.of(tooltip);
        }
    }

    public StartTarget {
        Objects.requireNonNull(clientId, "clientId");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(eligibility, "eligibility");
        Objects.requireNonNull(note, "note");
    }

    /** Whether it can be ticked: to start now, or when the client is back. */
    public boolean isSelectable() {
        return eligibility == Eligibility.AVAILABLE || eligibility == Eligibility.WHEN_BACK;
    }

    /** Whether ticking it queues the start for when the client is back, rather than starting it now. */
    public boolean startsWhenBack() {
        return eligibility == Eligibility.WHEN_BACK;
    }
}
