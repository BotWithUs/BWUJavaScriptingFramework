package com.botwithus.bot.cli.gui.usermode.board;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.ScriptCategory;
import com.botwithus.bot.cli.CliContext;
import com.botwithus.bot.cli.Connection;
import com.botwithus.bot.cli.TestContexts;
import com.botwithus.bot.cli.command.CommandRegistry;
import com.botwithus.bot.cli.gui.AnsiOutputBuffer;
import com.botwithus.bot.cli.gui.inspector.InspectorRequest;
import com.botwithus.bot.cli.gui.inspector.InspectorSubject;
import com.botwithus.bot.cli.gui.inspector.LiveInspectorSource;
import com.botwithus.bot.cli.gui.pages.dashboard.CommandConsole;
import com.botwithus.bot.cli.gui.pages.dashboard.LiveDashboardModel;
import com.botwithus.bot.cli.gui.pages.dashboard.RunnerRow;
import com.botwithus.bot.cli.gui.pages.dashboard.Scope;
import com.botwithus.bot.core.impl.ScriptManagerImpl;
import com.botwithus.bot.core.rpc.RpcMetrics;
import com.botwithus.bot.core.runtime.ScriptRunner;
import com.botwithus.bot.core.sdn.InstalledScriptsLedger;
import com.botwithus.bot.core.sdn.SdnCatalogueRefresher;
import com.botwithus.bot.core.sdn.SdnCatalogueResult;
import com.botwithus.bot.core.sdn.SdnInstaller;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Clock;
import java.time.InstantSource;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * A script this host cannot read in full, such as one built for a later version, costs
 * only its own details: the picker lists it beside the others. One with an unknown category, or
 * with settings or a UI that fail, also starts like them.
 * Over the real board, context and script runtime, with real JARs in a folder of the test's own.
 */
class UnreadableScriptDetailsTest {

    private static final String SCRIPTS_DIR_PROPERTY = "botwithus.scripts.dir";
    private static final String PIPE = "BotWithUs_14208";
    private static final String UUID = "0123456789abcdef0123456789abcdef";
    private static final String COOK = "Cook";
    private static final String MINER = "Miner";
    private static final String ODD = "Odd";
    private static final double MID_JITTER = 0.5;

    /** A way for a script's own code to fail when it is asked for its settings or its UI. */
    private enum Failure {
        AN_ERROR("""
                public java.util.List<ConfigField> getConfigFields() { throw new AssertionError("never"); }
                public ScriptUI getUI() { throw new AssertionError("never"); }
                """),
        A_CHECKED_EXCEPTION_IT_DOES_NOT_DECLARE("""
                public java.util.List<ConfigField> getConfigFields() {
                    return Script.<RuntimeException, java.util.List<ConfigField>>fail();
                }
                public ScriptUI getUI() { return Script.<RuntimeException, ScriptUI>fail(); }
                @SuppressWarnings("unchecked")
                private static <E extends Throwable, T> T fail() throws E {
                    throw (E) new java.io.IOException("never");
                }
                """),
        A_LIST_THAT_CANNOT_BE_READ("""
                public java.util.List<ConfigField> getConfigFields() {
                    return new java.util.AbstractList<ConfigField>() {
                        public ConfigField get(int index) { throw new IllegalStateException("never"); }
                        public int size() { throw new IllegalStateException("never"); }
                    };
                }
                """);

        private final String members;

        Failure(String members) {
            this.members = members;
        }
    }

    /** Not an {@link OutOfMemoryError}, which JUnit does not let a test expect. */
    private static final String FAILS_WITH_THE_JVM = """
            public java.util.List<ConfigField> getConfigFields() { throw new InternalError("never"); }
            """;

    @TempDir
    Path dir;

    private final Queue<Runnable> commands = new ArrayDeque<>();
    private final ExecutorService console = Executors.newSingleThreadExecutor();
    private String previousScriptsDir;
    private BuiltScripts built;
    private CliContext ctx;
    private Connection conn;
    private LiveClientBoard board;

    @BeforeEach
    void openTheHost() throws IOException {
        Path scripts = dir.resolve("scripts");
        previousScriptsDir = System.getProperty(SCRIPTS_DIR_PROPERTY);
        System.setProperty(SCRIPTS_DIR_PROPERTY, scripts.toString());
        built = new BuiltScripts(scripts, dir.resolve("work"));
        built.put(COOK);
        ctx = spy(TestContexts.inDirInLine(dir, new PrintStream(OutputStream.nullOutputStream())));
        conn = TestContexts.connectIdentified(ctx, PIPE, UUID, "Oakheart");
        when(conn.getRpc().getMetrics()).thenReturn(new RpcMetrics());
        SdnCatalogueRefresher catalogue = new SdnCatalogueRefresher(
                () -> new SdnCatalogueResult.Delivered(List.of(), false), Runnable::run,
                InstantSource.system(), () -> MID_JITTER);
        board = new LiveClientBoard(ctx, id -> { }, Clock.systemUTC(), catalogue,
                new SdnInstaller(dir, new InstalledScriptsLedger(dir, InstantSource.system())), commands::add);
    }

    @AfterEach
    void closeTheHost() {
        conn.getRuntime().stopAll();
        console.shutdownNow();
        if (previousScriptsDir == null) {
            System.clearProperty(SCRIPTS_DIR_PROPERTY);
        } else {
            System.setProperty(SCRIPTS_DIR_PROPERTY, previousScriptsDir);
        }
    }

    // ── The list ──

    @Test
    void aCategoryThisHostDoesNotKnow_readsAsUncategorized_andCostsNothingElse() throws IOException {
        built.putWithLaterCategory(ODD);

        assertEquals(List.of(readable(COOK, ScriptCategory.MINING), readable(ODD, ScriptCategory.UNCATEGORIZED)),
                listed());
    }

    @Test
    void withAnUnknownCategoryInTheFolder_eachLoadStillFollowsTheFolder() throws IOException {
        built.putWithLaterCategory(ODD);
        assertEquals(List.of(COOK, ODD), listedNames());

        built.put(MINER);
        assertEquals(List.of(COOK, MINER, ODD), listedNames());

        built.remove(COOK);
        assertEquals(List.of(MINER, ODD), listedNames());
    }

    @Test
    void settingsAndAUiThatDoNotLink_readAsNone() throws IOException {
        built.putWithLaterSettingsAndUi(ODD);

        assertEquals(List.of(readable(COOK, ScriptCategory.MINING), readable(ODD, ScriptCategory.MINING)), listed());
    }

    @Test
    void anotherDetailThatCannotBeRead_leavesTheScriptItsName() throws IOException {
        built.putWithUnreadableAuthor(ODD);

        assertEquals(List.of(readable(COOK, ScriptCategory.MINING), ScriptInfo.of(null, ODD, 0, false)), listed());
    }

    // ── Starting one from its row ──

    @Test
    void aScriptWithAnUnknownCategory_startsFromItsRow_andShowsOnItsClient() throws IOException {
        built.putWithLaterCategory(ODD);

        ScriptRunner runner = started(ODD);

        assertAll(
                () -> assertEquals(BuiltScripts.classNameOf(ODD), runner.getScript().getClass().getName()),
                () -> assertEquals(List.of(readable(ODD, ScriptCategory.UNCATEGORIZED)), clientRows()),
                () -> assertEquals(readable(ODD, ScriptCategory.UNCATEGORIZED), inspected(ODD)),
                () -> assertEquals(ScriptCategory.UNCATEGORIZED, onTheDashboard().category()),
                () -> assertEquals(ScriptCategory.UNCATEGORIZED, toldToOtherScripts()));
    }

    @Test
    void aScriptWhoseSettingsAndUiDoNotLink_startsFromItsRow_andShowsOnItsClient() throws IOException {
        built.putWithLaterSettingsAndUi(ODD);

        ScriptRunner runner = started(ODD);

        assertAll(
                () -> assertEquals(List.of(readable(ODD, ScriptCategory.MINING)), clientRows()),
                () -> assertEquals(readable(ODD, ScriptCategory.MINING), inspected(ODD)),
                () -> assertDoesNotThrow(() -> InspectorRequest.forClientScript(runner)),
                () -> assertEquals(ODD, onTheDashboard().ref().script()));
    }

    // ── Settings or a UI that fail in the script's own code ──

    @ParameterizedTest
    @EnumSource(Failure.class)
    void settingsOrAUiThatFail_readAsNone_inThePicker(Failure failure) throws IOException {
        built.putWith(ODD, failure.members);

        assertEquals(List.of(readable(COOK, ScriptCategory.MINING), readable(ODD, ScriptCategory.MINING)), listed());
    }

    @ParameterizedTest
    @EnumSource(Failure.class)
    void aScriptWhoseSettingsOrUiFail_showsOnItsClient(Failure failure) throws IOException {
        built.putWith(ODD, failure.members);

        ScriptRunner runner = registered(ODD);

        assertAll(
                () -> assertEquals(List.of(readable(ODD, ScriptCategory.MINING)), clientRows()),
                () -> assertEquals(readable(ODD, ScriptCategory.MINING), inspected(ODD)),
                () -> assertDoesNotThrow(() -> InspectorRequest.forClientScript(runner)),
                () -> assertTrue(onTheDashboard().hasSettings(), "its Settings button stays enabled"));
    }

    @Test
    void anErrorOfTheJvm_isLetThroughEverywhere() throws IOException {
        built.putWith(ODD, FAILS_WITH_THE_JVM);

        ScriptRunner runner = registered(ODD);

        assertAll(
                () -> assertThrows(InternalError.class, this::load),
                () -> assertThrows(InternalError.class, this::clientRows),
                () -> assertThrows(InternalError.class, () -> inspected(ODD)),
                () -> assertThrows(InternalError.class, () -> InspectorRequest.forClientScript(runner)),
                () -> assertThrows(InternalError.class, this::onTheDashboard));
    }

    // ── A name that cannot be read: such a script can never be registered ──

    @Test
    void aScriptWhoseNameCannotBeRead_isListedByItsClass_andPickingItStartsNothing() throws IOException {
        pickingStartsNothing(built.withoutName(ODD));
    }

    @Test
    void aScriptWhoseAnnotationsCannotBeRead_isListedByItsClass_andPickingItStartsNothing() throws IOException {
        pickingStartsNothing(built.withTwoManifests(ODD));
    }

    @Test
    void pickingAScriptWhoseNameCannotBeRead_neverStartsAnotherListedUnderTheSameName() throws IOException {
        built.put(BuiltScripts.classNameOf(ODD));
        BotScript namesake = scriptOf(ctx.loadScripts(), BuiltScripts.classNameOf(ODD));
        doReturn(List.of(built.withoutName(ODD), namesake)).when(ctx).loadScripts();
        load();

        start(board.catalog().getFirst());
        assertEquals(List.of(), conn.getRuntime().getRunners());

        start(board.catalog().getLast());
        assertEquals(List.of(namesake), conn.getRuntime().getRunners().stream().map(ScriptRunner::getScript).toList());
    }

    @Test
    void afterTheListShifts_aRowStillStartsItsOwnScript() throws IOException {
        built.put(MINER);
        List<BotScript> loaded = ctx.loadScripts().stream().distinct().toList();
        BotScript cook = scriptOf(loaded, COOK);
        BotScript miner = scriptOf(loaded, MINER);
        doReturn(List.of(cook, miner)).when(ctx).loadScripts();
        load();
        ScriptEntry minerRow = row(MINER);
        doReturn(List.of(built.withoutName(ODD), cook, miner)).when(ctx).loadScripts();
        load();

        start(minerRow);

        assertEquals(List.of(miner), conn.getRuntime().getRunners().stream().map(ScriptRunner::getScript).toList());
    }

    private void pickingStartsNothing(BotScript unreadable) {
        List<BotScript> loaded = ctx.loadScripts();
        doReturn(List.of(unreadable, loaded.getFirst())).when(ctx).loadScripts();
        load();

        assertEquals(List.of(COOK, BuiltScripts.classNameOf(ODD)), names(board.catalog()));
        start(row(BuiltScripts.classNameOf(ODD)));

        assertEquals(List.of(), conn.getRuntime().getRunners());
    }

    // ── What each screen says ──

    private static ScriptInfo readable(String name, ScriptCategory category) {
        return new ScriptInfo(name, BuiltScripts.AUTHOR, BuiltScripts.VERSION, category,
                BuiltScripts.DESCRIPTION, 0, false);
    }

    private static BotScript scriptOf(List<BotScript> scripts, String name) {
        return scripts.stream()
                .filter(script -> script.getClass().getName().equals(BuiltScripts.classNameOf(name)))
                .findFirst().orElseThrow();
    }

    /** What the picker offers after a new load, by name; each script once, see {@link BuiltScripts}. */
    private List<ScriptInfo> listed() {
        load();
        return board.catalog().stream().map(ScriptEntry::info).distinct()
                .sorted((a, b) -> a.name().compareTo(b.name())).toList();
    }

    private List<String> listedNames() {
        load();
        return names(board.catalog());
    }

    private static List<String> names(List<ScriptEntry> entries) {
        return entries.stream().map(entry -> entry.info().name()).distinct().sorted().toList();
    }

    private ScriptEntry row(String name) {
        return board.catalog().stream().filter(entry -> entry.info().name().equals(name)).findFirst().orElseThrow();
    }

    /** Registered as on connecting, without the picker, and not started. */
    private ScriptRunner registered(String name) {
        return conn.getRuntime().registerScript(scriptOf(ctx.loadScripts(), name));
    }

    private ScriptRunner started(String name) {
        load();
        start(row(name));
        ScriptRunner runner = conn.getRuntime().findRunner(name);
        assertTrue(runner.isRunning());
        return runner;
    }

    private void start(ScriptEntry row) {
        board.actions().startScript(board.clients().getFirst().id(), row);
    }

    private List<ScriptInfo> clientRows() {
        return board.clients().getFirst().scripts().stream().map(ScriptRow::script).toList();
    }

    private ScriptInfo inspected(String name) {
        return new LiveInspectorSource(ctx).resolve(new InspectorSubject.ClientScript(PIPE, name))
                .orElseThrow().script();
    }

    private RunnerRow onTheDashboard() {
        CommandConsole commandConsole = new CommandConsole(new AnsiOutputBuffer(), new CommandRegistry(), console,
                ctx, () -> { });
        LiveDashboardModel model = new LiveDashboardModel(ctx, commandConsole, "scripts/", runner -> { },
                board.actions(), InstantSource.system());
        return model.view(Scope.ALL).runners().getFirst();
    }

    /** The category a script on the client is told when it asks which scripts there are. */
    private ScriptCategory toldToOtherScripts() {
        return new ScriptManagerImpl(conn.getRuntime()).listAll().getFirst().category();
    }

    /** Asks for a load, as opening the picker does, and lets the command executor run it. */
    private void load() {
        board.catalog();
        Runnable command;
        while ((command = commands.poll()) != null) {
            command.run();
        }
    }
}
