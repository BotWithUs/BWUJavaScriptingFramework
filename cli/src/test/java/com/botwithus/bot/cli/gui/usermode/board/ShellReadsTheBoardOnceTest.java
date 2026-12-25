package com.botwithus.bot.cli.gui.usermode.board;

import com.botwithus.bot.api.runtime.ScriptHealth;
import com.botwithus.bot.cli.CliContext;
import com.botwithus.bot.cli.Connection;
import com.botwithus.bot.cli.gui.AppMode;
import com.botwithus.bot.cli.gui.Controls;
import com.botwithus.bot.cli.gui.HostIni;
import com.botwithus.bot.cli.gui.Motion;
import com.botwithus.bot.cli.gui.Shell;
import com.botwithus.bot.cli.gui.UiFonts;
import com.botwithus.bot.cli.gui.inspector.InspectorDock;
import com.botwithus.bot.cli.gui.inspector.InspectorState;
import com.botwithus.bot.cli.gui.nav.PageRegistry;
import com.botwithus.bot.cli.gui.notify.NotificationOverlay;
import com.botwithus.bot.cli.gui.pages.ClientsPage;
import com.botwithus.bot.cli.gui.scriptui.AssertRouter;
import com.botwithus.bot.cli.gui.scriptui.ScriptUiRenderer;
import com.botwithus.bot.cli.gui.scriptui.TypedChars;
import com.botwithus.bot.cli.gui.usermode.UserModeRenderer;
import com.botwithus.bot.core.runtime.RunnerLiveness;
import com.botwithus.bot.core.runtime.ScriptProfiler;
import com.botwithus.bot.core.runtime.ScriptRunner;
import com.botwithus.bot.core.runtime.ScriptRuntime;
import com.botwithus.bot.core.sdn.InstalledScriptsLedger;
import com.botwithus.bot.core.sdn.SdnCatalogueRefresher;
import com.botwithus.bot.core.sdn.SdnCatalogueResult;
import com.botwithus.bot.core.sdn.SdnInstaller;

import imgui.ImFont;
import imgui.ImGui;
import imgui.ImGuiIO;
import imgui.flag.ImGuiBackendFlags;
import imgui.internal.ImGuiContext;
import imgui.type.ImInt;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.InstantSource;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The real shell over the real board, headless. The Clients page, the status bar
 * and, in Advanced mode, the sidebar's badge all ask for the clients in every
 * frame; the runner's profiler, read once per building of its row, counts how
 * often the board did the work.
 */
class ShellReadsTheBoardOnceTest {

    private static final float WIDTH = 1200f;
    private static final float HEIGHT = 800f;
    private static final float FRAME_SECONDS = 1f / 60f;
    /** Any non-zero id: there is no renderer to bind it. */
    private static final long FONT_TEXTURE = 7L;
    private static final double MID_JITTER = 0.5;
    private static final int FRAMES = 3;

    @TempDir
    Path tempDir;

    private ImGuiContext context;
    private ScriptUiRenderer scriptUis;
    private ScriptRunner runner;
    private LiveClientBoard board;
    private Shell shell;

    @BeforeEach
    void setUp() {
        context = ImGui.createContext();
        ImGuiIO io = ImGui.getIO();
        HostIni.attach(Path.of("build", "shell-reads-the-board-once-never-written.ini"));
        io.setDisplaySize(WIDTH, HEIGHT);
        io.setDeltaTime(FRAME_SECONDS);
        io.setBackendFlags(ImGuiBackendFlags.RendererHasVtxOffset);
        ImFont font = io.getFonts().addFontDefault();
        io.getFonts().getTexDataAsRGBA32(new ImInt(), new ImInt());
        io.getFonts().setTexID(FONT_TEXTURE);
        Controls ui = new Controls(new UiFonts(font, font, font, font, font, font, font, font, font),
                Motion.full(Motion.FrameClock.imGui()));
        scriptUis = ScriptUiRenderer.withControls(AssertRouter.install(), new TypedChars(), ui);
        runner = runningScript();
        board = boardShowing(runner);
        InspectorDock inspector = new InspectorDock(ui, new InspectorState(InstantSource.system()),
                subject -> Optional.empty(), scriptUis);
        ClientsPage clients = new ClientsPage(new UserModeRenderer(ui, inspector.state()), board);
        shell = new Shell(ui, new PageRegistry(List.of(clients)), inspector,
                new NotificationOverlay(Clock.systemUTC()));
    }

    @AfterEach
    void tearDown() {
        scriptUis.close();
        ImGui.destroyContext(context);
    }

    // Fails with 2 a frame in Normal mode and 3 in Advanced if the shell does not mark its frames.
    @ParameterizedTest
    @EnumSource(AppMode.class)
    void everyFrame_buildsTheCardsOnce_howeverManyPartsOfTheShellReadThem(AppMode mode) {
        for (int frame = 1; frame <= FRAMES; frame++) {
            ImGui.newFrame();
            assertEquals(mode, shell.render(mode, board, toast -> { }));
            ImGui.render();
            verify(runner, times(frame)).getProfiler();
        }
    }

    private LiveClientBoard boardShowing(ScriptRunner script) {
        ScriptRuntime runtime = mock(ScriptRuntime.class);
        when(runtime.getRunners()).thenReturn(List.of(script));
        Connection conn = mock(Connection.class);
        when(conn.getName()).thenReturn("BotWithUs_14208");
        when(conn.getRuntime()).thenReturn(runtime);
        when(conn.isAlive()).thenReturn(true);
        BoardRegistry registry = new BoardRegistry(Clock.systemUTC());
        CliContext ctx = mock(CliContext.class);
        when(ctx.getConnections()).thenReturn(List.of(conn));
        when(ctx.getClientRegistry()).thenReturn(registry.registry);
        registry.open(conn);
        SdnCatalogueRefresher catalogue = new SdnCatalogueRefresher(
                () -> new SdnCatalogueResult.Delivered(List.of(), false), Runnable::run,
                InstantSource.system(), () -> MID_JITTER);
        return new LiveClientBoard(ctx, id -> { }, Clock.systemUTC(), catalogue,
                new SdnInstaller(tempDir, new InstalledScriptsLedger(tempDir, InstantSource.system())),
                task -> { });
    }

    private static ScriptRunner runningScript() {
        ScriptRunner script = mock(ScriptRunner.class);
        RunnerLiveness liveness = new RunnerLiveness();
        when(script.getScriptName()).thenReturn("Walk to Flag");
        when(script.isRunning()).thenReturn(true);
        when(script.lastStartedAt()).thenReturn(Instant.now());
        when(script.livenessState()).thenReturn(liveness);
        when(script.liveness()).thenReturn(liveness.get());
        when(script.health()).thenReturn(ScriptHealth.HEALTHY);
        when(script.getProfiler()).thenReturn(new ScriptProfiler());
        return script;
    }
}
