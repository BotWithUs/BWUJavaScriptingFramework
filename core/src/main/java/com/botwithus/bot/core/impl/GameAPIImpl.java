package com.botwithus.bot.core.impl;

import com.botwithus.bot.api.combat.ActionBar;
import com.botwithus.bot.api.combat.LocalCombat;
import com.botwithus.bot.api.combat.Prayers;
import com.botwithus.bot.api.summoning.Summoning;
import com.botwithus.bot.api.world.LodestoneNetwork;
import com.botwithus.bot.api.quest.QuestLog;
import com.botwithus.bot.api.GameAPI;
import com.botwithus.bot.api.component.Components;
import com.botwithus.bot.api.draw.Draw;
import com.botwithus.bot.api.draw.DrawBatchResult;
import com.botwithus.bot.api.draw.DrawCommand;
import com.botwithus.bot.api.draw.DrawEntry;
import com.botwithus.bot.api.draw.DrawLimits;
import com.botwithus.bot.api.draw.DrawStats;
import com.botwithus.bot.api.diag.StubGuard;
import com.botwithus.bot.api.event.GameEvent;
import com.botwithus.bot.api.event.WalkArrivedEvent;
import com.botwithus.bot.api.event.WalkCancelledEvent;
import com.botwithus.bot.api.event.WalkFailedEvent;
import com.botwithus.bot.api.entities.GroundItems;
import com.botwithus.bot.api.entities.Npcs;
import com.botwithus.bot.api.entities.Players;
import com.botwithus.bot.api.entities.Projectiles;
import com.botwithus.bot.api.entities.SceneObjects;
import com.botwithus.bot.api.entities.WorldMapElements;
import com.botwithus.bot.api.gameui.CanvasOp;
import com.botwithus.bot.api.gameui.GameUi;
import com.botwithus.bot.api.gameui.UiEvent;
import com.botwithus.bot.api.gameui.UiHandleInfo;
import com.botwithus.bot.api.gameui.UiHook;
import com.botwithus.bot.api.gameui.UiHookEvent;
import com.botwithus.bot.api.gameui.UiOrder;
import com.botwithus.bot.api.gameui.UiPlacement;
import com.botwithus.bot.api.gameui.UiProps;
import com.botwithus.bot.api.gameui.UiReadback;
import com.botwithus.bot.api.gameui.UiSubscription;
import com.botwithus.bot.api.gameui.UiType;
import com.botwithus.bot.api.gameval.GamevalIndex;
import com.botwithus.bot.api.input.FocusMode;
import com.botwithus.bot.api.input.FocusState;
import com.botwithus.bot.api.input.InputDialog;
import com.botwithus.bot.api.input.KeyResult;
import com.botwithus.bot.api.input.KeyStroke;
import com.botwithus.bot.api.inventory.ActionTypes;
import com.botwithus.bot.api.inventory.Backpack;
import com.botwithus.bot.api.inventory.Bank;
import com.botwithus.bot.api.inventory.Equipment;
import com.botwithus.bot.api.model.ActionEntry;
import com.botwithus.bot.api.model.AppearanceSlot;
import com.botwithus.bot.api.model.AppearanceStatus;
import com.botwithus.bot.api.model.EntityKind;
import com.botwithus.bot.api.model.EntityRead;
import com.botwithus.bot.api.model.EntityReadStatus;
import com.botwithus.bot.api.model.Headbar;
import com.botwithus.bot.api.model.HintArrow;
import com.botwithus.bot.api.model.HintArrowType;
import com.botwithus.bot.api.model.OverheadText;
import com.botwithus.bot.api.model.PlayerAppearance;
import com.botwithus.bot.api.model.ResourceItem;
import com.botwithus.bot.api.model.ResourceSection;
import com.botwithus.bot.api.model.SkillRequirement;
import com.botwithus.bot.api.model.WorldMapElement;
import com.botwithus.bot.api.model.WorldMapPlacement;
import com.botwithus.bot.api.model.Component;
import com.botwithus.bot.api.model.ComponentOp;
import com.botwithus.bot.api.model.ComponentOps;
import com.botwithus.bot.api.model.ComponentRef;
import com.botwithus.bot.api.model.ComponentScroll;
import com.botwithus.bot.api.model.ComponentVisibility;
import com.botwithus.bot.api.model.ComponentTrigger;
import com.botwithus.bot.api.model.ComponentTreeNode;
import com.botwithus.bot.api.model.EnumType;
import com.botwithus.bot.api.model.GameAction;
import com.botwithus.bot.api.model.ItemType;
import com.botwithus.bot.api.model.LocationType;
import com.botwithus.bot.api.model.LoginState;
import com.botwithus.bot.api.model.NpcType;
import com.botwithus.bot.api.model.PathResult;
import com.botwithus.bot.api.model.PlayerStat;
import com.botwithus.bot.api.model.QuestType;
import com.botwithus.bot.api.model.ScriptResult;
import com.botwithus.bot.api.model.SequenceType;
import com.botwithus.bot.api.model.SpotAnimation;
import com.botwithus.bot.api.model.StructType;
import com.botwithus.bot.api.model.VarbitType;
import com.botwithus.bot.api.model.VarbitValue;
import com.botwithus.bot.api.model.VarpRead;
import com.botwithus.bot.api.model.VarbitRead;
import com.botwithus.bot.api.model.WalkStatus;
import com.botwithus.bot.api.model.WorldPathConfig;
import com.botwithus.bot.api.model.ComponentChild;
import com.botwithus.bot.api.model.GeOffer;
import com.botwithus.bot.api.model.TargetMode;
import com.botwithus.bot.api.model.WorldToScreen;
import com.botwithus.bot.api.world.Coordinate;
import com.botwithus.bot.api.world.RectangularArea;
import com.botwithus.bot.api.world.WorldHopRequest;
import com.botwithus.bot.api.world.WorldList;
import com.botwithus.bot.api.model.WorldPathConfig.MovementOptions;
import com.botwithus.bot.api.runtime.SessionPacing;
import com.botwithus.bot.api.snapshot.DynamicRegion;
import com.botwithus.bot.api.snapshot.GameSnapshot;
import com.botwithus.bot.api.snapshot.LocalPlayer;
import com.botwithus.bot.api.snapshot.Skill;
import com.botwithus.bot.core.cache.NXTCache;
import com.botwithus.bot.core.cache.NxtCacheLibrary;
import com.botwithus.bot.core.cache.VarpCacheInfo;
import com.botwithus.bot.core.util.NativeCache;
import com.botwithus.bot.core.rpc.RpcClient;
import com.botwithus.bot.core.rpc.RpcRemoteException;
import com.botwithus.bot.core.runtime.ManagementCallerTag;
import com.botwithus.bot.core.runtime.ScriptGate;
import com.botwithus.bot.core.runtime.ScriptUiLifecycle;
import com.botwithus.bot.core.shm.ActionRefusalFeed;
import com.botwithus.bot.core.worldwalker.DisabledMoves;
import com.botwithus.bot.core.worldwalker.WwArea;
import com.botwithus.bot.core.worldwalker.WorldWalker;
import com.botwithus.bot.core.worldwalker.WorldWalkerException;
import com.botwithus.bot.core.worldwalker.WwEvent;
import com.botwithus.bot.core.worldwalker.WwGoal;
import com.botwithus.bot.core.worldwalker.WwPathResult;
import com.botwithus.bot.core.worldwalker.WwStatus;
import com.botwithus.bot.core.worldwalker.WwStep;
import com.botwithus.bot.core.worldwalker.WwTile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static com.botwithus.bot.core.impl.MapHelper.getBool;
import static com.botwithus.bot.core.impl.MapHelper.getInt;
import static com.botwithus.bot.core.impl.MapHelper.getIntOr;
import static com.botwithus.bot.core.impl.MapHelper.getIntList;
import static com.botwithus.bot.core.impl.MapHelper.getLong;
import static com.botwithus.bot.core.impl.MapHelper.getMapList;
import static com.botwithus.bot.core.impl.MapHelper.getObjectMap;
import static com.botwithus.bot.core.impl.MapHelper.getString;
import static com.botwithus.bot.core.impl.MapHelper.getStringList;

public class GameAPIImpl implements GameAPI {

    private static final Logger log = LoggerFactory.getLogger(GameAPIImpl.class);

    /**
     * Lease owner for a thread carrying no script tag: host threads, and
     * management-script threads, which are deliberately untagged. Angle
     * brackets keep it out of the namespace of real script names.
     */
    private static final String HOST_OWNER = "<host>";

    /** What a config-type lookup says when {@code NXTCache.dll} works and there is still no cache. */
    private static final String NO_GAME_CACHE = "NXTCache.dll itself works; the game cache is what is missing or "
            + "did not open. The NXTCache line in the startup log gives the reason. The host never downloads "
            + "the cache: start the game once on this PC so that it does, then connect again. "
            + "-Dnxtcache.path=<cache dir> names a different folder.";

    /**
     * Rows per {@code debug_draw_list} request. The producer defaults to and caps
     * at this, so asking for more is not an error but buys nothing; {@link #drawList()}
     * pages with it rather than assuming one request sees the whole store.
     */
    private static final int DRAW_LIST_PAGE = 128;

    /**
     * How long a cancel waits for the walk executor to end. The executor can be
     * parked in an in-flight RPC, so the cancel flag alone is not a stop, and a
     * script or GUI thread must not wait on it without a bound. Running out does
     * not free the character: the lease stays up until the executor ends.
     */
    private static final long WALK_JOIN_TIMEOUT_MS = 2000L;

    /**
     * How many times an acquire will re-try after the lease changes hands
     * underneath it. Bounded rather than unbounded so a pair of scripts
     * preempting each other cannot spin here; running out is reported as a
     * refusal like any other.
     */
    private static final int LEASE_ACQUIRE_ATTEMPTS = 3;

    /**
     * Varps holding the local player's current and maximum life points. The
     * snapshot has no health field — {@code LocalPlayer} in the mapping stops
     * at the skills array — so {@link #getLocalPlayer()} reads these two over
     * the pipe instead.
     */
    private static final int VARP_CURRENT_HEALTH = 13537;
    private static final int VARP_MAX_HEALTH = 13538;
    /** Positions of the two health varps in the batch fetchHealth sends. */
    private static final int HEALTH_CURRENT_SLOT = 0;
    private static final int HEALTH_MAX_SLOT = 1;

    private final RpcClient rpc;
    private final KeyboardBinding keyboard;
    private final KeyHoldBinding keyHolds;
    private final NXTCache cache;

    /**
     * Snapshot supplier used by the entity facades and the local-player
     * helpers. Production wiring is {@code () -> new GameSnapshotImpl(region.snapshot())};
     * tests pass a stub. {@code null} means no SHM bound — entity queries
     * yield empty, getLocalPlayer returns null, getPlayerStat returns null.
     */
    private final Supplier<GameSnapshot> snapshotSource;

    /**
     * One-shot WARN-once channel for stub producer calls. Instance-scoped so
     * each {@link GameAPIImpl} throttles independently — tests that want a
     * fresh slate just build a fresh impl.
     */
    private final StubGuard stubGuard;

    private final Npcs npcsFacade = new Npcs(this);
    private final Players playersFacade = new Players(this);
    private final Backpack backpackFacade = new Backpack(this);
    private final Bank bankFacade = new Bank(this);
    private final InputDialog inputDialogFacade = new InputDialog(this);
    private final Equipment equipmentFacade = new Equipment(this);
    private final ActionBar actionBarFacade = new ActionBar(this);
    private final Prayers prayersFacade = new Prayers(this);
    private final LocalCombat combatFacade = new LocalCombat(this, prayersFacade);
    private final Summoning summoningFacade = new Summoning(this);
    private final LodestoneNetwork lodestonesFacade = new LodestoneNetwork(this);
    private final QuestLog questsFacade = new QuestLog(this);
    private final SceneObjects objectsFacade = new SceneObjects(this);
    private final GroundItems groundItemsFacade = new GroundItems(this);
    private final Projectiles projectilesFacade = new Projectiles(this);
    private final WorldMapElements mapElementsFacade = new WorldMapElements(this);
    private final Components componentsFacade = new Components(this);
    private final WorldMapElementIndex worldMaps;
    private final Draw drawFacade = new Draw(this);
    /** Assigned in the constructor: it needs {@link #rpc}, which a field initializer cannot see yet. */
    private final GameUiBinding gameUiBinding;
    private final GameUi gameUiFacade;

    /**
     * Where terminal walk events ({@link WalkArrivedEvent},
     * {@link WalkCancelledEvent}, {@link WalkFailedEvent}) are published from
     * the WorldWalker executor worker. Production wiring threads
     * {@code eventBus::publish}; tests default to a no-op so existing fixtures
     * keep compiling.
     */
    private final Consumer<? super GameEvent> eventPublisher;

    /**
     * Gameval name → id resolver, shared by the connections whose clients play from
     * the same game cache (see {@code GamevalIndexes}). Never {@code null} — callers that have no
     * index pass {@link GamevalIndex#empty()}, whose lookups all come back empty.
     */
    private final GamevalIndex gamevals;
    /** One WARN per refusal reason for {@code get_component_ops}, per connection. */
    private final ComponentOpsRefusals opsRefusals = new ComponentOpsRefusals();

    /**
     * Actions the agent refused on this connection. Each WorldWalker run listens
     * for its own length, so its bridge can re-click a refused walk shorter.
     */
    private final ActionRefusalFeed refusals;

    /** This client's session-plan reads; remembers an agent that predates the method. */
    private final SessionPacingReader sessionPacingReader =
            new SessionPacingReader(this::callSessionPacing);

    /**
     * Last health reading and the server tick it was taken on, or {@code null}
     * before the first read. Written and read as one object so a caller can
     * never pair a fresh tick with a stale pair of values.
     *
     * <p>Health changes on the 600ms server tick, so caching on
     * {@link GameSnapshot#serverTick()} costs at most one batched {@code
     * get_varps} per tick however often scripts call {@link #getLocalPlayer()}.
     * Two threads racing here both issue the read and one wins the field —
     * benign, and cheaper than locking a path every script walks.</p>
     */
    private volatile HealthSample health;

    private volatile WorldWalker worldWalker;
    private final Object worldWalkerLock = new Object();

    /**
     * The connection's single movement lease, or {@code null} when nobody is
     * walking. One {@code GameAPIImpl} serves every script on a connection and
     * they all drive the same character, so the lease — not the script — is
     * what a walk is attributed to. See {@link WalkLease} for why a second
     * concurrent walk is refused instead of interleaved.
     */
    private final AtomicReference<WalkLease> activeWalk = new AtomicReference<>();

    /**
     * Each owner's most recent terminal walk state, so {@link #getWalkStatus()}
     * answers "what happened to <em>my</em> walk" rather than "what happened to
     * whoever walked last". Holds one small entry per script that has ever
     * walked on this connection.
     */
    private final Map<String, WalkOutcome> lastOutcome = new ConcurrentHashMap<>();

    /**
     * Issue order for walk requests on this connection. Stamped on every lease
     * and every refusal so out-of-order reports can be ranked — see
     * {@link #recordOutcome}.
     */
    private final AtomicLong walkSeq = new AtomicLong();

    /**
     * How many requests each owner has had refused, backing
     * {@link #walkRefusalCount()}. Monotonic per owner and deliberately never
     * cleared, not even on teardown: a caller detects its own refusal by
     * comparing the count across a request, so a reset landing mid-request
     * would leave the count lower afterwards than before and the refusal would
     * be <em>missed</em> — sending the caller off to wait out its full timeout
     * for a walk that never started.
     */
    private final Map<String, AtomicLong> walkRefusals = new ConcurrentHashMap<>();

    private volatile ScriptGate scriptGate;

    /**
     * The process-wide tag of management-script threads, read for plugin-UI
     * and held-key ownership only; see {@link #setManagementCallerTag}.
     */
    private volatile ManagementCallerTag managementCallerTag;

    /** Issues plugin-UI run ids for {@link #gameUiLifecycle()}; unique on this connection. */
    private final AtomicLong gameUiRuns = new AtomicLong();

    /**
     * Installs the process-wide tag management scripts mark their threads with, so
     * the plugin-UI components a management script makes on this connection are
     * its own rather than the host's: released when it stops, and out of reach of
     * every other script. Walks and revocation do not read it. Unset (tests, a host
     * without management scripts), every untagged caller is the host.
     */
    public void setManagementCallerTag(ManagementCallerTag managementCallerTag) {
        this.managementCallerTag = managementCallerTag;
    }

    /** Whether walks draw their route; see {@link #setDrawWalkerPath(boolean)}. */
    private volatile boolean isDrawingWalkerPath;

    /** Whether walks may plan as free-to-play; see {@link #setRestrictFreeToPlay(boolean)}. */
    private volatile boolean isRestrictingFreeToPlay;

    /**
     * The path overlay of every walk whose executor has not finished, so a
     * change of the setting reaches a walk already in progress. Usually one;
     * briefly two while a preempted executor drains.
     */
    private final Set<WalkPathOverlay> liveOverlays = ConcurrentHashMap.newKeySet();

    /**
     * Installs the per-connection gate used to attribute walks to the script
     * that started them. Unset in tests, where every caller is treated as the
     * host and so owns every walk (the pre-existing behaviour).
     */
    public void setScriptGate(ScriptGate scriptGate) {
        this.scriptGate = scriptGate;
    }

    /** Legacy constructor used by tests; config-type lookups will throw. */
    public GameAPIImpl(RpcClient rpc) {
        this(rpc, null, null);
    }

    public GameAPIImpl(RpcClient rpc, NXTCache cache) {
        this(rpc, cache, null);
    }

    /**
     * Wires the entity-facade snapshot source. {@code snapshotSource} can be
     * {@code null} to disable snapshot-derived helpers (entity queries and
     * {@code getLocalPlayer}). Production callers pass:
     * <pre>{@code
     *   new GameAPIImpl(rpc, nxtCache,
     *       () -> new GameSnapshotImpl(region.snapshot()));
     * }</pre>
     */
    public GameAPIImpl(RpcClient rpc, NXTCache cache,
                       Supplier<GameSnapshot> snapshotSource) {
        this(rpc, cache, snapshotSource, new StubGuard(), o -> {});
    }

    public GameAPIImpl(RpcClient rpc, NXTCache cache,
                       Supplier<GameSnapshot> snapshotSource,
                       StubGuard stubGuard) {
        this(rpc, cache, snapshotSource, stubGuard, o -> {});
    }

    /**
     * Full ctor accepting a {@link StubGuard} for instrumented WARN-once
     * reporting of producer stubs ({@link #queryWorldMapElements}) and an
     * {@code eventPublisher} for
     * surfacing terminal walk events from the WorldWalker executor. Production
     * wiring constructs one {@code StubGuard} per session in {@code CliContext}
     * and passes {@code eventBus::publish} as the publisher; shorter ctors
     * chain to a default {@code StubGuard} and a no-op publisher for tests
     * and legacy callers.
     */
    public GameAPIImpl(RpcClient rpc, NXTCache cache,
                       Supplier<GameSnapshot> snapshotSource,
                       StubGuard stubGuard,
                       Consumer<? super GameEvent> eventPublisher) {
        this(rpc, cache, snapshotSource, stubGuard, eventPublisher, GamevalIndex.empty());
    }

    /**
     * Full ctor, additionally taking the shared {@link GamevalIndex} that
     * resolves gameval symbolic names. Production wiring opens one index per
     * game cache and hands it to every connection on that cache; the shorter ctors
     * chain to {@link GamevalIndex#empty()} so tests and legacy callers keep
     * compiling and simply resolve no names.
     */
    public GameAPIImpl(RpcClient rpc, NXTCache cache,
                       Supplier<GameSnapshot> snapshotSource,
                       StubGuard stubGuard,
                       Consumer<? super GameEvent> eventPublisher,
                       GamevalIndex gamevals) {
        this(rpc, cache, snapshotSource, stubGuard, eventPublisher, gamevals,
                new ActionRefusalFeed());
    }

    /**
     * Full ctor, additionally taking the connection's {@link ActionRefusalFeed}
     * (the event pump's {@code refusals()}):
     * a WorldWalker run listens to it so a walk click the agent refused is
     * re-clicked shorter. The shorter ctors chain to a feed nothing publishes to.
     */
    public GameAPIImpl(RpcClient rpc, NXTCache cache,
                       Supplier<GameSnapshot> snapshotSource,
                       StubGuard stubGuard,
                       Consumer<? super GameEvent> eventPublisher,
                       GamevalIndex gamevals,
                       ActionRefusalFeed refusals) {
        if (stubGuard == null) {
            throw new IllegalArgumentException("stubGuard");
        }
        if (eventPublisher == null) {
            throw new IllegalArgumentException("eventPublisher");
        }
        if (gamevals == null) {
            throw new IllegalArgumentException("gamevals");
        }
        if (refusals == null) {
            throw new IllegalArgumentException("refusals");
        }
        this.refusals = refusals;
        this.rpc = rpc;
        this.keyboard = new KeyboardBinding(rpc);
        this.cache = cache;
        this.worldMaps = new WorldMapElementIndex(new CacheWorldMapSource(cache));
        this.snapshotSource = snapshotSource;
        this.stubGuard = stubGuard;
        this.eventPublisher = eventPublisher;
        this.gamevals = gamevals;
        OwnerTags ownerTags = new OwnerTags(() -> scriptGate, () -> managementCallerTag, HOST_OWNER);
        this.keyHolds = new KeyHoldBinding(rpc, ownerTags, System::nanoTime);
        this.gameUiBinding = new GameUiBinding(rpc, ownerTags, UiEventDispatcher.DEFAULT_CAPACITY);
        this.gameUiFacade = new GameUi(this, gamevals);
    }

    // ---------------------------------------------------------------- Snapshot + entities

    @Override
    public GameSnapshot snapshot() {
        return snapshotSource != null ? snapshotSource.get() : null;
    }

    @Override
    public GamevalIndex gamevals() { return gamevals; }

    @Override
    public SessionPacing sessionPacing() {
        return sessionPacingReader.read();
    }

    private Map<String, Object> callSessionPacing() {
        return rpc.callSync(SessionPacingCodec.METHOD, Map.of());
    }

    @Override
    public Npcs npcs() { return npcsFacade; }

    @Override
    public Players players() { return playersFacade; }

    @Override
    public Backpack backpack() { return backpackFacade; }

    @Override
    public Bank bank() { return bankFacade; }

    @Override
    public InputDialog inputDialog() { return inputDialogFacade; }

    @Override
    public Equipment equipment() { return equipmentFacade; }

    @Override
    public ActionBar actionBar() { return actionBarFacade; }

    @Override
    public Prayers prayers() { return prayersFacade; }

    @Override
    public LocalCombat combat() { return combatFacade; }

    @Override
    public Summoning summoning() { return summoningFacade; }

    @Override
    public LodestoneNetwork lodestones() { return lodestonesFacade; }

    /** One shared instance, so its stub-to-listed quest index is built once. */
    @Override
    public QuestLog quests() { return questsFacade; }

    /** {@code logout {} -> {}}; see {@link #queueEscapeMenu}. */
    @Override
    public boolean logout() {
        return queueEscapeMenu("logout");
    }

    /** {@code exit_to_lobby {} -> {}}; see {@link #queueEscapeMenu}. */
    @Override
    public boolean exitToLobby() {
        return queueEscapeMenu("exit_to_lobby");
    }

    /**
     * Calls one of the agent's Escape-menu leave methods, which reply {@code {}} once the
     * clicks are queued. A refusal ({@code not_in_game}, {@code actions_blocked},
     * {@code logout_ui_not_found}, {@code action_queue_full}) is {@code false} with a WARN
     * naming it; only {@link RpcRemoteException} is caught, so a dead pipe still propagates.
     */
    private boolean queueEscapeMenu(String method) {
        try {
            rpc.callSync(method, Map.of());
            return true;
        } catch (RpcRemoteException e) {
            log.warn("{} refused by the agent: {}", method, e.producerMessage());
            return false;
        }
    }

    @Override
    public SceneObjects objects() { return objectsFacade; }

    @Override
    public GroundItems groundItems() { return groundItemsFacade; }

    @Override
    public Projectiles projectiles() { return projectilesFacade; }

    @Override
    public List<SpotAnimation> querySpotAnims() {
        Map<String, Object> r = rpc.callSync("query_spot_anims", Map.of());
        return getMapList(r, "spot_anims").stream()
                .map(m -> new SpotAnimation(
                        getInt(m, "id"),
                        getInt(m, "tile_x"),
                        getInt(m, "tile_y"),
                        getIntOr(m, "plane", SpotAnimation.UNKNOWN_PLANE)))
                .toList();
    }

    @Override
    public WorldMapElements mapElements() { return mapElementsFacade; }

    @Override
    public Components components() { return componentsFacade; }

    @Override
    public List<WorldMapElement> queryWorldMapElements(Map<String, Object> filter) {
        return worldMaps.query(filter);
    }

    @Override
    public LocalPlayer getLocalPlayer() {
        GameSnapshot snap = snapshot();
        if (snap == null) {
            return null;
        }
        LocalPlayer self = snap.self();
        if (self == null) {
            // Not in-game: no health to read, and no reason to spend a
            // round-trip finding that out.
            return null;
        }
        HealthSample sample = readHealth(snap.serverTick());
        return self.withHealth(sample.current(), sample.max());
    }

    /**
     * Current life points for {@code serverTick}, reusing the cached sample
     * while the tick holds. Degrades to
     * {@link LocalPlayer#HEALTH_UNKNOWN} rather than throwing: health is one
     * field of a record callers mostly want for position and skills, and a
     * transient pipe hiccup should not take {@link #getLocalPlayer()} down
     * with it.
     */
    private HealthSample readHealth(int serverTick) {
        HealthSample cached = health;
        if (cached != null && cached.serverTick() == serverTick) {
            return cached;
        }
        HealthSample sample = fetchHealth(serverTick);
        if (sample.isKnown()) {
            health = sample;
        }
        return sample;
    }

    /**
     * Reads both life-point varps in one batch. Health is known only when the agent reports
     * both varps as present: an absent varp reads 0 on a current agent, and treating that 0
     * as a reading would report a living player at zero life points. A truncated batch is
     * unknown too, rather than shifting one value into the other's slot.
     */
    private HealthSample fetchHealth(int serverTick) {
        VarBatchReply reply;
        try {
            reply = VarBatchReply.parse(rpc.callSync("get_varps",
                    Map.of("ids", List.of(VARP_CURRENT_HEALTH, VARP_MAX_HEALTH))));
        } catch (RuntimeException e) {
            log.debug("Health varp read failed; reporting unknown health", e);
            return HealthSample.unknown(serverTick);
        }
        if (!reply.isPresent(HEALTH_CURRENT_SLOT) || !reply.isPresent(HEALTH_MAX_SLOT)) {
            return HealthSample.unknown(serverTick);
        }
        return new HealthSample(serverTick,
                reply.value(HEALTH_CURRENT_SLOT), reply.value(HEALTH_MAX_SLOT));
    }

    @Override
    public PlayerStat getPlayerStat(int skillId) {
        // Deliberately not via getLocalPlayer(): skills are in the mapping, and
        // this method promises no round-trip.
        GameSnapshot snap = snapshot();
        LocalPlayer self = snap == null ? null : snap.self();
        if (self == null) {
            return null;
        }
        for (Skill s : self.skills()) {
            if (s.typeId() == skillId) {
                return new PlayerStat(s.typeId(), s.actualLevel(), s.boostedLevel(), s.experience());
            }
        }
        return null;
    }

    /**
     * The host resolves its own cache source, so reaching this throw means the
     * open itself failed rather than that nobody passed a flag: either
     * {@code NXTCache.dll} cannot be used, or there is no local game cache (the host
     * never reads the cache over the network). The message says which.
     */
    private NXTCache requireCache() {
        if (cache == null) {
            throw new IllegalStateException(noCacheMessage(NxtCacheLibrary.unusableReason()));
        }
        return cache;
    }

    /** What a lookup says without a cache: the DLL's fault when there is one, else that the cache is missing. */
    static String noCacheMessage(Optional<String> libraryFault) {
        return "Config-type lookup requires NXTCache, and this host failed to open one. "
                + libraryFault.orElse(NO_GAME_CACHE);
    }

    // ---------------------------------------------------------------- System

    @Override
    public boolean ping() {
        Map<String, Object> r = rpc.callSync("rpc.ping", Map.of());
        return getBool(r, "pong");
    }

    @Override
    @SuppressWarnings("unchecked")
    public List<String> listMethods() {
        Object raw = rpc.callSyncRaw("rpc.list_methods", Map.of());
        if (raw instanceof List<?> list) {
            return list.stream().map(Object::toString).toList();
        }
        return List.of();
    }

    @Override
    public int getClientCount() {
        Map<String, Object> r = rpc.callSync("rpc.client_count", Map.of());
        return getInt(r, "count");
    }

    // ---------------------------------------------------------------- Actions

    @Override
    public void queueAction(GameAction action) {
        rpc.callSync("queue_action", Map.of(
                "action_id", action.actionId(),
                "param1", action.param1(),
                "param2", action.param2(),
                "param3", action.param3()
        ));
    }

    @Override
    public int queueActions(List<GameAction> actions) {
        List<Map<String, Object>> actionList = actions.stream()
                .map(a -> Map.<String, Object>of(
                        "action_id", a.actionId(), "param1", a.param1(),
                        "param2", a.param2(), "param3", a.param3()))
                .toList();
        Map<String, Object> r = rpc.callSync("queue_actions", Map.of("actions", actionList));
        return getInt(r, "queued");
    }

    @Override
    public int getActionQueueSize() {
        Map<String, Object> r = rpc.callSync("get_action_queue_size", Map.of());
        return getInt(r, "size");
    }

    @Override
    public void clearActionQueue() {
        rpc.callSync("clear_action_queue", Map.of());
    }

    @Override
    public List<ActionEntry> getActionHistory(int maxResults, int actionIdFilter) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("max_results", maxResults);
        params.put("action_id_filter", actionIdFilter);
        return rpc.callSyncList("get_action_history", params).stream()
                .map(m -> new ActionEntry(
                        getInt(m, "action_id"), getInt(m, "param1"), getInt(m, "param2"), getInt(m, "param3"),
                        getLong(m, "timestamp"), getLong(m, "delta")))
                .toList();
    }

    @Override
    public long getLastActionTime() {
        Map<String, Object> r = rpc.callSync("get_last_action_time", Map.of());
        return getLong(r, "timestamp");
    }

    @Override
    public boolean areActionsBlocked() {
        Map<String, Object> r = rpc.callSync("are_actions_blocked", Map.of());
        return getBool(r, "blocked");
    }

    @Override
    public void setActionsBlocked(boolean blocked) {
        rpc.callSync("set_actions_blocked", Map.of("blocked", blocked));
    }

    // ---------------------------------------------------------------- Script execution

    @Override
    public long getScriptHandle(int scriptId) {
        Map<String, Object> r = rpc.callSync("get_script_handle", Map.of("script_id", scriptId));
        return getLong(r, "handle");
    }

    @Override
    public ScriptResult executeScript(long handle, int[] intArgs, String[] stringArgs, String[] returns) {
        Map<String, Object> params = ClientStateCodec.executeScriptParams(handle, intArgs, stringArgs, returns);
        Map<String, Object> r = rpc.callSync("execute_script", params);
        @SuppressWarnings("unchecked")
        List<Object> returnValues = r.containsKey("returns") ? (List<Object>) r.get("returns") : List.of();
        return new ScriptResult(returnValues);
    }

    @Override
    public void destroyScriptHandle(long handle) {
        rpc.callSync("destroy_script_handle", Map.of("handle", handle));
    }

    @Override
    public void fireComponentTrigger(int interfaceId, int componentId, int subId,
                                     int triggerType, int arg) {
        int wireArg = triggerType == ActionTypes.TRIGGER_TYPE_KEY ? KeyStroke.keyTriggerArg(arg) : arg;
        queueAction(GameAction.componentTrigger(interfaceId, componentId, subId, triggerType, wireArg));
    }

    // ---------------------------------------------------------------- Interface tree walk

    @Override
    public Component getComponent(int interfaceId, int componentId) {
        // Every call reads live state: the RPC handler marshals the component
        // read onto the game thread (where the structures are quiescent) and
        // returns a fresh snapshot. There is no consumer-side cache — the
        // producer no longer publishes per-iface invalidation tokens (v13), so
        // a cache could only ever serve stale geometry/text/visibility.
        return rpcGetComponent(interfaceId, componentId);
    }

    private Component rpcGetComponent(int interfaceId, int componentId) {
        Map<String, Object> r = rpc.callSync("get_component",
                Map.of("iface", interfaceId, "comp", componentId));
        return decodeComponent(r);
    }

    @Override
    public Component findComponentAt(int screenX, int screenY) {
        Map<String, Object> r = rpc.callSync("find_component_at",
                Map.of("screen_x", screenX, "screen_y", screenY));
        return decodeComponent(r);
    }

    @Override
    public List<ComponentTreeNode> getInterfaceTree(int interfaceId, int componentId) {
        Map<String, Object> r = rpc.callSync("get_interface_tree",
                Map.of("iface", interfaceId, "comp", componentId));
        // Nodes are breadth-first; "parent" indexes an earlier slot in this same
        // list. The producer only emits resolved components, so decodeComponent
        // is non-null here — keeping every node preserves parent-index alignment.
        List<Map<String, Object>> rawNodes = getMapList(r, "nodes");
        List<ComponentTreeNode> out = new ArrayList<>(rawNodes.size());
        for (Map<String, Object> node : rawNodes) {
            out.add(new ComponentTreeNode(decodeComponent(node), getInt(node, "parent")));
        }
        return out;
    }

    /** Agent error prefix for a {@code get_player_appearance} call whose argument it rejected. */
    private static final String APPEARANCE_ARGUMENT_ERROR = "get_player_appearance:";

    @Override
    public PlayerAppearance getPlayerAppearance(int serverIndex) {
        Map<String, Object> r;
        try {
            r = rpc.callSync("get_player_appearance", Map.of("serverIndex", serverIndex));
        } catch (RpcRemoteException e) {
            return refusedAppearance(serverIndex, e.producerMessage());
        }
        return decodeAppearance(r);
    }

    /**
     * A refusal envelope becomes a status, except an argument error, which is a caller bug and
     * throws. Only {@link RpcRemoteException} reaches here: a transport failure still propagates.
     */
    private static PlayerAppearance refusedAppearance(int serverIndex, String code) {
        if (code != null && code.startsWith(APPEARANCE_ARGUMENT_ERROR)) {
            throw new IllegalArgumentException(code + " (serverIndex " + serverIndex + ")");
        }
        return PlayerAppearance.refused(AppearanceStatus.fromWireCode(code));
    }

    static PlayerAppearance decodeAppearance(Map<String, Object> r) {
        List<AppearanceSlot> slots = getMapList(r, "slots").stream()
                .map(s -> new AppearanceSlot(getIntOr(s, "kit", AppearanceSlot.NONE),
                        getIntOr(s, "item", AppearanceSlot.NONE)))
                .toList();
        return new PlayerAppearance(AppearanceStatus.OK,
                getIntOr(r, "render_id", PlayerAppearance.UNKNOWN),
                getIntOr(r, "npc_transform_id", PlayerAppearance.UNKNOWN),
                getIntOr(r, "gender", PlayerAppearance.UNKNOWN),
                slots,
                getIntList(r, "colours"));
    }

    private static final String OVERHEAD_TEXT_METHOD = "get_overhead_text";
    private static final String HEADBARS_METHOD = "get_headbars";
    private static final String HINT_ARROWS_METHOD = "query_hint_arrows";
    private static final String TRUNCATED_KEY = "truncated";

    @Override
    public EntityRead<Optional<OverheadText>> getOverheadText(EntityKind kind, int serverIndex) {
        try {
            Map<String, Object> r = rpc.callSync(OVERHEAD_TEXT_METHOD, entityTarget(kind, serverIndex));
            return EntityRead.ok(decodeOverheadText(r), getBool(r, TRUNCATED_KEY));
        } catch (RpcRemoteException e) {
            return EntityRead.refused(refusalStatus(OVERHEAD_TEXT_METHOD, e), Optional.empty(), e.producerMessage());
        }
    }

    @Override
    public EntityRead<List<Headbar>> getHeadbars(EntityKind kind, int serverIndex) {
        try {
            Map<String, Object> r = rpc.callSync(HEADBARS_METHOD, entityTarget(kind, serverIndex));
            List<Headbar> bars = getMapList(r, "headbars").stream().map(GameAPIImpl::decodeHeadbar).toList();
            return EntityRead.ok(bars, getBool(r, TRUNCATED_KEY));
        } catch (RpcRemoteException e) {
            return EntityRead.refused(refusalStatus(HEADBARS_METHOD, e), List.of(), e.producerMessage());
        }
    }

    @Override
    public EntityRead<List<HintArrow>> queryHintArrows() {
        try {
            Map<String, Object> r = rpc.callSync(HINT_ARROWS_METHOD, Map.of());
            List<HintArrow> arrows = getMapList(r, "arrows").stream().map(GameAPIImpl::decodeHintArrow).toList();
            return EntityRead.ok(arrows, getBool(r, TRUNCATED_KEY));
        } catch (RpcRemoteException e) {
            return EntityRead.refused(refusalStatus(HINT_ARROWS_METHOD, e), List.of(), e.producerMessage());
        }
    }

    private static Map<String, Object> entityTarget(EntityKind kind, int serverIndex) {
        return Map.of("targetType", kind.wireName(), "serverIndex", serverIndex);
    }

    /**
     * A refusal envelope becomes a status, except an argument error, which the agent prefixes with
     * the method name and which is a caller bug. Only {@link RpcRemoteException} reaches here: a
     * transport failure still propagates.
     */
    private static EntityReadStatus refusalStatus(String method, RpcRemoteException refusal) {
        String code = refusal.producerMessage();
        if (code != null && code.startsWith(method + ":")) {
            throw new IllegalArgumentException(code, refusal);
        }
        return EntityReadStatus.fromWireCode(code);
    }

    /**
     * The predicate is the {@code text} key being non-nil. {@code MapHelper.getString} reads nil as
     * {@code ""}, so it can only be asked once the key is known to hold a value.
     */
    private static Optional<OverheadText> decodeOverheadText(Map<String, Object> r) {
        if (r.get("text") == null) {
            return Optional.empty();
        }
        return Optional.of(new OverheadText(getString(r, "text"), getLong(r, "expiresInMs")));
    }

    private static Headbar decodeHeadbar(Map<String, Object> m) {
        return new Headbar(
                getIntOr(m, "headbarId", Headbar.NO_TYPE),
                getInt(m, "value"),
                getInt(m, "valueStart"),
                getInt(m, "startCycle"),
                getInt(m, "duration"));
    }

    private static HintArrow decodeHintArrow(Map<String, Object> m) {
        int rawType = getInt(m, "type");
        return new HintArrow(
                HintArrow.Source.fromWireName(getString(m, "source")),
                getIntOr(m, "slot", HintArrow.NO_VALUE),
                HintArrowType.fromWireCode(rawType),
                rawType,
                getIntOr(m, "targetIndex", HintArrow.NO_VALUE),
                getIntOr(m, "plane", HintArrow.NO_VALUE),
                getIntOr(m, "tileX", HintArrow.NO_VALUE),
                getIntOr(m, "tileY", HintArrow.NO_VALUE),
                getInt(m, "rangeTiles"));
    }

    /**
     * Decode one component map — from {@code get_component} or a
     * {@code get_interface_tree} node — into a {@link Component}. Returns
     * {@code null} when the producer signals "not found" via {@code iface == -1}
     * (the single-component path; tree nodes are always resolved).
     */
    private static Component decodeComponent(Map<String, Object> r) {
        int iface = getInt(r, "iface");
        if (iface < 0) {
            return null;
        }
        return new Component(
                iface,
                getInt(r, "comp"),
                getInt(r, "sub"),
                getInt(r, "type"),
                getInt(r, "category"),
                getInt(r, "x"),
                getInt(r, "y"),
                getInt(r, "w"),
                getInt(r, "h"),
                getInt(r, "raw_x"),
                getInt(r, "raw_y"),
                getInt(r, "raw_w"),
                getInt(r, "raw_h"),
                getInt(r, "x_pos_mode"),
                getInt(r, "y_pos_mode"),
                getInt(r, "x_size_mode"),
                getInt(r, "y_size_mode"),
                getInt(r, "abs_screen_pos"),
                getString(r, "text"),
                getInt(r, "hidden"),
                getInt(r, "sprite_id"),
                getInt(r, "item_id"),
                getInt(r, "item_amount"),
                getMapList(r, "triggers").stream()
                        .map(t -> new ComponentTrigger(getInt(t, "type"), getInt(t, "script_id")))
                        .toList(),
                getIntOr(r, "parent_global", Component.NO_PARENT),
                decodeVisibility(r),
                decodeScroll(r));
    }

    /**
     * The v24 visibility keys. An absent key is not read as {@code false}: a pipe attached to an
     * agent that predates them would then report every component off screen, and
     * {@code components().visible()} would match nothing. Absent keys fall back to the only
     * signal such an agent sent, {@code hidden}.
     */
    private static ComponentVisibility decodeVisibility(Map<String, Object> r) {
        if (!r.containsKey("visible") || !r.containsKey("visible_global")) {
            return ComponentVisibility.fromLegacyHidden(getIntOr(r, "hidden", -1));
        }
        return new ComponentVisibility(getBool(r, "visible"), getBool(r, "visible_global"),
                getIntOr(r, "slot_flags", ComponentVisibility.NO_SLOT));
    }

    /** The v24 scroll keys; zeros and not scrollable on a non-layer or an older agent. */
    private static ComponentScroll decodeScroll(Map<String, Object> r) {
        if (!getBool(r, "scrollable")) {
            return ComponentScroll.NONE;
        }
        return new ComponentScroll(true, getInt(r, "scroll_x"), getInt(r, "scroll_y"),
                getInt(r, "scroll_w"), getInt(r, "scroll_h"));
    }

    @Override
    public List<Component> getComponents(List<ComponentRef> refs) {
        if (refs.isEmpty()) {
            return List.of();
        }
        List<List<Integer>> targets = new ArrayList<>(refs.size());
        for (ComponentRef ref : refs) {
            targets.add(List.of(ref.interfaceId(), ref.componentId()));
        }
        Map<String, Object> r = rpc.callSync("get_components", Map.of("targets", targets));
        List<Map<String, Object>> rawNodes = getMapList(r, "components");
        List<Component> out = new ArrayList<>(rawNodes.size());
        for (Map<String, Object> node : rawNodes) {
            out.add(decodeComponent(node));
        }
        return out;
    }

    /**
     * {@code get_component_ops {iface, comp, sub} -> {mask, ops:[{op, name, transmits}]}}. A
     * refusal (an unresolved component, or an agent without the method) is
     * {@link ComponentOps#NONE} so a by-name click reports "not offered" instead of throwing
     * out of a script loop; {@link ComponentOpsRefusals} spends one WARN per reason on it.
     * Only {@link RpcRemoteException} is caught: a dead pipe still propagates.
     */
    @Override
    public ComponentOps getComponentOps(int interfaceId, int componentId, int sub) {
        Map<String, Object> r;
        try {
            r = rpc.callSync("get_component_ops",
                    Map.of("iface", interfaceId, "comp", componentId, "sub", sub));
        } catch (RpcRemoteException e) {
            opsRefusals.report(interfaceId, componentId, sub, e.producerMessage());
            return ComponentOps.NONE;
        }
        return decodeComponentOps(r);
    }

    static ComponentOps decodeComponentOps(Map<String, Object> r) {
        List<Map<String, Object>> rawOps = getMapList(r, "ops");
        List<ComponentOp> ops = new ArrayList<>(rawOps.size());
        for (Map<String, Object> raw : rawOps) {
            ops.add(new ComponentOp(getInt(raw, "op"), getString(raw, "name"), getBool(raw, "transmits")));
        }
        return new ComponentOps(getInt(r, "mask"), ops);
    }

    @Override
    public List<Integer> getStaticChildren(int interfaceId, int componentId) {
        Map<String, Object> r = rpc.callSync("get_static_children",
                Map.of("iface", interfaceId, "comp", componentId));
        return getIntList(r, "children");
    }

    @Override
    public List<Integer> getDynamicChildren(int interfaceId, int componentId) {
        Map<String, Object> r = rpc.callSync("get_dynamic_children",
                Map.of("iface", interfaceId, "comp", componentId));
        return getIntList(r, "children");
    }

    // ---------------------------------------------------------------- Client state (ClientStateAPI)
    // Shapes: NXTLibrary PUBLIC_PROTOCOL 6.2.1, 6.2.2, 6.7; decoded by ClientStateCodec.

    @Override
    public int getCurrentWorld() {
        return ClientStateCodec.decodeCurrentWorld(rpc.callSync(ClientStateCodec.GET_CURRENT_WORLD, Map.of()));
    }

    @Override
    public WorldList getWorldList() {
        return ClientStateCodec.decodeWorldList(rpc.callSync(ClientStateCodec.GET_WORLD_LIST, Map.of()));
    }

    @Override
    public WorldHopRequest requestWorld(int worldId) {
        return ClientStateCodec.decodeSetWorld(
                rpc.callSync(ClientStateCodec.SET_WORLD, ClientStateCodec.setWorldParams(worldId)));
    }

    @Override
    public List<GeOffer> getGeOffers() {
        return ClientStateCodec.decodeGeOffers(
                rpc.callSync(ClientStateCodec.GET_GE_OFFERS, ClientStateCodec.geOffersParams()));
    }

    @Override
    public TargetMode getTargetMode() {
        return ClientStateCodec.decodeTargetMode(rpc.callSync(ClientStateCodec.GET_TARGET_MODE, Map.of()));
    }

    @Override
    public WorldToScreen worldToScreen(List<Coordinate> tiles) {
        return ClientStateCodec.decodeWorldToScreen(
                rpc.callSync(ClientStateCodec.WORLD_TO_SCREEN, ClientStateCodec.worldToScreenParams(tiles)));
    }

    @Override
    public List<ComponentChild> getStaticChildSlots(int interfaceId, int componentId) {
        return ClientStateCodec.decodeChildSlots(rpc.callSync(ClientStateCodec.GET_STATIC_CHILDREN,
                ClientStateCodec.childSlotsParams(interfaceId, componentId)));
    }

    @Override
    public List<ComponentChild> getDynamicChildSlots(int interfaceId, int componentId) {
        return ClientStateCodec.decodeChildSlots(rpc.callSync(ClientStateCodec.GET_DYNAMIC_CHILDREN,
                ClientStateCodec.childSlotsParams(interfaceId, componentId)));
    }

    // ---------------------------------------------------------------- State probes

    @Override
    public int getGameCycle() {
        Map<String, Object> r = rpc.callSync("get_game_cycle", Map.of());
        return getInt(r, "cycle");
    }

    @Override
    public LoginState getLoginState() {
        Map<String, Object> r = rpc.callSync("get_login_state", Map.of());
        return new LoginState(getInt(r, "state"), getInt(r, "login_progress"), getInt(r, "login_status"));
    }

    // ---------------------------------------------------------------- Login / breaks (mutations)

    @Override
    public void setWorld(int worldId) {
        WorldHopRequest request = requestWorld(worldId);
        if (!request.started()) {
            log.warn("set_world({}) refused: {}", worldId,
                    request.reason().isEmpty() ? "no reason (an agent older than the reply)" : request.reason());
        }
    }

    @Override
    public void changeLoginState(int oldState, int newState) {
        Map<String, Object> params = new LinkedHashMap<>();
        if (oldState > 0) params.put("old_state", oldState);
        params.put("new_state", newState);
        rpc.callSync("change_login_state", params);
    }

    @Override
    public void loginToLobby() {
        rpc.callSync("login_to_lobby", Map.of());
    }

    @Override
    public void scheduleBreak(int durationMs) {
        rpc.callSync("schedule_break", Map.of("duration", durationMs));
    }

    @Override
    public void interruptBreak() {
        rpc.callSync("interrupt_break", Map.of());
    }

    @Override
    public boolean getAutoLogin() {
        Map<String, Object> r = rpc.callSync("get_auto_login", Map.of());
        return getBool(r, "enabled");
    }

    @Override
    public void setAutoLogin(boolean enabled) {
        rpc.callSync("set_auto_login", Map.of("enabled", enabled));
    }

    // ---------------------------------------------------------------- Keyboard (KeyboardAPI)

    @Override
    public KeyResult sendKey(int virtualKey) {
        return keyboard.sendKey(virtualKey, 0);
    }

    @Override
    public KeyResult sendKey(int virtualKey, int holdMs) {
        return keyboard.sendKey(virtualKey, holdMs);
    }

    @Override
    public KeyResult holdKey(int virtualKey, int maxHoldMs) {
        return keyHolds.holdKey(virtualKey, maxHoldMs);
    }

    @Override
    public boolean releaseKey() {
        return keyHolds.releaseKey();
    }

    @Override
    public FocusState setFocusMode(FocusMode mode) {
        return keyboard.setFocusMode(mode);
    }

    @Override
    public FocusState focusMode() {
        return keyboard.focusMode();
    }

    // ---------------------------------------------------------------- Walker / pathfinder
    //
    // Every walker/pathfinder method routes through the in-process WorldWalker
    // (worldwalker.dll + baked artifact). The agent has no pathfinder and
    // exposes no walker RPCs — its whole contribution to movement is a single
    // queue_action WALK click per tile, which the WorldWalker executor drives
    // through WorldWalkerCallbackBridge. So the public Navigation /
    // NavigationAPI surface only does useful work when an artifact is loaded.
    //
    // The walk_arrived / walk_cancelled / walk_failed events these methods
    // publish are produced HERE, locally, from the executor's terminal status —
    // the agent never emits those ring event types.

    @Override
    public void walkToAsync(int x, int y) {
        int plane = currentPlane();
        walkWorldPathAsync(x, y, plane, false, null);
    }

    @Override
    public void walkWorldPathAsync(int x, int y, int plane) {
        walkWorldPathAsync(x, y, plane, false, null);
    }

    @Override
    public void walkWorldPathAsync(int x, int y, int plane, boolean exactDestTile, WorldPathConfig config) {
        // The allow* flags reach the run: the route-shaping ones as movement
        // category bits of the planner mask, allowSurge/allowDive through the
        // callback bridge. The cost / iteration / heuristic fields are not
        // applied: the walker routes against a pre-baked graph.
        WorldPathConfig effective = config == null ? WorldPathConfig.DEFAULT : config;
        // Resolve the owner here, on the caller's own thread. The executor runs
        // on a thread of our making and only inherits a copy of the tag, so
        // asking the gate from inside the worker would answer a question about
        // the worker rather than about who asked for the walk.
        String owner = callerOwner();
        WalkLease lease = acquireWalkLease(owner, x, y);
        if (lease == null) {
            return;
        }
        WorldWalker w;
        try {
            w = lazyWorldWalker();
        } catch (RuntimeException | Error e) {
            // Nothing was started, so hand the lease straight back rather than
            // leaving the character unwalkable for the rest of the session.
            releaseWalkLease(lease, WalkState.FAILED);
            throw e;
        }
        WwGoal goal = new WwGoal(x, y, plane, exactDestTile ? 0 : 1);
        Supplier<GameSnapshot> snapSrc = snapshotSource != null ? snapshotSource : () -> null;
        Optional<WalkPathOverlay> built = Optional.empty();
        Thread worker;
        try {
            DisabledMoves moves = walkMoves(effective);
            WalkRouting routing = new WalkRouting(moves, effective.movement(), avoidAreas(effective));
            WalkPathOverlay overlay = newWalkOverlay(w, goal, routing, snapSrc, lease);
            built = Optional.of(overlay);
            worker = newWalkWorker(w, goal, routing,
                    snapSrc, lease, overlay, x, y);
        } catch (RuntimeException | Error e) {
            // Nothing was started: shut the overlay's worker and hand the lease back.
            built.ifPresent(WalkPathOverlay::close);
            releaseWalkLease(lease, WalkState.FAILED);
            throw e;
        }
        // Registered only once nothing between here and the start can throw.
        WalkPathOverlay overlay = built.orElseThrow();
        liveOverlays.add(overlay);
        boolean isStarted = false;
        try {
            isStarted = startWalkWorker(lease, worker);
        } finally {
            if (!isStarted) {
                closeWalkOverlay(overlay);
            }
        }
    }

    /** The walk's executor thread, built but not started; it closes {@code overlay} on exit. */
    private Thread newWalkWorker(WorldWalker w, WwGoal goal, WalkRouting routing,
                                 Supplier<GameSnapshot> snapSrc, WalkLease lease,
                                 WalkPathOverlay overlay, int x, int y) {
        Consumer<? super GameEvent> publisher = eventPublisher;
        DisabledMoves moves = routing.moves();
        WorldWalkerCallbackBridge bridge =
                newWalkBridge(goal, snapSrc, lease, overlay, routing.movement());
        // rule-exception: platform thread rather than virtual — see CLAUDE.md,
        // "Script runner threads are platform threads". This executor is
        // spawned from a script's own thread and inherits its gate tag, which
        // is what keeps its RPC calls attributable to the script that started
        // it.
        return Thread.ofPlatform()
                .name("ww-executor-" + System.nanoTime())
                .daemon(true)
                .unstarted(() -> runWalkThenCloseOverlay(
                        () -> runWalk(() -> runHearingRefusals(bridge,
                                        () -> w.runExecutor(goal, bridge, moves, routing.avoid())),
                                moves, lease, publisher, x, y),
                        overlay));
    }

    /**
     * What a walk's executor is allowed to use: the planner mask, and the movement
     * options the callback bridge applies itself (Surge, Dive).
     */
    private record WalkRouting(DisabledMoves moves, MovementOptions movement, List<WwArea> avoid) { }

    /**
     * {@code config}'s avoid areas as the walker takes them. Package-private so the mapping
     * is testable without the native library.
     */
    static List<WwArea> avoidAreas(WorldPathConfig config) {
        List<WwArea> out = new ArrayList<>(config.avoidAreas().size());
        for (RectangularArea a : config.avoidAreas()) {
            out.add(new WwArea(a.plane(), a.minX(), a.minY(), a.maxX(), a.maxY()));
        }
        return out;
    }

    /**
     * The executor's callbacks, reporting progress to the log and to {@code overlay},
     * firing movement abilities only as far as {@code movement} allows.
     */
    private WorldWalkerCallbackBridge newWalkBridge(WwGoal goal, Supplier<GameSnapshot> snapSrc,
                                                    WalkLease lease, WalkPathOverlay overlay,
                                                    MovementOptions movement) {
        Consumer<WwEvent> events = e -> {
            log.info("ww-event: {}", e);
            overlay.onEvent(e);
        };
        return new WorldWalkerCallbackBridge(this, snapSrc, lease.cancel(), events, goal,
                WorldWalkerCallbackBridge.REQUIREMENT_VARPS,
                WorldWalkerCallbackBridge.Pacing.system(), overlay::onClick, movement);
    }

    /**
     * Runs {@code executor} with {@code bridge} hearing every action the agent refuses meanwhile.
     * Called inside {@link #runWalk}, so a failure here also hands the lease back.
     */
    private WwStatus runHearingRefusals(WorldWalkerCallbackBridge bridge, Supplier<WwStatus> executor) {
        try (ActionRefusalFeed.Subscription _ = refusals.subscribe(bridge::onActionRefused)) {
            return executor.get();
        }
    }

    /** Runs {@code walk}, and closes {@code overlay} however it ends: the lease is gone. */
    private void runWalkThenCloseOverlay(Runnable walk, WalkPathOverlay overlay) {
        try {
            walk.run();
        } finally {
            closeWalkOverlay(overlay);
        }
    }

    /**
     * Switches the WorldWalker path overlay on or off for every walk on this
     * connection, including one already running: on draws its route at once,
     * off clears whatever is drawn. Set by the host from its
     * {@code overlay.drawWalkerPath} setting; off until then.
     */
    public void setDrawWalkerPath(boolean isOn) {
        isDrawingWalkerPath = isOn;
        liveOverlays.forEach(WalkPathOverlay::refresh);
    }

    /**
     * Switches free-to-play routing on or off for walks and path queries on this
     * connection. On, a walk started while the snapshot reads the account as not
     * a member plans as free-to-play ({@link DisabledMoves#FREE_TO_PLAY}); a
     * member account is never restricted. Read once at walk start, so a walk
     * already running keeps the routing it started with. Set by the host from its
     * {@code walking.freeToPlay} setting; off until then.
     */
    public void setRestrictFreeToPlay(boolean isOn) {
        isRestrictingFreeToPlay = isOn;
    }

    /**
     * The planner mask for a query starting now: the free-to-play bit only when
     * the setting is on and the account reads as not a member. Package-private so
     * the rule is testable without the native library.
     */
    DisabledMoves walkMoves() {
        return walkMoves(WorldPathConfig.DEFAULT);
    }

    /**
     * The planner mask for a walk starting now under {@code config}: the movement
     * category bits of every {@code allow*} flag it turns off, plus the free-to-play
     * bit under the same rule as {@link #walkMoves()}. Package-private so the
     * composition is testable without the native library.
     */
    DisabledMoves walkMoves(WorldPathConfig config) {
        return DisabledMoves.forWalk(isRestrictingFreeToPlay, currentLocalPlayer())
                .with(DisabledMoves.forConfig(config));
    }

    /**
     * The path overlay for one walk. Built for every walk, whatever the setting
     * says, so that turning the setting on mid-walk draws the walk in progress;
     * while it is off the overlay only records progress.
     *
     * <p>The plan comes from a second query, because the executor never returns
     * its own. A second bridge serves as that query's input reader: it is used
     * only for {@code readCapability} and {@code readInstance}, so the overlay
     * plans with exactly the capability snapshot (skills plus requirement varps)
     * and instance grid the executor plans with, rather than {@code null}
     * capabilities, which would admit every gated transition. Its event sink is a
     * no-op and none of its clicking methods is ever called.</p>
     *
     * <p>The worker thread does not inherit the starting script's gate tag, so
     * the overlay's draw calls are the host's: a script revoked mid-walk must not
     * strand its walk's path on screen because the clear was refused.</p>
     *
     * <p>Not registered in {@link #liveOverlays} here; the caller registers it
     * once the walk's executor thread exists.</p>
     */
    private WalkPathOverlay newWalkOverlay(WorldWalker w, WwGoal goal, WalkRouting routing,
                                           Supplier<GameSnapshot> snapSrc, WalkLease lease) {
        WorldWalkerCallbackBridge inputs = new WorldWalkerCallbackBridge(
                this, snapSrc, lease.cancel(), e -> { }, goal);
        return new WalkPathOverlay(
                new WalkPathLayout(lease.seq()),
                start -> w.query(start, goal, inputs.readCapability(), inputs.readInstance(),
                        routing.moves(), routing.avoid()),
                new WalkPathOverlay.DrawSink(drawFacade),
                this::currentTile,
                () -> isDrawingWalkerPath,
                newOverlayWorker(lease.seq()),
                WalkPathLayout.TTL_MS / 2);
    }

    /**
     * The overlay's single worker thread.
     *
     * <p>rule-exception: platform thread rather than virtual - see CLAUDE.md,
     * "Script runner threads are platform threads". The worker makes the
     * planner's Panama downcall, which pins a virtual thread's carrier for the
     * length of a route search. It does not inherit the script's gate tag (see
     * {@link #newWalkOverlay}), and delayed keep-alive redraws are dropped at
     * shutdown so a closed walk's worker exits at once.</p>
     */
    private static ScheduledExecutorService newOverlayWorker(long walkSeq) {
        ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1, Thread.ofPlatform()
                .name("ww-overlay-" + walkSeq)
                .daemon(true)
                .inheritInheritableThreadLocals(false)
                .factory());
        worker.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        worker.setRemoveOnCancelPolicy(true);
        return worker;
    }

    private void closeWalkOverlay(WalkPathOverlay overlay) {
        liveOverlays.remove(overlay);
        overlay.close();
    }

    private Optional<WwTile> currentTile() {
        LocalPlayer lp = currentLocalPlayer();
        return lp == null
                ? Optional.empty()
                : Optional.of(new WwTile(lp.tileX(), lp.tileY(), lp.plane()));
    }

    /**
     * Attaches {@code worker} to {@code lease} and starts it — unless the lease
     * was cancelled while the caller was still getting ready.
     *
     * <p>Handing the character over takes two steps that cannot be collapsed
     * into one. The lease goes up as soon as the contention is decided, but the
     * worker cannot exist until the pathfinder is open, and on the first walk of
     * a session that means mapping the artifact and building a search-context
     * pool. A cancel arriving in that gap finds no executor to wait for and
     * withdraws the lease, so the executor must then never start.</p>
     *
     * <p>The two sides therefore take turns on the lease's monitor. This method
     * reads the flag, starts the worker and attaches it under the monitor; a
     * canceller sets the flag and then reads the worker under it. So a canceller
     * either finds no worker, and none will ever start, or finds one that is
     * already running and can be waited for.</p>
     *
     * <p>Package-private so the race is testable without the native library.</p>
     *
     * @return {@code true} if the worker was started
     */
    boolean startWalkWorker(WalkLease lease, Thread worker) {
        synchronized (lease) {
            if (lease.cancel().get()) {
                // The canceller owns the teardown from here: it withdraws the lease
                // and records the outcome. All that is left is not to start.
                log.debug("Walk for {} was cancelled before its executor started", lease.owner());
                return false;
            }
            try {
                worker.start();
            } catch (RuntimeException | Error e) {
                releaseWalkLease(lease, WalkState.FAILED);
                throw e;
            }
            lease.worker().set(worker);
            return true;
        }
    }

    /**
     * Takes the connection's movement lease for {@code owner}, or refuses.
     *
     * <p>Re-targeting your own walk is normal and stays legal: an owner
     * preempting itself cancels and joins its own executor first. A host
     * caller may take the lease from anyone, and so may anyone when the
     * incumbent has been revoked — a revoked script can no longer cancel its own
     * walk, so without that branch one whose executor never started would leave
     * the character unwalkable for the rest of the session.</p>
     *
     * <p>Taking over still means waiting for the incumbent's executor to end.
     * One that has not within a single bounded wait keeps the lease, and the
     * request is refused: it can still queue actions, and two executors must
     * never drive one character.</p>
     *
     * <p>Everyone else is refused. The incumbent is left running and no thread
     * is started; the refusal is recorded against the caller so its own
     * {@link #getWalkStatus()} reports it.</p>
     *
     * <p>Deliberately runs before {@link #lazyWorldWalker()}: the whole
     * contention decision is made here, with no native library involved, which
     * is both cheaper on the refusal path and what makes the contract testable
     * headlessly. Package-private for that test.</p>
     *
     * @return the acquired lease, or {@code null} if the request was refused
     */
    WalkLease acquireWalkLease(String owner, int x, int y) {
        for (int attempt = 0; attempt < LEASE_ACQUIRE_ATTEMPTS; attempt++) {
            WalkLease incumbent = activeWalk.get();
            if (incumbent == null) {
                WalkLease lease = WalkLease.forOwner(owner, walkSeq.incrementAndGet(), x, y);
                if (activeWalk.compareAndSet(null, lease)) {
                    return lease;
                }
                continue;
            }
            if (!mayTakeWalk(incumbent, owner)) {
                log.warn("Refusing walk to ({},{}) for {}: {} is already walking"
                                + " this character to ({},{})",
                        x, y, owner, incumbent.owner(), incumbent.targetX(), incumbent.targetY());
                return refuseWalk(owner, x, y);
            }
            if (!cancelAndRelease(incumbent)) {
                log.warn("Refusing walk to ({},{}) for {}: the cancelled walk of {} to ({},{})"
                                + " has not stopped yet",
                        x, y, owner, incumbent.owner(), incumbent.targetX(), incumbent.targetY());
                return refuseWalk(owner, x, y);
            }
        }
        log.warn("Refusing walk to ({},{}) for {}: the movement lease changed hands"
                        + " {} times while acquiring it",
                x, y, owner, LEASE_ACQUIRE_ATTEMPTS);
        return refuseWalk(owner, x, y);
    }

    /**
     * Records a refusal against {@code owner} and bumps its refusal count;
     * always returns {@code null}.
     *
     * <p>The count is the edge a caller watches, and the recorded outcome is
     * the level {@code getWalkStatus} reports. Both are written here so the two
     * can never disagree about whether a refusal happened.</p>
     */
    private WalkLease refuseWalk(String owner, int x, int y) {
        recordOutcome(owner, new WalkOutcome(WalkState.REFUSED_BUSY, x, y, walkSeq.incrementAndGet()));
        walkRefusals.computeIfAbsent(owner, k -> new AtomicLong()).incrementAndGet();
        return null;
    }

    @Override
    public long walkRefusalCount() {
        AtomicLong refusals = walkRefusals.get(callerOwner());
        return refusals == null ? 0L : refusals.get();
    }

    void runWalk(Supplier<WwStatus> executor, DisabledMoves moves, WalkLease lease,
                 Consumer<? super GameEvent> publisher, int x, int y) {
        WwStatus status = WwStatus.FAILED;
        try {
            // With no player the executor's position callback can only answer (0,0,0), and it
            // would plan from that tile. Fail the walk through the usual terminal path instead.
            if (currentLocalPlayer() == null) {
                log.warn("WorldWalker walk to ({},{}) not started: no local player", x, y);
                return;
            }
            if (moves.isFreeToPlay()) {
                log.info("WorldWalker walk to ({},{}) is planned as free-to-play", x, y);
            }
            if (moves.hasCategories()) {
                log.debug("WorldWalker walk to ({},{}): disabledMoves=0x{}",
                        x, y, Integer.toHexString(moves.mask()));
            }
            WwStatus reported = executor.get();
            log.info("WorldWalker walk to ({},{}) finished: {}", x, y, reported);
            // A cancelled executor has its clicks withheld, so it can give up on a step before it
            // next looks at the flag. That is still the cancel, not a walk that failed.
            boolean isCutShort = lease.cancel().get() && reported != WwStatus.ARRIVED;
            status = isCutShort ? WwStatus.CANCELLED : reported;
        } catch (Throwable t) {
            log.warn("WorldWalker executor threw", t);
        } finally {
            // Nothing below touches the character. This is also what withdraws the lease of a
            // walk whose canceller stopped waiting for it.
            WalkState ending = terminalState(status);
            releaseWalkLease(lease, ending);
            publisher.accept(terminalEvent(ending, x, y));
        }
    }

    /** The one reading of an executor's status; whatever reports a walk's ending starts from it. */
    private static WalkState terminalState(WwStatus status) {
        return switch (status) {
            case ARRIVED   -> WalkState.ARRIVED;
            case CANCELLED -> WalkState.CANCELLED;
            default        -> WalkState.FAILED;
        };
    }

    private static GameEvent terminalEvent(WalkState ending, int x, int y) {
        return switch (ending) {
            case ARRIVED   -> new WalkArrivedEvent(x, y);
            case CANCELLED -> new WalkCancelledEvent(x, y);
            default        -> new WalkFailedEvent(x, y);
        };
    }

    @Override
    public void walkCancel() {
        WalkLease lease = activeWalk.get();
        if (lease == null) {
            return;
        }
        if (!callerOwnsWalk(lease, callerOwner())) {
            log.debug("walkCancel ignored: the in-flight walk belongs to {}", lease.owner());
            return;
        }
        cancelAndRelease(lease);
    }

    /**
     * The lease owner for the calling thread.
     *
     * <p>A thread with no script tag is the host, and the host has authority
     * over every script's walk. Management-script threads are deliberately
     * untagged — a management script is cross-client by design, so there is no
     * per-connection gate to tag it with — which means orchestrator code walks
     * with host authority on every client it drives. That is intended: an
     * orchestrator that cannot move a character it is managing would be unable
     * to do its job.</p>
     *
     * <p>With no gate wired at all (tests) every caller is the host, which
     * preserves the pre-existing "every caller owns every walk" behaviour.</p>
     *
     * <p>Package-private so the lease test can pair it with
     * {@link #acquireWalkLease} exactly as the production path does.</p>
     */
    String callerOwner() {
        ScriptGate gate = this.scriptGate;
        String caller = gate != null ? gate.current() : null;
        return caller != null ? caller : HOST_OWNER;
    }

    /**
     * Whether {@code owner} may cancel {@code lease}: its own walk, or any walk
     * if it has host authority.
     */
    private boolean callerOwnsWalk(WalkLease lease, String owner) {
        return HOST_OWNER.equals(owner) || owner.equals(lease.owner());
    }

    /** Whether {@code owner} may take the lease away from {@code incumbent}. */
    private boolean mayTakeWalk(WalkLease incumbent, String owner) {
        if (callerOwnsWalk(incumbent, owner)) {
            return true;
        }
        ScriptGate gate = this.scriptGate;
        return gate != null && gate.isRevoked(incumbent.owner());
    }

    @Override
    public WalkStatus getWalkStatus() {
        String owner = callerOwner();
        WalkLease lease = activeWalk.get();
        boolean ready = worldWalker != null;
        if (lease != null && callerOwnsWalk(lease, owner)) {
            return walkStatus(WalkState.WALKING, lease.targetX(), lease.targetY(), ready);
        }
        WalkOutcome outcome = lastOutcome.getOrDefault(owner, WalkOutcome.NONE);
        return walkStatus(outcome.state(), outcome.targetX(), outcome.targetY(), ready);
    }

    private static WalkStatus walkStatus(WalkState state, int targetX, int targetY, boolean ready) {
        return new WalkStatus(
                state.wireName(),
                targetX, targetY,
                0, 0, 0, 0,
                state == WalkState.WALKING, state.isDone(), ready);
    }

    @Override
    public boolean isReachable(int x, int y) {
        return isReachable(x, y, 0);
    }

    @Override
    public boolean isReachable(int x, int y, int maxIterations) {
        if (maxIterations > 0) {
            log.debug("isReachable: maxIterations ignored — WorldWalker HPA* doesn't expose an iteration cap");
        }
        LocalPlayer lp = currentLocalPlayer();
        if (lp == null) {
            return false;
        }
        WwTile start = new WwTile(lp.tileX(), lp.tileY(), lp.plane());
        WwGoal goal = new WwGoal(x, y, lp.plane(), 0);
        try {
            DisabledMoves moves = DisabledMoves.forWalk(isRestrictingFreeToPlay, lp);
            return lazyWorldWalker().query(start, goal, null, currentInstance(), moves) != null;
        } catch (RuntimeException e) {
            log.debug("isReachable query failed: {}", e.toString());
            return false;
        }
    }

    @Override
    public PathResult findPath(int toX, int toY) {
        LocalPlayer lp = currentLocalPlayer();
        if (lp == null) {
            return notFoundPath();
        }
        return runQuery(lp.tileX(), lp.tileY(), toX, toY, lp.plane());
    }

    @Override
    public PathResult findPath(int fromX, int fromY, int toX, int toY) {
        return runQuery(fromX, fromY, toX, toY, currentPlane());
    }

    @Override
    public PathResult findWorldPath(int toX, int toY) {
        return findPath(toX, toY);
    }

    @Override
    public PathResult findWorldPath(int fromX, int fromY, int toX, int toY) {
        return findPath(fromX, fromY, toX, toY);
    }

    @Override
    public PathResult findWorldPath(int fromX, int fromY, int toX, int toY, int plane,
                                    WorldPathConfig config) {
        WorldPathConfig effective = config == null ? WorldPathConfig.DEFAULT : config;
        WwTile start = new WwTile(fromX, fromY, plane);
        WwGoal goal = new WwGoal(toX, toY, plane, 0);
        List<WwArea> avoid = avoidAreas(effective);
        try {
            return toPathResult(lazyWorldWalker().query(start, goal, null, currentInstance(),
                    walkMoves(effective), avoid));
        } catch (IllegalStateException e) {
            // A library too old for avoid areas: refusing loudly is the contract, since a
            // "not found" here would read as "no route avoids them".
            throw e;
        } catch (RuntimeException e) {
            log.debug("findWorldPath query failed: {}", e.toString());
            return notFoundPath();
        }
    }

    private PathResult runQuery(int fromX, int fromY, int toX, int toY, int plane) {
        WwTile start = new WwTile(fromX, fromY, plane);
        WwGoal goal = new WwGoal(toX, toY, plane, 0);
        try {
            return toPathResult(lazyWorldWalker().query(start, goal, null, currentInstance(), walkMoves()));
        } catch (RuntimeException e) {
            log.debug("findPath query failed: {}", e.toString());
            return notFoundPath();
        }
    }

    /** {@code result} as the api shape, links included; not found for {@code null}. */
    static PathResult toPathResult(WwPathResult result) {
        if (result == null) {
            return notFoundPath();
        }
        List<int[]> tiles = new ArrayList<>(result.steps().size());
        for (WwStep step : result.steps()) {
            tiles.add(new int[]{step.targetX(), step.targetY()});
        }
        return new PathResult(true, tiles.size(), tiles, result.links(), result.linksResolved());
    }

    private static PathResult notFoundPath() {
        return new PathResult(false, 0, List.of());
    }

    /**
     * The current scene's dynamic-region grid for a one-shot query, or
     * {@code null} in an ordinary scene.
     *
     * <p>Uses {@code copyOfStable} for the same reason the executor's per-plan
     * pull does. An earlier version skipped it on the theory that a torn read
     * here only costs a wrong answer to one reachability question — but
     * {@code findPath} hands its step list straight back to callers, so a script
     * that walks those tiles turns a torn read into exactly the mis-walked route
     * the stable copy exists to prevent. The copy costs microseconds against a
     * graph search.</p>
     *
     * <p>Empty means the grid tore on every attempt; it explicitly does not mean
     * "static", so the query is answered as unreachable rather than being
     * silently planned against the overworld collision that shares this
     * instance's coordinates.</p>
     */
    private DynamicRegion currentInstance() {
        GameSnapshot snap = snapshot();
        if (snap == null) {
            return null;
        }
        DynamicRegion region = snap.dynamicRegion();
        if (region == null || !region.isInstance()) {
            return null;
        }
        if (region.isTruncated()) {
            log.warn("query in an instance whose {}x{} chunk grid the producer dropped"
                            + " (needed {} descriptors); answering unreachable",
                    region.gridW(), region.gridH(), region.requiredChunks());
            throw new WorldWalkerException("dynamic-region grid was truncated by the producer");
        }
        return DynamicRegion.copyOfStable(snap).orElseThrow(() ->
                new WorldWalkerException("dynamic-region grid tore on all "
                        + DynamicRegion.STABLE_COPY_ATTEMPTS + " copy attempts"));
    }

    @Override
    public int getRegionCacheSize() {
        return 0;
    }

    @Override
    public void clearRegionCache() {
        // WorldWalker's artifact is a single memory-mapped file with no
        // per-region eviction; nothing to clear.
    }

    // ---------------------------------------------------------------- WorldWalker lifecycle

    private WorldWalker lazyWorldWalker() {
        WorldWalker w = worldWalker;
        if (w != null) {
            return w;
        }
        synchronized (worldWalkerLock) {
            if (worldWalker != null) {
                return worldWalker;
            }
            Path artifact = NativeCache.locateWorldWalkerArtifact()
                    .orElseThrow(() -> new IllegalStateException(
                            "WorldWalker artifact not found — set "
                                    + "-Dworldwalker.artifact=<path> or place "
                                    + NativeCache.WORLDWALKER_ARTIFACT_NAME
                                    + " under ~/.botwithus/native/"));
            try {
                worldWalker = WorldWalker.open(artifact, Runtime.getRuntime().availableProcessors());
            } catch (IOException e) {
                throw new IllegalStateException("WorldWalker artifact open failed: " + artifact, e);
            } catch (WorldWalkerException e) {
                throw new IllegalStateException("WorldWalker context pool failed", e);
            }
            return worldWalker;
        }
    }

    /**
     * Cancel a lease, wait briefly for its executor to end, and hand the lease
     * back only if it did.
     *
     * <p>Cancel <em>and</em> join. The flag alone only asks the executor to
     * stop at its next poll, and it can be parked in an in-flight RPC for
     * seconds. Since this is what a stopping script reaches through
     * {@code Navigation.cleanup}, it should not return before the executor has
     * quiesced if it can help it.</p>
     *
     * <p>When the wait runs out or is interrupted, the executor may still act,
     * so the character stays taken. The walk is recorded as cancelled and
     * {@link #runWalk} withdraws the lease as the executor ends. An executor
     * that never started has nobody else to withdraw its lease, so that is done
     * here; {@link #startWalkWorker} then guarantees it never starts.</p>
     *
     * @return {@code true} once {@code lease} no longer holds the character
     */
    private boolean cancelAndRelease(WalkLease lease) {
        lease.cancel().set(true);
        Thread worker;
        synchronized (lease) {
            worker = lease.worker().get();
        }
        if (worker == null || awaitWalkWorker(worker)) {
            releaseWalkLease(lease, WalkState.CANCELLED);
        } else {
            recordOutcome(lease, WalkState.CANCELLED);
        }
        // Not the wait's answer: a worker still telling its listeners has already let go.
        return activeWalk.get() != lease;
    }

    /** Waits a bounded time for {@code worker}, already started, to end; true if it has. */
    private static boolean awaitWalkWorker(Thread worker) {
        if (worker != Thread.currentThread()) {
            try {
                worker.join(WALK_JOIN_TIMEOUT_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        return !worker.isAlive();
    }

    /**
     * Hand {@code lease} back: publish its owner's outcome first, then withdraw
     * the lease.
     *
     * <p>The order is the point. {@link #getWalkStatus()} reads the active
     * lease and the recorded outcome as two separate reads, so withdrawing
     * first leaves a hole in which a poll sees neither — a walk that has both
     * ended and never started, which reads back as {@code idle}. A
     * {@code while (!getWalkStatus().isDone())} spins an extra round on that,
     * and a {@code if (!isWalking()) restart()} re-issues the walk. Publishing
     * first closes it: a caller that sees the lease gone is guaranteed by the
     * release's own ordering to see the outcome that went with it.</p>
     *
     * <p>Publishing unconditionally is what makes that safe to do before the
     * hand-back, and it is also what opens a stale-stamp risk: a report can
     * arrive <em>after</em> that of a newer request.
     * {@link #recordOutcome} settles that by sequence rather than by arrival
     * order, so the late report loses.</p>
     *
     * <p>Package-private: this is what the executor calls on its way out, and
     * the late-report ordering is testable here without one.</p>
     */
    void releaseWalkLease(WalkLease lease, WalkState outcome) {
        recordOutcome(lease, outcome);
        activeWalk.compareAndSet(lease, null);
    }

    /** Records {@code outcome} as what became of the walk {@code lease} was taken for. */
    private void recordOutcome(WalkLease lease, WalkState outcome) {
        recordOutcome(lease.owner(),
                new WalkOutcome(outcome, lease.targetX(), lease.targetY(), lease.seq()));
    }

    /**
     * Record {@code candidate} as {@code owner}'s outcome, keeping whichever
     * record describes the <em>newer</em> request rather than whichever is
     * written last — and, for two reports of the <em>same</em> request, the
     * first one rather than the last.
     *
     * <p>Both halves matter, and they close different holes. Ranking by
     * sequence stops a walk that ends late from stamping over a newer request,
     * such as one refused while it was still stopping. Letting the first writer
     * win a tie stops it from stamping over <em>its own</em> cancellation: when
     * a cancel's join times out, the cancel records {@code cancelled}, and the
     * executor reports its own terminal status seconds later carrying the
     * identical sequence. Whoever gave up on it already said what happened;
     * the straggler does not get to revise it to {@code arrived}.</p>
     *
     * @see #releaseWalkLease
     */
    private void recordOutcome(String owner, WalkOutcome candidate) {
        lastOutcome.merge(owner, candidate,
                (existing, fresh) -> fresh.seq() > existing.seq() ? fresh : existing);
    }

    /**
     * Release the WorldWalker handle. Idempotent; called from the CLI / app
     * shutdown hook. Cancels any in-flight walk first and drops every owner's
     * recorded outcome, so a reconnect starts from a clean slate. A walk that
     * has not stopped by then keeps its lease until it does; closing the
     * WorldWalker handle waits for its native call.
     *
     * <p>The refusal counters are the one thing that deliberately survives —
     * see {@link #walkRefusals} for why resetting them is worse than letting
     * them run on.</p>
     */
    public void closeWorldWalker() {
        WalkLease lease = activeWalk.get();
        if (lease != null) {
            // cancelAndRelease withdraws exactly this lease, once its executor has
            // ended. Forcing the slot to null afterwards would silently discard a
            // live one, orphaning an executor nobody has cancelled.
            cancelAndRelease(lease);
        }
        lastOutcome.clear();
        synchronized (worldWalkerLock) {
            WorldWalker w = worldWalker;
            worldWalker = null;
            if (w != null) {
                w.close();
            }
        }
    }

    private int currentPlane() {
        LocalPlayer lp = currentLocalPlayer();
        return lp != null ? lp.plane() : 0;
    }

    private LocalPlayer currentLocalPlayer() {
        if (snapshotSource == null) {
            return null;
        }
        GameSnapshot snap = snapshotSource.get();
        return snap == null ? null : snap.self();
    }

    // ---------------------------------------------------------------- Config-type lookups (NXTCache-backed)
    //
    // Each lookup goes through the embedded NXTCache.dll (the local sqlite
    // cache only) instead of round-tripping over the pipe. The producer-side
    // get_*_type RPC handlers were removed alongside the nav graph CRUD —
    // these methods are the sole config-type entry point now.

    @Override
    public ItemType getItemType(int id) {
        return requireCache().getItem(id);
    }

    @Override
    public NpcType getNpcType(int id) {
        return requireCache().getNpc(id);
    }

    @Override
    public LocationType getLocationType(int id) {
        return requireCache().getLocation(id);
    }

    @Override
    public EnumType getEnumType(int id) {
        return requireCache().getEnum(id);
    }

    @Override
    public StructType getStructType(int id) {
        return requireCache().getStruct(id);
    }

    @Override
    public SequenceType getSequenceType(int id) {
        return requireCache().getSequence(id);
    }

    @Override
    public QuestType getQuestType(int id) {
        return requireCache().getQuest(id);
    }

    // ---------------------------------------------------------------- Game variables (varp / varc / varbit)
    //
    // Varps go through VarpReader, which composes the agent's per-id state with the
    // cache's varp definitions (see its javadoc for predicate and message). Every
    // varp and varbit accessor, scalar or batch, uses the batch RPC: it is the one
    // that carries per-id state, and one path means the int and read* forms agree.
    // Varc reads stay raw: the agent reports no state for client variables.

    @Override
    public int getVarp(int varId) {
        return readVarp(varId).value();
    }

    @Override
    public long getVarpLong(int varId) {
        return readVarp(varId).value64();
    }

    @Override
    public VarpRead readVarp(int varId) {
        return readVarps(List.of(varId)).getFirst();
    }

    @Override
    public List<VarpRead> readVarps(List<Integer> varIds) {
        return varps().readVarps(varIds);
    }

    @Override
    public List<Integer> getVarps(List<Integer> varIds) {
        return readVarps(varIds).stream().map(VarpRead::value).toList();
    }

    @Override
    public int getVarbit(int varbitId) {
        return readVarbit(varbitId).value();
    }

    @Override
    public VarbitRead readVarbit(int varbitId) {
        return readVarbits(List.of(varbitId)).getFirst();
    }

    @Override
    public List<VarbitRead> readVarbits(List<Integer> varbitIds) {
        return varps().readVarbits(varbitIds);
    }

    @Override
    public List<VarbitValue> queryVarbits(List<Integer> varbitIds) {
        return readVarbits(varbitIds).stream()
                .map(r -> new VarbitValue(r.id(), r.value()))
                .toList();
    }

    /** Built per call: it captures this instance's overridable lookups. */
    private VarpReader varps() {
        return new VarpReader(rpc::callSync, this::getVarbitType, this::getVarpCacheInfo);
    }

    /**
     * Resolves a varbit's type config from the cache.
     *
     * <p>Package-private and overridable rather than inlined, so the decode
     * contract can be covered headlessly: {@link NXTCache} is a final class whose
     * static initialiser loads a native library through Panama, so a unit test
     * can neither construct nor mock one. See {@code GameAPIImplVarbitTest}.</p>
     */
    VarbitType getVarbitType(int varbitId) {
        return requireCache().getVarbit(varbitId);
    }

    /**
     * What the cache knows about a varp: exists with a default, no such varp, or
     * unknown. Overridable for the same reason as {@link #getVarbitType}. A host with no
     * cache answers "unknown", so varp reads still work, with defaults unverified.
     */
    VarpCacheInfo getVarpCacheInfo(int varId) {
        return cache == null ? new VarpCacheInfo.Unknown() : cache.varpInfo(varId);
    }

    @Override
    public int getVarcInt(int varcId) {
        Map<String, Object> r = rpc.callSync("get_varc_int", Map.of("var_id", varcId));
        return getInt(r, "value");
    }

    @Override
    public String getVarcString(int varcId) {
        Map<String, Object> r = rpc.callSync("get_varc_string", Map.of("var_id", varcId));
        return getString(r, "value");
    }

    @Override
    public List<Integer> getVarcInts(List<Integer> varcIds) {
        if (varcIds.isEmpty()) {
            return List.of();
        }
        return VarBatchReply.parse(rpc.callSync("get_varcs_int", Map.of("ids", varcIds))).values();
    }

    @Override
    public List<String> getVarcStrings(List<Integer> varcIds) {
        if (varcIds.isEmpty()) {
            return List.of();
        }
        Map<String, Object> r = rpc.callSync("get_varcs_string", Map.of("ids", varcIds));
        return getStringList(r, "values");
    }

    // ---------------------------------------------------------------- Obj vars

    @Override
    public Map<Integer, Map<Integer, Integer>> getObjVars(int invId) {
        Map<String, Object> r = rpc.callSync("get_obj_vars", Map.of("inv_id", invId));
        return parseObjVarSlots(r);
    }

    @Override
    public Map<Integer, Integer> getObjVars(int invId, int slot) {
        Map<String, Object> r = rpc.callSync("get_obj_vars",
                Map.of("inv_id", invId, "slot", slot));
        return parseObjVarSlots(r).getOrDefault(slot, Map.of());
    }

    // Decodes { slots:[ { slot, vars:[ { id, value } ] } ] } into
    // slot -> (varId -> value). Insertion-ordered for stable iteration.
    private static Map<Integer, Map<Integer, Integer>> parseObjVarSlots(Map<String, Object> r) {
        List<Map<String, Object>> slots = getMapList(r, "slots");
        Map<Integer, Map<Integer, Integer>> out = new LinkedHashMap<>(slots.size());
        for (Map<String, Object> s : slots) {
            List<Map<String, Object>> vars = getMapList(s, "vars");
            Map<Integer, Integer> byId = new LinkedHashMap<>(vars.size());
            for (Map<String, Object> v : vars) {
                byId.put(getInt(v, "id"), getInt(v, "value"));
            }
            out.put(getInt(s, "slot"), byId);
        }
        return out;
    }


    // ------------------------------------------------------------------ DrawAPI
    //
    // Producer-side coupling: one handler per method in
    // NXTLibrary/src/rpc/Handlers.cpp. Additive over the RPC pipe — this group does
    // NOT move Layout.PROTOCOL_VERSION, which gates the SHM snapshot layout only.

    @Override
    public Draw draw() { return drawFacade; }

    @Override
    public String drawSet(DrawCommand.Primitive command) {
        Map<String, Object> r = rpc.callSync("debug_draw_set", DrawCodec.encode(command));
        return getString(r, "key");
    }

    @Override
    public DrawBatchResult drawSetBatch(List<DrawCommand.Primitive> commands) {
        if (commands.isEmpty()) {
            return DrawBatchResult.EMPTY;
        }
        if (commands.size() > DrawLimits.MAX_BATCH_ITEMS) {
            throw new IllegalArgumentException("a debug draw batch holds at most "
                    + DrawLimits.MAX_BATCH_ITEMS + " commands, got " + commands.size()
                    + "; use Draw.frame(), which splits");
        }
        List<Map<String, Object>> items = new ArrayList<>(commands.size());
        for (DrawCommand.Primitive command : commands) {
            items.add(DrawCodec.encode(command));
        }
        return DrawCodec.decodeBatch(
                rpc.callSync("debug_draw_set_batch", Map.of("items", items)));
    }

    @Override
    public String drawHighlight(DrawCommand.Highlight highlight) {
        Map<String, Object> r = rpc.callSync(DrawCodec.highlightMethod(highlight),
                DrawCodec.encodeHighlight(highlight));
        // The producer echoes the key it actually used, which for a caller who let
        // this host compute an auto key is how the two are checked against each other
        // rather than assumed to agree.
        return getString(r, "key");
    }

    @Override
    public DrawBatchResult drawHighlights(List<DrawCommand.Highlight> highlights) {
        // One call each. There is no highlight batch on this wire: a batch item goes
        // through the ordinary debug_draw_set path, whose `kind` field cannot name a
        // semantic highlight. Nothing to split and no cap to respect.
        DrawBatchResult total = DrawBatchResult.EMPTY;
        for (DrawCommand.Highlight highlight : highlights) {
            total = total.merge(sendOneHighlight(highlight));
        }
        return total;
    }

    /**
     * One highlight, with a producer refusal reported as a count rather than thrown —
     * the contract a frame's caller already has for a refused primitive.
     *
     * <p>Catches {@link RpcRemoteException} and nothing wider, on purpose. That one
     * means the agent received the call and answered with an error: this highlight was
     * refused and the pipe is fine. Every other {@code RpcException} is a transport
     * failure and propagates, because a dead pipe is not the overlay failing and
     * turning it into a silent {@code dropped} is precisely how it would be hidden.</p>
     */
    private DrawBatchResult sendOneHighlight(DrawCommand.Highlight highlight) {
        try {
            drawHighlight(highlight);
            return new DrawBatchResult(1, 0, "");
        } catch (RpcRemoteException e) {
            return new DrawBatchResult(0, 1, e.producerMessage());
        }
    }

    @Override
    public int drawClear(List<String> keys) {
        if (keys.isEmpty()) {
            return 0;
        }
        Map<String, Object> r = rpc.callSync("debug_draw_clear", Map.of("keys", keys));
        return getInt(r, "removed");
    }

    @Override
    public int drawClearAll() {
        // Scope is pinned to "mine". The producer also accepts "all", which would
        // erase every other connected client's drawings; that is not a thing a
        // script gets to do, so it is not reachable from this API.
        Map<String, Object> r = rpc.callSync("debug_draw_clear_all", Map.of("scope", "mine"));
        return getInt(r, "removed");
    }

    @Override
    public List<DrawEntry> drawList() {
        List<DrawEntry> out = new ArrayList<>();
        int offset = 0;
        int total;
        do {
            Map<String, Object> r = rpc.callSync("debug_draw_list",
                    Map.of("offset", offset, "limit", DRAW_LIST_PAGE));
            total = getInt(r, "total");
            List<Map<String, Object>> rows = getMapList(r, "items");
            for (Map<String, Object> row : rows) {
                out.add(DrawCodec.decodeEntry(row));
            }
            if (rows.isEmpty()) {
                break;
            }
            offset += rows.size();
        } while (offset < total);
        return out;
    }

    @Override
    public boolean isDrawEnabled() {
        // No "enabled" param means read rather than write.
        return getBool(rpc.callSync("debug_draw_enable", Map.of()), "enabled");
    }

    @Override
    public boolean setDrawEnabled(boolean enabled) {
        return getBool(rpc.callSync("debug_draw_enable", Map.of("enabled", enabled)), "enabled");
    }

    @Override
    public DrawStats drawStats() {
        return DrawCodec.decodeStats(rpc.callSync("debug_draw_stats", Map.of()));
    }

    // ------------------------------------------------------------------ GameUiAPI

    @Override
    public GameUi gameUi() { return gameUiFacade; }

    @Override
    public UiHandleInfo uiGetComponent(int iface, int comp, int key) {
        return gameUiBinding.getComponent(iface, comp, key);
    }

    @Override
    public UiHandleInfo uiCreate(long parent, UiType type, UiPlacement placement, UiProps<?> props) {
        return gameUiBinding.create(parent, type, placement, props);
    }

    @Override
    public void uiSet(long handle, UiProps<?> props) {
        gameUiBinding.set(handle, props);
    }

    @Override
    public UiReadback uiGet(long handle, boolean isContentRequested) {
        return gameUiBinding.get(handle, isContentRequested);
    }

    @Override
    public int uiCanvas(long handle, List<CanvasOp> ops) {
        return gameUiBinding.canvas(handle, ops);
    }

    @Override
    public void uiOrder(long handle, UiOrder to) {
        gameUiBinding.order(handle, to);
    }

    @Override
    public boolean uiDestroy(long handle) {
        return gameUiBinding.destroy(handle);
    }

    @Override
    public int uiDestroyOwned() {
        return gameUiBinding.destroyOwned();
    }

    @Override
    public List<UiHandleInfo> uiList() {
        return gameUiBinding.list();
    }

    @Override
    public UiSubscription uiOnEvent(Consumer<UiEvent> listener) {
        return gameUiBinding.onEvent(listener);
    }

    @Override
    public UiSubscription uiSubscribe(long handle, UiHook hook, Consumer<UiHookEvent> listener) {
        return gameUiBinding.subscribe(handle, hook, listener);
    }

    @Override
    public boolean uiUnsubscribe(long handle, UiHook hook) {
        return gameUiBinding.unsubscribe(handle, hook);
    }

    @Override
    public boolean uiBlur(long handle) {
        return gameUiBinding.blur(handle);
    }

    /**
     * Destroys every plugin-UI handle {@code scriptName} made on this connection,
     * one {@code ui.destroy} each, and drops its {@code ui.event} listeners. First
     * releases the key it still holds with {@code holdKey}, if any. Wired
     * to the script runtime's stop, crash, unload and revoke paths, so a script's
     * UI never outlives it while the scripts sharing its pipe keep theirs.
     *
     * @return how many handles the agent removed
     */
    public int releaseGameUi(String scriptName) {
        keyHolds.releaseOwner(scriptName);
        return gameUiBinding.releaseOwner(scriptName);
    }

    /**
     * Makes {@code run} the owner's current run and lets it create plugin UI and hold
     * keys again after an earlier run was released. Called at the start of every run, before any
     * script code.
     */
    public void openGameUi(String owner, long run) {
        keyHolds.openOwner(owner, run);
        gameUiBinding.openOwner(owner, run);
    }

    /**
     * Releases one run of {@code owner}, as {@link #releaseGameUi(String)}, unless a
     * newer run of it has opened since: then it does nothing, so a quarantined run's
     * late cleanup cannot destroy its replacement's components or release its key.
     *
     * @return how many handles the agent removed
     */
    public int releaseGameUi(String owner, long run) {
        keyHolds.releaseOwner(owner, run);
        return gameUiBinding.releaseOwner(owner, run);
    }

    /**
     * This connection's {@link #openGameUi} / {@link #releaseGameUi(String, long)},
     * for a script runtime, with run ids unique on this connection.
     */
    public ScriptUiLifecycle gameUiLifecycle() {
        return new ScriptUiLifecycle(gameUiRuns::incrementAndGet, this::openGameUi, this::releaseGameUi);
    }
}
