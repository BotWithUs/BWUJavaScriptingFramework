package com.botwithus.bot.core.impl;

import com.botwithus.bot.api.GameAPI;
import com.botwithus.bot.api.component.ComponentNode;
import com.botwithus.bot.api.dialog.Dialog;
import com.botwithus.bot.api.dialog.DialogOption;
import com.botwithus.bot.api.inventory.ActionTypes;
import com.botwithus.bot.api.inventory.Backpack;
import com.botwithus.bot.api.inventory.Equipment;
import com.botwithus.bot.api.model.Component;
import com.botwithus.bot.api.model.ComponentRef;
import com.botwithus.bot.api.model.GameAction;
import com.botwithus.bot.api.model.ItemType;
import com.botwithus.bot.api.model.LocationType;
import com.botwithus.bot.api.model.ScriptResult;
import com.botwithus.bot.api.model.StructType;
import com.botwithus.bot.api.model.VarbitRead;
import com.botwithus.bot.api.model.VarpRead;
import com.botwithus.bot.api.model.WorldPathConfig.MovementOptions;
import com.botwithus.bot.api.snapshot.DynamicRegion;
import com.botwithus.bot.api.snapshot.GameSnapshot;
import com.botwithus.bot.api.snapshot.Inventory;
import com.botwithus.bot.api.snapshot.InventoryItem;
import com.botwithus.bot.api.snapshot.LocalPlayer;
import com.botwithus.bot.api.snapshot.Location;
import com.botwithus.bot.api.snapshot.Npc;
import com.botwithus.bot.api.snapshot.Skill;
import com.botwithus.bot.api.util.Interfaces;
import com.botwithus.bot.api.world.TutorialHint;
import com.botwithus.bot.core.shm.ActionRefusal;
import com.botwithus.bot.core.worldwalker.ChainStepKind;
import com.botwithus.bot.core.worldwalker.CapabilitySnapshot;
import com.botwithus.bot.core.worldwalker.DialogueAnswerText;
import com.botwithus.bot.core.worldwalker.WorldWalkerException;
import com.botwithus.bot.core.worldwalker.WwCallbacks;
import com.botwithus.bot.core.worldwalker.WwEvent;
import com.botwithus.bot.core.worldwalker.WwGoal;
import com.botwithus.bot.core.worldwalker.WwTile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.random.RandomGenerator;

final class WorldWalkerCallbackBridge implements WwCallbacks {

    private static final Logger log = LoggerFactory.getLogger(WorldWalkerCallbackBridge.class);

    private static final long TICK_MS = 600L;

    /** Footprint distance a transition's loc normally sits within: on or beside its row tile. */
    private static final int LOC_FOOTPRINT_REACH = 1;

    /**
     * Largest footprint distance still accepted for a transition's loc. Some dataset rows sit a
     * few tiles off the loc they name; past this the loc is treated as absent. Doors never get
     * it: see {@link #DOOR_REACH}.
     */
    private static final int LOC_FALLBACK_REACH = 4;

    /**
     * Largest footprint distance accepted for a door-type transition's loc. A door is a 1x1 loc
     * on a tile edge, so its row tile is the door's own tile or the one across the edge. A loc of
     * the same id further out is a different door: rooms share door ids, so the fallback reach
     * would click the next room's door once this one is open.
     */
    private static final int DOOR_REACH = LOC_FOOTPRINT_REACH;

    // RT4 placement shapes of a loc on a tile edge: 0..3 are the straight,
    // diagonal-corner, L and square-corner walls, 9 the diagonal wall. Doors
    // and gates are placed with one of these.
    private static final int SHAPE_WALL_FIRST    = 0;
    private static final int SHAPE_WALL_LAST     = 3;
    private static final int SHAPE_WALL_DIAGONAL = 9;
    /**
     * The currency pouch (gameval inv 889 CURRENCY_POUCH). Currencies an item requirement can name, such as the
     * ecto-tokens the Port Phasmatys toll takes, live here rather than in the backpack, so the item counts include it.
     */
    static final int CURRENCY_POUCH_INVENTORY_ID = 889;

    // Cache options that mark the two states of an openable loc. The closed
    // loc a transition names offers Open; the loc it is swapped for offers Close.
    private static final String OPTION_OPEN  = "Open";
    private static final String OPTION_CLOSE = "Close";

    // Opportunistic movement abilities, piggy-backed onto walkTo. We only see
    // the click target, never the path, so every rule is judged on the
    // player->target vector:
    //  - Surge launches the avatar 10 tiles forward in its current facing. It
    //    fires on a >=8-tile hop that is near-straight: within 1/5 of the major
    //    axis of one of the 8 directions (see isNearStraight). The executor's
    //    randomized long clicks are rarely exactly 8-way, so an exact test
    //    would all but stop Surge firing.
    //  - Dive jumps onto a chosen tile up to 10 away. The walk target is a
    //    planner path tile, so it is standable; Dive fires on a 6..10-tile hop
    //    and is preferred over Surge when both qualify. Bladed Dive is a
    //    separate ability with the same reach and a shared cooldown, but the
    //    game refuses it without a melee loadout, so plain Dive (any weapon)
    //    is preferred and Bladed Dive is only a fallback that fires when the
    //    worn loadout allows it (see hasBladedDiveLoadout).
    // Neither fires within ABILITY_GOAL_GUARD of the final goal, Dive never
    // fires within DIVE_MIN_GOAL_DISTANCE of it on any plane, and each
    // eligible walk only rolls a chance to fire so the pattern isn't
    // mechanical. The bar slot is found by scanning the action bars for the
    // ability's icon, read from its cache struct, and cooldown comes from the
    // ability's cooldown-end varc against the client game cycle.
    private static final int  MAGIC_SKILL_TYPE   = 6;     // StatType.id for Magic
    private static final int  SURGE_MIN_MAGIC    = 24;    // ability unlock level
    private static final int  SURGE_MIN_TILES    = 8;     // don't burn cooldown on short hops
    private static final int  DIVE_MIN_TILES     = 6;     // shorter hops aren't worth a cooldown
    private static final int  DIVE_MAX_TILES     = 10;    // Dive's reach
    private static final int  ABILITY_GOAL_GUARD = 12;    // skip if close enough to overshoot
    // Dive's own floor on the distance left to the walk's final goal tile
    // (not the next waypoint): under this, walk instead of diving. Requested
    // by the user on 2026-10-03 ("never Dive when the destination is less
    // than 10 tiles away"). Unlike ABILITY_GOAL_GUARD it holds whatever plane
    // the goal is on, so a goal up or down a staircase a few tiles away
    // still suppresses Dive.
    static final int          DIVE_MIN_GOAL_DISTANCE = 10;
    // Near-straight tolerance as a divisor of the major axis: the off-line
    // error may be at most major / 5 (a 0.2 tolerance, kept integral so a
    // boundary case can't flip on floating-point rounding).
    private static final int  SURGE_STRAIGHT_TOLERANCE_DIVISOR = 5;
    // Chance an eligible walk actually fires the ability.
    private static final double SURGE_FIRE_CHANCE = 0.70;
    private static final double DIVE_FIRE_CHANCE  = 0.60;
    // Every action bar an ability can sit on, scanned in this order.
    static final List<Integer> ACTION_BAR_IFACES = List.of(1430, 1670, 1671, 1672, 1673);
    // How long a scan result (hit or miss) stands before the bars are scanned
    // again: bars and presets change mid-run, so neither outcome is final.
    private static final long SLOT_RESCAN_MS = 60_000L;
    // Cache struct ids and the param holding each ability's bar icon sprite.
    static final String STRUCT_PARAM_ICON_SPRITE = "2802";
    static final int    STRUCT_SURGE       = 14726;   // COMBATV2_ABILITY_MAGIC_SURGE
    static final int    STRUCT_DIVE        = 47129;   // COMBATV2_ABILITY_ATTACK_DIVE
    static final int    STRUCT_BLADED_DIVE = 1488;    // COMBATV2_ABILITY_ATTACK_BLADED_DIVE
    // Cooldown-end varcs, in client game cycles.
    static final int    VARC_SURGE_COOLDOWN_END       = 2194;
    static final int    VARC_BLADED_DIVE_COOLDOWN_END = 6038;
    // Wall-clock floor between two fires of one ability, so a bad varc read
    // can't spam clicks. Dive and Bladed Dive share one cooldown and one
    // cooldown-end varc (the client's cooldown script maps both structs to
    // it); Dive also keeps the full cache cooldown (34 ticks, the same for
    // all three) as its floor.
    private static final long ABILITY_REFIRE_FLOOR_MS = 6_000L;
    private static final int  ABILITY_CACHE_COOLDOWN_TICKS = 34;
    private static final long DIVE_REFIRE_FLOOR_MS = ABILITY_CACHE_COOLDOWN_TICKS * TICK_MS;
    // Bar-slot click shape: right-click option 1, no sub-slot.
    private static final int  ABILITY_CLICK_OPTION = 1;
    private static final int  NO_SUB_SLOT = -1;
    // Target-mode select of a bar slot, then the tile use one tick later: the
    // shape a tile-targeted ability is cast with (see fireAbility).
    private static final int  SELECT_COMPONENT_PARAM = 0;
    private static final int  SELECT_SETTLE_TICKS = 1;
    private static final int  SELECT_TILE_PARAM = 0;
    // Client script that cancels a leftover target mode: it runs
    // TARGETMODE_CANCEL and returns 1 when target mode is active, and returns
    // 0 and touches nothing when it is not. It is the same guard the client
    // runs in front of an interface close (see clearLeftoverTargetMode).
    static final int          SCRIPT_TARGETMODE_CANCEL = 9666;
    static final int          TARGETMODE_WAS_ACTIVE = 1;
    private static final String SCRIPT_INT_RETURN = "int";
    // Handle the producer answers when it cannot acquire a script.
    private static final long NO_SCRIPT_HANDLE = 0L;
    // A walk the agent refused (nxt-library #70: no click for it, e.g. its tile
    // past the minimap's reach while behind the camera) is re-clicked toward the
    // same target from at most this many tiles away, halved on each further
    // refusal, at most REFUSED_WALK_RETRIES times per target. After that the
    // executor's own stall handling takes over: a stuck hop shortens its legs
    // for the rest of the run, and the run re-plans.
    static final int          REFUSED_WALK_LEG_TILES = 10;
    static final int          REFUSED_WALK_RETRIES = 2;
    // Ticks to wait after an ability before re-queueing the walk it cancelled.
    // The minimum is what the ability needs to go off; the random extra is the
    // host's own jitter, dropped while the agent's session layer owns timing.
    private static final int  RESUME_WALK_MIN_TICKS = 1;
    private static final int  RESUME_WALK_MAX_TICKS = 2;
    // How often a wait for a tutorial hint to close looks again.
    private static final long HINT_POLL_MS = 100L;
    // LocalPlayer.animationId() when the player is idle.
    private static final int  NO_ANIMATION = -1;
    // Sentinel for "no icon sprite": sprite ids are never negative.
    private static final int  NO_SPRITE = -1;
    // Sentinel for "never happened" on a slot's scan / fire timestamps.
    private static final long NEVER_MS = Long.MIN_VALUE;
    // Item params the game checks before it lets Bladed Dive cast, mirrored
    // from the client's own Bladed Dive gate (clientscript 16325 / 273):
    // either a melee item in both hands, or the special-effect boots
    // (laceration boots) with a melee main hand.
    static final String ITEM_PARAM_MELEE_WEAPON           = "2825"; // COMBATV2_MELEE_WEAPON
    static final String ITEM_PARAM_HELD_ALLOW_BLADED_DIVE = "8569"; // COMBATV2_HELD_ALLOW_BLADED_DIVE
    static final String ITEM_PARAM_SPECIAL_EFFECT         = "2881"; // COMBATV2_HAS_SPECIAL_EFFECT
    static final int    SPECIAL_EFFECT_BLADED_DIVE_BOOTS  = 2;      // laceration boots' value
    // Item-param value meaning "not set".
    private static final int NO_PARAM = 0;
    // Item id of an empty equipment slot.
    private static final int NO_ITEM = -1;

    static final AbilitySpec SURGE_SPEC = new AbilitySpec(
            "Surge", STRUCT_SURGE, VARC_SURGE_COOLDOWN_END, ABILITY_REFIRE_FLOOR_MS, false);
    static final AbilitySpec BLADED_DIVE_SPEC = new AbilitySpec(
            "Bladed Dive", STRUCT_BLADED_DIVE, VARC_BLADED_DIVE_COOLDOWN_END,
            ABILITY_REFIRE_FLOOR_MS, true);
    static final AbilitySpec DIVE_SPEC = new AbilitySpec(
            "Dive", STRUCT_DIVE, VARC_BLADED_DIVE_COOLDOWN_END, DIVE_REFIRE_FLOOR_MS, false);
    private static final AbilityFamily SURGE = new AbilityFamily(
            "surge", List.of(SURGE_SPEC), SURGE_FIRE_CHANCE, false);
    // Dive first: it casts with any weapon, so it is the safe pick whenever it
    // is bound. Bladed Dive is a fallback for a bar that only carries it.
    private static final AbilityFamily DIVE = new AbilityFamily(
            "dive", List.of(DIVE_SPEC, BLADED_DIVE_SPEC), DIVE_FIRE_CHANCE, true);

    // Varps the walker's transitions gate on through `varp` / `varp_at_least` /
    // `varp_bit`. A `varp_bit` gate tests one bit of the value, so each varp is
    // handed over whole: all 32 bits, never narrowed or masked.
    // STAND-IN: the executor batches every varbit and item id its artifact's
    // requirements reference, but it has no way to name varps to the host --
    // it learns them only from readCapability, and an absent varp reads 0, so
    // every varp gate is denied (see the WorldWalker datasets README, "A varp
    // gate is denied by the live bot today"). The host therefore supplies the
    // ones the shipped dataset uses. The walker can now describe each
    // transition's requirements (ww_transition_describe), which this host does
    // not bind yet; once it does, replace this list with the artifact's own ids.
    // Until then, a gate the dataset adds without a matching id here is refused
    // for everyone, including players who meet it. If the transition was
    // ungated before, scripts lose a route that used to work.
    private static final int VARP_TREE_GNOME_VILLAGE = 2661;  // spirit trees, complete at 9
    private static final int VARP_THE_GRAND_TREE     = 2740;  // Gnome Stronghold tree, 160
    private static final int VARP_CABIN_FEVER        = 2326;  // Mos Le'Harmless charter, 140
    private static final int VARP_REGICIDE           = 2102;  // Port Tyras charter, 15
    private static final int VARP_ONE_SMALL_FAVOUR   = 2671;  // Feldip Hills glider, 200
    private static final int VARP_QUEST_POINTS       = 1297;  // Champions' Guild door, 33
    private static final int VARP_HEROES_QUEST       = 2618;  // Heroes' Guild doors, 15
    private static final int VARP_KEY_RING           = 2673;  // stored keys, bit n = slot n
    private static final int VARP_PRIEST_IN_PERIL    = 2171;  // Paterdomus passage, complete at 60
    private static final int VARP_SEARCH_OF_MYREQUE  = 2696;  // Canifis tavern trapdoor, 105
    private static final int VARP_SHILO_VILLAGE      = 2793;  // Shilo gates + Hajedy's cart, 15
    private static final int VARP_FISHING_CONTEST    = 2331;  // White Wolf Mountain tunnel, 5
    private static final int VARP_NATURE_SPIRIT      = 2355;  // Mort Myre swamp boat, 110
    private static final int VARP_FREMENNIK_TRIALS   = 2262;  // fairy ring CIP, 10
    private static final int VARP_LEGENDS_QUEST      = 2265;  // fairy ring CJS, 75
    private static final int VARP_THRONE_OF_MISCELLANIA = 2236;  // Luck of the Dwarves teleport, 100
    static final List<Integer> REQUIREMENT_VARPS = List.of(
            VARP_TREE_GNOME_VILLAGE, VARP_THE_GRAND_TREE, VARP_CABIN_FEVER, VARP_REGICIDE,
            VARP_ONE_SMALL_FAVOUR, VARP_QUEST_POINTS, VARP_HEROES_QUEST, VARP_KEY_RING, VARP_PRIEST_IN_PERIL,
            VARP_SEARCH_OF_MYREQUE, VARP_SHILO_VILLAGE, VARP_FISHING_CONTEST, VARP_NATURE_SPIRIT,
            VARP_FREMENNIK_TRIALS, VARP_LEGENDS_QUEST, VARP_THRONE_OF_MISCELLANIA);

    private final GameAPI api;
    private final Supplier<GameSnapshot> snapshotSource;
    private final AtomicBoolean cancel;
    private final Consumer<WwEvent> eventSink;
    private final Consumer<WwTile> clickSink;
    private final WwGoal goal;
    private final List<Integer> requirementVarps;
    private final RandomGenerator rng;
    private final LongSupplier clockMs;
    private final Sleeper sleeper;
    // Which movement abilities this run may fire at all; the per-hop gates below
    // only ever narrow it.
    private final MovementOptions movement;
    private final TutorialHint tutorialHint;

    // Per-run movement-ability state. Callbacks arrive on the executor thread
    // only, so none of this is shared.
    private final AbilitySlot surgeSlot = new AbilitySlot(SURGE);
    private final AbilitySlot diveSlot  = new AbilitySlot(DIVE);
    // Icon sprite per struct id; only successful reads are memoised.
    private final Map<Integer, Integer> iconSpriteByStruct = new HashMap<>();
    // Refused-walk state. The two references cross threads: the last WALK this
    // bridge queued is read by the event pump's thread (onActionRefused), which
    // hands a matching refusal back through refusedWalk. Everything else is the
    // executor thread's alone: its target, the tiles queued for that target
    // (the target and any shorter re-clicks), which a refusal must name to be
    // acted on, the retry count, and whether giving up was already logged.
    private final AtomicReference<WwTile> lastQueuedWalk = new AtomicReference<>();
    private final AtomicReference<WwTile> refusedWalk = new AtomicReference<>();
    private final Set<WwTile> walksForTarget = new HashSet<>();
    private WwTile walkTarget;
    private int refusedWalkRetries;
    private boolean hasLoggedRefusalGiveUp;

    WorldWalkerCallbackBridge(GameAPI api,
                              Supplier<GameSnapshot> snapshotSource,
                              AtomicBoolean cancel,
                              Consumer<WwEvent> eventSink,
                              WwGoal goal) {
        this(api, snapshotSource, cancel, eventSink, goal, REQUIREMENT_VARPS);
    }

    /** As above, reading {@code requirementVarps} into every capability snapshot. */
    WorldWalkerCallbackBridge(GameAPI api,
                              Supplier<GameSnapshot> snapshotSource,
                              AtomicBoolean cancel,
                              Consumer<WwEvent> eventSink,
                              WwGoal goal,
                              List<Integer> requirementVarps) {
        this(api, snapshotSource, cancel, eventSink, goal, requirementVarps, Pacing.system());
    }

    /** As above, taking randomness, time and sleeping from {@code pacing}. */
    WorldWalkerCallbackBridge(GameAPI api,
                              Supplier<GameSnapshot> snapshotSource,
                              AtomicBoolean cancel,
                              Consumer<WwEvent> eventSink,
                              WwGoal goal,
                              List<Integer> requirementVarps,
                              Pacing pacing) {
        this(api, snapshotSource, cancel, eventSink, goal, requirementVarps, pacing, tile -> { });
    }

    /**
     * As above, also telling {@code clickSink} each tile the executor sends the player to:
     * every {@link #walkTo} target, and the resolved loc tile of every {@link #interact}
     * that queues a click. It runs on the executor thread, ahead of the click, so it must be
     * cheap and must not throw - a throw from any callback cancels the walk.
     */
    WorldWalkerCallbackBridge(GameAPI api,
                              Supplier<GameSnapshot> snapshotSource,
                              AtomicBoolean cancel,
                              Consumer<WwEvent> eventSink,
                              WwGoal goal,
                              List<Integer> requirementVarps,
                              Pacing pacing,
                              Consumer<WwTile> clickSink) {
        this(api, snapshotSource, cancel, eventSink, goal, requirementVarps, pacing, clickSink,
                MovementOptions.ALL);
    }

    /**
     * As above, firing only the movement abilities {@code movement} allows: its
     * {@code allowSurge} / {@code allowDive} switch those abilities off for the whole run,
     * ahead of every per-hop gate (distance, goal guard, magic level, loadout, cooldown).
     * The rest of {@code movement} shapes the route, not the clicks, and is not read here.
     */
    WorldWalkerCallbackBridge(GameAPI api,
                              Supplier<GameSnapshot> snapshotSource,
                              AtomicBoolean cancel,
                              Consumer<WwEvent> eventSink,
                              WwGoal goal,
                              List<Integer> requirementVarps,
                              Pacing pacing,
                              Consumer<WwTile> clickSink,
                              MovementOptions movement) {
        this.movement = Objects.requireNonNull(movement, "movement");
        Objects.requireNonNull(pacing, "pacing");
        this.clickSink = Objects.requireNonNull(clickSink, "clickSink");
        this.rng = pacing.rng();
        this.clockMs = pacing.clockMs();
        this.sleeper = pacing.sleeper();
        this.api = Objects.requireNonNull(api, "api");
        this.snapshotSource = Objects.requireNonNull(snapshotSource, "snapshotSource");
        this.cancel = Objects.requireNonNull(cancel, "cancel");
        this.eventSink = Objects.requireNonNull(eventSink, "eventSink");
        this.goal = goal;
        this.requirementVarps = List.copyOf(requirementVarps);
        this.tutorialHint = new TutorialHint(api, this::queueUnlessCancelled, this::waitUnlessCancelled,
                cancel::get);
    }

    @Override
    public WwTile readPosition() {
        LocalPlayer lp = currentPlayer();
        if (lp == null) {
            return new WwTile(0, 0, 0);
        }
        return new WwTile(lp.tileX(), lp.tileY(), lp.plane());
    }

    /**
     * The player's base skill levels. Skills are the one capability class the executor cannot pull
     * by itself: it batches every varbit and item id the artifact's requirements reference, but
     * nothing tells it which skills matter, and an absent id reads 0 — so a level gate is denied
     * outright and the transitions behind it are never planned. Base rather than boosted level, so
     * a route is not planned through a gate whose boost has lapsed by the time the player gets
     * there.
     *
     * <p>Varps are the other class the executor cannot request, so the snapshot also carries
     * {@link #REQUIREMENT_VARPS}, read in one batched call per (re-)plan. Not cached across
     * plans: a re-plan must see a quest completed mid-walk.</p>
     */
    @Override
    public CapabilitySnapshot readCapability() {
        LocalPlayer lp = currentPlayer();
        if (lp == null) {
            return CapabilitySnapshot.empty();
        }
        CapabilitySnapshot.Builder caps = CapabilitySnapshot.builder();
        for (Skill s : lp.skills()) {
            caps.skill(s.typeId(), s.actualLevel());
        }
        readRequirementVarps(caps);
        return caps.build();
    }

    // One readVarps round-trip for every requirement varp. A varp with no value
    // (no such varp, or the read could not be made) is left out, so the walker
    // reads it as 0 ("not present") rather than the host's -1 sentinel, as
    // readVarbit does. A failed or mis-sized read adds none of them, so each
    // varp gate is denied -- never a partial write that pairs an id with
    // another's value.
    private void readRequirementVarps(CapabilitySnapshot.Builder caps) {
        if (requirementVarps.isEmpty()) {
            return;
        }
        try {
            List<VarpRead> reads = api.readVarps(requirementVarps);
            if (reads == null || reads.size() != requirementVarps.size()) {
                log.warn("ww readCapability: readVarps returned {} reads for {} varps",
                        reads == null ? 0 : reads.size(), requirementVarps.size());
                return;
            }
            for (int i = 0; i < reads.size(); i++) {
                VarpRead read = reads.get(i);
                if (read.hasValue()) {
                    caps.varp(requirementVarps.get(i), read.value());
                }
            }
        } catch (RuntimeException e) {
            log.debug("ww readCapability: readVarps({} varps) failed: {}",
                    requirementVarps.size(), e.toString());
        }
    }

    /**
     * The walker's C ABI treats {@code 0} as "not present", so a varbit with no value (no
     * such varbit, or its base could not be read) is reported as {@code 0}, never as the
     * host's {@code -1} sentinel: a gate compared with {@code != 0} must stay shut. A varbit
     * that has a value is reported as-is, including a full-width one that decodes to
     * {@code -1}.
     */
    @Override
    public int readVarbit(int id) {
        try {
            return walkerValue(api.readVarbit(id));
        } catch (RuntimeException e) {
            log.debug("readVarbit({}) failed: {}", id, e.toString());
            return 0;
        }
    }

    /**
     * The scene's dynamic-region grid, so the planner can path inside a
     * player-owned house or a Dungeoneering floor instead of reading the whole
     * instance as solid.
     *
     * <p>Three deliberate choices here, each of which fails silently and wrongly
     * if reversed:</p>
     * <ul>
     *   <li>{@code copyOfStable} rather than the snapshot's flyweight. The
     *       flyweight reads a live double-buffered mapping with no seqlock, and
     *       the grid is up to 64 KB; a torn read resolves to plausible wrong
     *       tiles rather than failing.</li>
     *   <li>{@code isInstance()} as the predicate, never {@code sceneMode()} —
     *       the two are independent client fields that disagree on a
     *       never-written buffer and on a scene caught mid-rebuild.</li>
     *   <li>Both "cannot describe this instance" cases — a producer-truncated
     *       grid and a grid that tore on every copy attempt — throw. Returning
     *       {@code null} for either would marshal as "not an instance" and plan
     *       the walk against the overworld collision that happens to share this
     *       instance's coordinates, which is the same silent wrong answer in
     *       both cases and so gets the same treatment.</li>
     * </ul>
     *
     * <p>Throwing aborts the run: the marshaller records it, cancellation trips
     * at the next safe point, and {@code runExecutor} rethrows on the calling
     * thread. Note the executor may still dispatch one {@code walkTo} before
     * that poll lands, so this bounds the damage to a single stray click rather
     * than eliminating it outright.</p>
     */
    @Override
    public DynamicRegion readInstance() {
        GameSnapshot snap = snapshotSource.get();
        if (snap == null) {
            return null;
        }
        DynamicRegion region = snap.dynamicRegion();
        if (region == null || !region.isInstance()) {
            return null;
        }
        if (region.isTruncated()) {
            // The producer publishes zero chunks when it truncates, so there is
            // no partial grid to path through — the scene is simply an instance
            // we cannot describe at all.
            log.warn("ww readInstance: instance grid {}x{} chunks needs {} descriptors but the"
                            + " producer dropped it (over the wire cap); failing the walk rather"
                            + " than planning against static collision",
                    region.gridW(), region.gridH(), region.requiredChunks());
            throw new WorldWalkerException(
                    "dynamic-region grid was truncated by the producer; cannot path in this scene");
        }
        DynamicRegion stable = DynamicRegion.copyOfStable(snap).orElseThrow(() ->
                new WorldWalkerException("dynamic-region grid tore on all "
                        + DynamicRegion.STABLE_COPY_ATTEMPTS
                        + " copy attempts; refusing to plan against static collision"
                        + " inside an instance"));
        log.info("ww readInstance: mode={} origin=({},{}) mapsquares grid={}x{} chunks count={}",
                stable.sceneMode(), stable.originMapX(), stable.originMapY(),
                stable.gridW(), stable.gridH(), stable.chunkCount());
        return stable;
    }

    @Override
    public int readItemCount(int itemId) {
        int n = readItemCountImpl(itemId);
        if (n > 0) {
            log.info("ww readItemCount({}) = {}", itemId, n);
        }
        return n;
    }

    @Override
    public void readVarbits(int[] ids, int[] outValues) {
        // Single batched call replaces N sequential get_varp pipe round-trips.
        // api.readVarbits resolves each varbit's def locally from the cache,
        // groups by varp/varc base, and issues one RPC per domain per 256 distinct
        // bases, however many varbits are passed in.
        if (ids.length == 0) {
            return;
        }
        try {
            List<Integer> idList = new ArrayList<>(ids.length);
            for (int id : ids) {
                idList.add(id);
            }
            List<VarbitRead> results = api.readVarbits(idList);
            // readVarbits preserves input order (one entry per input id), so a
            // size mismatch is a host-side bug; defend with a zero-fill rather
            // than a partial write that mis-pairs ids and values.
            if (results.size() != ids.length) {
                log.warn("ww readVarbits: readVarbits returned {} entries for {} ids",
                        results.size(), ids.length);
                return;
            }
            for (int i = 0; i < ids.length; i++) {
                outValues[i] = walkerValue(results.get(i));
            }
        } catch (RuntimeException e) {
            log.debug("readVarbits({} ids) failed: {}", ids.length, e.toString());
            // outValues already zero-initialised by the executor on the C side;
            // leaving it alone yields the same "all-zero / not present" view
            // the scalar fallback would on per-id exception.
        }
    }

    /** The value to hand the walker: the decoded bits, or 0 ("not present") when there are none. */
    private static int walkerValue(VarbitRead read) {
        return read.hasValue() ? read.value() : 0;
    }

    @Override
    public void readItemCounts(int[] ids, int[] outValues) {
        // Pull both inventories once and walk them into a Map<itemId, total>
        // instead of doing two byInvId+ArrayList rebuilds per id. For the
        // typical ~60 requirement items this collapses ~120 inventory scans
        // into 2 (and the per-id work to a HashMap.get).
        if (ids.length == 0) {
            return;
        }
        try {
            Map<Integer, Integer> totals = new HashMap<>();
            sumIntoMap(Equipment.INVENTORY_ID, totals);
            sumIntoMap(Backpack.INVENTORY_ID, totals);
            sumIntoMap(CURRENCY_POUCH_INVENTORY_ID, totals);
            for (int i = 0; i < ids.length; i++) {
                Integer total = totals.get(ids[i]);
                outValues[i] = total == null ? 0 : total;
            }
        } catch (RuntimeException e) {
            log.debug("readItemCounts({} ids) failed: {}", ids.length, e.toString());
        }
    }

    private void sumIntoMap(int invId, Map<Integer, Integer> out) {
        GameSnapshot snap = snapshotSource.get();
        if (snap == null) {
            return;
        }
        Optional<Inventory> inv = snap.inventories().byInvId(invId);
        if (inv.isEmpty()) {
            return;
        }
        for (InventoryItem it : inv.get().items()) {
            int id = it.itemId();
            if (id <= 0) {
                continue;  // empty slot
            }
            out.merge(id, it.quantity(), Integer::sum);
        }
    }

    private int readItemCountImpl(int itemId) {
        // Total held = worn (equipment, inv 94) + carried (backpack, inv 93)
        // + the currency pouch (inv 889), where currencies such as ecto-tokens live.
        // Used to gate item-requirement teleports (e.g. a dungeoneering cape).
        // Must never throw: the snapshot inventory accessors raise
        // IndexOutOfBoundsException on a mid-update / absent inventory, and any
        // exception escaping a callback is recorded by the upcall stub and
        // cancels the entire run (shouldCancel trips) — so a transient inventory
        // read would silently kill an otherwise-fine teleport before any action
        // fires. Swallow to 0, exactly like readVarbit.
        try {
            return containerCount(Equipment.INVENTORY_ID, itemId)
                    + containerCount(Backpack.INVENTORY_ID, itemId)
                    + containerCount(CURRENCY_POUCH_INVENTORY_ID, itemId);
        } catch (RuntimeException e) {
            log.debug("readItemCount({}) failed: {}", itemId, e.toString());
            return 0;
        }
    }

    @Override
    public boolean isItemWorn(int itemId) {
        try {
            boolean worn = containerCount(Equipment.INVENTORY_ID, itemId) > 0;
            log.info("ww isItemWorn({}) = {}", itemId, worn);
            return worn;
        } catch (RuntimeException e) {
            log.info("ww isItemWorn({}) failed: {}", itemId, e.toString());
            return false;
        }
    }

    // Live backpack slot holding itemId, or -1 if absent / no snapshot / read
    // failure. The dungeoneering-cape click_item step addresses the item by
    // slot, which is dynamic, so it must be resolved at click time, not baked.
    private int backpackSlotOf(int itemId) {
        try {
            GameSnapshot snap = snapshotSource.get();
            if (snap == null) {
                return -1;
            }
            return snap.inventories().byInvId(Backpack.INVENTORY_ID)
                    .flatMap(inv -> inv.items().stream()
                            .filter(it -> it.itemId() == itemId)
                            .map(InventoryItem::slot)
                            .findFirst())
                    .orElse(-1);
        } catch (RuntimeException e) {
            log.debug("backpackSlotOf({}) failed: {}", itemId, e.toString());
            return -1;
        }
    }

    // Sum of stack quantities of itemId in the given inventory container, read
    // from the live snapshot. Zero when the snapshot or container is absent.
    // May throw (snapshot accessors are index-checked) — callers swallow.
    private int containerCount(int invId, int itemId) {
        GameSnapshot snap = snapshotSource.get();
        if (snap == null) {
            return 0;
        }
        return snap.inventories().byInvId(invId)
                .map(inv -> inv.items().stream()
                        .filter(it -> it.itemId() == itemId)
                        .mapToInt(InventoryItem::quantity)
                        .sum())
                .orElse(0);
    }

    @Override
    public boolean isInterfaceOpen(int interfaceId) {
        // Backed by the v14 SHM open-subs snapshot — membership in the
        // open-subs hashmap is the engine's canonical "this interface is
        // open right now" signal. Sub-microsecond linear scan, no RPC.
        // Returns false when the snapshot isn't available yet (pre-login).
        GameSnapshot snap = snapshotSource.get();
        if (snap == null) {
            return false;
        }
        return snap.isInterfaceOpen(interfaceId);
    }

    @Override
    public void walkTo(WwTile target) {
        log.info("ww walkTo ({},{},p{})", target.x(), target.y(), target.plane());
        if (!target.equals(walkTarget)) {
            startWalkTarget(target);
        }
        boolean isQueued = actUnlessCancelled(() -> {
            clickSink.accept(target);
            queueWalk(target);
        });
        if (!isQueued) {
            return;
        }
        // Walk queued first, for both abilities. Surge dashes in current
        // facing, so the engine must start the move and orient the avatar
        // along the path BEFORE surge drains off the queue next tick. Dive
        // lands on the walk's own target tile, so a dive that goes off leaves
        // the walk nothing to do, and one that doesn't (cooldown drift, no
        // line of sight) still has the walk to carry the player.
        maybeFireMovementAbility(target);
    }

    // Best-effort opportunistic Surge / Dive. Every gate is conservative --
    // anything wrong means a silent fall-through, so the plain walk we just
    // queued still runs. Candidates are tried in preference order; the first
    // that is on a bar and off cooldown gets one chance roll, and a failed
    // roll fires nothing rather than falling through to the next ability.
    private void maybeFireMovementAbility(WwTile target) {
        LocalPlayer lp = currentPlayer();
        if (lp == null || lp.plane() != target.plane() || isWithinGoalGuard(lp)) {
            return;
        }
        // An ability clicked mid-animation (a lodestone arrival, say) is
        // accepted by the client but never casts, and still costs us the
        // re-fire floor. Only fire from idle.
        if (lp.animationId() != NO_ANIMATION) {
            return;
        }
        int dx = target.x() - lp.tileX();
        int dy = target.y() - lp.tileY();
        long now = clockMs.getAsLong();
        for (AbilitySlot slot : candidates(dx, dy, lp)) {
            Optional<BarSlot> bar = readySlot(slot, now);
            if (bar.isEmpty()) {
                continue;
            }
            if (rng.nextDouble() >= slot.family().fireChance()) {
                log.debug("ww {} eligible toward ({},{}) but skipped by chance roll",
                        slot.family().name(), target.x(), target.y());
                return;
            }
            if (fireAbility(slot, bar.get(), target, now)) {
                resumeWalkAfterAbility(target, slot.family());
            }
            return;
        }
    }

    // Surge (and Dive) cancel the walk in progress: the avatar arrives and
    // then stands still until the executor's stall re-click, seconds later.
    // Wait a random 1-2 ticks for the ability to go off, then re-queue the
    // same walk so movement carries on. A run cancelled meanwhile queues
    // nothing more, but a tile-targeted ability still gets its target mode
    // cleaned up first. That pause runs in full even when cancelled, so the
    // cleanup keeps its distance from the queued select and tile use, but a
    // walk already cancelled takes the shortest one.
    private void resumeWalkAfterAbility(WwTile target, AbilityFamily family) {
        int ticks = cancel.get() ? RESUME_WALK_MIN_TICKS : resumeWalkTicks();
        if (family.isTileTargeted()) {
            sleepTicksInFull(ticks);
            clearLeftoverTargetMode(family);
        } else {
            sleepTicks(ticks);
        }
        actUnlessCancelled(() -> {
            log.info("ww walkTo ({},{},p{}) re-queued after ability",
                    target.x(), target.y(), target.plane());
            queueWalk(target);
        });
    }

    // The agent holds a re-queued walk until its own planned press, so a random
    // wait in front of it would add to the plan rather than stand in for one.
    private int resumeWalkTicks() {
        if (api.sessionPacing().isActive()) {
            return RESUME_WALK_MIN_TICKS;
        }
        return rng.nextInt(RESUME_WALK_MIN_TICKS, RESUME_WALK_MAX_TICKS + 1);
    }

    // A new executor target: a refusal heard for the old one, still pending,
    // is dropped, and the new target gets its own retries.
    private void startWalkTarget(WwTile target) {
        walkTarget = target;
        refusedWalkRetries = 0;
        hasLoggedRefusalGiveUp = false;
        walksForTarget.clear();
        refusedWalk.set(null);
    }

    /**
     * Runs {@code action}, unless the walk is cancelled. Everything this bridge queues goes through
     * here: the executor looks at the flag only between some of its steps, so it can still ask for
     * a click after the cancel. The one call that does not is {@link #clearLeftoverTargetMode}.
     *
     * @return true if the action ran
     */
    private boolean actUnlessCancelled(Runnable action) {
        if (cancel.get()) {
            log.info("ww walk is cancelled; click withheld");
            return false;
        }
        action.run();
        return true;
    }

    private boolean queueUnlessCancelled(GameAction action) {
        return actUnlessCancelled(() -> api.queueAction(action));
    }

    private void queueWalk(WwTile target) {
        walksForTarget.add(target);
        lastQueuedWalk.set(target);
        api.queueAction(new GameAction(ActionTypes.WALK, 1, target.x(), target.y()));
    }

    /**
     * Hears an action the agent refused (called on the event pump's thread). Only a WALK to the
     * tile this bridge queued last counts; it is acted on at the executor's next
     * {@link #sleepTicks}, so every click is queued from the executor thread.
     */
    void onActionRefused(ActionRefusal refusal) {
        WwTile queued = lastQueuedWalk.get();
        if (refusal.actionId() != ActionTypes.WALK || queued == null
                || refusal.param2() != queued.x() || refusal.param3() != queued.y()) {
            return;
        }
        log.info("ww walk to ({},{}) refused: reason={} anchorCase={} heldMs={}",
                queued.x(), queued.y(), refusal.reason(), refusal.anchorCase(), refusal.heldMs());
        refusedWalk.set(queued);
    }

    // A refused walk heard since the last sleep is clicked again shorter,
    // toward the executor's own target, while retries for it remain. The
    // executor keeps watching that target: the player walks toward it, stops
    // at the shorter tile, and the executor's stall re-click then reaches.
    private void retryRefusedWalk() {
        WwTile refused = refusedWalk.getAndSet(null);
        WwTile target = walkTarget;
        // A refusal is acted on only for a walk issued toward the current
        // target: one heard for an earlier hop is stale, however it got here.
        if (refused == null || target == null || !walksForTarget.contains(refused)) {
            return;
        }
        if (refusedWalkRetries >= REFUSED_WALK_RETRIES) {
            logRefusalGiveUp(target, "retries exhausted");
            return;
        }
        LocalPlayer lp = currentPlayer();
        if (lp == null) {
            return;
        }
        WwTile from = new WwTile(lp.tileX(), lp.tileY(), lp.plane());
        Optional<WwTile> shorter = shorterWalk(from, target, REFUSED_WALK_LEG_TILES >> refusedWalkRetries);
        if (shorter.isEmpty()) {
            logRefusalGiveUp(target, from.plane() == target.plane() ? "target within the shorter leg"
                                                                    : "target on another plane");
            return;
        }
        actUnlessCancelled(() -> {
            ++refusedWalkRetries;
            log.info("ww walkTo ({},{},p{}) refused; re-clicked shorter at ({},{})", target.x(),
                    target.y(), target.plane(), shorter.get().x(), shorter.get().y());
            clickSink.accept(shorter.get());
            queueWalk(shorter.get());
        });
    }

    // Once per target: the refused walk is left to the executor's stall
    // handling, which re-clicks, calls the hop stuck and re-plans shorter.
    private void logRefusalGiveUp(WwTile target, String why) {
        if (hasLoggedRefusalGiveUp) {
            return;
        }
        hasLoggedRefusalGiveUp = true;
        log.warn("ww refused walk toward ({},{},p{}) not re-clicked: {}; the executor's stall"
                + " handling takes over", target.x(), target.y(), target.plane(), why);
    }

    /**
     * The tile {@code leg} tiles (Chebyshev) from {@code from} on the straight line to
     * {@code target}; empty when {@code target} is on another plane or no farther than that. The
     * game's pathfinder takes the click, so the tile need not be one the line could walk.
     */
    static Optional<WwTile> shorterWalk(WwTile from, WwTile target, int leg) {
        int dx = target.x() - from.x();
        int dy = target.y() - from.y();
        int span = Math.max(Math.abs(dx), Math.abs(dy));
        if (from.plane() != target.plane() || leg <= 0 || span <= leg) {
            return Optional.empty();
        }
        return Optional.of(new WwTile(from.x() + dx * leg / span, from.y() + dy * leg / span,
                from.plane()));
    }

    // A tile-targeted ability's tile use normally consumes the target mode its
    // select opened, but not always: a select that missed or was refused, or
    // a run cancelled between select and use, leaves the targeting cursor up.
    // The client then spends the next interface click on cancelling it, so
    // e.g. the first bank close only clears the cursor and the bank stays open.
    // Neither the snapshot nor any RPC exposes target mode, so this runs the
    // client's own guard script, which cancels target mode only when it is
    // active and reports whether it was. Check and cancel happen in one client
    // call, so a consumed target mode is never touched. It runs a pause of at
    // least one tick after the tile use was queued, the same settle the select
    // gets before the tile use, so the use has been dispatched by then. It runs
    // on a cancelled walk too: it finishes what the walk started rather than
    // starting anything, and the executor still holds the character meanwhile.
    // Best effort: a failed call only costs the one eaten click.
    private void clearLeftoverTargetMode(AbilityFamily family) {
        long handle;
        try {
            handle = api.getScriptHandle(SCRIPT_TARGETMODE_CANCEL);
        } catch (RuntimeException e) {
            log.debug("ww target-mode cancel script unavailable: {}", e.toString());
            return;
        }
        if (handle == NO_SCRIPT_HANDLE) {
            log.debug("ww target-mode cancel script {} not acquired", SCRIPT_TARGETMODE_CANCEL);
            return;
        }
        try {
            ScriptResult result = api.executeScript(handle, null, null,
                    new String[] {SCRIPT_INT_RETURN});
            if (result != null && MapHelper.toIntList(result.returns())
                    .equals(List.of(TARGETMODE_WAS_ACTIVE))) {
                log.info("ww {} left target mode active after its tile use; cancelled it",
                        family.name());
            }
        } catch (RuntimeException e) {
            log.debug("ww target-mode cancel failed: {}", e.toString());
        } finally {
            releaseScriptHandle(handle);
        }
    }

    private void releaseScriptHandle(long handle) {
        try {
            api.destroyScriptHandle(handle);
        } catch (RuntimeException e) {
            log.debug("ww script handle {} not released: {}", handle, e.toString());
        }
    }

    // Surge moves 10 tiles and Dive moves the avatar off the walk the
    // executor is timing. Within ~12 of the goal, skip: overshooting forces a
    // re-plan that costs more than the walk would have.
    private boolean isWithinGoalGuard(LocalPlayer lp) {
        if (goal == null || goal.plane() != lp.plane()) {
            return false;
        }
        int distToGoal = Math.max(Math.abs(goal.x() - lp.tileX()),
                                  Math.abs(goal.y() - lp.tileY()));
        return distToGoal < ABILITY_GOAL_GUARD;
    }

    // The abilities this hop qualifies for, most preferred first: Dive for a
    // short hop it can reach, then Surge for a long near-straight one.
    private List<AbilitySlot> candidates(int dx, int dy, LocalPlayer lp) {
        List<AbilitySlot> out = new ArrayList<>(2);
        if (movement.allowDive() && isDiveHop(dx, dy) && isFarEnoughFromGoalToDive(lp)) {
            out.add(diveSlot);
        }
        if (movement.allowSurge() && isSurgeHop(dx, dy)
                && magicLevel(lp) >= SURGE_MIN_MAGIC) {
            out.add(surgeSlot);
        }
        return out;
    }

    // False when the player is within DIVE_MIN_GOAL_DISTANCE of the walk's
    // final goal tile, on any plane. With no goal there is nothing to measure,
    // so the other guards decide alone.
    private boolean isFarEnoughFromGoalToDive(LocalPlayer lp) {
        if (goal == null) {
            return true;
        }
        int distToGoal = Math.max(Math.abs(goal.x() - lp.tileX()),
                                  Math.abs(goal.y() - lp.tileY()));
        if (isDiveDistanceToGoal(distToGoal)) {
            return true;
        }
        log.debug("ww dive suppressed: {} tiles to the goal ({},{},p{}), walking instead",
                distToGoal, goal.x(), goal.y(), goal.plane());
        return false;
    }

    /**
     * True when {@code distToGoal} (Chebyshev tiles from the player to the walk's final goal
     * tile) leaves enough of the walk for a Dive: at least {@link #DIVE_MIN_GOAL_DISTANCE}.
     */
    static boolean isDiveDistanceToGoal(int distToGoal) {
        return distToGoal >= DIVE_MIN_GOAL_DISTANCE;
    }

    /** True when {@code (dx, dy)} is a hop Dive can land: 6..10 tiles, Chebyshev. */
    static boolean isDiveHop(int dx, int dy) {
        int dist = Math.max(Math.abs(dx), Math.abs(dy));
        return dist >= DIVE_MIN_TILES && dist <= DIVE_MAX_TILES;
    }

    /**
     * True when {@code (dx, dy)} is worth a Surge: at least 8 tiles, Chebyshev, and near-straight
     * so the fixed-direction dash stays on the path.
     */
    static boolean isSurgeHop(int dx, int dy) {
        int dist = Math.max(Math.abs(dx), Math.abs(dy));
        return dist >= SURGE_MIN_TILES && isNearStraight(dx, dy);
    }

    /**
     * True when the vector {@code (dx, dy)} lies close to one of the 8 compass directions:
     * near-cardinal when the minor axis is within {@code major / SURGE_STRAIGHT_TOLERANCE_DIVISOR},
     * near-diagonal when the two axes differ by no more than that. Exact cardinals and exact
     * diagonals always pass.
     */
    static boolean isNearStraight(int dx, int dy) {
        int adx = Math.abs(dx);
        int ady = Math.abs(dy);
        int major = Math.max(adx, ady);
        int minor = Math.min(adx, ady);
        boolean isNearCardinal = minor * SURGE_STRAIGHT_TOLERANCE_DIVISOR <= major;
        boolean isNearDiagonal = (major - minor) * SURGE_STRAIGHT_TOLERANCE_DIVISOR <= major;
        return isNearCardinal || isNearDiagonal;
    }

    // The ability's bar slot when it is bound, castable with what is worn, and
    // off cooldown, else empty. The loadout is checked on every fire, not at
    // scan time: a bound slot stands for SLOT_RESCAN_MS, and a weapon swap in
    // that window must not leave a melee-only ability armed.
    private Optional<BarSlot> readySlot(AbilitySlot slot, long now) {
        Optional<BarSlot> bar = resolveSlot(slot, now);
        if (bar.isEmpty() || !isCastableWithLoadout(bar.get().spec())) {
            return Optional.empty();
        }
        if (!isOffCooldown(slot, bar.get().spec(), now)) {
            return Optional.empty();
        }
        return bar;
    }

    private boolean isCastableWithLoadout(AbilitySpec spec) {
        if (!spec.isMeleeOnly() || hasBladedDiveLoadout()) {
            return true;
        }
        log.debug("ww {} bound but skipped: the worn loadout cannot cast it", spec.name());
        return false;
    }

    // The game's Bladed Dive gate: a melee (or Bladed-Dive-allowing) item in
    // the main hand, plus either another in the off hand or the special-effect
    // boots. The client's own check also lets a lone melee off-hand pass with
    // those boots; the game then refuses for want of a melee main hand, so the
    // main hand is required here. Anything unreadable counts as "cannot cast".
    private boolean hasBladedDiveLoadout() {
        if (!allowsBladedDive(wornItem(Equipment.Slot.WEAPON))) {
            return false;
        }
        if (allowsBladedDive(wornItem(Equipment.Slot.SHIELD))) {
            return true;
        }
        return itemParam(wornItem(Equipment.Slot.FEET), ITEM_PARAM_SPECIAL_EFFECT)
                == SPECIAL_EFFECT_BLADED_DIVE_BOOTS;
    }

    private boolean allowsBladedDive(int itemId) {
        return itemParam(itemId, ITEM_PARAM_MELEE_WEAPON) != NO_PARAM
                || itemParam(itemId, ITEM_PARAM_HELD_ALLOW_BLADED_DIVE) != NO_PARAM;
    }

    // The item id worn in one equipment slot, or NO_ITEM when the slot is
    // empty or the equipment inventory isn't published.
    private int wornItem(Equipment.Slot slot) {
        GameSnapshot snap = snapshotSource.get();
        if (snap == null) {
            return NO_ITEM;
        }
        try {
            return snap.inventories().byInvId(Equipment.INVENTORY_ID)
                    .flatMap(inv -> inv.items().stream()
                            .filter(it -> it.slot() == slot.index)
                            .findFirst())
                    .map(InventoryItem::itemId)
                    .orElse(NO_ITEM);
        } catch (RuntimeException e) {
            log.debug("ww equipment slot {} unreadable: {}", slot, e.toString());
            return NO_ITEM;
        }
    }

    // One int param of an item's cache definition, NO_PARAM when the item,
    // the definition, or the param is absent.
    private int itemParam(int itemId, String param) {
        if (itemId == NO_ITEM) {
            return NO_PARAM;
        }
        ItemType type;
        try {
            type = api.getItemType(itemId);
        } catch (RuntimeException e) {
            log.debug("ww item {} unreadable: {}", itemId, e.toString());
            return NO_PARAM;
        }
        if (type == null || type.params() == null) {
            return NO_PARAM;
        }
        return MapHelper.getIntOr(type.params(), param, NO_PARAM);
    }

    // Casts the ability from its bar slot. Both shapes land on the icon
    // component itself:
    //  - An untargeted ability (Surge) takes the slot's option 1, the same
    //    click and shape ComponentNode.interact(1) sends for a bar slot.
    //  - A tile-targeted ability (Dive) is selected into target mode and,
    //    a tick later, used on the tile. Option 1 on a Dive slot does not
    //    cast Dive: the game answers it with Bladed Dive's "This ability
    //    requires a melee weapon in your main hand." and nothing moves, even
    //    though the slot holds plain Dive. Select-then-use on the very same
    //    slot dives.
    // False when the walk was cancelled first, so its bar slot was never clicked.
    private boolean fireAbility(AbilitySlot slot, BarSlot bar, WwTile target, long now) {
        int hash = Interfaces.componentHash(bar.iface(), bar.comp());
        boolean isTileTargeted = slot.family().isTileTargeted();
        GameAction click = isTileTargeted
                ? new GameAction(ActionTypes.SELECT_COMPONENT, SELECT_COMPONENT_PARAM, NO_SUB_SLOT, hash)
                : new GameAction(ActionTypes.COMPONENT, ABILITY_CLICK_OPTION, NO_SUB_SLOT, hash);
        if (!queueUnlessCancelled(click)) {
            return false;
        }
        if (isTileTargeted) {
            // In full: with the select queued, the cleanup is owed its whole gap.
            sleepTicksInFull(SELECT_SETTLE_TICKS);
            queueUnlessCancelled(new GameAction(ActionTypes.SELECT_TILE, SELECT_TILE_PARAM,
                    target.x(), target.y()));
        }
        slot.markFired(now);
        log.info("ww {} fired toward ({},{}) via iface={} comp={}",
                bar.spec().name(), target.x(), target.y(), bar.iface(), bar.comp());
        return true;
    }

    // The ability's bar slot, re-scanning the bars once SLOT_RESCAN_MS has
    // passed since the last scan. A miss is retried after the same backoff
    // rather than latched, and a hit is re-checked on the same schedule:
    // bars and presets change mid-run.
    private Optional<BarSlot> resolveSlot(AbilitySlot slot, long now) {
        if (!slot.isScanDue(now, SLOT_RESCAN_MS)) {
            return slot.bound();
        }
        Optional<BarSlot> found = scanBars(slot.family().variants());
        if (slot.recordScan(now, found)) {
            logScanOutcome(slot.family(), found);
        }
        return found;
    }

    // Logs a scan whose outcome differs from the previous one, so a steady
    // hit or miss is reported once rather than every minute.
    private static void logScanOutcome(AbilityFamily family, Optional<BarSlot> found) {
        if (found.isPresent()) {
            BarSlot bar = found.get();
            log.info("ww {} slot resolved: {} on iface={} comp={}",
                    family.name(), bar.spec().name(), bar.iface(), bar.comp());
        } else {
            log.info("ww {} slot not found on any action bar; re-scanning every {} ms",
                    family.name(), SLOT_RESCAN_MS);
        }
    }

    // First bar slot showing any variant's icon, variants in preference order.
    private Optional<BarSlot> scanBars(List<AbilitySpec> variants) {
        for (AbilitySpec spec : variants) {
            OptionalInt sprite = iconSprite(spec.structId());
            if (sprite.isEmpty()) {
                continue;
            }
            for (int iface : ACTION_BAR_IFACES) {
                ComponentNode node = findSprite(iface, sprite.getAsInt());
                if (node != null) {
                    return Optional.of(new BarSlot(spec, node.interfaceId(), node.componentId()));
                }
            }
        }
        return Optional.empty();
    }

    private ComponentNode findSprite(int iface, int spriteId) {
        try {
            return api.components().in(iface).withSpriteId(spriteId).first();
        } catch (RuntimeException e) {
            log.debug("ww ability slot scan failed on iface={}: {}", iface, e.toString());
            return null;
        }
    }

    // The bar icon sprite named by a struct's icon param, or empty when the
    // cache can't answer (no cache attached, unknown struct, no such param).
    private OptionalInt iconSprite(int structId) {
        Integer cached = iconSpriteByStruct.get(structId);
        if (cached != null) {
            return OptionalInt.of(cached);
        }
        StructType struct;
        try {
            struct = api.getStructType(structId);
        } catch (RuntimeException e) {
            log.debug("ww struct {} unreadable: {}", structId, e.toString());
            return OptionalInt.empty();
        }
        if (struct == null || struct.params() == null) {
            return OptionalInt.empty();
        }
        int sprite = MapHelper.getIntOr(struct.params(), STRUCT_PARAM_ICON_SPRITE, NO_SPRITE);
        if (sprite == NO_SPRITE) {
            return OptionalInt.empty();
        }
        iconSpriteByStruct.put(structId, sprite);
        return OptionalInt.of(sprite);
    }

    // Off cooldown when past the wall-clock re-fire floor AND the ability's
    // cooldown-end varc is at or behind the client game cycle (the snapshot's
    // gameCycle, the same counter the get_game_cycle RPC reads). An unset
    // varc reads -1, so an ability never used this session reads ready. A
    // failed read counts as "on cooldown".
    private boolean isOffCooldown(AbilitySlot slot, AbilitySpec spec, long now) {
        if (slot.isWithinRefireFloor(now, spec.refireFloorMs())) {
            return false;
        }
        GameSnapshot snap = snapshotSource.get();
        if (snap == null) {
            return false;
        }
        try {
            return api.getVarcInt(spec.cooldownEndVarc()) <= snap.gameCycle();
        } catch (RuntimeException e) {
            log.debug("ww {} cooldown varc {} unreadable: {}",
                    spec.name(), spec.cooldownEndVarc(), e.toString());
            return false;
        }
    }

    private static int magicLevel(LocalPlayer lp) {
        for (Skill s : lp.skills()) {
            if (s.typeId() == MAGIC_SKILL_TYPE) {
                return s.actualLevel();
            }
        }
        return 0;
    }

    @Override
    public int interact(int objectId, WwTile tile, int optionIndex) {
        if (optionIndex < 0 || optionIndex + 1 >= ActionTypes.OBJECT_OPTIONS.length) {
            log.warn("interact: option index {} out of range for loc {}", optionIndex, objectId);
            return 0;
        }
        // The NXT engine's object DoAction takes (locTypeId, worldX, worldY) —
        // the same shape a manual click emits. We deliberately do NOT use the
        // scene interact handle: doors and stairs are published as
        // COMBINED_LOCATION_SECTIONs, which always carry interactId == -1, so a
        // handle lookup can never resolve them. We only need the loc's true
        // tile, which sections do carry. The transition's row tile is often the
        // stand tile or a corner of a multi-tile loc rather than its anchor, so
        // we match against the loc's whole footprint (see resolveLocTile).
        // The baked transition names the CLOSED loc (the world-map door, or the
        // stairs/ladder object). When that loc is not at the interact tile the
        // obstacle is no longer there to act on: an open door is a different
        // loc id, so a door we've already opened (or that spawned open) simply
        // isn't found. Every outcome but Found skips the interact, and the
        // executor advances to the next step, whose walk routes straight
        // through the open doorway. (A plane-change loc can't be "open"; if a
        // stairs loc were ever missing the following different-plane walk would
        // stall and trigger a re-plan, which is the correct failure mode.)
        Optional<WwTile> resolved = clickableLocTile(objectId, tile);
        if (resolved.isEmpty()) {
            return 0;
        }
        WwTile locTile = resolved.get();
        int actionId = ActionTypes.OBJECT_OPTIONS[optionIndex + 1];
        boolean isQueued = actUnlessCancelled(() -> {
            clickSink.accept(locTile);
            api.queueAction(new GameAction(actionId, objectId, locTile.x(), locTile.y()));
        });
        return isQueued ? 1 : 0;
    }

    /** The tile to click for the transition's loc, or empty (logged once) when there is none. */
    private Optional<WwTile> clickableLocTile(int objectId, WwTile tile) {
        switch (resolveLocTile(objectId, tile)) {
            case LocResolution.Found found -> {
                return Optional.of(found.tile());
            }
            case LocResolution.AlreadyOpen open -> log.info("interact: loc {} at row tile"
                            + " ({},{},{}) is already open (loc {} on the tile offers {});"
                            + " skipping, nothing clicked",
                    objectId, tile.x(), tile.y(), tile.plane(), open.openLoc().typeId(),
                    OPTION_CLOSE);
            case LocResolution.OutOfReach far -> logOutOfReach(objectId, tile, far.nearest());
            case LocResolution.Absent absent -> log.info("interact: loc {} absent at ({},{},{});"
                            + " assuming already open/removed, skipping",
                    objectId, tile.x(), tile.y(), tile.plane());
        }
        return Optional.empty();
    }

    @Override
    public void runChainStep(int kind, int a, int b, int c, int d,
                             int e, int f, int g, int h, int i) {
        // The executor resolves Wait / WaitInterface itself and pre-resolves a
        // ClickItem's worn-vs-backpack variant; only these kinds reach us.
        // DialogueAnswer is never baked into a chain: the executor sends it
        // itself when an option list is open inside a dialog zone.
        switch (ChainStepKind.fromWire(kind)) {
            case CLICK -> {
                // Generic ready-to-queue action: a=actionId, b..d=param1..3.
                // For a component click that is (COMPONENT, option, sub,
                // (iface<<16)|comp); the executor already gated the interface.
                log.info("ww runChainStep CLICK: action id={} p1={} p2={} p3={} (iface={})",
                        a, b, c, d, d >>> 16);
                GameAction click = new GameAction(a, b, c, d);
                if (tutorialHint.closeBefore(click)) {
                    queueUnlessCancelled(click);
                }
            }
            case CLICK_ITEM -> {
                // Executor chose the variant: a=iface, b=comp, c=option, d=sub
                // (slot fallback), e=special, f=carried item id. Map special to
                // COMPONENT_SPECIAL, else COMPONENT. For the backpack variant
                // (f != 0) the item's slot is dynamic, so resolve it live; the
                // baked d is only used if the item isn't found.
                int actionId = e != 0 ? ActionTypes.COMPONENT_SPECIAL : ActionTypes.COMPONENT;
                int hash = (a << 16) | (b & 0xFFFF);
                int subComponent = d;
                if (f != 0) {
                    int slot = backpackSlotOf(f);
                    if (slot >= 0) {
                        subComponent = slot;
                    } else {
                        log.warn("runChainStep CLICK_ITEM: item {} not in backpack; "
                                + "falling back to baked slot {}", f, d);
                    }
                }
                log.info("ww runChainStep CLICK_ITEM: actionId={} iface={} comp={} opt={} "
                        + "sub(slot)={} special={} item={} -> hash={}",
                        actionId, a, b, c, subComponent, e, f, hash);
                queueUnlessCancelled(new GameAction(actionId, c, subComponent, hash));
            }
            case DIALOGUE_SELECT ->
                dispatchDialogueSelect(a, b, c, d, DialogueAnswerText.decodeSelection(f, g, h, i));
            case DIALOGUE_ANSWER ->
                answerDialogue(DialogueAnswerText.decode(a, b, c, d, e, f, g, h, i));
            case CLICK_NPC -> clickNpc(a, new WwTile(b, c, d), e, f, g);
            default ->
                // Wait / WaitInterface are handled executor-side and never sent
                // here; a stray one is a producer/consumer drift — log, ignore.
                log.warn("runChainStep: unexpected host-side kind {} (ignored)", kind);
        }
    }

    private static final int MODAL_CHOICE_INTERFACE = 720;
    // Text and click components follow MODAL_CHOICE option order.
    private static final List<ComponentRef> MODAL_CHOICE_TEXT_REFS =
            Arrays.stream(new int[]{14, 21, 24, 27, 30, 33, 36, 39, 42, 45})
                    .mapToObj(comp -> new ComponentRef(MODAL_CHOICE_INTERFACE, comp))
                    .toList();
    private static final int[] DIALOGUE_OPTION_COMPS = {1, 20, 23, 26, 29, 32, 35, 38, 41, 44};
    // The legacy index path uses only the first nine click components per page.
    private static final int INDEXED_DIALOGUE_OPTIONS = 9;

    /** Selects a MODAL_CHOICE label when supplied, or uses the legacy index path. */
    private void dispatchDialogueSelect(int iface, int index, int perPage, int nextComp, String text) {
        if (!text.isEmpty()) {
            if (iface == MODAL_CHOICE_INTERFACE) {
                selectModalChoice(text);
                return;
            }
            log.warn("ww runChainStep DIALOGUE_SELECT: iface={} text='{}' unsupported; using index={}",
                    iface, text, index);
        }
        dispatchDialogueSelect(iface, index, perPage, nextComp);
    }

    private void selectModalChoice(String text) {
        List<String> optionTexts = readModalChoiceTexts();
        OptionalInt match = findDialogueOption(text, optionTexts);
        if (match.isEmpty()) {
            log.warn("ww runChainStep DIALOGUE_SELECT: iface={} text='{}' matched no option; options={}",
                    MODAL_CHOICE_INTERFACE, text, optionTexts);
            return;
        }
        int comp = DIALOGUE_OPTION_COMPS[match.getAsInt()];
        int hash = (MODAL_CHOICE_INTERFACE << 16) | comp;
        log.info("ww runChainStep DIALOGUE_SELECT: iface={} text='{}' -> comp={} hash={}",
                MODAL_CHOICE_INTERFACE, text, comp, hash);
        queueUnlessCancelled(new GameAction(ActionTypes.DIALOGUE, 0, -1, hash));
    }

    private List<String> readModalChoiceTexts() {
        Map<Integer, String> textByComponent = new HashMap<>();
        for (Component component : api.getComponents(MODAL_CHOICE_TEXT_REFS)) {
            // A hidden row can keep the label of an earlier chooser; it must never match.
            if (component != null && component.ifaceId() == MODAL_CHOICE_INTERFACE && !component.isHidden()) {
                textByComponent.put(component.compId(), component.text());
            }
        }
        return MODAL_CHOICE_TEXT_REFS.stream()
                .map(ref -> textByComponent.get(ref.componentId()))
                .toList();
    }

    private static OptionalInt findDialogueOption(String text, List<String> options) {
        String needle = Dialog.normalize(text);
        if (!needle.isEmpty()) {
            for (int i = 0; i < options.size(); i++) {
                if (Dialog.normalize(options.get(i)).contains(needle)) {
                    return OptionalInt.of(i);
                }
            }
        }
        return OptionalInt.empty();
    }

    // Select option `index` in dialogue interface `iface`. perPage/nextComp drive
    // multi-page dialogues; most teleport dialogues are single-page (index <
    // perPage), the only case exercised today.
    private void dispatchDialogueSelect(int iface, int index, int perPage, int nextComp) {
        int pp = perPage > 0 ? perPage : INDEXED_DIALOGUE_OPTIONS;
        int targetPage = index / pp;
        int optionOnPage = index % pp;
        // Advance to the target page first (best-effort, no inter-click wait —
        // single-page is the common path and needs none).
        for (int p = 0; p < targetPage; p++) {
            queueUnlessCancelled(new GameAction(ActionTypes.DIALOGUE, 0, -1, (iface << 16) | nextComp));
        }
        int comp = optionOnPage < INDEXED_DIALOGUE_OPTIONS
                ? DIALOGUE_OPTION_COMPS[optionOnPage] : 1;
        log.info("ww runChainStep DIALOGUE_SELECT: iface={} index={} -> page={} comp={} hash={}",
                iface, index, targetPage, comp, (iface << 16) | comp);
        queueUnlessCancelled(new GameAction(ActionTypes.DIALOGUE, 0, -1, (iface << 16) | comp));
    }

    // The origin of a transition with no loc (a charter ship's crewmember). An
    // NPC action targets a live server index, so it can't be baked into a CLICK;
    // resolve the nearest NPC with typeId in [firstTypeId, lastTypeId] on the
    // centre's plane within Chebyshev `radius`. No NPC (or a bad option) is a
    // no-op: the executor's next WaitInterface times out and the transition is
    // reported as a missing origin and routed around, like an absent loc.
    private void clickNpc(int optionIndex, WwTile centre, int radius,
                          int firstTypeId, int lastTypeId) {
        if (optionIndex < 0 || optionIndex + 1 >= ActionTypes.NPC_OPTIONS.length) {
            log.warn("ww runChainStep CLICK_NPC: option index {} out of range for npc {}..{}",
                    optionIndex, firstTypeId, lastTypeId);
            return;
        }
        Npc npc = resolveNpc(centre, radius, firstTypeId, lastTypeId);
        if (npc == null) {
            log.info("ww runChainStep CLICK_NPC: no npc {}..{} within {} of ({},{},{}), nothing clicked",
                    firstTypeId, lastTypeId, radius, centre.x(), centre.y(), centre.plane());
            return;
        }
        log.info("ww runChainStep CLICK_NPC: npc {} (index {}) at {},{} op {}",
                npc.typeId(), npc.serverIndex(), npc.tileX(), npc.tileY(), optionIndex);
        queueUnlessCancelled(new GameAction(
                ActionTypes.NPC_OPTIONS[optionIndex + 1], npc.serverIndex(), 0, 0));
    }

    // Pick the first open option whose text contains `answer` (case-insensitive,
    // markup-stripped). No list open, or no option matching, is a no-op: the
    // executor tries the zone's next answer on its next poll. Not Dialog.select:
    // it reads the list and clicks in one call, with no place between for the
    // cancel to be looked at.
    private void answerDialogue(String answer) {
        String needle = Dialog.normalize(answer);
        if (needle.isEmpty()) {
            log.info("ww runChainStep DIALOGUE_ANSWER: empty answer, nothing selected");
            return;
        }
        Optional<DialogOption> match = Dialog.options(api).stream()
                .filter(option -> Dialog.normalize(option.text()).contains(needle))
                .findFirst();
        if (match.isEmpty()) {
            log.info("ww runChainStep DIALOGUE_ANSWER: no open option contains '{}', nothing selected",
                    answer);
        } else if (actUnlessCancelled(match.get()::select)) {
            log.info("ww runChainStep DIALOGUE_ANSWER: selected option containing '{}'", answer);
        }
    }

    /** Sleeps {@code ticks} game ticks, or until the walk is cancelled; the executor polls next. */
    @Override
    public void sleepTicks(int ticks) {
        retryRefusedWalk();
        sleepFor(ticks, millis -> sleeper.sleepUnless(cancel::get, millis));
    }

    /** As {@link #sleepTicks}, but a cancel does not cut it short. */
    private void sleepTicksInFull(int ticks) {
        retryRefusedWalk();
        sleepFor(ticks, sleeper::sleep);
    }

    private void sleepFor(int ticks, Sleeper how) {
        if (ticks <= 0) {
            return;
        }
        sleepMillis(ticks * TICK_MS, how);
    }

    /**
     * Waits for {@code condition}, for up to {@code timeoutMs} or until the walk is cancelled.
     * Unlike {@link #sleepTicks} it never re-clicks a refused walk: this wait sits between two
     * clicks of one chain. The poll count bounds it too, so a stepped-back clock cannot extend it.
     */
    private boolean waitUnlessCancelled(BooleanSupplier condition, long timeoutMs) {
        long deadline = clockMs.getAsLong() + timeoutMs;
        long pollsLeft = timeoutMs / HINT_POLL_MS;
        while (!cancel.get()) {
            if (condition.getAsBoolean()) {
                return true;
            }
            if (pollsLeft <= 0 || clockMs.getAsLong() >= deadline) {
                return false;
            }
            pollsLeft--;
            sleepMillis(HINT_POLL_MS, millis -> sleeper.sleepUnless(cancel::get, millis));
        }
        return false;
    }

    private void sleepMillis(long millis, Sleeper how) {
        try {
            how.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            cancel.set(true);
            throw new WorldWalkerException("walk sleep interrupted", e);
        }
    }

    @Override
    public boolean shouldCancel() {
        return cancel.get();
    }

    @Override
    public void onEvent(WwEvent event) {
        eventSink.accept(event);
    }

    private LocalPlayer currentPlayer() {
        GameSnapshot snap = snapshotSource.get();
        return snap == null ? null : snap.self();
    }

    /**
     * The tile of the placed loc a transition names, or {@code null} when no such loc is in the
     * scene near the transition's row tile.
     *
     * <p>A candidate is a loc on the row tile's plane whose type or morph-resolved id is the
     * transition's object id and which is not flagged deleted. Doors and stairs arrive as
     * combined-location sections ({@code interactId == -1}), so neither {@code interactId} nor
     * the section flag is filtered on. The resolvedId arm is additive: a morph ("multiloc") loc
     * answers to both its base and its resolved id. A row naming a multiloc's base also matches a
     * loc published under one of the base's cache transforms, since a snapshot can carry only the
     * resolved child id (the Draynor Underworld portal, base 127139 over 127140/127141, read
     * absent on every use once that happened).</p>
     *
     * <p>The baseId arm covers a direct LOCATION row, whose {@code typeId} is not its loc id: the
     * server id rides in {@code interactId} ({@link Location#baseId()}). Without it a row naming a
     * multiloc base (a spirit tree, a balloon basket) matched nothing whenever the base's cache
     * transforms could not be read, and was logged absent and skipped beside the player.</p>
     *
     * <p>Distance is measured to the loc's footprint, not its anchor tile: the dataset's row tile
     * is often the stand tile or a corner of a multi-tile loc (a 4x4 cave entrance anchored two
     * tiles from its row). A footprint within {@link #LOC_FOOTPRINT_REACH} is the normal case;
     * anything out to {@link #LOC_FALLBACK_REACH} is still accepted, closest footprint first and
     * then closest anchor, so an exact-tile loc beats a neighbour. The returned tile is always the
     * loc's own anchor, which is what the {@code (typeId, worldX, worldY)} action targets.</p>
     *
     * <p>Doors are the exception to the fallback reach, because rooms share door ids. A candidate
     * is door-type when it is placed on a tile edge (a wall shape) or the transition's loc type
     * offers {@value #OPTION_OPEN}; it must lie within {@link #DOOR_REACH}. And when the closed
     * loc is no longer on the row tile but its open state is (a loc of the same name offering
     * {@value #OPTION_CLOSE}), the door has already been opened and nothing is matched at all.</p>
     */
    private LocResolution resolveLocTile(int objectId, WwTile tile) {
        GameSnapshot snap = snapshotSource.get();
        if (snap == null) {
            return new LocResolution.Absent();
        }
        Set<Integer> ids = transitionIds(objectId);
        List<Location> candidates = snap.locations().stream()
                .filter(loc -> (ids.contains(loc.typeId()) || ids.contains(loc.baseId())
                        || ids.contains(loc.resolvedId()))
                        && loc.plane() == tile.plane()
                        && !loc.isDeleted())
                .toList();
        if (candidates.isEmpty()) {
            return new LocResolution.Absent();
        }
        TransitionLoc closed = transitionLoc(objectId);
        List<LocMatch> matches = candidates.stream()
                .map(loc -> LocMatch.of(loc, closed, tile))
                .sorted(Comparator.comparingInt(LocMatch::footprintDistance)
                        .thenComparingInt(LocMatch::anchorDistance))
                .toList();
        LocMatch nearest = matches.getFirst();
        if (nearest.footprintDistance() > 0) {
            Optional<Location> open = openStateOnTile(snap, closed, tile);
            if (open.isPresent()) {
                return new LocResolution.AlreadyOpen(open.get());
            }
        }
        Optional<LocMatch> best = matches.stream().filter(LocMatch::isWithinReach).findFirst();
        if (best.isEmpty()) {
            return new LocResolution.OutOfReach(nearest);
        }
        logOffsetMatch(objectId, tile, best.get());
        Location loc = best.get().loc();
        return new LocResolution.Found(new WwTile(loc.tileX(), loc.tileY(), loc.plane()));
    }

    /**
     * The open state of {@code closed} placed on the row tile itself: a loc of another id whose
     * cache type offers {@value #OPTION_CLOSE} and, when the closed type has a name, shares it.
     * Empty when the transition is not openable or the cache cannot say.
     */
    private Optional<Location> openStateOnTile(GameSnapshot snap, TransitionLoc closed,
                                               WwTile tile) {
        if (!closed.isOpenable()) {
            return Optional.empty();
        }
        return snap.locations().stream()
                .filter(loc -> loc.tileX() == tile.x() && loc.tileY() == tile.y()
                        && loc.plane() == tile.plane()
                        && !loc.isDeleted()
                        && loc.typeId() != closed.objectId())
                .filter(loc -> cachedLocType(loc.typeId())
                        .filter(type -> hasOption(type, OPTION_CLOSE))
                        .filter(type -> closed.name().isEmpty()
                                || closed.name().equalsIgnoreCase(type.name()))
                        .isPresent())
                .findFirst();
    }

    /**
     * What the cache says about the transition's loc type. When it cannot answer (no cache
     * attached, a failed read, or an unknown id) the loc is taken as 1x1, unnamed and not
     * openable: a 1x1 guess degrades to anchor-tile matching, which the fallback reach still
     * covers, and a wall-shaped candidate is still held to {@link #DOOR_REACH}.
     */
    private TransitionLoc transitionLoc(int objectId) {
        return cachedLocType(objectId)
                .map(type -> new TransitionLoc(objectId, new LocSize(type.sizeX(), type.sizeY()),
                        Objects.requireNonNullElse(type.name(), ""), hasOption(type, OPTION_OPEN)))
                .orElseGet(() -> new TransitionLoc(objectId, LocSize.UNKNOWN, "", false));
    }

    /**
     * The ids a transition's loc may be published under: its own id and, for a multiloc base,
     * every transform the cache lists for it (a negative entry is "no loc" and is left out).
     */
    private Set<Integer> transitionIds(int objectId) {
        Set<Integer> ids = new HashSet<>();
        ids.add(objectId);
        cachedLocType(objectId).map(LocationType::transforms).ifPresent(children ->
                children.stream().filter(Objects::nonNull).filter(id -> id >= 0).forEach(ids::add));
        return Set.copyOf(ids);
    }

    /** Loc type {@code id} from the cache, or empty when the cache cannot answer. */
    private Optional<LocationType> cachedLocType(int id) {
        try {
            return Optional.ofNullable(api.getLocationType(id));
        } catch (RuntimeException e) {
            log.debug("interact: loc type {} unreadable ({}); treating it as unknown",
                    id, e.toString());
            return Optional.empty();
        }
    }

    /** True when {@code type} lists {@code option}, ignoring case. */
    private static boolean hasOption(LocationType type, String option) {
        List<String> options = type.options();
        return options != null && options.stream().anyMatch(option::equalsIgnoreCase);
    }

    /** True for the placement shapes that put a loc on a tile edge, as doors and gates are. */
    private static boolean isWallShape(int shape) {
        return (shape >= SHAPE_WALL_FIRST && shape <= SHAPE_WALL_LAST)
                || shape == SHAPE_WALL_DIAGONAL;
    }

    /** Logs the nearest candidate that lay past the reach its kind is allowed. */
    private static void logOutOfReach(int objectId, WwTile tile, LocMatch nearest) {
        Location loc = nearest.loc();
        String kind = nearest.isDoor() ? "door" : "fallback";
        log.info("interact: loc {} nearest match at ({},{},{}) is {} tile(s) from row tile"
                        + " ({},{},{}), past the {} reach of {}; rejected as a different loc,"
                        + " skipping",
                objectId, loc.tileX(), loc.tileY(), loc.plane(), nearest.footprintDistance(),
                tile.x(), tile.y(), tile.plane(), kind, nearest.reach());
    }

    /** Logs a match whose anchor tile is not the transition's row tile. */
    private static void logOffsetMatch(int objectId, WwTile tile, LocMatch match) {
        if (match.anchorDistance() == 0) {
            return;
        }
        Location loc = match.loc();
        LocFootprint fp = match.footprint();
        String reach = match.footprintDistance() <= LOC_FOOTPRINT_REACH ? "footprint" : "fallback";
        log.info("interact: loc {} matched at ({},{},{}) for row tile ({},{},{}); {}x{} footprint"
                        + " {} tile(s) away ({} reach)",
                objectId, loc.tileX(), loc.tileY(), loc.plane(), tile.x(), tile.y(), tile.plane(),
                fp.width(), fp.depth(), match.footprintDistance(), reach);
    }

    /** Blocks the calling thread for a number of milliseconds. */
    @FunctionalInterface
    interface Sleeper {
        void sleep(long millis) throws InterruptedException;

        /** As {@link #sleep}, but may return early once {@code isCancelled} answers true. */
        default void sleepUnless(BooleanSupplier isCancelled, long millis) throws InterruptedException {
            sleep(millis);
        }
    }

    /**
     * {@link Thread#sleep(long)}, taken in slices when it can be cancelled. The flag is polled
     * rather than the thread interrupted: an interrupt could land inside a request on the pipe.
     */
    private static final class ThreadSleeper implements Sleeper {

        /** Longest a cancelled sleep carries on. */
        private static final long CANCEL_POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(50);

        @Override
        public void sleep(long millis) throws InterruptedException {
            Thread.sleep(millis);
        }

        @Override
        public void sleepUnless(BooleanSupplier isCancelled, long millis) throws InterruptedException {
            long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
            long left = end - System.nanoTime();
            while (left > 0 && !isCancelled.getAsBoolean()) {
                TimeUnit.NANOSECONDS.sleep(Math.min(left, CANCEL_POLL_NANOS));
                left = end - System.nanoTime();
            }
        }
    }

    /**
     * The bridge's sources of randomness, time and sleep, injectable so tests can fix them.
     *
     * @param rng     movement-ability chance rolls and post-ability pauses
     * @param clockMs epoch milliseconds, for cooldown floors and bar re-scans
     * @param sleeper what {@link #sleepTicks} blocks on
     */
    record Pacing(RandomGenerator rng, LongSupplier clockMs, Sleeper sleeper) {
        Pacing {
            Objects.requireNonNull(rng, "rng");
            Objects.requireNonNull(clockMs, "clockMs");
            Objects.requireNonNull(sleeper, "sleeper");
        }

        /** A fresh default generator, the system clock and a real, cancellable sleep. */
        static Pacing system() {
            return new Pacing(RandomGenerator.getDefault(), System::currentTimeMillis,
                    new ThreadSleeper());
        }
    }

    /**
     * One movement-ability variant.
     *
     * @param name            display name, for logs
     * @param structId        the ability's cache struct, whose icon param names its bar sprite
     * @param cooldownEndVarc varc holding the game cycle its cooldown ends on
     * @param refireFloorMs   least wall-clock time between two fires, whatever the varc says
     * @param isMeleeOnly     true when the game refuses it without a melee loadout
     */
    record AbilitySpec(String name, int structId, int cooldownEndVarc, long refireFloorMs,
                       boolean isMeleeOnly) {
    }

    /**
     * A movement ability as the walker uses it: its variants in bar-scan preference order, the
     * chance an eligible walk fires it, and whether firing it needs a tile picked afterwards.
     */
    private record AbilityFamily(String name, List<AbilitySpec> variants, double fireChance,
                                 boolean isTileTargeted) {
    }

    /** Where a variant's icon sits: the component to click. */
    private record BarSlot(AbilitySpec spec, int iface, int comp) {
    }

    /** Per-run bar-slot and fire state for one {@link AbilityFamily}. */
    private static final class AbilitySlot {
        private final AbilityFamily family;
        private Optional<BarSlot> bound = Optional.empty();
        private long lastScanMs = NEVER_MS;
        private long lastFireMs = NEVER_MS;

        AbilitySlot(AbilityFamily family) {
            this.family = family;
        }

        AbilityFamily family() {
            return family;
        }

        Optional<BarSlot> bound() {
            return bound;
        }

        boolean isScanDue(long now, long rescanMs) {
            return lastScanMs == NEVER_MS || now - lastScanMs >= rescanMs;
        }

        /** Stores a scan result; true when it differs from the last one (or is the first). */
        boolean recordScan(long now, Optional<BarSlot> found) {
            boolean isChanged = lastScanMs == NEVER_MS || !bound.equals(found);
            lastScanMs = now;
            bound = found;
            return isChanged;
        }

        boolean isWithinRefireFloor(long now, long floorMs) {
            return lastFireMs != NEVER_MS && now - lastFireMs < floorMs;
        }

        void markFired(long now) {
            lastFireMs = now;
        }
    }

    /** A loc type's cache dimensions, before rotation. */
    private record LocSize(int sizeX, int sizeY) {
        /** The size assumed when the cache cannot say: the anchor tile alone. */
        static final LocSize UNKNOWN =
                new LocSize(LocFootprint.UNKNOWN_SIZE, LocFootprint.UNKNOWN_SIZE);
    }

    /**
     * The loc type a transition names, as far as the cache knows it.
     *
     * @param objectId   the transition's loc id
     * @param size       its cache size, or {@link LocSize#UNKNOWN}
     * @param name       its cache name, empty when unknown or unnamed
     * @param isOpenable true when its cache options include {@value #OPTION_OPEN}
     */
    private record TransitionLoc(int objectId, LocSize size, String name, boolean isOpenable) {
    }

    /** What {@link #resolveLocTile} made of a transition's loc. */
    private sealed interface LocResolution {

        /** A candidate within reach; {@code tile} is its anchor, the tile the action targets. */
        record Found(WwTile tile) implements LocResolution {
        }

        /** No closed loc on the row tile, but its open state {@code openLoc} is. */
        record AlreadyOpen(Location openLoc) implements LocResolution {
        }

        /** Every candidate lay past its reach; {@code nearest} is the closest of them. */
        record OutOfReach(LocMatch nearest) implements LocResolution {
        }

        /** No candidate of the transition's id on the row tile's plane, or no snapshot. */
        record Absent() implements LocResolution {
        }
    }

    /**
     * A candidate loc measured against a transition's row tile.
     *
     * @param loc               the placed loc
     * @param footprint         the tiles it covers at its rotation
     * @param footprintDistance Chebyshev distance from the row tile to the footprint
     * @param anchorDistance    Chebyshev distance from the row tile to the loc's anchor tile
     * @param isDoor            true when the candidate is held to {@link #DOOR_REACH}
     */
    private record LocMatch(Location loc, LocFootprint footprint, int footprintDistance,
                            int anchorDistance, boolean isDoor) {

        /** Measures {@code loc}, an instance of {@code closed}, against {@code tile}. */
        static LocMatch of(Location loc, TransitionLoc closed, WwTile tile) {
            LocSize size = closed.size();
            LocFootprint fp = LocFootprint.of(loc.tileX(), loc.tileY(), size.sizeX(), size.sizeY(),
                    loc.rotation());
            int anchor = Math.max(Math.abs(loc.tileX() - tile.x()),
                    Math.abs(loc.tileY() - tile.y()));
            boolean isDoor = closed.isOpenable() || isWallShape(loc.shape());
            return new LocMatch(loc, fp, fp.distanceTo(tile.x(), tile.y()), anchor, isDoor);
        }

        /** The largest footprint distance this candidate may lie at and still be the loc. */
        int reach() {
            return isDoor ? DOOR_REACH : LOC_FALLBACK_REACH;
        }

        boolean isWithinReach() {
            return footprintDistance <= reach();
        }
    }

    private static int chebyshev(Npc npc, WwTile tile) {
        return Math.max(Math.abs(npc.tileX() - tile.x()), Math.abs(npc.tileY() - tile.y()));
    }

    private Npc resolveNpc(WwTile centre, int radius, int firstTypeId, int lastTypeId) {
        GameSnapshot snap = snapshotSource.get();
        if (snap == null) {
            return null;
        }
        return snap.npcs().stream()
                .filter(npc -> npc.typeId() >= firstTypeId
                        && npc.typeId() <= lastTypeId
                        && npc.plane() == centre.plane()
                        && chebyshev(npc, centre) <= radius)
                .min(Comparator.comparingInt(npc -> chebyshev(npc, centre)))
                .orElse(null);
    }
}
