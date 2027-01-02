package com.botwithus.bot.cli.gui.usermode;

import imgui.ImGui;
import imgui.ImGuiIO;
import imgui.flag.ImGuiConfigFlags;
import imgui.flag.ImGuiMouseButton;

/**
 * The mouse over a page drawn without a window: each move, press and release is an
 * input event of its own, with a frame drawn after it. Clicks that follow each other
 * are therefore fast; {@link #waitOutDoubleClick} makes the next one slow.
 */
final class PickerMouse {

    private final Runnable frame;
    private int doubleClicks;

    /** @param frame draws one frame, and calls {@link #watch} inside it */
    PickerMouse(Runnable frame) {
        this.frame = frame;
        ImGui.getIO().addConfigFlags(ImGuiConfigFlags.NavEnableKeyboard);
    }

    /** Counts the double clicks ImGui reports. Call once in every frame. */
    void watch() {
        if (ImGui.isMouseDoubleClicked(ImGuiMouseButton.Left)) {
            doubleClicks++;
        }
    }

    /** How many double clicks of the left button ImGui has reported, wherever they landed. */
    int doubleClicks() {
        return doubleClicks;
    }

    void forgetDoubleClicks() {
        doubleClicks = 0;
    }

    void to(float x, float y) {
        ImGui.getIO().addMousePosEvent(x, y);
        frame.run();
    }

    void press(int button) {
        ImGui.getIO().addMouseButtonEvent(button, true);
        frame.run();
    }

    void release(int button) {
        ImGui.getIO().addMouseButtonEvent(button, false);
        frame.run();
    }

    /**
     * A press and a release, then a frame with neither: a popup that the release
     * opened takes the mouse only from its second frame on.
     */
    void click(int button) {
        press(button);
        release(button);
        frame.run();
    }

    void click() {
        click(ImGuiMouseButton.Left);
    }

    /** Turns the wheel towards the user, which scrolls what is under the pointer down. */
    void wheelDown(int notches) {
        for (int i = 0; i < notches; i++) {
            ImGui.getIO().addMouseWheelEvent(0f, -1f);
            frame.run();
        }
        frame.run();
    }

    /** Draws one long frame, after which the next press is too late to make a double click with the last. */
    void waitOutDoubleClick() {
        ImGuiIO io = ImGui.getIO();
        float normal = io.getDeltaTime();
        io.setDeltaTime(2 * io.getMouseDoubleClickTime());
        frame.run();
        io.setDeltaTime(normal);
    }
}
