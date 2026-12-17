# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Purpose

MCMCP is a Minecraft 1.12.2 Forge mod (mod id `mcmcp`) that embeds a Model Context Protocol server in
a running game. It produces a single mod jar with no third-party runtime dependencies.

It also contains the **orchestrator** (`orchestrator/`, Rust): a separate program that lets several
running game instances be driven through one MCP endpoint. See "The orchestrator" below.

Two independent MCP endpoints:

- **Client** (`:25585`, on by default) — runs in a player's game client, controls that player through
  the same input path a keyboard uses. Works on any server the player can join.
- **Server** (`:25586`, off by default) — runs in a dedicated or integrated server. Authoritative
  world state, direct block writes, commands with server authority.

## Commands

Set `JAVA_HOME` to a **Java 21** install before each `./gradlew` invocation. RFG requires the Gradle
JVM to be 21+ (17 works with a deprecation notice), Gradle 8.9 supports running on ≤ 22, and CI uses
21. The compiler and mod code target Java 8 regardless.

```bash
export JAVA_HOME="C:/Users/<user>/.jdks/azul-21.0.x"      # Windows
export JAVA_HOME="/Users/<user>/Library/Java/JavaVirtualMachines/azul-21.0.x/Contents/Home"  # macOS

./gradlew setupDecompWorkspace          # first time, or after clean
./gradlew build                         # compile + test + jar
./gradlew test                          # unit tests only
./gradlew test --tests '*McpSessionTest'
./gradlew runClient                     # dev client — MCP on 25585 / 25586
./gradlew runServer                     # dev server — MCP on 25587 / 25588
./gradlew runClient -Prosetta           # Apple Silicon: LWJGL2 under Rosetta 2
./gradlew clean

bash .github/scripts/server-smoke-test.sh     # boot a server + drive a real MCP handshake
bash .github/scripts/orchestrator-e2e.sh     # boot a server + drive a real MCP client through the orchestrator

# The server companion end to end: a dev server (McmcpDev on companion.allowedPlayers) and a dev
# client joined to it, its orchestrator port pointed at the check's. Local only, like the next one.
python .github/scripts/companion-check.py <state-dir> --link-port 26580

# A singleplayer world's server tools over the link (#215). Local only: a dev client with
# enableServerEndpoint=false and its orchestrator port pointed at the check's.
python .github/scripts/singleplayer-check.py <state-dir> --link-port 26580

# Two instances at once — the configuration the orchestrator exists for, and the only place
# aggregation, focus and fan-out are reachable. Local only: it needs a dev CLIENT, which needs a
# display, so CI cannot run it. Start runServer and runClient, then:
python .github/scripts/two-instance-check.py
```

The orchestrator is a separate Cargo workspace. **Rust is not on the default PATH here**:

```bash
export PATH="$HOME/.cargo/bin:$PATH"
cd orchestrator
cargo test --workspace              # unit tests
cargo fmt --all --check             # CI enforces this
cargo clippy --workspace --all-targets   # CI runs with -D warnings
cargo build -p mcmcp-orchestrator   # headless binary and shim
cargo build -p mcmcp-orchestrator-app    # the desktop app

python -m pip install -r docs/requirements.txt && mkdocs serve   # wiki preview
```

## Architecture

Full detail in `docs/dev/architecture.md`. The parts that are not obvious from the file listing:

### Three package boundaries are load-bearing

**`protocol/` imports no Minecraft class.** That is what makes the wire format unit-testable without a
running game. `McpDispatcher` takes a session and a parsed `JsonObject` and returns a `JsonObject` or
null; it knows nothing about HTTP, headers or sockets. Keep it that way — it is also what would let a
second transport be added without touching the protocol.

**`perf/` imports no Minecraft class either**, for the same reason: the profiling arithmetic
(percentiles, the call tree, the slow-tick filter, the heap histogram parser) is what can be wrong
without anything failing. `perf/TickClock` is how the sampler in common code reads the client's frame
clock without naming a client class.

**`client/` is client-only, in full.** Everything in it references `Minecraft`. A dedicated server
that class-loads any of it dies at startup with Forge's "for invalid side SERVER". **Nothing in
common code may name these types** — they are reached only through `McmcpClientProxy`. This is the
single easiest way to break the mod, and the CI smoke test exists largely to catch it.

**`events/`, `companion/`, and the pure halves of `chunkload/` and `regions/`, import no Minecraft class either.**
The event ring, cursor, filter and chat attribution behind `game_events_wait`; the companion's framing, reassembly limits, outbox pacing, handshake and access policy; the chunk-load
budget, health state machine and hold ledger; the packed-index codec, change ring and NBT projection.
These are what can be wrong without anything failing, so they are unit-tested as plain Java. Their
Forge halves (`companion/server/`, `ChunkLoadGovernor`, `ChangeTracker`) are thin.

### The server companion

A player's MCMCP reaches a server's MCMCP over their game connection (`mcmcp:companion`); nothing on
the server listens. It is **a transport, not a tool set**: the server runs an ordinary
`McpDispatcher(SERVER)`, and the client forwards MCP to it unchanged and shows it as a virtual
`.server` endpoint. Four rules learned the hard way:

- **A client-to-server payload over 32,767 bytes disconnects the player.** Frame everything
  (`CompanionFrames`).
- **An exception escaping a custom-payload handler disconnects the player.** Catch everything there.
- **A payload sent from `ClientConnectedToServerEvent` is dropped silently.** Send on the first tick
  with a player.
- **Access is an allowlist of tool classes** (`CompanionPolicy.CLASSES`). A new server tool is not
  served over the companion until it is given a class. Identity comes from the connection, never
  the request. `/mcmcp companion allow|revoke|on|off` is refused through a tool call, so an agent
  cannot widen its own access.

Chunk loads go through `ChunkLoadGovernor` and nowhere else; writes check `isBlockLoaded` and never
load, because `setBlockState` on an unloaded position loads or generates the chunk. The one place
MCMCP generates is `ChunkPregen` (`server_pregen_chunks`, #138). It is paced per tick by its caller,
and it gives back only the chunks it loaded. Never save or unload the world as a whole from it.

**The hold caps have one definition: `HoldLedger.Scope`** (caller, player, server). Every count, room
calculation, refusal message and admission decision goes through it, and the caller matrix in
`docs/dev/architecture.md` says what each caller key counts toward. Five past bugs (#121, #142,
#167, #192, #214) were all one piece of code disagreeing with another about who a cap covers. So:
- never count holds by hand or parse a caller key outside `HoldLedger`;
- a new kind of caller gets a row in the matrix and in its table-driven test;
- a tool that loads goes through `acquire`, which waits its turn in `AdmissionLine`;
- a large read is tiled with `ServerChunkTools.walk`, which uses fixed `chunks.readTileChunks`
  pieces and is never sized to the room left.

### The threading rule

Minecraft's world state is owned by one thread per side and guarded by nothing. Touching it from an
HTTP worker does not throw — it corrupts, and surfaces minutes later somewhere unrelated.

1. Every tool touching game state goes through `ToolContext.onGameThread`.
2. Build the JSON **inside** the callable; the finished `JsonObject` is what crosses back.
3. No Minecraft object reference ever escapes the game thread. `GameJson` enforces this by
   construction.

Both `GameThreadBridge` implementations short-circuit when already on the game thread (scheduling onto
the thread you are on and then waiting is an instant deadlock) and complete futures exceptionally
rather than rethrowing (an escaping exception on the game thread crashes the game).

**On the server side, work does not go through `addScheduledTask`** (#133). `ServerTaskPump` drains
MCMCP's own queue at the start of each server tick (inside vanilla's tick timing, so health sees
it), round-robin by caller, within a per-tick budget that shrinks as the server struggles
(`health.mcmcpTickBudgetMs`). Every task is a `BridgeTask`: a caller that times out or is cancelled
before its task starts marks it abandoned, the pump skips it, and the caller gets a retryable `busy`
tool error — never a task that runs after nobody is waiting.
That retried-but-still-queued pile-up is what froze AltoTEST (#132). Do not add a server-side path that
calls `addScheduledTask` from a worker; the client bridge still uses it.
A step that finishes a write already made — the undo-point capture, the after-picture, the physics
hand-back, the chunks touch, a test's restores — goes through `ToolContext.onGameThreadFollowUp` (or a
`setFollowUp` context): first in the queue, waited for 60 s, not dropped for a cancel. Dropped behind
other callers' fills, it left writes with no undo point. A new multi-step write tool needs the same.

**Server health gates work.** `ServerLoad` (fed by the governor and by `ServerWatchdog`, a thread off
the server thread) is ok / throttled / paused / stalled, from mean tick time, heap and, on a dedicated
server, real TPS (`TickClock.ticksPerSecond`: the mean tick leaves out the gaps between ticks, so a
thread frozen 2.5 s in every 3 read 0.2 ms and 20 TPS). Jobs wait from throttled; writes are refused
from paused (`McpDispatcher.admissionRefusal`), except diagnostics, estop, release and job control. A
new diagnostic or control tool that must keep working on a struggling server belongs on that list.

### Nothing is worked out from a position before it is checked (#219)

A `server_set_blocks` with no cells drew a box round nothing, the whole integer range, and one
vanilla `getEntitiesWithinAABB` over it held a live server's thread until the server was killed.
A read of the tools then found the same family in a dozen places. The rules that came out of it:

- **Positions are checked once, in the dispatcher** (`mcp/CoordinateBounds`): x and z within
  30,000,000 of 0, y too (a Cubic Chunks world is that tall, #248), under the names positions go by (`x`, `toZ`, ...) and inside the
  lists that hold them (`cells`, `box`, `to`, ...). A new argument that carries positions under a new
  name goes on those lists. A step that resolves its arguments late (`server_run_test`) checks again.
- **Never scan a box round a call's cells.** Its cost is its area, not the cells. Walk the cells'
  own chunks (`DeferredNeighbours.dropChunks`, `getLoadedChunk`), in slices.
- **`ChunkKeys.box` refuses over 262,144 chunks.** Check `boxCount` first to refuse in your own words.
- **A fold over a list starts from its first element, not from `Integer.MAX_VALUE`,** and an empty
  list returns before anything is derived from it.
- **`for (v = min; v <= max; v++)` never ends at `Integer.MAX_VALUE`,** and `max - min + 1` wraps.
  The dispatcher's check keeps both out of reach; do not rely on a volume limit computed in `int`.
- **A read never touches an unloaded chunk** (`isBlockLoaded` first): the read loads or generates it.
- **No tool takes 0-255 for granted** (#248). The world's y is `WorldHeight.of(world)` /
  `server(dim)` / `client()`, a pure `YRange`, and reads and writes both reach all of it. **A cell is
  keyed by `CellKey` (a section by `SectionKey`), never packed into a `long`** (#253):
  `BlockPos.toLong` keeps 12 bits of y, so two cells 4,096 apart shared a key and a write or its undo
  landed on the wrong one. Only a mod's own packed position in NBT stays a long, and is left alone
  where it cannot hold the y. In a Cubic Chunks world `chunk.getBlockState` and
  `getBlockStorageArray` load or miss the cube: read through `WorldHeight.section`, `forEachSection`
  or `loadedState`, which see loaded cubes only. Every vanilla path keeps its exact behaviour and
  messages; `YRange.VANILLA` is what the vanilla overloads pass.
- **Every block write goes through `SkyLight.setBlockState`, and every neighbour notification through
  `SkyLight.notifyLoaded`** (#220). Vanilla's own notifying (`setBlockState` with flag 1,
  `notifyNeighborsOfStateChange`) reads each of the six neighbours, which loads or generates the
  chunk beside a write on a chunk's edge. MCMCP switches it off and tells loaded neighbours only.
- **An item use holds, or refuses for, the chunk its clicked face opens onto** as well as the clicked
  block's: that is where the item places.
- **`ServerTaskPump` names the task it is running** (`TaskCaller.describing`), so a stall report can
  say which call holds the thread after its caller timed out. An unsliced read loop of MCMCP's own
  calls `ServerTaskPump.checkpoint()` so the watchdog can stop it; a write is never stopped half way.
- **Every way a companion caller can make a tool run goes through `CompanionPolicy.admit`,** not only
  the dispatcher: a nested step once reached the console's authority by checking the class alone.

### Protocol errors vs tool errors

This distinction is the thing most likely to be got wrong when adding a tool.

- `JsonRpcException` → a JSON-RPC `error` response. For malformed or unroutable requests only.
- `ToolResult.error(...)` → a **successful** response with `isError: true`. For "the tool ran and the
  action failed": no player logged in, block out of range, permission disabled in config.

A JSON-RPC error is eaten by the client's plumbing and frequently never reaches the model, which then
retries the identical call forever. `McpDispatcher.handleToolsCall` converts a handler's
`JsonRpcException` into a tool error, except for cancellation and a client-thread timeout (the client
bridge cannot tell a task that started from one that did not). On the server every timeout is a
`ToolBusyException` tool error: a step that never started says nothing changed and when to retry; one
that started and did not finish says `busy.effectUnknown` and to check the world before retrying.
As a `-32006` it had models resending writes that were still running.

### Registry and side filtering

One `McpRegistry` for both endpoints. Everything declares its supported sides; filtering happens at
list time *and* call time. Filtering the listing matters as much as the call — a tool listed but
permanently broken produces a plan that cannot work and a failure the model cannot diagnose.

Names are unique registry-wide and collisions throw, so behaviour never depends on mod load order.

### Configuration snapshots

`McpEndpointSettings` is immutable and built once at endpoint start; the transport never reads
`McmcpConfig`. Network settings therefore need `/mcmcp restart`, not just `/mcmcp reload`. Permission
and limit checks *are* read live, per call.

### The orchestrator

`orchestrator/` is a Cargo workspace: `core` (the library), `cli` (headless binary **and** the stdio
shim), `app` (Tauri desktop). It exists because `clientPort` defaults to 25585 everywhere, so a
second game cannot bind — and because three MCP entries means three copies of a 45-tool catalogue in
every request a model makes.

**The link is inverted.** The game dials out (`transport/ReverseTransport`), so nothing in the game
listens and nothing can collide. Presence is the socket: no registry file, no heartbeat. The wire
format is newline-delimited JSON-RPC over plain TCP, and `link/LinkProtocol.java` and
`orchestrator/core/src/link/protocol.rs` are **one protocol with two implementations**. Nothing but
discipline keeps them in step, which is why `orchestrator-e2e.sh` exists — it is the only place the
two halves meet, and a mismatch fails at runtime rather than at compile time.

**The router is a proxy, not a tool server.** It works on `serde_json::Value` throughout and never
deserialises MCP messages into typed structs: it forwards messages it did not author between two
peers that may both be newer than it is, and a typed layer would silently drop fields this build has
not been taught about.

**Errors follow the mod's rule.** Addressing failures — nothing connected, ambiguous focus, a tool
that instance lacks — are `isError: true` results, never JSON-RPC errors.

**Every routed result is stamped with its instance**, three ways. Focus is sticky and a human can
change it at any time; without the stamp a model would keep acting on its memory of what was focused.

**The GUI has no privileged path into the core.** Approvals and gate prompts are channels the CLI
answers by policy and the app answers with a dialog. Approving, revoking and changing gating are
`Authority::Human` only and are deliberately not tools — a model that can approve an instance can
widen its own reach.

**Never create a git tag for the orchestrator.** `build.gradle:1555` resolves the mod's version with
`git describe --abbrev=0 --tags` and no `--match`, so *any* tag in this repository becomes the mod's
version. A tag like `app-0.1.0` would silently land in the jar manifest, `mcmod.info` and
`McmcpConstants.MOD_VERSION`. The orchestrator's version lives in `orchestrator/Cargo.toml`, and its
binaries attach to the mod's release.

## Conventions & gotchas

### Gson is pinned to 2.8.0

Minecraft 1.12.2 bundles it, and MCMCP uses that copy rather than shading a newer one. Missing APIs
worth knowing before reaching for them:

- `JsonParser.parseString` — 2.8.6+. Use `new JsonParser().parse(...)`.
- `JsonObject.keySet` — 2.8.1+. Use `entrySet()`.
- `JsonObject.deepCopy` — 2.8.2+. `JsonSchema.build()` round-trips through `Json.write`/`Json.parse`.

`json/Json.java` wraps around these gaps and does tolerant coercion, because MCP arguments are
frequently model-generated and arrive with the wrong primitive type.

### 1.12.2 API notes

- **A `@SideOnly(CLIENT)` method on a common class fails only when called.** FML strips it from a
  dedicated server, and calling it throws `NoSuchMethodError`. Unlike a client-only class, it does
  not fail at load, so the smoke test's load check cannot see it. `Biome.getBiomeName`,
  `CreativeTabs.getIndex` and `CreativeTabs.getTabLabel` have all been caught this way. Check the
  annotation in the decompiled source before calling a vanilla method from common code.
- **Call vanilla methods directly, not by reflective name.** A released jar has SRG names at runtime,
  so `getDeclaredMethod("getText")` on a `GuiTextField` works in a dev client and finds nothing in
  production. When reflection is unavoidable (for a protected member), look up both names, as
  `ClientGuiTools` does.
- `Minecraft.running` is package-private with no accessor. `ClientThreadBridge` uses
  `getFramebuffer() != null` as the liveness signal — non-null means `Minecraft.init()` completed.
- **`EntityPlayerSP.getPosition()` rounds, it does not floor.** It is overridden as
  `new BlockPos(posX + 0.5, posY + 0.5, posZ + 0.5)`, so at a block centre it names the block one over
  on X and Z. `EntityPlayerMP` has no such override, so using it made the two endpoints disagree about
  where the same player stood. Always use `GameJson.blockPosOf(entity)`.
- **`mc.objectMouseOver` is a frame stale inside a scheduled task.** It is recomputed by
  `EntityRenderer.getMouseOver` during rendering, so a tool that turns the camera and reads it in the
  same task sees the pre-turn target. Post-action reports use `ClientStateTools.freshLookTarget`;
  `client_looking_at` keeps `objectMouseOver` because that is what interaction actually acts on.
- `ScreenShotHelper.saveScreenshot` must run on the client thread; it reads the framebuffer, which
  needs a live GL context.
- Setting `mc.player.inventory.currentItem` is enough to change hotbar slot;
  `PlayerControllerMP.syncCurrentPlayItem` sends the packet next tick.
- Synthetic input goes through `KeyBinding.setKeyBindState` + `KeyBinding.onTick`. Both are needed:
  `setKeyBindState` drives `isKeyDown()` for movement, `onTick` drives `isPressed()` for click-style
  bindings.
- **Never set `Profiler.profilingEnabled = true` yourself.** `endSection` is a no-op while it is
  false, so enabling it with sections open makes the next `endSection` pop an empty list and throw on
  the game thread — and every point a mod can run is inside an open section. Server:
  `MinecraftServer.enableProfiling()`, honoured at the top of the next tick. Client: force
  `gameSettings.showDebugInfo` + `showDebugProfilerChart`; `runGameLoop` rewrites the flag from them
  every frame at section depth 0, so nothing else holds. Setting it to `false` mid-tick is safe.
- **Forge's `TimeTracker` is static and hooked in base `World`**, so the client world feeds it too in
  singleplayer — filter on `!world.isRemote`. `ForgeTimings.getAverageTimings()` divides by a fixed
  99 regardless of how many slots were written; average `getRawTimingData()`'s non-zero slots.
- **`Minecraft.profiler`, not `mcProfiler`**, in this mapping.
- **`addScheduledTask` blocks, with no timeout, while a scheduled task runs** (the client bridge, and
  vanilla's own network threads on the server). Minecraft drains the
  queue inside `synchronized (scheduledTasks)`, so a long task holds the lock and every other
  thread's `addScheduledTask` waits on it — the bridge's own timeout only starts once a task is
  queued. Anything long (a world launch, a world leave) goes through `ClientDeferredTasks`, never the
  bridge. A world launch run from the queue hung every MCMCP call for as long as Forge's mod-mismatch
  prompt waited.
- Game directory comes from `Loader.instance().getConfigDir().getParentFile()` — stable on both sides,
  unlike the client-only `Minecraft.gameDir`.
- **`EntityPlayerSP.sendChatMessage` is not how chat is sent.** It only sends the packet. The real
  path is `GuiScreen.sendChatMessage`: Forge's `ClientChatEvent`, the sent-message history, then
  `ClientCommandHandler.executeCommand`, and only then the packet. Skipping it meant every
  client-side command — `/malisis` and anything else registered with `ClientCommandHandler` — went to
  the server and came back "Unknown command", indistinguishable from the mod not registering it.
  Same shape as the `mouseClicked` bug below: an inner step mistaken for the entry point.
- **`GuiScreen.mouseClicked` is not how a click is delivered.** The real path is `handleInput()` →
  `handleMouseInput()` → `mouseClicked`, and a screen may override `handleMouseInput` and never reach
  the last step. MalisisCore's screens hit-test `Mouse.getX()/getY()` themselves, so calling
  `mouseClicked` on them clicked nothing while reporting success — every Malisis screen was silently
  unclickable, and it produced a false bug report against a working widget. `SyntheticMouse` sets
  LWJGL's mouse state and plays the click out over three real frames (hover, press held, release),
  each event through Forge's `MouseInputEvent.Pre` → `handleMouseInput()` → `Post`. Skipping the
  events missed mods that take clicks there (#169); doing it inside one task missed lists that poll
  `Mouse.isButtonDown` while drawing (`GuiSlot`, `GuiScrollingList`, #166). This is the mouse twin
  of the `handleKeyboardInput` problem `client_gui_key` already worked around; assume any new input
  tool has the same trap.
- **Convert mouse points with the open screen's own `width`/`height`, not `ScaledResolution`.** That
  is what vanilla reads the mouse with, and a screen laid out at its own size (LDIC) differs (#163).
- **LWJGL's mouse origin is bottom-left**, GUI space and screenshots are top-left. `SyntheticMouse`
  flips Y once, in `toLwjglY`. If clicks land a consistent distance from the wrong edge, start there.
- **Set both `x`/`y` and `event_x`/`event_y`.** Vanilla's `handleMouseInput` reads the event pair;
  MalisisGui reads the plain pair. Setting one works on half the screens in the wild.

### Do not edit `build.gradle`

It is the GregTechCEu buildscript verbatim. Project configuration lives in `buildscript.properties`,
`gradle.properties`, `dependencies.gradle`, `repositories.gradle` and `addon.gradle`. The auto-update
check is disabled via `systemProp.DISABLE_BUILDSCRIPT_UPDATE_CHECK`; it would overwrite the file and
wipe the `addon.gradle` customisations.

### Dev launch ports

`-Dmcmcp.dev.port` is a **base**: the client endpoint takes it, the server endpoint takes base+1. A
`runClient` that opens a singleplayer world runs both endpoints in one JVM. `runClient` gets
25585/25586 and `runServer` gets 25587/25588. Override with `-PmcpBasePort=26000`.

Both dev properties are defaults only — a value in `config/mcmcp.cfg` always wins.

To test the client endpoint, get a dev client into a world without touching the GUI:

```bash
./gradlew runServer                                              # terminal 1
DEV_USERNAME=McmcpDev ./gradlew runClient -PmcJoin=127.0.0.1:25565   # terminal 2
```

`-PmcJoin` becomes vanilla's `--server`/`--port`, so `Minecraft.init()` opens `GuiConnecting` instead
of `GuiMainMenu`. 1.12.2's menu buttons are mouse-only and MCMCP has no tool for driving GUI widgets,
so this is the only way to reach a world unattended.

### Version

Derived from the latest git tag (`YYYY.MM.DD`, with `+N` for a second same-day release). A checkout
with no tags builds as `NO-GIT-TAG-SET`, which is expected locally; CI tags before building.

### Adding a tool

Descriptions are mandatory and the builder enforces it — the description is the entire basis on which
a model decides to call the tool. Set the MCP annotations (`readOnly()`, `destructive()`,
`idempotent()`) honestly: clients auto-approve read-only tools and gate destructive ones behind human
confirmation. `readOnly()` also decides what the emergency stop (`/mcmcp estop`) stops: every tool
without it is refused while the stop is set, except the few in `McpDispatcher.ESTOP_EXEMPT`.

Publish bounds in the schema. They are load-bearing, not decorative: a model will set a scan radius to
100000 unless the ceiling is stated.

### Every byte of a response is billed to a context window

Nothing reports this and it compounds silently, so it is a rule rather than a judgement call.

**Never pretty-print anything that crosses the wire.** `Json.writePretty` is for files a human opens;
`ToolResult.structured` and the orchestrator's `structured_result` use the compact form. Gson and
`serde_json` both put every array element on its own indented line, which is worst exactly where the
payload is largest: `server_get_blocks`' palette index array — the encoding that exists to make a
region read cheap — measured 29,420 bytes pretty against 8,649 compact for one 16³ region. Ordinary
object-shaped results run 30–40% smaller too.

**A description repeated per tool is paid for ~49 times.** The orchestrator's injected `instance`
property is the one to watch: it is stamped onto every tool, so a sentence added to it costs about
600 tokens across the catalogue. Anything the MCP server instructions already say belongs there, once,
not in every schema.

**An image is charged by area, not file size** — roughly `width × height / 750` tokens, and anything
over 1568px on the long edge is downscaled to it before tokenising, so resolution past that is paid
for and discarded. Any tool returning an image takes a size cap; see `ScreenshotImages`.

**Prefer a path and a resource link to an inline payload.** `game_dump_registries` is the model:
write the file, return its path, a SHA-256 and the counts. A client that wants the bytes can follow
the link; one that does not pays a few dozen bytes.

### Testing

Anything in `protocol/`, `mcp/`, `json/` or `perf/` gets a unit test. Anything needing a world does
not — put the assertion in `.github/scripts/server-smoke-test.sh`, which boots a real dedicated server
and drives an actual MCP handshake against it. That script is also what catches a client class leaking
into common code.

Test names are sentences describing the guarantee, not the method under test.

### Documentation

The wiki under `docs/` is published to GitHub Pages on push to `main`. CI builds with
`mkdocs build --strict`, so a broken internal link fails the build. Keep the tool, resource and prompt
reference pages in sync when the catalogue changes.
