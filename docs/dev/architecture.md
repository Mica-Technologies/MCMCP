# Architecture

## Package map

```
com.micatechnologies.minecraft.mcmcp
├── Mcmcp                     @Mod entry; lifecycle, endpoint ownership
├── McmcpConstants            Identity, from the generated Tags class
├── McmcpConfig               Forge configuration; builds endpoint settings
├── McmcpProxy/Common/Client  The client/server split
├── command/                  /mcmcp
│
├── json/                     Gson helpers and the JSON Schema builder
├── protocol/                 JSON-RPC, MCP methods, sessions, dispatch   ← no Minecraft imports
├── mcp/                      Tool/resource/prompt model and registry
├── transport/                Streamable HTTP; endpoint composition
├── game/                     Game-thread bridges, side enum, paths, server tick recorder
├── perf/                     Profiling arithmetic: windows, call tree, GC log   ← no Minecraft imports
├── companion/                Companion framing, handshake, access policy        ← no Minecraft imports
│   └── server/               The companion's server half (Forge channel, peers)
├── chunkload/                Load budgets, health, holds (pure) + ChunkLoadGovernor (Forge)
├── regions/                  Packed indices, change ring, NBT projection (pure) + ChangeTracker
├── anvil/                    Region files, section decode, id remap, chunk digest (pure)
│
├── tools/                    Common + server tools, game-state serialisation
├── resources/                Common + server resources
├── prompts/                  Common prompts
└── client/                   CLIENT-ONLY — never named from common code
    ├── ClientThreadBridge
    ├── ClientInputScheduler
    ├── ClientInputLock
    ├── ClientChatRecorder
    ├── ClientFrameRecorder
    ├── companion/            The companion's client half: forwarder, virtual endpoint
    └── tools/                Client tools, resources, prompts
```

Two boundaries in that layout are load-bearing.

**`protocol/` imports no Minecraft class.** That is what makes the wire format unit-testable without a
running game, and it is what would let a second transport — a Unix socket, an in-process pipe for
another mod — be added without touching the protocol. `McpDispatcher` takes a session and a parsed
`JsonObject` and returns a `JsonObject` or null. It knows nothing about HTTP, headers or sockets.

**`client/` is client-only, in full.** Everything in it references `Minecraft`. A dedicated server that
so much as class-loads one of these dies at startup with Forge's "Attempted to load class … for
invalid side SERVER". Nothing in common code may name these types; they are reached only through
`McmcpClientProxy`. The CI smoke test exists largely to catch a violation of this.

## Request lifecycle

```mermaid
sequenceDiagram
    participant C as MCP client
    participant H as HttpMcpTransport<br/>(worker thread)
    participant D as McpDispatcher
    participant T as Tool handler
    participant G as Game thread

    C->>H: POST /mcp
    H->>H: Origin check, bearer token
    H->>H: Resolve Mcp-Session-Id
    H->>D: dispatch(session, message)
    D->>D: Validate envelope, route method
    D->>T: call(ToolContext)
    T->>G: onGameThread(callable)
    G-->>T: JSON snapshot
    T-->>D: ToolResult
    D-->>H: JSON-RPC response
    H-->>C: 200 application/json
```

Every step before `onGameThread` runs on an HTTP worker. Everything that touches world state runs on
the game thread. Nothing crosses that boundary except immutable JSON.

## The threading rule

This is the most important invariant in the mod.

Minecraft's world state — entities, chunks, inventories, the player, the GUI — is owned by one thread
per side and guarded by nothing at all. Touching it from an HTTP handler thread does not throw; it
corrupts. The failure surfaces minutes later as a `ConcurrentModificationException` in unrelated code,
a half-written chunk save, or a silently desynced client.

So:

1. Every tool that reads or writes game state goes through `ToolContext.onGameThread`.
2. The JSON is built **on the game thread** and the finished `JsonObject` is what crosses back.
3. No Minecraft object reference ever escapes the game thread. `GameJson` exists to enforce this by
   construction — it takes live objects and returns JSON, and its javadoc says outright that every
   method must be called on the game thread.

`GameThreadBridge` has two implementations. `ServerThreadBridge` resolves the `MinecraftServer`
through `FMLCommonHandler` on every call rather than caching one, because the integrated server is a
fresh instance for every world the player opens and a cached reference would schedule work onto a dead
server after the first world exit. `ClientThreadBridge` uses `Minecraft.addScheduledTask`.

`ServerThreadBridge` does not use `addScheduledTask`. Vanilla adds to its queue under a lock the
server thread holds for as long as it runs every queued task, so a worker offering one more waits,
with no timeout, behind everything already there, and the server thread runs all of it in one tick
however long that takes. Instead each task is a `BridgeTask` (#132), offered without a lock to
`ServerTaskPump`, MCMCP's own queue (#133). At the start of every server tick the pump runs tasks one
caller at a time in turn (`FairDrain`), for at most the tick's budget (`TaskBudget`:
`health.mcmcpTickBudgetMs` when healthy, 5 ms while jobs are held, one task while writes are
refused), and always at least one. A `BridgeTask` its caller gave up on before it started does
nothing when the pump reaches it, and its caller is told it never ran; one that had started runs to
the end, and a cleanup the caller left gets its value. The start, not the end, because vanilla's
`tickTimeArray` stops timing before `ServerTickEvent`'s END: work drained there would be missing from
the mean tick time that health and admission go by. When a server stops, everything still queued
is dropped and its callers hear so at once. An integrated server stops ticking while its player has
the game paused, so there, once no tick has drained the pump for a second, an offer, and a caller
still waiting on one, schedules a vanilla task that drains the pump until it is empty.

A follow-up is a task that finishes a write the same call has already made: the read that saves its
undo point, its after-picture, the look for what its held physics would move and the hand-back of
those ticks, a test script's restores. Behind three agents looping 32-cubed fills, the undo capture
waited out the 5 s timeout and was dropped, and fills that had run were left with no undo point. So a
follow-up (`ToolContext.onGameThreadFollowUp`, or every task of a context marked with
`setFollowUp`) is offered to a line the pump serves before anyone's turn, within the same budget, and
its caller waits up to 60 s for it rather than the usual timeout, with no cancellation dropping it.
Each one is small and a caller waits on one at a time, so going first costs the others little. A
call's own writes are never follow-ups, or one call could jump the queue with them; only putting back
is. An emergency stop still refuses a restore, but not a follow-up that only reads or gives back.

Both short-circuit when already on the game thread. Scheduling onto the thread you are already on and
then waiting for it is an instant deadlock.

Both complete their future exceptionally rather than rethrowing. An exception escaping a scheduled
task propagates into the tick loop and crashes the game; a misbehaving MCP tool must not be able to do
that.

### Detecting client liveness

1.12.2 offers no public way to ask whether the client is running — `Minecraft.running` is
package-private and there is no accessor. `ClientThreadBridge` uses `getFramebuffer() != null`
instead: the framebuffer is created during `Minecraft.init()`, so non-null means graphics
initialisation completed. That is both a real liveness test and exactly the precondition the
screenshot tools need.

It cannot detect a client that has *begun shutting down*; nothing public can. The timeout in
`callOnGameThread` is the honest backstop — a task scheduled onto a stopped client simply never runs.

## Registry and side filtering

One `McpRegistry` holds every tool, resource and prompt. Each declares which sides it supports, and
each endpoint filters at list time and at call time.

Registering once rather than per endpoint means one place to add a tool and one place to forget.
Filtering the **listing** matters as much as filtering the call: tool discovery is how a model plans,
and a tool listed but permanently broken produces a plan that cannot work and a failure the model
cannot diagnose.

Names are unique registry-wide and collisions throw. Silently keeping the first or last registration
would make behaviour depend on mod load order — the kind of bug that only reproduces on someone else's
modpack.

Registration is open to other mods, and any registration fires a `list_changed` notification so live
sessions pick it up without reconnecting. See [Extending MCMCP](extending.md).

## Sessions

A session outlives any single HTTP exchange. The transport is a sequence of short POSTs plus,
optionally, one long-lived GET carrying an SSE stream; the client is identified across all of them by
`Mcp-Session-Id`.

Everything that must persist between exchanges lives in `McpSession`: negotiated protocol version,
client capabilities, resource subscriptions, log level, and undelivered server-to-client traffic.

Thread safety is not optional — HTTP workers, the game thread (via resource-change notifications) and
the SSE writer all touch a session concurrently. Every field is volatile, atomic, or a concurrent
collection, and nothing in `McpSession` blocks the game thread.

The outbound queue is bounded at 512 messages, oldest dropped. A client that opens a session,
subscribes to a fast-changing resource and never opens its stream would otherwise grow that queue
without limit inside the game process.

Sessions expire on inactivity rather than waiting for a `DELETE`, swept from the server tick. Clients
crash, lose network, and get killed by their host process, and none of that sends a shutdown.

## Transport threading

`HttpServer` dispatches each exchange to the executor and holds that thread for the exchange's
lifetime. An SSE stream is an exchange that stays open for as long as the client is connected.

So the pool is sized `workerThreads + maxSessions` — one reserved thread per permitted session, plus
the request workers. Sizing for POSTs alone means the first few clients to open streams consume every
thread and all subsequent requests hang, with no error. That is a genuinely nasty thing to diagnose,
and the interaction disappears entirely with the reservation.

Threads are daemons, so a stuck stream can never keep the JVM alive after the game has decided to
exit.

## Error handling philosophy

Two failure kinds, deliberately kept apart:

**Protocol errors** (`JsonRpcException`) mean the request was malformed or could not be routed. They
become JSON-RPC `error` responses. Throwing one from inside a tool handler is almost always a bug.

**Tool errors** (`ToolResult.error`) mean the tool ran and the action failed. They become *successful*
JSON-RPC responses with `isError: true`.

The reason: a JSON-RPC error is handled by the client's plumbing and frequently never reaches the
model, which then retries the identical call forever. A tool error is text the model reads and reacts
to. "There is no player logged in" and "movement control is disabled in the config" are things a model
needs to know, not transport faults.

`McpDispatcher.handleToolsCall` enforces this: a `JsonRpcException` thrown by a handler is converted
into a tool error, *except* for cancellation and timeout, which the client's plumbing genuinely needs
to see.

## Performance tooling

Ten tools answer one loop: an agent builds a block, places a few hundred, and needs to know what that
cost — and when it cost too much, which block, where, and in which method. The
[tool reference](../reference/tools.md#performance) says what each reports; this is why they are
built the way they are.

### No ASM, no mixin

MCMCP ships as one plain mod jar, and a profiler that added bytecode hooks would be one more coremod
in a pack whose problem may well be a coremod. Every instrument here is a hook the game already has:

| Need | Hook |
| --- | --- |
| Cost of each tile entity and entity update | Forge's `TimeTracker`, patched into `World.updateEntities` for `/forge track` |
| Cost of each phase of a tick or frame | vanilla `Profiler` sections, the data behind `/debug` and the F3 pie chart |
| Cost of each TESR and entity renderer | the public renderer maps, wrapped for the length of one profile |
| Which method | `ThreadMXBean.getThreadInfo` on one thread, in a loop |
| GC pauses, heap contents | JMX notifications and HotSpot's `DiagnosticCommand` MBean, reached by name |

The price is that some things cannot be attributed to a single block at all, and the tools say so
rather than guess: a baked-model block has no per-frame call to time, and `Block.updateTick` /
`randomTick` have no hook. Those show up per phase in the section profiles and per method in the
sampler, and the way to measure one is `client_frame_stats` or `server_tick_stats` before and after.

### The instruments are not safe to switch on carelessly

**`Profiler.profilingEnabled` must never be set to `true` directly.** `startSection` and
`endSection` do nothing while it is false, so enabling it while sections are open makes the next
`endSection` pop a stack that nothing pushed — an exception on the game thread. Every point a mod can
run is inside an open section. The server is asked through `MinecraftServer.enableProfiling()`, which
it honours at the top of the next tick; the client is asked by forcing `showDebugInfo` and
`showDebugProfilerChart`, which `runGameLoop` reads at the one point where no section is open — and
which is why `client_profile_sections` visibly shows F3 and the pie chart while it runs. Disabling
mid-tick is safe, and is what `/debug stop` does.

Even enabled correctly, a mod that skips its `startSection` while profiling is off and still calls
`endSection` pops an empty stack. `perf/ProfilerGuard` swaps the profiler's lists for
`GuardedStack`s, which absorb that pop and count it: the client's before its section profile, the
server's at server start and for good, with the server thread as owner so that profiler calls from
any other thread are ignored too.

**`TimeTracker` is static and its call site is in base `World`**, so in singleplayer the client world
feeds the same tracker from the client thread. Results are filtered on `!world.isRemote`. Its
`getAverageTimings()` divides by a fixed 99 whether or not the ring is full, so the tools average the
raw ring's written slots themselves.

**The renderer wrappers live only for the profile window.** While they are in, a mod that fetches its
own renderer out of the map per frame and casts it would fail the cast. Vanilla never does — its only
such cast is for players, whose renderers live in a separate map — but keeping the exposure to seconds
is what keeps it theoretical. Removal walks the maps rather than a saved list, because both
dispatchers cache superclass hits under new keys.

**Every windowed tool sleeps on its own HTTP worker**, touching the game thread twice — to switch the
instrument on, and to read it — and switches it off in a `finally`. A cancelled call that left
Forge's tracker running would tax every tick until someone noticed.

### What is measured, and what it is not

Render timing is `System.nanoTime()` around the call, which measures the CPU submitting draw calls,
not the GPU executing them. `gl_finish` drains the pipeline before and after each call instead; on 27
ender chests that read 1,243 µs a frame against 78. It is an option rather than the default because
it serialises the pipeline and lowers the frame rate it is measuring.

Frame statistics report `renderWork` (`RenderTickEvent` START to END) beside the frame interval,
because under a frame cap or vsync the interval does not move until the cap is breached.

The sampler reports shares of samples, never durations, and drops samples in which the thread was
parked. `only_over_ms` holds samples back per tick and keeps them only if the tick's *measured*
duration reached the threshold — from `TickClock`, not from counting samples, so a sampler
descheduled for half a slow tick does not judge it fast.

### `perf/` imports no Minecraft class

For the reason `protocol/` does not. The arithmetic that turns samples into a percentile, a stack
into a tree, or a histogram line into a row is exactly the part that can be wrong without anything
failing, and it is only unit-testable if it can be constructed without a game. `TickClock` is the
seam that lets the sampler, in common code, ask either side whether a tick just ended without naming
a client class: the server's tick recorder feeds one instance and the client's frame recorder the
other.

Trees go over the wire as indented text, not JSON — nesting is most of what a tree is, and JSON
charges for every level — and anything large goes to `mcmcp/dumps/` with its path returned.

## The server companion

A player's MCMCP reaching the MCMCP on the server they are playing on, over their game connection,
with nothing on the server listening. Operator-facing detail is in [Server companion](../guide/companion.md);
the parts that matter when changing it:

- **It is a transport, not a tool set.** The server runs an ordinary `McpDispatcher(SERVER)`. The
  client's `CompanionForwarder` (an `McpDispatcher` subclass) sends each message over the
  `mcmcp:companion` channel unchanged, and its `McpEndpoint` is started through
  `McmcpEndpoints.startVirtual`, so it has the HTTP transport and orchestrator link of any server
  endpoint. The orchestrator sees `<game>.server` with `via: companion`. A new server tool reaches
  the companion with no companion code, once it is given a class.
- **Framing.** `companion/CompanionFrames` splits messages under the 32,767-byte client-to-server
  payload limit. Vanilla throws past it on the netty thread, and FML then **disconnects the player**.
  `CompanionReassembler` enforces message size, open streams and frame order. `CompanionOutbox` paces
  replies per tick and waits while the connection is not writable. Nothing in Minecraft
  back-pressures custom payloads.
- **Handlers never throw.** An exception escaping a custom-payload handler makes FML end the
  player's connection. Both halves catch everything and drop only the companion state.
- **The hello waits for the world.** A payload sent from `ClientConnectedToServerEvent` arrives
  before the server has a play handler for the player, and the server drops it without a word. The
  client sends its hello on the first tick with a player.
- **Identity and access.** The `Principal` comes from the connection's `EntityPlayerMP` and lives on
  the `McpSession`. `CompanionPolicy` is the `CallFilter`: the dispatcher asks it at list time and
  call time, it holds the tool-to-class table (an allowlist), and it pins player-naming arguments.
  Tools ask `ToolContext.refusal(Capability, ...)`: the config switch for an endpoint caller, the
  grants for a companion one.
- **Lanes.** Only calls that work take one of a player's slots and one of the four workers. Event
  waits, probes, control calls and calls that only wait (`CompanionPolicy.isWaitCall`, `isProbeCall`,
  `isControlCall`, `isIdleCall`) are counted apart, and all but control calls have threads of their
  own. A new tool that can sleep for long belongs in `isIdleCall`: on a worker it holds up every player.
- **Ordering.** Notifications and replies are handled in arrival order on the reading thread, on the
  companion and the orchestrator link alike. On a worker pool, an `initialized` could be overtaken
  by the request behind it.

## Chunk loading

Every chunk MCMCP causes to load goes through `chunkload/ChunkLoadGovernor`, on the server thread:
- it loads from disk with `ChunkProviderServer.loadChunk`, which never generates;
- it paces loads per tick and per minute;
- it watches mean tick time and old-generation heap;
- it holds chunks with Forge tickets, kept under the 25-per-ticket depth Forge silently evicts past;
- it calls `queueUnload` on release, unless a player can see the chunk or something else forces it.

Writes check `isBlockLoaded` and never load. `setBlockState` on an unloaded position would load the
chunk, or generate it. The pure parts (`LoadBudget`, `ServerHealth`, `HoldLedger`, `AdmissionLine`,
`ReadTiles`, `ChunkKeys`, `CubeRequest`) are unit-tested.

**Cubic Chunks cubes (#252).** In a cubic world a column holds no blocks; they are in 16-cubed cubes,
which loading the column does not load. A call that names a `y` range passes a `CubeRequest` (a box's
range for every column, `CubeRequest.blocks`; or the exact cubes its cells, boxes or a target's
`SectionKey`s reach, gathered by a `CubeRequest.Builder` that `ServerChunkTools.cubeBuilder` hands out
only when the call loads and Cubic Chunks is installed, so a vanilla server lists nothing), and once each column is in memory and forced
the governor loads the saved cubes in it with `CubeLoader`. `CubeLoader` reaches
`ICubeProviderServer.getCube(x, y, z, Requirement.LOAD)` by reflection on the API interfaces: LOAD
reads the save and returns null for a cube not there, and never generates. Cube loads share the
round-robin and the budget, eight to one load (`CubeRequest.CUBES_PER_LOAD`).
- **Kept by the column.** `CubeProviderServer.tryUnloadCube` never unloads a cube of a column Forge
  force-loads, so the governor's own force on the column keeps the cubes; no cube ticket is taken.
  (`ICubicWorldServer.forceChunk(ticket, CubePos)` was not used: it and its unforce look the cube up
  with a GENERATE requirement, and a ticket evicts silently past its cube depth.)
- **Given back with the column.** The hold records each cube MCMCP loaded (`HoldLedger.Hold`). When a
  hold ends, a cube whose column another hold still holds passes to that hold; the rest come back in
  `Released.cubes`, the column is unforced, and Cubic Chunks' own `ChunkGc` (every
  `chunkGCInterval`, 200 ticks) unloads whichever of them no player or ticket keeps. MCMCP never
  unloads a cube itself: there is no call for one cube, `queueUnload` is a no-op in a cubic world,
  and `ICubicWorldServer.unloadOldCubes` is the whole world's.
- **Bounded per call, not by the caps.** `chunks.maxCubesPerCall` is checked in `admit` before
  anything is held, and a tiled read shrinks its pieces to stay within it.
- A world that is not cubic never builds a cube queue, and its replies carry no `cubes` block.
- **Whether a column or cube is saved is asked of `CubeLoader`, never of `isChunkGeneratedAt`**
  (`columnExists`, `columnSaved`, `isSaved`; #261). Cubic Chunks' own answers come only from region
  files it has already open: for any other, regionlib looks for the file under a path with its name in
  it twice and says "not there", so after a restart every saved column and cube read as never
  generated. `CubeLoader.SaveProbe` looks for the region file and, if there is one, reads the entry,
  which opens it. A never-generated column is thus told without a queued load, as in a vanilla world.
  Where the save is in another storage format the answer is null, and the load itself decides:
  `loadChunk` reads the save and returns null for a column that is not in it, without generating.

### Hold caps: one model

The caps broke five times (#121, #142, #167, #192, #214), each time because a count, a room
calculation and a message disagreed about who a cap covers. They now share one definition in
`HoldLedger.Scope`, and `checkCaps`, `room` and the admission line all use it:

| Scope | Config key | Counts the holds of |
| --- | --- | --- |
| caller | `chunks.maxHeldChunksPerCaller` (512) | one caller key |
| player | `chunks.maxHeldChunksPerPlayer` (0 = the server's) | every agent of one companion player |
| server | `chunks.maxHeldChunks` (1024) | everyone |

A new hold fits a scope when the chunks already held there plus the chunks it adds to that scope
stay within the cap. The narrowest scope that does not fit is the one reported.
`roomIsExactlyTheLargestFreshHoldTheCapsAdmit` pins `room` to `checkCaps`.

Who a caller is (`ToolContext.callerKey`), and what follows from it:

| Caller | Key | Caps it counts toward | Who may renew or release its holds | Ended by |
| --- | --- | --- | --- | --- |
| Endpoint agent | `endpoint/<caller id>` | caller, server | any endpoint caller | release, idle, lease |
| Companion agent | `player:<uuid>~<caller id>` | caller, player, server | any agent of that player, or the endpoint | as above, and its player's logout or lost access |
| Background job | `job:<id>` | caller, server | the endpoint | the job's end; never its owner's logout or release-all |
| `server_run_test` step | its test's key | as its test | as its test | as its test |
| Cubic Chunks cube (#252) | none: rides on its column's hold | none; the column counts as one chunk, whatever it carries (bounded per call by `chunks.maxCubesPerCall`) | as its column's hold | its column's last hold |

`<caller id>` separates agents on one connection: the orchestrator's stamp, or the call's `agent`
argument. `everyKindOfCallerCountsTowardExactlyTheCapsTheCallerMatrixSays` is this table as a test,
the cube row included.
The per-minute load budget (`loadsPerMinutePerCaller`) is keyed the same way.

**Freed room is reserved.** A call refused by a cap that would fit once other callers' running calls
end joins `AdmissionLine` (30 s), and the server tick admits, oldest first, every waiter that fits.
Room that has come free is reserved for the waiters it fits (`reservations`), and a fresh call that
fits the caps still waits if it would take that room (`mustYield`). Without this rule a tiled read
that gave a piece back took the room straight back, and the waiter never got in. A waiter that does
not fit yet reserves nothing, deliberately: strict first-come-first-served would stall every small
load behind one big load waiting on a long write. A caller with a call in progress never yields: it
may be a `server_run_test` step whose own test's hold is the room reserved (#132). A cap filled only
by lasting holds is refused at once. A waiter is only ever told its own counts, never those of the
waiter it yielded to (#192).

**Tiled reads use fixed pieces** of `chunks.readTileChunks`. Sizing them to the room left, as
before, let one agent's back-to-back reads take a whole cap and keep it for forty minutes.

## After a write

`tools/AfterCall` runs once per server call, or per part of a job, when the handler has returned
(`ToolContext.finishWrite`). It does what belongs to no single tool:

- **Light at unloaded borders (#266).** Vanilla's `checkLightFor` does nothing unless every chunk within
  16 blocks is loaded, and says so to nobody. `SkyLight.setBlockState` notes such cells in the call's
  `LightEdges`, and `LightSettle` afterwards loads the chunks round them, a group at a time, and spreads
  the light, or reports them when the call may not load. No write tool has any code of its own for it.
- **Storage warnings (#273).** `StorageWatch` walks MCMCP's folders every ten minutes on the
  housekeeping thread, never the server's, and `AfterCall` adds the warning to calls that add files.

## Tile entity lists and hitches

`game/TileEntityLists` puts a `perf/IndexedList` in place of each server world's `loadedTileEntityList`
as the world loads (#269). It replaces a list and patches no method, so there is still no mixin. The list
must answer exactly as `ArrayList` would, so its set is dropped at any change it does not know to be an
addition. `perf/HitchLog` records ticks over half a second with what they were doing; the health level
for calls leaves out one that stands alone, and chunk loading's own health does not.

## Change tracking

`regions/ChangeTracker` puts an `IWorldEventListener` on every server world. It sees every
client-synced block update. Changes made while an MCMCP tool's game-thread task runs are counted,
not stored, and `ToolContext.GameTaskObserver` marks those tasks. A `BreakEvent` or `PlaceEvent` in
the same tick credits a player. Updates written without the client-sync flag, and terrain
generation, never reach the listener.

## Region import

`server_import_regions`, `server_export_regions` and `server_regen_chunks` (#260) move whole
chunks. The pure half is `anvil/`: reading a region file (`AnvilRegionFile`, every length checked
against the file, including Forge's 255-sector chunks), decoding a section in either layout
(`AnvilSection`: vanilla Blocks/Add/Data, or RoughlyEnoughIDs' `Palette`), mapping ids by name
(`IdTable`, `IdRemap`), the chunk digest (`ChunkDigest`), the selection and mask (`ChunkSelection`),
the natural-terrain list (`NaturalBlocks`), the manifest (`RegionManifest`), upload naming and piece
order (`UploadPieces`) and the result's counts (`ImportTally`). All of it is unit-tested as plain
Java. The Forge half is `tools/RegionChunks` and `tools/ServerRegionImportTools`.

Things that are easy to get wrong:

- **An export has an owner** (`RegionExports`, #264), written into its folder by the call that made it,
  from the connection. Only that player and the operator may add to, see or remove it, and an unreadable
  owner counts as none, which is the operator's. Its tools are separate from `game_storage` because the
  companion's allowlist goes by tool name and `game_storage`'s `expire` takes everyone's files.
- **One digest for both sides.** A source chunk's states are canonicalised (`BLOCK_STATE_IDS`, so a
  meta the block folds into another state hashes as that state) before hashing; a chunk the server
  saved is hashed as saved, since the server only ever writes canonical ids. An absent section and a
  section of air hash the same, and an unset biome is -1 either way. Tile entities are hashed by
  position and id only: a tile entity made from an imported tag writes its tag back with fields of
  its own, so hashing the data would never let a re-run find a chunk unchanged.
- **The world's chunk is read through the game's own writer** (`AnvilChunkLoader.writeChunkToNBT`,
  by its SRG name), so a mod that patches that writer (an id extender) is honoured. A chunk not
  loaded is read from the saver's queue first (`chunksToSave`) and only then from disk.
- **Two ways to write.** A loaded chunk is replaced in place, in one server-thread task with its
  backup. A chunk not loaded is built as a new `Chunk` that is never put in the loaded map and handed
  to `AnvilChunkLoader.saveChunk`. That path is refused when a player is within view distance + 2
  (Forge loads for players off the server thread, and a save landing under such a load is lost), when
  Forge's dormant chunk cache is on (it would hand the old object back), when the saved chunk has
  entities (it is loaded and replaced in place instead, so they stay), and while the save thread is
  writing that position (`chunksBeingSaved`: a save queued then is dropped without a word).
- **Every import is marked populated.** Left unpopulated, the game would decorate the chunk again the
  next time its neighbours load.
- **Light.** `generateSkylightMap` always runs (it is also what sets the height and precipitation
  maps), then the source's light and height map are laid over it when the source says its light is
  done.
- **Backups never lose a chunk.** The old NBT is written, stream closed, before the swap, in the same
  task. A backup keeps the first copy of a chunk, so a job's parts can share one. Its manifest is
  written in `finally`, also after a cancel.
- **Verify reads back** a loaded chunk through the writer, and an unloaded one from the saver's queue,
  or from disk once the save thread has finished with it.

Access: companion callers need the `regions` class (nobody has it by default); endpoint callers need
`regions.enableRegionImport` and, for writes, `permissions.allowWorldEdits`. Restoring a region
backup through `server_undo` checks the import's access too (`CompanionPolicy.admit` for
`server_import_regions`), on top of `server_undo`'s own `write` class. A `dir` source is refused
through the companion.

## Configuration snapshots

`McpEndpointSettings` is immutable and built once when an endpoint starts. The transport never reads
`McmcpConfig`.

Two reasons: the transport is testable without Forge's config system loaded, and a config edit
mid-session cannot move the bind address out from under a running socket. Applying new network
settings is an explicit restart, which is what `/mcmcp restart` does.

Permission and limit checks *are* read live, per call, because those are cheap and an operator turning
off `allowWorldEdits` should take effect immediately.

## Lifecycle

| Phase | What happens |
| --- | --- |
| `preInit` | Config loaded; common tools, resources and prompts registered |
| `init` | Proxy registers the side-specific catalogue |
| `postInit` | Client endpoint binds; JVM shutdown hook installed |
| `init` (also) | Companion permission nodes registered; chunk-ticket callback set; change tracker hooked |
| `FMLServerStartingEvent` | `/mcmcp` registered; companion dispatcher built; change ring created; server endpoint binds if enabled |
| `ServerTickEvent` | Session sweep every 600 ticks |
| `FMLServerStoppingEvent` | Server endpoint stops; companion peers dropped; every chunk hold released; server journal closed |

Endpoints bind **after** registration, not during it. An endpoint that binds in `preInit` accepts
calls while registries are still being populated, and the first tool call would observe a
half-constructed game.

`FMLServerStoppingEvent` rather than `Stopped`: on a client, "server stopping" is the player leaving a
singleplayer world, and the endpoint's tools reference that world. Holding the port open past that
point leaves a live endpoint answering questions about a world that no longer exists.

### Jobs and the emergency stop

`jobs/` runs a long write or read as parts, each an ordinary tool call in a `JobContext`. The context
carries the job's own cancellation and progress, takes chunk holds as `job:<id>`, and waits before
every game-thread step while the job is paused or the server is struggling. `Job` and `JobParts`
import no Minecraft class and are unit-tested. `ServerJobs` is the Forge half: the world folder, the
`mcmcp.jobs` and `mcmcp.estop` notifications, and the chat line.

`game/Estop` is one JVM-wide state, so in singleplayer the server's stop also stops the client. The
dispatcher refuses every tool that is not read-only while it is set, except a short list in
`McpDispatcher.ESTOP_EXEMPT` of tools that only make things stop. `ToolContext.onGameThread` ends a
mutating call that was already running. A client learns of its server's stop from a companion frame
(`TYPE_ESTOP`), which an older client ignores. A new tool that changes anything must not be marked
read-only, or a stop will not stop it.

A failed bind never takes the game down. The overwhelmingly common cause is a port already in use, by
another game. The transport then binds port 0 (a free port the system chooses) rather than the next
port up, because the next one up is another side's or another dev launch's default. A script that
still uses the configured port reaches the *other* game, so every response is stamped with an
`Mcmcp-Instance` header for a script to check.
