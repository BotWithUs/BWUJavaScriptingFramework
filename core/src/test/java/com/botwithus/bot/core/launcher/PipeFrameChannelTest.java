package com.botwithus.bot.core.launcher;

import com.botwithus.bot.core.launcher.FrameChannel.ChannelClosedException;
import com.botwithus.bot.core.launcher.FrameChannel.ServerRefusedException;
import com.botwithus.bot.core.launcher.PipeFrameChannel.IdentityQuery;
import com.botwithus.bot.core.launcher.TestLauncherPipe.Client;
import com.botwithus.bot.core.launcher.TestLauncherPipe.Creator;
import com.botwithus.bot.core.pipe.PipeClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The launcher pipe's client on real pipes with made-up names: what it verifies, and how it reads and closes. */
@EnabledOnOs(OS.WINDOWS)
@Timeout(30)
class PipeFrameChannelTest {

    /** {@code SecurityIdentification}. */
    private static final int IDENTIFICATION = 1;
    private static final String OTHER_USER = "S-1-5-21-1-2-3-1001";

    private final WindowsPipeApi api = new WindowsPipeApi();
    private final String name = TestLauncherPipe.madeUpName();

    @Test
    void verifiedServer_framesCrossBothWays() throws Throwable {
        try (TestLauncherPipe server = TestLauncherPipe.service(name);
             FrameChannel channel = PipeFrameChannel.opener(name).open()) {
            channel.send(new byte[]{1, 2, 3});
            assertArrayEquals(new byte[]{1, 2, 3}, readFrame(server));
            assertEquals(0, channel.available());
            api.write(server.handle(), new byte[]{2, 0, 0, 0, 8, 9, 1, 0, 0, 0, 7});
            assertEquals(11, channel.available());
            assertArrayEquals(new byte[]{8, 9}, channel.read());
            assertArrayEquals(new byte[]{7}, channel.read());
        }
    }

    @Test
    void largestFrame_crossesWhole() throws Throwable {
        byte[] body = new byte[LauncherProtocol.MAX_BODY_BYTES];
        body[body.length - 1] = 5;
        try (TestLauncherPipe server = TestLauncherPipe.service(name);
             FrameChannel channel = PipeFrameChannel.opener(name).open()) {
            CompletableFuture<Void> sent = CompletableFuture.runAsync(() -> channel.send(body));
            assertArrayEquals(body, readFrame(server));
            sent.get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void server_mayIdentifyThisHost_butNotActAsIt() throws Throwable {
        try (TestLauncherPipe server = TestLauncherPipe.service(name);
             FrameChannel channel = PipeFrameChannel.opener(name).open()) {
            channel.send(new byte[]{1});
            readFrame(server);
            assertEquals(IDENTIFICATION, server.impersonationLevel());
        }
    }

    @Test
    void anotherUsersPipe_isRefused_andNothingIsSent() throws Throwable {
        String user = ServiceScope.current().sid();
        // States the owner: the default one differs in an administrator session.
        String security = "O:" + user + TestLauncherPipe.serviceSecurity(user);
        try (TestLauncherPipe server = TestLauncherPipe.with(name, security, Creator.NORMAL)) {
            assertRefusedUnsent(server, "it belongs to another account", api::identify, () -> OTHER_USER);
        }
    }

    @Test
    void failedQuery_isRefused_andNothingIsSent() throws Throwable {
        assertRefusedUnsent("could not be verified", handle -> {
            throw new IOException("the query failed");
        }, () -> ServiceScope.current().sid());
    }

    @Test
    void unexpectedQueryFailure_isRefused_andNothingIsSent() throws Throwable {
        assertRefusedUnsent("could not be verified", handle -> {
            throw new IllegalStateException("the query broke");
        }, () -> ServiceScope.current().sid());
    }

    @Test
    void unknownCurrentUser_isRefused_andNothingIsSent() throws Throwable {
        assertRefusedUnsent("could not be verified", api::identify, () -> {
            throw new IllegalStateException("no user");
        });
    }

    @Test
    void identify_failsRatherThanAnswer_whenWindowsRefusesTheQuery() {
        IOException failure = assertThrows(IOException.class, () -> api.identify(MemorySegment.NULL));
        assertTrue(failure.getMessage().startsWith("NtQueryVolumeInformationFile failed"), failure.getMessage());
    }

    @Test
    void plainFile_isNotAPipe(@TempDir Path dir) throws IOException {
        Path file = Files.createFile(dir.resolve("file"));
        try (WindowsPipe open = WindowsPipe.openPath(api, file.toString())) {
            String user = ServiceScope.current().sid();
            assertEquals("it is not a pipe on this computer", open.use(api::identify).refusal(user).orElseThrow());
        }
    }

    @Test
    void noServer_isClosed_notRefused() {
        assertThrows(ChannelClosedException.class, () -> PipeFrameChannel.opener(name).open());
    }

    @Test
    void nameThatIsAPath_isNotOpened() {
        assertThrows(IllegalArgumentException.class, () -> PipeFrameChannel.opener("a\\b").open());
    }

    @Test
    void serverGone_readFails() throws Throwable {
        TestLauncherPipe server = TestLauncherPipe.service(name);
        try (FrameChannel channel = PipeFrameChannel.opener(name).open()) {
            server.close();
            assertThrows(ChannelClosedException.class, channel::read);
            assertThrows(ChannelClosedException.class, () -> channel.send(new byte[]{1}));
            assertEquals(0, channel.available());
        }
    }

    @Test
    void close_endsAReadInProgress_andReleasesTheHandle() throws Throwable {
        try (TestLauncherPipe server = TestLauncherPipe.service(name)) {
            FrameChannel channel = PipeFrameChannel.opener(name).open();
            Thread reader = Thread.ofPlatform().start(() -> assertThrows(ChannelClosedException.class, channel::read));
            assertFalse(reader.join(Duration.ofMillis(200)), "the read should be waiting");
            channel.close();
            assertTrue(reader.join(Duration.ofSeconds(5)), "close should end the read");
            assertFalse(channel.isOpen());
            assertEquals(Client.LEFT_SENDING_NOTHING, server.client());
            assertThrows(ChannelClosedException.class, channel::read);
            channel.close();
        }
    }

    private void assertRefusedUnsent(String reason, IdentityQuery query, Supplier<String> userSid) throws Throwable {
        try (TestLauncherPipe server = TestLauncherPipe.service(name)) {
            assertRefusedUnsent(server, reason, query, userSid);
        }
    }

    private void assertRefusedUnsent(TestLauncherPipe server, String reason, IdentityQuery query,
                                     Supplier<String> userSid) throws Throwable {
        ServerRefusedException refused = assertThrows(ServerRefusedException.class,
                () -> PipeFrameChannel.opener(api, name, query, userSid).open());
        assertTrue(refused.getMessage().contains(reason), refused.getMessage());
        assertEquals(Client.LEFT_SENDING_NOTHING, server.client());
    }

    private byte[] readFrame(TestLauncherPipe server) throws IOException {
        return PipeClient.readFrame((into, offset, length) -> api.read(server.handle(), into, offset, length),
                LauncherProtocol.MAX_BODY_BYTES);
    }
}
