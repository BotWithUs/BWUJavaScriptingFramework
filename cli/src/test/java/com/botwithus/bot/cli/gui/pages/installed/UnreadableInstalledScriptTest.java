package com.botwithus.bot.cli.gui.pages.installed;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.ScriptCategory;
import com.botwithus.bot.cli.CliContext;
import com.botwithus.bot.cli.Connection;
import com.botwithus.bot.cli.TestContexts;
import com.botwithus.bot.cli.gui.inspector.InspectorRequest;
import com.botwithus.bot.cli.gui.inspector.InspectorSubject;
import com.botwithus.bot.cli.gui.usermode.board.BuiltScripts;
import com.botwithus.bot.core.sdn.InstalledScriptsLedger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A script this host cannot read in full, such as one built for a later version, costs the
 * Installed scripts page only that script's own details: every other script still shows.
 * Over the real model, context and script runtime, with real JARs in a folder of the test's own.
 */
class UnreadableInstalledScriptTest {

    private static final String SCRIPTS_DIR_PROPERTY = "botwithus.scripts.dir";
    private static final String PIPE = "BotWithUs_14208";
    private static final String UUID = "0123456789abcdef0123456789abcdef";
    private static final String COOK = "Cook";
    private static final String ODD = "Odd";
    private static final String FAILS_WITH_AN_ERROR = """
            public java.util.List<ConfigField> getConfigFields() { throw new AssertionError("never"); }
            public ScriptUI getUI() { throw new AssertionError("never"); }
            """;
    /** Not an {@link OutOfMemoryError}, which JUnit does not let a test expect. */
    private static final String SETTINGS_FAIL_WITH_THE_JVM = """
            public java.util.List<ConfigField> getConfigFields() { throw new InternalError("never"); }
            """;
    private static final String UI_FAILS_WITH_THE_JVM = """
            public ScriptUI getUI() { throw new InternalError("never"); }
            """;

    @TempDir
    Path dir;

    private final List<InspectorRequest> opened = new ArrayList<>();
    private String previousScriptsDir;
    private BuiltScripts built;
    private CliContext ctx;
    private Connection conn;
    private LiveInstalledModel model;

    @BeforeEach
    void openTheHost() throws IOException {
        Path scripts = dir.resolve("scripts");
        previousScriptsDir = System.getProperty(SCRIPTS_DIR_PROPERTY);
        System.setProperty(SCRIPTS_DIR_PROPERTY, scripts.toString());
        built = new BuiltScripts(scripts, dir.resolve("work"));
        built.put(COOK);
        ctx = TestContexts.inDirInLine(dir, new PrintStream(OutputStream.nullOutputStream()));
        conn = TestContexts.connectIdentified(ctx, PIPE, UUID, "Oakheart");
        Clock clock = Clock.systemUTC();
        model = new LiveInstalledModel(new LiveInstalledModel.Deps(ctx, new InstalledScriptsLedger(dir, clock),
                Optional::empty, opened::add, Runnable::run, folder -> { }, clock, scripts, "scripts/",
                Duration.ZERO));
    }

    @AfterEach
    void closeTheHost() {
        conn.getRuntime().stopAll();
        if (previousScriptsDir == null) {
            System.clearProperty(SCRIPTS_DIR_PROPERTY);
        } else {
            System.setProperty(SCRIPTS_DIR_PROPERTY, previousScriptsDir);
        }
    }

    // ── A category only a later version has ──

    @Test
    void anUnknownCategory_readsAsUncategorized_andCostsNothingElse() throws IOException {
        built.putWithLaterCategory(ODD);

        assertEquals(List.of(readable(COOK, ScriptCategory.MINING), readable(ODD, ScriptCategory.UNCATEGORIZED)),
                listed());
    }

    @Test
    void anUnknownCategory_onAScriptOnlyAClientHas_readsAsUncategorized() throws IOException {
        built.putWithLaterCategory(ODD);
        registerOnTheClient(ODD);
        built.remove(ODD);

        assertEquals(List.of(readable(COOK, ScriptCategory.MINING), readable(ODD, ScriptCategory.UNCATEGORIZED)),
                listed());
        InstalledScript row = row(ODD);
        assertEquals(Optional.empty(), row.provenance().jar());
        assertEquals(Set.of(PIPE), row.registeredOn());
    }

    @Test
    void aScriptWithAnUnknownCategory_isFoundBySearch_andStartsFromThePage() throws IOException {
        built.putWithLaterCategory(ODD);
        List<InstalledScript> found = InstalledQuery.DEFAULT.withSearch("uncategorized").apply(load().scripts());
        assertEquals(List.of(ODD), found.stream().map(InstalledScript::key).toList());

        model.startOn(ODD, List.of(PIPE));

        assertTrue(conn.getRuntime().findRunner(ODD).isRunning());
        assertEquals(List.of(PIPE), row(ODD).runs().stream().map(ClientRun::clientId).toList());
    }

    // ── Another detail that cannot be read ──

    @Test
    void anotherDetailThatCannotBeRead_leavesTheScriptItsName() throws IOException {
        built.putWithUnreadableAuthor(ODD);

        assertEquals(List.of(readable(COOK, ScriptCategory.MINING),
                new ScriptIdentity(ODD, "", "", "", ScriptCategory.UNCATEGORIZED, 0, false)), listed());
    }

    // ── Settings or a UI that fail ──

    @Test
    void settingsAndAUiThatDoNotLink_readAsNone() throws IOException {
        built.putWithLaterSettingsAndUi(ODD);

        assertReadsAsHavingNoSettings();
    }

    @Test
    void settingsAndAUiThatFailWithAnError_readAsNone() throws IOException {
        built.putWith(ODD, FAILS_WITH_AN_ERROR);

        assertReadsAsHavingNoSettings();
    }

    @Test
    void anErrorOfTheJvm_inTheSettings_isLetThrough() throws IOException {
        built.putWith(ODD, SETTINGS_FAIL_WITH_THE_JVM);

        assertThrows(InternalError.class, this::load);
    }

    @Test
    void anErrorOfTheJvm_inTheUi_isLetThrough() throws IOException {
        built.putWith(ODD, UI_FAILS_WITH_THE_JVM);

        assertThrows(InternalError.class, this::load);
    }

    /** In the list, and when its settings are opened from the page. */
    private void assertReadsAsHavingNoSettings() {
        registerOnTheClient(ODD);

        assertAll(
                () -> assertEquals(List.of(readable(COOK, ScriptCategory.MINING),
                        readable(ODD, ScriptCategory.MINING)), listed()),
                () -> assertDoesNotThrow(() -> model.openSettings(ODD, PIPE)),
                () -> assertEquals(List.of(InspectorRequest.settings(
                        new InspectorSubject.ClientScript(PIPE, ODD), false, false)), opened));
    }

    private static ScriptIdentity readable(String name, ScriptCategory category) {
        return new ScriptIdentity(name, BuiltScripts.VERSION, BuiltScripts.DESCRIPTION, BuiltScripts.AUTHOR,
                category, 0, false);
    }

    /** Registered as on connecting, and not started. */
    private void registerOnTheClient(String name) {
        BotScript script = ctx.loadScripts().stream()
                .filter(s -> s.getClass().getName().equals(BuiltScripts.classNameOf(name)))
                .findFirst().orElseThrow();
        conn.getRuntime().registerScript(script);
    }

    /** What the page shows after a new load of the folder. */
    private InstalledView load() {
        ctx.loadScriptReport();
        return model.view();
    }

    private List<ScriptIdentity> listed() {
        return load().scripts().stream().map(InstalledScript::identity).toList();
    }

    private InstalledScript row(String name) {
        return model.view().find(name).orElseThrow();
    }
}
