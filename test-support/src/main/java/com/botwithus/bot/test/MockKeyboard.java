package com.botwithus.bot.test;

import com.botwithus.bot.api.domain.KeyboardAPI;
import com.botwithus.bot.api.input.FocusMode;
import com.botwithus.bot.api.input.FocusState;
import com.botwithus.bot.api.input.KeyResult;

import java.util.Objects;
import java.util.OptionalInt;
import java.util.function.Consumer;

/**
 * The keyboard half of {@link MockGameAPI}: answers the {@link KeyboardAPI}
 * calls the way the agent does, without a client.
 *
 * <p>A key is delivered (and recorded) when the focus mode is
 * {@link FocusMode#AGENT} or the client "really" has focus; otherwise it is
 * refused as {@link KeyResult#NOT_FOCUSED} and nothing is recorded.
 * {@link FocusMode#AGENT} on a mock configured without it is refused softly,
 * as on a client whose focus import was not found: the mode stays as it was
 * and the returned state says {@code available = false}.</p>
 *
 * <p>A key held with {@code holdKey} stays down until {@code releaseKey}: the mock has
 * no clock, so {@code maxHoldMs} is checked but never ends the hold. While it is down
 * every other key is refused as {@link KeyResult#KEY_HELD}.</p>
 */
final class MockKeyboard {

    private final boolean realFocusOnView;
    private final boolean agentAvailable;
    private final Consumer<String> keySink;
    private final Consumer<FocusMode> focusSink;
    private FocusMode mode;
    private OptionalInt heldKey = OptionalInt.empty();

    MockKeyboard(FocusMode initialMode, boolean realFocusOnView, boolean agentAvailable,
                 Consumer<String> keySink, Consumer<FocusMode> focusSink) {
        this.mode = Objects.requireNonNull(initialMode, "initialMode");
        this.realFocusOnView = realFocusOnView;
        this.agentAvailable = agentAvailable;
        this.keySink = Objects.requireNonNull(keySink, "keySink");
        this.focusSink = Objects.requireNonNull(focusSink, "focusSink");
    }

    synchronized KeyResult sendKey(int virtualKey, int holdMs) {
        checkRange("virtualKey", virtualKey, 0, KeyboardAPI.MAX_VIRTUAL_KEY);
        checkRange("holdMs", holdMs, 0, KeyboardAPI.MAX_HOLD_MS);
        KeyResult result = answerPress();
        if (result == KeyResult.SENT) {
            keySink.accept(virtualKey + "/" + holdMs);
        }
        return result;
    }

    synchronized KeyResult holdKey(int virtualKey, int maxHoldMs) {
        checkRange("virtualKey", virtualKey, 0, KeyboardAPI.MAX_VIRTUAL_KEY);
        checkRange("maxHoldMs", maxHoldMs, 1, KeyboardAPI.MAX_KEY_DOWN_MS);
        KeyResult result = answerPress();
        if (result == KeyResult.SENT) {
            heldKey = OptionalInt.of(virtualKey);
            keySink.accept(virtualKey + "/down");
        }
        return result;
    }

    synchronized boolean releaseKey() {
        if (heldKey.isEmpty()) {
            return false;
        }
        keySink.accept(heldKey.getAsInt() + "/up");
        heldKey = OptionalInt.empty();
        return true;
    }

    private KeyResult answerPress() {
        if (heldKey.isPresent()) {
            return KeyResult.KEY_HELD;
        }
        return mode == FocusMode.REAL && !realFocusOnView ? KeyResult.NOT_FOCUSED : KeyResult.SENT;
    }

    synchronized FocusState setFocusMode(FocusMode requested) {
        Objects.requireNonNull(requested, "mode");
        if (requested == FocusMode.AGENT && !agentAvailable) {
            return focusMode();
        }
        mode = requested;
        focusSink.accept(requested);
        return focusMode();
    }

    synchronized FocusState focusMode() {
        return new FocusState(mode, mode == FocusMode.AGENT, agentAvailable, realFocusOnView);
    }

    private static void checkRange(String name, int value, int min, int max) {
        if (value < min || value > max) {
            throw new IllegalArgumentException(name + " must be " + min + ".." + max + ", was " + value);
        }
    }
}
