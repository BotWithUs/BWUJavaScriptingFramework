package com.botwithus.bot.core.runtime;

import com.botwithus.bot.core.runtime.BadScripts.Fault;
import com.botwithus.bot.core.runtime.BadScripts.Script;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A script that cannot be created is reported, and every other script in the folder loads.
 *
 * <p>The host is on the class path here and the scripts have no module descriptor.
 * {@link BadScriptModuleTest} covers scripts and a host that are named modules.</p>
 */
class BadScriptLoadTest {

    private static final Instant OLDER = Instant.parse("2020-01-01T00:00:00Z");
    private static final Instant NEWER = Instant.parse("2021-06-01T12:00:00Z");
    private static final String GOOD_LOADED = "good.jar loaded Good";

    /** Deleted in {@link #deleteFiles}: on Windows a loaded JAR can only go after a collection. */
    @TempDir(cleanup = CleanupMode.NEVER)
    Path tmp;

    private Path dir;
    private ScriptJarStaging staging;

    @AfterEach
    void deleteFiles() {
        GcWaits.deleteUnused(tmp);
    }

    private BadScripts writer(ScriptKind kind) throws IOException {
        dir = Files.createDirectories(tmp.resolve("scripts"));
        staging = new ScriptJarStaging("test", tmp.resolve("staged"));
        return BadScripts.withoutDescriptor(kind, tmp.resolve("work"));
    }

    private void modified(String jar, Instant when) throws IOException {
        Files.setLastModifiedTime(dir.resolve(jar), FileTime.from(when));
    }

    /** All but a method's missing type, which the JDK looks at while loading only in a named module. */
    static Stream<Arguments> faultsOfBothKinds() {
        return Arrays.stream(ScriptKind.values()).flatMap(kind -> Arrays.stream(Fault.values())
                .filter(fault -> fault != Fault.NONE && fault != Fault.A_METHOD_HAS_A_MISSING_TYPE)
                .map(fault -> Arguments.of(kind, fault)));
    }

    @ParameterizedTest
    @MethodSource("faultsOfBothKinds")
    void aBadJar_isReported_andTheOtherJarLoads_whicheverIsNewer(ScriptKind kind, Fault fault) throws IOException {
        BadScripts writer = writer(kind);
        writer.write(dir.resolve("good.jar"), new Script("good.Good", Fault.NONE));
        writer.write(dir.resolve("bad.jar"), new Script("bad.Bad", fault));

        modified("good.jar", OLDER);
        modified("bad.jar", NEWER);
        List<String> badFirst = kind.describeLoad(dir, staging);
        modified("bad.jar", OLDER);
        modified("good.jar", NEWER);
        List<String> goodFirst = kind.describeLoad(dir, staging);

        assertAll(Stream.of(badFirst, goodFirst).map(results -> () -> assertBadIsReported(results, fault)));
    }

    private static void assertBadIsReported(List<String> results, Fault fault) {
        List<String> failures = results.stream().filter(line -> line.contains(" failed ")).toList();
        assertAll(
                () -> assertTrue(results.contains(GOOD_LOADED), results::toString),
                () -> assertEquals(1, failures.size(), results::toString),
                () -> assertTrue(failures.getFirst().startsWith("bad.jar failed "), results::toString),
                () -> assertTrue(failures.getFirst().contains("bad.Bad"), results::toString),
                () -> assertTrue(failures.getFirst().contains(fault.reason()), results::toString));
    }

    @ParameterizedTest
    @EnumSource(ScriptKind.class)
    void aJarWithABadAndAGoodScript_loadsTheGoodOne_whicheverComesFirst(ScriptKind kind) throws IOException {
        BadScripts writer = writer(kind);
        Script bad = new Script("mixed.Bad", Fault.CONSTRUCTOR_THROWS);
        Script good = new Script("mixed.Good", Fault.NONE);

        writer.write(dir.resolve("mixed.jar"), bad, good);
        List<String> badFirst = kind.describeLoad(dir, staging);
        writer.write(dir.resolve("mixed.jar"), good, bad);
        List<String> goodFirst = kind.describeLoad(dir, staging);

        assertAll(Stream.of(badFirst, goodFirst).map(results -> () -> assertAll(
                () -> assertEquals(2, results.size(), results::toString),
                () -> assertTrue(results.contains("mixed.jar loaded Good"), results::toString),
                () -> assertTrue(results.stream().anyMatch(line -> line.startsWith("mixed.jar failed ")
                        && line.contains("mixed.Bad")), results::toString))));
    }

    /** The window shows the error's type and the first line of its message, so that line must say it all. */
    @ParameterizedTest
    @EnumSource(ScriptKind.class)
    void theMessage_namesTheScriptAndSaysWhy(ScriptKind kind) throws IOException {
        BadScripts writer = writer(kind);
        writer.write(dir.resolve("thrower.jar"), new Script("thrower.Bad", Fault.CONSTRUCTOR_THROWS));
        writer.write(dir.resolve("initialiser.jar"), new Script("initialiser.Bad", Fault.STATIC_INITIALISER_THROWS));

        Map<String, String> messages = kind.load(dir, staging).stream().collect(Collectors.toMap(
                result -> result.jar().getFileName().toString(), result -> result.error().orElseThrow().getMessage()));

        assertEquals(Map.of(
                "thrower.jar", "thrower.Bad could not be created: java.lang.IllegalStateException: no config",
                "initialiser.jar", "initialiser.Bad could not be created: "
                        + "java.lang.NumberFormatException: For input string: \"soup\""), messages);
    }

    @ParameterizedTest
    @EnumSource(ScriptKind.class)
    void aFixedJar_loads_andItsFailureIsCleared(ScriptKind kind) throws IOException {
        ScriptFolder folder = kind == ScriptKind.NORMAL ? ScriptFolder.SCRIPTS : ScriptFolder.MANAGEMENT;
        BadScripts writer = writer(kind);
        Path jar = dir.resolve("mixed.jar");
        LoadIssues issues = new LoadIssues();

        writer.write(jar, new Script("mixed.Good", Fault.NONE), new Script("mixed.Bad", Fault.CONSTRUCTOR_THROWS));
        issues.record(folder, kind.load(dir, staging));
        assertTrue(issues.failureOf(jar).isPresent(), "listed although the JAR's other script loaded");

        writer.write(jar, new Script("mixed.Good", Fault.NONE), new Script("mixed.Bad", Fault.NONE));
        List<? extends JarLoadOutcome> fixed = kind.load(dir, staging);
        issues.record(folder, fixed);

        assertEquals(List.of("Good", "Bad"), fixed.stream().map(r -> r.scriptName().orElseThrow()).toList());
        assertEquals(List.of(), issues.issues());
    }
}
