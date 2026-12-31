package com.botwithus.bot.cli;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.api.ScriptManifest;
import com.botwithus.bot.cli.settings.HostSettings;
import com.botwithus.bot.cli.settings.SettingKeys;
import com.botwithus.bot.cli.settings.Subscription;
import com.botwithus.bot.core.config.ScriptProfileStore;
import com.botwithus.bot.core.pipe.AgentPin;
import com.botwithus.bot.core.rpc.RpcClient;
import com.botwithus.bot.core.runtime.ScriptRuntime;
import com.botwithus.bot.core.runtime.ScriptRunner;
import com.botwithus.bot.core.runtime.StartOutcome;
import com.botwithus.bot.core.shm.SharedRegion;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.PrintStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Orchestrates pipe detection, account identification, and script auto-starting.
 * While the {@code autoConnect} setting is on it scans for pipes in the background,
 * probes account info, and starts the scripts that were previously running for
 * each account. Turning the setting off or on stops or starts the scanner at once.
 */
public class AutoStartManager {

    private static final Logger log = LoggerFactory.getLogger(AutoStartManager.class);

    /** Pause before the first scan, so a host started alongside a client does not race its pipe. */
    private static final Duration INITIAL_SCAN_DELAY = Duration.ofSeconds(1);

    private final CliContext ctx;
    private final ScriptProfileStore profileStore;
    private final HostSettings settings;
    private final Function<String, List<String>> pipeScanner;
    private final AutoConnectOverride autoConnectOverride;
    private final Duration initialScanDelay;
    private final StoreWaits storeWaits;
    private final AtomicBoolean lobbyStubWarned = new AtomicBoolean(false);
    /**
     * Held while an account's saved list is read to start scripts or written to follow
     * them, so a save under way when its connection leaves the host lands before the
     * account's next connection reads the list.
     */
    private final Object savedListLock = new Object();
    /**
     * The connections whose scripts are being reloaded, by identity, and whether their
     * scripts changed meanwhile. Guarded by {@link #savedListLock}.
     */
    private final Map<Connection, Boolean> reloading = new IdentityHashMap<>();
    private final Object scanLock = new Object();
    // Guarded by scanLock.
    private Subscription autoConnectSubscription;
    private volatile Thread scanThread;

    /**
     * The host's manager: auto-connect to every agent pipe on the machine, as
     * the installed host always has, unless {@value AgentPin#PID_PROPERTY} pins
     * it to one pid ({@link AgentPin#scannerFromEnvironment()}). It honours an
     * {@link AutoConnectOverride} from the command line. Named for what it does,
     * so no test reaches for it by accident: the chooser guard flags it.
     */
    public static AutoStartManager connectingToEveryAgent(CliContext ctx, ScriptProfileStore profileStore,
                                                          HostSettings settings) {
        return new AutoStartManager(ctx, profileStore, settings, AgentPin.scannerFromEnvironment(),
                AutoConnectOverride.fromSystemProperties(), INITIAL_SCAN_DELAY);
    }

    /**
     * A manager over a caller's pipe scanner, for a caller that knows which
     * clients are its own: a live test passes {@link AgentPin#keeping} over the
     * pids it launched, so auto-connect never reaches another client.
     */
    public AutoStartManager(CliContext ctx, ScriptProfileStore profileStore, HostSettings settings,
                            Function<String, List<String>> pipeScanner) {
        this(ctx, profileStore, settings, pipeScanner, AutoConnectOverride.none(), INITIAL_SCAN_DELAY);
    }

    /** Test seam: {@code AutoStartManagerTest} swaps the OS pipe listing and the start-up pause. */
    AutoStartManager(CliContext ctx, ScriptProfileStore profileStore, HostSettings settings,
                     Function<String, List<String>> pipeScanner, Duration initialScanDelay) {
        this(ctx, profileStore, settings, pipeScanner, AutoConnectOverride.none(), initialScanDelay);
    }

    /** Test seam: as above, with an override. */
    AutoStartManager(CliContext ctx, ScriptProfileStore profileStore, HostSettings settings,
                     Function<String, List<String>> pipeScanner, AutoConnectOverride autoConnectOverride,
                     Duration initialScanDelay) {
        this.ctx = ctx;
        this.profileStore = profileStore;
        this.settings = settings;
        this.pipeScanner = pipeScanner;
        this.autoConnectOverride = autoConnectOverride;
        this.initialScanDelay = initialScanDelay;
        this.storeWaits = new StoreWaits(ctx, this::startConfigured);
    }

    /**
     * Starts following the {@code autoConnect} setting: scans in the background
     * now if it is on, and starts or stops the scanner whenever it changes.
     * Idempotent.
     */
    public void start() {
        synchronized (scanLock) {
            if (autoConnectSubscription != null) {
                return;
            }
            autoConnectSubscription = settings.onChange(SettingKeys.AUTO_CONNECT, this::applyAutoConnect);
        }
        applyAutoConnect(settings.get(SettingKeys.AUTO_CONNECT));
    }

    /** Stops following the setting and stops the scanner. Used on shutdown. */
    public void stop() {
        synchronized (scanLock) {
            if (autoConnectSubscription != null) {
                autoConnectSubscription.close();
                autoConnectSubscription = null;
            }
        }
        stopScanner();
    }

    /** {@code true} while the background pipe scanner is running. */
    public boolean isScanning() {
        return scanThread != null;
    }

    /** {@code true} when this process was started with auto-connect forced off (a developer run). */
    public boolean isAutoConnectForcedOff() {
        return autoConnectOverride.isForcedOff();
    }

    private void applyAutoConnect(boolean enabled) {
        if (enabled && autoConnectOverride.isForcedOff()) {
            out().println("[AutoStart] Auto-connect is off for this run (-D" + AutoConnectOverride.PROPERTY
                    + "=false, a developer run). The saved setting is unchanged.");
            return;
        }
        if (autoConnectOverride.allows(enabled)) {
            startScanner();
        } else {
            stopScanner();
        }
    }

    private void startScanner() {
        synchronized (scanLock) {
            if (scanThread != null) {
                return;
            }
            // Publish before starting: scanLoop exits at once unless it sees itself here.
            Thread scanner = Thread.ofVirtual().name("autostart-scan").unstarted(this::scanLoop);
            scanThread = scanner;
            scanner.start();
        }
        out().println("[AutoStart] Background pipe scanning started.");
    }

    private void stopScanner() {
        Thread stopped;
        synchronized (scanLock) {
            stopped = scanThread;
            scanThread = null;
        }
        if (stopped != null) {
            stopped.interrupt();
            out().println("[AutoStart] Background pipe scanning stopped.");
        }
    }

    /**
     * Called after a connection is established and account info has been probed.
     * Looks up the account's profile and auto-starts configured scripts.
     */
    public void onConnectionEstablished(Connection conn, String displayName) {
        if (displayName == null || displayName.isBlank()) {
            return;
        }

        conn.setAccountName(displayName);

        // The runtime is already bound to the uuid: Connection.setAccountInfo does
        // that as soon as a reply identifies the account.
        String uuid = conn.getIdentifiedUuid().orElse(null);
        if (uuid == null) {
            out().println("[AutoStart] No account UUID for " + displayName
                    + " — agent reply missing it, or a development launch; auto-start skipped.");
            return;
        }

        // Wire state change callback to auto-save
        conn.getRuntime().setOnStateChange(() -> onScriptsChanged(conn));
        // However a script is started, it has arrived: from then on the user decides whether it runs.
        conn.getRuntime().setOnScriptStarted(name -> {
            storeWaits.drop(conn, name);
            addStarted(conn, name);
        });
        conn.getRuntime().setOnStopAsked(name -> {
            // The script can still be wanted here: a start by hand or after a recovery that the
            // closed pipe refused leaves it so. Stopping it ends that.
            storeWaits.drop(conn, name);
            removeStopped(conn, name);
        });
        conn.getRuntime().setOnStopAll(() -> onStopAll(conn));

        boolean isAutoStart;
        List<String> scriptNames;
        synchronized (savedListLock) {
            isAutoStart = profileStore.isAutoStart(uuid);
            scriptNames = profileStore.getAccountScripts(uuid);
        }
        if (!isAutoStart) {
            storeWaits.clear(conn);
            out().println("[AutoStart] Auto-start disabled for " + displayName + ".");
            return;
        }

        if (scriptNames.isEmpty()) {
            storeWaits.clear(conn);
            out().println("[AutoStart] No scripts configured for " + displayName + ".");
            return;
        }

        storeWaits.startOrWait(conn, scriptNames, displayName);
    }

    /**
     * Starts each of {@code scriptNames} on {@code conn}: an already-registered runner,
     * else a local script, a Store script this host holds, or a blueprint of that name.
     *
     * @return the names nothing was found for, in order
     */
    private List<String> startConfigured(Connection conn, List<String> scriptNames, String displayName) {
        if (conn.getIdentifiedUuid().filter(profileStore::isAutoStart).isEmpty()) {
            // Turned off since the wait began, so nothing is wanted and nothing is missing.
            return List.of();
        }
        ScriptRuntime runtime = conn.getRuntime();
        List<BotScript> available = ctx.clientScripts();
        List<BotScript> blueprints = ctx.loadBlueprints();
        List<String> missing = new ArrayList<>();
        int started = 0;
        for (String targetName : scriptNames) {
            if (!storeWaits.isWanted(conn, targetName)) {
                // Started by someone else, or taken off the list, while the scripts above were made.
                continue;
            }
            ScriptRunner existing = runtime.findRunner(targetName);
            if (existing != null) {
                if (!existing.isRunning()) {
                    if (StartRefusal.of(existing.requestStart()).isEmpty()) {
                        started++;
                    }
                }
                continue;
            }
            BotScript match = findScript(targetName, available);
            if (match == null) {
                match = findScript(targetName, blueprints);
            }
            if (match != null) {
                if (StartRefusal.of(runtime.startScript(match)).isEmpty()) {
                    started++;
                }
            } else {
                missing.add(targetName);
            }
        }
        reportStarted(started, displayName);
        return missing;
    }

    /**
     * {@code conn}'s pipe is back and the Store scripts it missed are loaded. Starts those
     * auto-start still waits for: a restore that settled while the pipe was down passed
     * this client over, and there may be no other.
     *
     * <p>Only a loaded copy that has never run is started; none is made, and a name that
     * is still missing is left waiting without a word. After a stop-all nothing is started.
     */
    void onPipeRecovered(Connection conn) {
        int started = 0;
        for (String name : storeWaits.wanted(conn)) {
            try {
                if (startLoaded(conn, name)) {
                    started++;
                }
            } catch (RuntimeException e) {
                log.warn("Auto-start of {} failed on {} after its pipe came back", name, conn.getName(), e);
            }
        }
        reportStarted(started, conn.getAccountName());
    }

    private boolean startLoaded(Connection conn, String name) {
        ScriptRunner runner = conn.getRuntime().findRunner(name);
        // Asked after finding the runner: a stop-all this does not see yet will find that runner too.
        boolean isDue = runner != null && conn.isAlive()
                && conn.getIdentifiedUuid().filter(profileStore::isAutoStart).isPresent()
                && storeWaits.isStartable(conn, name);
        return isDue && runner.requestFirstStart().filter(new StartOutcome.Started()::equals).isPresent()
                && !stopIfStoppedAll(conn, name);
    }

    /**
     * Stops {@code name}, just started here, if a stop-all came meanwhile. One that leaves
     * scripts loaded is noted first and looks for running ones second, while this start made
     * the script running first and asks second: whichever way they fall, one sees the other.
     */
    private boolean stopIfStoppedAll(Connection conn, String name) {
        boolean isStoppedAll = storeWaits.isStoppedAll(conn);
        if (isStoppedAll) {
            conn.getRuntime().stopScript(name);
        }
        return isStoppedAll;
    }

    /** A reload stops everything too, but only to load it again: that ends no wait. */
    private void onStopAll(Connection conn) {
        synchronized (savedListLock) {
            if (!reloading.containsKey(conn)) {
                storeWaits.noteStopAll(conn);
            }
        }
    }

    private void reportStarted(int started, String displayName) {
        if (started > 0) {
            out().println("[AutoStart] Started " + started + " script(s) for " + displayName + ".");
        }
    }

    /**
     * The connection has left the host: its wait for Store scripts ends now, not when
     * the next restore would have found it gone. {@link CliContext} calls this for
     * every connection it removes.
     */
    void onConnectionClosed(Connection conn) {
        storeWaits.forget(conn);
    }

    /**
     * The user took every script off the account's list: none still waiting for the Store
     * starts when it arrives. Not inferred from the list itself, which a second client of
     * the same account may save without the name.
     */
    public void stopWaiting(String accountUuid) {
        connectionsOf(accountUuid).forEach(storeWaits::clear);
    }

    /** As {@link #stopWaiting(String)}, for one script the user took off the list. */
    public void stopWaiting(String accountUuid, String scriptName) {
        connectionsOf(accountUuid).forEach(conn -> storeWaits.drop(conn, scriptName));
    }

    private List<Connection> connectionsOf(String accountUuid) {
        return ctx.getConnections().stream()
                .filter(conn -> accountUuid.equals(conn.getAccountUuid()))
                .toList();
    }

    /**
     * Saves the current running script state for a connection's account, because the
     * user asked for it. A saved name still waiting for the Store stays saved: it is not
     * running only because it has not arrived, and dropping it would make the next look
     * find nothing to wait for. One that has been started here no longer waits, so
     * stopping it drops it as usual. A connection that has left the host saves nothing.
     */
    public void saveState(Connection conn) {
        synchronized (savedListLock) {
            List<String> names = toSave(conn);
            if (isOnHost(conn) && !reloading.containsKey(conn)) {
                write(conn, names);
            }
        }
    }

    /**
     * The scripts on {@code conn} started or stopped: its account's list follows them,
     * while the client is there. Scripts also end because their pipe broke, their
     * connection was closed or they are being reloaded, and the list must outlive all
     * three: it is what the account's next connection starts.
     */
    public void onScriptsChanged(Connection conn) {
        synchronized (savedListLock) {
            if (reloading.replace(conn, true) != null) {
                return;
            }
            // Read before asking: a connection leaves the host before its close stops the
            // scripts, so if it is still there they had not been stopped by a close.
            List<String> names = toSave(conn);
            if (isFollowed(conn)) {
                write(conn, names);
            }
        }
    }

    /**
     * Runs {@code reload}, which stops every script on {@code connections} and starts
     * them again, as one change to each account's list. Until it is done the list holds
     * what ran before, for a connection that is lost or a host that ends meanwhile. A
     * reload that throws leaves it so.
     */
    <T> T whileReloading(List<Connection> connections, Supplier<T> reload) {
        Map<Connection, List<String>> cutOff = new IdentityHashMap<>();
        synchronized (savedListLock) {
            for (Connection conn : connections) {
                cutOff.put(conn, namesOf(conn, ScriptRunner::isCutOff));
                reloading.put(conn, false);
            }
        }
        T result;
        try {
            result = reload.get();
            cutOff.forEach(AutoStartManager::carryCutOff);
        } catch (RuntimeException | Error e) {
            endReload(connections);
            throw e;
        }
        endReload(connections).forEach(this::onScriptsChanged);
        return result;
    }

    /** Follows {@code connections} again, and returns those whose scripts changed meanwhile. */
    private List<Connection> endReload(List<Connection> connections) {
        synchronized (savedListLock) {
            return connections.stream().filter(conn -> Boolean.TRUE.equals(reloading.remove(conn))).toList();
        }
    }

    /** A script the broken pipe had ended is still wanted if the reload found it again. */
    private static void carryCutOff(Connection conn, List<String> names) {
        for (String name : names) {
            ScriptRunner reloaded = conn.getRuntime().findRunner(name);
            if (reloaded != null) {
                reloaded.carryCutOff();
            }
        }
    }

    /**
     * Saves what runs on {@code conn} before it is closed on purpose; the close itself
     * saves nothing. Does nothing for a client with no name yet, since auto-start has not
     * had its turn there, for one whose pipe is down, or while a newer live connection
     * has the same account, whose list it then is.
     */
    void saveBeforeClosing(Connection conn) {
        if (conn.getAccountName() != null && !hasNewerConnection(conn)) {
            onScriptsChanged(conn);
        }
    }

    /**
     * Adds a script that was just started to the account's list. A runner started
     * directly reports no state change, so without this the list would miss the script
     * until something else saved. Adds only: auto-start itself is often the one starting,
     * with listed names still to come.
     */
    private void addStarted(Connection conn, String name) {
        String uuid = conn.getAccountUuid();
        if (uuid == null || uuid.isBlank()) {
            return;
        }
        synchronized (savedListLock) {
            List<String> saved = profileStore.getAccountScripts(uuid);
            // It may have been stopped since, and that saved before this could.
            boolean isWanted = isFollowed(conn) && !reloading.containsKey(conn) && runningOn(conn).contains(name);
            if (isWanted && saved.stream().noneMatch(name::equalsIgnoreCase)) {
                profileStore.setAccountScripts(uuid, Stream.concat(saved.stream(), Stream.of(name)).toList());
            }
        }
    }

    /**
     * Takes a script someone stopped off the account's list, also while the pipe is down,
     * when nothing else on the connection changes the list.
     */
    private void removeStopped(Connection conn, String name) {
        String uuid = conn.getAccountUuid();
        if (uuid == null || uuid.isBlank()) {
            return;
        }
        synchronized (savedListLock) {
            List<String> saved = profileStore.getAccountScripts(uuid);
            List<String> kept = saved.stream().filter(listed -> !listed.equalsIgnoreCase(name)).toList();
            if (isOnHost(conn) && kept.size() < saved.size()) {
                profileStore.setAccountScripts(uuid, kept);
            }
        }
    }

    private boolean isFollowed(Connection conn) {
        return isOnHost(conn) && conn.isAlive();
    }

    /** Every connection leaves the host's table before it is closed. */
    private boolean isOnHost(Connection conn) {
        return ctx.getConnections().contains(conn);
    }

    /** Whether a live connection that joined the host after {@code conn} has the same account. */
    private boolean hasNewerConnection(Connection conn) {
        String uuid = conn.getAccountUuid();
        List<Connection> oldestFirst = ctx.getConnections();
        return uuid != null && oldestFirst.stream()
                .skip(oldestFirst.indexOf(conn) + 1L)
                .anyMatch(newer -> uuid.equals(newer.getAccountUuid()) && newer.isAlive());
    }

    /** With those about to run once their previous run has ended: they are wanted as much. */
    private static List<String> runningOn(Connection conn) {
        return namesOf(conn, runner -> runner.isStartWaiting() || runner.isRunning());
    }

    private static List<String> namesOf(Connection conn, Predicate<ScriptRunner> filter) {
        return conn.getRuntime().getRunners().stream()
                .filter(filter)
                .map(ScriptRunner::getScriptName)
                .toList();
    }

    /** Caller holds {@link #savedListLock}. */
    private void write(Connection conn, List<String> names) {
        String uuid = conn.getAccountUuid();
        if (uuid == null || uuid.isBlank()) {
            return;
        }
        profileStore.setAccountScripts(uuid, names);
        String displayName = conn.getAccountName();
        if (displayName != null && !displayName.isBlank()) {
            profileStore.setDisplayName(uuid, displayName);
        }
    }

    /**
     * What runs on {@code conn}, then each name its account's list has that is not running
     * for no fault of the user: it still waits for the Store, or the broken pipe ended it.
     */
    private List<String> toSave(Connection conn) {
        // Running first: a script that ends in between is then in both, not in neither.
        List<String> running = runningOn(conn);
        List<String> excused = Stream.concat(storeWaits.awaited(conn).stream(),
                namesOf(conn, ScriptRunner::isCutOff).stream()).toList();
        String uuid = conn.getAccountUuid();
        if (excused.isEmpty() || uuid == null || uuid.isBlank()) {
            return running;
        }
        Stream<String> kept = profileStore.getAccountScripts(uuid).stream()
                .filter(name -> excused.stream().anyMatch(name::equalsIgnoreCase))
                .filter(name -> running.stream().noneMatch(name::equalsIgnoreCase));
        return Stream.concat(running.stream(), kept).toList();
    }

    /** Saves every live connection whose client is known, as if each were about to be closed. */
    public void saveAllState() {
        ctx.getConnections().forEach(this::saveBeforeClosing);
    }

    /**
     * Scans until this thread stops being {@link #scanThread}. Prefix and
     * interval are read from the settings on every pass, so a change applies
     * from the next scan without restarting the scanner.
     */
    private void scanLoop() {
        Thread self = Thread.currentThread();
        try {
            Thread.sleep(initialScanDelay);
            while (scanThread == self) {
                connectNewPipes(settings.get(SettingKeys.PIPE_PREFIX));
                reprobeUnidentifiedConnections();
                Thread.sleep(Duration.ofMillis(settings.get(SettingKeys.SCAN_INTERVAL_MS)));
            }
        } catch (InterruptedException e) {
            self.interrupt();
        }
    }

    private void connectNewPipes(String prefix) {
        List<String> pipes;
        try {
            pipes = pipeScanner.apply(prefix);
        } catch (RuntimeException e) {
            // One failed listing must not end auto-connect: an uncaught throw here
            // would kill the scan thread for the rest of the session.
            log.warn("Pipe scan for prefix '{}' failed; trying again next pass", prefix, e);
            return;
        }
        for (String pipeName : pipes) {
            if (scanThread != Thread.currentThread()) {
                return;
            }
            boolean alreadyConnected = ctx.getConnections().stream()
                    .anyMatch(c -> c.getName().equals(pipeName));
            if (alreadyConnected || isBeingConnected(pipeName)) {
                continue;
            }

            out().println("[AutoStart] Found new pipe: " + pipeName);
            try {
                ctx.connect(pipeName);
                Connection conn = findConnectionByName(pipeName);
                if (conn != null) {
                    probeAndAutoStart(conn);
                }
            } catch (Exception e) {
                out().println("[AutoStart] Failed to connect to " + pipeName + ": " + e.getMessage());
            }
        }
    }

    /**
     * Whether another thread is connecting to this pipe's game right now, the
     * launcher's attach after a launch most often. The scanner leaves it alone
     * rather than open a second pipe client to the same agent; if that connect
     * fails, the pipe is still there on the next scan.
     */
    private boolean isBeingConnected(String pipeName) {
        return SharedRegion.parsePid(pipeName).stream().anyMatch(ctx::isConnecting);
    }

    /**
     * Walks every live connection and retries the account-info probe on
     * any that haven't resolved an identity yet. This catches pipes that
     * connected pre-login: the first probe at connect time returns empty,
     * we kick {@code login_to_lobby}, and subsequent ticks resolve the
     * display name once the game advances past the title screen.
     */
    private void reprobeUnidentifiedConnections() {
        for (Connection conn : ctx.getConnections()) {
            if (!conn.isAlive()) {
                continue;
            }
            if (conn.getAccountName() != null && !conn.getAccountName().isEmpty()) {
                continue;
            }
            probeAndAutoStart(conn);
        }
    }

    /**
     * Reads the account (storing it, UUID included, whether or not it has a name
     * yet) and auto-starts once it has a name; otherwise nudges the client toward
     * the lobby. Package-private for {@code AutoStartManagerProbeTest}.
     */
    void probeAndAutoStart(Connection conn) {
        try {
            String displayName = ctx.getStatusTracker().refresh(conn).characterName().orElse(null);
            if (displayName != null) {
                // Load and register scripts before auto-starting
                List<BotScript> scripts = ctx.loadScripts();
                for (BotScript script : scripts) {
                    conn.getRuntime().registerScript(script);
                }
                List<BotScript> blueprints = ctx.loadBlueprints();
                for (BotScript bp : blueprints) {
                    conn.getRuntime().registerScript(bp);
                }
                onConnectionEstablished(conn, displayName);
                return;
            }
            kickLobbyLogin(conn);
        } catch (Exception e) {
            out().println("[AutoStart] Failed to probe account on " + conn.getName() + ": " + e.getMessage());
        }
    }

    /**
     * Sends a single {@code login_to_lobby} kick per connection when the
     * account-info probe came back empty. The producer-side handler is
     * currently a stub on some builds; we log once at WARN level so the
     * user understands why the game may not advance even though the
     * Java side dispatched the RPC.
     */
    private void kickLobbyLogin(Connection conn) {
        if (conn.isLobbyLoginAttempted()) {
            return;
        }
        conn.setLobbyLoginAttempted(true);
        try {
            conn.getRpc().callSync("login_to_lobby", Map.of());
            out().println("[AutoStart] " + conn.getName()
                    + " — no account identity yet; sent login_to_lobby.");
            if (lobbyStubWarned.compareAndSet(false, true)) {
                log.warn("login_to_lobby was dispatched but the producer-side handler may"
                        + " still be a stub on this build — Java will keep re-probing for"
                        + " an identity but the game will not advance until the producer"
                        + " ships a real implementation.");
            }
        } catch (Exception e) {
            out().println("[AutoStart] login_to_lobby failed on "
                    + conn.getName() + ": " + e.getMessage());
        }
    }

    private Connection findConnectionByName(String name) {
        for (Connection c : ctx.getConnections()) {
            if (c.getName().equals(name)) {
                return c;
            }
        }
        return null;
    }

    private BotScript findScript(String name, List<BotScript> scripts) {
        for (BotScript script : scripts) {
            String scriptName = script.getClass().getSimpleName();
            var manifest = script.getClass().getAnnotation(ScriptManifest.class);
            if (manifest != null) {
                scriptName = manifest.name();
            }
            if (scriptName.equalsIgnoreCase(name)) {
                return script;
            }
        }
        return null;
    }

    private PrintStream out() {
        return ctx.out();
    }
}
