package com.botwithus.bot.cli;

import com.botwithus.bot.cli.groups.GroupsFile;
import com.botwithus.bot.cli.log.LogBuffer;
import com.botwithus.bot.cli.log.LogCapture;
import com.botwithus.bot.core.cache.CacheHandles;
import com.botwithus.bot.core.cache.CacheSource;
import com.botwithus.bot.core.cache.NXTCache;
import com.botwithus.bot.core.pipe.PipeClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Every connect asks for the cache of the client it connects to. The connects
 * are real, over a {@link TestPipeServer} and a {@link TestAgentMapping}; only
 * the cache open is a stand-in. It records the directory and then fails, because
 * an {@link NXTCache} cannot exist without {@code NXTCache.dll}. Sharing an open
 * handle is covered by {@code CacheHandlesTest}.
 */
@EnabledOnOs(OS.WINDOWS)
class CliContextCacheHandleTest {

    /** Not real Windows pids (those are multiples of 4). */
    private static final long LIVE_PID = 999_999_989L;
    private static final long BETA_PID = 999_999_985L;

    @TempDir
    Path tempDir;

    private final Map<Long, CacheSource> sources = new HashMap<>();
    private final List<Path> opened = new CopyOnWriteArrayList<>();
    private CliContext ctx;

    @BeforeEach
    void setUp() {
        PrintStream discard = new PrintStream(OutputStream.nullOutputStream());
        LogBuffer logBuffer = new LogBuffer();
        CacheHandles<NXTCache> caches = new CacheHandles<>(sources::get, directory -> {
            opened.add(directory);
            throw new IOException("no NXTCache.dll in this test");
        });
        ctx = new CliContext(logBuffer, new LogCapture(logBuffer, discard, discard),
                tempDir.resolve(GroupsFile.FILE_NAME), Runnable::run, caches);
    }

    @AfterEach
    void tearDown() {
        ctx.disconnectAll(true);
    }

    @Test
    void clientsOnDifferentInstalls_eachOpenTheirOwnCache() throws Throwable {
        Path live = clientReads(LIVE_PID, "RuneScape");
        Path beta = clientReads(BETA_PID, "RuneScape-BETA");

        connect(LIVE_PID);
        connect(BETA_PID);

        assertEquals(List.of(live, beta), opened);
    }

    @Test
    void afterACacheThatDidNotOpen_theNextConnectTriesAgain() throws Throwable {
        Path live = clientReads(LIVE_PID, "RuneScape");
        clientReads(BETA_PID, "RuneScape");

        connect(LIVE_PID);
        connect(BETA_PID);

        assertEquals(List.of(live, live), opened);
    }

    private Path clientReads(long pid, String directoryName) {
        Path directory = tempDir.resolve(directoryName);
        sources.put(pid, new CacheSource.LocalDirectory(directory, false));
        return directory;
    }

    /**
     * Connects to a stand-in for {@code pid}'s agent, which is gone again on return.
     * It must go before the host's end closes: it answers nothing, and closing a pipe
     * waits for the read the host has outstanding on it.
     */
    private void connect(long pid) throws Throwable {
        String pipe = PipeClient.NAME_PREFIX + pid;
        int before = ctx.getConnections().size();
        TestAgentMapping mapping = new TestAgentMapping(pid);
        try (mapping; TestPipeServer server = new TestPipeServer(pipe)) {
            ctx.connect(pipe);
            assertEquals(TestPipeServer.ClientState.CONNECTED, server.clientState());
            assertEquals(before + 1, ctx.getConnections().size(), "a cache that did not open must not fail the connect");
        }
    }
}
