package com.botwithus.bot.cli.gui.pages.groups;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.cli.CliContext;
import com.botwithus.bot.cli.TestContexts;
import com.botwithus.bot.cli.events.HostEvent.ScriptLoadFailed;
import com.botwithus.bot.cli.groups.GroupId;
import com.botwithus.bot.cli.gui.usermode.board.LiveClientBoard;
import com.botwithus.bot.cli.scripts.AfterReload;
import com.botwithus.bot.core.runtime.LoadReport;
import com.botwithus.bot.core.runtime.ScriptLoadResult;
import com.botwithus.bot.core.sdn.InstalledScriptsLedger;
import com.botwithus.bot.core.sdn.SdnCatalogueRefresher;
import com.botwithus.bot.core.sdn.SdnCatalogueResult;
import com.botwithus.bot.core.sdn.SdnInstaller;

import imgui.ImGui;
import imgui.flag.ImGuiPopupFlags;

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
import static org.mockito.Mockito.doReturn;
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
    private static final double MID_JITTER = 0.5;
    private static final int FRAMES = 30;

    @TempDir
    Path dir;

    private final Queue<Runnable> commands = new ArrayDeque<>();
    /** Load passes over the scripts folder; every way to load it goes through the one counted here. */
    private final AtomicInteger loads = new AtomicInteger();
    private String previousScriptsDir;
    private HeadlessImGui imgui;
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
        imgui = new HeadlessImGui();
        page = new GroupsPage(imgui.controls(), model);
        runCommands();
        loads.set(0);
    }

    @AfterEach
    void closeTheHost() {
        imgui.close();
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

    @Test
    void aScriptWithNoNameInItsManifest_isListedByItsClass_andNotStarted() throws IOException {
        aLoadFound(jars.unreadableWithoutName(MINER));

        assertListedByClass_andNotStarted("miner.Script", "miner.Script 1.0");
    }

    @Test
    void aScriptWithAnAnnotationThatFailsToLoad_isListedByItsClass_andNotStarted() throws IOException {
        aLoadFound(jars.unreadableWithFailingAnnotation(MINER));

        assertListedByClass_andNotStarted("miner.Script", "miner.Script");
    }

    @Test
    void aScriptWithTwoManifests_isListedByItsClass_andNotStarted() throws IOException {
        aLoadFound(jars.unreadableWithTwoManifests(MINER));

        assertListedByClass_andNotStarted("miner.Script", "miner.Script");
    }

    @Test
    void aScriptInAClassThatIsMissing_isListedByItsClass_andNotStarted() throws IOException {
        aLoadFound(jars.unreadableNested(MINER));

        assertListedByClass_andNotStarted("miner.Outer$Script", "miner.Outer$Script");
    }

    @Test
    void aDoubleClickOnAScriptThatCannotBeRead_isRefusedLikeAnyOtherStart() throws IOException {
        aLoadFound(jars.unreadableWithoutName(MINER));
        openDialog();
        frames(2);
        StartDialogMouse mouse = new StartDialogMouse(imgui.controls(), () -> frames(1));
        mouse.toRow(0);

        mouse.click();
        assertTrue(model.notice().isEmpty(), "one click starts nothing");
        mouse.click();

        assertEquals(List.of(), ctx.getStartWhenBackQueue().all());
        assertTrue(model.notice().filter(Notice::isProblem).isPresent(), "the user is told");
    }

    /** Makes {@code script} all that the last load found, whether or not the loader would let it through. */
    private void aLoadFound(BotScript script) {
        ScriptLoadResult result = ScriptLoadResult.success(dir.resolve("miner.jar"), script, List.of());
        doReturn(new LoadReport(List.of(result))).when(ctx).getLastLoadReport();
    }

    /** A start left waiting for a name no client can register would wait for ever. */
    private void assertListedByClass_andNotStarted(String className, String listed) {
        openDialog();
        frames(2);
        assertEquals(List.of(listed), listed());

        model.startScript(group, className, BusyChoice.SWITCH);
        frames(1);

        assertEquals(List.of(), ctx.getStartWhenBackQueue().all());
        assertTrue(model.notice().filter(Notice::isProblem).isPresent(), "the user is told");
    }

    private void openDialog() {
        int before = loads.get();
        page.startDialog().open(group);
        assertEquals(before, loads.get(), "a load on the render thread");
    }

    /** Draws {@code count} frames, letting the command executor catch up after each. */
    private void frames(int count) {
        for (int i = 0; i < count; i++) {
            int before = loads.get();
            imgui.frame(page::render);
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
}
