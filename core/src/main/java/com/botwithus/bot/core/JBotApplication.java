package com.botwithus.bot.core;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.diag.StubGuard;
import com.botwithus.bot.api.gameval.GamevalIndex;
import com.botwithus.bot.core.gameval.HostGamevals;
import com.botwithus.bot.core.impl.ClientImpl;
import com.botwithus.bot.core.impl.ClientProviderImpl;
import com.botwithus.bot.core.impl.EventBusImpl;
import com.botwithus.bot.core.impl.GameAPIImpl;
import com.botwithus.bot.core.impl.MessageBusImpl;
import com.botwithus.bot.core.impl.ScriptContextChannel;
import com.botwithus.bot.core.impl.ScriptContextImpl;
import com.botwithus.bot.core.impl.ScriptManagerImpl;
import com.botwithus.bot.core.impl.snapshot.GameSnapshotImpl;
import com.botwithus.bot.core.cache.CacheOpening;
import com.botwithus.bot.core.cache.CacheSource;
import com.botwithus.bot.core.cache.CacheSourceResolver;
import com.botwithus.bot.core.cache.NXTCache;
import com.botwithus.bot.core.cache.NoLocalCacheException;
import com.botwithus.bot.core.pipe.AgentPin;
import com.botwithus.bot.core.pipe.AgentSelection;
import com.botwithus.bot.core.pipe.PipeClient;
import com.botwithus.bot.core.rpc.RpcClient;
import com.botwithus.bot.core.runtime.ConnectionContext;
import com.botwithus.bot.core.runtime.SDNScriptLoader;
import com.botwithus.bot.core.runtime.PipeLink;
import com.botwithus.bot.core.runtime.ScriptGate;
import com.botwithus.bot.core.runtime.ScriptRuntime;
import com.botwithus.bot.core.shm.SharedRegionEventPump;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Optional;

/**
 * Entry point: connects the pipe, loads scripts, and starts the runtime.
 */
public final class JBotApplication {

    private JBotApplication() {}

    private static final Logger log = LoggerFactory.getLogger(JBotApplication.class);

    public static void main(String[] args) {
        // The producer publishes BotWithUs_<pid> per injected game. This entry
        // point starts scripts, so it attaches only to the pinned pid or a lone
        // agent: with several up, "the first" could be someone's own game.
        Optional<AgentSelection.Attach> chosen = chooseAgent();
        if (chosen.isEmpty()) {
            return;
        }
        String pipeName = chosen.get().pipeName();
        long pid = chosen.get().pid();
        log.info("Connecting to pipe {} (pid={})", pipeName, pid);
        try (PipeClient pipe = new PipeClient(pipeName)) {
            RpcClient rpc = new RpcClient(pipe);
            EventBusImpl eventBus = new EventBusImpl();
            MessageBusImpl messageBus = new MessageBusImpl();
            NXTCache nxtCache = openNxtCacheOrNull(pid);
            // Reads the shipped index (or a local build of the client's own) at once; a
            // rebuild against this client's cache, when one is due, runs in the background.
            GamevalIndex gamevals = HostGamevals.openForHost(pid);

            // Pump owns the SHM mapping; we open it before constructing
            // GameAPIImpl so the entity facades (snapshot reads) can read from
            // the same region. ClientImpl borrows the same region.
            SharedRegionEventPump pump = new SharedRegionEventPump(pid, eventBus::publish);
            GameAPIImpl gameAPI = new GameAPIImpl(rpc, nxtCache,
                    () -> new GameSnapshotImpl(pump.region().snapshot()),
                    new StubGuard(),
                    eventBus::publish,
                    gamevals,
                    pump.refusals());
            ClientProviderImpl clientProvider = new ClientProviderImpl();
            ScriptContextImpl context = new ScriptContextImpl(gameAPI, eventBus, messageBus);

            rpc.start();

            ScriptContextChannel scriptCtxChannel = new ScriptContextChannel(rpc, pipeName);

            clientProvider.putClient(pipeName,
                    new ClientImpl(pipeName, gameAPI, eventBus, pipe::isOpen, pump.region()));

            // Local scripts (drop JARs in scripts/) plus, when the launcher has
            // enabled it (-Dbotwithus.sdn.disk=true), the SDN bundle delivered to
            // disk by the launcher's file-courier. rpc is null here: the agent-RPC
            // SDN path is a separate delivery design and is not used.
            List<BotScript> scripts = SDNScriptLoader.loadAllScripts(null);
            log.info("Discovered {} script(s)", scripts.size());

            // Propagate the per-thread connection tag through ConnectionContext so
            // the CLI's stdout interception sees the tag on script virtual threads.
            ScriptRuntime runtime = new ScriptRuntime(context,
                    ConnectionContext::set, ConnectionContext::clear);
            runtime.setPublisherFactory(scriptCtxChannel::publisherFor);
            // This host never reopens the pipe.
            runtime.setPipeLink(() -> new PipeLink(pipe.isOpen(), 0));

            // One gate per connection, shared by the runtime (which tags script
            // threads and revokes) and the RPC client (which enforces).
            ScriptGate scriptGate = new ScriptGate();
            runtime.setScriptGate(scriptGate);
            rpc.setScriptGate(scriptGate);
            gameAPI.setScriptGate(scriptGate);
            runtime.setGameUiLifecycle(gameAPI.gameUiLifecycle());

            ScriptManagerImpl scriptManager = new ScriptManagerImpl(runtime);

            runtime.startAll(scripts);

            // Keep main thread alive until interrupted
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                log.info("Shutting down...");
                scriptManager.shutdown();
                runtime.stopAll();
                scriptCtxChannel.close();
                pump.close();
                rpc.close();
                gameAPI.closeWorldWalker();
                gamevals.close();
            }));

            Thread.currentThread().join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.error("Fatal error: {}", e.getMessage(), e);
        }
    }

    /** The agent {@link AgentPin} allows, or empty after logging why there is none. */
    private static Optional<AgentSelection.Attach> chooseAgent() {
        return switch (AgentPin.fromEnvironment()) {
            case AgentSelection.Attach attach -> Optional.of(attach);
            case AgentSelection.NoAgent none -> notConnecting(none.reason());
            case AgentSelection.Refused refused -> notConnecting(refused.reason());
        };
    }

    private static Optional<AgentSelection.Attach> notConnecting(String reason) {
        log.error("Not connecting: {}", reason);
        return Optional.empty();
    }

    /**
     * Opens the process-wide cache handle. See
     * {@link CacheSourceResolver} for the source precedence — this path
     * needs no {@code -D} flag, and the one it took is logged there. The pid is
     * the one already parsed out of the agent's pipe name above, so the cache is
     * resolved from the client actually being driven rather than from a list of
     * places a client is usually installed. Local only: with no local cache this
     * is null and the reason is logged, never a network fallback. Null on any
     * open failure, which leaves config-type lookups throwing the same clear
     * error they did before. The source is decided before {@link NXTCache} is touched,
     * since that loads the DLL: a wrong path is reported whether or not the DLL is
     * there. Package-private so a test can count what it logs.
     */
    static NXTCache openNxtCacheOrNull(long clientPid) {
        return openNxtCacheOrNull(new CacheSourceResolver(clientPid).resolve(), CacheOpening.forHost());
    }

    /** As {@link #openNxtCacheOrNull(long)}; package-private so a test can stand in for the DLL. */
    static NXTCache openNxtCacheOrNull(CacheSource source, CacheOpening.LocalOpener<NXTCache> opener) {
        try {
            return CacheOpening.open(source, opener);
        } catch (NoLocalCacheException e) {
            CacheOpening.logRefusal(e);
            return null;
        } catch (LinkageError e) {
            CacheOpening.logUnusableLibrary(e);
            return null;
        } catch (Throwable t) {
            log.warn("NXTCache failed to open, config-type lookups will throw: {}",
                    CacheOpening.describe(t));
            return null;
        }
    }
}
