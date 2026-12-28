# Configuration

Everything lives in `config/mcmcp.cfg`, in Forge's standard config format. It is created on first
launch with defaults and inline documentation.

`/mcmcp reload` re-reads the file. **Network settings only take effect on `/mcmcp restart`** — the
bind address, port and worker pool are fixed at socket-creation time, so a reload that did not rebind
would silently apply only half the file.

!!! note "Defaults on a dedicated server"
    A dedicated server's freshly generated config opens nothing. These keys have different defaults
    there:

    - `enableServerEndpoint`, `enableOrchestratorLink`, `allowCommands` and `allowProcessControl`
      are `false`.
    - `companion.enabled` is `true`, with an empty allowlist, so nobody can use it yet.
    - `journal.enabled` is `true`.

    These are only defaults, used for keys the file doesn't have yet, so an existing config keeps
    its values. When a dedicated server starts with the endpoint or the link on, MCMCP logs a
    warning naming the key. A development launch (`-Dmcmcp.dev.autostart`) keeps the old defaults.
    See [Server companion](../guide/companion.md).

## `endpoints`

### `enableClientEndpoint`

`boolean` · default `true`

Run an MCP endpoint inside the game client.

This is the endpoint that works everywhere: it controls the local player on whatever server they are
connected to, and needs no server-side install, no operator rights and no inbound port on the server.
It can do exactly what the player could do by hand.

### `enableServerEndpoint`

`boolean` · default `false`

Run an MCP endpoint inside the server — dedicated, or the integrated server behind a singleplayer
world.

Off by default. This endpoint sees authoritative world state for every player and runs commands with
server authority, which is a much larger grant than the client endpoint and should be an explicit
decision by whoever operates the server.

In a development launch `addon.gradle` passes `-Dmcmcp.dev.autostart=true`, which flips the *default*
to true. An explicit value in the config file still wins.

### `serveSingleplayer`

`boolean` · default `true`

While `enableServerEndpoint` is off, serve a singleplayer world's server tools over the orchestrator
link, as this game's `.server` endpoint (`mcmcp_instances` lists it with `via: singleplayer`).

No port is opened for it and nothing listens: only the orchestrator this client already dials can
reach it, so a second game cannot collide with it. The `permissions` section still decides what its
tools may do. It has no effect on a dedicated server, and none with `enableOrchestratorLink` off.
Without it a mod's own dev client in a singleplayer world had the client tools only, and every world
read went through the player's view.

### `bindAddress`

`string` · default `127.0.0.1`

The interface both endpoints bind.

**Leave this alone unless you know why you are changing it.** Any other value makes a remote-control
interface for this game reachable from the network. To reach it from another machine, forward the
port over SSH rather than binding a public address:

```bash
ssh -N -L 25585:127.0.0.1:25585 you@gaming-box
```

Binding beyond loopback produces a warning at startup and in `/mcmcp status`.

### `clientPort` / `serverPort`

`integer` 1024–65535 · defaults `25585` / `25586`

Must differ: a singleplayer world runs both endpoints in one process.

In a development launch these default from `-Dmcmcp.dev.port`, which is a **base** — the client
endpoint takes it and the server endpoint takes base+1. `runClient` gets 25585/25586 and `runServer`
gets 25587/25588, so four endpoints across two JVMs never collide.

### `portFallback`

`boolean` · default `true`

When `clientPort` or `serverPort` is taken, usually by another game, listen on a free port chosen by
the system instead of leaving HTTP off. The port used is logged, shown by `mcmcp_instances`, and told in
chat to a player joining a singleplayer world. Every response carries an `Mcmcp-Instance` header naming
the game that answered, so a script can check that it reached the game it meant.

### `endpointPath`

`string` · default `/mcp`

The URL path the endpoint is served from. A liveness probe is served at this path + `/health` and
needs no authentication.

Normalised on read: a leading `/` is added if missing and trailing slashes are stripped.

### `requireAuth`

`boolean` · default `true`

Require `Authorization: Bearer <token>` on every request.

Turning this off means any process on the machine — including any web page you visit, if it can guess
the port — can control the game. Only appropriate on an isolated test instance, and MCMCP warns at
startup when it is off.

### `authToken`

`string` · default empty, generated on first launch

The bearer token. 128 bits from `SecureRandom`, hex-encoded, written back into the config the first
time the mod starts with `requireAuth` on.

Treat it like a password: anyone holding it can act as you in game. Rotate it by clearing the value
and restarting.

Retrieve with `/mcmcp token`, which in game gives a click-to-copy component rather than plain chat
text — chat scrollback ends up in screenshots.

### `allowedOrigins`

`string list` · default `http://localhost`, `http://127.0.0.1`

Origins accepted on cross-origin requests, matched ignoring port (an entry of `http://localhost`
covers `http://localhost:5173`).

This is the DNS-rebinding defence. Without it, a web page you visit could have your browser POST to
this endpoint and drive your game — a blind write needs no readable response. Requests with **no**
`Origin` header, which is every non-browser MCP client, are unaffected.

`*` disables the check.

!!! note "The hosted API explorer"

    The [API explorer](../api-explorer.md) is a web page, so `https://mica-technologies.github.io`
    must be listed for it to reach your instance. That means any page from that origin can drive
    your game — reasonable on a development instance, worth removing afterwards. The explorer is a
    single self-contained file; saving it and opening it locally avoids the question.

## `permissions`

Turning a group off does not hide its tools. They stay listed and return an error naming the setting
that disabled them, so a model can read the state via `mcmcp_endpoint_info` and stop planning around
capabilities it does not have.

### `allowCommands`

`boolean` · default `true` (`false` on a dedicated server)

Tools that run chat commands. On the client endpoint these execute with the player's own permission
level, exactly as if typed.

### `blockedCommands`

`string list` · default `stop`, `op`, `deop`, `ban`, `ban-ip`, `whitelist`

Command names refused by the command tools, without the leading slash.

A backstop, not a security boundary — command names can be spelled in ways a name match does not
catch, and arguments are not inspected. The real boundary is the permission level the command runs
at.

### `allowPlayerControl`

`boolean` · default `true`

Movement, camera, keys and mouse buttons. Client endpoint only.

### `allowInventoryChanges`

`boolean` · default `true`

Hotbar selection, swapping, dropping.

### `allowWorldEdits`

`boolean` · default **`false`**

Tools that write world state directly — setting blocks, teleporting players — rather than through
player actions.

Off by default because direct writes bypass protections, claims and the event handlers other mods
rely on. That is a fundamentally different grant from "act as the player".

### `allowScreenshots`

`boolean` · default `true`

Screen capture. Client endpoint only.

Screenshots capture whatever is on screen, including any other window content composited into the
game's framebuffer.

### `allowRawPayloads`

`boolean` · default **`false`**

[`client_send_payload`](tools.md#client_send_payload): hand-made custom-payload packets on a mod's
network channel, sent to the server the client is on, as a modified client could.

Off by default because the packet reaches whatever server the client has joined, live ones included.
Turn it on in a dev environment, to test that a mod's server refuses a forged message. Client
endpoint only.

### `allowLogAccess`

`boolean` · default `true`

Reading the tail of the game log. Logs can contain server addresses, player names and mod
diagnostics.

### `allowChat`

`boolean` · default `true`

Sending chat messages.

### `allowProcessControl`

`boolean` · default `true` (`false` on a dedicated server)

Ending the game: [`client_quit`](tools.md#client_quit) on a client,
[`server_stop`](tools.md#server_stop) on a server.

A switch of its own rather than a corner of `allowPlayerControl`, because it is the one capability
whose exercise also ends the endpoint that has it. On a development instance that is exactly the
point — "stop cleanly, relaunch, re-measure" is a normal step in a harness, and gating it by default
would defeat it. Turn it off on anything somebody else is playing on.

Worlds are saved on the way out either way, the same as the Quit Game button and `/stop`.

## `identity`

Who this game instance is. Generated on first launch; see
[Running several instances](../guide/orchestrator.md).

### `instanceId`

`string` · generated

Stable id for this instance, in the form `<folder-slug>-<random>`. An orchestrator stores its
approval of this instance against this id.

Deliberately not derived from the game directory at read time: an instance you move or rename is the
same instance, and being asked to approve it again because a path changed would teach you to click
through the one prompt that is meant to mean something. The random suffix exists because copying an
instance folder is how people make a test variant of a pack, and two instances both calling
themselves `atm9` would collide in an approval store — where the consequence is one instance
inheriting another's access.

Clearing it generates a new one, and costs you the approval.

A **copy** of the folder is a different game. It is given a new id and secret the first time it
starts, as long as the original is still where [`instanceHome`](#instancehome) says; see
[A copied game folder](../guide/orchestrator.md#a-copied-game-folder).

### `instanceHome`

`string` · written by MCMCP

The game folder this identity was generated in. It is how a copied folder is told from a moved one:
when the game starts somewhere else and the folder named here still holds a config with the same
`instanceId`, this one is the copy. Updated when the folder has simply moved. Not meant to be edited.

### `instanceSecret`

`string` · generated

64 hex characters — 256 bits — proving this instance is the one an orchestrator approved.

Treat it like a password. Without it, any process on this machine could open a link, claim an
approved id, and be believed; trust-on-first-use with no secret is not trust. It is never logged,
never printed by `/mcmcp`, and never included in a tool result.

Rotate it by clearing the value and restarting. You will be asked to approve the instance again, and
until you do the link reports `the orchestrator knows this instance id but not this secret` and stops
retrying.

### `instanceName`

`string` · defaults to the instance folder's name

The human-readable label, and the only field in this section meant to be edited.

It is how you and a model tell several running games apart, so name it after what you are doing in
it — `mymod dev`, `vanilla control`. A label typed into the orchestrator's roster wins over this one
for display there, because somebody chose it on purpose.

## `orchestrator`

The outbound link that lets several instances be driven through one MCP endpoint. See
[Running several instances](../guide/orchestrator.md).

### `enableOrchestratorLink`

`boolean` · default `true` (`false` on a dedicated server)

Connect out to an orchestrator.

On by default and harmless without one: the link logs a single line saying nothing is listening, then
retries quietly in the background. It does not replace the HTTP endpoint — both run, and either works
alone.

### `orchestratorHost`

`string` · default `127.0.0.1`

Where the orchestrator is listening.

**Loopback only.** The link is not encrypted and carries the instance secret followed by full control
of this game. Forward the port over SSH rather than pointing this across a network; MCMCP logs a
warning if you set anything else.

### `orchestratorPort`

`integer` 1024–65535 · default `25580`

The orchestrator's port. Unlike `clientPort`, nothing here binds it — several instances dial the same
port with no conflict, which is the point.

### `reconnectBackoffMillis`

`integer` 100–60000 · default `1000`

Delay before the first reconnect attempt. Doubles after each failure, up to
`reconnectBackoffMaxMillis`, and resets on every successful handshake.

### `reconnectBackoffMaxMillis`

`integer` 1000–600000 · default `30000`

Longest gap between attempts.

The resting state of most installs is a game with no orchestrator running, so the gap grows rather
than dialling a closed port every second forever. It stops growing because the thing being waited for
is a person starting an app, and half a minute is about as long as anyone should sit wondering why
their game has not appeared in the roster.

## `display`

### `showActivityBanner`

Default `true` · read live

A small line at the top of the screen while an agent is working in this game. It shows the tool
running and how far through it is. When the agent keeps a task list in the orchestrator, it also
shows the current task. It stays up while a call runs or a task is in progress, then lingers four
seconds and fades.

It hides with F1, and `client_screenshot` leaves it out: a screenshot waits one frame for the line
to clear, but only when the line was on screen. Set this `false` to never show it.

### `healChunksAfterTeleport`

Default `true` · read live

After the player moves 64 blocks or more at once (a teleport, MCMCP's or anyone else's), the client
checks the chunks around them 6 and 16 seconds later. Sections the move of the renderer's grid left
with no mesh are queued for building, 1.5 seconds after the move and again at each check; sections
still unbuilt after that are rebuilt, as F3+A does. Chunks that never arrived are asked of the server
again through the companion. Each
check that finds something wrong is logged at INFO with its counts, and
[`client_reload_chunks`](tools.md#client_reload_chunks) reports the last one. Set this `false` to
keep the checks and log lines but leave the fixing to that tool.

## `undo`

### `enableUndoPoints`

Default `true` · read live

Before `server_set_blocks` writes, record what each block it changes was, so `server_undo` or the
orchestrator app can put the write back. See [`server_undo`](tools.md#server_undo).

### `recordSingleBlockWrites`

Default `false` · read live

Also record an undo point for every `server_set_block` call. This gives an audit trail of an agent
placing blocks one at a time. It is off by default because each point is a file of its own.

### `maxUndoPoints`

Default `50`, range 1–1000

How many undo points each writer keeps in a world: each companion player, and each agent
connection (see [`server_undo`](tools.md#server_undo)). A writer's oldest go first, so one busy
agent's writes never push out another's.

### `maxUndoMegabytes`

Default `64`, range 0–65536 · read live

The most room a world's undo points may take, in megabytes. The oldest points go first, and the
newest is always kept. A count alone does not bound the folder: one large fill over tile entities
can outweigh hundreds of small writes, and an agent building around the clock makes many large
writes. What is kept is always an unbroken run of the newest points. `0` turns the size limit off.

### `maxUndoPointsPerClient`

Default `500`, range 0–1000000 · read live

The most undo points all the connections of one client program keep in a world between them, on
top of `maxUndoPoints` for each connection. A script that connects afresh for every run is a new
writer each time, so without this each run's points stayed for good; one world reached 8,900
points. The oldest go first. Points made before client names were recorded count under the name in
their `by` label. `0` turns the ceiling off.

### `maxUndoPointsTotal`

Default `0`, range 0–1000000 · read live

The most undo points a world keeps, whoever made them. The oldest go first. `0`, the default, is
no ceiling: `maxUndoMegabytes` already bounds the folder's size.

## `companion`

The server half of the [server companion](../guide/companion.md): players' own MCMCP reaching
this server's tools through their game connection. Every key here is read live.

### `enabled`

`boolean` · default `true` on a dedicated server, `false` elsewhere

Serve the companion. On a dedicated server it is on, with an empty allowlist, so it is unused until
an operator names someone. An integrated (singleplayer) server never offers it: its own server
endpoint already serves the world.

### `allowedPlayers`

`string list` · default empty

Players who may use the companion, one UUID per line. A name is accepted too, and is turned into a
UUID when the server starts. An empty list means nobody. A player must also hold the
`mcmcp.companion.<class>` permission node for each kind of call. Being an operator is not enough on
its own. `/mcmcp companion allow|revoke` edits this list for you.

### `regionPlayers`

`string list` · default empty

Players who may replace, export and regenerate whole chunks through the companion
(`server_import_regions`, `server_export_regions`, `server_regen_chunks`, `game_put_file`), and list
and remove their own exports (`server_list_exports`, `server_remove_export`), one UUID per line. A name is accepted too, and is turned into a UUID when the server starts. An empty list
means nobody. A player must also be on `allowedPlayers`. A permission mod granting
`mcmcp.companion.regions` works as well. `/mcmcp companion regions allow|revoke` edits this list for
you.

### `maxMessageMB`

`integer` 1–256 · default `16`

Largest message a client may send, once decompressed. A client that sends more loses its companion
session. It is not kicked.

### `maxOpenMessages`

`integer` 1–64 · default `8`

How many messages one client may have partly sent at once.

### `sendBudgetKBPerTick`

`integer` 16–16384 · default `512`

The most sent to one player's companion per tick, about 10 MB/s at the default. Nothing is sent
while the player's connection reports that it is full.

### `maxQueuedMB`

`integer` 1–1024 · default `32`

The most data waiting to go to one player. A reply that would overfill it becomes a tool error
naming this setting.

### `maxConcurrentCalls`

`integer` 1–16 · default `4`

Tool calls one player may have running at once, all their agents together. One more waits for a slot
([`slotWaitSeconds`](#slotwaitseconds)), and is refused with a tool error carrying
`busy.retryAfterMs` if none frees in time. Teleports, leases,
releases, the emergency stop and a job's cancel or pause are counted apart, up to the same number.
So are probes: `server_get_block`, `server_player_state`, `server_tick_stats`, `server_job_status`,
`server_job_list`, `server_list_players`, `mcmcp_endpoint_info`, and `server_get_tile_entities` on
at most four exact `positions`, none of them with `load: true`. A loop polling one signal therefore
keeps answering while long calls fill the cap.

### `slotWaitSeconds`

`integer` 0–100 · default `30`

How long a companion call waits for one of its player's call slots ([`maxConcurrentCalls`](#maxconcurrentcalls))
before it is refused. `0` refuses at once. A freed slot goes to the waiting call with the highest
priority, then to the agent or script with the fewest calls running, then to the one that waited
longest. A call may ask for its own wait and a priority in its request's `_meta`:
`{"mcmcp/slotWaitSeconds": 90, "mcmcp/priority": "high"}` (at most 100 s, under the orchestrator's
120 s limit for a silent call). A reply that waited says how long in its
result's `_meta`, as `mcmcp/slotWaitMs`.

### `notifyOps`

`boolean` · default `true`

Tell online operators in chat when a player's agent changes something: at most one grey line per
player every ten seconds. Every such call is logged and journalled either way.

### `notifyMode`

`string` · `chat`, `actionbar`, `summary` or `off` · default `chat`

How operators see those notices unless they chose for themselves with
[`/mcmcp notices`](commands.md#mcmcp-notices). `chat` is the grey line above. `actionbar` puts the
same line above the hotbar, where it fades and never enters the chat history. `summary` sends one chat
line per player every five minutes, with how many changes there were and the latest. `off` sends
nothing. With several agents at work, `chat` pushes the conversation out of view, and people stop
answering agents in game.

### `maxSessionsPerPlayer`

`integer` 1–16 · default `8` (it was `4`, and a config file written then keeps that value)

MCP sessions one player's client may keep open through the companion, every agent and script of
theirs counted together. To make room, the session idle longest is closed, never one with a call
running. When every session has a call running, the new one is refused with `busy.retryAfterMs`
and nothing is closed. Closing the oldest session regardless used to cancel its calls ("Session
closed").

### Region reads and change tracking (`limits`)

| Key | Default | What it bounds |
| --- | --- | --- |
| `maxPackedReadCells` | 1,048,576 | Cells one `server_get_blocks` call reads with `encoding: "packed"`. |
| `maxSurfaceColumns` | 262,144 | Columns one `mode: "surface"` call reads (512 × 512). |
| `changeLogEntries` | 262,144 | Block changes `server_changes_since` remembers, about 50 bytes each. Takes effect when the server starts. |
| `maxWriteCells` | 1,048,576 | Cells one palette-mode `server_set_blocks` call writes. |
| `writeCellsPerMinutePerCaller` | 1,000,000 | Cells one caller writes in palette mode in any minute. A caller is one agent (on the endpoint, or of a companion player) or one background job. An interactive call past it is refused as busy; a job waits for it. |

## `chunks`

How MCMCP loads chunks that aren't already in memory: [`server_keep_loaded`](tools.md#server_keep_loaded),
and `load: true` on a read or write. See [Chunk loading](tools.md#chunk-loading). Every key here is
read live.

| Key | Default | Range | What it bounds |
| --- | --- | --- | --- |
| `loadsPerTick` | 8 | 1–64 | Chunks loaded from disk in one tick (about 0.5 ms each for vanilla; at most 2 while throttled). |
| `loadsPerMinute` | 600 | 20+ | Loads in any minute, everyone together. |
| `loadsPerMinutePerCaller` | 400 | 20+ | Loads in any minute by one caller: one agent (on the endpoint, or of a companion player), or one job. |
| `lingerMaxChunks` | 512 | 0–4096 | Chunks a screenshot's remote camera, or `server_refresh_chunks`, leaves loaded for up to 60 s after it is done, so a contact sheet going back to a place it drew does not load it from disk again and run out of loads per minute. They are already released: they count toward no hold cap, are unloaded at once when chunk loading is not ok, and `/mcmcp chunks` and `game_health` show them. 0 turns it off. |
| `maxHeldChunks` | 1024 | 1–65536 | Chunks MCMCP keeps loaded at once: the bound on its memory. Raise it on a server with memory to spare. |
| `maxHeldChunksPerCaller` | 512 | 0–65536 | Chunks one caller keeps loaded (512 is about 360 × 360 blocks), so one agent cannot take all of `maxHeldChunks`. A caller is one agent, on the endpoint or of a companion player (each agent through the orchestrator counts apart), or one background job; other callers' holds never count toward it. 0 for no per-caller limit. |
| `maxHeldChunksPerPlayer` | 0 | 0–65536 | Chunks every agent of one companion player keeps loaded together, so one player's agents cannot take all of `maxHeldChunks` from other players. 0 for none but `maxHeldChunks`. |
| `readTileChunks` | 64 | 16–4096 | The most a `load: true` read over a large box holds at once: it loads, reads and gives back a piece of this many chunks at a time. |
| `maxCubesPerCall` | 4096 | 16–65536 | Cubic Chunks worlds only: the most saved cubes (16 × 16 × 16 blocks) one call's `load: true`, or one `server_keep_loaded` hold, loads at once. Over it, the call is refused before anything loads. A tiled read counts each piece apart and cuts a tall box into smaller pieces to stay within it. Cubes ride on their column's hold and count toward none of the `maxHeldChunks` caps. 4096 is 64 chunks by 1,024 blocks of height. |
| `holdIdleSeconds` | 120 | 10–3600 | A hold unused for this long is released. |
| `holdMaxSeconds` | 900 | 60–3600 | The lease a hold gets when it asks for none. |
| `holdLongestLeaseSeconds` | 14400 | 60–86400 | The longest lease a hold may ask for with `maxSeconds`. The idle release still applies. |
| `maxWaitSeconds` | 60 | 5–600 | How long a call waits with none of its chunks loading before giving up as busy. A call that is still getting chunks keeps waiting. |
| `throttleMspt` | 40 | 10–500 | Mean tick time above which loading slows to 2 a tick. |
| `pauseMspt` | 50 | 10–1000 | Mean tick time above which nothing new loads (50 ms is 20 TPS). |
| `pauseHeapPercent` | 85 | 10–100 | Old-generation heap after GC above which nothing new loads. |
| `shedAfterSeconds` | 30 | 5–3600 | After loading has been paused this long, holds are given back, the longest idle first. |

Calls waiting for loads take turns, one chunk each in rotation, so several calls from one player
all make progress rather than the first starving the rest. A chunk already in memory costs no load.
Loading slows or stops at once when the server gets worse, and only resumes after 10 seconds of
recovery. Every change of state is logged with the tick time, heap and MCMCP's held count.

## `regions`

Whole chunks as Anvil region files: [`server_import_regions`](tools.md#server_import_regions),
[`server_export_regions`](tools.md#server_export_regions),
[`server_regen_chunks`](tools.md#server_regen_chunks) and the uploads they read,
[`game_put_file`](tools.md#game_put_file). Every key here is read live.

| Key | Default | Range | What it bounds |
| --- | --- | --- | --- |
| `enableRegionImport` | true | | Whether chunks may be replaced whole (an import or a regeneration with `mode: "apply"`, and restoring their backups). Off, dry runs and exports still work. An endpoint caller needs `permissions.allowWorldEdits` as well; a companion player needs `mcmcp.companion.regions`. |
| `chunksPerTick` | 4 | 1–32 | Chunks an import or a regeneration writes in one server tick. It also waits while the server's health is not ok. |
| `maxUploadFileMB` | 64 | 1–1024 | The largest file one `game_put_file` upload may be. |
| `maxInboxMB` | 4096 | 1–1048576 | What one caller's inbox (`<game>/mcmcp/inbox/<owner>/`) may hold in all. Expire old uploads with `game_storage` kind `inbox`. |

## `health`

How a server's MCMCP watches its own server. Every key here is read live.

The server's health is one of four states, measured every second from the mean tick time over the
last 100 ticks, the old-generation heap after GC and, on a dedicated server, the real TPS: ticks
finished a second by the wall clock over the last 5 seconds. The mean tick time leaves out the time
between ticks, so a server thread that stops for seconds at a time between quick ticks reads fast by
it: frozen 2.5 s in every 3, a server read a mean tick of 0.2 ms and 20 TPS. The real TPS sees it.
An integrated server's is not used, since it stops ticking whenever its player pauses the game.

| State | When | What MCMCP does | Ops are told in |
| --- | --- | --- | --- |
| `ok` | otherwise | everything | green, once it recovers |
| `throttled` | mean tick over `holdJobsMspt`, or real TPS below `holdJobsBelowTps` | background jobs wait | yellow |
| `paused` | mean tick over `refuseWritesMspt`, real TPS below `refuseWritesBelowTps`, or heap over `chunks.pauseHeapPercent` | calls that change the world are refused, and jobs wait | red |
| `stalled` | a dedicated server's thread has finished no tick for `stallDumpSeconds` | as `paused`, and every thread's stack is written out | red |
| `idle` | the same silence, but the thread is asleep in the main loop outside any tick, or a mod declared a pause | calls that change the world are refused with that reason; no stack dump, no warning | not told |

Getting worse takes effect at once; getting better waits out 10 seconds of better readings. These
are looser than chunk loading's own thresholds ([`chunks`](#chunks) `throttleMspt` and `pauseMspt`,
40 and 50 ms), which keep governing chunk loads alone: a server at 45 ms still runs at 20 TPS, and
refusing its agents' writes would cost far more than loading a chunk later.
[`game_health`](tools.md#game_health) shows the state as `serverHealth`.

**One long tick on its own is forgiven.** A tick over half a second with nothing like it in the 30
seconds before, such as an autosave, is left out of the mean tick time and the real TPS the state is
measured from, so it does not refuse writes for the ten seconds after it. A second one within 30
seconds counts, and so does any tick over 5 seconds, a slowdown that lasts, high heap and a stall.
Chunk loading's own thresholds still count every tick. An alert that follows a long tick names it and
what it was: `Just before: a 2.1 s tick, 1.9 s of it saving the world`.

### `holdJobsMspt`

`integer` 10–2000 · default `60`

Mean tick time, in milliseconds, above which background jobs wait before each step.

### `refuseWritesMspt`

`integer` 10–5000 · default `100`

Mean tick time above which calls that change the world are refused before they run. 100 ms is
10 TPS. See [Error semantics](protocol.md#error-semantics) for the refusal and what is exempt.

### `holdJobsBelowTps`

`integer` 0–20 · default `15`

Real TPS below which background jobs wait, as for `holdJobsMspt`: ticks a dedicated server finished
in the last 5 seconds, by the wall clock, a second. `0` turns it off.

### `refuseWritesBelowTps`

`integer` 0–20 · default `8`

Real TPS below which calls that change the world are refused before they run, as for
`refuseWritesMspt`. `0` turns it off.

### `fastTileEntityList`

`boolean` · default `true`

Replaces each server world's list of loaded tile entities with one that looks an entry up in a set.
Vanilla scans the whole list for every tile entity added while tile entities tick. With tens of
thousands loaded, a chunk full of them arriving during that costs seconds of one tick. The list is
otherwise the same, in the same order. It is put in place as a world loads, so a change needs a
server restart. A world whose list another mod has already replaced is left alone.

### `storageWarnMegabytes`

`integer` 0–1048576 · default `2048`

Once MCMCP's own files in this game's folder (undo points, region exports and backups, uploads,
dumps, screenshots it named) take this much, a call that adds more carries a
[`storageWarning`](tools.md#storage-warnings). Nothing is ever deleted by this. `0` turns it off.

### `storageWarnFreePercent`

`integer` 0–50 · default `5`

The same warning when less than this share of the disk is free, whatever MCMCP's own files take.
`0` turns it off.

### `stallDumpSeconds`

`integer` 3–600 · default `10`

A dedicated server's thread that has finished no tick for this long is stalled. A daemon thread
checks once a second, off the server thread. At the start of each stall, every thread's stack, the
server thread's first, is written to `mcmcp/stalls/<yyyyMMdd-HHmmss>.txt` under the game folder,
with the MCMCP calls running at the time, and one warning in the log names the file. When ticks
resume, the log says so and how long it lasted.

When the stalled thread is inside MCMCP's own work, the dump and an error in the log name it: the
tool, a short form of its arguments (a long list as its length), who called it and how long it has
run. That task is named even after its caller timed out and the call left "calls running". It is
also asked to stop, which reaches only MCMCP's own long reads (a block read, a railing scan, a map,
the look for dropped items): they give up at their next row. A write is never stopped half way, and a
task inside the game's own code, or another mod's, cannot be interrupted at all: it is only named, so
that whoever restarts the server knows which call to look at.

Integrated servers are not watched this way: one stops ticking whenever its player pauses the game.

A server paused on purpose is not stalled. Pause mods (LDFX's pauser, SUM's) freeze an empty server
by putting the server thread to sleep in the main loop instead of running ticks, and a working server
only sleeps there for the few milliseconds between ticks. When the silent thread is asleep there,
outside any tick, the state is `idle`: one INFO line in the log, no stack dump, and writes are
refused with "the server is idle" rather than a stall. A pause mod can also say so directly by calling
`com.micatechnologies.minecraft.mcmcp.perf.IdlePause.declare("who")` reflectively, and
`declare(null)` when it resumes. If a pause turns into a stall, the dump is written then.

While the server is stalled, calls that change the world are refused before they run, as when
it is paused.

### `mcmcpTickBudgetMs`

`integer` 1–50 · default `15`

Most of each server tick MCMCP spends running its calls' work, in milliseconds. Every MCMCP task
for the server thread goes into MCMCP's own queue, which the server thread works through at the start
of each tick, one caller at a time in turn: each agent on the endpoint, each player through the
companion and each background job is a caller. While jobs are held the budget is at most 5 ms, and
while writes are refused or the server is stalled it is one task a tick. A task that has started
always finishes, so one long slice can overrun the budget, and at least one task runs every tick
there is one. [`game_health`](tools.md#game_health) shows the queue and who is spending the tick;
the operators' alerts name the caller spending most.

A call whose work waits in the queue longer than
[`limits.gameThreadTimeoutMillis`](#gamethreadtimeoutmillis) without starting is dropped and gets a
retryable `busy` error. When the server stops, everything still queued is dropped at once.

### `notifyOps`

`boolean` · default `true`

Tell operators in chat when the server's health changes, while MCMCP has a call or a job going (or
had one end within the last minute), or for a stall at any time: a server that is slow with MCMCP
idle is not MCMCP's to report, and a "back to OK" follows only a trouble line chat was shown.
Yellow when jobs are held
(`throttled`), red when writes are refused (`paused`) or the server thread is stalled, green when
it is back to OK. On a dedicated server only players who may use commands are
told; in singleplayer, everyone. Each line has the mean tick, TPS and heap (or how long the stall
has lasted and where its stacks went), the MCMCP call that has been running longest, and a pointer
to `/mcmcp estop`. The caller named is the one spending most of MCMCP's share of the tick, or
during a stall the call that has been running longest.

During a stall the server thread cannot send chat, so the line goes from a thread of MCMCP's own to
the operators online at the last tick: best effort. Every MCP session on the server endpoint gets
the same news as `notifications/message` with logger `mcmcp.health`, whatever this says:
`{"message": ..., "health": {...}}`, the latter shaped like `game_health`'s `serverHealth`.

### `alertIntervalSeconds`

`integer` 10–3600 · default `60`

At most one alert per health state in this many seconds, so a server hovering at a threshold does
not flood chat. A state held back this way is announced once the interval is over, if the server is
still in it.

## `journal`

The request journal records each tool call as it starts and as it ends, one line each, in
`mcmcp/journal/<side>-requests.log` under the game folder. Every line is flushed as it is written, so
the journal survives a game that dies without a crash report. After such a crash,
[`game_health`](tools.md#game_health)'s `previousRun` names the calls that started and never finished,
and the orchestrator's `mcmcp_instances` shows the same under `lastExit.requestJournal`.

Arguments are summarised, never stored whole: scalars as they are (long strings cut), arrays as their
length, and a box's volume. An end line carries the status, the duration, the reply's size, a few of
the result's counters, and, for `client_sequence` and `client_run_commands`, the time spent per kind
of step (`client_wait:chunksLoaded`, `cmd:/tp`, …).

### `enabled`

Default `true` on a dedicated server, `false` on a client · read live

On a dedicated server the journal is also the record of what was done and by whom, so it is on. On a
client it is off until you want it, for instance while chasing a crash.

### `maxFileMB`

Default `5`, range 1–100

Size at which the journal starts a new file.

### `files`

Default `3`, range 1–20

How many journal files are kept, the current one included. The oldest goes when a new one starts.
Nothing is removed by age, and `game_storage` reports the journal's size but does not expire it.

## `writes`

### `notPairedBlocks`

`string list` · default **`lbe:*_table`** · read live

Blocks the bulk writes never write as [two-part](tools.md#server_set_blocks), though their state has
a stored `upper` or `top` flag. A flag says a class *can* be two cells, not that every block of it is:
LBE's casino machines are one class, and its tables carry the cabinets' `top` flag but are always one
cell. Only the class knows which, so this list says. Patterns are matched as `server_find_blocks`
matches them: `mod:block`, or `*` for any run of characters.

### `pairedBlocks`

`string list` · default **`csm:portable_toilet`** · read live

Blocks the bulk writes write as [two-part](tools.md#server_set_blocks) because of a stored `upper` or
`top` flag. The flag alone is not enough, since CSM's cable trays use `top` for a tray hung high in
one cell. Without this list, a flagged block is paired only when its upper half drops nothing and its
lower half drops an item, as a door's halves do. A flagged block with neither is written one cell at a
time, as given, and named in the reply under `pairs.suspected`: add it here if it really is two cells.
CSM's portable toilet drops from both halves, so it is listed by default.
[`notPairedBlocks`](#notpairedblocks) wins over this list. Patterns as for `notPairedBlocks`.

## `limits`

### `maxSessions`

`integer` 1–64 · default `8`

Concurrent MCP sessions per endpoint. Each permitted session reserves an HTTP worker thread so its
event stream cannot starve request handling — the pool is sized `workerThreads + maxSessions`.

At the limit, a new session evicts the longest-idle existing one, as long as that session has been
idle for at least 60 seconds, has no request still running, and is not the orchestrator link. Scripts
that are killed mid-run never send `DELETE`, and refusing new sessions until their abandoned ones
timed out locked every script out for up to `sessionIdleTimeoutSeconds`. An evicted client that was
still alive gets a 404 on its next request, and the MCP spec tells it to initialize again.

Only when no session qualifies is the new one refused (HTTP 503). The refusal says how long until a
slot frees up.

### `sessionIdleTimeoutSeconds`

`integer` 30–86400 · default `1800`

Drop a session after this long without traffic. Clients crash without saying goodbye; without this,
their sessions and queued notifications accumulate until the game restarts.

Swept every 30 seconds from a daemon thread. It used to be swept from the server tick, which never
fires on a client sitting at the main menu — harmless while the only way in was an HTTP port nobody
connects to before a world is loaded, and not harmless once an orchestrator link is up from the
moment the game finishes loading.

### `workerThreads`

`integer` 2–32 · default `4`

HTTP workers for handling requests, on top of the one reserved per session.

### `gameThreadTimeoutMillis`

`integer` 100–60000 · default `5000`

How long a tool waits for the game thread to run its work before failing.

A timeout on the game thread *getting around to* the task, not on the task itself. A loaded server can
take several ticks; 5 seconds is generous for that and short enough that a stuck endpoint is noticed.

On the server, a task the server thread has not started when the time runs out is dropped and
never runs, and the call is a retryable `busy` tool error (`reason: "server_overloaded"`, or
`"server_busy"` when the server's health is `ok` and the wait was behind other callers' work). A
task that had started finishes, and the call is a `busy` tool error with `effectUnknown: true` that
says to check the world before retrying. A step that finishes a write already made, such as saving
its undo point, waits up to 60 s instead, at the front of the queue. See
[Error semantics](protocol.md#error-semantics).

### `maxScanRadius`

`integer` 1–128 · default `32`

Largest radius that block-scanning tools search. Scans run on the game thread and cost
grows with the cube: 32 is already 260,000 block reads per call.

### `maxBlockVolume`

`integer` 64–262144 · default `32768`

Most blocks a single bulk read or write may touch. The default is a 32×32×32 cube.

Bulk operations run in one game-thread task, so this is directly a bound on how long one MCP call can
stall the tick loop. A 64×64×64 region is 262,144 block writes and will visibly freeze the server.

### `maxInputTicks`

`integer` 1–1200 · default `200`

Longest a single input tool may hold a key down, in ticks (20 = 1 second). Bounds how far one call can
move the player before the model gets to look again.

### `clientStallSeconds`

`integer` 5–600 · default `15`

How long the client thread may go without finishing a frame or tick before MCMCP treats it as
stalled. When it does, a watchdog thread releases the mouse cursor if the game had captured it (on
Windows), reports the stall through `game_health`, tool timeouts and the orchestrator's `mcmcp_instances`, and — if it lasts a minute — logs
the client thread's full stack, the integrated server's, and any deadlock.

A world load stops frames too, which is why this is not shorter. Releasing the cursor during one is
harmless: the game has not captured it under a loading screen.

### `maxInputLockSeconds`

`integer` 5–7200 · default `1800`

Longest `client_input_lock` may hold the keyboard and mouse away from the player. The lock always
expires, so a model that stops answering cannot leave the machine locked; this is the ceiling on how
long that takes. Pressing Escape twice releases it immediately whatever this is set to.

### `keepAwakeSeconds`

`integer` 0–3600 · default `300`

How long after a client tool call MCMCP keeps the client's frame rate up, and for as long as
`client_input_lock` is held. `0` turns this off.

Agents usually drive a client while its window is in the background, and mods throttle exactly that.
FPS Reducer, for one, drops an unfocused or idle client to 10 frames a second. Everything an agent
does runs through those frames, so chunks arrive and render slowly, and surveys read whole regions
as unloaded. While an agent is active, any frame limit below
[`keepAwakeFps`](#keepawakefps) is raised to it. When the agent stops, the old limit is put back,
unless something else (such as FPS Reducer restoring the player's own limit) changed it meanwhile.

### `keepAwakeFps`

`integer` 10–260 · default `60`

The frame limit held while keeping the client awake. It only ever raises the limit, never lowers it.
`260` is unlimited.

### `maxLogLines`

`integer` 10–5000 · default `500`

Most log lines returnable in one call.

## Example

```ini
endpoints {
    B:enableClientEndpoint=true
    B:enableServerEndpoint=false
    S:bindAddress=127.0.0.1
    I:clientPort=25585
    I:serverPort=25586
    B:portFallback=true
    S:endpointPath=/mcp
    B:requireAuth=true
    S:authToken=3f9a1c8e5b7d204f6a1e9c3b8d5f2a70

    S:allowedOrigins <
        http://localhost
        http://127.0.0.1
     >
}

permissions {
    B:allowCommands=true
    B:allowChat=true
    B:allowInventoryChanges=true
    B:allowLogAccess=true
    B:allowPlayerControl=true
    B:allowRawPayloads=false
    B:allowProcessControl=true
    B:allowScreenshots=true
    B:allowWorldEdits=false

    S:blockedCommands <
        stop
        op
        deop
        ban
        ban-ip
        whitelist
     >
}

identity {
    S:instanceId=modb-dev-3f2a1c
    S:instanceName=modB dev
    S:instanceSecret=<64 hex characters>
}

orchestrator {
    B:enableOrchestratorLink=true
    S:orchestratorHost=127.0.0.1
    I:orchestratorPort=25580
    I:reconnectBackoffMaxMillis=30000
    I:reconnectBackoffMillis=1000
}

display {
    B:healChunksAfterTeleport=true
    B:showActivityBanner=true
}

undo {
    B:enableUndoPoints=true
    I:maxUndoMegabytes=64
    I:maxUndoPoints=50
    I:maxUndoPointsPerClient=500
    I:maxUndoPointsTotal=0
    B:recordSingleBlockWrites=false
}

limits {
    I:clientStallSeconds=15
    I:gameThreadTimeoutMillis=5000
    I:keepAwakeFps=60
    I:keepAwakeSeconds=300
    I:maxBlockVolume=32768
    I:maxInputLockSeconds=1800
    I:maxInputTicks=200
    I:maxLogLines=500
    I:maxScanRadius=32
    I:maxSessions=8
    I:sessionIdleTimeoutSeconds=1800
    I:workerThreads=4
}
```
