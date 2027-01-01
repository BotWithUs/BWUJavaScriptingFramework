# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project Overview

JBotWithUsV2 is a modular Java game scripting framework. It binds to a library-loaded C++ DLL through **two parallel transports**: a Windows named pipe (msgpack JSON-RPC, mutations + queries) and a shared-memory mapping (per-tick snapshot + event ring). Scripts are dynamically discovered via Java's `ServiceLoader` and each runs on its own platform thread (see *Script runner threads are platform threads* below).

Group: `com.botwithus` | Gradle 9.5 (Kotlin DSL) | Java 25 toolchain (auto-provisioned by Gradle) | JUnit 5

## This repository is public

`BotWithUs/BWUJavaScriptingFramework` is a **public** GitHub repo. Some sibling
projects are public too, but `NXTLibrary`, `BotWithUs-Launcher`,
`BotWithUs-Heartbeat` and the runtime forks are private.
Anything committed here is world-readable and stays reachable in history even
after deletion. Before adding a file, check it is none of the following:

- **Security audits, threat models, or vulnerability writeups.** A finding with
  a `file:line` and a repro is an exploitation roadmap. This includes
  regression-test javadoc that explains *how* a fixed flaw worked.
- **Protocol specifications for anything but the game wire.** The pipe + SHM
  contract below is a deliberate public API and belongs here. The heartbeat
  auth framing, the SDN envelope/bundle layout, and the licensing path do not —
  document those on the private side and keep public javadoc to the *contract*
  (what a method promises), never the *format* (byte layouts, opcodes).
- **Absolute paths** (`E:\...`), which expose the workspace layout, and
  **internal tracker URLs** (`trello.com/c/...`).
- **Planning docs and scratch notes.** These belong in the private
  `JBotWithUsV2-internal/` tree, which `.gitignore` covers alongside
  `claudedocs/`.

Naming a private sibling project is fine — that's how the cross-repo lockstep
below is documented. Describing its internals is not.

## Producer-side coupling

This repo is the **consumer** half of a tightly-coupled pair. The producer-side DLL is the `NXTLibrary` project, checked out as a sibling of this one in the same workspace (C++, freestanding, loaded into the game via our LoadLibrary). When changing anything that crosses the process boundary, grep both repos and update matching call sites in the same logical change:

- **Pipe name**: producer publishes `\\.\pipe\BotWithUs_<pid>`. Java side: `core/.../pipe/PipeClient.java` (`NAME_PREFIX`, `scanPipes`), `core/.../pipe/AgentPin.java` (which client to choose), all `new PipeClient(...)` callers.
- **SHM mapping**: producer publishes `Local\nxt_snapshot_<pid>`. Java side: `core/.../shm/Layout.java` (`MAPPING_NAME_PREFIX`), `SharedRegion`.
- **Wire protocol version**: `Layout.PROTOCOL_VERSION` (currently `25`) must equal `kProtocolVersion` in `NXTLibrary/src/ipc/SharedLayout.h` (and the `static_assert(nxt::ipc::kProtocolVersion == ..., ...)` in `NXTDebugger/src/attach/Session.h`, which moves in its own change and can lag this repo). `SharedRegion.open()` validates and refuses mismatched versions. `core/.../shm/LayoutWireOffsetsTest` pins the version, the row geometry, the moved offsets and `SNAPSHOT_SIZE` as hardcoded literals so a cap edit on either side of the wire makes the two disagree loudly. The opt-in `:core:producerHeaderDriftTest -Pbotwithus.producer.repo=<NXTLibrary checkout>` checks `Layout` against the header's own `static_assert`s and constants at the revision named in `ProducerHeaderDriftTest.BOUND_PRODUCER_SHA` (override with `-Pbotwithus.producer.rev=`); move that sha whenever the binding moves.
- **Open-interface flags** (v23): `openIfaceFlags[256]` (`Layout.SNAP_OPENIFACEFLAGS_OFFSET`) is index-parallel to `openIfaces[]`, one u8 per id; only `[0, openIfaceCount)` is meaningful. Bits 0-2 are the client's raw open type (0 modal, 1 overlay, 3 client-script child, 7 unknown), bit 3 is set when a client script opened it, bits 4-7 are reserved and ignored on decode. The **bit** layout lives on `api/.../snapshot/OpenInterface` (`TYPE_MASK`, `FLAG_CLIENT_OPENED`), the same one-home rule as `DynamicRegion`; scripts reach it through `GameSnapshot.openInterfaces()` / `openInterface(id)` and `OpenInterface.isModal()`. The type is kept raw rather than as an enum so a newly seen value is carried, not lost. Inserting the array moved every field from `_padAfterOpenIfaces` on by exactly 256 (`SNAPSHOT_SIZE` 411832); `Layout` derives the tail as one running chain, and `LayoutWireOffsetsTest` plus `GameSnapshotOpenInterfaceFlagsTest` pin the moved offsets as literals.
- **Dynamic regions** (v19): `GameSnapshot.dynamicRegion()` publishes the client's instance chunk-descriptor grid — the table that maps an instance tile back to the static tile it was copied from, so a static-baked navigation layer can path inside a player-owned house or a Dungeoneering floor. Byte offsets live in `Layout` (`DYNREGION_*`, `SNAP_DYN*`); the **bit** layout of a descriptor lives on `api/.../snapshot/DynamicRegion` because scripts decode it and `api` cannot depend on `core` — one home, not two copies. The snapshot-backed region is a flyweight over shared memory, so anything retaining it past the tick must copy it — prefer `DynamicRegion.copyOfStable(snapshot)`, which re-checks `publishSeq()` around the copy, over bare `copyOf(...)`: the grid is up to 64 KB read out of a live double-buffered mapping with no seqlock, and a half-stale grid resolves to plausible wrong tiles rather than failing. Two traps the javadoc is loud about and reviewers should stay loud about: origin/max are **mapsquares** while `gridW`/`gridH` are **chunks**, and `maxMapX`/`maxMapY` bound the loaded window rather than the resolvable grid.
- **Entity names, morphs and run state** (v24): `PlayerEntry` 32 → 48 adds a `char[16]` UTF-8 `name` (`Layout.PLAYER_NAME_OFFSET`) plus `FLAG_NAME_TRUNCATED` in the flags byte; `NpcEntry` 40 → 48 adds `activeTypeId` and a per-instance `combatLevel`; `LocalPlayer` 552 → 560 adds `runEnergy`/`runWeight`. Every field from `npcs` on moved. Traps to keep loud:
  - **An empty player name means "not known yet"**, not "no name": the client writes it while decoding appearance, and some in-world players read empty. The players query maps it to `null` so no name filter matches it, not even `named("")`. Names can carry U+00A0 (the client's cp1252 0xA0); the players query folds it to a space on both sides via `EntityQuery.normaliseName`, while `name()` returns the raw string.
  - **`Npc.typeId()` is the base id; name, options, combat level and `isClickable` come from `activeTypeId`** (falling back to the base). Before v24 the host resolved them from the base, so morphing NPCs (Xenia 9633 → 11476) read a null name. `withId`/`withGameval` match either id. `isHidden()` is `activeTypeId == -1 && typeId != -1`; a row with neither resolved is unresolved, not hidden. `combatLevel()` prefers the wire value (`0` is real) and only falls back to the definition on a record built with a pre-v24 constructor (`COMBAT_LEVEL_UNKNOWN`).
  - **`0` always means an empty bar**: out of the world there is no `LocalPlayer` to read it from, because `self()` is null. `runWeight` is not independently verified.
  - The new RPC `get_player_appearance` (`GameAPI.getPlayerAppearance`) is additive and maps each agent refusal string to an `AppearanceStatus`; the argument refusal throws `IllegalArgumentException` instead. Its slots are in **client order, not wearpos**.
  - The component map gained `visible`, `visible_global`, `slot_flags`, `parent_global` and the layer scroll keys (additive, no bump of its own), and `hidden` now means `visible ? 0 : 1` for every category. `ComponentQuery.visible()`/`hidden()` partition on `visible_global`. An absent `visible`/`visible_global` (an agent older than the keys) is derived from `hidden` rather than read as `false`, or `visible()` would match nothing.
- **Entity facing** (v21): `Npc` / `Player` / `LocalPlayer` carry an `Orientation` decoded from a `u16` on each row (`Layout.NPC_ORIENTATION_OFFSET` / `PLAYER_ORIENTATION_OFFSET` / `LP_ORIENTATION_OFFSET`). `0xFFFF` is unknown; anything else outside `0..16383` is a producer bug that the decode path (`OrientationWireDecoder`, one per `SharedRegion`) turns into unknown plus one WARN per session. It never throws out of a snapshot read, while `new Orientation(bad)` does throw. The zero offset `Orientation.NORTH_RAW = 8192` comes from static analysis and awaits a live check. Compare facings with `isSameFacingAs` (one-unit tolerance), never `equals`: the client's conversion truncates, so an angle can read back one unit short.
- **Server tile** (v25): `Player` and `LocalPlayer` carry `serverTileX`/`serverTileY`/`serverPlane` (`Layout.PLAYER_SERVERTILE*` / `LP_SERVERTILE*`), i16/i16/i8. `tileX`/`tileY` stay the *visual* tile, where the entity is drawn; the server tile is where it is going, leading by 1 to 3 tiles on a running player. -1 in all three is unreadable, and is always the value on the beta client channel. Out of the world `self()` is null, so 0 never passes for a tile. NPC rows do not carry the fields.
- **Entity reads** (v25, additive over the pipe): `get_overhead_text`, `get_headbars` and `query_hint_arrows` bind to `GameAPI.getOverheadText` / `getHeadbars` / `queryHintArrows`, each returning `EntityRead<T>` so a refusal (`EntityReadStatus`, including `channel_unsupported` on the beta channel) stays apart from "silent" or "none", `isTruncated()` carries the `truncated` key of the reply, and `refusalText()` keeps what the agent said. An `"<method>:"` argument error throws `IllegalArgumentException`; a dead pipe propagates. `Npc`/`Player.getOverheadText()` / `getHeadbars()` and `api.hintArrows()` collapse a refusal to empty, documented. Three traps: the overhead predicate is the `text` key being non-nil, because `MapHelper.getString` reads nil as `""`; `Headbar.value` already is the interpolation's end, so there is no `valueEnd`; only a tile arrow's `tileX`/`tileY` mean anything (`HintArrow.hasTile()`), so `near`/`onTile`/`nearest` match tile arrows only and NPC or player arrows are found with `targetingNpc`/`targetingPlayer`.
- **The snapshot's three clocks** (v18): `GameSnapshot.serverTick()` is the 600ms server tick and the one scripts should pace against; `gameCycle()` is the client's ~20ms counter and the unit `Projectile.startCycle()`/`endCycle()` use; `publishSeq()` is the producer's republish counter — same cadence as `gameCycle()` but a different number space, so never compare them. `publishSeq()` was called `tickId()` through v17, and pacing off it ran ~30x fast.
- **Whether a local player exists**: `GameSnapshot.self()` is non-null only at `gameState == 30 && ownIndex >= 0` (plus a non-negative self `serverIndex`), the rule the native and Python hosts apply. A current agent publishes `ownIndex` `-1` and self `serverIndex` and server tile `-1` outside the world, including before its first publish (NXTLibrary #58). An older v25 agent can still be attached: its self block is zero-filled outside the world, and its unpublished frame is all zero, so `ownIndex` alone reads a valid-looking `0`. Every agent can publish state `30` with `ownIndex` `-1` during login. `ownIndex()` stays the raw wire value, so anything testing it directly needs the state check too. `WorldWalkerCallbackBridge.readPosition` is the one site that still fabricates a tile: the WorldWalker callback has no way to say "absent", so it answers `(0,0,0)`, and `GameAPIImpl.runWalk` refuses to start a walk with no player for that reason.
- **Event-type discriminators**: `Layout.EVT_*` mirrors `kEvent*` enum in `NXTLibrary/src/ipc/Events.h`. Decoder switch arms in `EventRingReader` must cover every type the producer emits.
- **Wire body shapes**: each `api/.../event/*Event.java` constructor mirrors a POD struct in `NXTLibrary/src/ipc/Events.h`. Field order is load-bearing for the byte-offset decoders.
- **Snapshot field offsets**: `Layout.SNAP_*` / `LP_*` / `NPC_*` / `PLAYER_*` / `LOC_*` mirror `NXTLibrary/src/ipc/SharedLayout.h`. Static_asserts on the C++ side will catch divergent strides at compile time, but the Java side is untyped — keep the offset constants in lockstep.
- **RPC method names + param shapes**: each `rpc.callSync(<name>, ...)` in `GameAPIImpl` (and its `domain/*API` mixin partials) matches a handler in `NXTLibrary/src/rpc/Handlers.cpp`. New RPCs land in both files together. Note the component query surface: `get_component` + `get_interface_tree` decode through the shared `GameAPIImpl.decodeComponent`, both surfaced via the `api.components()` facade (`api/.../component/`). The component map carries a stable `category` code (producer's `WireCategory` → `ComponentType`); it is **additive over the RPC pipe**, so it does **not** bump `PROTOCOL_VERSION` (that gates only the SHM snapshot layout). A producer predating `category` decodes to `0` → `ComponentType.UNKNOWN`.
- **Key triggers** (`ActionTypes.COMPONENT_TRIGGER` 5003, trigger type 10): `param3` is `KeyStroke.packed()` = `(int16 keyCode << 16) | uint16 keyChar`, unpacked by `DispatchComponentTrigger` in `NXTLibrary/src/game/Actions.cpp`. On the raw wire a bare key code is read as a *character* (`84` types a `T`), so `fireComponentTrigger` keeps its documented key-code form by normalising a key-trigger `arg` with a zero high half to `(arg << 16)` (`KeyStroke.keyTriggerArg`) and passing a packed one through; `fireKeys` sends packed strokes unchanged. Printable characters travel in the char half (`KeyStroke.character(c)` = `(-1, c)`); Enter/Backspace/Escape travel in the code half (`(84|85|13, 0)`). `api.inputDialog()` (`api/input/InputDialog`) targets MESLAYER **1469:4**, not 1469:0, which has no triggers. It reads the mode from varc 5 and the text from varc-string 2506, and it validates against the per-mode limits before typing. Additive: no `PROTOCOL_VERSION` bump.
- **Per-item obj vars**: `get_obj_vars` (RPC, `GameAPIImpl.getObjVars` → `GameAPI` / `InventoryContainer.getSlotVars`/`getAllSlotVars`) returns `{slots:[{slot, vars:[{id,value}]}]}` for a container's items — the per-instance `ObjVarDomain` state (augmentation XP, charges). `EVT_OBJ_VAR_CHANGE` (13, `ObjVarChangeEvent`, body `{invId,slot,varId,oldValue,newValue}`) reports per-slot value changes. Producer: `Handle_GetObjVars` + `EmitObjVarChanges` in `NXTLibrary`. Both **additive** — no `PROTOCOL_VERSION` bump (new event type + new RPC; the SHM snapshot layout is unchanged).
- **Debug drawing** (`api/draw/`, `api.draw()`): the nine `debug_draw_*` / `highlight_component` handlers in `NXTLibrary/src/rpc/Handlers.cpp`, bound by `core/impl/DrawCodec.java` (encode/decode) and `GameAPIImpl`'s `DrawAPI` methods. **Additive over the RPC pipe — no `PROTOCOL_VERSION` bump**; the overlay store is not in shared memory. Caps are mirrored into `api/draw/DrawLimits.java` from `NXTLibrary/src/overlay/DrawTypes.h` (`kMaxDrawCmds`, `kMaxKeyChars`, `kMaxTextSlots`, `kPolySlotPoints`, `kMaxDrawCoord`, `kMaxDrawExtent`, `kMaxResolveTargets`) plus `kDrawBatchMax` in `Handlers.cpp` — change a cap on the producer and change it here in the same logical change. Four wire behaviours the API is deliberately loud about rather than smoothing over, because each one lets a naive wrapper lie to a scripter:
  - **`debug_draw_set_batch` reports per-item refusals inside a *successful* reply** (`{count, dropped, error}`, first error only). `DrawFrame.flush()` returns that as `DrawBatchResult` and `close()` logs a WARN when anything was dropped. It never throws **for a refused command** — a debug overlay must not be able to take a script's tick down — but a *transport* failure does propagate, because that is a dead pipe rather than a failed drawing, and swallowing it would hide it. See the bullet below for what that leaves behind. Note the batch *does* hard-error on an over-size `items` array and on a malformed item, which `NXTDebugger/wire/PROTOCOL.md` ("does not fail") does not say.
  - **The batch cap is 256.** `DrawFrame` splits at `DrawLimits.MAX_BATCH_ITEMS` rather than truncating or refusing, because the producer rejects an over-size batch whole and would lose the part that fit. `GameAPIImpl.drawSetBatch` refuses an over-cap list outright — the split belongs to the frame.
  - **An envelope error from `debug_draw_set_batch` does NOT mean nothing drew.** `ApplyBatchItem` calls `overlay::Set` per item *as it walks the array*, so the two error paths are not alike: `items > 256` returns before the loop (store clean), but a structurally malformed item at index N aborts the call with items `0..N-1` already stored and no count in the reply. Splitting sharpens it — a failure in sub-batch 2 means sub-batch 1 is entirely drawn. `DrawFrame.flush()` therefore **keeps** its pending commands on failure (keys stay in hand; re-flushing is safe because a key replaces) and logs a WARN naming how far it got; `draw.list()` reports what is retained and `draw.clearAll()` removes it without needing keys. **The malformed-item path is unreachable from this encoder** and `DrawCodecTest` proves it rather than defending against it: `ForEachParam` (`MsgPack.h`) fails only on a non-map item, a non-string key, or an unskippable value — an unknown key is *skipped* and every value-type mismatch is a soft `dropped` — and a sealed `DrawCommand` through `DrawCodec.encode` cannot produce any of the three. Do not add defensive handling here; extend that test instead.
  - **`debug_draw_list`'s `ttl_ms` is *remaining*, not what you sent.** Named `DrawEntry.remainingTtlMs()` so the asymmetry is in the signature. Its `text` field carries a **component's label** as well as a text command's words, and a fixed-point caption arrives already formatted — the producer does the formatting because the wire cannot carry a float back.
  - **`z` used to be the one limit the producer did not enforce. It is now enforced on both sides, and this entry is the record of the change.** Through phase 1 `ResolveStyling` narrowed with a plain cast, so `z(100000)` was *silently truncated* to `-31072` and repainted in a different order — no error, no `dropped`, nothing in `debug_draw_list` to show for it. The producer now range-checks it (`z must be -32768..32767`) and gives `color` the same treatment. `DrawLimits.MIN_Z`/`MAX_Z` are still validated in `DrawStyle`'s compact constructor, and that is still worth having — it moves the failure to the call site with a stack trace instead of a round-trip — but it now *agrees with* a producer refusal rather than substituting for a missing one. `LiveHighlightSmokeTest.anOutOfRangeZ_isRefusedByTheProducerRatherThanNarrowed` is what keeps this paragraph true rather than remembered; it was stale here, in `DrawLimits.MIN_Z`'s javadoc, in `DrawStyle`'s error message and in `DrawCommandTest` for one release before anyone checked.
  - **Two different counters are called `dropped`.** `DrawStats.dropped()` is the store's process-lifetime counter and an over-long key, an out-of-range coordinate or a malformed command never reach it (`DrawStore.cpp` returns before `g_dropped`). `DrawBatchResult.dropped()` is per-call and *does* count all of those, because `ApplyBatchItem` tallies every non-OK status whatever the reason. Same name, different scope, different membership — say which one you mean.
  - **Captions are three spellings of one payload, and the host makes two of them unrepresentable rather than validated.** `text` (text commands), `label` (component highlights) and `value`+`decimals` (fixed point, because the wire has no float) are mutually exclusive, and a caption or a `font` on a shape is refused outright — `only text and component commands take text, label or value` / `take a font`. So `font` lives on `DrawCaption`, **not** on `DrawStyle`, and a caption lives only on the two captioned variants: `draw.rect(...).font(...)` does not compile, and there is no second caption slot to fill. The producer spec warns callers who build from a shared style object to strip `font` for the shapes; this host has nothing to strip, and `DrawCodecTest.shapes_encodeNoCaptionAndNoFont` is the guard on that placement. `DrawFont` is a style **name** (`normal`/`small`/`large`/`heading`), never a size — the producer owns the size table.
  - **`highlight_component`'s auto key is `comp:<iface>:<comp>`.** `DrawCommand.ComponentTarget.autoKey` computes it host-side so `submit()` can answer the key before the round-trip; `LiveDebugDrawSmokeTest` asserts it against the producer rather than assuming it.
  - **The three world highlights are bound, and they are the reason `DrawCommand` is split into `Primitive` and `Highlight`.** `highlight_entity` / `highlight_tile` / `highlight_area` back `draw.npc/player/self/tile/area(...)` via `DrawAPI.drawHighlight` + `drawHighlights`, encoded by `DrawCodec.encodeHighlight` / `highlightMethod`. **`highlight_component` is deliberately NOT bound**: `DrawKind.COMPONENT` is spellable on `debug_draw_set`, so `draw.component(...)` already gets the same per-tick re-resolution *and* can ride a batch, which the semantic call cannot. Binding it would add a second, strictly worse spelling.
    - **A highlight cannot be batched, and the type system is what says so.** `debug_draw_set_batch` applies `debug_draw_set` items, whose `kind` cannot name `entity` or `tile` (`ParseDrawKind` omits both on purpose). `drawSetBatch` therefore takes `List<DrawCommand.Primitive>`, so a batched highlight is a compile error rather than a producer-side `unknown kind`. `DrawFrame` still accepts both families: it batches the primitives and sends one `highlight_*` call each, which is why its javadoc no longer claims "one round-trip" unqualified.
    - **A refused highlight is counted, not thrown, inside a frame** — the contract a frame already gave for a refused primitive, and the reason `RpcRemoteException` exists. A highlight is its own call, so the producer reports a refusal as an error envelope rather than a `dropped` count; `GameAPIImpl.sendOneHighlight` catches *that subclass only*, so a dead pipe still propagates instead of becoming a silent `dropped`.
    - **Auto keys are contract and the entity ones carry no padding**: `npc:<index>`, `player:<index>`, bare `self`, `tile:<x>:<y>:<plane>`, `area:<x>:<y>:<w>:<h>:<plane>`. The plane and the extent are in the tile/area keys because a key is an identity and a set *replaces* — two tiles on different floors are two tiles. A stale producer comment above `Handle_HighlightEntity` still says `npc:<index>:0`; the code and `PROTOCOL.md` do not, and `LiveHighlightSmokeTest` is what decides between them.
    - **The tile helpers speak TILES; a `space: "world"` primitive speaks sub-tiles.** `draw.tile(key, 3200, 3200)` sends `3200`, while `draw.rect(...).world()` at the same place sends `3200 * SUBTILE_SCALE`. The producer's handler is the one place the two meet. `DrawLimits.MAX_WORLD_TILE` is derived from `MAX_WORLD_COORDINATE` rather than written down, so the two cannot disagree.
    - **`plane` is honoured by refusal for tile and area, and entity is the exemption.** The producer's only ground-height source is the local player's elevation, so a tile or area on another floor is accepted, stored, and resolves `unavailable` — it draws nothing. An entity carries its own height, reads its *fractional* scene position (so it tracks smoothly rather than jumping a tile), and sends no `plane` at all. That asymmetry is why `draw.npc(...)` is the thing to reach for and why the encoder omits `plane` for an entity rather than sending one the producer ignores.

  **`DrawSpace.WORLD` works as of the phase-3 producer**, and the signatures shipped before it did without needing to change — which is what putting the field on the wire early bought. The live test that pinned the old rejection is what noticed: it was an `assertThrows`, so the feature landing made it fail. It has been repointed at `poly`, which world space still refuses (its points live in a side slot with no room for a projected copy), so the "an unsupported space fails with its *own* message" property keeps a subject; the positive case is asserted separately. **Two coordinate bounds now, not one** — `DrawLimits.MAX_SCREEN_COORDINATE` (2^20) gates what a screen command sends *and* what a world command projects to a tick later, while `MAX_WORLD_COORDINATE` (2^23) gates what a world command sends. The world bound is the whole `int16` tile space at `SUBTILE_SCALE`, so a tile read from a snapshot can never exceed it; one bound for both would have refused everything past tile 4096 for failing a limit about pixels. **That known gap is now closed**: `draw.npc/player(...)` used to mark a *position* rather than an entity and sent no `plane`, so a box stayed put when the NPC walked and an upstairs NPC was marked on plane 0. They now send `highlight_entity` and track. The promise their javadoc made — that binding the semantic highlights would change *what they send* rather than *how they are called* — held: the names and arguments are unchanged, and only the return type moved (to `HighlightBuilder`, which drops `screen()`/`world()`/`closed()` because a highlight has no such choice). `drawClearAll()` is pinned to `scope: "mine"` and the producer's `"all"` is deliberately unreachable from a script.
- **`script.context` broker publish (Phase 4 — `JBotWithUsV2` is now a *producer* on the broker)**: `core/impl/ScriptContextChannel.java` posts `_debug.publish({topic: "script.context", data: {script, connection?, t_us, kind, ...}})` over the existing `RpcClient`. `kind` is one of `"state"` / `"trace"` / `"annotation"`; the lifecycle state alphabet (`STARTING`/`RUNNING`/`STOPPED`/`CRASHED`, plus the stop-escalation states `STALLED`/`REVOKED`/`ABANDONED`) is enforced by `core/runtime/ScriptRunner.java`'s constants. Adding a state is additive — the debugger falls through to a default colour for anything it doesn't know — but give it a colour in `NXTDebugger/src/panels/ScriptContextPanel.cpp`'s `StateColor()` in the same change. Wire-mirrored by `NXTDebugger/src/panels/ScriptContextPanel.cpp` (decode) and `JBotWithUsV2/api/debug/ScriptContextPublisher.java` (producer interface). Additive over the RPC pipe; does **not** bump `PROTOCOL_VERSION`. Its `_debug.publish` replies are ordinary replies; the one topic this host *subscribes* to is `ui.event` (next bullet).
- **Plugin UI (`ui.*`, `api.gameUi()`)**: the twelve `ui.*` verbs in `NXTLibrary/src/rpc/UiHandlers.cpp` (spec: `NXTLibrary/docs/PUBLIC_PROTOCOL.md` §6.12, push topic §7.3), bound by `core/impl/UiCodec.java` (every wire key), `core/impl/GameUiBinding.java` (calls, ownership, event routing) and the `api/gameui/` types. Caps mirrored in `api/gameui/UiLimits.java` from `UiRegistry.h` / `UiHandlers.cpp` / `PluginUi.h`. **Additive over the RPC pipe — no `PROTOCOL_VERSION` bump.** Things to keep true:
  - **Ownership is per pipe on the agent and per owner here.** Every script on a client shares one connection, so `ui.destroy_all` from the host would destroy every script's UI. The host never sends it. `core/impl/UiOwnership.java` records which owner made each handle. The owner is the `ScriptGate` tag of a script thread, else the `ManagementCallerTag` of a management-script thread (`<mgmt:Name#run>`, one owner per *run*; one process-wide instance created in `CliContext` and read by every connection), else the host. Only the host (no script at all) may act on any handle; a management script is an owner like any other.
  - **Release is per run, not per name.** `ScriptRunner` and `ManagementScriptRunner` take a run id from `ScriptUiLifecycle.runIds` and call `opened(owner, run)` before `onStart`, `released(owner, run)` on stop, crash and `onStart` throw, and again on revoke (a revoked script never reaches its own cleanup). A release naming a run older than the owner's current one is a no-op (`UiOwnership.closeRun`): a reload can leave a quarantined run alive, register a fresh run over it, and only then let the old run's cleanup finish, which by name would destroy the fresh run's components and close it. Management owners carry the run in their name as well, because a connection added mid-run never saw the run open. A revoked management run is recorded on the tag (`ManagementCallerTag.revoke`), so its creates are destroyed on every connection, including ones added after the revoke. Release *closes* the owner first, then destroys its handles one `ui.destroy` at a time, newest first, **as the host** (`GameUiBinding.asHost` clears the thread's tags, so the gate neither parks nor refuses those calls). Each handle is untracked only after its own attempt, and any `RuntimeException` on one does not stop the rest. A `ui.create` whose reply lands after its owner closed or was revoked is destroyed at once, as the host, and fails with `GameUiBinding.RELEASED`; the closed check and the record share `UiOwnership`'s lock, so it cannot slip between. `opened` reopens a closed owner for its next run. Wired at `CliContext.wireScriptGate` and `JBotApplication` (`gameAPI.gameUiLifecycle()`), and for management scripts in `CliContext.initManagementRuntime` as a fan-out over every connection. A new composition root must wire both. Wiring tests: `ScriptGameUiReleaseTest`, `ManagementGameUiReleaseTest`; the binding's holes: `GameUiLifetimeTest`.
  - **Connection reset.** `RpcClient.addConnectionResetListener` fires after `reconnect` swaps the transport, **inside `pipeLock`**, so no call can reach the new pipe and then be forgotten by the reset (listeners must not make calls). The agent destroyed everything the old pipe made, so `GameUiBinding.onConnectionReset` forgets all of it (Jagex lookups included), tells each owner's listeners `destroyed` / `connection_reset` (a host-made reason, `UiEvent.REASON_CONNECTION_RESET`), and starts a new **handle epoch** (`UiHandleSpace`): a script-visible handle is the agent's number with a 16-bit epoch in the top bits, equal to the agent's number until the first reset. A stale handle is refused (`GameUiBinding.STALE`) without reaching the agent, so an old `Canvas` can never act on a component a restarted agent numbered the same.
  - **A script can touch only its own handles**, refused host-side with `GameUiBinding.NOT_YOURS`. `ui.list` is narrowed to the caller. Jagex handles are deduplicated per connection by the agent, so they are shared and never destroyed by the host.
  - **`ui.event` needs `_debug.subscribe`**, sent lazily via `RpcClient.subscribeTopic` and re-sent after `reconnect`; a re-subscribe that fails after a reconnect calls the binding back so its next call subscribes again. A refusal fails `onEvent` (as `UiRefusedException`) but not a create, which logs it and retries on the next call. The agent allows 4 subscriptions per connection.
  - **Pushes are delivered, never dropped, and one script cannot stall another's.** `RpcClient` routes a `{topic, data}` frame (no `id`) to its topic's handler whether the idle reader or a caller waiting for its own reply reads it, on one ordered platform thread (`rpc-push`) outside `pipeLock`. For `ui.event` that handler only routes: each owner has its own lane (`UiEventDispatcher`, one platform thread `ui-event-<owner>` with a 256-event queue that drops with a WARN; a released owner gets no new lane), and the listener runs as **exactly** its owner: `GameUiBinding.runAs` sets both tags for every kind of owner and restores the thread's own afterwards. Neither `rpc-push` nor a lane inherits thread-locals (`inheritInheritableThreadLocals(false)`): both are created lazily by whatever thread routes first, often a script thread waiting on a reply, and inheriting made every later listener act as that script. A listener runs concurrently with the script's `onLoop`, and one that never returns holds its lane with no watchdog (contract on `GameUi.onEvent`). The pipe is `PIPE_TYPE_BYTE`: `PipeClient.readFrame` reads exactly a header and a body per frame, and `PipeFrameReaderTest` + `RpcClientPushDeliveryTest` (a real byte-mode pipe) pin several frames per write and a frame split across writes.
  - **Unrepresentable, not validated**: the interaction configs (`op_config`, `drag_config`, `target`…), category `0` (`UiPlacement`), editing a Jagex component (`JagexComponent` has no setter), a `*_pc` without its pixel value. Ranges are left to the agent, whose refusal reaches the script verbatim as `UiRefusedException`; a dead pipe stays an `RpcException`.
  - **Interactive types (P2, NXTLibrary `a17edc41`)**: button, check, list (`ListBox`, to stay clear of `java.util.List`), input_field, slider, combo_field, panel, grid, each a `UiType` constant, a `*Props` class, a component class (all extending the package-private sealed `InteractiveComponent`) and a `GameUi.create*` pair. Props that must travel together are one method (`SliderProps.range(min, max, step, ticks)`), and props the agent refuses as not supported yet (check label, panel spacing, grid layout, `vis_mode`) have no method. Readback adds `UiReadback.isEnabled` and a sealed `UiWidgetState` per type, decoded by `UiCodec.decodeWidget`; `InputFieldState.isRendering` is the agent's `renders` and is often `false` on 951-4 (an agent field does not draw until a background sprite is known). Expose that, never hide it.
  - **Hooks** (`UiHook`, wire name + client id): `UiComponent.subscribe(hook, listener)` / `unsubscribe(hook)`, typed shortcuts per type (`Slider.onValueChanged`, `InputField.onContentChanged`, ...), and `InputField.blur()` (`ui.blur`). `GameUiBinding` sends `ui.subscribe` for the first listener of a (handle, hook) and `ui.unsubscribe` when the last closes, under a **per-agent-handle** lock (`GameUiBinding.lockFor`) so the two cannot cross; never a connection-wide one, which let a revoked script parked by the gate inside the call stall every other script's subscribe. A revoked owner is refused (`GameUiBinding.REVOKED`) before any lock or call, and only the component's own owner may subscribe, the host included (`NOT_YOURS`): a listener runs as the component's owner, and `UiHookRegistry` stores each listener with its subscriber and hands out only the owner's. A reset during the subscribe call is caught by re-checking the handle epoch inside the lock (`STALE`). **Release drops the owner's hook listeners before it closes the lane or destroys anything**, and delivery (`deliverHook`, `deliver`) bails on a closed or revoked owner, so an event already queued never runs after the release began. A hook event queued before a `destroyed` push is dropped if the push is handled first (documented on `UiComponent.subscribe`). `UiHookRegistry` holds the listeners and each handle's type, which decides the decode: `onselectionchanged` is `[value, 1]` on a slider (`SliderChanged`) and `[entry_id, event]` on a combo or list (`SelectionChanged`). A hook push is routed to the owner's own `UiEventDispatcher` lane and run as the owner, exactly like `destroyed`; a hook name this host does not know still reaches `onEvent` as a `UiEvent`. **Subscriptions die with their handle**: a destroy, a `destroyed` push, a release and a reset all forget the handle's listeners (`GameUiBinding.forget`), so closing a subscription afterwards sends nothing, and `unknown handle` on `ui.unsubscribe` answers `false` instead of throwing. **A script's own `ui.set` raises `oncontentchanged`** (the client does it) **but never `onselectionchanged`**: the agent passes `isNotify=false` for slider `value` and combo/list `selected`, and only the debug verb `_debug.ui_set_notify` notifies. No `_debug.*` verb is reachable from the API; `GameAPIImplGameUiP2Test.noDebugVerbs` pins that.
  - **Further component types** (sprite, model, refused today with `ui type not supported yet`) arrive the same way; nothing existing changes shape. `UiComponent`, `UiParent` and `UiProps` are deliberately **not** sealed so that stays true (`UiProps`'s package-private constructor still keeps subclasses in the package). `CanvasOp` **is** sealed, because that is what makes `UiCodec.encodeOp` fail to compile when an op is added without its wire form; the cost is that a new op (`text`, `sprite`) is a source break for an exhaustive switch over `CanvasOp`, and its javadoc tells scripts not to write one. A new hook name arrives as a `UiEvent.hook` string, which already passes through.

## Build Commands

```bash
./gradlew build                    # Build all modules (installs example-script JARs to scripts/)
./gradlew clean build              # Clean and rebuild
./gradlew :cli:run                 # Run the CLI/GUI application
./gradlew :example-script:build    # Build and auto-install example scripts to scripts/
./gradlew test                     # Run tests
./gradlew test --tests "com.botwithus.SomeTest.methodName"  # Run a single test
```

### Choosing a client: `AgentPin`, never "the first pipe"

The host and its tests run beside a person's own game, so "the first
`BotWithUs_<pid>` pipe" can be that person's client. `core/.../pipe/AgentPin` is the one
rule: with `-Dbotwithus.harness.pid=<pid>` only that pid's pipe, or refuse (no
fallback); without it a lone visible agent, refusing when two or more are up. **Set
means present**: a present-but-blank pin (`-Dbotwithus.harness.pid=$PID` with `$PID`
unset) names no client and fails closed everywhere (selection refuses, auto-connect sees
no pipe, `:cli:run` keeps auto-connect off). Only an absent property is unpinned.

- **Live tests** choose with `core/src/test/.../test/LiveAgent` (`attachOrFail()`),
  a JUnit layer over `AgentPin`. A requested live run with no client, or a refusal, fails.
  An opt-in property (`botwithus.smoke.*`, `botwithus.live.*`) on a test task that would
  drop it stops the build and names the task to use. So does one that is blank, or an on/off
  one that is not exactly `true` or `false`: a new property that carries a value goes in
  `valueOptIns` in the root `build.gradle.kts`. A path option (`-Dnxtcache.dll`,
  `-Dbotwithus.gameval`, `-Dworldwalker.*`) that a test task takes must exist, since the
  host would fall back to the installed file.
  `core/build.gradle.kts` forwards the pid to every `Test` task; `liveAgentPinTest`
  (part of `check`) reruns `LiveAgentTest` with an impossible pid so the forwarding and
  the refusal path are exercised on every build.
- **Auto-connect** (`AutoStartManager.connectingToEveryAgent`) still connects to
  *every* agent, which is the product feature, but scans through
  `AgentPin.scannerFromEnvironment()`, so a pin narrows it to one pid. A caller that knows its own clients passes
  `AgentPin.scannerKeeping(...)` (`LauncherLiveTest` does).
- **`gradlew :cli:run` starts with auto-connect off** for that process
  (`-Dbotwithus.autoConnect=false`, `AutoConnectOverride`), because a dev run reads the
  real `~/.botwithus` settings and would otherwise attach to every client and resume
  scripts on it. The saved setting is never written; the Connections header and Normal
  mode read "off (dev run)"; the Settings page keeps the switch on the saved setting and adds a "In this run: off" note under it. `-Pbotwithus.autoConnect=true` restores the saved
  setting, `-Dbotwithus.harness.pid=<pid>` connects to that client only. The installed
  host never passes the property and is unchanged.
- **Developer entry points** (`JBotApplication.main`, `snapshotProbe`, `eventPumpProbe`)
  pin or refuse. There is no first-pipe API left: `new PipeClient()`,
  `firstAvailableOrThrow`, `openFirstAvailable` and `discoverPids` are gone, and
  `CliContext.connect` rejects `null`.
- `LiveAgentIsTheOnlyChooserTest` fails the build if test code (non-`main` sets, plus
  `test-support/src/main`) scans pipes, calls a developer `main` or one of the
  every-agent helpers (`scannerFromEnvironment`, `scannerKeeping`, `visiblePipes`,
  `connectingToEveryAgent`; a file may be allowed specific calls by path, each pinned to its exact line, so a repeat, a call on another line, or an allowed line that disappears all fail), after decoding
  unicode escapes and stripping comments and strings. It cannot see a production class
  that scans behind an ordinary constructor, a nested `additionalScripts.txt` module, or
  test code in another module's `main`; the rule is enforced at the source for those.

### Publishing `bot-api` and `bot-test-support`

`api` and `test-support` are the published modules (`bot-api`, `bot-test-support`), always released together at one version: the test-support POM depends on `bot-api` at that same version. They go to **`BotWithUs/maven`** — a static Maven tree served over GitHub Pages at `https://botwithus.github.io/maven` — not to GitHub Packages, which demands a token even to *read* a public artifact and would put a PAT setup step in front of every third-party script author.

Tagging `vX.Y.Z` fans out to three jobs: `publish-api.yml` writes both artifacts to the Maven repo (refusing if either version directory already exists), `javadoc.yml` redeploys the docs so they match the tag, and `publish-api.yml` cuts a GitHub release carrying the jar, sources and javadoc.

Three things that will bite if changed carelessly:
- **The workflow checks out `BotWithUs/maven` *before* running Gradle and publishes into that working copy.** Gradle merges `maven-metadata.xml` against the versions already on disk; publish to a fresh staging dir and copy afterwards and the metadata collapses to a single version, making every prior release unresolvable by version range.
- **Version comes from `-PreleaseVersion`** (root `build.gradle.kts`), defaulting to `1.0-SNAPSHOT`. The default is never published; a static repo has no SNAPSHOT republish story.
- **`:api:javadoc` sets `modularity.inferModulePath = false`.** `module-info.java` is excluded from the javadoc source set, so with module path inference on, every `org.slf4j` import fails to resolve and javadoc emits *nothing*. That combination silently shipped an empty javadoc jar and an empty Pages site until `isFailOnError` was turned on. Leave it on.

### CI and branch protection

`develop` is the integration branch: pull requests target it and branches start from `origin/develop`. `master` trails `develop`. Promoting `develop` to `master` is a decision the user makes at release time; host builds for a release are currently cut from `develop`. `develop` is also GitHub's default branch, so `gh pr create` and the web UI propose it as the base.

Three rulesets apply, all with an empty bypass list, so they bind org admins too:

- **`develop protection`** (branch `develop`) and **`master protection`** (branch `master`) carry the same rules:
  - changes land only through a pull request;
  - the `build` check must be green (not strict, so a branch does not have to be up to date with its base first);
  - no force-push and no deletion;
  - stale reviews are dismissed on push.

  Both require **zero** approving reviews, and that is deliberate. The user reviews and merges PRs personally. GitHub forbids approving your own PR, so a required approval would need a second person that the project does not have. Agents open PRs and leave the merge to the user.
- **`release tags are immutable`** (tags `v*`) — a release tag cannot be deleted, moved, or force-updated. That is what makes "a published version is never replaced" true at the git level and not just by workflow convention.

`ci.yml` provides the required `build` check. **Its job must stay named `build`** — the required-check context is matched by job name, so renaming the job blocks every merge to `develop` and to `master` until both rulesets are updated to match. A second job, `windows-tests`, runs the tests that need Windows and is not a required check. It finds them itself and fails when one did not run, except the opt-in classes listed with a reason in `.github/scripts/run-windows-tests.ps1`.

**CI does not run `./gradlew build`.** It builds `:api :core :test-support :quest-core :skilling-core` and runs `:cli:check` (the `cli` tests, plus compiling the `preview` source set). `cli` needs nothing from `local.properties` to configure or test — every key it reads is optional and used only by `run` and the jlink/jpackage tasks — so keep it that way: a key that becomes required at configuration time breaks CI. The preview renders (`:cli:renderPreviews`, `:cli:previewSmokeTest`) need a desktop with OpenGL and are not run in CI. CI runs on Ubuntu, so a `cli` test that loads LWJGL natives needs the Linux classifier at test runtime — `cli/build.gradle.kts` adds it as a `testRuntimeOnly` `natives-linux` dependency, leaving the shipped runtime classpath Windows-only; without it the test passes locally and fails only in CI. `example-script` stays out: it references quest constants that `quest-core` only generates when `quest.research.dir` points at the research data, and emits as a stub otherwise. `sdn-test-script` and `sdn-live-fixture` are not built in CI either. Pull requests run CI whatever branch they target, so stacked PRs are checked too.

**CI also links the runtime image** (`:cli:jlink`), then resolves its module graph and loads the main class with `java --dry-run`, so a dependency that stops linking fails the PR. The image is a Linux one on a stock JDK and is never started, so this does not cover the Windows natives, the patched runtime (`verifySdnRuntime`), the launcher's JVM flags, or jpackage and the MSI.

### Machine-specific paths (`local.properties`)

Absolute paths that differ per developer must **not** be committed. They live in `local.properties` at the project root (git-ignored); copy `local.properties.example` to start. The `Project.localProperty(key, envVar?)` helper in `buildSrc` resolves each key in order: Gradle project property (`-Pkey=` / `gradle.properties`) → `local.properties` → environment variable. Common keys: `nxtcache.dll`, `nxtcache.path`, `worldwalker.dll`, `worldwalker.artifact`, `jlink.javaHome`, `vcruntime.dll`, `navDataDir`; `local.properties.example` describes these and others. Use forward slashes in `.properties` files — a backslash is an escape char.

## Module Architecture

Nine Gradle subprojects with strict dependency layering:

```
api                 (slf4j-api)                — Public interfaces, models, snapshot view, query filters
  ↑ required by
quest-core          (api)                      — Quest script DSL + generated quest constants
skilling-core       (api + gson + sqlite-jdbc) — Skilling script bases + Atlas data reader
  ↑ required by
core                (api + quest-core +        — Pipe + SHM transport, RPC client, script runtime,
                     skilling-core + msgpack     cache + pathfinder bridges
                     + gson + logback
                     + sqlite-jdbc + panama)
  ↑ required by                                ↑
cli                 (api + core + imgui)       test-support  (api)
                                               — Mocks for scripts: MockGameAPI, MockScriptContext,
                                                 CannedSnapshot, InMemoryEventBus
example-script      (api + quest-core)         — Reference BotScripts; auto-installs to scripts/
sdn-test-script, sdn-live-fixture              — Test payload scripts, not shipped
```

### api (`com.botwithus.bot.api`)

Pure interface module (sole runtime dependency: `slf4j-api`, exposed transitively).

- **`BotScript`** — SPI scripts implement: `onStart` / `onLoop` / `onStop`, plus default `getConfigFields` / `onConfigUpdate` / `getUI` hooks.
- **`Client` / `ClientProvider`** — One `Client` per connected game process; gives the script a `GameAPI`, an `EventBus`, and a per-tick `GameSnapshot`. A `BotScript` sees only its own bound `Client` (through `ScriptContext.getGameAPI()` / `getEventBus()`); cross-client visibility is reserved for `ManagementScript` via `ManagementContext.getClientProvider()` and `ClientOrchestrator`.
- **`GameAPI`** — The script-facing surface. Composed of eight domain mixins in `api/domain/`:
  - `SystemAPI` — pipe ping / introspection
  - `ActionAPI` — action queue, behavior modifiers
  - `NavigationAPI` — walker, pathfinder, reachability, region cache
  - `VariableAPI` — varp / varbit / varc reads (see *Varp state* below)
  - `DrawAPI` — debug drawing, behind `api.draw()`
  - `GameUiAPI` — plugin UI, behind `api.gameUi()`
  - `ClientStateAPI` — world list and world change, Grand Exchange offers, target mode, world-to-screen
  - `KeyboardAPI` — real key presses and the focus mode they need. `sendKey` blocks the pipe for its hold (its deadline is extended by it); `holdKey` / `releaseKey` do not. The agent ties a hold to the pipe, which all scripts on a client share, so `core/impl/KeyHoldBinding.java` records the owner and the plugin-UI release hooks (`ScriptUiLifecycle`) also release its key. Its two locks have different jobs: `calls` orders the agent calls and can be held as long as the pipe is busy, `state` guards the records and is never held across a call. A run that starts or ends without a hold takes only `state`; making it wait for `calls` would get a script revoked for another script's slow call. A hold that ran out counts as none: its record is forgotten a margin after its cap, counted from the agent's answer, so that a key still down is always on record. `LivenessWatchdog.REVOKE_GRACE_MS` is `MAX_HOLD_MS` (5 s, `sendKey`) plus a margin of 1 s: `sendKey` cannot be interrupted, so a script stopped as a full hold begins needs that long, and a little more to finish. It covers one hold: a script that first waits for another script's call, or begins a second hold after the stop, can still be revoked.
  - **Script callbacks run as their script** (`core/runtime/ScriptCaller`). Event, ISC and voice listeners, `onConfigUpdate` and `ScriptUI` arrive on host threads or on another script's, and a hold, walk or plugin-UI component made there belongs to whoever the thread is tagged as. `ScopedEventBus`, `ScopedMessageBus`, `CallerVoiceInput`, `ScriptRunner.runAsScript` and `ManagementScriptRunner.runAsScript` set the tag and put the old one back. A new kind of callback needs the same. On a shared thread use `runShared`, so a revoked script's refused calls do not make the others wait. The tags are inheritable, so a thread the host starts for its own work from a path a script can be on (RPC reader, call deadline, disconnect handler, recovery, watchdog, scheduler, launch follow-up) needs `inheritInheritableThreadLocals(false)`, and sets `ConnectionContext` itself if it logs for a connection. Not covered: management scripts' event and ISC listeners, and stages added to a `MessageBus.request` future.

  Plus mutations, login/break controls, client-script execution, component reads and interface tree walks (over the pipe), and cache-type lookups (`getItemType` and friends, answered from the local cache). **Per-tick reads of live game state (local player, NPCs, players, locations, ground items, inventories) come from `GameSnapshot`** (obtained from `Client.snapshot()` or `GameAPI.snapshot()`), and changes arrive via the `EventBus`. The `GameAPI` facades for those (`npcs()`, `players()`, `objects()`, `groundItems()`, `backpack()`, …) read the snapshot too.
- **`snapshot/GameSnapshot`** — Tick-scoped read view backed by the SHM mapping. Exposes `self()`, `npcs()`, `players()`, `locations()`, `inventories()`, `serverTick()`, `gameCycle()`, `publishSeq()`, `gameState()`, `sceneVersion()`. Not safe to cache across ticks.
- **`entities/`** — Fluent query facades with chainable filters: `Npcs`, `Players`, `SceneObjects`, `GroundItems` over the snapshot tables, `WorldMapElements` over the local cache.
- **`inventory/`** — `Backpack`, `Bank`, `Equipment` facades.
- **`gameval/`** — Contract for gameval name → id lookup (`GamevalIndex`, `GamevalType`, `GamevalEntry`). See *Gameval names* below.
- **`draw/`** — Debug drawing over the client (`api.draw()`). `Draw` is the facade, `DrawFrame` is the batching one a script should reach for, `DrawCommand` is a sealed hierarchy so the encoder dispatches exhaustively, and `DrawLimits` mirrors the producer's caps. See the *Debug drawing* coupling bullet above before changing any of it.
- **`event/`** — `EventBus` (game-event push from the producer) and event types.
- **`isc/`** — Inter-Script Communication: `MessageBus` (request/response) + `SharedState` (thread-safe KV).
- **`script/`** — `ManagementScript` SPI (cross-client orchestration), `ScriptManager`, `ScriptScheduler`, `TaskScript`, `ClientOrchestrator`.
- **`ui/ScriptUI`** — Hook for scripts to render their own ImGui tab.
- **`config/`** — `ConfigField` + `ScriptConfig` for runtime-editable, persisted script parameters.
- **`voice/`** — `VoiceInput` (reached through `ScriptContext.getVoiceInput()`): offline speech recognition constrained to a phrase list, for voice-controlled script UIs. One host-wide recogniser; a new `listen` replaces the previous grammar. Parsing phrases into actions is the script's job. **The user must allow each script first**: the first `listen` from a script with no remembered decision asks the user (a GUI prompt) and returns a session that hears nothing until they allow it. Deny, closing the prompt, or a host with no GUI leaves it silent, so a script must never assume its session is live.

### core (`com.botwithus.bot.core`)

Runtime, transports, RPC, script discovery, native bridges:

- **`pipe/PipeClient`** — Windows named-pipe client (`\\.\pipe\BotWithUs_<pid>`), length-prefixed framing. **Single-threaded access** (concurrent reads/writes deadlock the kernel handle).
- **`shm/`** — Reader for the shared-memory snapshot + event ring published by the DLL (`SharedRegion`, `SnapshotView`, `EventRingReader`, typed entry views).
- **`rpc/RpcClient`** — Synchronous msgpack JSON-RPC over the pipe. Configurable per-call timeouts, retry/backoff policy, per-method `RpcMetrics`.
- **`msgpack/MessagePackCodec`** — `Map <-> byte[]` codec over `com.botwithus:msgpack` (module `com.botwithus.msgpack`, Panama-based, no dependencies, no `sun.misc.Unsafe`), published to `https://botwithus.github.io/maven`. Every decoded integer is a `Long`. The launcher client (`launcher/`) uses the same library's `MsgValue` tree.
- **`impl/`** — Concrete implementations: `GameAPIImpl`, `EventBusImpl`, `ClientImpl`, `ClientProviderImpl`, `ScriptContextImpl`, `ScriptManagerImpl`, `ScriptSchedulerImpl`, `MessageBusImpl`, `SharedStateImpl`, `Walker`, plus `impl/snapshot/` for the snapshot view backed by `SharedRegion`.
- **`runtime/`** — Script lifecycle: `LocalScriptLoader` (filesystem JAR discovery), `SDNScriptLoader` (signed-network distribution), `ManagementScriptLoader`, `ScriptRunner` (per-script platform thread; sets MDC `script.name` and `connection.name`), `ScriptRuntime`, `ScriptProfiler`, `ConnectionContext`.

  **A loaded script JAR can never be released, so nothing is loaded from `scripts/` directly.** `defineModulesWithOneLoader` makes the layer's internal `jdk.internal.loader.Loader` open a module reader — a `JarFile` — on the first class it loads, and that reader has no public close; closing the `URLClassLoader` passed alongside it does not release it, because that is only the layer's *parent* (and a script still finds files in its unopened packages through it, so it is closed only once its layer is gone). The handle goes away solely when GC collects the layer, its loader, its classes **and every instance of them** — so one lingering reference (a listed script, a quarantined runner, a pinned loader) keeps it open for the life of the process, and on Windows an open handle denies the delete that Gradle's `Copy` performs to install a rebuilt JAR. `ScriptJarStaging` therefore copies every JAR into `~/.botwithus/staged-scripts/<label>-<pid>-<generation>/` and the layer is defined over the copy, leaving `scripts/` writable at all times. Consequences to keep in mind when editing this package: paths reported to the user must be mapped back through `Staged.sourceOf` (a staged path means nothing to a scripter); a generation is deleted by a later load only when nothing can load from it any more, which the collector decides (`ScriptJarStaging` holds the `Configuration` of every layer weakly, and a layer, its classes and their instances all keep theirs reachable), so every configuration a layer is defined from must go through `Staged.keptFor`, and a library JAR that no script has used yet is not an unused one; an unchanged folder loads from the newest copies again, and a folder that keeps changing asks for a collection every ten loads, which together bound the disk use; each label sweeps only its own generations of this process, and those of dead processes; and `registerScript` must keep ignoring quarantined runners, or a zombie shadows the rebuilt script of the same name forever.
  **A script that cannot be created costs only itself.** `ServiceLoader` reports a throwing constructor, a throwing static initialiser or a missing class as an `Error` (`ServiceConfigurationError`, sometimes a bare `LinkageError` or `SecurityException`), so both loaders create scripts through `ScriptProviders`, which keeps going and returns the failures. A script whose name cannot be read counts as failed too, because every runtime reads it again to register the script. They carry a `ScriptErrorCopy`, never the script's own exception: the host keeps failures, and an exception keeps its classes, and so the staged copies, reachable.
  **A closed game client is not a script crash.** `ScriptRunner` refuses to start while its client's pipe is closed or the client's process is known to have ended (a pipe can look open for a while after that) (`requestStart` returns `StartOutcome.ClientDown`, and `RunnerListener.startRefused` tells the host), at the moment the run would begin, so also for a start that waited. A hook that throws because the pipe closed ends the run with `clientLoss()` set: no `LastCrash`, no `ScriptCrashedEvent`, no crash in a report, and the full trace goes to the run log under `=== CLIENT CLOSED`. `ClientLoss.isClosedPipe` decides by exception type, never by message, and the pipe must really have broken since the loop began. `RpcTimeoutException` and `RpcRemoteException` stay crashes; a timeout closes the pipe itself, so pipe state alone cannot tell them apart. `RpcClient` therefore gives every later failure on that pipe the timeout as a cause until `reconnect`, because host calls such as `getLocalPlayer()` swallow it. A `CorruptFrameException` is a crash too. The reason (closed, crashed, reconnecting, connection lost) is read when it is shown, because the host learns of the exit later. Management scripts have no single pipe and are not covered.
- **`util/NativeCache`** — Path-only resolver for the `~/.botwithus/native/` directory where the NXTCache and WorldWalker DLLs and the gameval index live. Populated by a separate loader (out-of-band from the host); dev work can bypass with `-Dnxtcache.dll=…` / `-Dworldwalker.dll=…` / `-Dbotwithus.gameval=…` overrides. `util/NativeFolders` adds a second folder to read from, the one holding the launcher-installed runtime the host runs on, for when `user.home` points elsewhere; the host never writes there. `cache/NxtCacheLibrary` loads `NXTCache.dll` and keeps the reason when it cannot (`util/LibraryFault` finds it), for the startup log and for script errors.
- **`gameval/`** — `SqliteGamevalIndex`, the read-only reader over `gameval.sqlite` behind the api's `GamevalIndex`. See *Gameval names* below.
- **`crypto/`** — `SdnLoader` reflects into a JVM-injected `jdk.internal.sdn.SdnClassLoader` for signed scripts (see *Java rules exceptions* below).
- **`cache/`** — Lazy NXT cache reader for cache-resident asset queries.
- **`voice/`** — `VoiceInputService`, the host's `VoiceInput` over the speech engine Windows ships (SAPI 5.4, in-process recogniser), bound through FFM COM vtable calls (`Com`, with every slot, GUID and struct layout cited to `sapi.h` in `Sapi`). Off until the first `listen`; the engine and microphone are released when no session is open. `ScopedVoiceInput` closes a script's sessions when it stops, and is also the consent gate. See *Microphone consent* below. `SapiVoiceLiveTest` (harness) runs the native path against TTS-rendered WAVs; `:core:voiceDemo` listens on the real microphone.

### cli (`com.botwithus.bot.cli`)

ImGui-based GUI + interactive command system (`gui/ImGuiApp`, `command/`). Most commands, auto-start, and script UI features are documented in the [README](README.md); `ImGuiApp` registers the full command set. The headless entry point, `JBotApplication`, lives in `core`.

The CLI run task places the API JAR on the **module path** (not classpath) so `LocalScriptLoader` can build child `ModuleLayer`s that reference the API module.

**Script UIs are sandboxed (`cli/.../gui/scriptui/`).** Each script's `ScriptUI.render()` runs in its own `ImGuiContext`, on its own platform thread (`script-ui <name> #<n>`), while the UI thread waits. What it drew is then composited into the host's panel. The design follows from three facts about imgui-java 1.90, which bundles Dear ImGui **1.90.9**:

1. `ImAssertCallback.imAssert` calls `System.exit(1)` whether the callback returns or throws an `Exception`.
2. Native code continues past a failed `IM_ASSERT` when the callback throws an `Error`, and some checks guard an out-of-bounds read or write.
3. imgui-java binds no stack sizes, so there is nothing to repair the host's context to.

So `AssertRouter`, the one assert handler, **parks the script's render thread for good** on an assertion. The native call never resumes, and the context and thread are abandoned (leaked). Asserts on any other thread keep imgui-java's exit, so a host bug still fails loudly. Things to keep straight when editing it:

- **Never add a timeout** to `SandboxWorker.run`. An abandoned render thread could resume and call ImGui with the host's context current.
- **Never let script code reach the host's context.** That includes draw-list callbacks and anything invoked after `ImGui.setCurrentContext(host)` on the UI thread.
- The 3-failures-per-run limit in `ScriptUiRenderer` (`MAX_FAILURES`, reset by a new `lastStartedAt`) is what **bounds the leak**. Keep it.
- **Never call `ImGuiIO.setIniFilename` with a non-null value, anywhere in the process.** imgui-java's setter frees the field's old value whenever the last value *any* context was given was non-null, because it tracks that in one process-wide static. A fresh sandbox's `IniFilename` is a string literal, so after the host once set its path that way, creating a sandbox killed the process with heap corruption (`0xC0000374`). `cli/.../gui/HostIni` loads and saves the host's layout file by hand for this reason. `ScriptUiGuardForkTest.anIniPathSetThroughImGuiIo_makesTheFirstSandboxCorruptTheHeap` pins the hazard.
- **Every call into a `ScriptUI` happens in the sandbox frame**: `attach`, `render`, and `drawsOwnChrome` (asked after `render`, inside the root window). `ScriptUiRenderer.drawsOwnChrome(slot)` serves the last answer and asks in an unseen sandbox frame the first time, because the host needs it before it opens the window. Do not "simplify" it into a direct call on the UI thread: that is script code with the host's context current.
- **A frameless pop-out is moved by the host, not by Dear ImGui.** `PanelInput`'s invisible button means every press over a panel lands on an item, so ImGui never drags the window. The sandbox reports a left press over its root on no item (`FrameOutcome.Drawn.isBackgroundPress`), and `BackgroundDrag` moves the window with `setNextWindowPos`. `BackgroundDragTest` pins both directions, including a hovered widget that is not yet active, which is the only case the `isAnyItemHovered` check decides.
- **A frameless pop-out is resized by the host too.** The same panel covers the window's edges, so Dear ImGui's own edge resize never fires there, and `ScriptUiRenderer.composite` sets the script's cursor over ImGui's resize cursor every frame. The window is `NoResize`, and `BorderResize` hit-tests a band along its edges with the main window's `BorderHitTest` (`FramelessChrome.resizeBorder`) before the UI is drawn, then sizes it with `setNextWindowPos/Size` from a `ResizeDrag`. While the band has the pointer, the UI is drawn with `isPointerTaken`: no hover, press or cursor reaches the script, so no `BackgroundDrag` starts either. The band is offered only while no button is held, so a drag on a script widget that crosses the edge stays the script's. `BorderResizeTest` pins every edge and corner and the precedence cases.
  - **With a typing script UI** (the hold below), a border press still resizes: the hold is released at the end of each frame, so the band's check, which runs before the panel, never sees it. `BorderResize` also hovers with `AllowWhenBlockedByActiveItem` as a second guard. The script still sees the pointer as `Pointer.away` with the buttons down and no position, so no script widget under the band is hit, and the script's text field lets go as it would for a press anywhere outside it. `BorderResizeWhileTypingTest` pins all of this, plus the main window's button and drag strip taking the next press after a resize.
- **The host holds an active item for a typing script UI for one frame only.** `HostFocus.hold` makes the panel's input item the host's active item from where the panel is drawn, and `ScriptUiRenderer.endFrame` lets it go. An active item is global to the host's context, so a hold carried into the next frame takes every press from every other item there: the page's Start buttons, the frameless top bar's `##window-drag`, and Dear ImGui's click-to-focus. Shipped that way, one click in a script's UI locked the host's GUI. Five rules keep it from coming back:
  - Host shortcuts that run before the panel must ask `ScriptUiRenderer.hasKeyboard()`, as `InspectorDock.handleEscape` does. `isAnyItemActive()` is false there.
  - The sandbox reports `wantsKeyboard` from `WantTextInput` or an active item of its own, never from `WantCaptureKeyboard`. With keyboard navigation on, that stays true for as long as the sandbox's root has focus, which is forever after the first press.
  - A pointer that is not the panel's still carries the host's buttons (`FrameInput.Pointer.away`), with no position. A press elsewhere is then a press on nothing to the script: its text field lets go and its popups close, as they did before sandboxing. The position must stay invalid, or a press elsewhere lands on a script widget.
  - Nothing is held in a frame whose press is not the panel's (`PanelInput.isPressElsewhere`: a button went down and the panel is not hovered). The hold starts where the panel is drawn, so it would take that press from every host item drawn after the panel, and the first click on one would be lost.
  - Focus that leaves the panel without a press (a host window taking it) reaches the sandbox as `FrameInput.Keyboard.FOCUS_LOST`, which focuses no window there (`HostFocus.dropAll`), so the script's field lets go instead of staying active unseen. A slot not drawn in a frame stops reporting `wantsKeyboard` at `endFrame`.

  `ScriptUiRendererTest`, `HostInputWhileTypingTest` (host buttons before and after the panel) and `inspector/InspectorDockFocusTest` pin all of this. The last drives the real drawer.
- **One sandbox per script (owner), not per `ScriptUI` object.** A script may return a new object from every `getUI()`. Keying by object made a thread and a context per frame, and lost combo and scroll state.
- Parity is pinned by `ScriptUiParityTest`, which compares vertices, colours, clip rects and textures with what master drew. Containment is pinned by `ScriptUiGuardForkTest`, which forks a JVM per breaker with the guard on (must exit 0) and off (a fatal breaker must exit 1).

### example-script (`com.botwithus.bot.scripts.example`)

Reference scripts: `ExampleScript` (Script UI demo), `WoodcuttingFletcherScript`, `LocationProbeScript`, `WalkToFlagScript`, `DivinationScript`. Build auto-copies the JAR into `scripts/`.

### test-support (`com.botwithus.bot.test`, artifact `bot-test-support`)

Published mocks for downstream script projects: `MockGameAPI`, `MockScriptContext`, `CannedSnapshot`, `InMemoryEventBus`.

## Gameval names

A **gameval** is the game's own stable symbolic name for an entity — `YEW_LOGS`,
`BANK__BANK_INV_BUTTON`, `ZAROS_SPELLBOOK`. Unlike a display name it is unique
within its namespace, is not localised, and exists for things that have no
display name at all (interface components, varbits, params). Unlike a raw id it
survives a game update.

`GameAPI.gamevals()` returns a `GamevalIndex` — never `null`, so a script that
names something can always ask. The script-facing surface:

```java
api.npcs().allByGameval("HANS");
api.objects().query().withGameval("MCANNONCAVE").withinDistance(10).nearest();
api.groundItems().nearestByGameval("COINS");
api.components().get("BANK__BANK_INV_BUTTON").interact(1);            // detached, 1 RPC
api.components().in("BANK").withGameval("BANK__BANK_INV_BUTTON")      // tree-attached,
        .visible().first();                                           //   composes with filters
api.components().isOpen("BANK");
api.backpack().containsGameval("YEW_LOGS");
api.getVarbit("ZAROS_SPELLBOOK");
api.gamevals().id(GamevalType.ENUM, "CRAFTING_PLATINUM_TABLE");
```

Three things to keep straight when extending it:

- **Gameval methods never overload a display-name method.** `contains(String)` /
  `named(String)` / `nearest(String)` all mean *localised display name, matched
  by case-insensitive substring*; the gameval siblings are separately named
  (`containsGameval`, `withGameval`, `nearestByGameval`) because same-signature
  opposite-semantics overloads would be a silent trap. `Components` is the one
  exception, and only because its int-taking methods differ in arity or type.
- **An unresolved name matches nothing, loudly.** `EntityQuery.withGamevalOf` and
  `ComponentQuery.withGameval` resolve once at query-build time; a stale name
  drops to `filter(… -> false)`. It must never quietly widen a query to every
  entity in the scene. Passing *no* names warns too — an empty varargs array is
  a filter that silently matches nothing otherwise.
- **The `WARN` for an unknown name is emitted once per name, by the index.**
  `SqliteGamevalIndex` logs when it first memoises a miss; the query classes log
  at `DEBUG`. Warning from the query would fire every tick for a script that
  polls a typo in `onLoop`. Keep new lookup sites on that side of the line.
- **Everything degrades; nothing throws for a missing name.** Including
  `getVarp`/`getVarbit`/`getVarcInt(String)`, which return
  `GameAPI.UNRESOLVED_VARIABLE` (`-1`, the same "no value" sentinel the `int`
  overloads use for a varp that does not exist or could not be read; an *unset*
  varp reads its type default instead, see *Varp state* below). "No index deployed" is the *default* state
  today, so a throw there would kill scripts on an otherwise healthy host. Use
  `gamevals().require(...)` explicitly to opt into fail-fast.
- **A closed index degrades too.** `close()` sets a flag; already-memoised
  answers keep working and cold lookups return empty. Shutdown can race a script
  the non-force `disconnectAll()` deliberately left running, and that script's
  next lookup must not throw out of its loop.
- **`ComponentQuery.withGameval` matches the whole `(interfaceId, componentId)`
  pair**, not just the component half — a materialized tree is cross-mount aware
  (`ComponentTreeNode`'s javadoc), so a mounted sub-interface can contribute a
  node with the same component id. `withId(int)` is component-id only and *does*
  see both; that asymmetry is deliberate and tested.
- **Backing data is out-of-band and optional.** `core.gameval.SqliteGamevalIndex`
  reads `~/.botwithus/native/gameval.sqlite` (override `-Dbotwithus.gameval`),
  a ~70 MB read-only index of ~814k names baked offline from the game's index-67
  tables. Absent file → `GamevalIndex.empty()`, every lookup empty,
  `isAvailable()` false. Lookups are lazy and memoised (hits *and* misses);
  eagerly loading the whole table would retain ~200 MB.
- **One index per game cache directory, resolved for each connection**
  (`core.gameval.GamevalIndexes`, owned by `CliContext`), like the `NXTCache` handles
  and through the same `CacheHandles`: clients on one install share an index, clients
  on two installs each read their own names. A client whose cache cannot be found or
  opened, or has no index 67, reads the shipped index; all such clients share one, and
  the result is not remembered, so the next connection looks again. The beta client (its
  executable sits directly in a `BETA` folder) reads only `RuneScape-BETA`: without a cache
  there it gets no cache and `GamevalIndex.empty()`, never the live cache or the shipped
  index, because the same id can mean something else in the beta game. The
  `-Dbotwithus.gameval` override is one index for every client.
  `JBotApplication` has one client and calls `HostGamevals.openForHost(pid)`.
- **The host keeps the index current from the player's own cache**
  (`core.gameval.HostGamevals`). The shipped file goes stale with every game
  update; since 951-1 the live cache carries index 67 itself. When a cache directory is
  first used the host probes `nxt_gameval_index_version` on a *private* `NXTCache.openLocal` handle
  (a build takes seconds and would hold the shared handle's lock) and reads, in
  order: the `-Dbotwithus.gameval` override untouched (nothing probed or built);
  `~/.botwithus/native/gameval-local/gameval-<index_version>.sqlite` if any host
  already built it; the shipped DB if its `meta.index_version` already matches;
  otherwise the shipped DB *now* while a background build runs, then a swap
  (`SwappableGamevalIndex`). NOT_FOUND, an `NXTCache.dll` without the builder,
  or no local cache all read the shipped DB with one log line (no names at all for the
  beta client with no cache).
  - **The shipped `gameval.sqlite` is never written.** It is a launcher data.zip
    payload with a `.sha256` sidecar, and the next data.zip apply would undo a
    host write anyway.
  - **Local builds are immutable and version-named** (`LocalGamevalStore`): built
    to `<pid>-<n>.build`, then renamed to a name that does not exist yet. Windows
    refuses to rename *over* a file sqlite holds open; renaming to a new name has
    no such problem, so any number of hosts can read the same file. A lock file
    keeps builds one at a time. Whoever finds it taken tries again in the background
    for up to two minutes, because the build under way may be another install's
    version. Connecting never waits on it.
  - **Files of several versions coexist**, one per install in use. Opening a file sets
    its modified time, and the sweep deletes another version only once it has gone
    14 days unopened. At ~75 MB each, one install with one update a week holds up to
    about 300 MB.
  - **Installs on one `index_version` share a file.** Equal versions mean equal names
    only for fully downloaded caches: the version belongs to index 67's reference
    table, and only a new enough `NXTCache.dll` checks the stored archives against it.
    With an earlier one, an older archive left beside a newer table builds without an
    error, under the new version.
  - **A build that fails is tried again in the same background task**
    (`core.gameval.GamevalRefresh`). The builder refuses a cache with an archive missing,
    or, in a new enough `NXTCache.dll`, at another version than the table lists: the game
    is part-way through an update. The waits are 1, 2, 5, 10, 20, 30, 60 and 60 minutes;
    after them this session keeps the index it has. A build lock that stays taken counts as
    a failed try too. Every retry opens the cache anew, because a handle keeps the table it
    loaded, and decides again. No cache handle and no lock is held between tries. Closing
    the index ends the wait. A `LinkageError` or a missing builder is not retried.
    The log gets two warnings at most: the first failed try, and giving up.
  - **Only a failed build is retried.** A host whose names are fine keeps them if the game
    updates while it runs, until it restarts. A cache that cannot be opened or probed at the
    first look is looked at again by the next connection, not by a retry.
  - **A lookup overtaken by a swap is asked once more.** The swap closes the old index,
    which then answers "unknown", so an empty answer is asked again of the new one. A name
    in both files is never missing because of a swap, which can now come hours into a
    session. After `close()` nothing is asked again.
  - **A swap does not re-resolve ids already resolved.** A query built in
    `onStart` against the shipped DB keeps its ids until rebuilt. A build takes
    ~2–6 s on a real cache, which is why it runs in the background at all.
  - `LocalGamevalBuildLiveTest` (`:core:gamevalLocalBuildLiveTest
    -Dnxtcache.dll=<a DLL with nxt_build_gameval_db>`) drives the real builder
    against the real local cache, read-only, into a temp dir.

`meta.schema_version` gates the file: the reader refuses anything but `1`, so a
format change fails loud rather than misreading rows. `GamevalTypeTest` pins the
41 `etype` strings, and `GamevalIndexLiveTest` checks a deployed index for drift
(it skips when none is present).

## Varp state

Varps are set lazily by the server, so a varp at its default usually has no client entry.
`VariableAPI.readVarp` / `readVarps` / `readVarbit` / `readVarbits` return a `VarpState`:
`SET`, `DEFAULT_NOT_SET_CLIENTSIDE` (value = the cache's type default, `defaultVerified`
false when the cache could not say), `NO_SUCH_VARP`, `UNAVAILABLE` (not in game, still
entering the world, bad id, timeout). The plain `int` accessors return the same value.
Things to keep straight:

- **The predicate is the agent's `states[]`; the value is only the message**
  (`core/impl/VarpReader`, over `VarBatchReply`). Never infer "unset" from `0` or `-1`: a
  set varp can hold `-1`, and so does an object-typed varp at its default.
- **An unset varbit decodes its base's default**, as the game does, so over a `-1`-default
  base every bit reads as set. (In the current cache no player-domain varbit sits on a
  `-1`-default varp, so in practice unset player varbits read 0.)
- **The cache lookup** (`NXTCache.varpInfo`, `nxt_get_varp_info`) is bound as an optional
  symbol: an older NXTCache.dll still loads, with defaults unverified. It runs only after a
  background warm-up (`startVarpInfoWarmup`, called when a host opens a cache), so no script thread
  pays for the first load. OK and NOT_FOUND answers are memoised; failures are retried.
  The struct mirror is `core/cache/VarpInfoAbi`, pinned by `VarpInfoAbiTest`.
- **Batches are split at 256 ids**, the agent's cap, so no id is silently dropped.
- **LONG varps:** `value()` / `getVarp` are the low 32 bits; `value64()` / `getVarpLong`
  the whole value.

This is separate from `skilling-core`'s `Atlas` (`resolved.sqlite`), which still
owns recipes, gather spots and closures and has its own gameval methods against
that heavier file.

## Microphone consent

`VoiceInput` (`ScriptContext.getVoiceInput()`) does not open the microphone for a script until the user has allowed **that script**. The check runs in core, not in the GUI. It governs that API only; scripts remain trusted code:

- **The gate is `ScopedVoiceInput`**, built per registered script by a `VoiceGate` (`core/runtime`) and opened afresh for each run (`openForRun`): only a stored decision carries over a restart. `ScriptRuntime` defaults to `VoiceConsent.refusingAll()`, so a host that installs no gate (the headless `JBotApplication`, a test) refuses every script. `CliContext` installs its one shared `VoiceConsent` on every connection's runtime.
- **`listen` never blocks.** With no decision, the script gets a silent session and a question joins `VoiceConsent`'s queue. Questions are shown one at a time, and runs of the same script on several clients share one. Allow starts the latest session the script still holds open; Deny and dismissal leave it silent. A dismissal (Esc), and a host with no prompt attached, refuse **for this run only** and are not remembered. `available()` never asks. After `closeAll` (the script stopped), a `listen` from a thread that ignored the stop gets a dead session and raises no question. Names, phrases and keys are passed through `cli/gui/SafeText` before they are shown, because the script chooses them.
- **Decisions live in `~/.botwithus/voice-consent.properties`** (`VoiceConsentFile`, written through `AtomicFiles`), keyed by `ScriptIdentity`: `<module>/<class>`. Anything unreadable, a missing or unknown `format`, or a value other than exactly `allow`/`deny` reads as *no decision*, never as consent, and such a file is never rewritten. Several hosts share the file. `find` reads it every time, so a Deny saved by another host wins the next time a script here asks. It does **not** reach further than that: a Reset made elsewhere does not stop a run in this host that was allowed through this host's prompt, and no change made in another host silences a session that is already listening. Writes are a read-modify-write under a lock on a sidecar `.lock` file, so a change that reaches the file is not overwritten by another host's next save. A change that cannot be written is kept only if it is restrictive: a pending Deny or Reset overrides the file in this host and is written with the next change that gets the lock, or when the host closes (`VoiceConsent.flush`). An unwritten Allow holds only for the runs that asked. Settings, under Scripts, lists them; Reset forgets one and silences a listening run at once. A console-only host has no way to grant one; allow it once from the GUI.
- **The identity is declared by the script's own JAR**, so a JAR that declares another script's module and class inherits its decision. The gate is consent for well-behaved scripts, not a sandbox. Installing a JAR is the trust boundary, as it is for everything else a script does.
- **`core.voice` is exported only to `com.botwithus.bot.cli`**: the voice service and the consent store are host plumbing, and scripts are handed voice input only through `ScriptContext.getVoiceInput()`. Hence the `@SuppressWarnings("module")` on core's module declaration and `@SuppressWarnings("exports")` on `CliContext.getVoiceConsent()`; do not widen the export to quiet them. The seam types the runtime exposes (`ScriptIdentity`, `VoiceGate`, `ScriptVoice`) live in `core.runtime` for the same reason.
- **The prompt** (`cli/gui/MicrophoneConsentModal`, rules in `MicrophonePrompt`) lists the phrases (the first 8, then a count of the rest) and puts Deny first and in keyboard focus. No key presses Allow. Buttons take a press only after the question has been on screen for `ARM_SECONDS`, so a click meant for the previous question cannot answer the next.

## Key Patterns

**Two transports, one binding**: the producer DLL exposes both a pipe and a SHM mapping under the same `<pid>` suffix. `Client` owns both: `getGameAPI()` returns the RPC-shaped surface, `snapshot()` returns the SHM-shaped surface. If you're adding a read that fires every tick, it belongs in SHM, not on the pipe.

**Script SPI**: scripts must be Java modules that declare `provides com.botwithus.bot.api.BotScript with <ClassName>` in their `module-info.java`. Each script JAR is loaded in its own child `ModuleLayer` so module-info `requires` are isolated per script. `onLoop()` returns the next delay in ms, or `-1` to stop.

**What scripts can see**: scripts resolve against the boot layer, which also holds the host's own modules, so the host's descriptors are the script boundary. `core` exports packages only `to com.botwithus.bot.cli`, never unqualified; `cli` exports nothing and requires nothing transitively. A package the front-end needs is exported to it in the same change; a type a script needs belongs in `api`. `HostModuleExportsTest` and `FrontEndModuleExportsTest` pin the descriptors, and `ScriptModuleBoundaryTest` checks the boundary in a JVM that runs `core` from the module path. A script JAR whose module carries the name of a host module is refused at load (`StagedModules`).

**Script installation**: drop JARs in the scripts directory (next paragraph). Scripts from the BotWithUs store are installed through the launcher, from the GUI's Script Store page or Normal mode's script picker.

**Scripts directory discovery**: `LocalScriptLoader.resolveScriptsDir()` checks `-Dbotwithus.scripts.dir` first, then `scripts/` in the working directory, then falls back to `~/.botwithus/scripts`. If a script JAR isn't being picked up, the loader writes the resolved path to the log — check there before guessing. It deliberately does **not** search parent directories: every JAR found is loaded as fully-trusted code with no signature check, so a parent-walk let anyone able to create a directory in an ancestor of the CWD replace the entire script set. Running from a subdirectory means passing `-Dbotwithus.scripts.dir` explicitly.

**Logging**: use `private static final Logger log = LoggerFactory.getLogger(ClassName.class);` (from `org.slf4j`). Never use `System.out/err.println` for logging. Scripts get SLF4J transitively from the API module. The MDC key `script.name` is set automatically by `ScriptRunner` and `ManagementScriptRunner`; `connection.name` by `ScriptRunner`.

## Java rules exceptions

The user's `java-rules` skill defines a banned set; the project follows it everywhere **except** the deliberate carve-outs documented here. Every violation site carries a `// rule-exception:` comment pointing back at this section so future audits see the explicit waiver.

### `core/.../crypto/SdnLoader.java` and `core/.../runtime/SDNScriptLoader.java`

These two files bridge into `jdk.internal.sdn.SdnClassLoader` — a class injected into a custom-built JDK that ships with the loader. The class is **not on the module path**, **not on the classpath**, and **not in any artifact the build sees** — it only exists inside the running JVM. None of the prescribed `java-rules` fixes (ServiceLoader, sealed `switch`, constructor injection) can reach a target that the build doesn't know about, so this is the one boundary where the framework must reflect.

Intentionally violated rules:

- **§Banned 1 (Reflection)** — `Class.forName("jdk.internal.sdn.SdnClassLoader")`, `MethodHandles.privateLookupIn(...)`, `getDeclaredConstructor(...).setAccessible(true)`, `MethodHandle.invoke(...)`. The class is identified by name only; there is no compile-time symbol to import. The reflection is wrapped in four named methods (`getSdnClass`, `getPubkey0Handle`, `getLockdown0Handle`, `getModuleHandles`) so the bridge is small and inspectable. `moduleOf` calls the loader's `descriptor()` / `moduleFinder()` through those handles, types the results with `Class.cast` and tests the loader with `Class.isInstance`, both for the same reason; on a runtime without the two methods it answers empty and every SDN jar loads unnamed, as before.
- **§Banned 5 (Mutable static)** — the `pubkey0Handle`, `lockdown0Handle`, `moduleHandles` and `sdnClass` static fields in `SdnLoader`, and the `lockdownCalled` flag in `SDNScriptLoader`, hold cached lookups into the same JVM-injected class. The cached lookups are process-global because the JVM-injected class is process-global; instance-scoping them would buy nothing but per-call reflection cost. `lockdownCalled` is one-way (false → true) and gates a one-shot native call that must not run twice.

Everywhere else in the project, both rules are enforced as written.

### `core/.../runtime/ConnectionContext.java`

This class wraps an `InheritableThreadLocal<String>` carrying the *connection name* tag for the current thread (and any threads it spawns). The CLI's stdout/stderr interception (`cli/.../log/LogCapture.java`) reads it from arbitrary threads that the CLI does not own — code that prints with `System.out.println` from inside a script's runner thread must still be tagged with the originating connection so the log buffer can filter by it. This is the same shape as SLF4J's `MDC`, which is also a static-thread-local request-context API and which this project uses freely.

Intentionally violated rule:

- **§Banned 5 (Mutable static behind a getter)** — `ConnectionContext` exposes static `set/get/clear` over a process-global `InheritableThreadLocal`. Removing the static read API would require modifying the CLI to consume the context through an injected supplier; the producing side (`ScriptRunner`, `ManagementScriptRunner`, `RpcClient`) takes the tagger / cleaner as constructor-injected `Consumer<String>` / `Runnable` so the runners themselves no longer reach for the global state directly. The static class remains as the explicit, named cross-cutting context seam.

The pattern is *request context*, not *singleton service*: the value is per-thread, not shared, and the static API is the standard way to expose thread-local context to code (such as a custom `PrintStream`) that cannot accept an injected handle. Alternative: `ScopedValue`, which is final in Java 25 (JEP 506), and 25 is already this project's toolchain baseline. Migrating to it is an open option, not a pending one; nobody has done it yet.

### `core/.../sdn/SdnRendezvous.java` exchange locks

`SdnRendezvous.exchangeLock(directory, requestSuffix)` hands out a fair `ReentrantLock` from a static `ConcurrentMap`, one per (directory, exchange). `SdnInstaller.install()` holds one for the whole request → wait → load → delete sequence, and `SdnCatalogueSource.fetch()` holds another.

Intentionally violated rule:

- **§Banned 5 (Mutable static)** — the lock map is process-global state. The launcher exchange has one request file per host *process*, named by pid, so the thing being guarded is process-global by construction and the guard has to match its scope. An injected lock excludes only the callers that were wired with the same instance. That is exactly the gap a real race slipped through: the Store panel and Normal mode's picker each install, and a lock held per caller let them overwrite each other's request. Keying by directory rather than using one lock keeps unrelated temp directories (tests) and the two exchanges, which use different files, from queueing behind each other.

`SdnInstallerTest.install_twoInstallersAtOnce_takeTheRendezvousOneAtATime` and `SdnCatalogueSourceTest.fetch_whileTheRendezvousIsHeld_waitsWithoutWritingARequest` go red if the lock is removed or stops being shared between instances.

### Script runner threads are **platform** threads, not virtual

`ScriptRunner.start()` and `ManagementScriptRunner.start()` use `Thread.ofPlatform()`, `RpcClient.start()` does the same for `rpc-reader`, and `BoundedConstruction.construct()` does the same for each `sdn-construct-<Script>` thread, which runs a delivered Store script's constructor and may never return. `VoiceInputService` uses two more: `voice-callback` runs script callbacks (untrusted code, same reasoning), and `voice-engine` holds a COM apartment, which is bound to an OS thread and so cannot live on a virtual thread at all. Each site carries a `// rule-exception:` comment pointing here.

Intentionally violated rule:

- **§Modern Java (virtual threads)** — `java-rules` lists virtual threads as the default for concurrent work. Script runners are the documented exception.

**Why.** Virtual threads are never preempted. A virtual thread that performs no blocking operation never unmounts from its carrier, and the default scheduler's parallelism is `availableProcessors()`. Script code is untrusted third-party code that may spin in `onLoop()`, so `availableProcessors()` runaway scripts can occupy every carrier — at which point *every* virtual thread in the JVM stops being scheduled, including `rpc-reader`. That wedges RPC for every connected client, not just the offending one. (`jdk.virtualThreadScheduler.maxPoolSize` does not help: FJP compensation applies to threads blocked in a `ManagedBlocker`, not to CPU spin.)

Script runners are also the wrong *shape* for virtual threads: virtual threads pay off for many short-lived, mostly-blocked tasks, whereas there are few script runners, they live for the whole session, and they are CPU-active every loop. On a platform thread the OS preempts a runaway script, so it costs CPU share and nothing else — and `Thread.interrupt()` / `InheritableThreadLocal` semantics are unchanged.

Threads created *by* a script's thread (notably `ww-executor-<nanos>` in `GameAPIImpl.walkWorldPathAsync`) inherit its `InheritableThreadLocal`s, which is what lets the runtime attribute their RPC calls back to the owning script. Don't convert these back to virtual threads without re-checking that attribution.

The script-UI render threads (`script-ui <name> #<n>`, `cli/.../gui/scriptui/SandboxWorker`) are platform for a third reason: a failed Dear ImGui assertion parks one **inside a native call, for good** (see the *Script UIs are sandboxed* note under *cli*). A virtual thread there would pin its carrier forever, so each failure would remove one carrier from every virtual thread in the JVM.

The WorldWalker path overlay's worker (`ww-overlay-<walkSeq>`, `GameAPIImpl.newOverlayWorker`) is platform for a different reason: it makes the planner's Panama downcall (`WorldWalker.query`), which pins a virtual thread's carrier for the length of a route search. It deliberately does **not** inherit the script's tag, so its draw calls are the host's and its cleanup is not refused when the script that started the walk is revoked.

Two more platform threads exist for the same reason, both carrying a `// rule-exception:` comment:

- **`rpc-push`** (`RpcClient.pushDispatch`), the one thread every pub/sub push is handed to. A push handler is the route into script code (`ui.event` listeners), so it must not share carriers with anything a spinning script could pin. It inherits no thread-locals, for the reason in the plugin UI bullet above.
- **`ui-event-<owner>`** (`UiEventDispatcher`), one per owner with a listener, running that owner's `ui.event` listeners. These *are* untrusted script code, which is the case the rule above exists for. Each is a single-thread lane with a bounded queue and exits when idle.

Everything else in the host — `ScriptContextChannel`'s worker, `ReconnectController`, `MessageBusImpl` dispatch, the CLI's scan loops — stays virtual. Only the untrusted-code threads and the one RPC thread they could starve are platform.

### `ClientLoss.signOf`: type patterns over an exception

Intentionally violated rule:

- **§Banned (no-instanceof)** — a script hook's exception arrives as a `Throwable`, often wrapped by the script, and the types in its cause chain are the only thing that tells a closed pipe from a fault. One pattern `switch` matches the four exception types that decide it. A method on the exceptions cannot replace it, since the chain may hold any class a script throws, and matching on messages is what this avoids.

### `RpcClient.pushData`: `instanceof` + cast at the wire boundary

Intentionally violated rules:

- **§Banned (no-instanceof, no-casts)** — a push's `data` arrives as a verbatim msgpack value, decoded to `Object`. `pushData` narrows it to `Map<String, Object>` with one `instanceof` and one unchecked cast, falling back to an empty map. This is the same wire-decode boundary `callSync`, `callSyncList` and `MapHelper` already carry a `// rule-exception:` for: msgpack hands back mixed types and Java has no compile-time way to recover the producer's shape. Every topic this host subscribes to carries a map, and everything above this line reads typed accessors.
