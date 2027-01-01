package com.botwithus.bot.cli;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.config.ConfigField;
import com.botwithus.bot.api.config.ScriptConfig;
import com.botwithus.bot.api.diag.StubGuard;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.botwithus.bot.cli.alerts.Alerts;
import com.botwithus.bot.cli.alerts.Integrations;
import com.botwithus.bot.cli.alerts.LiveClientDirectory;
import com.botwithus.bot.cli.clients.ClientRecord;
import com.botwithus.bot.cli.clients.ClientRegistry;
import com.botwithus.bot.cli.clients.JsonClientStore;
import com.botwithus.bot.cli.clients.LiveClient;
import com.botwithus.bot.cli.events.ClientKey;
import com.botwithus.bot.cli.events.ClientKeys;
import com.botwithus.bot.cli.events.ConnectionHistory;
import com.botwithus.bot.cli.events.GameEventBridge;
import com.botwithus.bot.cli.events.HostEvent.ClientClosed;
import com.botwithus.bot.cli.events.HostEvent.ClientForgotten;
import com.botwithus.bot.cli.events.HostEvent.CloseCause;
import com.botwithus.bot.cli.events.HostEvent.ScriptLoadFailed;
import com.botwithus.bot.cli.events.HostEventBus;
import com.botwithus.bot.cli.events.RunnerEventBridge;
import com.botwithus.bot.cli.groups.ClientGroup;
import com.botwithus.bot.cli.groups.GroupId;
import com.botwithus.bot.cli.groups.GroupStore;
import com.botwithus.bot.cli.groups.GroupsFile;
import com.botwithus.bot.cli.groups.StartWhenBackDrain;
import com.botwithus.bot.cli.groups.StartWhenBackQueue;
import com.botwithus.bot.cli.log.LogBuffer;
import com.botwithus.bot.cli.launcher.GameExits;
import com.botwithus.bot.cli.management.ManagementControl;
import com.botwithus.bot.cli.management.ManagementFile;
import com.botwithus.bot.cli.management.ManagementSettings;
import com.botwithus.bot.cli.management.ManagementStartup;
import com.botwithus.bot.cli.management.ManagementTargets;
import com.botwithus.bot.cli.management.OrchestratorAuditLog;
import com.botwithus.bot.cli.management.Scope;
import com.botwithus.bot.cli.management.ScopedClientLauncher;
import com.botwithus.bot.cli.management.ScopedClientOrchestrator;
import com.botwithus.bot.cli.management.ScopedClientProvider;
import com.botwithus.bot.cli.log.LogCapture;
import com.botwithus.bot.cli.sdn.StoreRegistrar;
import com.botwithus.bot.cli.scripts.AfterReload;
import com.botwithus.bot.cli.scripts.ManagementReload;
import com.botwithus.bot.cli.scripts.ReloadSummary;
import com.botwithus.bot.cli.scripts.ReloadTarget;
import com.botwithus.bot.cli.scripts.ScriptReloader;
import com.botwithus.bot.cli.settings.HostSettings;
import com.botwithus.bot.cli.settings.ReconnectPolicySettings;
import com.botwithus.bot.cli.settings.SettingKeys;
import com.botwithus.bot.cli.stream.StreamManager;
import com.botwithus.bot.core.alerts.AlertGateway;
import com.botwithus.bot.core.secrets.CredentialStore;
import com.botwithus.bot.core.launcher.AttachResult;
import com.botwithus.bot.core.launcher.HostClientLauncher;
import com.botwithus.bot.core.launcher.UnavailableHostClientLauncher;
import com.botwithus.bot.core.impl.ClientImpl;
import com.botwithus.bot.core.impl.ClientProviderImpl;
import com.botwithus.bot.core.impl.EventBusImpl;
import com.botwithus.bot.core.impl.GameAPIImpl;
import com.botwithus.bot.core.impl.MessageBusImpl;
import com.botwithus.bot.core.impl.snapshot.GameSnapshotImpl;
import com.botwithus.bot.core.impl.ScriptContextChannel;
import com.botwithus.bot.core.impl.ScriptContextImpl;
import com.botwithus.bot.core.impl.ScriptManagerImpl;
import com.botwithus.bot.core.pipe.PipeClient;
import com.botwithus.bot.core.rpc.ReconnectController;
import com.botwithus.bot.core.rpc.ReconnectPolicy;
import com.botwithus.bot.core.rpc.RpcClient;
import com.botwithus.bot.core.runlog.AgentInfoProbe;
import com.botwithus.bot.core.runlog.HostIdentity;
import com.botwithus.bot.core.runlog.RunLogs;
import com.botwithus.bot.core.config.ManagementSettingsStore;
import com.botwithus.bot.core.config.ScriptProfileStore;
import com.botwithus.bot.api.event.GameEvent;
import com.botwithus.bot.api.event.ScriptLoadFailedEvent;
import com.botwithus.bot.core.runtime.ConnectionContext;
import com.botwithus.bot.core.runtime.LoadIssues;
import com.botwithus.bot.core.runtime.LoadReport;
import com.botwithus.bot.core.runtime.LocalScriptLoader;
import com.botwithus.bot.core.runtime.SDNScriptLoader;
import com.botwithus.bot.core.runtime.ScriptCopies;
import com.botwithus.bot.core.runtime.ScriptFolder;
import com.botwithus.bot.core.runtime.ManagementCallerTag;
import com.botwithus.bot.core.runtime.ScriptGate;
import com.botwithus.bot.core.runtime.ScriptLoadResult;
import com.botwithus.bot.core.runtime.ScriptRuntime;
import com.botwithus.bot.core.sdn.StoreRestorer;
import com.botwithus.bot.core.sdn.StoreShelf;
import com.botwithus.bot.core.shm.SharedRegion;
import com.botwithus.bot.core.shm.SharedRegionEventPump;

import com.botwithus.bot.core.runtime.ScriptRunner;
import com.botwithus.bot.cli.watch.ScriptWatchControl;
import com.botwithus.bot.core.impl.ManagementContextImpl;
import com.botwithus.bot.core.impl.SharedStateImpl;
import com.botwithus.bot.core.runtime.ManagementScriptRunner;
import com.botwithus.bot.core.runtime.ManagementScriptRuntime;
import com.botwithus.bot.core.runtime.ManagementLoadReport;
import com.botwithus.bot.core.runtime.ManagementScriptLoader;
import com.botwithus.bot.api.isc.MessageBus;
import com.botwithus.bot.api.isc.SharedState;
import com.botwithus.bot.api.script.ManagementContext;
import com.botwithus.bot.api.script.ManagementScript;
import com.botwithus.bot.core.cache.CacheHandles;
import com.botwithus.bot.core.cache.CacheOpening;
import com.botwithus.bot.core.cache.CacheSource;
import com.botwithus.bot.core.cache.CacheSourceResolver;
import com.botwithus.bot.core.cache.NXTCache;
import com.botwithus.bot.core.cache.NoLocalCacheException;
import com.botwithus.bot.core.gameval.GamevalIndexes;
import com.botwithus.bot.core.voice.VoiceConsent;
import com.botwithus.bot.core.voice.VoiceConsentFile;
import com.botwithus.bot.core.voice.VoiceInputService;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.ServiceConfigurationError;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;

public class CliContext {

    private static final Logger log = LoggerFactory.getLogger(CliContext.class);

    /** How long forgetting a client, or saving the clients at shutdown, waits for queued host events. */
    private static final Duration HOST_EVENT_FLUSH = Duration.ofSeconds(2);
    /** How often an attach retries an agent pipe or mapping that is not up yet. */
    private static final Duration ATTACH_RETRY_INTERVAL = Duration.ofMillis(250);

    @FunctionalInterface
    public interface ImageDisplay {
        void display(BufferedImage image);
    }

/** Progress indicator that can be started and completed with an image or error. */
    public interface ProgressDisplay {
        /** Show an indeterminate progress bar with a label. Returns an opaque handle. */
        Object start(String label);
        /** Replace the progress bar with an inline image. */
        void completeWithImage(Object handle, BufferedImage image);
        /** Replace the progress bar with an error message. */
        void completeWithError(Object handle, String message);
    }

    private final LogBuffer logBuffer;
    private final LogCapture logCapture;
    private final ClientProviderImpl clientProvider = new ClientProviderImpl();
    // Read from the render thread every frame while the command thread, the pipe
    // scanner and reconnects mutate them: copy-on-write, insertion-ordered.
    private final OrderedSnapshotMap<String, Connection> connections = new OrderedSnapshotMap<>();
    /** Guards every change to the connection table together with the active name. */
    private final Object connectionLock = new Object();
    private volatile String activeConnectionName;
    private volatile String mountedConnectionName;
    private ImageDisplay imageDisplay;
    private ProgressDisplay progressDisplay;
    private StreamManager streamManager;
    private Consumer<ScriptRunner> configPanelOpener;
    private volatile LoadReport lastLoadReport = LoadReport.EMPTY;
    /** Whether a load pass has finished, even over an empty folder. Guarded by {@link #loadPassLock}. */
    private boolean hasLoadedScripts;
    /**
     * Held for a load pass over {@code scripts/} and while its scripts are made again for
     * another client: a pass deletes the files the other reads. Taken after
     * {@link #reloadLock}, never before it.
     */
    private final Object loadPassLock = new Object();
    /**
     * The failed-load list across load passes and both script folders. Kept
     * apart from the host bus on purpose: the bus reports each failure once as
     * it happens, this answers "what is broken now" at any later time.
     */
    private final LoadIssues loadIssues = new LoadIssues();
    /** One reload at a time: the watcher, a button and a command can all start one. */
    private final Object reloadLock = new Object();
    // Watches the directory the loader actually reads, not "scripts" under the
    // working directory: those differ as soon as -Dbotwithus.scripts.dir or the
    // ~/.botwithus fallback is in play, and a watch on the wrong one never fires.
    private final ScriptWatchControl watchControl = new ScriptWatchControl(
            LocalScriptLoader::scriptsDir, this::onScriptFoldersChanged, line -> out().println(line));
    private ScriptProfileStore profileStore;
    private AutoStartManager autoStartManager;
    private ClientManager clientManager;
    private ManagementScriptRuntime managementRuntime;
    /**
     * Marks management-script threads for plugin-UI ownership. One for the process,
     * because one management thread acts on every connection: the management runtime
     * tags with it and every connection's {@code GameAPIImpl} reads it.
     */
    private final ManagementCallerTag managementCallerTag = new ManagementCallerTag();
    private final CacheHandles<NXTCache> nxtCaches;
    private final GamevalIndexes gamevals;
    private final GroupStore groupStore;
    private final StartWhenBackQueue startWhenBack;
    private final StartWhenBackDrain startWhenBackDrain;
    /** Runs saves and other work that must not hold up the thread that asked for it. */
    private final Executor background;
    // Volatile: connections and runtimes read it from their own threads.
    private volatile HostSettings settings;
    /** Guarded by {@code this}; set by {@link #startAlerts()}. */
    private Alerts alerts;
    /** Guarded by {@code this}; set by {@link #bindAlertsToLauncher}, whichever of the two runs first. */
    private AlertGateway alertGateway;
    /** Host-level events; unlike a connection's bus it exists with no client connected. */
    private final HostEventBus hostEvents = new HostEventBus();
    /**
     * The one voice input every script on every connection shares (there is one microphone).
     * Building it starts nothing; the engine thread and the microphone open on the first
     * {@code listen}. Closed from the two shutdown paths by {@link #closeVoice()}.
     */
    private final VoiceInputService voice = VoiceInputService.windowsDefaultMicrophone();
    /**
     * Which scripts may use {@link #voice}. Every connection's runtime goes through it, so
     * a script reaches the microphone only once the user has allowed it. Decisions are kept
     * in the data folder; undecided scripts are asked through the GUI's prompt, and stay
     * refused in a host with no GUI.
     */
    private final VoiceConsent voiceConsent = new VoiceConsent(VoiceConsentFile.inUserHome());
    private final ConnectionHistory connectionHistory = new ConnectionHistory();
    private final Clock clock = Clock.systemUTC();
    /**
     * Where script runs log. File-less until {@link #setRunLogs} is called by the
     * entry point, so a context built by a test never writes to the user's home.
     */
    private volatile RunLogs runLogs = RunLogs.withoutFiles(HostIdentity.current(CliContext.class), clock);
    /** Hands each connection the integer its run logs carry in place of its name. */
    private final AtomicInteger nextSlot = new AtomicInteger();
    /** Keys and publishes every client event; see {@link ClientKeys}. */
    private final ClientKeys clientKeys = new ClientKeys(hostEvents, this::isPipeLive);
    private final RunnerEventBridge runnerEvents = new RunnerEventBridge(hostEvents, clientKeys, clock);
    private final GameEventBridge gameEvents = new GameEventBridge(clientKeys);
    private final ConnectionStatusTracker statusTracker = new ConnectionStatusTracker(
            task -> Thread.ofVirtual().name("connection-status").start(task),
            ConnectionStatusTracker.POLL_INTERVAL, this::onStatusRefreshed);
    private final ClientRegistry clientRegistry;
    /** Each management script's targets; read on first use. */
    private final ManagementTargets managementTargets;
    private final OrchestratorAuditLog orchestratorAudit = new OrchestratorAuditLog(hostEvents::publish, clock);
    private final ManagementControl managementControl;
    /** Starts the scripts that should run once the first management load pass has registered them. */
    private final ManagementStartup managementStartup;
    /** Management scripts' defaults and per-target settings, shared with their runners. */
    private final ManagementSettingsStore managementSettingsStore;
    private final ManagementSettings managementSettings;

    private final PidClaims pidClaims = new PidClaims();
    /** Every Store delivery since the host started, in memory only; see {@link StoreShelf}. */
    private final StoreShelf storeShelf = new StoreShelf();
    /** Set by the entry point that has a Store; a host without one restores nothing. */
    private volatile StoreRestorer storeRestorer;
    private volatile HostClientLauncher clientLauncher = new UnavailableHostClientLauncher();
    private final GameExits gameExits = new GameExits();

    public CliContext(LogBuffer logBuffer, LogCapture logCapture) {
        this(logBuffer, logCapture, DEFAULT_GROUPS_FILE);
    }

    /**
     * @param groupsFile where groups persist; remembered clients and the
     *                   start-when-back queue persist beside it. Package-private
     *                   so tests can keep them out of the user's real home directory.
     */
    CliContext(LogBuffer logBuffer, LogCapture logCapture, Path groupsFile) {
        this(logBuffer, logCapture, groupsFile,
                task -> Thread.ofVirtual().name("host-background").start(task));
    }

    /**
     * @param background runs the writes of {@code clients.json} and the starts
     *                   queued for a client that is back. Package-private so a
     *                   test can run them in line and see their effects as soon
     *                   as the host events are delivered.
     */
    CliContext(LogBuffer logBuffer, LogCapture logCapture, Path groupsFile, Executor background) {
        this(logBuffer, logCapture, groupsFile, background, cachePerClient(CacheOpening.forHost()),
                GamevalIndexes.forHost(CliContext::cacheOfClient));
    }

    /**
     * @param nxtCaches the game cache handles connections read. Package-private so a
     *                  test can see which caches are opened without {@code NXTCache.dll}.
     * @param gamevals  the gameval name indexes connections read, package-private for the
     *                  same reason
     */
    CliContext(LogBuffer logBuffer, LogCapture logCapture, Path groupsFile, Executor background,
               CacheHandles<NXTCache> nxtCaches, GamevalIndexes gamevals) {
        this.nxtCaches = nxtCaches;
        this.gamevals = gamevals;
        this.logBuffer = logBuffer;
        this.logCapture = logCapture;
        this.background = background;
        this.clientManager = new ClientManager(this);
        this.clientRegistry = new ClientRegistry(
                new JsonClientStore(groupsFile.resolveSibling(JsonClientStore.FILE_NAME)),
                this::liveClient, connectionHistory, hostEvents::publish, clock, background);
        this.groupStore = new GroupStore(new GroupsFile(groupsFile));
        this.startWhenBack = new StartWhenBackQueue(groupsFile.resolveSibling(StartWhenBackQueue.FILE_NAME));
        this.startWhenBackDrain = new StartWhenBackDrain(startWhenBack, this::liveRuntime, this::clientScripts,
                background, line -> out().println(line));
        this.managementTargets = new ManagementTargets(
                new ManagementFile(groupsFile.resolveSibling(ManagementFile.FILE_NAME)), groupStore);
        this.managementControl = new ManagementControl(this::managementRuntimeOrInit, managementTargets,
                groupStore, clientManager);
        this.managementStartup = new ManagementStartup(managementControl);
        this.managementSettingsStore = new ManagementSettingsStore(
                groupsFile.resolveSibling(CONFIG_DIR_NAME), background);
        this.managementSettings = new ManagementSettings(managementSettingsStore, managementTargets, groupStore);
        hostEvents.subscribe(connectionHistory);
        hostEvents.subscribe(clientRegistry);
    }

    /**
     * The NXTCache handle for the client running as {@code clientPid}: the one
     * already open on that client's cache directory, else a new one. Clients on
     * one install share a handle and clients on different installs do not; see
     * {@link CacheHandles}.
     *
     * <p>{@link CacheSourceResolver} finds the directory (an explicit
     * {@code -Dnxtcache.path} override, else the cache the client names in its
     * own {@code preferences.cfg}, else a known install location), so a shipped
     * install needs no flag, and it never reads the cache over the network.</p>
     *
     * <p>Returns {@code null}, with the reason logged, when there is no local
     * cache or it does not open; config-type lookups on that connection then
     * throw a clear error. The failure is not remembered, so the next connection
     * tries again, but this one keeps its {@code null} until it reconnects as a
     * new connection. An {@code NXTCache.dll} that does not load is the exception:
     * the JVM tries that once, so it needs a host restart.</p>
     *
     * <p>Package-private so a test can call it in a host without {@code NXTCache.dll}.</p>
     *
     * @param clientPid the pid of the client being connected
     */
    NXTCache nxtCacheFor(long clientPid) {
        try {
            return nxtCaches.forClient(clientPid);
        } catch (NoLocalCacheException e) {
            CacheOpening.logRefusal(e);
        } catch (LinkageError e) {
            CacheOpening.logUnusableLibrary(e);
        } catch (Throwable t) {
            log.warn("NXTCache failed to open, config-type lookups will throw: {}", t.getMessage());
        }
        return null;
    }

    /**
     * Handles on the cache each client itself uses, found from its pid. Package-private so
     * a test can check that with {@code opener} standing in for {@code NXTCache.dll}.
     */
    static CacheHandles<NXTCache> cachePerClient(CacheOpening.LocalOpener<NXTCache> opener) {
        return new CacheHandles<>(CliContext::cacheOfClient, opener);
    }

    private static CacheSource cacheOfClient(long clientPid) {
        return new CacheSourceResolver(clientPid).resolve();
    }

    /**
     * Release the gameval indexes. Called from the two shutdown paths
     * (the {@code exit} command and the GUI's close handler) — not from
     * {@link #disconnectAll(boolean)}, which is also a mid-session operation.
     * A later connection simply opens its index again.
     */
    public void closeGamevals() {
        gamevals.close();
    }

    /**
     * Starts deciding alerts for ntfy, Slack and Discord, as the {@code alerts.*}
     * settings say (all off until the user turns a service on); the launcher sends
     * them once {@link #bindAlertsToLauncher} has connected it. Call once, from the
     * composition root, after {@link #setSettings}; a second call returns the same
     * integrations.
     *
     * @return what the Integrations section of the Settings page binds to
     * @throws IllegalStateException if no settings are set
     */
    public Integrations startAlerts() {
        return startAlerts(Alerts::openHostCredentials);
    }

    /**
     * {@link #startAlerts()} over a given credential store, so a test can keep the
     * one-time move of old alert secrets away from the machine's real store.
     */
    synchronized Integrations startAlerts(Supplier<CredentialStore> credentials) {
        if (settings == null) {
            throw new IllegalStateException("settings must be set before alerts start");
        }
        if (alerts == null) {
            alerts = Alerts.start(settings, hostEvents, new LiveClientDirectory(this), connectionHistory,
                    credentials.get());
            if (alertGateway != null) {
                alerts.bindLauncher(alertGateway);
            }
        }
        return alerts.integrations();
    }

    /**
     * Hands alerts to {@code gateway}, the launcher service connection, from now on.
     * Called once when the host registers with the launcher; works before or after
     * {@link #startAlerts()}.
     */
    public synchronized void bindAlertsToLauncher(AlertGateway gateway) {
        alertGateway = gateway;
        if (alerts != null) {
            alerts.bindLauncher(gateway);
        }
    }

    /** The alert integrations, once {@link #startAlerts()} has run. */
    public synchronized Optional<Integrations> getIntegrations() {
        return Optional.ofNullable(alerts).map(Alerts::integrations);
    }

    /**
     * Stops voice recognition, releases the speech engine, and saves any microphone decision
     * that could not be written yet. Called from the two shutdown
     * paths, beside {@link #closeGamevals()}.
     */
    public void closeVoice() {
        voice.close();
        voiceConsent.flush();
    }

    /**
     * Which scripts may use the microphone; the GUI attaches its prompt and lists decisions here.
     *
     * <p>"exports": core exports {@code core.voice} to this module alone, because the voice
     * service and the consent store are host plumbing. javac warns that a client of this
     * package might not see the type, but no module requires {@code com.botwithus.bot.cli}:
     * it is the application. Do not widen the export to quiet the lint.</p>
     */
    @SuppressWarnings("exports")
    public VoiceConsent getVoiceConsent() {
        return voiceConsent;
    }

    /** Stops the alerts. Called from the two shutdown paths, beside {@link #closeGamevals()}. */
    public synchronized void stopAlerts() {
        if (alerts != null) {
            alerts.close();
            alerts = null;
        }
    }

    public void setStreamManager(StreamManager sm) { this.streamManager = sm; }
    public StreamManager getStreamManager() { return streamManager; }

    public void setProfileStore(ScriptProfileStore store) { this.profileStore = store; }
    public ScriptProfileStore getProfileStore() { return profileStore; }

    public void setAutoStartManager(AutoStartManager manager) { this.autoStartManager = manager; }
    public AutoStartManager getAutoStartManager() { return autoStartManager; }

    /**
     * Gives script runs on connections made from now on a log file each. Called
     * once by the entry point, before any connection is made.
     */
    public void setRunLogs(RunLogs runLogs) {
        this.runLogs = runLogs;
    }

    /** The process's script run logs: each script's current or last log and last crash. */
    public RunLogs getRunLogs() {
        return runLogs;
    }

    /**
     * The process's one {@link HostSettings}, set by the composition root before
     * any command or panel runs. {@code null} only in tests that never set it.
     */
    public void setSettings(HostSettings settings) {
        this.settings = settings;
        if (settings != null) {
            watchControl.bind(settings);
            settings.onChange(SettingKeys.RPC_TIMEOUT_MS, this::applyRpcTimeout);
        }
    }

    /** Gives every open connection's RPC client the new per-call timeout; calls already waiting keep theirs. */
    private void applyRpcTimeout(long timeoutMs) {
        for (Connection conn : connections.values()) {
            RpcClient rpc = conn.getRpc();
            if (rpc != null) {
                rpc.setTimeout(timeoutMs);
            }
        }
    }

    /** {@code defaultTimeout} now, or the RPC client's own default when no settings are set. */
    private OptionalLong rpcTimeoutMs() {
        HostSettings current = settings;
        return current != null ? OptionalLong.of(current.get(SettingKeys.RPC_TIMEOUT_MS)) : OptionalLong.empty();
    }

    /** {@code scripts.stallAfterMs} now, read on every watchdog sweep so a change applies at once. */
    private long stallAfterMs() {
        HostSettings current = settings;
        return current != null ? current.get(SettingKeys.STALL_AFTER_MS) : ScriptRuntime.DEFAULT_STALL_AFTER_MS;
    }
    public HostSettings getSettings() { return settings; }

    public ClientManager getClientManager() { return clientManager; }

    /** The host-wide event bus: client lifecycle, script lifecycle, load failures. */
    public HostEventBus getHostEvents() { return hostEvents; }

    /** Recent host events per client and host-wide, fed by {@link #getHostEvents()}. */
    public ConnectionHistory getConnectionHistory() { return connectionHistory; }

    /** Keeps every connection's account, game state and world current. */
    public ConnectionStatusTracker getStatusTracker() { return statusTracker; }

    /** Every client the host knows, live or remembered, one per account. */
    public ClientRegistry getClientRegistry() { return clientRegistry; }

    /** The name the client on account {@code accountUuid} last showed, if the host knows the account. */
    public Optional<String> accountNameOf(String accountUuid) {
        return AccountReply.identified(accountUuid)
                .flatMap(account -> clientRegistry.get(ClientKey.account(account)))
                .flatMap(ClientRecord::name);
    }

    /** The key the client on {@code pipe} is known by now; the pipe's own key until it is identified. */
    public ClientKey clientKeyOf(String pipe) {
        return clientKeys.refFor(pipe).key();
    }

    /** Adds the clients remembered by an earlier run. Call once, at startup. */
    public void loadClients() {
        clientRegistry.load();
    }

    /**
     * Saves the remembered clients as they are now, after every host event
     * already published has been applied. Call at shutdown, off the render thread.
     */
    public void saveClients() {
        if (!hostEvents.flush(HOST_EVENT_FLUSH)) {
            log.warn("Host events were not all applied before saving the remembered clients");
        }
        clientRegistry.saveNow();
    }

    private boolean isPipeLive(String pipe) {
        Connection conn = connections.get(pipe);
        return conn != null && conn.isAlive();
    }

    private Optional<LiveClient> liveClient(String pipe) {
        return Optional.ofNullable(connections.get(pipe)).map(ConnectionClient::new);
    }

    /**
     * Settles the key of a connection whose account was just read, then treats a
     * client on a remembered account as back; see {@link #clientBack}. A
     * connection no longer in the table is past identifying.
     */
    private void onStatusRefreshed(Connection conn) {
        String pipe = conn.getName();
        if (connections.get(pipe) != conn) {
            return;
        }
        clientKeys.identify(pipe, conn.getAccountUuid(), conn.getDisplayName(), clock.instant());
        rememberedAccountOn(pipe).ifPresent(uuid -> clientBack(pipe, uuid));
    }

    /**
     * The client on {@code pipe} was read and is on account {@code uuid}: an
     * unresolved group member on that pipe becomes the account, and what is
     * queued to start on it starts. Both are checked in memory first, so a
     * routine re-read does no work.
     */
    private void clientBack(String pipe, String uuid) {
        if (groupStore.isUnresolved(pipe)) {
            background.execute(() -> groupStore.resolve(pipe, uuid));
        }
        startWhenBackDrain.clientBack(pipe, uuid);
    }

    /**
     * The account of the client on {@code pipe}, if it has been identified and
     * can be remembered: a group member or a queued start can only name such an
     * account. Empty for a pipe key and for a second client open on an account.
     */
    private Optional<String> rememberedAccountOn(String pipe) {
        ClientKey key = clientKeyOf(pipe);
        return key.isRemembered() ? key.accountUuid() : Optional.empty();
    }

    private Optional<ScriptRuntime> liveRuntime(String pipe) {
        Connection conn = connections.get(pipe);
        return conn != null && conn.isAlive() ? Optional.ofNullable(conn.getRuntime()) : Optional.empty();
    }

    /** Every connection's {@code GameAPIImpl}, for the management plugin-UI fan-out. */
    private List<GameAPIImpl> liveGameApis() {
        return connections.values().stream().map(Connection::getGameAPI).filter(Objects::nonNull).toList();
    }

    public ManagementScriptRuntime getManagementRuntime() {
        return managementRuntime;
    }

    /**
     * Initialises the management script runtime. Call after the ClientManager
     * is ready (i.e. after construction). Uses a global MessageBus and
     * SharedState shared across all management scripts.
     */
    public void initManagementRuntime() {
        if (managementRuntime != null) {
            return;
        }
        var messageBus = new MessageBusImpl();
        var sharedState = new SharedStateImpl();
        var mgmtContext = new ManagementContextImpl(
                clientManager, clientProvider, messageBus, sharedState);
        managementRuntime = new ManagementScriptRuntime(mgmtContext, runnerEvents, managementSettingsStore);
        managementRuntime.setStallThreshold(this::stallAfterMs);
        managementRuntime.setContextFactory(script -> scopedManagementContext(script, messageBus, sharedState));
        managementRuntime.setCallerTag(managementCallerTag);
        // A management script can draw on any connection, so its plugin UI is opened
        // and released on all of them.
        managementRuntime.setGameUiLifecycle(new ManagementGameUiFanOut(this::liveGameApis).lifecycle());
    }

    /**
     * The context a management script runs with: an orchestrator and a client
     * provider limited to its targets, recording what it does, and its
     * settings as they apply to each client.
     */
    private ManagementContext scopedManagementContext(String script, MessageBus messageBus,
                                                      SharedState sharedState) {
        Supplier<Scope> scope = () -> managementTargets.scopeOf(script);
        return new ManagementContextImpl(
                new ScopedClientOrchestrator(script, clientManager, scope, this::accountOfClient, orchestratorAudit),
                new ScopedClientProvider(clientProvider, scope, this::accountOfClient),
                messageBus, sharedState, () -> managementTargets.apiTargetsOf(script),
                managementConfigs(script),
                new ScopedClientLauncher(script, this::getClientLauncher, scope, orchestratorAudit));
    }

    /**
     * Gives management scripts the launcher service's client launcher. The
     * composition root calls this once it has registered with the service;
     * until then, and in a host that never does, every launcher call fails with
     * {@code service_unavailable}.
     */
    public void setClientLauncher(HostClientLauncher launcher) {
        this.clientLauncher = Objects.requireNonNull(launcher, "launcher");
    }

    /** Which games crashed, for the script rows of a client that is gone. Fed by the launcher's registration. */
    public GameExits getGameExits() {
        return gameExits;
    }

    /** @return the host's client launcher; never {@code null} */
    public HostClientLauncher getClientLauncher() {
        return clientLauncher;
    }

    /** Answers a management script's {@code configFor} from its settings and declared fields. */
    private ManagementContextImpl.ConfigLookup managementConfigs(String script) {
        return new ManagementContextImpl.ConfigLookup() {
            @Override
            public ScriptConfig forAccount(String accountUuid) {
                return managementSettings.configFor(script, managementFieldsOf(script), accountUuid);
            }

            @Override
            public ScriptConfig forClientScript(String accountUuid, String scriptName) {
                return managementSettings.configFor(script, managementFieldsOf(script), accountUuid, scriptName);
            }
        };
    }

    /**
     * The fields the management script registered as {@code script} declares;
     * none when it is not registered or its {@code getConfigFields} throws.
     */
    private List<ConfigField> managementFieldsOf(String script) {
        ManagementScriptRuntime runtime = managementRuntime;
        ManagementScriptRunner runner = runtime != null ? runtime.findRunner(script) : null;
        if (runner == null) {
            return List.of();
        }
        try {
            return Objects.requireNonNullElse(runner.getConfigFields(), List.of());
        } catch (RuntimeException e) {
            log.warn("{}'s getConfigFields threw; its settings fall back to the saved ones: {}", script,
                    e.toString());
            return List.of();
        }
    }

    /**
     * The account of the client an orchestrator call names: a connection's
     * pipe, or the account UUID of a client that is not connected. Empty for a
     * client with no account.
     */
    private Optional<String> accountOfClient(String name) {
        if (connections.get(name) != null) {
            return clientKeyOf(name).accountUuid();
        }
        return AccountReply.identified(name);
    }

    private ManagementScriptRuntime managementRuntimeOrInit() {
        if (managementRuntime == null) {
            initManagementRuntime();
        }
        return managementRuntime;
    }

    /** What each management script manages, and whether it should run. */
    public ManagementTargets getManagementTargets() { return managementTargets; }

    /** The recent orchestrator calls of each management script. */
    public OrchestratorAuditLog getOrchestratorAudit() { return orchestratorAudit; }

    /** Start, stop and restart management scripts, and stop a group without its manager restarting it. */
    public ManagementControl getManagementControl() { return managementControl; }

    /** Each management script's defaults and per-target settings, and the order they are inherited in. */
    public ManagementSettings getManagementSettings() { return managementSettings; }

    /**
     * Loads management scripts from {@code scripts/management/} and registers
     * them in the management runtime.
     */
    public List<ManagementScript> loadManagementScripts() {
        if (managementRuntime == null) {
            initManagementRuntime();
        }
        ManagementLoadReport report = ManagementScriptLoader.loadReport();
        loadIssues.record(ScriptFolder.MANAGEMENT, report.results());
        managementTargets.recordLoaded(report.results().stream().flatMap(r -> r.scriptName().stream()).toList());
        return report.scripts();
    }

    /**
     * Connects to the named agent pipe. There is no "any pipe" form: the host
     * never picks a client on its own here, because the first pipe found can be
     * someone's own game. Scanning and choosing belong to the caller.
     *
     * @param pipeName the agent pipe's name, never {@code null}
     * @return the connection this call opened; empty when it opened none, also because the
     *         client was connected already
     */
    public Optional<Connection> connect(String pipeName) {
        String resolvedName = Objects.requireNonNull(pipeName, "pipeName: name the pipe to connect to");
        if (connections.containsKey(resolvedName)) {
            out().println("Already connected to '" + resolvedName + "'. Use 'use " + resolvedName + "' to switch.");
            return Optional.empty();
        }
        long pid = SharedRegion.parsePid(resolvedName).orElseThrow(() ->
                new IllegalStateException("Pipe '" + resolvedName + "' has no embedded pid"));
        if (!pidClaims.tryClaim(pid)) {
            out().println("Already connecting to '" + resolvedName + "'.");
            return Optional.empty();
        }
        try {
            OpenedConnection opened = openConnection(resolvedName, pid);
            return publishConnection(opened.conn(), opened.client())
                    ? Optional.of(opened.conn()) : Optional.empty();
        } catch (Exception e) {
            out().println("Connection failed: " + e.getMessage());
            return Optional.empty();
        } finally {
            pidClaims.release(pid);
        }
    }

    /**
     * Lists the scripts folder on {@code opened}, a client someone just connected by hand,
     * without starting anything. The scanner lists it in its own way, and so does a reload.
     *
     * <p>Only the host's first listing runs a load pass. A later one makes new instances of
     * what the last pass loaded, because another pass would delete files that scripts on
     * other clients may still need ({@link ScriptCopies}). So a JAR added or rebuilt since
     * then needs a reload, as it does on the clients already connected.</p>
     *
     * <p>Waits for a reload under way, whose scripts it then lists. A listing that fails is
     * reported here and leaves the client connected. Blocks while scripts load; call it off
     * the render thread.</p>
     */
    public void listScriptsOn(Connection opened) {
        try {
            synchronized (reloadLock) {
                if (connections.get(opened.getName()) != opened) {
                    return;
                }
                copiesOfLastPass().orElseGet(this::loadScripts).forEach(opened.getRuntime()::registerScript);
            }
        } catch (RuntimeException | LinkageError | ServiceConfigurationError e) {
            log.warn("Could not list the scripts folder on {}", opened.getName(), e);
            out().println("'" + opened.getName() + "' is connected, but its scripts could not be listed: "
                    + e.getMessage() + ". Use 'reload' to try again.");
        }
    }

    /** New instances of what the last load pass loaded, once it is done; empty before the first pass. */
    private Optional<List<BotScript>> copiesOfLastPass() {
        synchronized (loadPassLock) {
            return hasLoadedScripts ? Optional.of(ScriptCopies.of(lastLoadReport)) : Optional.empty();
        }
    }

    /**
     * Whether a connect to {@code pid} is under way on some thread. The pipe
     * scanner skips such a pid rather than racing it for one of the agent's
     * four pipe slots.
     */
    public boolean isConnecting(long pid) {
        return pidClaims.isClaimed(pid);
    }

    /** The claims every connect path takes. Package-private for CliContextAttachTest, which holds one. */
    PidClaims pidClaims() {
        return pidClaims;
    }

    /**
     * Attaches the host to a client the launcher service just reported
     * injected: the {@code ClientLauncher}'s attach callback. Unlike
     * {@link #connect(String)}, it reports what happened instead of printing it.
     *
     * <p>It claims the pid first, waiting for a connect already under way (the
     * pipe scanner's, say) to finish; if that connect succeeded, the client is
     * attached and no second pipe is opened. Otherwise it opens the pipe and
     * the shared memory, retrying until {@code timeout}: the agent creates its
     * mapping before its pipe, but a failed mapping is only logged on the agent
     * side, and an attach must report that rather than hang. The agent pipe can
     * also be briefly absent right after injection, which the retry covers.</p>
     *
     * <p>A failed attempt on a process that is no longer running ends the attach
     * at once rather than retrying until {@code timeout}.</p>
     *
     * @param pid     the game process id
     * @param timeout how long to keep trying
     * @return attached under the connection's name, or failed with the last error
     */
    public AttachResult attachLaunchedClient(long pid, Duration timeout) {
        String name = PipeClient.NAME_PREFIX + pid;
        long deadline = System.nanoTime() + timeout.toNanos();
        if (!pidClaims.claimWithinUninterruptibly(pid, timeout)) {
            return new AttachResult.Failed("another connect to pid " + pid + " did not finish within "
                    + timeout.toSeconds() + " s");
        }
        try {
            if (connections.containsKey(name)) {
                return new AttachResult.Attached(name);
            }
            return openUntil(name, pid, deadline);
        } finally {
            pidClaims.release(pid);
        }
    }

    /**
     * Opens {@code name} until it works, {@code deadline} passes, or the process
     * is found not running after a failed attempt. Caller holds the pid's claim.
     */
    private AttachResult openUntil(String name, long pid, long deadline) {
        RuntimeException last;
        do {
            try {
                OpenedConnection opened = openConnection(name, pid);
                publishConnection(opened.conn(), opened.client());
                return new AttachResult.Attached(name);
            } catch (RuntimeException e) {
                last = e;
                log.debug("Attach to {} not ready yet: {}", name, e.getMessage());
            }
            if (!isProcessAlive(pid)) {
                return new AttachResult.Failed("could not attach to pid " + pid
                        + ": the process is not running (" + last.getMessage() + ")");
            }
            if (!sleepQuietly(ATTACH_RETRY_INTERVAL)) {
                break;
            }
        } while (System.nanoTime() < deadline);
        return new AttachResult.Failed("could not attach to pid " + pid + ": " + last.getMessage());
    }

    private static boolean isProcessAlive(long pid) {
        return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    }

    private static boolean sleepQuietly(Duration duration) {
        try {
            Thread.sleep(duration);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** A connection built over a live pipe, with the client view scripts see of it. */
    private record OpenedConnection(Connection conn, ClientImpl client) {}

    /**
     * Opens the agent's pipe and builds a connection over it. If anything after
     * the pipe fails (most often the shared memory, which an attach can reach
     * before the agent has mapped it), the pipe is closed before the failure is
     * thrown, so a failed connect never keeps one of the agent's pipe slots.
     */
    private OpenedConnection openConnection(String name, long pid) {
        Instant connectedAt = Instant.now();
        gameExits.forget(pid);
        PipeClient pipe = new PipeClient(name);
        RpcClient rpc = new RpcClient(pipe);
        try {
            return buildConnection(name, pid, pipe, rpc, connectedAt);
        } catch (RuntimeException e) {
            rpc.close();
            throw e;
        }
    }

    private OpenedConnection buildConnection(String name, long pid, PipeClient pipe, RpcClient rpc,
                                             Instant connectedAt) {
        rpc.setConnectionName(name);
        EventBusImpl eventBus = new EventBusImpl();

        // Pump owns the SHM mapping; we open it before constructing
        // GameAPIImpl so the entity facades (snapshot reads) can read from
        // the same region. ClientImpl borrows the same region.
        SharedRegionEventPump pump = new SharedRegionEventPump(pid, eventBus::publish);
        try {
            return buildOverRegion(new Opening(name, pid, pipe, rpc, connectedAt, eventBus, pump));
        } catch (RuntimeException e) {
            pump.close();
            throw e;
        }
    }

    /** What {@link #buildOverRegion} builds on: the pipe, its RPC client and the mapped region. */
    private record Opening(String name, long pid, PipeClient pipe, RpcClient rpc, Instant connectedAt,
                           EventBusImpl eventBus, SharedRegionEventPump pump) {}

    private OpenedConnection buildOverRegion(Opening o) {
        String name = o.name();
        long pid = o.pid();
        PipeClient pipe = o.pipe();
        RpcClient rpc = o.rpc();
        Instant connectedAt = o.connectedAt();
        EventBusImpl eventBus = o.eventBus();
        SharedRegionEventPump pump = o.pump();
        GameAPIImpl gameAPI = new GameAPIImpl(rpc, nxtCacheFor(pid),
                () -> new GameSnapshotImpl(pump.region().snapshot()),
                new StubGuard(),
                eventBus::publish,
                gamevals.forClient(pid),
                pump.refusals());
        CharacterNameSource characterName =
                new CharacterNameSource(statusTracker::requestRefresh, clock::instant);
        ScriptContextImpl context = new ScriptContextImpl(gameAPI, eventBus, new MessageBusImpl())
                .withDisplayName(characterName)
                .withVoiceInput(voice);

        rpc.start();

        ScriptContextChannel scriptCtxChannel = new ScriptContextChannel(rpc, name);
        ClientImpl client = new ClientImpl(name, gameAPI, eventBus, pipe::isOpen, pump.region(),
                characterName);
        ScriptRuntime runtime = newRuntime(context, name, scriptCtxChannel, eventBus);
        runtime.setVoiceGate(voiceConsent);
        wireScriptGate(runtime, rpc, gameAPI);
        gameAPI.setManagementCallerTag(managementCallerTag);

        Connection conn = new Connection(name, pipe, rpc, runtime, new ScriptManagerImpl(runtime), connectedAt);
        conn.setGameCrashes(gameExits::hasCrashed);
        wireRunLogs(runtime, rpc, conn);
        conn.setEventBus(eventBus);
        conn.setEventPump(pump);
        conn.setGameAPI(gameAPI);
        conn.setScriptContextChannel(scriptCtxChannel);
        characterName.bind(conn);
        armReconnect(conn);
        return new OpenedConnection(conn, client);
    }

    private static ScriptRuntime newRuntime(ScriptContextImpl context, String name,
                                            ScriptContextChannel channel, EventBusImpl eventBus) {
        ScriptRuntime runtime = new ScriptRuntime(context,
                ConnectionContext::set, ConnectionContext::clear, eventBus::publish);
        runtime.setConnectionName(name);
        runtime.setPublisherFactory(channel::publisherFor);
        return runtime;
    }

    /**
     * One gate per connection, shared by the runtime (which tags script threads
     * and revokes) and the RPC client (which enforces). Both sides must see the
     * same instance or revocation is a no-op.
     */
    private static void wireScriptGate(ScriptRuntime runtime, RpcClient rpc, GameAPIImpl gameAPI) {
        ScriptGate scriptGate = new ScriptGate();
        runtime.setScriptGate(scriptGate);
        rpc.setScriptGate(scriptGate);
        gameAPI.setScriptGate(scriptGate);
        runtime.setGameUiLifecycle(gameAPI.gameUiLifecycle());
    }

    /**
     * Gives this connection's script runs their log: the slot their header names
     * in place of the connection, the names to redact, the RPC breadcrumbs, and
     * the agent's own identity, asked for once here. A run that opens while the
     * answer is on its way waits up to {@link AgentInfoProbe#HEADER_WAIT} for it,
     * on the script's thread; an agent that predates the method answers
     * {@code unknown} quickly.
     */
    private void wireRunLogs(ScriptRuntime runtime, RpcClient rpc, Connection conn) {
        RunLogs logs = this.runLogs;
        runtime.setRunLogs(logs);
        runtime.setSlot(nextSlot.incrementAndGet());
        runtime.setRunNames(conn::knownNames);
        rpc.setCallObserver(logs::recordRpc);
        runtime.setAgentIdentity(AgentInfoProbe.start(
                () -> rpc.callSync(AgentInfoProbe.METHOD, Map.of()), AgentInfoProbe.DEFAULT_DEADLINE)
                .waitingAtMost(AgentInfoProbe.HEADER_WAIT));
    }

    /**
     * Recovers transient pipe drops, recording each recovery on the connection.
     * The policy is read from the settings at the start of every recovery, so a
     * change applies to the next one.
     */
    private void armReconnect(Connection conn) {
        ReconnectController reconnect = new ReconnectController(conn.getRpc(), conn.getPipe(),
                conn.getName(), conn.getName(), this::reconnectPolicy,
                conn::onReconnectState,
                conn.getEventBus()::publish);
        conn.setReconnectController(reconnect);
        reconnect.arm();
    }

    /** The reconnect policy the settings describe now; the default when none are set. */
    private ReconnectPolicy reconnectPolicy() {
        HostSettings current = settings;
        return current != null ? ReconnectPolicySettings.read(current) : ReconnectPolicy.DEFAULT;
    }

    /**
     * Makes a built connection visible to the rest of the host. Two threads (the
     * pipe scanner and a command) can race to connect the same pipe; the loser
     * closes what it built rather than replacing the winner's connection.
     *
     * @return whether {@code conn} is now the host's connection to that pipe
     */
    private boolean publishConnection(Connection conn, ClientImpl client) {
        String name = conn.getName();
        if (!registerConnection(conn)) {
            conn.close();
            out().println("Already connected to '" + name + "'. Use 'use " + name + "' to switch.");
            return false;
        }
        clientProvider.putClient(name, client);
        // Reads the account right away, whatever connected the pipe, so the
        // runtime is bound to the account UUID for a manual connect too.
        statusTracker.attach(conn);
        statusTracker.startPolling(this::getConnections);
        out().println("Connected to pipe: " + conn.getPipe().getPipePath());
        if (connections.values().size() > 1) {
            out().println("Active connection set to '" + name + "'.");
        }
        return true;
    }

    /**
     * Adds a fully built connection to the table and makes it the active one.
     * Reports it opened on the host event bus, and from then on its script
     * lifecycle and its connection-level game events too.
     * Package-private: {@link #connect} can only build a connection over a live
     * pipe, so this is the seam the connection-table tests drive.
     *
     * @return {@code false} if a connection with the same name is already registered
     */
    boolean registerConnection(Connection conn) {
        synchronized (connectionLock) {
            if (!connections.putIfAbsent(conn.getName(), conn)) {
                return false;
            }
            activeConnectionName = conn.getName();
            // Published under the lock, so a close of this connection can only queue after it.
            clientKeys.opened(conn.getName(), clock.instant());
        }
        applySettings(conn);
        reportToHostEvents(conn);
        giveStoreScripts(conn);
        return true;
    }

    /**
     * Registers this host's Store scripts on a client that has just joined the table,
     * each as a new instance, and nudges the restorer: after a failure a missing game
     * client explains, a client connecting starts a retry before the wait is over
     * (see {@link StoreRestorer#nudge}). Done after the client is in the table, so a
     * restore that settles meanwhile registers on it instead: either way it gets them.
     */
    private void giveStoreScripts(Connection conn) {
        ScriptRuntime runtime = conn.getRuntime();
        if (runtime != null) {
            storeShelf.freshCopies().forEach(runtime::registerScript);
        }
        StoreRestorer restorer = storeRestorer;
        if (restorer != null) {
            restorer.nudge();
        }
    }

    /** The host settings that shape a connection: its RPC timeout and its runtime's stall threshold. */
    private void applySettings(Connection conn) {
        RpcClient rpc = conn.getRpc();
        OptionalLong timeout = rpcTimeoutMs();
        if (rpc != null && timeout.isPresent()) {
            rpc.setTimeout(timeout.getAsLong());
        }
        ScriptRuntime runtime = conn.getRuntime();
        if (runtime != null) {
            runtime.setStallThreshold(this::stallAfterMs);
        }
    }

    /** Feeds the connection's script lifecycle and game-side signals into the host bus. */
    private void reportToHostEvents(Connection conn) {
        ScriptRuntime runtime = conn.getRuntime();
        if (runtime != null) {
            runtime.setRunnerListener(runnerEvents);
        }
        EventBusImpl bus = conn.getEventBus();
        if (bus != null) {
            gameEvents.attach(bus, conn.getName());
        }
    }

    /**
     * Removes {@code name} while it still maps to {@code conn}, so a stale caller
     * cannot drop a newer connection registered under the same pipe name. Moves the
     * active connection to the oldest remaining one if it was the one removed.
     */
    private boolean unregisterConnection(String name, Connection conn, CloseCause cause) {
        boolean removed;
        synchronized (connectionLock) {
            removed = connections.remove(name, conn);
            reassignActiveIfGone();
            if (removed) {
                publishClosed(name, cause);
            }
        }
        if (removed) {
            endAutoStart(conn);
        }
        return removed;
    }

    /**
     * As {@link #unregisterConnection(String, Connection, CloseCause)}, whatever
     * {@code name} maps to.
     */
    private Connection unregisterConnection(String name, CloseCause cause) {
        Connection removed;
        synchronized (connectionLock) {
            removed = connections.remove(name);
            reassignActiveIfGone();
            if (removed != null) {
                publishClosed(name, cause);
            }
        }
        if (removed != null) {
            endAutoStart(removed);
        }
        return removed;
    }

    /**
     * Ends what auto-start still waits to do on {@code removed}. Called after it left
     * the table and with {@link #connectionLock} released: auto-start checks the table
     * once its wait is in place, so one of the two always sees the other.
     */
    private void endAutoStart(Connection removed) {
        if (autoStartManager != null) {
            autoStartManager.onConnectionClosed(removed);
        }
    }

    /** Saves what auto-start should start next time, before {@code conn} is closed on purpose. */
    private void saveAutoStart(Connection conn) {
        if (autoStartManager != null) {
            autoStartManager.saveBeforeClosing(conn);
        }
    }

    private void publishClosed(String name, CloseCause cause) {
        Instant at = clock.instant();
        clientKeys.publish(name, client -> new ClientClosed(client, cause, at));
    }

    private void reassignActiveIfGone() {
        synchronized (connectionLock) {
            String active = activeConnectionName;
            if (active != null && !connections.containsKey(active)) {
                activeConnectionName = connections.firstKey().orElse(null);
            }
        }
    }

    public void disconnect(String name, boolean force) {
        String target = name != null ? name : activeConnectionName;
        Connection conn = target != null ? connections.get(target) : null;
        if (conn == null) {
            out().println(target == null ? "No active connection." : "Connection not found: " + target);
            return;
        }
        if (conn.hasRunningScripts() && !force) {
            out().println("Connection '" + target + "' has running scripts. Use 'disconnect --force' to stop them and disconnect.");
            return;
        }
        saveAutoStart(conn);
        if (target.equals(mountedConnectionName)) {
            unmount();
            out().println("Auto-unmounted — mounted connection was disconnected.");
        }
        boolean wasActive = target.equals(activeConnectionName);
        if (!unregisterConnection(target, conn, CloseCause.DISCONNECTED)) {
            out().println("Connection not found: " + target);
            return;
        }
        clientProvider.removeClient(target);
        conn.close();
        out().println("Disconnected from '" + target + "'.");
        String active = activeConnectionName;
        if (wasActive && active != null) {
            out().println("Active connection switched to '" + active + "'.");
        }
    }

    public void disconnect(String name) {
        disconnect(name, false);
    }

    public void disconnectAll(boolean force) {
        if (streamManager != null) {
            streamManager.stopAll(connections::get);
        }
        for (Connection conn : connections.values()) {
            // Also when it is skipped below: the host may be about to exit.
            saveAutoStart(conn);
            if (conn.hasRunningScripts() && !force) {
                out().println("Skipping '" + conn.getName() + "' — has running scripts. Use --force to override.");
                continue;
            }
            if (!unregisterConnection(conn.getName(), conn, CloseCause.DISCONNECTED)) {
                continue;
            }
            conn.close();
            clientProvider.removeClient(conn.getName());
            out().println("Disconnected from '" + conn.getName() + "'.");
        }
    }

    public void disconnectAll() {
        disconnectAll(false);
    }

    public boolean setActive(String name) {
        synchronized (connectionLock) {
            if (!connections.containsKey(name)) {
                return false;
            }
            activeConnectionName = name;
            return true;
        }
    }

    public List<BotScript> loadScripts() {
        return loadScriptReport().scripts();
    }

    /**
     * Everything a client should have registered: one load pass over
     * {@code scripts/}, then a new instance of each Store script this host holds.
     * Call it once per client, as with {@link #loadScripts}, so no two clients share
     * an instance.
     */
    public List<BotScript> clientScripts() {
        List<BotScript> scripts = new ArrayList<>(loadScripts());
        scripts.addAll(storeShelf.freshCopies());
        return scripts;
    }

    /** The host's Store shelf; the installer stocks it and every client is given its scripts. */
    public StoreShelf storeShelf() {
        return storeShelf;
    }

    /** The host's Store restorer, when this entry point has a Store. */
    public Optional<StoreRestorer> storeRestorer() {
        return Optional.ofNullable(storeRestorer);
    }

    /** Sets the restorer the host nudges whenever a client connects. */
    public void setStoreRestorer(StoreRestorer restorer) {
        this.storeRestorer = restorer;
    }

    /** Registers a new instance of each of {@code delivered} on every live client. */
    public void registerStoreScriptsOnLiveClients(List<BotScript> delivered) {
        StoreRegistrar registrar = new StoreRegistrar(storeShelf);
        for (Connection conn : getConnections()) {
            if (conn.isAlive() && conn.getRuntime() != null) {
                registrar.registerOn(conn.getRuntime(), delivered);
            }
        }
    }

    /**
     * Loads scripts and returns the full {@link LoadReport} including per-JAR
     * failures. As a side effect, publishes a {@link ScriptLoadFailedEvent}
     * onto every active connection's event bus for each failure so the
     * notification overlay and Scripts panel can surface it, and a
     * {@link ScriptLoadFailed} onto the host event bus, which records it even
     * with no client connected.
     */
    public LoadReport loadScriptReport() {
        LoadReport report;
        synchronized (loadPassLock) {
            report = SDNScriptLoader.loadLocalReport();
            keepLoadReport(report);
        }
        return publishFailures(report);
    }

    /**
     * Keeps {@code report} as the latest and publishes its failures. Package-private
     * so tests can report a failure without loading JARs from disk.
     */
    LoadReport recordLoadReport(LoadReport report) {
        keepLoadReport(report);
        return publishFailures(report);
    }

    private void keepLoadReport(LoadReport report) {
        synchronized (loadPassLock) {
            lastLoadReport = report;
            hasLoadedScripts = true;
        }
    }

    /** With no lock held: this runs the scripts' own event handlers. */
    private LoadReport publishFailures(LoadReport report) {
        loadIssues.record(ScriptFolder.SCRIPTS, report.results());
        for (ScriptLoadResult failure : report.failures()) {
            Throwable cause = failure.error().orElse(new IllegalStateException("unknown"));
            broadcastEvent(new ScriptLoadFailedEvent(failure.jar(), cause));
            // The broadcast reaches connected clients only; the host bus keeps it
            // when none is connected.
            hostEvents.publish(new ScriptLoadFailed(failure.jar(), cause, clock.instant()));
        }
        return report;
    }

    /** Snapshot of the most recent {@link #loadScriptReport()} call. Never null. */
    public LoadReport getLastLoadReport() {
        return lastLoadReport;
    }

    /**
     * The failed-load list: every JAR in either script folder whose last load
     * failed, until it loads cleanly or is deleted, plus duplicate-name
     * warnings from the latest pass. Fed by every load pass.
     */
    public LoadIssues getLoadIssues() {
        return loadIssues;
    }

    private void broadcastEvent(GameEvent event) {
        for (Connection conn : connections.values()) {
            EventBusImpl bus = conn.getEventBus();
            if (bus != null) {
                bus.publish(event);
            }
        }
    }

    /**
     * Stub: blueprint loading was removed in slice 3 (the blueprint
     * subsystem depended on the legacy RPC-shaped read surface). Returns
     * an empty list so callers don't need a guard.
     */
    public List<BotScript> loadBlueprints() {
        return List.of();
    }

    /**
     * Called when a connection error is detected (pipe closed, RPC failure, etc.).
     * Removes the dead connection, stops its scripts, and switches to the next
     * available connection (or clears the active view).
     */
    public void handleConnectionError(String connName) {
        removeConnection(connName, CloseCause.CONNECTION_LOST);
    }

    /**
     * Takes {@code connName} out of the host: stops its stream, unmounts it,
     * unregisters and closes its connection, publishing a close for {@code cause}.
     */
    private void removeConnection(String connName, CloseCause cause) {
        if (streamManager != null) {
            streamManager.handleConnectionLost(connName);
        }
        if (connName.equals(mountedConnectionName)) {
            unmount();
            out().println("Auto-unmounted — mounted connection was lost.");
        }
        boolean wasActive = connName.equals(activeConnectionName);
        Connection conn = unregisterConnection(connName, cause);
        clientProvider.removeClient(connName);
        if (conn != null) {
            conn.close();
            out().println("Connection '" + connName + "' lost — removed.");
        }
        String active = activeConnectionName;
        if (wasActive && active != null) {
            out().println("Active connection switched to '" + active + "'.");
        }
    }

    /**
     * Forgets a client that has gone: removes its connection if one is still
     * registered, drops it from the client registry (and from the remembered
     * clients, if it was one) and its history, and publishes {@link ClientForgotten}.
     * Refuses a client whose pipe is still open. Blocks while a registered
     * connection stops its scripts, so call it off the render thread.
     *
     * @param key the client's key; see {@link #clientKeyOf}
     */
    public ForgetResult forget(ClientKey key) {
        // Applies what is already published first, so a client that closed a
        // moment ago is found as closed.
        if (!hostEvents.flush(HOST_EVENT_FLUSH)) {
            log.warn("Host events were not all applied before forgetting {}", key);
        }
        List<Connection> registered = clientKeys.pipesOf(key).stream()
                .map(connections::get)
                .filter(Objects::nonNull)
                .toList();
        if (registered.stream().anyMatch(Connection::isAlive)) {
            return ForgetResult.STILL_CONNECTED;
        }
        if (registered.isEmpty() && !clientRegistry.contains(key)
                && !connectionHistory.clients().contains(key)) {
            return ForgetResult.NOT_FOUND;
        }
        // Closed as disconnected, not lost: forgetting is the user's own doing, so
        // nothing downstream reports the client closing.
        registered.forEach(conn -> removeConnection(conn.getName(), CloseCause.DISCONNECTED));
        // Published after the close, so every subscriber drops the client after it.
        clientKeys.forget(key, clock.instant());
        return ForgetResult.FORGOTTEN;
    }

    /** As {@link #forget(ClientKey)}, for the client the host last knew on {@code pipe}. */
    public ForgetResult forget(String pipe) {
        return forget(clientKeyOf(pipe));
    }

    public boolean hasConnections() { return !connections.isEmpty(); }
    public boolean hasActiveConnection() { return activeConnectionName != null; }
    public String getActiveConnectionName() { return activeConnectionName; }

    public Connection getActiveConnection() {
        String active = activeConnectionName;
        return active != null ? connections.get(active) : null;
    }

    /**
     * The connected clients in the order they connected. An immutable snapshot:
     * safe to iterate from any thread, including the render thread, while other
     * threads connect and disconnect. Call again to see later changes.
     */
    public List<Connection> getConnections() { return connections.values(); }

    public ScriptRuntime getRuntime() {
        Connection conn = getActiveConnection();
        return conn != null ? conn.getRuntime() : null;
    }

    public LogBuffer getLogBuffer() { return logBuffer; }
    public PrintStream out() { return logCapture.getOriginalOut(); }
    public PrintStream err() { return logCapture.getOriginalErr(); }

    public void setImageDisplay(ImageDisplay d) { this.imageDisplay = d; }
    public ImageDisplay getImageDisplay() { return imageDisplay; }

    public void setProgressDisplay(ProgressDisplay d) { this.progressDisplay = d; }
    public ProgressDisplay getProgressDisplay() { return progressDisplay; }

    public void setConfigPanelOpener(Consumer<ScriptRunner> opener) { this.configPanelOpener = opener; }
    public void openConfigPanel(ScriptRunner runner) {
        if (configPanelOpener != null) {
            configPanelOpener.accept(runner);
        }
    }

    // --- Groups and the start-when-back queue ---

    /** The folder beside the groups file that scripts' settings are kept in. */
    private static final String CONFIG_DIR_NAME = "config";

    private static final Path DEFAULT_GROUPS_FILE =
            Path.of(System.getProperty("user.home"), ".botwithus", GroupsFile.FILE_NAME);

    /**
     * Loads the groups and the start-when-back queue saved by an earlier run.
     * Call once, at startup. A groups file from a host that kept members by pipe
     * name is migrated: a member whose pipe has an identified client now becomes
     * that client's account, and the rest stay on their group as unresolved
     * until a client on that pipe is identified or the user removes them.
     */
    public void loadGroups() {
        groupStore.load(pipe -> isPipeLive(pipe) ? rememberedAccountOn(pipe) : Optional.empty());
        startWhenBack.load();
    }

    /** The host's groups: create, rename, change members and managers, look up. */
    public GroupStore getGroupStore() { return groupStore; }

    /** Scripts waiting to start on clients that are not connected. */
    public StartWhenBackQueue getStartWhenBackQueue() { return startWhenBack; }

    /** The group called exactly {@code name}. */
    public Optional<ClientGroup> findGroup(String name) {
        return groupStore.byName(name);
    }

    /** The live connections of the group called {@code groupName}; see {@link #getGroupConnections(ClientGroup)}. */
    public List<Connection> getGroupConnections(String groupName) {
        return groupStore.byName(groupName).map(this::getGroupConnections).orElse(List.of());
    }

    /** The live connections of the group with id {@code id}; see {@link #getGroupConnections(ClientGroup)}. */
    public List<Connection> getGroupConnections(GroupId id) {
        return groupStore.get(id).map(this::getGroupConnections).orElse(List.of());
    }

    /**
     * The live connections of {@code group}'s members, in member order. A member
     * that is not connected now is skipped.
     */
    public List<Connection> getGroupConnections(ClientGroup group) {
        return group.members().stream()
                .flatMap(uuid -> liveConnectionsOf(uuid).stream())
                .toList();
    }

    /**
     * The live connection of the client on account {@code accountUuid}, as a
     * list: empty while it is not connected. A second client open on the same
     * account at once is a different client and is not included.
     */
    public List<Connection> liveConnectionsOf(String accountUuid) {
        if (AccountReply.identified(accountUuid).isEmpty()) {
            return List.of();
        }
        return clientKeys.pipesOf(ClientKey.account(accountUuid)).stream()
                .map(connections::get)
                .filter(Objects::nonNull)
                .filter(Connection::isAlive)
                .toList();
    }

    /**
     * Queues {@code script} to start on the client on account {@code accountUuid}
     * when it is back. If that client is connected already, it is started now,
     * on a background thread, rather than waiting for it to come back.
     *
     * @return {@code false} if that start was already queued
     * @throws IllegalArgumentException if {@code accountUuid} is not an account
     *                                  UUID or {@code script} is blank
     */
    public boolean startWhenBack(String accountUuid, String script) {
        boolean isQueued = startWhenBack.enqueue(accountUuid, script, clock.instant());
        for (Connection conn : liveConnectionsOf(accountUuid)) {
            startWhenBackDrain.clientBack(conn.getName(), accountUuid);
        }
        return isQueued;
    }

    /** "Name (uuid)" when the host knows the account's name, else the UUID alone. */
    public String describeAccount(String accountUuid) {
        return AccountReply.identified(accountUuid)
                .flatMap(uuid -> clientRegistry.get(ClientKey.account(uuid)))
                .flatMap(ClientRecord::name)
                .map(name -> name + " (" + accountUuid + ")")
                .orElse(accountUuid);
    }

    public void mount(String connectionName) {
        this.mountedConnectionName = connectionName;
        logCapture.setConnectionFilter(name -> name.equals(connectionName));
    }

    public void unmount() {
        this.mountedConnectionName = null;
        logCapture.setConnectionFilter(null);
    }

    public boolean isMounted() { return mountedConnectionName != null; }
    public String getMountedConnectionName() { return mountedConnectionName; }

    /**
     * What a plain reload starts afterwards: the scripts that were running,
     * when {@link SettingKeys#RESTART_AFTER_RELOAD} is on, else nothing.
     */
    public AfterReload afterReloadSetting() {
        HostSettings current = settings;
        return AfterReload.fromSetting(current != null && current.get(SettingKeys.RESTART_AFTER_RELOAD));
    }

    /**
     * Reloads {@code scripts/} on {@code connections}: notes what each is
     * running, stops them all, registers a fresh set of scripts on each, then
     * starts what {@code after} says. See {@link ScriptReloader}.
     */
    public ReloadSummary reloadScripts(List<Connection> connections, AfterReload after) {
        List<ReloadTarget> targets = connections.stream()
                .map(conn -> new ReloadTarget(conn.getName(), conn.getRuntime()))
                .toList();
        synchronized (reloadLock) {
            Supplier<ReloadSummary> reload = () -> newReloader().reload(targets, after);
            AutoStartManager autoStart = autoStartManager;
            return autoStart == null ? reload.get() : autoStart.whileReloading(connections, reload);
        }
    }

    /** {@link #reloadScripts} on every live connection; with none, still refreshes the load report. */
    public ReloadSummary reloadAllScripts(AfterReload after) {
        return reloadScripts(getConnections().stream().filter(Connection::isAlive).toList(), after);
    }

    /**
     * Reloads {@code scripts/management/} into the management runtime. The
     * first pass since the host started then starts each script that should
     * be running, as it was before the host stopped; later passes leave that
     * to {@code after}.
     */
    public ManagementReload reloadManagementScripts(AfterReload after) {
        if (managementRuntime == null) {
            initManagementRuntime();
        }
        synchronized (reloadLock) {
            ManagementReload summary = newReloader().reloadManagement(managementRuntime, after);
            managementStartup.afterLoadPass();
            return summary;
        }
    }

    /**
     * The host's first management load pass: registers every script in
     * {@code scripts/management/} and starts the ones that should be running.
     * Blocks while scripts load; call it off the render thread.
     */
    public ManagementReload loadManagementAtStartup() {
        return reloadManagementScripts(AfterReload.REGISTER_ONLY);
    }

    /** Whether a management load pass has finished since the host started. */
    public boolean hasLoadedManagement() {
        return managementStartup.hasLoaded();
    }

    /** Built per call so each load pass goes through this object's own load methods. */
    private ScriptReloader newReloader() {
        return new ScriptReloader(this::clientScripts, this::loadManagementScripts);
    }

    /**
     * Starts watching the scripts folders and turns {@link SettingKeys#AUTO_RELOAD}
     * on, so the choice persists and the Settings page agrees.
     */
    public void startScriptWatcher() {
        HostSettings current = settings;
        if (current != null) {
            current.set(SettingKeys.AUTO_RELOAD, Boolean.TRUE);
        }
        // Also directly: the setting may already be on while the watch is not
        // running (it failed to start), and then setting it changes nothing.
        watchControl.start();
    }

    /** Stops watching and turns {@link SettingKeys#AUTO_RELOAD} off. */
    public void stopScriptWatcher() {
        HostSettings current = settings;
        if (current != null) {
            current.set(SettingKeys.AUTO_RELOAD, Boolean.FALSE);
        }
        watchControl.stop();
    }

    /** Whether the watch is actually running, which the setting alone does not prove. */
    public boolean isWatcherRunning() {
        return watchControl.isRunning();
    }

    private void onScriptFoldersChanged(Set<ScriptFolder> folders) {
        AfterReload after = afterReloadSetting();
        if (folders.contains(ScriptFolder.SCRIPTS)) {
            out().println("[ScriptWatcher] Script files changed — reloading...");
            ReloadSummary summary = reloadAllScripts(after);
            summary.clients().forEach(c -> out().println(
                    "[ScriptWatcher] Reloaded " + c.loaded() + " script(s) on " + c.connection()));
            summary.restarted().forEach(p -> out().println(
                    "[ScriptWatcher] Restarted " + p.script() + " on " + p.connection()));
            summary.missingLines().forEach(line -> out().println("[ScriptWatcher] " + line));
        }
        if (folders.contains(ScriptFolder.MANAGEMENT)) {
            out().println("[ScriptWatcher] Management scripts changed — reloading...");
            ManagementReload summary = reloadManagementScripts(after);
            out().println("[ScriptWatcher] Reloaded " + summary.loaded() + " management script(s)");
            summary.missing().forEach(name -> out().println(
                    "[ScriptWatcher] Not restarted: " + name + " is no longer in the management folder."));
        }
    }

}
