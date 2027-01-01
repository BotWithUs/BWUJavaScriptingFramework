package com.botwithus.bot.core.launcher;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.botwithus.bot.api.script.LauncherException;
import com.botwithus.bot.core.launcher.TestLauncherPipe.Client;
import com.botwithus.bot.core.launcher.TestLauncherPipe.Creator;
import com.botwithus.bot.core.pipe.PipeClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The launcher connection over real pipes with made-up names, from the production
 * opener up: which servers it registers with, and that it sends the others nothing.
 */
@EnabledOnOs(OS.WINDOWS)
@Timeout(60)
class LauncherServicePipeTest {

    private static final Duration WAIT = Duration.ofSeconds(10);
    private static final int ATTEMPTS = 3;
    private static final LauncherService.Timings FAST = new LauncherService.Timings(
            List.of(Duration.ofMillis(10), Duration.ofMillis(20)), Duration.ofMillis(30),
            Duration.ofMillis(100), Duration.ofSeconds(2), Duration.ofMillis(1));

    private final String name = TestLauncherPipe.madeUpName();
    private final String user = ServiceScope.current().sid();
    private final WindowsPipeApi api = new WindowsPipeApi();
    private final FakeLauncherService fake = new FakeLauncherService();
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    // rule-exception: {rule:no-casts} - attaching an appender needs logback's own Logger,
    // which the SLF4J facade cannot express; same exception as UiEventDispatcherTest.
    private final Logger logger = (Logger) LoggerFactory.getLogger(LauncherService.class);
    private final LauncherService service = new LauncherService(PipeFrameChannel.opener(name),
            new HelloParams("test", ProcessHandle.current().pid(), Optional.empty()), () -> false, FAST,
            request -> { });

    @BeforeEach
    void captureLogs() {
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void close() {
        service.close();
        logger.detachAppender(logs);
    }

    @Test
    void lowIntegrityServer_isSentNothing_thenTheRealServiceIsUsed() throws Throwable {
        assertSentNothingUntilTheRealServiceIsBack(TestLauncherPipe.serviceSecurity(user).split("S:")[0],
                Creator.LOW_INTEGRITY, "medium integrity");
    }

    @Test
    void serverWithoutALabel_isSentNothing_thenTheRealServiceIsUsed() throws Throwable {
        assertSentNothingUntilTheRealServiceIsBack(TestLauncherPipe.serviceSecurity(user).split("S:")[0],
                Creator.NORMAL, "medium integrity");
    }

    @Test
    void serverOpenToEveryone_isSentNothing_thenTheRealServiceIsUsed() throws Throwable {
        assertSentNothingUntilTheRealServiceIsBack("D:P(A;;GRGW;;;" + user + ")(A;;GRGW;;;WD)S:(ML;;NW;;;ME)",
                Creator.NORMAL, "open to other accounts");
    }

    @Test
    void reconnect_verifiesTheServerAgain() throws Throwable {
        try (TestLauncherPipe first = TestLauncherPipe.service(name)) {
            service.start();
            serveUntilRegistered(first, 1);
        }
        FakeLauncherService.await("the loss", WAIT, () -> !service.isConnected());
        assertSentNothing(TestLauncherPipe.serviceSecurity(user).split("S:")[0], Creator.LOW_INTEGRITY);
        try (TestLauncherPipe back = TestLauncherPipe.service(name)) {
            serveUntilRegistered(back, 2);
        }
    }

    private void assertSentNothingUntilTheRealServiceIsBack(String security, Creator creator, String reason)
            throws Throwable {
        List<TestLauncherPipe> instances = refusedInstances(security, creator);
        try {
            service.start();
            awaitRefusals(instances);
        } finally {
            instances.forEach(TestLauncherPipe::close);
        }
        List<String> warnings = warnings();
        assertEquals(1, warnings.size(), () -> "one line for " + ATTEMPTS + " refusals: " + warnings);
        assertTrue(warnings.getFirst().contains("Launcher not available"), warnings.getFirst());
        assertTrue(warnings.getFirst().contains(reason), warnings.getFirst());
        try (TestLauncherPipe real = TestLauncherPipe.service(name)) {
            serveUntilRegistered(real, 1);
        }
    }

    /** Lets the host reach {@link #ATTEMPTS} instances of such a pipe; it must leave each without a byte. */
    private void assertSentNothing(String security, Creator creator) throws Throwable {
        List<TestLauncherPipe> instances = new ArrayList<>();
        try {
            for (int i = 0; i < ATTEMPTS; i++) {
                TestLauncherPipe instance = TestLauncherPipe.with(name, security, creator);
                instances.add(instance);
                assertEquals(Client.LEFT_SENDING_NOTHING, outcome(instance), "attempt " + i);
            }
            assertFalse(service.isConnected());
            assertEquals(LauncherException.SERVICE_UNAVAILABLE, assertThrows(LauncherException.class,
                    () -> service.call(LauncherProtocol.METHOD_SERVICE_STATUS, Envelope.emptyBody())).code());
        } finally {
            instances.forEach(TestLauncherPipe::close);
        }
    }

    /**
     * {@link #ATTEMPTS} pipes of such a server, all made before the host is started.
     *
     * <p>Every one of them exists before the host can reach the first. Made one at a time as
     * the host visits them, a test thread that stalls between two of them lets the host find
     * no free instance; it reports that as "not reachable", which forgets the reason, so the
     * next refusal counts as a new one and warns again.</p>
     */
    private List<TestLauncherPipe> refusedInstances(String security, Creator creator) throws Throwable {
        List<TestLauncherPipe> instances = new ArrayList<>();
        try {
            for (int i = 0; i < ATTEMPTS; i++) {
                instances.add(TestLauncherPipe.with(name, security, creator));
            }
        } catch (Throwable t) {
            instances.forEach(TestLauncherPipe::close);
            throw t;
        }
        return instances;
    }

    /** Waits for each instance in turn: the host connected to it, then left without a byte. */
    private void awaitRefusals(List<TestLauncherPipe> instances) throws Throwable {
        for (int i = 0; i < instances.size(); i++) {
            assertEquals(Client.LEFT_SENDING_NOTHING, outcome(instances.get(i)), "attempt " + i);
        }
        assertFalse(service.isConnected());
        assertEquals(LauncherException.SERVICE_UNAVAILABLE, assertThrows(LauncherException.class,
                () -> service.call(LauncherProtocol.METHOD_SERVICE_STATUS, Envelope.emptyBody())).code());
    }

    /** What became of the host's visit: it left, or it sent something. */
    private static Client outcome(TestLauncherPipe instance) throws Throwable {
        long deadline = System.nanoTime() + WAIT.toNanos();
        Client seen = instance.client();
        while ((seen == Client.WAITING || seen == Client.CONNECTED) && System.nanoTime() < deadline) {
            Thread.sleep(Duration.ofMillis(1));
            seen = instance.client();
        }
        return seen;
    }

    /** Answers the host on {@code pipe} as the service does, until it has registered {@code count} times. */
    private void serveUntilRegistered(TestLauncherPipe pipe, long count) throws Throwable {
        FrameChannel answers = fake.opener().open();
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (service.registrationCount() < count) {
            assertTrue(System.nanoTime() < deadline, "the host should register with the real service by itself");
            if (pipe.client() != Client.SENT_DATA) {
                Thread.sleep(Duration.ofMillis(1));
                continue;
            }
            answers.send(PipeClient.readFrame((into, offset, length) -> api.read(pipe.handle(), into, offset, length),
                    LauncherProtocol.MAX_BODY_BYTES));
            reply(pipe, answers.read());
        }
        assertTrue(service.isConnected());
    }

    private void reply(TestLauncherPipe pipe, byte[] body) throws IOException {
        api.write(pipe.handle(), ByteBuffer.allocate(Integer.BYTES + body.length).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(body.length).put(body).array());
    }

    private List<String> warnings() {
        return List.copyOf(logs.list).stream().filter(event -> event.getLevel() == Level.WARN)
                .map(ILoggingEvent::getFormattedMessage).toList();
    }
}
