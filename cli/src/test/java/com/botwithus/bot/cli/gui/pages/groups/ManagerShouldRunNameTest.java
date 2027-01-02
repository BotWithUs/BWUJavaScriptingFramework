package com.botwithus.bot.cli.gui.pages.groups;

import com.botwithus.bot.api.ScriptManifest;
import com.botwithus.bot.api.script.ManagementContext;
import com.botwithus.bot.api.script.ManagementScript;
import com.botwithus.bot.cli.CliContext;
import com.botwithus.bot.cli.TestContexts;
import com.botwithus.bot.cli.groups.GroupId;
import com.botwithus.bot.cli.groups.ManagerSlot;
import com.botwithus.bot.cli.management.ManagementControl;
import com.botwithus.bot.cli.management.ManagementTargets;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Whether a manager starts again after a host restart when it was started or
 * stopped through a name in another case, as a group saved before the script's
 * name changed case does. Runs the real {@link CliContext} over saved files; a
 * restart is a new one over the same folder.
 */
class ManagerShouldRunNameTest {

    private static final String UPPER = "Chief";
    private static final String LOWER = "chief";
    private static final String GROUP = "Woodcutters";
    private static final int LOOP_MS = 20;

    /** Keeps running until stopped. */
    abstract static class Looping implements ManagementScript {
        @Override public void onStart(ManagementContext ctx) { }
        @Override public int onLoop() { return LOOP_MS; }
        @Override public void onStop() { }
    }

    @ScriptManifest(name = UPPER, version = "1.0", author = "test")
    static final class CapitalChief extends Looping { }

    @ScriptManifest(name = LOWER, version = "1.0", author = "test")
    static final class SmallChief extends Looping { }

    @TempDir
    Path dir;

    private CliContext ctx;

    @BeforeEach
    void startHost() {
        ctx = TestContexts.inDirInLine(dir, new PrintStream(OutputStream.nullOutputStream()));
        ctx.initManagementRuntime();
    }

    @AfterEach
    void stopScripts() {
        ctx.getManagementRuntime().stopAll();
    }

    private void load(String... names) {
        for (String name : names) {
            Looping script = UPPER.equals(name) ? new CapitalChief() : new SmallChief();
            ctx.getManagementRuntime().registerScript(script);
        }
    }

    /** Closes the host, opens it again with {@code names} loaded, and returns what it starts by itself. */
    private List<String> startedAfterRestart(String... names) {
        stopScripts();
        startHost();
        load(names);
        return ctx.getManagementControl().startWanted();
    }

    private ManagementControl control() {
        return ctx.getManagementControl();
    }

    private ManagementTargets targets() {
        return ctx.getManagementTargets();
    }

    private boolean isRunning(String name) {
        return ctx.getManagementRuntime().findRunner(name).isRunning();
    }

    private LiveGroupsModel groupsPage() {
        return new LiveGroupsModel(ctx, List::of, Runnable::run, _ -> { }, _ -> { }, Clock.systemUTC());
    }

    /** A group whose saved manager is called {@code savedName}. */
    private GroupId groupManagedBy(String savedName) {
        GroupId id = TestContexts.createGroup(ctx, GROUP);
        ctx.getGroupStore().setManager(id, Optional.of(new ManagerSlot(savedName, true)));
        return id;
    }

    // ── Through the management control ──────────────────────────────────────

    @ParameterizedTest
    @CsvSource({UPPER + "," + LOWER, LOWER + "," + UPPER})
    void start_nameInAnotherCase_startsAgainAfterARestart(String loaded, String given) {
        load(loaded);

        assertTrue(control().start(given));

        assertEquals(List.of(loaded), startedAfterRestart(loaded));
    }

    @ParameterizedTest
    @CsvSource({UPPER + "," + LOWER, LOWER + "," + UPPER})
    void stop_nameInAnotherCase_staysStoppedAfterARestart(String loaded, String given) {
        load(loaded);
        control().start(loaded);

        assertTrue(control().stop(given));

        assertEquals(List.of(), startedAfterRestart(loaded));
    }

    @Test
    void stop_notLoaded_recordsTheGivenName() {
        targets().setDesiredRunning(UPPER, true);

        assertFalse(control().stop(UPPER));

        assertEquals(List.of(), startedAfterRestart(UPPER));
    }

    // ── Through the Groups page ─────────────────────────────────────────────

    @Test
    void groupsPage_startManager_savedInAnotherCase_startsAgainAfterARestart() {
        load(UPPER);
        GroupId group = groupManagedBy(LOWER);

        groupsPage().startManager(group);

        boolean isStarted = isRunning(UPPER);
        assertAll(
                () -> assertTrue(isStarted),
                () -> assertEquals(List.of(UPPER), startedAfterRestart(UPPER)));
    }

    @Test
    void groupsPage_stopManager_savedInAnotherCase_staysStoppedAfterARestart() {
        load(UPPER);
        GroupId group = groupManagedBy(LOWER);
        control().start(UPPER);

        groupsPage().stopManager(group);

        assertEquals(List.of(), startedAfterRestart(UPPER));
    }

    // ── What an older build saved ───────────────────────────────────────────

    @Test
    void savedShouldRun_inAnotherCase_isNotUsed_untilTheManagerIsStartedOnce() {
        targets().setDesiredRunning(LOWER, true);

        List<String> afterUpdate = startedAfterRestart(UPPER);
        control().start(LOWER);

        assertAll(
                () -> assertEquals(List.of(), afterUpdate),
                () -> assertEquals(List.of(UPPER), startedAfterRestart(UPPER)));
    }

    @Test
    void savedShouldRun_leftByAStopInAnotherCase_startsTheManager_untilItIsStoppedAgain() {
        targets().setDesiredRunning(UPPER, true);
        targets().setDesiredRunning(LOWER, false);

        List<String> afterUpdate = startedAfterRestart(UPPER);
        control().stop(LOWER);

        assertAll(
                () -> assertEquals(List.of(UPPER), afterUpdate),
                () -> assertEquals(List.of(), startedAfterRestart(UPPER)));
    }

    @Test
    void stop_nameInAnotherCase_clearsWhatWasSavedUnderThatNameToo() {
        load(UPPER);
        targets().setDesiredRunning(LOWER, true);
        control().start(UPPER);

        control().stop(LOWER);

        assertAll(
                () -> assertFalse(targets().isDesiredRunning(LOWER)),
                () -> assertEquals(List.of(), startedAfterRestart(LOWER), "renamed back"));
    }

    // ── Both names loaded ───────────────────────────────────────────────────

    /** Names the script loaded first, which is the one found whichever way a lookup treats case. */
    @ParameterizedTest
    @CsvSource({UPPER + "," + LOWER, LOWER + "," + UPPER})
    void bothLoaded_startByItsOwnName_leavesTheOtherUnsaved(String first, String second) {
        load(first, second);

        control().start(first);

        assertEquals(List.of(first), startedAfterRestart(first, second));
    }

    @ParameterizedTest
    @CsvSource({UPPER + "," + LOWER, LOWER + "," + UPPER})
    void bothLoaded_stopByItsOwnName_leavesTheOtherSaved(String first, String second) {
        load(first, second);
        control().start(first);
        targets().setDesiredRunning(second, true);

        control().stop(first);

        assertEquals(List.of(second), startedAfterRestart(first, second));
    }
}
