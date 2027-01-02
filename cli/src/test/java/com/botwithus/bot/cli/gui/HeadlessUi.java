package com.botwithus.bot.cli.gui;

import imgui.ImFont;
import imgui.ImGui;
import imgui.ImGuiIO;
import imgui.flag.ImGuiBackendFlags;
import imgui.flag.ImGuiMouseButton;
import imgui.flag.ImGuiWindowFlags;
import imgui.internal.ImGuiContext;
import imgui.type.ImInt;

import java.nio.file.Path;
import java.util.function.Function;

/** Draws a part of a page with no window and no renderer, and clicks on it as a user does. */
public final class HeadlessUi implements AutoCloseable {

    private static final float WIDTH = 1200f;
    private static final float HEIGHT = 800f;
    private static final float FRAME_SECONDS = 1f / 60f;
    /** Any non-zero id: there is no renderer to bind it. */
    private static final long FONT_TEXTURE = 7L;
    private static final int HOST_FLAGS = ImGuiWindowFlags.NoDecoration | ImGuiWindowFlags.NoBackground
            | ImGuiWindowFlags.NoSavedSettings;

    private final ImGuiContext context;
    private final Controls ui;
    private final Runnable body;

    /** @param body draws the part, at screen positions of its own */
    public HeadlessUi(Function<Controls, Runnable> body) {
        context = ImGui.createContext();
        ImGuiIO io = ImGui.getIO();
        HostIni.attach(Path.of("build", "headless-ui-never-written.ini"));
        io.setDisplaySize(WIDTH, HEIGHT);
        io.setDeltaTime(FRAME_SECONDS);
        io.setBackendFlags(ImGuiBackendFlags.RendererHasVtxOffset);
        ImFont font = io.getFonts().addFontDefault();
        io.getFonts().getTexDataAsRGBA32(new ImInt(), new ImInt());
        io.getFonts().setTexID(FONT_TEXTURE);
        ui = new Controls(new UiFonts(font, font, font, font, font, font, font, font, font),
                Motion.full(Motion.FrameClock.imGui()));
        this.body = body.apply(ui);
    }

    public Controls ui() {
        return ui;
    }

    /** Hover, press, release at ({@code x}, {@code y}), after a frame with the mouse already there. */
    public void click(float x, float y) {
        mouse(x, y, false);
        frame();
        frame();
        mouse(x, y, true);
        frame();
        mouse(x, y, false);
        frame();
    }

    /** Draws one frame with the input sent since the last one. */
    public void frame() {
        ImGui.newFrame();
        ImGui.setNextWindowPos(0f, 0f);
        ImGui.setNextWindowSize(WIDTH, HEIGHT);
        ImGui.begin("host", HOST_FLAGS);
        body.run();
        ImGui.end();
        ImGui.render();
    }

    private static void mouse(float x, float y, boolean isDown) {
        ImGuiIO io = ImGui.getIO();
        io.addMousePosEvent(x, y);
        io.addMouseButtonEvent(ImGuiMouseButton.Left, isDown);
    }

    @Override
    public void close() {
        ImGui.destroyContext(context);
    }
}
