package com.botwithus.bot.cli.gui.pages.groups;

import com.botwithus.bot.cli.gui.Controls;
import com.botwithus.bot.cli.gui.HostIni;
import com.botwithus.bot.cli.gui.Motion;
import com.botwithus.bot.cli.gui.UiFonts;

import imgui.ImFont;
import imgui.ImGui;
import imgui.ImGuiIO;
import imgui.flag.ImGuiBackendFlags;
import imgui.internal.ImGuiContext;
import imgui.type.ImInt;

import java.nio.file.Path;

/** An ImGui context with no window and no renderer, for drawing a page or a dialog in a test. */
final class HeadlessImGui implements AutoCloseable {

    private static final float WIDTH = 1200f;
    private static final float HEIGHT = 800f;
    private static final float FRAME_SECONDS = 1f / 60f;
    /** Any non-zero id: there is no renderer to bind it. */
    private static final long FONT_TEXTURE = 7L;

    private final ImGuiContext context = ImGui.createContext();
    private final Controls controls;
    private final float width;
    private final float height;

    HeadlessImGui() {
        this(WIDTH, HEIGHT);
    }

    HeadlessImGui(float width, float height) {
        this.width = width;
        this.height = height;
        HostIni.attach(Path.of("build", "groups-page-tests-never-written.ini"));
        ImGuiIO io = ImGui.getIO();
        io.setDisplaySize(width, height);
        io.setDeltaTime(FRAME_SECONDS);
        io.setBackendFlags(ImGuiBackendFlags.RendererHasVtxOffset);
        ImFont font = io.getFonts().addFontDefault();
        io.getFonts().getTexDataAsRGBA32(new ImInt(), new ImInt());
        io.getFonts().setTexID(FONT_TEXTURE);
        controls = new Controls(new UiFonts(font, font, font, font, font, font, font, font, font),
                Motion.full(Motion.FrameClock.imGui()));
    }

    Controls controls() {
        return controls;
    }

    /** One frame with {@code content} drawn in a window that fills it. */
    void frame(Runnable content) {
        ImGui.newFrame();
        ImGui.setNextWindowSize(width, height);
        ImGui.begin("host");
        content.run();
        ImGui.end();
        ImGui.render();
    }

    @Override
    public void close() {
        ImGui.destroyContext(context);
    }
}
