package com.botwithus.bot.cli.gui.pages.groups;

import com.botwithus.bot.cli.CliContext;
import com.botwithus.bot.cli.TestContexts;
import com.botwithus.bot.cli.events.HostEvent.ScriptLoadFailed;
import com.botwithus.bot.cli.groups.GroupId;
import com.botwithus.bot.cli.gui.Controls;
import com.botwithus.bot.cli.gui.HostIni;
import com.botwithus.bot.cli.gui.Motion;
import com.botwithus.bot.cli.gui.UiFonts;
import com.botwithus.bot.cli.gui.usermode.board.LiveClientBoard;
import com.botwithus.bot.cli.scripts.AfterReload;
import com.botwithus.bot.core.sdn.InstalledScriptsLedger;
import com.botwithus.bot.core.sdn.SdnCatalogueRefresher;
import com.botwithus.bot.core.sdn.SdnCatalogueResult;
import com.botwithus.bot.core.sdn.SdnInstaller;

import imgui.ImFont;
import imgui.ImGui;
import imgui.ImGuiIO;
import imgui.flag.ImGuiBackendFlags;
import imgui.flag.ImGuiPopupFlags;
import imgui.internal.ImGuiContext;
import imgui.type.ImInt;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Clock;
import java.time.InstantSource;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

/**
 * When the Groups page loads the scripts folder, and what it then lists: the real
 * page, drawn headless, over the real model, board and context, with real JARs in
 * a folder of the test's own.
 *
 * <p>The command executor is a queue the test empties between frames, so a load
 * made while a frame is drawn would be one on the render thread.</p>
 */
class GroupsPageScriptListTest {

    private static final String SCRIPTS_DIR_PROPERTY = "botwithus.scripts.dir";
    private static final String UUID = "0123456789abcdef0123456789abcdef";
    /** In the folder from the start. */
    private static final String COOK = "Cook";
    private static final String MINER = "Miner";
    private static final float WIDTH = 1200f;
    private static final float HEIGHT = 800f;
    private static final float FRAME_SECONDS = 1f / 60f;
    /** Any non-zero id: there is no renderer to bind it. */
    private static final long FONT_TEXTURE = 7L;
    private static final double MID_JITTER = 0.5;
    private static final int FRAMES = 30;

    @TempDir
    Path dir;

    private final Queue<Runnable> commands = new ArrayDeque<>();
    /** Load passes over the scripts folder; every way to load it goes through the one counted here. */
    private final AtomicInteger loads = new AtomicInteger();
    private String previousScriptsDir;
    private ImGuiContext imgui;
    private FolderScripts jars;
    private CliContext ctx;
    private LiveGroupsModel model;
    private GroupsPage page;
    private GroupId group;

    @BeforeEach
    void openTheHost() throws IOException {
        Path scripts = dir.resolve("scripts");
        previousScriptsDir = System.getProperty(SCRIPTS_DIR_PROPERTY);
        System.setProperty(SCRIPTS_DIR_PROPERTY, scripts.toString());
        jars = new FolderScripts(scripts, dir.resolve("work"));
        jars.put(COOK, "1.0");
        ctx = spy(TestContexts.inDirInLine(dir, new PrintStream(OutputStream.nullOutputStream())));
        doAnswer(pass -> {
            loads.incrementAndGet();
            return pass.callRealMethod();
        }).when(ctx).loadScriptReport();
        group = TestContexts.createGroup(ctx, "Woodcutters");
        TestContexts.addMember(ctx, "Woodcutters", UUID);
        model = new LiveGroupsModel(ctx, board()::catalog, commands::add);
        page = new GroupsPage(controls(), model);
        runCommands();
        loads.set(0);
    }

    @AfterEach
    void closeTheHost() {
        ImGui.destroyContext(imgui);
        if (previousScriptsDir == null) {
            System.clearProperty(SCRIPTS_DIR_PROPERTY);
        } else {
            System.setProperty(SCRIPTS_DIR_PROPERTY, previousScriptsDir);
        }
    }

    @Test
    void anOpenPage_listsWhatIsLoaded_andLoadsNothing() {
        frames(FRAMES);

        assertEquals(0, loads.get(), "loads in " + FRAMES + " frames");
        assertEquals(List.of("Cook 1.0"), listed());
    }

    @Test
    void openingTheDialog_loadsOnce_howeverLongItStaysOpen() {
        openDialog();
        frames(FRAMES);

        assertTrue(isDialogOpen(), "the dialog is still open");
        assertEquals(1, loads.get(), "loads in " + FRAMES + " frames");
    }

    @Test
    void openingTheDialogAgain_loadsAgain() {
        openDialog();
        frames(1);
        openDialog();
        frames(1);

        assertEquals(2, loads.get());
    }

    @Test
    void aNewARebuiltAndARemovedJar_eachShowInTheOpenDialog() throws IOException {
        jars.put(MINER, "1.0");
        openDialog();
        frames(2);
        assertEquals(List.of("Cook 1.0", "Miner 1.0"), listed());

        jars.put(MINER, "2.0");
        openDialog();
        frames(2);
        assertEquals(List.of("Cook 1.0", "Miner 2.0"), listed());

        jars.remove(MINER);
        openDialog();
        frames(2);
        assertEquals(List.of("Cook 1.0"), listed());
    }

    @Test
    void aReload_showsInAnOpenPage_withoutALoadOfItsOwn() throws IOException {
        frames(1);
        jars.put(MINER, "1.0");

        ctx.reloadAllScripts(AfterReload.REGISTER_ONLY);
        frames(FRAMES);

        assertEquals(List.of("Cook 1.0", "Miner 1.0"), listed());
        assertEquals(1, loads.get(), "only the reload's own");
    }

    @Test
    void aReloadWhileTheDialogsLoadWaits_startsNoFurtherLoads() {
        openDialog();
        ctx.reloadAllScripts(AfterReload.REGISTER_ONLY);
        frames(FRAMES);

        assertEquals(2, loads.get(), "the reload's and the dialog's");
        assertTrue(commands.isEmpty(), "no load is waiting");
    }

    @Test
    void aBrokenJar_isReportedOncePerLoad() throws IOException {
        AtomicInteger reports = new AtomicInteger();
        ctx.getHostEvents().subscribe(event -> {
            switch (event) {
                case ScriptLoadFailed _ -> reports.incrementAndGet();
                default -> { }
            }
        });
        jars.putBroken("broken");

        openDialog();
        frames(FRAMES);
        TestContexts.flush(ctx);

        assertAll(
                () -> assertEquals(1, loads.get()),
                () -> assertEquals(1, reports.get()),
                () -> assertEquals(List.of("Cook 1.0"), listed()));
    }

    @Test
    void aScriptWithACategoryThisHostDoesNotKnow_isListedByName() throws IOException {
        jars.putFromLaterVersion(MINER);

        openDialog();
        frames(2);

        assertEquals(List.of("Cook 1.0", "Miner"), listed());
    }

    private void openDialog() {
        page.startDialog().open(group);
    }

    /** Draws {@code count} frames, letting the command executor catch up after each. */
    private void frames(int count) {
        for (int i = 0; i < count; i++) {
            int before = loads.get();
            ImGui.newFrame();
            ImGui.setNextWindowSize(WIDTH, HEIGHT);
            ImGui.begin("host");
            page.render();
            ImGui.end();
            ImGui.render();
            assertEquals(before, loads.get(), "a load on the render thread");
            runCommands();
        }
    }

    /** What the executor was asked for so far; what that asks for in turn waits for the next frame. */
    private void runCommands() {
        List<Runnable> waiting = List.copyOf(commands);
        commands.clear();
        waiting.forEach(Runnable::run);
    }

    private static boolean isDialogOpen() {
        return ImGui.isPopupOpen("", ImGuiPopupFlags.AnyPopup);
    }

    /** "Name version" of each script the page and its dialog list, by name; see {@link FolderScripts} on repeats. */
    private List<String> listed() {
        return model.catalog().stream()
                .map(entry -> (entry.info().name() + " " + entry.info().version()).strip())
                .distinct()
                .sorted()
                .toList();
    }

    private LiveClientBoard board() {
        SdnCatalogueRefresher catalogue = new SdnCatalogueRefresher(
                () -> new SdnCatalogueResult.Delivered(List.of(), false), Runnable::run,
                InstantSource.system(), () -> MID_JITTER);
        return new LiveClientBoard(ctx, id -> { }, Clock.systemUTC(), catalogue,
                new SdnInstaller(dir, new InstalledScriptsLedger(dir, InstantSource.system())), commands::add);
    }

    private Controls controls() {
        imgui = ImGui.createContext();
        HostIni.attach(Path.of("build", "groups-page-script-list-never-written.ini"));
        ImGuiIO io = ImGui.getIO();
        io.setDisplaySize(WIDTH, HEIGHT);
        io.setDeltaTime(FRAME_SECONDS);
        io.setBackendFlags(ImGuiBackendFlags.RendererHasVtxOffset);
        ImFont font = io.getFonts().addFontDefault();
        io.getFonts().getTexDataAsRGBA32(new ImInt(), new ImInt());
        io.getFonts().setTexID(FONT_TEXTURE);
        return new Controls(new UiFonts(font, font, font, font, font, font, font, font, font),
                Motion.full(Motion.FrameClock.imGui()));
    }
}
