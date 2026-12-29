package com.botwithus.bot.core.worldwalker;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Whatever fails once the artifact is open, it is closed once and the failure is passed on. */
class PoolOpeningTest {

    private static final String USER_HOME = "user.home";
    private static final String TELEPORTS = "worldwalker.teleports";
    private static final String ARTIFACT = "artifact";
    private static final String LOAD = "load teleports into ";
    private static final String CREATE = "create a pool over ";
    private static final String CLOSE = "close ";

    private final List<String> calls = new ArrayList<>();
    private final String originalHome = System.getProperty(USER_HOME);
    private final Optional<String> originalTeleports = Optional.ofNullable(System.getProperty(TELEPORTS));

    @TempDir
    Path teleports;

    @BeforeEach
    void setUp() {
        System.setProperty(TELEPORTS, teleports.toString());
    }

    @AfterEach
    void tearDown() {
        System.setProperty(USER_HOME, originalHome);
        originalTeleports.ifPresentOrElse(value -> System.setProperty(TELEPORTS, value),
                () -> System.clearProperty(TELEPORTS));
    }

    @Test
    void openPool_nothingFails_closesNothing() {
        assertEquals("pool", openPool(() -> { }, () -> { }));

        assertEquals(List.of(LOAD + ARTIFACT + " from " + teleports, CREATE + ARTIFACT), calls);
    }

    @Test
    void openPool_theTeleportsLookupThrows_closesTheArtifact() {
        System.clearProperty(TELEPORTS);
        System.setProperty(USER_HOME, "not\0a path");

        assertThrows(InvalidPathException.class, () -> openPool(() -> { }, () -> { }));

        assertEquals(List.of(CLOSE + ARTIFACT), calls);
    }

    @Test
    void openPool_theTeleportsLoadThrows_closesTheArtifact() {
        RuntimeException exception = new IllegalStateException("load");
        assertSame(exception, assertThrows(RuntimeException.class,
                () -> openPool(() -> { throw exception; }, () -> { })));
        Error error = new OutOfMemoryError("load");
        assertSame(error, assertThrows(Error.class, () -> openPool(() -> { throw error; }, () -> { })));

        String load = LOAD + ARTIFACT + " from " + teleports;
        assertEquals(List.of(load, CLOSE + ARTIFACT, load, CLOSE + ARTIFACT), calls);
    }

    @Test
    void openPool_poolCreationThrowsAnException_closesTheArtifact() {
        RuntimeException exception = new WorldWalkerException("create");

        assertSame(exception, assertThrows(RuntimeException.class,
                () -> openPool(() -> { }, () -> { throw exception; })));

        assertEquals(CLOSE + ARTIFACT, calls.getLast());
        assertEquals(1, calls.stream().filter(call -> call.startsWith(CLOSE)).count());
    }

    @Test
    void openPool_poolCreationThrowsAnError_closesTheArtifact() {
        Error error = new OutOfMemoryError("create");

        assertSame(error, assertThrows(Error.class, () -> openPool(() -> { }, () -> { throw error; })));

        assertEquals(CLOSE + ARTIFACT, calls.getLast());
        assertEquals(1, calls.stream().filter(call -> call.startsWith(CLOSE)).count());
    }

    /** Opens a pool with steps that are recorded, then do {@code onLoad} and {@code onCreate}. */
    private String openPool(Runnable onLoad, Runnable onCreate) {
        return PoolOpening.openPool(ARTIFACT, (artifact, directory) -> {
            calls.add(LOAD + artifact + " from " + directory);
            onLoad.run();
        }, artifact -> {
            calls.add(CREATE + artifact);
            onCreate.run();
            return "pool";
        }, artifact -> calls.add(CLOSE + artifact));
    }
}
