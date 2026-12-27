package com.botwithus.bot.core.runtime;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.core.crypto.DefinedBundle;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The delivery path from a defined jar to its scripts, through the real
 * {@code SDNScriptLoader.toDelivery}. On a stock JDK a jar's loader is not the SDN
 * loader, so its providers load from the unnamed module, as a non-modular delivered
 * jar's would; the construction path under test is the same either way.
 */
class SdnDeliveryConstructionTest {

    /** For a constructor that ends by itself: the call returns as soon as it does. */
    private static final Duration LONG_BUDGET = Duration.ofMinutes(2);
    /** For the one that does not, so the whole budget is waited out. */
    private static final Duration SHORT_BUDGET = Duration.ofMillis(300);
    /** Longest the call may take on {@link #SHORT_BUDGET}, with room for a busy machine. */
    private static final Duration ON_TIME = Duration.ofSeconds(3);
    private static final long TEST_TIMEOUT_SECONDS = 120;
    /** Constructor body that runs the {@link HookedLoader}'s hook. */
    private static final String RUN_LOADER = "((Runnable) getClass().getClassLoader()).run();";
    private static final String SERVICES = "META-INF/services/com.botwithus.bot.api.BotScript";

    @TempDir
    Path dir;

    /**
     * The constructor waits until the test releases it, which is only after the call has
     * returned. Fails if {@code jarOf} constructs inline: the call would never return. Also
     * fails if the call takes {@link #ON_TIME} or longer, as with a budget ten times too long.
     */
    @Test
    @Timeout(TEST_TIMEOUT_SECONDS)
    void aScriptWhoseConstructorOverrunsTheBudget_isAStall_andTheCallReturnsOnTime() throws Exception {
        CountDownLatch waiting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        Runnable untilReleased = () -> {
            waiting.countDown();
            awaitQuietly(release);
            finished.countDown();
        };
        try (URLClassLoader loader = loaderFor("Slow", RUN_LOADER, untilReleased)) {
            Instant start = Instant.now();

            SdnDelivery delivery = SDNScriptLoader.toDelivery(bundleOf(loader), SHORT_BUDGET);

            Duration took = Duration.between(start, Instant.now());
            assertEquals(1, finished.getCount(), "the call returned only after the constructor had");
            assertTrue(took.compareTo(ON_TIME) < 0, () -> "took " + took.toMillis() + " ms");
            assertEquals(List.of(new SdnDelivery.Stall(0, "probe.Slow")), delivery.stalls());
            assertTrue(delivery.jars().isEmpty());
            waiting.await();
            release.countDown();
            finished.await();
        } finally {
            release.countDown();
        }
    }

    /** A constructor that returns is loaded, and each copy is a new instance. */
    @Test
    void aScriptThatConstructs_isLoaded_andItsCopiesAreNewInstances() throws Exception {
        try (URLClassLoader loader = loaderFor("Quick", "")) {
            SdnDelivery delivery = SDNScriptLoader.toDelivery(bundleOf(loader), LONG_BUDGET);

            SdnDelivery.Jar jar = delivery.jars().getFirst();
            BotScript copy = jar.copies().getFirst().get();
            assertEquals("probe.Quick", copy.getClass().getName());
            assertNotSame(jar.scripts().getFirst(), copy);
            assertTrue(delivery.stalls().isEmpty());
        }
    }

    /** A constructor that throws costs that script only, and is not a stall. */
    @Test
    void aScriptWhoseConstructorThrows_isSkipped_notStalled() throws Exception {
        try (URLClassLoader loader = loaderFor("Broken", "if (true) { throw new IllegalStateException(\"no\"); }")) {
            SdnDelivery delivery = SDNScriptLoader.toDelivery(bundleOf(loader), LONG_BUDGET);

            assertTrue(delivery.jars().isEmpty());
            assertTrue(delivery.stalls().isEmpty());
        }
    }

    /** A jar's loader that a probe compiled apart from this test can call back through. */
    private static final class HookedLoader extends URLClassLoader implements Runnable {

        private final Runnable hook;

        HookedLoader(URL jar, Runnable hook) {
            super(new URL[]{jar}, BotScript.class.getClassLoader());
            this.hook = hook;
        }

        @Override
        public void run() {
            hook.run();
        }
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static DefinedBundle bundleOf(ClassLoader loader) {
        return new DefinedBundle(1, List.of(new DefinedBundle.Jar(0, loader)));
    }

    private URLClassLoader loaderFor(String name, String body) throws IOException, URISyntaxException {
        return loaderFor(name, body, () -> { });
    }

    /** A loader over a jar holding one BotScript provider whose constructor runs {@code body}. */
    private URLClassLoader loaderFor(String name, String body, Runnable hook)
            throws IOException, URISyntaxException {
        Path src = dir.resolve(name + "-src");
        Files.createDirectories(src.resolve("probe"));
        Files.writeString(src.resolve("probe/" + name + ".java"), "package probe;\n"
                + "public class " + name + " implements com.botwithus.bot.api.BotScript {\n"
                + "  public " + name + "() throws Exception { " + body + " }\n"
                + "  public void onStart(com.botwithus.bot.api.ScriptContext c) {}\n"
                + "  public int onLoop() { return -1; }\n"
                + "  public void onStop() {}\n"
                + "}\n");
        Path classes = dir.resolve(name + "-classes");
        Files.createDirectories(classes);
        String api = Path.of(BotScript.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        assertEquals(0, javac.run(null, null, null, "-cp", api, "-d", classes.toString(),
                src.resolve("probe/" + name + ".java").toString()), "the probe must compile");
        Path jar = dir.resolve(name + ".jar");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new JarEntry("probe/" + name + ".class"));
            out.write(Files.readAllBytes(classes.resolve("probe/" + name + ".class")));
            out.closeEntry();
            out.putNextEntry(new JarEntry(SERVICES));
            out.write(("probe." + name).getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        return new HookedLoader(jar.toUri().toURL(), hook);
    }
}
