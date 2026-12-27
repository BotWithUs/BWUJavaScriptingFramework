package com.botwithus.bot.core.gameval;

import com.botwithus.bot.api.gameval.GamevalEntry;
import com.botwithus.bot.api.gameval.GamevalIndex;
import com.botwithus.bot.api.gameval.GamevalType;
import com.botwithus.bot.api.model.ComponentRef;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SwappableGamevalIndexTest {

    private static final int FIRST = 1;
    private static final int SECOND = 2;
    private static final String NAME = "YEW_LOGS";
    private static final int READERS = 4;
    private static final int SWAP_ROUNDS = 200;
    private static final long TIMEOUT_SECONDS = 10;

    @TempDir
    Path dir;

    private SqliteGamevalIndex fixture(String name, int marker) {
        return SqliteGamevalIndex.open(GamevalFixtures.writeDb(dir.resolve(name), Optional.empty(), marker));
    }

    @Test
    void aSwap_redirectsLookupsAndClosesTheReplacedIndex() {
        SqliteGamevalIndex first = fixture("a.sqlite", FIRST);
        SqliteGamevalIndex second = fixture("b.sqlite", SECOND);

        try (SwappableGamevalIndex index = new SwappableGamevalIndex(first)) {
            assertEquals(OptionalInt.of(FIRST), index.id(GamevalType.ITEM, GamevalFixtures.MARKER_NAME));
            assertTrue(index.swapTo(second));
            assertAll(
                    () -> assertEquals(OptionalInt.of(SECOND),
                            index.id(GamevalType.ITEM, GamevalFixtures.MARKER_NAME)),
                    () -> assertTrue(first.isClosed()),
                    () -> assertFalse(second.isClosed()));
        }
        assertTrue(second.isClosed());
    }

    @Test
    void aSwapAfterClose_isRefusedAndClosesTheIncomingIndex() {
        SqliteGamevalIndex first = fixture("a.sqlite", FIRST);
        SqliteGamevalIndex late = fixture("b.sqlite", SECOND);
        SwappableGamevalIndex index = new SwappableGamevalIndex(first);
        assertEquals(OptionalInt.of(FIRST), index.id(GamevalType.ITEM, GamevalFixtures.MARKER_NAME));

        index.close();

        assertAll(
                () -> assertFalse(index.swapTo(late)),
                () -> assertTrue(late.isClosed(), "a refused swap must not leak its connection"),
                () -> assertEquals(OptionalInt.of(FIRST),
                        index.id(GamevalType.ITEM, GamevalFixtures.MARKER_NAME),
                        "memoised answers survive close, as SqliteGamevalIndex promises"),
                () -> assertEquals(OptionalInt.empty(), index.id(GamevalType.ITEM, "COLD_NAME")));
    }

    @Test
    void awaitClose_onAnIndexAlreadyClosed_returnsAtOnce() throws InterruptedException {
        SwappableGamevalIndex index = new SwappableGamevalIndex(GamevalIndex.empty());
        AtomicBoolean isClosed = new AtomicBoolean();
        index.close();

        Thread waiter = Thread.ofVirtual().start(() -> {
            try {
                isClosed.set(index.awaitClose(Duration.ofHours(1)));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });

        boolean isDone = waiter.join(Duration.ofSeconds(10));
        waiter.interrupt();
        assertTrue(isDone, "a close before the wait was missed");
        assertTrue(isClosed.get());
    }

    @Test
    void awaitClose_onAnOpenIndex_saysItIsStillOpenAfterTheLimit() throws InterruptedException {
        SwappableGamevalIndex index = new SwappableGamevalIndex(GamevalIndex.empty());

        assertFalse(index.awaitClose(Duration.ofMillis(1)));
        assertFalse(index.isClosed());
        index.close();
    }

    // ---------------------------------------------------------- a lookup that a swap overtakes

    /** Every lookup that a closed index answers with "unknown", and what the new index says to it. */
    static Stream<Arguments> lookups() {
        return Stream.of(
                lookup("id", index -> index.id(GamevalType.ITEM, NAME), OptionalInt.of(SECOND)),
                lookup("require", index -> index.require(GamevalType.ITEM, NAME), SECOND),
                lookup("interfaceId", index -> index.interfaceId(NAME), OptionalInt.of(SECOND)),
                lookup("component", index -> index.component(NAME), Optional.of(new ComponentRef(0, SECOND))),
                lookup("gameval", index -> index.gameval(GamevalType.ITEM, SECOND), Optional.of(NAME)),
                lookup("startingWith", index -> index.startingWith(GamevalType.ITEM, NAME, 1),
                        List.of(new GamevalEntry(GamevalType.ITEM, SECOND, NAME))));
    }

    private static Arguments lookup(String name, Function<GamevalIndex, Object> ask, Object expected) {
        return Arguments.of(name, ask, expected);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("lookups")
    void aLookupOvertakenByASwap_isAnsweredByTheNewIndex(String name, Function<GamevalIndex, Object> ask,
                                                         Object expected) {
        AtomicReference<SwappableGamevalIndex> swappable = new AtomicReference<>();
        StandIn old = new StandIn(OptionalInt.empty(), () -> swappable.get().swapTo(StandIn.knowing(SECOND)));
        swappable.set(new SwappableGamevalIndex(old));

        assertEquals(expected, ask.apply(swappable.get()));
    }

    @Test
    void aNameNeitherIndexKnows_isUnknownAfterOneMoreLook() {
        AtomicReference<SwappableGamevalIndex> swappable = new AtomicReference<>();
        StandIn next = new StandIn(OptionalInt.empty(), () -> { });
        swappable.set(new SwappableGamevalIndex(
                new StandIn(OptionalInt.empty(), () -> swappable.get().swapTo(next))));

        assertEquals(OptionalInt.empty(), swappable.get().id(GamevalType.ITEM, NAME));
        assertEquals(1, next.lookups());
    }

    @Test
    void anUnknownName_isAskedForOnceWhenNothingWasSwapped() {
        StandIn only = new StandIn(OptionalInt.empty(), () -> { });

        assertEquals(OptionalInt.empty(), new SwappableGamevalIndex(only).id(GamevalType.ITEM, NAME));
        assertEquals(1, only.lookups());
    }

    @Test
    void aLookupOvertakenByClose_isUnknownAndNotAskedAgain() {
        AtomicReference<SwappableGamevalIndex> swappable = new AtomicReference<>();
        StandIn only = new StandIn(OptionalInt.empty(), () -> swappable.get().close());
        swappable.set(new SwappableGamevalIndex(only));

        assertEquals(OptionalInt.empty(), swappable.get().id(GamevalType.ITEM, NAME));
        assertEquals(1, only.lookups());
    }

    /** Swaps that keep coming must not hold a script's lookup in a loop. */
    @Test
    void aLookupOvertakenAgainAndAgain_endsAfterTheSecondLook() {
        AtomicReference<SwappableGamevalIndex> swappable = new AtomicReference<>();
        StandIn third = StandIn.knowing(SECOND);
        StandIn second = new StandIn(OptionalInt.empty(), () -> swappable.get().swapTo(third));
        swappable.set(new SwappableGamevalIndex(
                new StandIn(OptionalInt.empty(), () -> swappable.get().swapTo(second))));

        assertEquals(OptionalInt.empty(), swappable.get().id(GamevalType.ITEM, NAME));
        assertEquals(0, third.lookups());
    }

    /** What a swap closes still says which index it was, so these two need no second look. */
    @Test
    void aClosedIndex_stillAnswersWhatItIs() {
        SqliteGamevalIndex index = fixture("a.sqlite", FIRST);
        index.close();

        assertTrue(index.isAvailable());
        assertEquals(Optional.of("1"), index.meta("rows"));
    }

    /** Real files that both hold every name, one swap a round as in a host, and readers that never let up. */
    @Test
    void lookupsDuringASwap_neverMissANameBothFilesHave() throws Exception {
        Path a = GamevalFixtures.writeDb(dir.resolve("a.sqlite"), Optional.empty(), FIRST);
        Path b = GamevalFixtures.writeDb(dir.resolve("b.sqlite"), Optional.empty(), SECOND);
        AtomicInteger misses = new AtomicInteger();
        try (ExecutorService readers = Executors.newFixedThreadPool(READERS)) {
            for (int round = 0; round < SWAP_ROUNDS; round++) {
                SwappableGamevalIndex index = new SwappableGamevalIndex(SqliteGamevalIndex.open(a));
                SqliteGamevalIndex next = SqliteGamevalIndex.open(b);
                AtomicBoolean isSwapped = new AtomicBoolean();
                List<Future<?>> running = Stream.generate(() -> readers.submit(() -> {
                    while (!isSwapped.get()) {
                        // Not memoised, so every one of these reaches the file.
                        if (index.startingWith(GamevalType.ITEM, GamevalFixtures.MARKER_NAME, 1).isEmpty()) {
                            misses.incrementAndGet();
                        }
                    }
                })).limit(READERS).<Future<?>>map(future -> future).toList();
                Thread.sleep(1);
                index.swapTo(next);
                isSwapped.set(true);
                for (Future<?> reader : running) {
                    reader.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                }
                index.close();
            }
        }
        assertEquals(0, misses.get());
    }

    /** An index that knows at most one name and does something first, such as being swapped out. */
    private static final class StandIn implements GamevalIndex {

        private final OptionalInt known;
        private final Runnable beforeAnswering;
        private final AtomicInteger lookups = new AtomicInteger();

        StandIn(OptionalInt known, Runnable beforeAnswering) {
            this.known = known;
            this.beforeAnswering = beforeAnswering;
        }

        static StandIn knowing(int id) {
            return new StandIn(OptionalInt.of(id), () -> { });
        }

        int lookups() {
            return lookups.get();
        }

        private OptionalInt answer() {
            lookups.incrementAndGet();
            beforeAnswering.run();
            return known;
        }

        @Override
        public OptionalInt id(GamevalType type, String gameval) {
            return answer();
        }

        @Override
        public Optional<String> gameval(GamevalType type, int id) {
            return answer().isPresent() ? Optional.of(NAME) : Optional.empty();
        }

        @Override
        public List<GamevalEntry> startingWith(GamevalType type, String prefix, int limit) {
            return answer().stream().mapToObj(id -> new GamevalEntry(type, id, NAME)).toList();
        }

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public Optional<String> meta(String key) {
            return Optional.empty();
        }
    }
}
