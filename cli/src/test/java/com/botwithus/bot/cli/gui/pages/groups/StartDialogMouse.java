package com.botwithus.bot.cli.gui.pages.groups;

import com.botwithus.bot.cli.gui.Controls;

import imgui.ImGui;
import imgui.flag.ImGuiMouseButton;

/**
 * The mouse over the Start script dialog of a {@link HeadlessImGui}: each press and
 * each release is an input event of its own, with a frame drawn after it.
 */
final class StartDialogMouse {

    /** The dialog's height and its rows', in font sizes, as the dialog lays itself out. */
    private static final float HEIGHT_EM = 40f;
    private static final float ROW_EM = 2.933f;
    /** How far left of the dialog's middle the "Also start" choice is, in font sizes. */
    private static final float CHOICE_LEFT_EM = 15f;
    private static final float HALF = 0.5f;

    private final GroupWidgets w;
    private final Runnable frame;
    private int doubleClicks;

    /** @param frame draws one frame; it calls {@link #watch} inside it */
    StartDialogMouse(Controls controls, Runnable frame) {
        this.w = new GroupWidgets(controls);
        this.frame = frame;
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

    /** Moves to the middle of row {@code index}, in a list that is not scrolled. */
    void toRow(int index) {
        to(rowTop(index) + rowHeight() * HALF);
    }

    /** Moves to {@code offset} pixels below the top edge of row {@code index}; above it when negative. */
    void toRowEdge(int index, float offset) {
        to(rowTop(index) + offset);
    }

    /** Moves to {@code offset} pixels above the dialog's footer, over the left one of the busy clients' two choices. */
    void toChoice(float offset) {
        to(centreX() - w.fs() * CHOICE_LEFT_EM, footerTop() - offset);
    }

    /** How far the footer's top edge is below the top edge of the list. */
    float listToFooter() {
        return footerTop() - rowTop(0);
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
     * A press and a release, then a frame with neither: a dialog that the release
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

    /** Draws frames until the next press is too late to make a double click with the last one. */
    void waitOutDoubleClick() {
        double until = ImGui.getTime() + 2 * ImGui.getIO().getMouseDoubleClickTime();
        while (ImGui.getTime() < until) {
            frame.run();
        }
    }

    private void to(float y) {
        to(centreX(), y);
    }

    private void to(float x, float y) {
        ImGui.getIO().addMousePosEvent(x, y);
        frame.run();
    }

    private static float centreX() {
        return ImGui.getIO().getDisplaySizeX() * HALF;
    }

    private float rowTop(int index) {
        float header = w.m().u(4) + w.m().controlHeight() + w.m().u(3) + w.m().controlHeight() + w.m().u(3);
        return (ImGui.getIO().getDisplaySizeY() - dialogHeight()) * HALF + header + 1f + index * rowHeight();
    }

    private float footerTop() {
        float footer = w.m().u(3) * 2f + w.m().controlHeight();
        return (ImGui.getIO().getDisplaySizeY() + dialogHeight()) * HALF - footer;
    }

    private float dialogHeight() {
        return Math.min(w.fs() * HEIGHT_EM, ImGui.getIO().getDisplaySizeY() - w.m().u(5) * 2f);
    }

    private float rowHeight() {
        return w.fs() * ROW_EM;
    }
}
