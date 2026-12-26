package com.botwithus.bot.core.test;

import com.botwithus.bot.core.pipe.AgentPin;
import com.botwithus.bot.core.pipe.AgentSelection;

import java.util.List;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.fail;

/**
 * The one place a live test chooses which injected agent to attach to.
 *
 * <p>A live test drives a real character, and the integration harness runs
 * beside a person's own game, so "the first {@code BotWithUs_<pid>} pipe" can
 * be that person's client. Every live test therefore asks this class, and none
 * scans pipes itself. The rule is {@link AgentPin}'s, shared with the host's
 * auto-connect and developer entry points; this class only turns its verdict
 * into a JUnit one.</p>
 *
 * <ul>
 *   <li>{@link AgentSelection.Attach}: the test proceeds against that agent.</li>
 *   <li>{@link AgentSelection.Refused} and {@link AgentSelection.NoAgent}: the
 *       test <em>fails</em>, with the rule's own reason.</li>
 * </ul>
 *
 * <p>There is no skipping form. Every live test is behind an opt-in property, so
 * one that reaches this class was asked for, and a skip would report green
 * without having tested a client.</p>
 */
public final class LiveAgent {

    /** Set by the integration harness to the one client its run is scoped to. */
    public static final String PID_PROPERTY = AgentPin.PID_PROPERTY;

    private LiveAgent() {
    }

    /**
     * Chooses the agent, failing the test on anything but a clean attach,
     * including when no agent is visible.
     */
    public static AgentSelection.Attach attachOrFail() {
        return attachOrFail(System::getProperty, AgentPin::visiblePipes);
    }

    /**
     * {@link #attachOrFail()} over an injected property lookup and pipe listing,
     * so its verdict is tested without depending on what runs on the machine or
     * which pin the test task passed.
     */
    static AgentSelection.Attach attachOrFail(UnaryOperator<String> properties, Supplier<List<String>> pipeScan) {
        return orFail(AgentPin.fromEnvironment(properties, pipeScan));
    }

    /** {@link AgentPin#fromEnvironment()}, named here so live tests need only this class. */
    public static AgentSelection fromEnvironment() {
        return AgentPin.fromEnvironment();
    }

    /** The attach, or a test failure for anything else. */
    static AgentSelection.Attach orFail(AgentSelection selection) {
        return switch (selection) {
            case AgentSelection.Attach attach -> attach;
            case AgentSelection.NoAgent none -> fail(none.reason());
            case AgentSelection.Refused refused -> fail(refused.reason());
        };
    }
}
