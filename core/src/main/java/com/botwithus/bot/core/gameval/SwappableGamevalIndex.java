package com.botwithus.bot.core.gameval;

import com.botwithus.bot.api.gameval.GamevalEntry;
import com.botwithus.bot.api.gameval.GamevalIndex;
import com.botwithus.bot.api.gameval.GamevalType;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * A {@link GamevalIndex} whose backing index can be replaced while scripts use
 * it — how a background local build reaches connections that were handed the
 * shipped DB at startup. Every answer comes whole from one index, so a single
 * call never mixes two.
 *
 * <p>A swap closes the index it replaces, and a closed index answers "unknown" to
 * whatever it has not memoised. So <b>a lookup that comes back empty is asked once
 * more when a swap overtook it</b>, and a name in both indexes is never missing
 * because of the swap. One more look is enough, because a host swaps an index at
 * most once; it also means that no run of swaps can keep a lookup going. No lookup
 * takes a lock here. Memos live in each delegate, so a swap also drops answers from
 * the old data.</p>
 *
 * <p><b>Resolved ids are not re-resolved.</b> A query that turned a name into an
 * id before the swap keeps that id; only lookups made afterwards see the new
 * index.</p>
 */
public final class SwappableGamevalIndex implements GamevalIndex {

    private final AtomicReference<GamevalIndex> current;
    /** Orders swaps against close, so a swap after close cannot leak the incoming index. */
    private final ReentrantLock lifecycle = new ReentrantLock();
    /** Counted down once by {@link #close()}, under {@link #lifecycle}. */
    private final CountDownLatch closed = new CountDownLatch(1);

    /** Starts out reading {@code initial}, which this index now owns. */
    public SwappableGamevalIndex(GamevalIndex initial) {
        this.current = new AtomicReference<>(Objects.requireNonNull(initial, "initial"));
    }

    /**
     * Makes {@code next} the backing index and closes the previous one. After
     * {@link #close()} this closes {@code next} instead and returns false.
     *
     * @return whether {@code next} was installed
     */
    public boolean swapTo(GamevalIndex next) {
        Objects.requireNonNull(next, "next");
        GamevalIndex previous;
        lifecycle.lock();
        try {
            previous = isClosed() ? next : current.getAndSet(next);
        } finally {
            lifecycle.unlock();
        }
        previous.close();
        return previous != next;
    }

    /** Whether {@link #close()} has been called. */
    boolean isClosed() {
        return closed.getCount() == 0;
    }

    /**
     * Waits until this index is closed, for at most {@code limit}. A close before or
     * during the wait ends it at once.
     *
     * @return whether this index is closed
     */
    boolean awaitClose(Duration limit) throws InterruptedException {
        return closed.await(limit.toNanos(), TimeUnit.NANOSECONDS);
    }

    /** The index lookups currently go to. */
    GamevalIndex current() {
        return current.get();
    }

    @Override
    public OptionalInt id(GamevalType type, String gameval) {
        return ask(index -> index.id(type, gameval), OptionalInt::isEmpty);
    }

    @Override
    public Optional<String> gameval(GamevalType type, int id) {
        return ask(index -> index.gameval(type, id), Optional::isEmpty);
    }

    @Override
    public List<GamevalEntry> startingWith(GamevalType type, String prefix, int limit) {
        return ask(index -> index.startingWith(type, prefix, limit), List::isEmpty);
    }

    /**
     * Asks the current index, and the one that replaced it meanwhile when the answer is
     * empty. {@link #swapTo} installs the new index before it closes the old one, so an
     * answer lost to that close always finds the new one here. {@link #close()} replaces
     * nothing, so after it an empty answer stands.
     */
    private <T> T ask(Function<GamevalIndex, T> lookup, Predicate<T> isEmpty) {
        GamevalIndex asked = current.get();
        T answer = lookup.apply(asked);
        if (!isEmpty.test(answer)) {
            return answer;
        }
        GamevalIndex now = current.get();
        return now == asked ? answer : lookup.apply(now);
    }

    /** Needs no second look: an index still knows this once closed, and so does {@link #meta}. */
    @Override
    public boolean isAvailable() {
        return current.get().isAvailable();
    }

    @Override
    public Optional<String> meta(String key) {
        return current.get().meta(key);
    }

    /**
     * Closes the current index and refuses later swaps. The closed delegate stays
     * installed, so lookups degrade exactly as its own close contract says —
     * memoised answers keep working, cold ones resolve empty — rather than every
     * answer vanishing at once under a script the shutdown left running.
     */
    @Override
    public void close() {
        GamevalIndex previous;
        lifecycle.lock();
        try {
            closed.countDown();
            previous = current.get();
        } finally {
            lifecycle.unlock();
        }
        previous.close();
    }
}
