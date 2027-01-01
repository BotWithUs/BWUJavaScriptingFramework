package com.botwithus.bot.core.runtime;

import com.botwithus.bot.core.runtime.BadScripts.Fault;
import com.botwithus.bot.core.runtime.BadScripts.Script;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link BadScriptLoadTest} with the host and the scripts as named modules, which is how
 * the shipped host runs them. The JDK looks a named module's provider up another way, so
 * other faults come to light while it is looked up, and with other errors.
 *
 * <p>One JVM loads every folder, so each test reads some lines of its reply.</p>
 */
class BadScriptModuleTest {

    private static final Instant OLDER = Instant.parse("2020-01-01T00:00:00Z");
    private static final Instant NEWER = Instant.parse("2021-06-01T12:00:00Z");
    private static final String BAD_NEWER = "-bad-newer";
    private static final String BAD_OLDER = "-bad-older";
    private static final String MIXED_BAD_FIRST = "mixed-bad-first";
    private static final String MIXED_GOOD_FIRST = "mixed-good-first";
    private static final String TWO_UNNAMED = "two-unnamed";
    private static final String METHOD_WORKS = "method-works";
    private static final String METHOD_THROWS = "method-throws";

    @TempDir
    static Path tmp;

    private static List<String> reply;

    @BeforeAll
    static void loadEveryFolderInAHost() throws IOException, InterruptedException {
        Path root = Files.createDirectories(tmp.resolve("folders"));
        for (ScriptKind kind : ScriptKind.values()) {
            writeFolders(kind, root.resolve(kind.name()));
        }
        reply = HostJvm.run(BadScriptHost.class, tmp, List.of(), List.of(), root).lines().toList();
    }

    private static void writeFolders(ScriptKind kind, Path root) throws IOException {
        String modulePath = String.join(File.pathSeparator,
                HostJvm.hostDependencies().stream().map(Path::toString).toList());
        BadScripts writer = BadScripts.withDescriptor(kind, tmp.resolve("work"), modulePath);
        Path good = tmp.resolve(kind + "-good.jar");
        writer.write(good, new Script("good.Good", Fault.NONE));
        for (Fault fault : faults()) {
            Path bad = tmp.resolve(kind + "-" + fault + ".jar");
            writer.write(bad, new Script("bad.Bad", fault));
            folder(root.resolve(fault + BAD_NEWER), good, OLDER, bad, NEWER);
            folder(root.resolve(fault + BAD_OLDER), good, NEWER, bad, OLDER);
        }
        Script bad = new Script("mixed.Bad", Fault.CONSTRUCTOR_THROWS);
        Script goodOne = new Script("mixed.Good", Fault.NONE);
        writer.write(root.resolve(MIXED_BAD_FIRST).resolve("mixed.jar"), bad, goodOne);
        writer.write(root.resolve(MIXED_GOOD_FIRST).resolve("mixed.jar"), goodOne, bad);
        writer.write(root.resolve(TWO_UNNAMED).resolve("two.jar"), new Script("two.Good", Fault.NONE),
                new Script("two.Absent", Fault.CLASS_IS_NOT_IN_THE_JAR),
                new Script("two.Second", Fault.A_METHOD_HAS_A_MISSING_TYPE),
                new Script("two.Third", Fault.A_CONSTRUCTOR_HAS_A_MISSING_TYPE));
        writer.write(root.resolve(METHOD_WORKS).resolve("made.jar"),
                new Script("made.Maker", Fault.NONE_BUT_MADE_BY_A_METHOD),
                new Script("made.Bad", Fault.A_CONSTRUCTOR_HAS_A_MISSING_TYPE));
        writer.write(root.resolve(METHOD_THROWS).resolve("made.jar"),
                new Script("made.Maker", Fault.METHOD_FOR_MAIN_THROWS), new Script("made.Main", Fault.NONE));
    }

    private static void folder(Path dir, Path good, Instant goodTime, Path bad, Instant badTime) throws IOException {
        Files.createDirectories(dir);
        Files.setLastModifiedTime(Files.copy(good, dir.resolve("good.jar")), FileTime.from(goodTime));
        Files.setLastModifiedTime(Files.copy(bad, dir.resolve("bad.jar")), FileTime.from(badTime));
    }

    private static List<Fault> faults() {
        return Fault.ofScripts(true);
    }

    static Stream<Arguments> faultsOfBothKinds() {
        return Arrays.stream(ScriptKind.values())
                .flatMap(kind -> faults().stream().map(fault -> Arguments.of(kind, fault)));
    }

    /** What the host said of one folder. */
    private static List<String> resultsOf(ScriptKind kind, String folder) {
        String prefix = BadScriptHost.REPLY_PREFIX + kind + "/" + folder + BadScriptHost.SEPARATOR;
        return reply.stream().filter(line -> line.startsWith(prefix))
                .map(line -> line.substring(prefix.length())).toList();
    }

    @ParameterizedTest
    @MethodSource("faultsOfBothKinds")
    void aBadJar_isReported_andTheOtherJarLoads_whicheverIsNewer(ScriptKind kind, Fault fault) {
        assertAll(Stream.of(fault + BAD_NEWER, fault + BAD_OLDER).map(folder -> resultsOf(kind, folder))
                .map(results -> () -> assertAll(
                        () -> assertEquals(2, results.size(), results::toString),
                        () -> assertTrue(results.contains("good.jar loaded Good"), results::toString),
                        () -> assertTrue(results.stream().anyMatch(line -> line.startsWith("bad.jar failed ")
                                && line.contains("bad.Bad") && line.contains(fault.reason())), results::toString))));
    }

    @ParameterizedTest
    @EnumSource(ScriptKind.class)
    void aJarWithABadAndAGoodScript_loadsTheGoodOne_whicheverComesFirst(ScriptKind kind) {
        assertAll(Stream.of(MIXED_BAD_FIRST, MIXED_GOOD_FIRST).map(folder -> resultsOf(kind, folder))
                .map(results -> () -> assertAll(
                        () -> assertEquals(2, results.size(), results::toString),
                        () -> assertTrue(results.contains("mixed.jar loaded Good"), results::toString),
                        () -> assertTrue(results.stream().anyMatch(line -> line.startsWith("mixed.jar failed ")
                                && line.contains("mixed.Bad")), results::toString))));
    }

    /** For these two faults the JDK's errors do not say which script they are about. */
    @ParameterizedTest
    @EnumSource(ScriptKind.class)
    void scriptsTheJdkDoesNotName_areNamed(ScriptKind kind) {
        List<String> results = resultsOf(kind, TWO_UNNAMED);

        assertAll(
                () -> assertEquals(4, results.size(), results::toString),
                () -> assertEquals(1, results.stream()
                        .filter(line -> line.contains(": two.Second could not be loaded: ")).count(),
                        results::toString),
                () -> assertEquals(1, results.stream()
                        .filter(line -> line.contains(": two.Third could not be loaded: ")).count(),
                        results::toString),
                () -> assertEquals(1, results.stream()
                        .filter(line -> line.contains(": two.Absent could not be loaded: ")).count(),
                        results::toString),
                () -> assertTrue(results.contains("two.jar loaded Good"), results::toString));
    }

    @ParameterizedTest
    @EnumSource(ScriptKind.class)
    void aScriptMadeByAMethod_isNotBlamedForAnother(ScriptKind kind) {
        List<String> results = resultsOf(kind, METHOD_WORKS);

        assertEquals(2, results.size(), results::toString);
        assertTrue(results.contains("made.jar loaded Maker"), results::toString);
        assertTrue(results.stream().anyMatch(line -> line.contains(": made.Bad could not be loaded: ")),
                results::toString);
    }

    /** The JDK's message also names the script that the method says it returns. */
    @ParameterizedTest
    @EnumSource(ScriptKind.class)
    void aMethodThatThrows_isBlamed_notTheScriptItReturns(ScriptKind kind) {
        List<String> results = resultsOf(kind, METHOD_THROWS);

        assertEquals(2, results.size(), results::toString);
        assertTrue(results.contains("made.jar loaded Main"), results::toString);
        assertTrue(results.stream().anyMatch(line -> line.contains(": made.Maker could not be loaded: ")),
                results::toString);
    }
}
