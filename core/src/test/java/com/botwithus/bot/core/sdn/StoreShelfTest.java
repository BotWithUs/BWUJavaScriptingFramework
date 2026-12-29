package com.botwithus.bot.core.sdn;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.ScriptContext;
import com.botwithus.bot.core.runtime.SdnDelivery;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StoreShelfTest {

    private static final String ID = "42";
    private static final Duration SHORT_BUDGET = Duration.ofMillis(200);
    private static final long TEST_TIMEOUT_SECONDS = 10;

    public static final class Shelved implements BotScript {
        @Override public void onStart(ScriptContext context) { }
        @Override public int onLoop() { return 0; }
        @Override public void onStop() { }
    }

    public static final class Broken implements BotScript {
        @Override public void onStart(ScriptContext context) { }
        @Override public int onLoop() { return 0; }
        @Override public void onStop() { }
    }

    private static SdnDelivery.Jar jar(BotScript first, Supplier<BotScript> copies) {
        return new SdnDelivery.Jar(0, List.of(first), List.of(copies));
    }

    /** Fails if the shelf hands back the delivered object: two clients would share its per-run state. */
    @Test
    void freshCopies_areNewInstancesEachTime() {
        StoreShelf shelf = new StoreShelf();
        BotScript delivered = new Shelved();
        shelf.stock(Optional.of(ID), jar(delivered, Shelved::new));

        BotScript first = shelf.freshCopies().getFirst();
        BotScript second = shelf.freshCopies().getFirst();

        assertInstanceOf(Shelved.class, first);
        assertNotSame(delivered, first);
        assertNotSame(first, second);
        assertEquals(Set.of(ID), shelf.catalogueIds());
    }

    /** A build is known only for the class it was delivered with, and an unnamed one is not guessed. */
    @Test
    void buildOf_isTheBuildTheClassWasDeliveredAs() {
        StoreShelf shelf = new StoreShelf();
        shelf.stock(Optional.of(ID), jar(new Shelved(), Shelved::new), OptionalLong.of(38));

        assertEquals(OptionalLong.of(38), shelf.buildOf(shelf.freshCopies().getFirst().getClass()));
        assertEquals(OptionalLong.empty(), shelf.buildOf(Broken.class));

        shelf.stock(Optional.of(ID), jar(new Shelved(), Shelved::new));
        assertEquals(OptionalLong.empty(), shelf.buildOf(Shelved.class));
    }

    /**
     * An update defines a new class of the same name. A script still running the earlier
     * one keeps its older build; keyed by name, it would be reported as the newer one.
     */
    @Test
    void buildOf_afterAnUpdate_keepsTheOlderBuildForTheOlderClass(@TempDir Path dir) throws Exception {
        StoreShelf shelf = new StoreShelf();
        Supplier<BotScript> older = deliveredClass(dir);
        Supplier<BotScript> newer = deliveredClass(dir);
        BotScript running = older.get();
        shelf.stock(Optional.of(ID), jar(running, older), OptionalLong.of(38));
        shelf.stock(Optional.of(ID), jar(newer.get(), newer), OptionalLong.of(41));

        BotScript updated = shelf.freshCopies().getFirst();

        assertEquals(running.getClass().getName(), updated.getClass().getName());
        assertNotSame(running.getClass(), updated.getClass());
        assertEquals(OptionalLong.of(38), shelf.buildOf(running.getClass()));
        assertEquals(OptionalLong.of(41), shelf.buildOf(updated.getClass()));
    }

    /** A provider of {@link Shelved}, defined by a loader of its own as each delivery's classes are. */
    private static Supplier<BotScript> deliveredClass(Path dir) throws IOException {
        Path services = Files.writeString(dir.resolve("services"), Shelved.class.getName());
        ClassLoader loader = new DeliveryLoader(services.toUri().toURL());
        return ServiceLoader.load(BotScript.class, loader).stream()
                .filter(p -> p.type().getClassLoader() == loader).findFirst().orElseThrow();
    }

    /** Defines its own {@link Shelved} and names it as the provider; everything else is the test's. */
    private static final class DeliveryLoader extends ClassLoader {

        private final URL services;

        DeliveryLoader(URL services) {
            super(StoreShelfTest.class.getClassLoader());
            this.services = services;
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!name.equals(Shelved.class.getName())) {
                return super.loadClass(name, resolve);
            }
            synchronized (getClassLoadingLock(name)) {
                Class<?> loaded = findLoadedClass(name);
                return loaded != null ? loaded : defineShelved(name);
            }
        }

        private Class<?> defineShelved(String name) throws ClassNotFoundException {
            try (InputStream in = getParent().getResourceAsStream(name.replace('.', '/') + ".class")) {
                byte[] bytes = in.readAllBytes();
                return defineClass(name, bytes, 0, bytes.length);
            } catch (IOException e) {
                throw new ClassNotFoundException(name, e);
            }
        }

        @Override
        public Enumeration<URL> getResources(String name) throws IOException {
            return name.equals("META-INF/services/" + BotScript.class.getName())
                    ? Collections.enumeration(List.of(services)) : super.getResources(name);
        }
    }

    @Test
    void aCopyWhoseConstructorThrows_isSkippedAndTheRestStillCome() {
        StoreShelf shelf = new StoreShelf();
        shelf.stock(Optional.of(ID), jar(new Shelved(), Shelved::new));
        shelf.stock(Optional.of("43"), jar(new Broken(), () -> {
            throw new IllegalStateException("constructor threw");
        }));

        List<BotScript> copies = shelf.freshCopies();

        assertEquals(1, copies.size());
        assertInstanceOf(Shelved.class, copies.getFirst());
    }

    /**
     * S6: a copy whose constructor blocks is skipped after the budget, so the connect
     * or reload asking for copies is not held. Fails if copies are made inline.
     */
    @Test
    @Timeout(TEST_TIMEOUT_SECONDS)
    void aCopyWhoseConstructorBlocks_isSkippedAfterTheBudget_andTheRestStillCome() {
        StoreShelf shelf = new StoreShelf(SHORT_BUDGET);
        CountDownLatch release = new CountDownLatch(1);
        shelf.stock(Optional.of(ID), jar(new Shelved(), Shelved::new));
        shelf.stock(Optional.of("43"), jar(new Broken(), () -> {
            awaitQuietly(release);
            return new Broken();
        }));
        try {
            List<BotScript> copies = shelf.freshCopies();

            assertEquals(1, copies.size());
            assertInstanceOf(Shelved.class, copies.getFirst());
        } finally {
            release.countDown();
        }
    }

    /**
     * B1: a copy that overran its budget is remembered, so a second call costs no
     * second budget and starts no second thread. Fails if each call retries it.
     */
    @Test
    @Timeout(TEST_TIMEOUT_SECONDS)
    void twoCallsOnABlockingCopy_costOneBudgetAndOneThread() {
        StoreShelf shelf = new StoreShelf(SHORT_BUDGET);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger attempts = new AtomicInteger();
        shelf.stock(Optional.of(ID), jar(new Broken(), () -> {
            attempts.incrementAndGet();
            awaitQuietly(release);
            return new Broken();
        }));
        try {
            shelf.freshCopies();
            Instant second = Instant.now();
            List<BotScript> again = shelf.freshCopies();

            assertTrue(again.isEmpty());
            assertTrue(Duration.between(second, Instant.now()).compareTo(SHORT_BUDGET) < 0,
                    "the second call does not wait out another budget");
            assertEquals(1, attempts.get());
            assertEquals(1, Thread.getAllStackTraces().keySet().stream()
                    .filter(t -> t.getName().equals("sdn-construct-" + Broken.class.getName())).count());
        } finally {
            release.countDown();
        }
    }

    /** L2: an interrupted caller starts no copy at all, and keeps its interrupt. */
    @Test
    void anInterruptedCaller_startsNoCopy() {
        StoreShelf shelf = new StoreShelf(SHORT_BUDGET);
        AtomicInteger attempts = new AtomicInteger();
        shelf.stock(Optional.of(ID), jar(new Shelved(), () -> {
            attempts.incrementAndGet();
            return new Shelved();
        }));
        Thread.currentThread().interrupt();
        try {
            assertTrue(shelf.freshCopies().isEmpty());
            assertEquals(0, attempts.get());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void anUnpairedDelivery_isShelvedUnderNoCatalogueId() {
        StoreShelf shelf = new StoreShelf();
        shelf.stock(Optional.empty(), jar(new Shelved(), Shelved::new));

        assertTrue(shelf.catalogueIds().isEmpty());
        assertEquals(Set.of(Shelved.class.getName()), shelf.classes());
    }
}
