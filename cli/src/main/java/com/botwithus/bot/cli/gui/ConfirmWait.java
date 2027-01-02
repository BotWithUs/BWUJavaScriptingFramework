package com.botwithus.bot.cli.gui;

import imgui.ImGui;
import imgui.ImGuiIO;
import imgui.flag.ImGuiMouseButton;

/**
 * The short wait before a confirm button takes a press. The confirm appears
 * near the button that asked, so without it the rest of a double-click would
 * answer the question. A page {@linkplain #start starts} it with each question.
 *
 * <p>Render thread only.</p>
 */
public final class ConfirmWait {

    /** Windows' default double-click time, which is longer than Dear ImGui's own. */
    private static final float WAIT_SECONDS = 0.5f;
    /**
     * The most one frame takes off the wait. Dear ImGui hands over queued input
     * in steps, so a press made during a slow frame can arrive a frame after it.
     */
    private static final float MAX_COUNTED_FRAME_SECONDS = 0.1f;

    private float secondsLeft;

    public void start() {
        secondsLeft = WAIT_SECONDS;
    }

    /**
     * Counts down by this frame. Call once a frame, before anything is drawn.
     * A press that comes too early starts the wait again. A press made during a
     * slow frame arrives with that frame or soon after it, so it is judged by the
     * time before this frame, and a slow frame counts only in part.
     */
    public void passFrame() {
        if (isOver()) {
            return;
        }
        ImGuiIO io = ImGui.getIO();
        secondsLeft = ImGui.isMouseClicked(ImGuiMouseButton.Left) ? WAIT_SECONDS
                : secondsLeft - Math.min(io.getDeltaTime(), MAX_COUNTED_FRAME_SECONDS);
    }

    /** Whether the confirm takes a press now, rather than the rest of a double-click. */
    public boolean isOver() {
        return secondsLeft <= 0f;
    }
}
