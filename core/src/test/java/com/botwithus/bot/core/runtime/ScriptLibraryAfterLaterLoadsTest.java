package com.botwithus.bot.core.runtime;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.Navigation;
import com.botwithus.bot.api.ScriptContext;
import com.botwithus.bot.api.script.ManagementScript;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.module.Configuration;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A script can use its library for the first time long after it was loaded, whatever the
 * host has loaded since, and its files go once nothing needs them.
 *
 * <p>The staging areas have the labels and the shared root of the real ones.</p>
 */
@Timeout(300)
class ScriptLibraryAfterLaterLoadsTest {

    private static final int ANSWER = 41;
    private static final int REBUILT_ANSWER = 42;
    private static final int LATER_ANSWER = 43;
    private static final int REBUILDS = 40;
    /** Well under one directory for each rebuild. */
    private static final int MOST_COPIES = 25;

    /** Deleted in {@link #deleteFiles}: on Windows a loaded JAR can only go after a collection. */
    @TempDir(cleanup = CleanupMode.NEVER)
    Path tmp;

    private final CountDownLatch letGo = new CountDownLatch(1);
    private Path work;
    private Path scriptsDir;
    private Path managementDir;
    private Path stagedRoot;
    private ScriptJarStaging scripts;
    private ScriptJarStaging management;

    @BeforeEach
    void writeScripts() throws IOException {
        work = tmp.resolve("work");
        scriptsDir = Files.createDirectories(tmp.resolve("scripts"));
        managementDir = Files.createDirectories(ManagementScriptLoader.managementDirIn(scriptsDir));
        stagedRoot = tmp.resolve("staged");
        scripts = new ScriptJarStaging("scripts", stagedRoot);
        management = new ScriptJarStaging("management", stagedRoot);
        LibraryJars.clientScript(scriptsDir, work, ANSWER);
    }

    @AfterEach
    void deleteFiles() {
        letGo.countDown();
        LibraryJars.forgetHooks();
        GcWaits.deleteUnused(tmp);
    }

    private List<BotScript> load() {
        return new ArrayList<>(LocalScriptLoader.loadReport(scriptsDir, scripts).scripts());
    }

    private List<ManagementScript> loadManagement() {
        return ManagementScriptLoader.loadReport(managementDir, management).scripts();
    }

    /** Puts a different library in the scripts folder, so the next load is of other files. */
    private void rebuildWith(int answer) {
        try {
            LibraryJars.library(scriptsDir, work, answer);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Path copiesOf(BotScript script) {
        return Path.of(script.getClass().getModule().getLayer().configuration()
                .findModule("pantry").orElseThrow().reference().location().orElseThrow()).getParent();
    }

    private static WeakReference<Configuration> resolvedFor(BotScript script) {
        return new WeakReference<>(script.getClass().getModule().getLayer().configuration());
    }

    private List<Path> stagedDirs() throws IOException {
        try (Stream<Path> dirs = Files.list(stagedRoot)) {
            return dirs.sorted().toList();
        }
    }

    // --- still needed ---

    @Test
    void aListedScript_afterAnotherClientsLoad_usesItsLibrary() {
        BotScript listed = load().getFirst();

        BotScript another = load().getFirst();

        assertEquals(ANSWER, listed.onLoop());
        assertEquals(ANSWER, another.onLoop());
        assertNotSame(listed.getClass(), another.getClass(), "two clients share no static fields");
    }

    @Test
    void scriptsOfTwoClients_afterAReloadOfBoth_useTheirLibrary() {
        BotScript oldFirst = load().getFirst();
        BotScript oldSecond = load().getFirst();
        rebuildWith(REBUILT_ANSWER);

        BotScript newFirst = load().getFirst();
        BotScript newSecond = load().getFirst();

        assertAll(
                () -> assertEquals(ANSWER, oldFirst.onLoop()),
                () -> assertEquals(ANSWER, oldSecond.onLoop()),
                () -> assertEquals(REBUILT_ANSWER, newFirst.onLoop()),
                () -> assertEquals(REBUILT_ANSWER, newSecond.onLoop()));
    }

    @Test
    void aListedScript_afterAManagementLoad_usesItsLibrary() throws IOException {
        LibraryJars.managementScript(managementDir, work, LATER_ANSWER);
        BotScript listed = load().getFirst();

        assertFalse(loadManagement().isEmpty());

        assertEquals(ANSWER, listed.onLoop());
    }

    @Test
    void aManagementScript_afterANormalLoad_usesItsLibrary() throws IOException {
        LibraryJars.managementScript(managementDir, work, LATER_ANSWER);
        ManagementScript manager = loadManagement().getFirst();

        assertFalse(load().isEmpty());

        assertEquals(LATER_ANSWER, manager.onLoop());
    }

    @Test
    void aManagementScript_afterALaterManagementLoad_usesItsLibrary() throws IOException {
        LibraryJars.managementScript(managementDir, work, ANSWER);
        ManagementScript old = loadManagement().getFirst();

        LibraryJars.library(managementDir, work, REBUILT_ANSWER);
        ManagementScript rebuilt = loadManagement().getFirst();

        assertEquals(ANSWER, old.onLoop());
        assertEquals(REBUILT_ANSWER, rebuilt.onLoop());
    }

    @Test
    void aRunningScript_afterLaterLoads_usesItsLibrary() throws Exception {
        LibraryJars.managementScript(managementDir, work, LATER_ANSWER);
        HeldLoop held = new HeldLoop();
        ScriptRuntime runtime = new ScriptRuntime(context());
        runtime.startScript(load().getFirst());
        held.awaitLoop();

        load();
        rebuildWith(REBUILT_ANSWER);
        load();
        load();
        loadManagement();
        letGo.countDown();

        assertEquals(ANSWER, held.answer());
    }

    @Test
    void aScriptLoadedWhileAnotherLoadRuns_usesItsLibrary() throws Exception {
        LibraryJars.throwingScript(scriptsDir, work);
        CountDownLatch loading = new CountDownLatch(1);
        FutureTask<List<BotScript>> slowLoad = new FutureTask<>(this::load);
        Thread slow = Thread.ofPlatform().unstarted(slowLoad);
        LibraryJars.whenTheThrowerIsMade(() -> {
            if (Thread.currentThread() == slow) {
                loading.countDown();
                awaitLetGo();
            }
        });
        slow.start();
        loading.await();

        rebuildWith(REBUILT_ANSWER);
        load();
        letGo.countDown();

        assertEquals(ANSWER, cookIn(slowLoad.get()).onLoop());
    }

    @Test
    void aQuarantinedScript_afterLaterLoads_usesItsLibrary() throws Exception {
        HeldLoop held = new HeldLoop();
        ScriptRuntime runtime = new ScriptRuntime(context());
        runtime.startScript(load().getFirst());
        held.awaitLoop();
        WeakReference<Configuration> dropped = resolvedFor(load().getFirst());
        runtime.stopAll();
        runtime.sweep(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2 * LivenessWatchdog.ABANDON_GRACE_MS));
        assertEquals(1, runtime.getQuarantined().size(), "the script ignored the stop");

        rebuildWith(REBUILT_ANSWER);
        load();
        assertTrue(GcWaits.isCollected(dropped));
        load();
        letGo.countDown();

        assertEquals(ANSWER, held.answer());
    }

    @Test
    void aListedScript_afterALoadWithAFailure_usesItsLibrary() throws IOException {
        BotScript listed = load().getFirst();

        loadWithAFailure();

        assertEquals(ANSWER, listed.onLoop());
    }

    // --- picked up and given back ---

    @Test
    void aRebuiltLibrary_isUsedByTheNextLoadOnly() {
        BotScript old = load().getFirst();
        assertEquals(ANSWER, old.onLoop());

        rebuildWith(REBUILT_ANSWER);
        BotScript rebuilt = load().getFirst();

        assertEquals(REBUILT_ANSWER, rebuilt.onLoop());
        assertEquals(ANSWER, old.onLoop());
    }

    @Test
    void scriptsFolder_staysWritableWhileItsScriptsRun() throws IOException {
        BotScript first = load().getFirst();
        BotScript second = load().getFirst();
        first.onLoop();
        second.onLoop();

        try (Stream<Path> jars = Files.list(scriptsDir)) {
            for (Path jar : jars.filter(Files::isRegularFile).toList()) {
                Files.delete(jar);
            }
        }
    }

    @Test
    void copies_goOnlyWhenTheLastClientsScriptIsDropped() {
        List<BotScript> first = load();
        List<BotScript> second = load();
        List<Path> copies = Stream.of(first, second).map(List::getFirst)
                .map(ScriptLibraryAfterLaterLoadsTest::copiesOf).distinct().toList();
        Path secondsCopies = copies.getLast();
        rebuildWith(REBUILT_ANSWER);

        WeakReference<Configuration> firstResolved = resolvedFor(first.getFirst());
        first.clear();
        assertTrue(GcWaits.isCollected(firstResolved));
        load();
        assertTrue(Files.exists(secondsCopies.resolve("pantry.jar")), "the second client still needs it");
        assertEquals(ANSWER, second.getFirst().onLoop());

        second.clear();
        assertTrue(GcWaits.until(() -> areGoneAfterALoad(copies)), "nothing needs the copies any more");
    }

    @Test
    void managementCopies_goOnceTheirScriptIsDropped() throws IOException {
        LibraryJars.managementScript(managementDir, work, ANSWER);
        loadManagement();
        List<Path> copies = stagedDirs();

        LibraryJars.library(managementDir, work, REBUILT_ANSWER);

        assertTrue(GcWaits.until(() -> {
            loadManagement();
            return copies.stream().noneMatch(Files::exists);
        }));
    }

    @Test
    void copies_doNotPileUpWhenEveryLoadFindsARebuiltLibrary() throws IOException {
        List<BotScript> listed = load();
        int most = 0;
        for (int i = 1; i <= REBUILDS; i++) {
            rebuildWith(ANSWER + i);
            load();
            most = Math.max(most, stagedDirs().size());
        }

        assertTrue(most <= MOST_COPIES, "directories at the worst moment: " + most);
        assertEquals(ANSWER, listed.getFirst().onLoop(), "what is still needed was kept");
    }

    @Test
    void copiesOfALoadWithAFailure_go_whileTheFailureIsStillListed() throws IOException {
        load();
        List<Path> before = stagedDirs();
        List<ScriptLoadResult> listed = loadWithAFailure();
        List<Path> ofTheFailedLoad = stagedDirs().stream().filter(dir -> !before.contains(dir)).toList();
        assertFalse(ofTheFailedLoad.isEmpty());

        rebuildWith(LATER_ANSWER);
        assertTrue(GcWaits.until(() -> areGoneAfterALoad(ofTheFailedLoad)));
        assertTrue(listed.getFirst().error().orElseThrow().getMessage().contains("made to throw"));
    }

    @Test
    void withoutAStagingFolder_scriptsLoadInPlaceAndUseTheirLibrary() throws IOException {
        Files.writeString(stagedRoot, "a file where the staging folder should be");

        BotScript listed = load().getFirst();
        load();

        assertEquals(ANSWER, listed.onLoop());
        assertEquals(scriptsDir, copiesOf(listed));
    }

    // --- helpers ---

    private boolean areGoneAfterALoad(List<Path> dirs) {
        load();
        return dirs.stream().noneMatch(Files::exists);
    }

    private static BotScript cookIn(List<BotScript> loaded) {
        return loaded.stream().filter(script -> script.getClass().getSimpleName().equals("Cook"))
                .findFirst().orElseThrow();
    }

    /** A load that staged its copies and could not create one script; returns only what it says of that one. */
    private List<ScriptLoadResult> loadWithAFailure() throws IOException {
        LibraryJars.throwingScript(scriptsDir, work);
        LibraryJars.whenTheThrowerIsMade(() -> {
            throw new IllegalStateException("made to throw");
        });
        List<ScriptLoadResult> failures = LocalScriptLoader.loadReport(scriptsDir, scripts).failures();
        LibraryJars.forgetHooks();
        assertEquals(1, failures.size(), failures::toString);
        return failures;
    }

    private void awaitLetGo() {
        boolean isInterrupted = false;
        while (true) {
            try {
                letGo.await();
                break;
            } catch (InterruptedException e) {
                isInterrupted = true;
            }
        }
        if (isInterrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static ScriptContext context() {
        ScriptContext context = mock(ScriptContext.class);
        when(context.getNavigation()).thenReturn(mock(Navigation.class));
        return context;
    }

    /** One loop of the client script, held until {@link #letGo} and deaf to a stop, that then uses the library. */
    private final class HeldLoop {

        private final CountDownLatch looping = new CountDownLatch(1);
        private final CompletableFuture<Integer> answer = new CompletableFuture<>();

        HeldLoop() {
            LibraryJars.whenTheCookLoops(library -> {
                looping.countDown();
                awaitLetGo();
                try {
                    answer.complete(library.getAsInt());
                } catch (LinkageError e) {
                    answer.completeExceptionally(e);
                }
                return -1;
            });
        }

        void awaitLoop() throws InterruptedException {
            looping.await();
        }

        int answer() throws Exception {
            return answer.get();
        }
    }
}
