package com.botwithus.bot.cli.gui;

import imgui.ImGui;
import imgui.flag.ImGuiMouseButton;

/**
 * Clicks on a {@link HeadlessUi} at a chosen pace. Time passes by drawing frames of a set length,
 * so a test never sleeps.
 */
public final class TimedMouse {

    /** Within a double-click. */
    public static final float FAST = 0.15f;
    /** Longer than any double-click. */
    public static final float PAUSE = 1f;
    private static final float FRAME = 1f / 60f;
    private static final float SLOW_FRAME = 1f;
    private static final float HOLD = 0.05f;

    /** A point on the screen. */
    public record Spot(float x, float y) { }

    private final HeadlessUi screen;

    public TimedMouse(HeadlessUi screen) {
        this.screen = screen;
    }

    /** Presses and releases at {@code at}; the next press can come {@code interval} after this one. */
    public void click(Spot at, float interval) {
        ImGui.getIO().addMousePosEvent(at.x(), at.y());
        screen.frame();
        button(true);
        screen.frame();
        pass(HOLD);
        button(false);
        screen.frame();
        pass(interval - HOLD);
    }

    /** Clicks where the mouse is, with the press and the release both made during one slow frame. */
    public void clickDuringASlowFrame() {
        button(true);
        button(false);
        ImGui.getIO().setDeltaTime(SLOW_FRAME);
        screen.frame();
        ImGui.getIO().setDeltaTime(FRAME);
        pass(PAUSE);
    }

    /** Draws frames until {@code seconds} have passed. */
    public void pass(float seconds) {
        for (float t = 0f; t < seconds; t += FRAME) {
            screen.frame();
        }
    }

    private static void button(boolean isDown) {
        ImGui.getIO().addMouseButtonEvent(ImGuiMouseButton.Left, isDown);
    }
}
