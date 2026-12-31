# Tools

131 tools ship built in. Each declares which endpoints it is available on; the registry filters both
the listing and the call path, so a tool never appears on an endpoint that cannot run it.

Every tool also carries MCP annotations (`readOnlyHint`, `destructiveHint`, `idempotentHint`,
`openWorldHint`). Clients use these — many auto-approve read-only tools and require confirmation for
destructive ones — so they are set honestly rather than defensively.

**An argument a tool does not declare is refused**, with the closest valid name — `world_type`
gets "did you mean 'worldType'?" — and nothing is done. Ignoring it used to run the tool on a
default the caller never chose, and the result read as success. A few tools also take the
spelling a sibling tool uses for the same argument, unpublished: `blocks` and `include` are one
block filter wherever either is declared, and `server_get_tile_entities` takes `offset` for `cursor`.

**Big lists are tables.** A list of three or more objects in a result (tile entities, nearby
entities, inventory slots, `server_find_blocks` hits around a point, profiler rows) comes back as
`{"columns": [...], "rows": [[...], ...]}`: each key once, not once per item, often half the size.
Nothing is dropped. A key an item lacks is `null` in its row, and a value that is an object (a tile
entity's `nbt`) stays whole in its cell. Shorter lists stay lists. In a
[`server_run_test`](#server_run_test) script a table reads exactly as the list it stands for:
`r.tileEntities[*].nbt`, `len(r.entities)` and `where` all work on either shape.

**World height.** Where this page says 0-255, it means the world's own height: a vanilla world's is
0 to 255, and a [Cubic Chunks](https://github.com/OpenCubicChunks/CubicChunks) world's runs from its
own bottom to its own top, far past both. A `y` left out defaults to the world's bottom or top, and
is clamped to and refused against the world's range, with the range in the message.
[`server_world_info`](#server_world_info) gives `y` (and `cubic`) for each dimension whose height is
not 0-255. In a cubic world:

- Reads see **loaded cubes only**: without `load: true` a read never loads or generates one, as one
  never loads a chunk. A count, find, survey or column read that met a cube nobody holds says so
  (`cubic`, `worldY`).
- **`load: true` loads the saved cubes of the call's own `y` range** as well as its columns: a read of
  `y` 0 to 31 loads two cubes a column, not the world's height. A cube never generated is never
  loaded or generated. The reply's `chunks.cubes` says how many the `y` range covers (`inBox`), how
  many were `loaded` from the save, were `alreadyLoaded`, and are `notSaved` (never generated, so not
  read), and a count or find says the same in its `cubic` line. Cubes load after their columns, paced
  in the same per-tick and per-minute budget (eight cube loads cost one load), and are given back with
  their column's hold: once nothing of MCMCP's holds the column, Cubic Chunks unloads them within its
  own collection interval (10 s by default) unless a player or another mod keeps them. They count
  toward no hold cap; one call loads at most `chunks.maxCubesPerCall` (4,096) at once, refused before
  anything loads, and a tiled read cuts a tall box into smaller pieces to stay within it.
- Every call loads the cubes its own cells or box reach, and no others:
  - **a box's `y`/`toY`**: `server_get_blocks` (every form), `server_find_voids`, `server_find_dark`,
    `server_set_blocks` mode `fill`, `server_get_block` (its one cube), `server_copy_structure`
    (the source box and the copy's), `server_remove_entities`, `server_reload_tile_entities`,
    `server_check_enclosure`, `server_check_walk`, `server_target` capture, `server_undo` (the point's box), and
    `server_get_entity_nbt` and `server_set_entity_nbt` picking by position (their search sphere). `server_count_blocks`, `server_find_blocks`' box
    mode, `server_get_tile_entities`' box mode and `server_relight` (16 blocks round the box) only
    when `y` is given, since their default is the world's whole height. `server_plan_view` from a
    `target`'s bottom, or from `y_min` when both `y_min` and `y_max` are given, up to `y_max`;
    `server_keep_loaded` from its `y` and `toY`;
  - **exact cells**: `server_set_blocks` modes `list` and palette (and for a list the cube above
    each placement, for a two-part block's top), `server_apply_ops` (each op's box and the cell
    above it), `server_chisel_block`, `server_get_tile_entities`' `positions`, `server_target`
    accept's cells, `server_use_item_on_block(s)` (the clicked cell's cube and those of the cell on
    its face and the one above that, so a use there is no longer refused as unloaded),
    `server_wire_connections` (each end and the cells a step from it), `server_watch_blocks` with
    `hold`, the stair, door and railing tools (a margin round their cells), and a `server_run_test`
    restore's put-back;
  - **a target's sections**: `server_verify`, `server_repair`, and `server_target` accept's source;
  - `server_run_commands` the boxes its commands name, and `server_run_command` with `at` the
    cubes the player stands in.

  - `server_run_commands`' `loadBoxes` and `server_run_test`'s `hold`, for an entry of six numbers,
    `[x0, y0, z0, x1, y1, z1]`.

  Calls that name no `y` load columns only, and their `chunks.cubes` has a `note` saying so:
  `loadBoxes` and `hold` entries of the shorter forms among them. So does a `server_run_commands`
  batch whose commands' boxes reach more than `chunks.maxCubesPerCall` cubes: it keeps loading
  columns only rather than being refused. Some of those boxes are read from bare numbers: an `x z`
  pair stands for `y` 0 to 255 and for the 128 blocks above and below the sender (or the command's
  `at`).

  A cube never generated is never loaded, so a write or use whose cell is in one is still refused as
  unloaded with `load: true`: Cubic Chunks generates it when a player comes near.
  `server_pregen_chunks` generates only empty columns there, which Cubic Chunks does not even save,
  and its reply says so.
- **Vanilla chunk packets carry no cubes**, so `server_camera_chunks`, and `server_refresh_chunks` for
  any chunk the player is not being sent already, send nothing and say why, and `client_screenshot`'s
  remote camera reports the same reason. Bring the player near instead (`bringPlayer`).
- Writes reach the world's whole range, as reads do, up to the ±30,000,000 any position argument
  takes: undo points and build targets keep every cell's `y` in full. A `server_copy_structure` into
  a `y` outside -2,048 to 2,047 leaves alone any position a mod packs into one NBT `long`, since
  that form keeps only 12 bits of `y`.
- Sky light and column heights are left to Cubic Chunks' own engine: `server_relight` relights the
  box's cells, raises no open sky and resends no chunk, and its reply has a `cubic` line saying so in
  place of `openSkyRaised`.

!!! tip "Try them live"

    The [API explorer](../api-explorer.md) lists the tools your own instance actually exposes,
    with their real schemas, and will call them for you.

## Common

Available on both endpoints.

### `mcmcp_endpoint_info`

:material-eye: Read-only · no arguments

Reports which side the endpoint runs on, which protocol versions it speaks, which permission groups
are enabled, the configured limits, and which game — and which *process* — is answering.

**Call this first.** Several tool families can be turned off in configuration, and disabled tools stay
listed rather than vanishing — so this is how a client learns what will actually work before it plans
around something that will not.

```json
{
  "side": "client",
  "gameAvailable": true,
  "negotiatedProtocolVersion": "2025-06-18",
  "instance": { "id": "modb-dev-3f2a1c", "name": "modB dev" },
  "process": { "pid": 28056, "startedAt": "2026-09-11T08:14:02Z", "uptimeSeconds": 412 },
  "permissions": {
    "commands": true, "playerControl": true, "inventoryChanges": true,
    "worldEdits": false, "screenshots": true, "logAccess": true, "chat": true,
    "processControl": true
  },
  "limits": { "maxScanRadius": 32, "maxInputTicks": 200, "maxLogLines": 500 }
}
```

`instance.id` lives in a config file, so two games launched from one directory share it. `process` is
what tells those two apart — and only one of them is answering. See the warning under
[`client_runtime_info`](#client_runtime_info) for how that goes wrong.

### `game_list_mods`

:material-eye: Read-only · no arguments

Every loaded mod, with id, name and version.

Not trivia on a modded instance: what can be crafted, what a block does, and what mechanics exist all
depend on which mods are present.

### `game_dump_registries`

:material-eye: Read-only

| Argument | Type | Notes |
| --- | --- | --- |
| `namespace` | string | Required. The part before the colon in an id, e.g. `csm`. |
| `file` | string | File name inside `mcmcp/dumps/`. Default `registries-<namespace>.json`. No path separators. |
| `display_names` | boolean | Default true. Include each block's and item's translated display name. |

Writes every block, item, tile-entity key, sound event, recipe and entity registered under one
namespace to a JSON file in the game directory, in registry order, with each block's and item's
class, creative tab (index on both sides, label on the client) and display name. The response
carries the path, a SHA-256 of the file and per-registry counts; the entries are in the file.

Each block with a tile entity also names the tile entity it creates (`tileEntityClass`,
`tileEntityKey`). Dumped from the **client** endpoint it adds what draws it: `renderer` is the
special renderer (TESR) class or `"none"`, with `globalRenderer` and `maxRenderDistance` where the
renderer answers them. `counts.blocksWithRenderer` is the number drawn by a TESR — the question that
otherwise took placing every tile-entity block and profiling it. The tile entity is made fresh for
the question, not taken from a world, so anything decided from world state is not reflected.

This exists for refactors that must not change what a mod registers — splitting a mod into
modules, rewriting registration, reordering tabs. Dump before, dump after, diff. Registry order
is what the creative inventory renders, so take both dumps in the same state: at the main menu the
order is registration order, inside a world it is the saved id mapping.

### `game_block_states`

:material-eye: Read-only

| Argument | Type | Notes |
| --- | --- | --- |
| `block` | string | A block id, e.g. `csm:bench`. Give this or `namespace`. |
| `namespace` | string | Decode every block of this namespace into `mcmcp/dumps/block-states-<namespace>.json`. |
| `metas` | integer array | Only these metadata values, 0-15. Default all 16. |

What each metadata decodes to through `getStateFromMeta`, with no world write: replaces placing a
block per meta and reading it back. Each meta carries `state`, named as blockstate JSON names the
values, and `stateToString` where `toString` differs; `sameAs` when it decodes to the same state as an
earlier meta, and `storesAs` when that state saves under a different meta. For the other way, state
to meta: of the metas that decode to one state, the one the game stores it as (`getMetaFromState`)
is either the entry listed in full, when it has no `storesAs`, or the `sameAs` entry marked
`canonical: true`. A CSM railing's metas 0 and 1 both read `north=true`, and a block written as
meta 0 reads back as 1: meta 0 says `storesAs: 1`, and meta 1 says `sameAs: 0, canonical: true`.
`properties` lists each
property's allowed values, `validStates` counts them, and `unstoredStates` counts states no meta can
hold, worked out in `getActualState` or lost on save. With `namespace` the result is the file's path,
SHA-256 and block count.

### Files a tool writes

`server_plan_view`, `game_dump_registries`, `game_block_states` with `namespace`, `game_cpu_sample`,
`game_heap_histogram`, the `surface` job, `client_render_map` and `client_trace` write a file on the
game's machine and return its path. (`client_screenshot` does not carry the descriptor: it is the most
frequent call there is, and a client is nearly always on the orchestrator's machine.) Beside
that `path` (or `file`) every one of them puts the same two fields, `bytes` and `sha256`, and through the
companion `pathOn: "server"`, since the path is then on the server's disk, not yours.

Those tools take **`saveTo`**: an absolute path on the orchestrator's machine (the one your agent runs
on), or a folder (an existing one, or one written with a trailing `/`), which keeps the file's name. The
orchestrator takes `saveTo` off the call, and once the call returns it copies the file there: from disk
when the game is on the same machine, otherwise through `game_fetch_file` in 1 MiB pieces, checked
against the `sha256` before the copy is put in place. The reply gains `savedTo` and a line saying so. A
relative `saveTo` is refused: the orchestrator does not share your working directory. Since these tools
are read-only, and clients approve those without asking, a copy replaces an existing file only when it
has the same extension (an earlier copy of the same picture), and never goes into the orchestrator's own
state folder.

Without `saveTo`, a reply whose file is not on the orchestrator's machine says so under its banner, so a
path you cannot open is never a surprise. A pipeline step's `copyTo` fetches a remote game's file the same
way.

**Any other tool takes `saveTo` too**, through the orchestrator. A result that names no file is itself
the data (`server_get_tile_entities`, `server_get_blocks`, a large read). The orchestrator writes its
structured result there as compact JSON, with a `<tool>-<time>.json` name when `saveTo` is a folder.
In place of the data, the reply keeps the result's counts and flags, and gives `savedTo` (path, bytes,
SHA-256) and `sizes` (how many entries each list held). A full before-dump stays on disk and out of
your context. The same replacement rules apply: an existing file is replaced only if it is JSON. A
tool that declares an output schema keeps its whole result, since the schema promises it. A result
that carries a picture, or names a file without its `bytes` and `sha256` (`client_screenshot`), is
left as it is, and the reply says nothing was saved.

A game reached without the orchestrator reports `saveTo` as not done.

### Storage warnings

MCMCP's own files on a server (undo points, region exports and backups, uploads, dumps) grow with
nobody looking. Once they take [`health.storageWarnMegabytes`](configuration.md#storagewarnmegabytes),
or the disk has less than [`health.storageWarnFreePercent`](configuration.md#storagewarnfreepercent)
free, the result of a call that adds to them carries a `storageWarning`: a `message`, `totalBytes`,
`freeBytes` and the `largest` kinds. Each caller is told at most once in 30 minutes. It names what that
caller can remove: a companion player's own exports, or anything old for an operator with
[`game_storage`](#game_storage). Nothing is deleted without being asked for.
[`game_health`](#game_health) `mcmcpFiles` has the totals at any time.

### `game_fetch_file`

:material-eye: Read-only · `path` required · optional `offset`, `length`

A piece of a file an MCMCP tool on this game wrote (up to 1 MiB, the default), as base64 in
`structuredContent.data`, with `offset`, `length` and `total`. Only files handed out since the game
started can be read, and through the companion only those handed to the same player; no other path is
served. The orchestrator uses it to carry out `saveTo`. Reading it yourself puts the bytes in your
context, which is what `inline: false` was meant to avoid: prefer `saveTo`.

### `game_put_file`

`group` required · optional `name`, `offset`, `total`, `data`, `sha256`, `delete`

The other way from `game_fetch_file`: a file sent to the game in pieces of up to 1 MiB (base64 in
`data`), into the caller's own inbox, `<game>/mcmcp/inbox/<owner>/<group>/<name>`. The owner is a
companion player's UUID, or `local` for the endpoint. It is how region files reach a remote server
for [`server_import_regions`](#server_import_regions) `source: {inbox: group}`; the orchestrator does
it for you.

- Pieces come in order: `offset` is the bytes already received, and `offset` 0 starts the file again.
  `total` is the whole file's length. The piece that completes it carries `sha256`, the whole file's.
- Until then the file is `<name>~part`. When the last piece arrives and the hash matches, it takes its
  name; a mismatch deletes it and is a tool error.
- `group` and `name` are letters, digits, `.`, `_` and `-`, up to 80, with no leading or trailing dot
  and no Windows device name.
- Returns `{group, name, received, total, complete}`, and `sha256` once complete. `delete: true`
  removes the group, or with `name` the one file, and returns `{deleted}`.
- At most [`regions.maxUploadFileMB`](configuration.md#regions) a file and `regions.maxInboxMB` an
  inbox. Refused while the server is paused (with `busy.retryAfterMs`) and during an emergency stop.
  Through the companion it needs `mcmcp.companion.regions`.

### `game_read_log`

:material-eye: Read-only

A returned line is cut at 4,096 characters, with how much was cut, and the whole reply at 256 KB: past that the oldest lines are left out and the header says so; narrow it with `filter` or fewer `lines`.

| Argument | Type | Notes |
| --- | --- | --- |
| `lines` | integer 1–5000 | Default 100. Capped by `limits.maxLogLines`. |
| `filter` | string | Case-insensitive substring. |
| `file` | string | File name inside `logs/`, gzipped or not. Default `latest.log`. No path separators. |
| `list` | boolean | List the files in `logs/` instead, newest first: `{directory, files: [{name, bytes, modified, gzip?}]}`, at most 200. |
| `logger` | string | Read what [`game_set_log_level`](#game_set_log_level) captured from this logger instead of a file. |
| `since` | integer | With `logger`: the `next` from a previous read, for only the lines after it, oldest first. |

Reads the tail of a log file, seeking backwards from the end. A filtered read scans up to 200,000
lines back; an unfiltered one stops as soon as it has enough. A rolled log (`2026-11-19-1.log.gz`),
recognised by its gzip bytes rather than its name, is decompressed and read forwards once, so a
filter searches the whole of it. A file that is not text, or a gzip that is damaged or cut off, is a
tool error naming the file, never `(no lines match)`.

Returns text only: a header line — `# <path> — N lines matching "<filter>"` — and then the lines.
There is deliberately no structured form. A client may show `structuredContent` in place of the text
when both are present, so a structured payload carrying only the counts hid the lines themselves, and
one carrying the lines as well doubled the cost of every log read.

Through the [server companion](../guide/companion.md) it reads the **server's** log, for a player
with the `mcmcp.companion.logs` node: the place a dropped connection's reason is written
(`lost connection: Internal Exception: ...`). Network addresses are masked as `<address>` before the
filter is applied, and `logger` is not served there.

With `logger`, the lines come from that capture's memory, laid out as `latest.log` lays them out but
with milliseconds. The header carries `next: <n>`; pass it back as `since` to read only newer lines.
It also says whether the capture is still running, whether more lines follow a page cut short by
`lines`, and how many lines were lost if the capture wrapped past `since`. A capture's lines stay
readable after its level is put back.

### `game_set_log_level`

:material-cog: Idempotent · `logger`, `level` required · optional `durationSeconds`

| Argument | Type | Notes |
| --- | --- | --- |
| `logger` | string | The logger's name, as the log shows it in brackets, e.g. `rcmc-tts`. |
| `level` | `TRACE` · `DEBUG` · `INFO` · `WARN` · `ERROR` · `default` | `default` puts the level back now. |
| `durationSeconds` | integer 10–3600 | Default 600. When the level is put back by itself. |

Mods trace at DEBUG: RCMC's `rcmc-tts` writes every announcement it speaks (CHIME, SEND, RECV,
HANDOFF, with the text), and CSM's `CSM-TTS` does the same. The game's log configuration keeps DEBUG
out of `latest.log`, and a packaged game writes no `debug.log`, so those lines go nowhere an agent
can read. This sets the logger's level in log4j for a while, with no restart, and keeps what it
writes (up to 2,000 lines, each up to 4,000 characters) for
[`game_read_log`](#game_read_log)`{logger}`. Calling it again on a running capture changes the
level and restarts the clock.

- **Children come too.** A capture of `rcmc` also takes `rcmc.tts` unless the game's log
  configuration names that child separately.
- **What is put back.** A logger the log configuration names keeps its own level, restored at the
  end; one it does not name inherits again, and MCMCP removes what it added.
- **The game's own files may see the lines.** The capture is additive, so the lines still reach the
  appenders they always would: a log configuration whose file appender has no level of its own writes
  the DEBUG lines into `latest.log` too while the capture runs.
- **Shared by a singleplayer game.** A client and its integrated server share one log4j, so a
  capture set from either endpoint is the same capture.
- At most 8 loggers at once; a finished capture is dropped to make room. The result lists every
  capture as `captures`, with its level, `secondsLeft`, what it `restoresTo` and its line count.

Gated by `permissions.allowLogAccess`, like `game_read_log`. It still runs during an emergency stop and
on a paused server: it only changes what is recorded.

```json
{"name": "game_set_log_level", "arguments": {"logger": "rcmc-tts", "level": "DEBUG", "durationSeconds": 900}}
{"name": "game_read_log", "arguments": {"logger": "rcmc-tts", "filter": "SEND"}}
```

### `game_storage`

:material-alert: Destructive · optional `op`, `kind`, `older_than_days`

What MCMCP keeps in this game's folder, and how much room it takes:
- dumps in `mcmcp/dumps/`;
- the screenshots and maps it named itself (`screenshots/mcmcp-*.png`);
- undo points;
- marks;
- `regionUndo`: the backups [`server_import_regions`](#server_import_regions) and
  [`server_regen_chunks`](#server_regen_chunks) make, a folder each in `<world>/mcmcp-undo-regions/`.
  Nothing removes them on its own;
- `inbox`: files sent with [`game_put_file`](#game_put_file), a group each;
- `exports`: [`server_export_regions`](#server_export_regions)' folders;
- the [request journal](configuration.md#journal), reported but never expired here: it rotates by
  size and keeps a fixed number of files.

A screenshot given a name of its own can't be told from a person's, so it is never counted or
removed.

| `op` | Does |
| --- | --- |
| `usage` (default) | Each kind's size, item count and oldest item |
| `expire` | Removes one `kind`'s items older than `older_than_days` |

The orchestrator app's Data tab uses this to show each game's data and apply the ages a person sets.

### `game_health`

:material-eye: Read-only

| Argument | Type | Notes |
| --- | --- | --- |
| `sample_seconds` | integer 0–30 | Default 0. Also measure a window of this length. |

Heap and memory pools, off-heap direct buffers against their ceiling (`memory.offHeap`, as
described under [`client_runtime_info`](#client_runtime_info)), garbage collection per collector (count, total and mean pause, share of
uptime) and the five most recent collections with how long ago and how long, process and system CPU
load, thread counts and free disk.

Look here when ticks or frames hitch *at intervals* rather than staying uniformly slow. That pattern
is usually garbage collection, and no amount of profiling blocks will find it.

On a server, `mcmcpFiles` says how much room MCMCP's own files take in the game's folder:
`totalBytes`, and each kind that holds anything, largest first. It is measured about every ten
minutes (`measuredSecondsAgo`). [`game_storage`](#game_storage) removes old ones.

With `sample_seconds`, a `window` object reports what happened during exactly that window: GC
collections and pause time, and the game thread's CPU share and **allocation rate** in MB/s. The
allocation rate is how garbage-heavy code shows up before it becomes a GC pause — measure it before
and after a change. The per-thread figures come from HotSpot's extension of `ThreadMXBean` and are
simply absent on a JVM that lacks it.

`window.threads` ranks every thread by the CPU it used in the window, as a percent of one core,
up to 12 rows: `name`, `cpuPercent`, `state`, `daemon` and `at`, the first frame that is not the
JDK's own. `otherThreadsPercent` totals every thread but the game thread. A server idling at 7% CPU
with its tick doing nothing is usually a background thread: a monitoring mod polling the OS, say.
A tick profiler cannot see that, and this finds it in one call. Pass the name to
[`game_cpu_sample`](#game_cpu_sample) to see what that thread is doing.

On a client, `clientThread` says whether the game is still finishing frames: `responding`, and
`lastProgressMsAgo`. Once it has gone `limits.clientStallSeconds` without one, `responding` is false
and `stalled` carries the thread's state, what it is waiting on and its top frames, with `deadlocked`
naming any threads the JVM finds deadlocked. A world load, a deadlock and a hang all stop frames
alike; the stack is what tells them apart. This is answered off the game thread, so it works on a
client that has stopped answering everything else.

On a server, `serverHealth` is MCMCP's view of the server: `level` (`ok`, `throttled`, `paused`,
`stalled` or `idle`, paused on purpose by a pause mod, with `idle` saying why and `idleSeconds`), `meanTickMs`, `tps` (what the mean tick allows), `realTps` on a dedicated server (ticks
finished a second by the wall clock over the last 5 s, which also sees the time between ticks),
`heapPercentAfterGc`, and `refusesWrites`, true while calls that change the world are refused. On a dedicated server, `stalled` means the server thread has
finished no tick for [`health.stallDumpSeconds`](configuration.md#health); then `stalledSeconds`
says for how long and `stalled` carries the server thread's state and top frames, as for a client.
`lastStallDump` is the file the last stall's stacks were written to. `tasks` is MCMCP's queue onto
the server thread: `queued` tasks waiting, MCMCP's `msPerTick` over about the last 20 ticks, this
tick's `budget` (`"15 ms"`, or `"one task"` while writes are refused or the server is stalled)
with `budgetMs` when it is a time, and `byCaller`, the five callers spending most (`caller`, `label`, `msPerTick`).
`runningNow` names a task that has been on the server thread for a second or more: its tool, a short
form of its arguments, its caller and how long it has run, whether or not that caller is still waiting.
Like `clientThread`, this is answered off the server thread.

`previousRun` is what the [request journal](configuration.md#journal) recorded about the run before
this one: `endedCleanly`, the number of `calls`, and `unfinishedCalls`, each with its tool, start time
and summarised arguments. Its `journal` field says whether recording is `enabled`, `disabled` or
`failed`; with the journal off there is nothing to read, and `previousRun` says so rather than
reporting an empty list that would look like an all-clear.

### `game_heap_histogram`

:material-eye: Read-only

Both forms stop the whole JVM while the heap is walked, `live_only` for a full collection first. One run per 30 s (a second call is refused with `busy.retryAfterMs`), and none on a server that is paused, stalled or idle.

| Argument | Type | Notes |
| --- | --- | --- |
| `top` | integer 1–50 | Default 20. Rows per list. |
| `filter` | string | Only classes whose name contains this, e.g. `com.mymod`. |
| `live_only` | boolean | Default false. Count reachable objects only — **forces a full GC pause**. |

Which classes fill the heap: the largest by bytes with instance counts, and bytes rolled up by
package. A mod's own classes are rarely what fills a heap — its share is the sum of many small ones —
so the roll-up is usually the more telling half.

```json
{"liveOnly": false, "classes": 5126, "totalInstances": 4342333, "totalMb": 554.2,
 "largest": [{"class": "int[]", "instances": 108998, "kb": 260280.3},
             {"class": "byte[]", "instances": 99813, "kb": 116817.9}],
 "byPackage": [{"package": "java.lang", "instances": 420813, "kb": 13588.5}],
 "file": ".../mcmcp/dumps/heap-histogram-client-1789913000000.txt"}
```

To find a leak: take one, exercise the suspect — open and close the GUI fifty times, place and break
the block — take another, and compare the suspect package. Use `live_only` for that, since it is the
objects being *kept* that matter.

!!! warning "`live_only` pauses the game"

    By default every object on the heap is counted, garbage included, which pauses nothing but makes
    two readings only roughly comparable. `live_only` counts reachable objects only, and the JVM can
    only know which those are by running a full collection first: the whole game stops, typically
    for 100–300 ms on a modded heap. Harmless in a dev environment; think before doing it on a
    server with players on it.

Rows are in kilobytes, because the rows worth filtering down to — a mod's own classes — are small.
Arrays of primitives (`byte[]`, `int[]`) lead `largest` on any heap and are left out of `byPackage`,
where they would only repeat themselves: a `byte[]` belongs to whoever holds it, and a histogram does
not know who that is.
The JVM's full table is written, untouched, to `mcmcp/dumps/`. Needs a HotSpot JVM; on anything else
the tool reports that rather than failing.

### `game_cpu_sample`

:material-eye: Read-only

| Argument | Type | Notes |
| --- | --- | --- |
| `duration_seconds` | integer 1–30 | Default 10. |
| `interval_ms` | integer 1–100 | Default 4. |
| `thread` | string | Thread name, exact or substring. Default: this side's game thread. |
| `include_idle` | boolean | Default false. Keep samples where the thread was parked. |
| `only_over_ms` | integer 0–10000 | Default 0: keep all. Keep only samples from ticks (client: frames) at least this long. Game thread only. |
| `min_percent` | number 0.1–50 | Default 2. Prune tree branches below this share. |
| `max_lines` | integer 10–300 | Default 60. Cap on tree lines returned. |
| `top` | integer 1–50 | Default 15. Rows in `hottestFrames` and `byPackage`. |

A sampling profiler: dumps one thread's stack every few milliseconds and reports where the samples
landed. This is the tool that names a *method*. Reach for it once
[`server_profile_ticking`](#server_profile_ticking) or a section profile has said which block or
phase is slow and the question has become why.

Every figure is a share of samples, not a measured duration — a method in 30% of samples was
running, or waiting on something it called, about 30% of the time. Samples in which the thread was
parked (the server sleeping out its 50 ms, the client's frame limiter) are dropped and reported as
`idlePercent`, so the percentages describe the work rather than the waiting.

- `hottestFrames` — methods by samples in which they were the *executing* frame.
- `byPackage` — each sample credited to the nearest package on the stack that is not vanilla, Forge,
  the JDK or a bundled library. A vanilla `getBlockState` called from a mod's tile entity counts
  towards the mod here and towards vanilla in `hottestFrames`. The two answer different questions.
- The call tree, as indented text after the JSON, hottest branch first. Runs of frames with nothing
  branching off are folded onto one line: `a > (3) > b` is `a`, three frames elided, then `b`.

The full unpruned tree is written to `mcmcp/dumps/cpu-sample-<side>-<time>.json` and its path
returned as `file`. Blocks for the duration, so reproduce the load during the window. To profile
a command, use its `profile` argument instead: see [Profiling a command](#profiling-a-command).

!!! tip "Profiling a hitch: `only_over_ms`"

    A server that hitches once a minute spends 99.9% of its time not hitching, so an ordinary
    profile of it is a profile of a healthy server. With `only_over_ms`, samples are held back per
    tick — per frame on the client — and kept only if that tick's *measured* duration reached the
    threshold. Thirty seconds with `only_over_ms: 50` yields a tree made of nothing but the slow
    ticks. The result reports `ticksSeen` and `ticksKept` (`framesSeen`, `framesKept`) in place of
    `idlePercent`; `ticksKept: 0` means no tick in the window was slow enough, not that the tool
    failed. It applies only to the game thread, since ticks and frames are that thread's.

### `game_events_wait`

:material-eye: Read-only

| Argument | Type | Notes |
| --- | --- | --- |
| `types` | string[] | `chat`, `join`, `leave`, `death`, `advancement`, `command`. Omit for all. A comma-separated string is read too. |
| `players` | string[] | Only events about these players, any case. |
| `exclude_players` | string[] | Ignore these players, e.g. your own name, so your own chat does not wake you. |
| `contains` | string | Only events whose text contains this, any case (`@Claude`). |
| `since` | integer | The `next` of your previous call. Omit to wait only for what happens from now on; `0` also returns what is already buffered. |
| `stream` | string | The `stream` of the result `since` came from. |
| `timeout_s` | integer 0–300 | Default 60. `0` answers at once. |
| `max` | integer 1–200 | Default 50. |

Blocks until an event matching the filter happens, then returns it, so an agent reacting to other
players subscribes once instead of polling `client_read_chat` all day. The answer is
`{"stream", "next", "events": [...]}`, plus `timedOut`, `missed` or `reset` when they apply:

```json
{"stream":"5f1c09ab","next":1235,"events":[
  {"seq":1234,"t":"2026-11-15T14:02:11Z","type":"chat","player":"AngelWingsPanda","uuid":"…","text":"@Claude the door is backwards"},
  {"seq":1235,"t":"2026-11-15T14:02:30Z","type":"join","player":"Akselhok","uuid":"…","online":["MicaAlex","AngelWingsPanda","Akselhok"]}]}
```

- **Nothing is lost or repeated between calls.** Pass `next` back as `since` and `stream` as
  `stream`. `next` moves past events the filter did not match too, so a quiet filter on a busy
  server does not rescan the same lines. Two identical chat lines are two events.
- **`missed`** counts events (matching or not) that fell off the 512-event buffer before you came
  back. **`reset`** means the game restarted since your cursor; the events are then the buffer from
  its start.
- **On a server endpoint** events come from Forge: exact sender and uuid, joins and leaves with the
  `online` list, deaths with the death message, announced advancements (`advancement` holds the id)
  and the commands players ran. The arguments of login and register commands are never recorded.
- **On a client endpoint** chat is what this client received. The sender is exact for vanilla chat
  and whispers, and read from the text (`[Rank] Name: hi`, `<Name> hi`) only when that name is in
  the tab list. Joins and leaves come from the tab list. The action bar and this client's own
  client-command output are left out.
- **It does not count as an agent driving.** A long wait neither holds the client's frame rate up
  nor shows in the activity banner. It reports progress every 10 s, so an orchestrator does not
  give up on it.
- **Over the companion** it is in the `read` class, with at most two waits open per player on their
  own threads, and other players' commands are hidden unless the player holds `others`.

The same events stream outside MCP: `GET <path>/events` on each endpoint (below), and the
orchestrator's WebSocket and `events` command.

#### The `/events` stream

`GET http://127.0.0.1:25585/mcp/events?types=chat,join&contains=%40Claude` with the endpoint's bearer
token returns one JSON object per line (`format=ndjson`, the default) or per SSE message
(`format=sse`). The query takes this tool's arguments. The first line is
`{"type":"hello","stream":…,"next":…}`, and `missed` and `reset` lines say when a cursor could not
be honoured. Every event carries `stream`, so a reconnect resumes with `since` and `stream`. An idle
NDJSON stream sends a blank line every 15 s. At most four streams per endpoint.

```bash
curl -N -H "Authorization: Bearer $TOKEN" \
  "http://127.0.0.1:25586/mcp/events?types=chat,join,leave&contains=%40Claude"
```

## Server endpoint

### Block ids

Every tool that takes a `block` argument resolves it the same way, and rejects an id that is not
registered rather than falling back to anything.

That guarantee is worth stating because Forge does not give it for free. The block registry is a
*defaulted* registry whose default is `minecraft:air`, so the obvious lookup returns air — not
null — for an id nobody registered. Before this was handled, a search for a misspelled id came back
as a search for air: `blocksScanned` equal to `matches`, contiguous "hits" hanging in mid-air, and a
confident report that a block sat somewhere it had never been. On the writing side the same slip was
destructive, a fill with a mistyped id quietly erasing the region it was meant to build.

An unresolvable id now returns an error naming the closest ids actually registered in that
namespace, or saying the namespace is not loaded at all and listing the ones that are. Air itself
stays perfectly addressable as `minecraft:air`; what is no longer possible is reaching it by
accident.

### World inspection

#### `server_get_block`

:material-eye: Read-only · `x`, `y`, `z` required · optional `dimension`, `nbt`, `chisel_grid`, `load`

Block id, metadata, state properties, light levels, hardness and biome at one position.

`biome` is the biome's registry id (`minecraft:plains`), not its display name, on every tool that
reports one. The display name is client-only in 1.12.2, so a dedicated server has no method to read
it. The id reads the same on both endpoints, and two mods' biomes that are both called "Forest" still
have different ids.

`nbt: true` adds `blockEntity` — the tile entity's saved tag, as
`{"source": "server", "nbt": {...}}`, or `{"present": false}` when the block has none. Off by default,
because a machine's tag can run to kilobytes. NBT's number widths are dropped (`3b` reads as `3`);
byte, int and long arrays all read as lists of numbers. Strings past 32,767 characters, and arrays and
lists past 4,096 entries, are cut, and each cut value is named in `truncatedValues`
(`{"<path>": {total, returned}}`); read the rest with
[`server_get_tile_entities`](#server_get_tile_entities) `page`. A tag over 32 KB comes back as its
top-level `keys` with `truncated: true`. The tile entity is looked up without creating one, so the read stays a read.

On a Chisels & Bits block the voxel blob in `X` is decoded into `blockEntity.chisel`: `bits` counts
each block state, most common first, `air` the empty bits, and `bounds` the box the bits fill, and
`nbt.X` shrinks to its length. `chisel_grid: true` adds `chisel.grid`, every bit as a character, in
the shape [`client_chisel_block`](#client_chisel_block) takes: `layers` is 16 layers from y 0 up, each
16 rows from z 0 (north), each 16 characters from x 0 (west), with a `legend` (`.` is air). It costs
about 5 KB, so it is off by default. All three of C&B's blob formats decode: compact (numeric state
ids), cross-world (state names) and the legacy name-and-meta form.

Reports `loaded: false` without reading if the chunk is not loaded: no `block`, no `metadata`, and a
`note` saying so. `getBlockState` on an unloaded position silently returns air, so a naive read would
confidently describe a mountain as empty space — and on a server, asking can force a chunk load,
turning a read into a write with a disk hit. Pass `load: true` to load the chunk for the read (see
[Chunk loading](#chunk-loading)). A script must not default a missing `metadata` to 0 and write
it back: that turned eighteen signal heads on a live map.

Two fields appear only when they have something to say, so their presence is itself information.

`actualState` is the state the block is really drawn and interacted with, reported when it differs
from the stored `state`. Blocks that connect or mount to their neighbours — fences, walls, redstone,
and most modded blocks with attachment hardware — keep placeholder values in the chunk and resolve
the real ones in `Block.getActualState` at draw time. The placeholder is commonly *every connection
present*, so `state` alone describes a fence standing alone in a field as connected on all four
sides, and reports two blocks being compared as identical when they render completely differently.
When present, `actualState` carries the full property set, not just what changed.

`boundingBox` is the block's selection box in **block-relative** coordinates, reported when it is
not a full cube. Block-relative rather than world coordinates because that is the frame the box is
written in, so a value here compares directly against the source. This is the shape a crosshair
actually catches: a box on the wrong face is invisible in a screenshot but makes a block
unclickable from the side it should be clickable from.

#### `server_get_blocks`

:material-eye: Read-only

| Argument | Type | Notes |
| --- | --- | --- |
| `x`, `y`, `z` | integer | One corner. Required. |
| `toX`, `toY`, `toZ` | integer | Opposite corner. Default: same as `x`/`y`/`z`. |
| `dimension` | integer | Default 0. |
| `format` | `palette` \| `summary` \| `list` \| `boxes` \| `slice` | Default `palette`. |
| `includeAir` | boolean | Defaults true for `palette`, false otherwise. |
| `maxBoxes` | integer | `boxes`: stop after this many and set `truncated`. Default 2,000, at most 20,000. |
| `axis` | `y` \| `x` \| `z` | `slice`: the axis the slices cut across. Default `y`, floor plans. |
| `states` | boolean | Default false. Each palette entry also carries its stored state properties. |
| `load` | boolean | Default false. Load the chunks the read needs, and release them afterwards. See [Chunk loading](#chunk-loading). |
| `encoding` | `json` \| `packed` | Default `json`. `packed` returns the index array as one short string. |
| `mode` | `blocks` \| `surface` | Default `blocks`. `surface` reads each column's top block. |
| `ignore` | string array | Surface mode: blocks to see through, such as leaves or snow layers. Air always is. Ids, patterns (`minecraft:leaves*`, `*log*`, a bare `biomesoplenty:` for a whole mod) and presets (`@vegetation`). |
| `actualStates` | boolean | Default false. `json` encoding, `blocks` mode only. Reads each cell's state as it is drawn. |

Reads a whole cuboid in one call. **This is how to survey before building.**

The `palette` format is what Minecraft itself uses for chunk sections: a palette of the distinct
blocks present, plus a flat array of indices into it. A 16³ region of mostly stone and air is two
palette entries and 4,096 small integers — a few kilobytes, against well over a megabyte if every
block were its own object.

Index order is documented in the response: `index = dx + sizeX * (dz + sizeZ * dy)`, relative to
`origin`. That is `y` outermost, matching how a builder thinks about a structure — layer by layer
from the bottom.

`summary` returns only the palette with counts, which is the whole useful answer to "what am I in the
middle of" for a fraction of the tokens. `list` returns one object per block: the most readable and by
far the largest.

Unloaded positions appear in the palette as `mcmcp:unloaded`, never as air. Every result has a
`chunks` block saying how many chunks the box covers and how many were loaded, unloaded or never
generated. A read that comes back empty over unloaded chunks can't be mistaken for empty ground.

Bounded by `limits.maxBlockVolume` (default 32,768) in the `json` encoding.

**Boxes.** `format: "boxes"` merges same-block cells into cuboids: the palette, then `boxes` as
`[index, x0, y0, z0, x1, y1, z1]` in world coordinates, both corners inclusive. From the first cell not
yet covered (x fastest, then z, then y) a box grows along x, then z, then y while every cell
matches. Air is left out unless `includeAir`, and `rest: "minecraft:air"` says what a cell in no box
is, so painting the boxes over air rebuilds the region exactly. `cells`, `boxCount` and `ratio` say
what it saved: a 40 × 10 × 30 room of a few materials is some 12,000 indices and a few dozen boxes.

**Slices.** `format: "slice"` draws the region as text, one character per block, with a `legend`.
A block gets its name's first letter where that is free (`s` stone, then `S` for stonebrick), `.` is
air and `?` an unloaded cell. A `y` slice is a map with north (−z) at the top and west (−x) on the
left; an `x` or `z` slice is an elevation, top layer first. Each row starts with its coordinate, and
`rows` and `columns` name the ranges. At most 16,384 cells: set `y` and `toY` the same for one floor
plan. A 60 × 40 floor is about 2,500 characters, the cheapest way for a model to see a layout.

**States.** `states: true` adds `state` to each palette entry, named as blockstate JSON names them
(`IStringSerializable` names), and `stateToString` where an enum's `toString` differs (wool's
`light_blue` against `lightBlue`). For a block's states with no world at all, see
[`game_block_states`](#game_block_states).

**Packed.** With `encoding: "packed"` the palette comes back as usual, but the indices are a single
string. It's run-length encoded as varint pairs (value, run), zlib-deflated, then base64
(`"encoding": "rle-varint+zlib+base64"`, with `count` values). Terrain is long runs of a few blocks:
an 80 × 80 × 20 read, 128,000 cells, is about 6 KB. There is no listing cap below
`limits.maxPackedReadCells` (default 1,048,576). The read runs in game-thread slices of about 25 ms,
as a `surface` read does, so it never holds up a tick however slow its chunks are, and a long one
reports progress every few seconds.

A packed palette names the same meta as every other read: the one the chunk stores. Some modded
blocks store a state as a meta that decodes to a different state. A conveyor stair facing south is
stored as 13, but 13 written back faces east. Those palette entries carry `nonRoundTrip: true`, plus
the `state` and a `writeMeta` that does produce it when that can be told. Copy `writeMeta`, not the
stored meta, into a write.

Block names in a packed palette are the server's own, with or without an id extender
(RoughlyEnoughIDs, JustEnoughIDs) installed. Those pack a block id of 4096 or more into one number
differently, and on 2026.11.15 and 2026.11.15+1 a packed read named another block for every such
id.

**Surface.** `mode: "surface"` scans each column down from `max(y, toY)` to `min(y, toY)` and
returns the first block not in `ignore`. Pass `y: 255, toY: 0` for the whole column. The reply has a
palette, packed `indices` with one entry per column (`dx + sizeX * dz`), and packed `heights`:
the y of each top block, `-1` for a column with nothing in range, and `-2` for a column whose chunk
isn't loaded. Up to `limits.maxSurfaceColumns` (262,144, which is 512 × 512) per call. This is the
cheapest way to survey a district. `ignore` takes block ids, patterns as
[`server_find_blocks`](#server_find_blocks) reads them, and the preset `@vegetation`: leaves, logs,
plants, crops, vines, mushroom blocks and snow layers and blocks, of every mod. A pattern that names
no block on this server is reported, not refused, since a mod may not be installed. A district too
wide for one call is a [`surface` job](#server_job_submit).

**Drawn states.** `actualStates: true` reads each cell's state as it is drawn and collides
(`getActualState`): a fence's, a wall's or a pane's connections, which are never stored and read as
unconnected otherwise. A cell that differs gets its own palette entry, marked `actual: true`, with its
properties. Working a drawn state out reads the cell's neighbours, so a cell within 3 blocks of an
unloaded chunk keeps its stored state; `actualSkipped` counts those, with `actualSkippedWhy`. Read
with `load: true`, or a box with a margin. A `packed` or `surface` read with `actualStates` is
refused.

#### `server_get_biomes`

:material-eye: Read-only · `x`, `z` required · optional `toX`, `toZ`, `step`, `dimension`, `format`,
`predict`, `match`, `villageBiomes`, `budgetMs`, `cursor`

Which biomes cover a box of columns, sampled every `step` blocks (default: whatever keeps the box near
4,096 samples). Nothing is loaded, generated or written. Each chunk's biome array is read once, whatever
the step, from the freshest copy there is:

- a **loaded** chunk's own biome array;
- an **unsaved** chunk: unloaded, but still waiting in memory to be written. Its region file is behind
  until the save thread gets to it, and reading the file then gave the biome from before a
  `/csm biome set` for up to a minute;
- a generated chunk's array as **saved** in its region file, read off the server thread with MCMCP's
  own read-only file handles (vanilla's region cache closes every open file when it overflows, including
  one the save thread is writing). Only the `Biomes` tag is decoded, not the whole chunk. A chunk caught
  half-rewritten fails its checksum, is tried again, and counts as `unreadable` rather than as a biome.
  A region file that does not exist is never created;
- for a column not generated yet, the world's biome provider, which is what generation will use. These
  are counted as **predicted**. `predict: false` leaves them unknown instead.

With an ID extender (JustEnoughIDs or RoughlyEnoughIDs, in every Alto pack), the biomes live in the
extender's own int array, and the saved `Biomes` tag is an int array too. Both are read. Reading the
vanilla byte array instead had every loaded chunk read as `jeid:error_biome` and every saved one as
unknown.

`sources` counts the samples from each. `format: "summary"` (default) lists each biome with its
`count` and `share` of the known samples, most common first, for up to 65,536 samples. `format:
"grid"` returns `grid.palette`, a flat `grid.indexes` array (rows along X from the lowest Z, `-1` for
unknown), and `grid.source`, one letter per sample (`L`, `U`, `S`, `P`, `-`), for up to 16,384 samples.

`format: "chunks"` is the cheap check for a large box, such as after a biome paint: one entry per chunk,
up to 16,384 chunks, with the chunk's **dominant** biome over its columns inside the box (every column,
whatever the step) and whether it is **mixed** (more than one biome there).

```json
{"chunks": {"chunkX": 4, "chunkZ": 299, "width": 24, "depth": 21,
  "palette": ["minecraft:ocean", "minecraft:plains"], "dominant": [0, 0, 1, ...],
  "mixed": [2, 26], "source": "SSUL..."}}
```

`dominant` runs in rows along X from the lowest Z (`-1` unknown); `mixed` lists the indexes into it of
the mixed chunks; `source` is one letter per chunk.

**Every reply says what the read cost.** `reads.memory` and `reads.disk` count the chunks read from
memory and from region files (plus `notSaved`, `unreadable` and `possiblyStale`: a chunk the save thread
was writing as it was read, whose disk copy may be the one from before). `ms` splits the time between
`memory`, `disk` and `predict`.

**A call works for at most `budgetMs`** (default 10,000, up to 60,000), then returns the whole rows of
chunks it has read with `complete: false`, the rows covered (`rows`, or `chunkRows` for `chunks`) and a
`cursor`. Call again with the same box and that cursor for the next page; counts and shares are each
page's own. A companion worker is shared by every player on the server, and one survey of 600 saved
chunks used to hold one for up to 100 seconds while the other players' calls waited.

`match: ["minecraft:plains", ...]` adds the share of samples in those biomes. `villageBiomes: true`
adds `villageBiomes`: the share in the biomes a village may start in, as this game has them (vanilla's
plains, desert, savanna and taiga, plus any a mod added), and the list itself. Asking why no village
generated in a pregenerated square used to take a `server_get_block` and a chunk load per sample.

#### `server_set_biomes`

:material-alert: Destructive · `x`, `z` required · one of `biome` (with `toX`, `toZ`), `palette` +
`cells`, or `grid` · optional `expect`, `expectPalette`, `expectGrid`, `onConflict`, `dryRun`,
`refresh`, `load`, `dimension`, `undo`

Writes the biome of block columns: grass and foliage colour, whether rain falls as snow, and what
spawns. Requires `permissions.allowWorldEdits`, and is charged to the write budget
(`limits.writeCellsPerMinutePerCaller`) one cell per column. At most 262,144 columns (or
`limits.maxWriteCells`, if smaller) in at most 4,096 chunks a call. A call that names no column is
refused.

Name the columns one way:

| Way | Arguments |
| --- | --- |
| A box, one biome | `biome`, and the box `x`, `z` to `toX`, `toZ` |
| A list | `palette` (biome ids) and `cells`, flat numbers, three per column: `dx`, `dz` from `x`, `z`, and a palette index |
| A grid | `grid`: `{width, palette, indexes}` exactly as [`server_get_biomes`](#server_get_biomes) `format: "grid"` returns it at `step: 1`, with its lowest corner at `x`, `z`. Rows run along X from the lowest Z; `-1` leaves a column alone. `indices` is read as `indexes` |

So a curved strip a few columns wide is one call, and a read can be edited and written back: read the
box with `format: "grid", step: 1`, change the indexes (or add a palette entry), and pass the grid back
with the box's lowest corner as `x`, `z`. A palette entry no column uses is never looked up, so a read's
`?` is harmless. A biome is named by its id (`minecraft:ice_flats`) or by number (`#12`).

**Expectations.** `expect` is one biome every column must hold now. Per column, `cells` take a fourth
number, an index into `expectPalette` (`-1` for none), and a `grid` takes `expectGrid`, a second grid of
the same width and size (an untouched read of the same box fits). A column that holds anything else is a
conflict: listed in `conflictsAt` (up to 20) and left alone. `onConflict: "abort"` writes nothing if
any column conflicts. `"unset"` expects a column whose biome was never decided.

**Chunks.** Only loaded chunks are written; columns elsewhere are counted in `unloaded`. `load: true`
holds the chunks the columns lie in through the chunk-load governor first and releases them after.
A chunk never generated is never loaded or generated, and the `chunks` block reports which were not
loaded and which were never generated, as for `server_set_blocks`.

**ID extenders.** With JEID or RoughlyEnoughIDs, a chunk's biomes are in the extender's int array, and
that is what is written; every id the registry has can be written. Without one, a chunk holds ids 0 to
254 and a biome with a higher id is refused. Each column is read back after it is written, and one that
did not keep its new biome is counted in `failed` (`failedAt` names them) rather than as changed.

**Cubic Chunks** keeps biomes per cube, not per column, so a cubic world is refused rather than written
where the world does not read.

**Players.** A client learns a chunk's biomes only from the whole chunk, so with `refresh` (default
true) each changed chunk is sent again to the players who have it, and the entities standing in it
are sent afresh too, so the grass colour and snowfall show without a relog. `refresh` reports the
changed `chunks`, how many were `resent` (had a player to send to), and to how many `players`.

**dryRun: true** reads the columns and reports what would change without writing: `wouldChange`,
`unchanged`, `conflicts` and `changes`.

```json
{"dimension": 0, "columns": 96, "from": {"x": 100, "z": -40}, "to": {"x": 131, "z": -38},
 "changed": 90, "unchanged": 6, "conflicts": 0,
 "changes": [{"from": "minecraft:plains", "to": "minecraft:ice_flats", "columns": 90}],
 "refresh": {"chunks": 3, "resent": 3, "players": 1},
 "chunks": {"...": "..."}, "undoPoint": "u1797456123456"}
```

`changes` lists each old -> new pair with its column count, most first (up to 64). Each write leaves an
undo point of kind `biomes` holding every changed column's biome before and after; `server_undo
restore` puts them back, refusing where a column's biome has changed since unless `force: true`, and
resends the chunks. `undo: false` leaves none, as for `server_set_blocks`.

#### `server_changes_since`

:material-eye: Read-only · `x`, `z` required · optional `y`, `toX`, `toY`, `toZ`, `dimension`, `since`, `limit`

Block changes inside a box since a token. Use it to find the cells someone else changed since you
last read them, instead of reading everything again. Call it without `since` to get a token for
now. Keep the `token` every reply returns and pass it next time.

```json
{"token": "99", "overflow": false, "truncated": false, "count": 1,
 "palette": ["minecraft:cobblestone"], "sources": ["player:Builder"],
 "changes": [[32, 64, 5, 0, 0]]}
```

Each change is `[x, y, z, paletteIndex, sourceIndex]`: the block it became, and who made it. The
source is `player:<name>` when a player placed or broke the block, and `other` for anything else:
mobs, pistons, falling blocks, mods. **MCMCP's own writes are not listed.** They're counted, not
stored, so an agent's big build can't push a person's edits out of the record.

- `overflow: true` means the record no longer reaches back to your token
  (`limits.changeLogEntries`, 262,144 changes). Read the region again.
- `truncated: true` means more changes matched than `limit`. Ask again from the returned token.
- Not seen: writes a mod makes without telling clients, and terrain generation.

#### `server_watch_blocks`

:material-eye: Read-only · `op` (`start` default, `read`, `stop`, `list`)

Sampling takes at most 4 ms of a tick across every watch and rests while the server refuses writes; a tick on which a watch could not read all its cells is counted in `ticksSkipped`. A watch whose sampling fails stops with `stopReason: "failed: ..."`.

A timeline of block changes at tick resolution. Use it to time something that animates or cycles,
such as signals, machines, redstone or doors, instead of polling with `server_get_blocks`, which
misses anything shorter than the gap between calls.

| Argument | Notes |
| --- | --- |
| `x`, `y`, `z`, `toX`, `toY`, `toZ` | `start`: a box to watch, at most 4,096 blocks |
| `positions` | `start`: `[[x, y, z], ...]` to watch instead of a box |
| `ticks` | `start`: how long to watch, 1 to 72,000 (an hour) |
| `properties` | `start`: only these state properties count as a change, e.g. `["color"]`. The block id always counts |
| `actual` | `start`: watch the state as drawn (`getActualState`), which includes properties worked out from neighbours. Default `true` |
| `wait` | `start`: wait for the result. Default: when `ticks` fits in about 80 seconds (1,600 ticks) |
| `hold` | `start`: keep the watched chunks loaded for the watch's span. Default `false` |
| `id`, `from_change` | `read` and `stop`: the watch, and the first change to return (the last `nextChange`) |

```json
{"id": "w1791893742476", "startTick": 151419, "endTick": 154419, "sampledTo": 151454,
 "done": true, "stopReason": "stopped", "changeCount": 3, "nextChange": 3,
 "palette": ["minecraft:air", "(unloaded)", "minecraft:wool[color=red]", "minecraft:wool[color=yellow]"],
 "initial": [[30, 100, 5, 0], [900000, 100, 900000, 1]],
 "changes": [[151425, 30, 100, 5, 0, 2], [151433, 30, 100, 5, 2, 3], [151448, 30, 100, 5, 3, 0]]}
```

Each change is `[tick, x, y, z, from, to]`, where `from` and `to` index `palette`. `initial` gives
each position's starting block when a watch has 256 positions or fewer. A watch longer than about
80 seconds returns its `id` at once; read it as it runs with `op: "read"`, passing `from_change`
to get only what is new.

The server samples every watched position at the end of every tick and compares state objects, so a
change is recorded even if it lasted one tick. Unlike `server_changes_since`, a watch sees MCMCP's
own writes, writes made without telling clients, and properties that exist only in the drawn state.
It never loads a chunk: an unloaded position reads `(unloaded)`, so a chunk unloading and loading
again shows in the timeline. Tile-entity data is not watched.

**Watching with nobody near.** `hold: true` takes a [`server_keep_loaded`](#server_keep_loaded) hold
over the watched chunks for the watch's span, plus two minutes of slack, and gives it back when the
watch ends. The start result names it in `hold`. When the server is struggling, that hold is shed
only after every other hold, since it is small and ends on its own. If a watched chunk unloads
anyway, the watch stops at that tick with `stopReason: "unloaded"`, rather than record void
`(unloaded)` changes for the rest of its span.

The timeline is in `structuredContent`, and `content` leads with a one-line summary. A session on a
protocol older than 2025-06-18 never receives `structuredContent`, so it gets the timeline as JSON
text after the summary. Every tool whose own text is a summary does the same.

At most 8 watches are kept at once. A watch stops at 20,000 changes (`truncated: true`), keeping
the start of the timeline. A finished watch can be read for 30 minutes.

#### `server_wait_tick`

:material-eye: Read-only · `tick`, or `modulo` with optional `remainder` · optional `dimension`

Waits until the world's total time reaches a tick, then returns it. `tick` waits for an exact tick.
`modulo` and `remainder` wait for the next tick where `totalTime % modulo == remainder`, which lines
an action up with something on a fixed cycle, such as a chunk reload timed to a window of a
1,800-tick cycle. It waits at most 90 seconds and refuses a tick further away than that.

World time advances even where nothing else does: when the dimension has
[stopped ticking](#server_world_info) for want of a player, the result carries a `warning`. When
the tick never comes, the error says whether world time moved at all: a total time that stood still
while the server kept ticking means a mod is freezing that world, not that the server is behind.

### Chunk loading

A server only has chunks in memory near players, and MCMCP never loads one implicitly. A read
reports cells in unloaded chunks as `mcmcp:unloaded`. A write skips them and counts them as
`unloaded`. A chunk that was never generated is never loaded or generated by anything here. When a
call needs chunks that aren't loaded, ask for them:

- `load: true` on `server_get_block`, `server_get_blocks` or `server_set_blocks`: loads what that
  call needs and gives it back when the call ends.
- [`server_keep_loaded`](#server_keep_loaded): holds a region for a job of many calls.

Both go through one governor:
- **Pacing.** Loads are paced (`chunks.loadsPerTick`) and budgeted per minute, server-wide and per
  caller. Chunks that are already loaded never count against either.
- **Hold caps.** Three caps, each counting the distinct chunks held in its own scope:
  `chunks.maxHeldChunksPerCaller` (512) for one **caller**, `chunks.maxHeldChunksPerPlayer` for every
  agent of one companion **player** together (0, the default, leaves that to the server cap), and
  `chunks.maxHeldChunks` (1024) for the **server**. A caller is one agent: on the endpoint, or one of
  the agents driving a companion player (each agent through the orchestrator, or each `agent` name,
  counts apart), or one background job. Other callers' holds never count toward your own cap.
  [`server_keep_loaded`](#server_keep_loaded) `list` shows `yourRoom`, what you may take now.
- **Waiting your turn.** A load that other callers' running calls stand in the way of, and that
  would fit once they end, waits in line for up to 30 seconds instead of failing. Room that comes
  free goes to the oldest waiters it fits: a new call may not take it from them, so a long run of
  reads by one agent cannot shut another out. A waiter that does not fit yet holds nobody up, so a
  small load is never stalled behind a big one. A load that only
  lasting holds stand in the way of is refused at once, with `retryAfterMs` set to when the first of
  them idles out. One that only the caller's own running calls stand in the way of is refused at
  once, since it may be running inside one of them (a [`server_run_test`](#server_run_test) step),
  and such a caller never waits behind anyone.
- **Large reads go a piece at a time.** A read-only `load: true` over more than
  `chunks.readTileChunks` (64, about 128 × 128 blocks) chunks (`server_count_blocks`,
  `server_find_blocks` box mode, `server_get_blocks` packed or `surface`, `server_plan_view`) is cut
  into pieces of at most that many, and each piece is loaded, read and given back before the next,
  waiting its turn in the line like any call. One read never holds more than one piece. The result
  is the same one stitched result, and its `chunks` block adds `tiles`, `tilesRead` and
  `tileChunks`. Loads still go at the per-minute budget, so a very large read takes minutes. Writes
  are never cut up: they hold all they touch until their undo point is taken.
- **A call's own hold.** `load: true` holds its chunks only while its call runs. If the call stops
  waiting before the server thread admits it, nothing is held; if it stops waiting while the
  admission runs, the hold is given back as soon as the admission ends. A hold whose call is over
  but which is somehow still there is released within seconds, and is the first thing given back
  when the server is struggling. As a last resort a call's hold ends after
  `chunks.holdLongestLeaseSeconds`, and never under an hour.
- **Server health.** It watches tick time and memory. Loading slows when the server is
  struggling, and stops when it falls below 20 TPS or is short of memory. If that lasts, the
  longest-idle holds are given back. Jobs, calls that change the world and the operators' chat
  alerts go by looser thresholds of their own ([`health`](configuration.md#health)): jobs wait past
  60 ms a tick, and past 100 ms, or while a dedicated server's thread is stalled, calls that change
  the world are refused before they run (see [Error semantics](protocol.md#error-semantics)).
- **Prompt unloading.** A chunk MCMCP loaded is unloaded as soon as nothing of MCMCP's needs it,
  unless a player can see it. The exception is a chunk sent to a client for a screenshot's view
  (`server_camera_chunks`, `server_refresh_chunks`): it stays loaded for up to a minute, at most 512
  at once, and all unloaded when the server is struggling, so a contact sheet going back to a place it drew
  finds the chunks in memory instead of loading them again against the per-minute load budget.

Every result that read or wrote has a `chunks` block:

```json
{"inBox": 30, "loaded": 26, "alreadyLoaded": 0, "held": 0, "unloaded": 0, "ungenerated": 4,
 "waitedMs": 197, "ungeneratedChunks": [[30, 1], [30, 2], [30, 3], [30, 4]]}
```

In a Cubic Chunks world (see **World height** at the top of this page) a `load: true` call's block also has `cubes`, for the cubes of its
`y` range or its cells: `{"inBox": 60, "loaded": 41, "alreadyLoaded": 11, "notSaved": 8}`. `notSaved` cubes were
never generated (or are in a column that never was), so they were not loaded and not read. A call
that names no `y` range has `{"inBox": 0, "note": "..."}` instead, and loaded columns only. A call
whose cubes are more than `chunks.maxCubesPerCall` is refused with `busy.reason` `limit` and
`busy.limit` `chunks.maxCubesPerCall`, before anything loads; give a narrower `y` range. A world that
is not cubic has no `cubes` block.

When the governor refuses or gives up, the call returns a tool error whose structured content is:

```json
{"busy": {"reason": "paused", "mspt": 85.3, "heapPercent": 40, "retryAfterMs": 10000}}
```

`reason` is `throttled`, `paused`, `saturated` (too many requests waiting) or `limit` (with the
`limit` that was hit). Wait `retryAfterMs` and try again. A hold cap's refusal says which cap and
who holds what:

```json
{"busy": {"reason": "limit", "limit": "chunks.maxHeldChunks", "cap": 1024, "adding": 200,
 "capHeldChunks": 900, "heldChunks": 900, "callers": 3, "yourHeldChunks": 100, "retryAfterMs": 84000,
 "mspt": 21.4, "heapPercent": 38}}
```

`limit` names the cap refused (the narrowest, when several are full), `capHeldChunks` what that cap
counts now, and `yourHeldChunks` what the calling agent holds itself, the number its own `list`
shows. A refusal by `chunks.maxHeldChunksPerPlayer` also carries `playerHeldChunks` and says `they
hold 510 chunk(s) between them, 0 of them yours`. A call that waited its 30 seconds in line and did
not get in says so and carries `waitedMs`. `retryAfterMs` is 2 seconds when calls still running will
make room, otherwise when the first lasting hold that cap counts idles out; it is absent only when
nothing but your own running calls stands in the way.

#### `server_keep_loaded`

:material-cog: · `op` `hold` (default) \| `renew` \| `list`

| Argument | Type | Notes |
| --- | --- | --- |
| `x`, `z`, `toX`, `toZ` | integer | `hold`: the block box. |
| `y`, `toY` | integer | `hold`, Cubic Chunks worlds only: also load and keep the saved cubes from `y` to `toY` (`toY` defaults to `y`). Without them only the columns are held, and `chunks.cubes` says so. Ignored in other worlds. |
| `dimension` | integer | Default 0. |
| `id` | string | `renew`: the hold to extend. |
| `maxSeconds` | integer 60–86400 | The lease from now. Default `chunks.holdMaxSeconds` (900), at most `chunks.holdLongestLeaseSeconds` (4 hours). A longer request is cut and the reply carries `maxSecondsRequested`. |
| `idleSeconds` | integer 10–86400 | Release after this long with no read or write inside. Default `chunks.holdIdleSeconds` (120), at most the lease. |
| `agent` | string | Your own short name when several agents share one connection (sub-agents of one client). Holds taken with it are that agent's: another sub-agent's `server_release_loaded all` leaves them alone. Pass the same name to `server_release_loaded`. |

Holds the chunks under a box loaded with no player nearby, and returns once they're in memory:
`{id, chunks, idleSeconds, leaseSeconds}`. A hold ends after its `idleSeconds` with no reads or
writes inside it, at the end of its lease, on [`server_release_loaded`](#server_release_loaded), when
its owner leaves the server, or when the emergency stop is set, which gives back every hold. Reading or writing inside it renews the idle timer but never the
lease; `renew` renews both. A read inside a hold whose lease ends within two minutes carries
`holdLeaseEndsInSeconds` in its `chunks` block, so a long test hears of it before its region
unloads. For a test that reads nothing for minutes at a time, pass a long `idleSeconds`. `list`
shows the governor's state, the caps (`maxHeldChunksPerPlayer` is 0 when it is the server's),
`readTileChunks`, `yourHeldChunks`, `yourRoom` (what a fresh hold of yours may take now, under every
cap), `waitingForRoom` (calls in line), and each hold with its `owner` (and
`ownerLabel`, the agent's name), `chunks`, `cubes` (in a Cubic Chunks world, the cubes MCMCP loaded
that ride on the hold's columns, when there are any; the top level then has `heldCubes` and
`maxCubesPerCall`), `expiresInSeconds` and `leaseEndsInSeconds`. On the
endpoint it also lists every caller's share in `byCaller` (`caller`, `label`, `chunks`, `holds`,
`calls` in progress, `nextExpiresInSeconds`), biggest first, so a stale hold in the way can be found
and released by id. A player through the companion sees the holds of every agent driving that
player, and `playerHeldChunks`, the count `chunks.maxHeldChunksPerPlayer` is checked against.

A hold with `temporary: true` belongs to a call that is loading or using chunks right now. It
carries the `tool`, `call` (`running`, or `ended, being released`) and `heldForSeconds`, and it ends
with its call whatever `expiresInSeconds` says: that lease is only a backstop. It is not a leak to
clean up. `recentlyEnded` lists the lasting holds that ended in the last ten minutes with `why`
(`nothing read or wrote in it for its idleSeconds (120)`, `its lease of 900 s ran out`,
`server_release_loaded all, by <agent>`, `the server has been struggling and shed it`), so a hold
that is gone is explained.

Limited to `chunks.maxHeldChunksPerCaller` (512, about 360 × 360 blocks) per caller,
`chunks.maxHeldChunksPerPlayer` for a companion player's agents together, and `chunks.maxHeldChunks`
server-wide. Each agent and each job is its own caller. A box bigger than the least of those is
refused at once; work a larger area in pieces. In a Cubic Chunks world the cubes a hold loads count
toward none of those caps: they ride on their columns, and one hold loads at most
`chunks.maxCubesPerCall` (4,096), refused before anything loads.

#### `server_release_loaded`

:material-cog: Idempotent · `id`, or `all: true`

Ends a hold. Chunks MCMCP loaded are unloaded straight away unless a player can see them or
another hold still needs them. Returns `{released: [ids], heldChunks}`, `heldChunks` being what you
still hold.

`all: true` ends your `server_keep_loaded` holds only. "Yours" means this agent's, both on the
endpoint and through the companion: several agents driving one player each own their holds (and
each has its own `chunks.maxHeldChunksPerCaller`), though a player's agents may release each other's
holds by id. A read or write still loading chunks for another
of your calls keeps its own, so one script cleaning up cannot fail another running on the same account.
A call whose hold is ended while it waits fails with a message naming what ended it.

Through the companion, any agent of a player may release another's hold by `id`, but not the
`temporary` hold of a call that is still running: that would unload the chunks under it. Releasing
an `id` that ended lately answers with when and why it did.

#### `server_pregen_chunks`

:material-cog: Idempotent · `x`, `z`, `toX`, `toZ`, or `centerX`, `centerZ`, `radius` · optional `dimension`, `chunksPerTick`, `maxLoadedChunks`

Generates the chunks of an area that do not exist yet, at a set pace, so the first player or build
there does not pay for world generation. It is the one MCMCP tool that generates chunks: everything
else refuses to load a chunk that was never generated.

- **Pace.** `chunksPerTick` (1 to 8, default 1) chunks a tick. It waits while the server is not
  healthy (the same levels that hold jobs), and while the dimension has more than `maxLoadedChunks`
  loaded (default: what was loaded when it started, plus 512).
- **Population.** Vanilla populates a chunk (trees, ores, most mods' world generation) only while
  its +x, +z and +x+z neighbours are loaded with it. So the pass covers one chunk past the area's
  +x and +z edges, and loads a chunk already on disk when it borders a new one.
- **Giving back.** Rows go in order. A row the pass loaded is queued to unload once the row after it
  is finished, so at most about three rows are loaded at once. The server saves each chunk as it
  unloads it. A chunk a player can see or something forces is never unloaded, and the world is never
  saved or unloaded as a whole.
- **Resuming.** Chunks on disk are skipped, so running the same area again picks up where it
  stopped. An area that exists in full touches nothing.
- Refused while saving is off (`save-off`): nothing it loaded could be unloaded.

At most 1,024 chunks a call. For more, submit it as a background job:
`server_job_submit {kind: "pregen", args: {centerX, centerZ, radius}}`. A job is split into squares
of 16 x 16 chunks. Returns `{chunks, generated, loadedToPopulate, alreadyLoaded, existing,
released, millis, chunksPerSecond}`, plus `waitsForHealth`, `waitsForLoadedChunks` and `lastWait`
when it had to wait.

#### `server_export_regions`

:material-eye: Read-only · `chunks` or `regions` · optional `dimension`, `name`, `load`

Writes chunks out as Anvil region files, into `<game>/mcmcp/export/<name>/`:
`region/r.X.Z.mca`, `registry.json` (this server's block and biome ids by name,
`{"blocks": {...}, "biomes": {...}}`) and `manifest.json`
(`{dimension, chunks: {"x,z": {digest, inhabitedTime, lastUpdate}}}`). The digests are what lets a
later import tell which chunks have been built on since (`expect`).

- `chunks` is `{x, z, toX, toZ}` in **chunk** coordinates; `regions` is `[[rx, rz], ...]`. At most
  4,096 chunks a call; for more, `server_job_submit {kind: "export_regions"}` (a region a part).
- It never loads. A loaded chunk is written by the game's own chunk writer; one not loaded is copied
  as it was saved, which is current. A chunk never generated is counted as `notGenerated`. `load` is
  accepted and ignored.
- Exporting again into your own `name` adds to it. An export belongs to the player who made it (every
  agent of theirs shares it), or to the operator for an endpoint caller. Another player's name, or
  through the companion an export with no recorded owner, is refused.
- Read-only towards the world: it writes only its own folder, like `game_dump_registries`.

Returns `{name, folder, dimension, chunks: {exported, notGenerated, unreadable?, inManifest},
files: [{path, bytes, sha256}], bytes, ms}`; each file can be read with `game_fetch_file`.

#### `server_list_exports`

:material-eye: Read-only · optional `prefix`

Your export folders still on the server, newest first: `{exports: [{name, bytes, ageSeconds}], more?}`,
at most 200. Through the companion these are only your player's; an endpoint caller sees all, with each
one's `owner` where one is recorded.

#### `server_remove_export`

:material-alert: Destructive · `name` required

Deletes one export folder, whole. It cannot be undone. Returns `{removed, files, bytes}`.

- Through the companion, only an export your player made. Another player's is answered exactly as one
  that does not exist. Exports made before MCMCP recorded an owner can be removed only by an endpoint
  caller.
- Refused while an export or an unfinished job is writing into it, and during an emergency stop.

#### `server_import_regions`

:material-alert: Destructive · `source` required · optional `region`, `registry`, `dimension`, `chunks`, `only`, `mode`, `keep`, `natural`, `nearPlayers`, `waitSeconds`, `light`, `expect`, `onChanged`, `backup`, `verify`, `backupId`

Replaces whole chunks of the running world with chunks from region files made elsewhere (another
save, an export, a world editor), without a restart. One region file a call; for more,
`server_job_submit {kind: "import_regions"}`.

| Argument | Notes |
| --- | --- |
| `source` | `{inbox: group}` (uploaded with `game_put_file`), `{dir: absolute path}` (not through the companion) or `{backup: id}` |
| `region` | `[rx, rz]`. Needed when the source holds more than one region file |
| `registry` | `{file}`: a JSON table (`{"blocks": {...}, "biomes": {...}}`, or flat `{name: id}` blocks, with a `biomes.json` beside it used for biomes) or a `level.dat`. Default: `registry.json`, then `blocks.json` (+ `biomes.json`), then `level.dat` |
| `chunks` | `{x, z, toX, toZ}` in chunk coordinates: only these |
| `only` | `{minX, maxX, minZ, maxZ}` in blocks: a chunk must lie wholly inside |
| `mode` | `dryRun` (default) or `apply` |
| `keep` | A chunk that holds blocks that are not natural terrain: `refuse` the call (default), `skip` it, or `off`. `natural` adds names or patterns (`mod:*`) |
| `nearPlayers` | `wait` (default) or `replace` a chunk a player has loaded |
| `waitSeconds` | 0–600, default 60: how long chunks with a player near are retried |
| `light` | `source` or `recompute`. Default: the file's light where it says its light is done |
| `expect` | `{manifest}`: an export's manifest in the source. A chunk changed in the world since then follows `onChanged`: `skip` (default), `refuse` or `replace` |
| `backup`, `verify` | Default true |

**Ids are matched by name.** Every block and biome id is mapped to this server's through the
source's registry. A block or biome that a selected chunk uses and this server lacks refuses the whole
call before anything is written, naming them; so does a meta that is not a state of its block. With
no biome table, biome ids are taken as they are, and `remap.biomes` says `asIs`.

**What is compared.** Each chunk's digest covers its blocks (as the game holds them, so two metas of
one state are the same), its biomes, and its tile entities' positions and ids. A tile entity's data
is not compared: the game fills in fields of its own when it loads one. A chunk already as the source
has it is `unchanged` and is not written, so calling again costs little.

**How it writes.** At `regions.chunksPerTick` chunks a tick, waiting while the server is not healthy.
A loaded chunk is replaced in place: its tile entities are removed properly and the source's created,
its pending block ticks dropped, and its players sent it again. A chunk not loaded, with no player
near, is built beside the world and handed to the game's own saver. One with entities saved in it is
loaded and replaced in place, so the entities stay. Entities in the source are not imported. Imported
chunks are marked populated, so the game does not decorate them again.

**Players.** A chunk a player has loaded waits, retried each second for `waitSeconds`. What is still
waiting is returned as `pendingChunks: [{chunk: [x, z], near: [names]}]` (up to 64), and `pending > 0`
is not an error: call again later.

**Backup and verify.** Before each chunk is replaced, its old data goes into a backup,
`<world>/mcmcp-undo-regions/<id>/`, which [`server_undo`](#server_undo) lists (kind `regions`) and
restores, and nothing deletes on its own. After writing, each chunk is read back and its digest
compared with the source's.

A dry run returns `{region, mode, dimension, chunks: {inFile, selected, changed, new, unchanged,
keptNonNatural, malformed}, blocksByMod, tileEntities: {lost, lostIds, incoming, unknownIds},
remap: {changedIds, biomes}, refusals?}` and the lists. An apply returns `{region, mode,
chunks: {selected, replaced, created, unchanged, keptNonNatural, pending, failed},
pendingChunks, tileEntities: {removed, added}, entitiesIgnored, backup: {id, chunks, bytes},
verify: {checked, mismatched}, ms}`. `backup` counts what this call added, also when it adds to a
shared `backupId`. A region file whose chunks cannot be read at all (a damaged header) is a tool
error. Refused in a Cubic Chunks world, and while saving is off.

#### `server_regen_chunks`

:material-alert: Destructive · `chunks` required · optional `dimension`, `mode`, `keep`, `natural`, `populate`, `nearPlayers`, `waitSeconds`, `backup`

Puts chunks back as the world's own generator makes them: for clearing a broken generator patch. Up
to 256 chunks a call (`server_job_submit {kind: "regen_chunks"}` for more). The same safety as
[`server_import_regions`](#server_import_regions): `mode` `dryRun` (default) or `apply`, `keep`
`refuse` by default, chunks with a player near wait, and a backup `server_undo` restores. Chunks
never generated are left to the game.

It writes terrain only. With `populate: false` (the default) the chunk is marked populated and stays
bare of trees, ores and mod decoration. With `populate: true` it is left unpopulated, and the game's
own population pass decorates it the next time it loads beside its neighbours, which writes up to 16
blocks into the +x and +z neighbours, as all population does.

#### `server_get_tile_entities`

:material-eye: Read-only · `x`, `z` or `positions` required · optional `y`, `toX`, `toY`, `toZ`, `dimension`, `blocks`, `keys`, `maxChars`, `summary`, `limit`, `cursor`, `load`, `groupBy`, `samples`, `page`

Every tile entity in a box, with its **server-side** NBT, in one call. Use it for checking a
district's signal controllers, alarm devices or elevator controllers. The client's copy of a tile
entity can lag the server's by minutes.

- `blocks` filters by an id (`csm:controller`), a namespace (`csm:`) or a prefix (`csm:signal_*`).
- `positions` reads exact blocks instead of a box, `[{x, y, z}]`, up to 1,000. Use it for ten
  controllers spread across a district. A position with no tile entity returns an `error` entry.
- `keys` keeps only the named NBT fields, as dot paths (`tcCp`, `display.Name`). A path through a
  list applies to every element (`links.x`). An index picks one element: `tcPh.ph[0]` or
  `tcPh.ph.0`. An indexed list comes back as an object keyed by index (`{"ph": {"0": ...}}`).
- `maxChars` (default 8,192, up to 65,536) is the largest tag returned in full, after `keys`. A
  larger tag comes back with `truncated: true` and a `summary` instead.
- **A value too long to give whole is never cut silently.** A string past 32,767 characters, or a list
  or array past 4,096 entries, is cut and named in the entry's `truncatedValues`, by its path, as
  `{total, returned}`. Read it all with `positions` (at most 8) and `page: {key, offset, limit}`,
  `key` being that path. The entry then holds `page` in place of `nbt`: `type`, `total`, `offset`,
  `returned`, `value`, and `nextOffset` until the end is reached. Offsets count characters of a
  string, or elements of a list or array.
- `summary: true` returns each tag's shape and sizes instead of its values. Use it to find what to
  ask for with `keys`. A primitive shows as its size in characters, a compound as
  `{chars, keys}`, and a list as `{chars, len, each}`.
- The result is paged in a fixed order. When `next` is present, call again with
  `cursor: next`. `matched` is the total.
- `groupBy: ["tU", "pU"]` returns `groups` instead of entities: each distinct block and value of
  those keys, with its `count` and up to `samples` (default 3) positions, largest first. It is not
  paged; `limit` caps the groups listed and `groupsNotListed` counts the rest. Box mode only. It
  reads in short server-thread slices, chunk by chunk, and stops after 20,000 tile entities: then
  `truncated` is true, `chunksNotRead` says how many chunks it did not reach, and the groups count
  only what was read.
- Unloaded chunks appear in the `chunks` block. `load: true` reads them.

```json
{"matched": 28, "returned": 28, "tileEntities": [{"x": 2310, "y": 64, "z": -540,
 "block": "csm:controller", "nbt": {"tcCp": 3, "tcFm": ""}}], "chunks": {...}}
```

#### `server_reload_tile_entities`

:material-alert: Destructive · requires `permissions.allowWorldEdits` · `x`, `y`, `z` required · optional `toX`, `toY`, `toZ`, `blocks`, `dimension`, `dryRun`, `load`

Puts the tile entities in a box through what a chunk reload does to them, without unloading
anything. Each one's unload hook runs, it is removed and re-created from its own NBT, and adding it
back runs its load hook. The block is then resent to the players watching it. The blocks themselves
are not changed, so nothing breaks or drops.

It is for blocks that only finish setting up when their chunk loads, such as CSM's HVAC vents
registering with their system. On a shared server a real reload can be impossible, because a chunk
near any player never unloads. `blocks` (patterns) limits it to some, and `dryRun` counts. Returns
`reloaded`, `byBlock`, and any `failed`; a tile entity that cannot be re-created from its NBT is put
back as it was. At most 4,096 a call.

#### `server_refresh_chunks`

:material-eye: Read-only · `player`, `x`, `z` required · optional `toX`, `toZ`, `load`

Sends one player's client again the chunks under a block box that the server has stopped sending it
changes for. A server sends a player block changes and tile-entity data only within its view
distance of them; a client can hold chunks farther out, as they were when the player was last near,
and draws them stale. Each loaded chunk in the box the player is not being sent is sent whole
(`resent`), an unload first, as on walking back into range. Chunks the player is being sent anyway
are current and are left alone (`live`); `unloaded` ones are skipped unless `load: true`. Returns
those counts and `viewDistance`, the server's, in chunks. At most 121 chunks a call.

Nothing in the world changes. [`client_screenshot`](#client_screenshot) calls it itself for a `from`
view, so it is only needed before reading the client's world some other way. Through the companion
it sends to the calling player, and to another only with `mcmcp.companion.others`.

#### `server_camera_chunks`

:material-eye: Read-only · `player` required · optional `op`, `x`, `z`, `toX`, `toZ`, `load`, `chunkList`, `dimension`

Chunks for a camera that stands where the player is not: the server half of `client_screenshot`'s
remote camera (#244). `op: "stream"` (the default) sends the player's client each loaded chunk under
the block box that the server is not sending it, an unload first, as if a second viewer stood there,
and lists them in `sentChunks` as `[x0, z0, x1, z1, ...]` chunk coordinates, with the counts `sent`,
`live` (being sent to the player anyway, left alone) and `notLoaded`, and `viewDistance`. At most 289
chunks a call. With `load: true` the box is loaded through the governor in pieces of
`chunks.readTileChunks`, each given back as soon as its packets are made: the client keeps its copy
either way. Packets are made 32 chunks to a server-thread task.

`notLoaded` counts every chunk not sent. Of those, `ungenerated` were never generated and
`unpopulated` are loaded but their terrain was never populated (the server sends such a chunk to
nobody); both are always present and, when not 0, listed in `ungeneratedChunks` and
`unpopulatedChunks` in the same flat form, as `live` chunks are in `liveChunks`. The rest are
generated but not loaded. A loaded chunk
whose terrain is populated is sent whether or not the server has ticked it yet (#245): vanilla's
`Chunk.isPopulated()` also needs a tick, which a chunk loaded or forced moments before, or one left
lingering after a hold, has not had, so built chunks were withheld. Ticking it here would change the
world from a read-only tool, so it is not done. A chunk sent whose light the server has not computed
yet is counted in `unlit`.

`op: "drop"` sends an unload for each chunk in `chunkList` (up to 2,048) that the server is not
sending the player at that moment, decided on the server thread, so a chunk the player has walked
within view of since is kept (`keptWatched`). With `dimension`, nothing is dropped once the player has
left that dimension.

No player is moved, and no player lease is taken or checked. Entities are not sent. Through the
companion it is a `read` call that sends to the calling player only (another needs
`mcmcp.companion.others`), and `load: true` needs `load` access.

#### `server_wire_connections`

:material-eye: Read-only · listed only when Immersive Engineering is loaded · `x`, `z` required unless `whole` · optional `y`, `toX`, `toY`, `toZ`, `dimension`, `whole`, `groupBy`, `ends`, `load`, `limit`

Immersive Engineering keeps its wire graph in `ImmersiveNetHandler`, not in tile-entity NBT, so
[`server_get_tile_entities`](#server_get_tile_entities) shows each connector's `wireCount` and never
where its wires go. This returns every wire with an end in the box, each once, as rows of
`[start, end, wireType, length, farEndLoaded]`: the ends as `[x, y, z]`, IE's wire type name
(`STEEL`, `ELECTRUM_INS`, ...), the length in blocks, and whether the far end's chunk is loaded.

`groupBy: "component"` returns the connected pieces with a node in the box instead, largest first:
`nodes`, `wires`, `types`, the bounding box `min` and `max`, and `nodesInBox`. A piece's nodes outside
the box count too, so one feeder from substation to its last load is one piece, however far it runs.
`limit` (default 500, up to 2,000) caps the rows.

`whole: true` reads the whole dimension instead of a box, with no `x`/`z` and no cell cap: IE already
holds the dimension's every connection, so nothing is scanned. With `groupBy: "component"` that lists
every piece in the dimension in one call (`nodesInBox` is left out).

`ends: true` reads what sits at each end, where its chunk is loaded:

- With wire rows, an `ends` object keyed `"x,y,z"` gives each end once: `block`, the tile entity id
  `te`, and for a connector the block it is `mounted` on (`[x, y, z]`, from the connector's facing)
  with its `mountedBlock`, `mountedTe` and Forge `energy` / `maxEnergy`, read on the face the
  connector touches. An end in an unloaded chunk is `{"loaded": false}`.
- With `groupBy: "component"`, each piece adds `sources` (ends mounted on something that only gives
  energy, such as a generator or a generation meter), `loads` (only takes it), `stores` (both, as a
  capacitor), `loadsEnergised` (loads holding any energy) and `unloadedEnds`. `roles` lists up to 64
  of them per piece as `[role, node, mountedTe, energy, maxEnergy]`. A top-level `summary` counts
  `piecesWithSource`, `piecesWithoutSource`, `loadsOnFedPieces` and `loadsOnUnfedPieces`: which
  networks are live, and what the dead ones were meant to feed.

A role comes from the mounted block's energy capability (`canExtract` / `canReceive`), so a block
that pushes energy without offering extraction reads as no role; its `mountedTe` is still there to
tell. At most 30,000 ends are read a call, in slices of about 25 ms with ticks between them, with
progress every few seconds. `load: true` (only with `ends`) loads the ends' chunks through the chunk
governor and releases them after; without it, nothing is loaded.

#### `server_count_blocks`

:material-eye: Read-only · `x`, `z` required · optional `y`, `toX`, `toY`, `toZ`, `dimension`, `include`, `exclude`, `includeAir`, `byState`, `samples`, `limit`, `extents`, `byY`, `load`

Counts the blocks in a box by type, on the server, without listing them. Use it for "is anything but
terrain in this footprint?" or "how many signal heads are in this district?" over up to 4,096
chunks (about 1,000 × 1,000 blocks) in one call. The server reads the chunk sections directly, in
short slices with ticks between them.

- `include` and `exclude` take ids, namespaces ending in `:` or patterns with `*` anywhere. Pass the
  natural blocks as `exclude` to find anything placed.
- Air is not counted unless `includeAir`. `byState` counts each metadata value apart
  (`minecraft:wool:14`).
- The reply lists `blocks` most first, each with its `count` and up to `samples` (default 3)
  positions as `[x, y, z]`. `counted` is the total, and `typesNotListed` says how many types fell
  past `limit`.
- `extents: true` adds each block's bounding box as `min` and `max`, each `[x, y, z]`: where in the
  footprint a block lives, without reading every cell.
- `byY: true` adds each block's count per layer as `byY: [[y, count], ...]`, only the layers that
  have any: counts per floor.
- Unloaded chunks are not counted and appear in the `chunks` block. `load: true` counts them, in a
  box of at most 512 chunks (about 360 × 360 blocks); a wider one is refused before anything loads,
  with `requested`, `limit` and `unit` in the structured result. When
  nothing was counted and some chunks were not loaded, a top-level `note` says so, because a bare 0
  reads as "none here".
- `filtersMatchingNoBlock` lists the `include` and `exclude` entries that no registered block
  matches: a typo, or a namespace no mod in this game has.

```json
{"cells": 1048576, "counted": 214, "types": 2, "blocks": [
 {"block": "minecraft:cobblestone", "count": 210, "samples": [[3261, 70, 1265]]},
 {"block": "csm:signal_head", "count": 4, "samples": [[3300, 75, 1290]]}], "chunks": {...}}
```

#### `server_apply_ops`

:material-alert: Destructive · requires `permissions.allowWorldEdits` · `ops` required · optional `dimension`, `dryRun`, `neighbourUpdates`, `since`, `stopOnRefusal`, `pairTwoPart`, `load`, `holdPhysics`, `saveTarget`, `replaceTarget`

Replays a build generator's command lines on the server and writes only the cells whose final block
differs from what is there. One call covers a build phase, with no read of the area first: the ops
travel, not the cells.

`ops` is up to 50,000 lines of:

| Line | Notes |
| --- | --- |
| `fill x1 y1 z1 x2 y2 z2 block [data] [mode] [{nbt}]` | `mode` is `replace [filter [filterMeta]]`, `keep`, `destroy`, `hollow` or `outline`. |
| `setblock x y z block [data] [replace\|keep\|destroy] [{nbt}]` | |
| `blockdata x y z {nbt}` | Merged into the tile entity, as `/blockdata` does. |

`data` is a metadata number or a state string (`facing=north,half=top`), resolved as `/setblock`
resolves it. Coordinates must be absolute: a replay has no sender for `~` to be relative to. The
leading `/` is optional.

How it runs:

1. **Replay.** The ops run in order into an overlay of what each cell will hold. Only `keep` and a
   `replace` filter read the world, and they see what an earlier op in the list set. A block written
   over drops any tag an earlier op left on that cell, as a real `/setblock` does.
2. **Diff and write.** Each cell the ops reached is compared with the world and written only if it
   differs, from the bottom up so that torches and doors land after their floors. A door's two
   `setblock` lines are written as one door (see [two-part blocks](#server_set_blocks)).
3. **Tags.** `{nbt}` and `blockdata` merges run last, in op order, once every block is in place.

Each phase runs in short slices with ticks between them.

Options:

- `neighbourUpdates` defaults to **false**, unlike `server_set_blocks`. A generator's output is
  already complete, and updates in the middle of a build break half-built things.
- `dryRun` writes nothing. It returns `wouldWrite` and a `sample` of up to 20 changes as
  `[x, y, z, from, to]`.
- `since` is a [`server_changes_since`](#server_changes_since) token. Cells someone else changed
  after it are left alone and counted as `conflicts`. If the record no longer reaches back that far,
  the call is refused rather than risking someone's edit.
- `stopOnRefusal` writes nothing if any line fails to parse or names an unknown block.
- `holdPhysics: true` keeps sand, gravel and fluids still until the call ends. See
  [holding physics](#holding-physics) under `server_set_blocks`; it works the same way here. A dry
  run ignores it.

The counts add up to `attempted` (the cells the ops reach): `written` (or `wouldWrite`),
`unchanged`, `conflicts`, `unloaded`, `refused` and `byPartner`. Lines that could not be replayed
are listed in `refusedOps` with their line number and reason, counted in `refusedLines`, and the
cells they name are in `refused` and `attempted` (one per line that did not parse). A script that
checks `refused == 0` therefore sees an unknown block id. The rest still run. `nbt` counts the
merges, and `bbox` is the box the ops cover. One call reaches at most 4 × `limits.maxWriteCells`
cells, charged to the writes-per-minute budget (past it, a `busy` error with `retryAfterMs`), and
leaves one undo point. Submit a larger list as a [job](#server_job_submit), which waits for the
budget instead of failing on it.

A cell whose block's own code throws while it is written (an old block's `breakBlock`, a new one's
`onBlockAdded`, a neighbour's update) is refused, and the write goes on. Its reason in `refusedAt`
names the exception and the class and method that threw, and the server log has the full stack
trace once per fault. Whatever the hook changed before it threw stays changed, and is in the undo
point. The same holds for `server_set_blocks` and `server_undo`.

`saveTarget: "tower/structure"` also saves what the ops make as a [build target](#build-targets),
merging into that layer if it exists (`replaceTarget: true` starts it over). It works with `dryRun`,
which saves a design without writing it. The reply's `target` describes the saved layer. A two-part
block placed by its first half (a door, a bed, two-tall furniture) gets its second half saved too,
unless the ops put something other than air in that cell. The reply has `targetSaved`. If the save
fails, the blocks are still handled, `targetSaved` is `false` and `targetError` names the exception
and its cause; repeat the call to save the target (cells already right are not written twice).

A cell whose block is already as wanted is `unchanged` only if the tile-entity data of the op's
trailing `{nbt}` matches the tile entity too. Where it differs (re-lettering a Chisels & Bits band,
new sign text), the cell counts as `written` (or `wouldWrite`) and in `nbtDiffered`, and the data is
merged after the blocks. A merge that changes the data of a block the call did not write (that cell, or
a plain `blockdata` line) goes into the undo point with the tile entity's whole tag from before, so
[`server_undo`](#server_undo) puts the old data back. With `saveTarget`, a cell whose op carries `{nbt}` keeps that data in the
target (only what the op gave, never the whole tile entity), and the reply's `target.nbtCells` counts
them; [`server_verify`](#server_verify)'s `compareNbt` then checks it.

#### Build targets

A build target is what an area should be: a block state for each cell a build placed, and nothing for
cells it did not touch. The server keeps targets in the world's `mcmcp-targets` folder, so checking a
building is one call that answers with counts. There is no need to replay a generator, read the area
back and compare in a script. Names are layered with `/`: `tower/structure`, `tower/fitout-l3`,
`tower/life`. Names are lower case; one given in upper case is folded, not refused. A pattern
`tower/*` means every layer under it, merged in the order the layers were
**created**, later layers winning per cell. Saving the structure again after the fit-out does not
cover the fit-out.

##### `server_target`

:material-cog: Idempotent · optional `op`, `name`, box, `dimension`, `skipAir`, `replace`, `load`, `cells`, `fromVerify`, `source`, `filter`, `nbt`

`op: list` (default) lists the layers with their cells and sizes. `info` describes a name or pattern:
its layers, cells, states and bounds. `capture` saves a box's live blocks as a layer ("this is
right"), up to 2,000,000 cells a call. `protect` does the same but marks the cells must-stay-as-is,
for a person's hand edits: `server_verify` reports a changed one apart, and `server_repair` never
writes one, whatever a later layer wants there. `delete` removes a name or pattern.

`accept` captures many live cells into a layer in one call ("these differences are right"), merging
into the layer. Give `cells` (`[[x, y, z], ...]`, up to 100,000), `fromVerify: true`, or both.
`fromVerify` takes the cells of `source` (default: `name`) that [`server_verify`](#server_verify)
would report as differing, except protected ones, optionally narrowed by `filter`: `{want, is}`
block-id patterns with `*` for any run, for what the target wanted and what the world holds, e.g.
`{want: "csm:kiddesmoke*", is: "csm:kiddesmoke*"}`. The reply has `accepted` and `targetSaved`.

**Tile-entity data.** A target keeps block states, and for chosen cells the tile-entity data they
should have (#238): the data an op's `{nbt}` gave (always, see
[`server_apply_ops`](#server_apply_ops)), and with `nbt: ["chiselsandbits:*", ...]` (up to 32 id
patterns, `*` any run) the whole tile-entity tag of each cell `capture`, `protect` or `accept` takes
whose block matches. The tag is kept without its position and id, and stored once however many cells
share it. Data is kept by pattern only, so a target stays the size of its block states unless asked:
a captured box of chests and furnaces would otherwise carry every inventory. Up to 256 KB a cell and
64 MB a call; past that a cell is kept without its data and counted in `nbtNotKept`. The reply says
`nbtCells`, as `info` does, and so does each layer in `list` once it has been saved by this build. A cell saved again without data, by a later save or layer, loses the data
it had. Targets saved before this, or without data, are stored exactly as before and read by older
MCMCP builds.

`capture`, `protect` and `accept` write a target file and never a block, so they are not refused
while the server is paused for load (the way a world write is), unless `load` is set. `list` and
`info` likewise. They are still refused during an emergency stop.

Saves are safe to run side by side: the index of a world's targets (`index.json`) is updated under
one lock per world, through a temporary file of its own and an atomic move, and the last good copy is
kept as `index.json.bak`. An index that is missing, unreadable or short is rebuilt from the layer
files, which are the record; an index is never written with fewer entries than it had unless a layer
was deleted. A failed save answers with the exception class and cause, and `targetSaved: false`.

##### `server_verify`

:material-eye: Read-only · `target` required · optional `skipBoxes`, `ignore`, `compare`, `sameAs`, `samples`, `detail`, `detailOffset`, `groupBy`, `compareNbt`, `load`

Compares the world with a target or pattern and returns `matching`, `differ`, and per kind of
difference a count and a few samples (`{at, want, is}`):

| Kind | Meaning |
| --- | --- |
| `wrongBlock` | a different block |
| `wrongState` | the right block in another state (facing, half, type...) |
| `missing` | air where a block is wanted |
| `extra` | a block where air is wanted |
| `protectedChanged` | a protected cell no longer as it was kept; not counted in `differ` |
| `unloaded` | not checked; pass `load: true` |

Both sides are compared **as their block stores them**, through the block's metadata round trip.
That drops exactly what a block does not store (fence and pane connections, stair `shape`, a
railing's slope) and keeps all it does, so a CSM railing's edges and a rail's `shape` are checked.

On top of that, stored state that changes by itself is not a difference. That covers properties
`open`, `powered`, `lit`, `power`, `triggered`, `enabled`, leaf decay, `snowy` and fluid `level`. It
also covers ids that swap at runtime: `csm:lightupair` and `snow_layer` count as air, and lit or
powered blocks count as their unlit forms, keeping their facing. Grass counts as dirt only under a
block that stops light, where vanilla turns it, so a design's missing sod is still found.

- `ignore` adds properties everywhere, and `compare` takes defaults back out. An entry with a `:`
  is a block id or pattern instead (`"csm:firealarm*"`): a cell that wants that block or holds it is
  not compared at all, and is counted in `ignoredBlocks`.
- The second half of a two-part block (a door's top, two-tall furniture's upper cell) where the
  target wants air is not `extra` when the target wants its first half there. The block placed it
  itself, and `server_repair` would otherwise break the furniture in half.
- `ignoreFor: {"csm:*": ["state"]}` ignores properties for matching blocks only, `*` matching any
  run. CSM bright lights flip a stored `state` with redstone.
- `sameAs` adds id equivalences.
- `server_target op: "defaults"` with `rules: {ignore, compare, sameAs, ignoreFor}` saves a world's
  own defaults, applied before each call's, so a modpack's runtime state is set once.
- `skipBoxes` leaves volumes out entirely, such as a lift shaft whose cab moves.
- `samples` lists up to 2,000 per kind (default 5).
- `groupBy: "ids"` adds `byIds`, one `[want id, is id, count]` row per pair, most cells first (up to
  200 rows). It is usually enough to tell a system added since the target was saved from damage.
- `detail: "inline"` returns every difference in the reply as `x y z kind want is` lines, 2,000 a
  call. When there are more, call again with `detailOffset` set to the reply's `nextDetailOffset`.
- `detail: "file"` writes every difference to a file and returns its path. The file is on the
  server, so a client reaching it through the companion cannot open it; use `inline` there.
- `compareNbt: ["chiselsandbits:*"]` (up to 32 id patterns; `["*"]` or `true` for every cell) also
  compares tile-entity data, for cells whose block matches, is right, and that the target keeps data
  for (see [tile-entity data](#server_target)). Every key the target keeps must hold the same type and
  value in the tile entity: a compound key by key, anything else whole. Keys the target does not keep
  are not compared, nor the root's `x`, `y`, `z` and `id`. The answer is apart from the block-state
  counts, which do not change: `nbt: {compared, differ, samples}`, each sample `{at, block, keys}`
  naming up to four differing keys (`["X"]` for re-lettered Chisels & Bits voxels), never their
  values; `~noTileEntity` when the block has none. Without the option nothing about tile entities is
  read. A target that keeps no data says so in `nbt.note`.

##### `server_repair`

:material-alert: Destructive · requires `permissions.allowWorldEdits` · `target` required · same options as `server_verify`, plus `dryRun`

One call repairs at most 100,000 cells; past that `repair.truncated`, `repair.notAttempted` and `repair.note` say to call again.

Rewrites the cells that differ from the target through `server_apply_ops`, with undo points, the
write budget and two-part pairing as for any write. Protected cells are never written, and neither
are cells that match after the ignore rules (an open door stays open). The reply's `repair` has the
cells it found, `written` and the undo points.

A cell the target keeps tile-entity data for is rewritten with it, so a Chisels & Bits block is not
put back blank. With `compareNbt`, a cell whose block is right and whose data is not is repaired too,
by a `blockdata` that merges the kept data and leaves the block as it is: `repair.nbtOnly` counts
those, `repair.nbtApplied` the merges that changed a tile entity, and `repair.nbtDiffered` the
rewritten blocks whose data differed as well. A data-only fix is a write like the others: its old
data is in the undo point `repair.undoPoints` names, and [`server_undo`](#server_undo) puts it back.
`server_verify` and the repair's own comparison only read: a block that should have a tile entity
and has none is compared as having no data, and none is created. The fixes' data is held as text until written, at most
16M characters a call; past it `repair.truncated` says to call again.

#### Space checks

Is the inside sealed, and can people walk where they should and only there? Each is one call that
reads the box once into memory and answers with counts and clusters. Both take `box`
`[x1, y1, z1, x2, y2, z2]`, or `target` (a [build target](#build-targets) whose bounds plus `margin`,
default 2, are the box), up to 16,000,000 cells. Both also take:

- `seeds`: cells inside, as `[x, y, z]` or `{name, at: [x, y, z]}`.
- `separate: true`: flood each seed on its own and report which other seeds it reaches, a mixed-use
  separation check where suites must not open into each other.
- `passable`: more block ids to treat as open.
- `clusters`: how many to list, default 10.

A cell is **open** when it has no collision box (air, `csm:lightupair`, torches, signs), a **door**
when it is a door, trapdoor or gate, and **solid** otherwise. Unloaded cells count as solid and are
counted in `unloaded`; pass `load: true`.

##### `server_check_enclosure`

:material-eye: Read-only · `seeds` and `box` or `target` required · optional `openZones`, `separate`, `passable`, `clusters`, `margin`, `dimension`, `load`

Floods the interior air from the seeds through open cells only, so doors, glass, panes, fences and
slabs are closed and count as designed openings rather than holes. A cell is outside when it has open
sky straight up or a clear line of open cells to the box edge along x or z. `openZones` (boxes) adds
designed open-air spaces, such as roof decks, terraces and atria, that count as outside. A leak is
interior air next to outside air. Returns `interiorCells`, `leakCells`, `leakClusters`, and the
largest `clusters` (26-connected; `count`, `min`, `max`, one `sample`).

##### `server_check_walk`

:material-eye: Read-only · `seeds` and `box` or `target` required · optional `headroom`, `step`, `doors`, `probes`, `minCluster`, `floorY`, `separate`, `snap`, `passable`, `clusters`, `margin`, `dimension`, `load`

A cell is standable when it and the cells above it up to `headroom` (default 2) are open, or doors
with the doors open, and the cell below is solid. From each cell a person moves to one of the four
neighbours: at the same height first, then up to `step` (default 1) up, then down. Moves stay
strictly inside the box's y range. `doors: "both"` (default) gives `doorsOpen` and `doorsClosed`,
each with `reached`, and `unreachedCells` / `unreachedAreas` / `unreached` (clusters of standable
places nobody gets to: a room with no way in). `separate` floods each seed with doors closed.

**Step-free routes.** A whole-number `step` counts cells, so standing on a half slab counts as a
one-block rise. `step: 0.5` measures each block's real collision height instead. A rise or drop of
up to half a block between floors is allowed, and rises of an eighth or less (a carpet, two snow
layers) count as level. So a ramp of half slabs reaches its deck, while the same deck behind a
full-block ledge is reported unreached. Use it to prove wheelchair routes, ramps and kerb cuts.

Heights are measured per quarter of the block, across the edge being stepped over. An upright stair
is half a block high on its low half and a full block on its high half, so `step: 0.5` climbs a
correct flight from its front. A flight whose top tread ends a full block below the landing is
reported unreached, because that last step needs a jump. A whole `step` passes both. Upside-down
stairs and slabs are level, and read as before.

A block that collides only along its cell's edges (a railing, a wall handrail, a ladder: every
collision box within 0.3 of a side) leaves its cell open to stand in, and stops only the steps across
the sides that carry something. So a stair with a guard in the cell above each tread is climbed, and
a guard that really does run across a landing or a doorway shows as the unreached area behind it. A
block that reaches into the middle of its cell (a fence post, a pane, a slab) is solid as before, and
for [`server_check_enclosure`](#server_check_enclosure) an edge-only block still closes the wall.
`passable` is for a block that should not count at all.

**Fences and walls.** A fence or a wall collides a block and a half high, so nobody steps or jumps onto
one from the floor beside it. A whole-number `step` counts cells and used to read the floor beside a
fence as a rise of one; it no longer climbs onto a block taller than the step and a little (the walk
went up onto a railing and down the other side, through a closed line of them). `step: 0.5` measures
the real height, as before.

- **Furniture tops are not rooms.** Areas smaller than `minCluster` (default 6) are not listed or
  counted in `unreachedAreas`, and `smallAreas` says how many were left out. `floorY: [174]` reports
  only places at those standing heights, the floors themselves.
- **Probes** name one cell per room, `{name, at: [x, y, z]}`. Each flood gives `probesReached` and
  `unreachedProbes`, the names it missed, so "every room is reached from the front door" is an exact
  check rather than a size threshold that can hide a 3 x 3 restroom. With `separate`, each row lists
  the `probes` that seed reaches.
- **Seeds snap.** A seed (or probe) on a wardrobe or counter is moved to the nearest standable cell
  within 3, the same layer first, and `snapped` says from where to where. Before, it flooded 0
  cells. `snap: false` keeps it where given. `server_check_enclosure` snaps a seed that is not in
  air the same way.

Both checks were ported from the UIA builder's own scripts and are tested against their fixtures: the
basilica's 14,771 leaking cells in 17 clusters, and ALTO 1873 L13's 1,486 / 303 walkable cells.

##### `server_plan_view`

:material-eye: Read-only · `x`, `z`, `toX`, `toZ` or `target` · optional `diffTarget`, `y_max`, `y_min`, `scale`, `grid`, `highlight`, `max_dimension`, `heights`, `inline`, `dimension`, `load`

A top-down plan drawn by the server and returned as an image: each column in its top block's map
colour, shaded by height, with a labelled grid. Unlike [`client_render_map`](#client_render_map) it
needs no player and no render distance.

- `y_max` cuts away everything above a height: just under a storey's ceiling gives its floor plan.
  With `target` the box is the target's bounds and `y_max` its top.
- `diffTarget` paints red every column where the world differs from a [build target](#build-targets)
  (as `server_verify` judges it, between `y_min` and `y_max`). Where a storey is unfinished or wrong
  then shows in one picture. The reply has `differCells` and `differColumns`.
- `highlight` paints matching blocks magenta.
- `max_dimension` (default 768) caps the long edge; an image costs about width × height / 750 tokens.
- `heightRange` in the reply is the lowest and highest top block drawn. `heights: true` adds every
  sampled column's top y as a packed array (`-1` nothing in range, `-2` not loaded), so a long
  survey can be analysed from the one call.
- `load: true` over more chunks than you may hold draws it a piece at a time (see
  [chunk loading](#chunk-loading)). Each piece's loading reports progress as "piece i of n" on one
  scale for the whole plan, so a box of thousands of chunks keeps the orchestrator's 120 s
  no-progress limit from ending it. Loads are paced: expect about ten chunks a second on a busy
  server, so a 3,700-chunk box takes several minutes.
- The columns are sampled in slices of about 25 ms with ticks between them, however large the plan,
  and a long one reports the rows drawn every few seconds.

`load: true` over more than 2,000 chunks (about five minutes at the default load rate) is refused
before anything is loaded, with a message pointing at the `plan_view` kind of
[`server_job_submit`](#server_job_submit), which draws any size.

The PNG is also written under `mcmcp-plans/` in the game directory, and its path returned with its
`bytes` and `sha256`. That path is on the game's machine: through the companion it is on the server.
`saveTo` (an absolute path on your machine, or a folder) has the orchestrator copy the file there; see
[files a tool writes](#files-a-tool-writes).

#### Building components

Every write below goes through [`server_apply_ops`](#server_apply_ops), so each takes `dryRun`,
`saveTarget`, `replaceTarget`, `load` and `dimension`, and leaves an undo point. Blocks are
parameters. States are set by property name, and only where the block has the property, so the tools
serve vanilla and modded blocks alike.

##### `server_build`

:material-alert: Destructive · requires `permissions.allowWorldEdits` · `origin`, `parts` required · optional `palette` and the write options

A building as a short spec instead of a generator script. The server expands it to fill and setblock
ops and writes only what differs. Coordinates are relative to `origin`, boxes are two corners
inclusive, and later parts overwrite earlier ones. `palette` maps a character to a block: `id`,
`id:meta` or `id[prop=value,...]`; a part may also name a block id directly.

| Part | Meaning |
| --- | --- |
| `{box: [x1,y1,z1,x2,y2,z2], fill, mode?}` | a fill; `mode` is `hollow`, `outline`, `keep` or `replace` |
| `{shell: box, wall, floor?, floorsEvery?, roof?, clear?}` | four walls, the inside cleared (default), a floor at the base and every N up, a roof |
| `{line: box, fill}` | a straight line; one fill along an axis, cell by cell otherwise |
| `{columns: box, every: [dx, dz], size?: [sx, sz], fill}` | piers on a grid, the box's full height |
| `{plan: ["WW.GG", ...], at?, axis?, height?}` | rows of palette characters, runs merged into fills; `.` and space leave a cell. `axis: xz` (default) is a floor plan, rows along z, extruded up `height`; `xy` and `zy` are facades, rows top down |
| `{repeat: part, step: [dx,dy,dz], count}` | a part, stepped |
| `{mirror: part, axis: x\|z, about: n}` | a part and its reflection across `x` (or `z`) = `about` |
| `{stamp: "<target>", at}` | a saved [build target](#build-targets) as a component, smallest corner at `at` |

```json
{"origin": [100, 64, 200],
 "palette": {"W": "minecraft:brick_block", "F": "minecraft:planks", "G": "minecraft:glass"},
 "parts": [{"shell": [0, 0, 0, 12, 9, 8], "wall": "W", "floor": "F", "floorsEvery": 4, "roof": "F"},
           {"repeat": {"box": [2, 2, 0, 3, 3, 0], "fill": "G"}, "step": [4, 0, 0], "count": 3}],
 "saveTarget": "house/shell"}
```

Up to 50,000 ops a call. A larger spec is a job: `server_job_submit {kind: "build", args: <the
same arguments>}` expands it once and replays it as an op job.

##### `server_build_stair`

:material-alert: Destructive · requires `permissions.allowWorldEdits` · `box`, `floors` required · optional `doors`, `width`, `axis`, `start`, `inset`, `top`, `walls`, `skipFaces`, `doorHeight`, `palette`, `keep` and the write options

Plans and builds a compliant switchback stair core inside an enclosure:

- `box` is `[x0, z0, x1, z1]`, the walls inclusive.
- `floors` are the stand y of each floor's door, bottom up; the last is the roof landing.
- `doors` is `{"y": [[x, z]...]}`, the door cells in the wall per floor.
- `width` is 3 (the minimum) or 4, and `axis` is the long axis (default the longer interior).
- `start` (`lo`/`hi`) is where the first flight leaves.
- `walls` (default true) builds the ring and the bulkhead roof. `walls: "fill"` writes ring cells
  only where the live cell is air or has no collision box, so a facade or neighbour's wall the core
  shares stays as it is. `skipFaces: ["W"]` never writes those faces of the ring (N, E, S, W are z
  min, x max, z max, x min).
- `doorHeight` (default 2) closes the cell over each door with the wall: what is there is kept, and
  an empty cell gets the palette's wall. The plan itself cuts 3-high openings, which left a hole over
  every 2-high door. `3` cuts them open as before.
- `palette` is `{floor, wall, tread, rail, sconce}`, by default `minecraft:concrete:8`,
  `minecraft:concrete:7`, `minecraft:stone_brick_stairs`, then for `rail` the first of
  `csm:railing_pipe_galvanized` / `minecraft:iron_bars` this game has, and for `sconce` the first of
  `csm:sconcehalfshellnickel` / `minecraft:torch` (a torch gets the sconce's facing; one the plan puts in
a ring cell goes one cell inside, hung on the wall, and torches are written after everything else so
none is placed before the block it hangs on). A rail that stores
  its edges (a CSM railing) gets them facing the drop, as [`server_place_railing`](#server_place_railing) would.

The rules are those of the UIA builder's stair planner, ported exactly and tested against its
fixtures: +1 steps, 3 clear over every tread and landing, landings at least the width deep, a divider
between the lanes, guards beside every drop, and a light near every landing. An uneven rise splits
shorter first, so each storey lands at its door's end: a rise of 11 is flights of 2, 3, 3, 3. A box
that cannot hold a compliant stair is refused with the fix ("core needs 2 more cells in x: two 3-wide
flights + a 1-cell divider = 7, interior is 5"). Cells holding doors, signs, panels, sconces, pulls
or standpipes are kept (`keep` changes the patterns; `[]` overwrites everything). Returns `flights`
(`[storey, start y, treads, lane]`), `auditFailures` (the plan's own audit; 0 is compliant, with
`audit` by rule otherwise), `kept` and the write's counts. A cell the plan wants as air is left when
it holds something verify counts as air (`csm:lightupair`, by the world's verify defaults), so a
rebuild never puts the lights out; `airKept`, `wallsKept` and `headersKept` count what was left. A
`dryRun` adds `byChange`, `[want, is, count]` per pair, most first, so a rebuild's diff against a
live core reads without replanning it offline.

##### `server_place_doors`

:material-alert: Destructive · requires `permissions.allowWorldEdits` · `openings` required · optional the write options

Each opening is `{x, y, z, block, facing, width, axis?, closer?, hinge?, header?}`:

- `x, y, z` is the lower cell, and `facing` (`N`/`E`/`S`/`W`) is the way you walk in.
- `width: 2` is a pair. `axis` (`x` or `z`) is its direction, default across the facing. A pair hinges
  on its outer edges: the leaf at the lower coordinate is hinged left when facing north or east.
- `hinge` (`left`/`right`) sets a single door's hinge.
- `closer` (default true) applies where the block has one.
- `header: "auto"` fills the cell over a 2-high door in a 3-high opening with the wall beside it on
  either side; a block id fills it with that block.

Each door is written lower half then upper. For CSM's doors this gives exactly the metadata the
builder verified live: lower = facing (S0 W1 N2 E3), upper = 8 + hinge right + 2 x closer. Returns
`pairs`, `singles`, `headers`, `rejected` and the write's counts.

Without `header`, the cell over a 2-high door in a 3-high opening is filled with the wall when the
wall stands on both sides of it at that height, since such a hole is plainly the wall's. `header:
"none"` leaves it.

##### `server_place_railing`

:material-alert: Destructive · requires `permissions.allowWorldEdits` · `style` required · `cells` or a box · optional `mode`, `edges`, `replace`, `dropDepth` and the write options

Places a railing whose `north`/`east`/`south`/`west` properties are the edges its guard runs along
(CSM railings and handrails). It goes at `cells` `[[x, y, z]...]`, or in a box at the cells holding a
block matching `replace` or the style itself.

- **`mode: auto`** (default) sets each edge whose neighbouring column has nothing solid in the
  `dropDepth - 1` cells below (default 4): a terrace's outside, an atrium's void. A ring corner with
  no side dropping takes both edges toward a dropping diagonal. A cell with no drop at all, a short
  step, is skipped and listed.
- **`mode: edges`** sets `edges` (`"NE"`...) everywhere.
- **`replace`** lists the guards to swap out, as id patterns (`*` matches any run), such as
  `["minecraft:glass_pane", "novablocks:thin_guardrail"]`.

Returns `placed`, `byEdges` (`{"N": 3, "NW": 1, ...}`), `replaced`, `skipped` and the write's
counts.

#### `server_run_test`

:material-alert: Destructive · `steps` required · optional `finally`, `vars`, `defs`, `hold`, `dimension`, `maxSeconds`, `stopOnFail`, `return`, `leaseToken`

A building test in one call: a script of ordinary tool calls with waits, loops, checks and report
rows, after which the world is put back. It exists because acceptance tests (ride every lift to
every landing, trip a fire panel and prove the cars recall, sound the alarms and reset) took 10 to 40
agent turns each, and the turns were the cost. Nothing about any mod is built in: the script names
the blocks, NBT keys and commands.

Each step is an object with one verb:

| Step | Does |
| --- | --- |
| `{call, args, save?, append?, restore?, optional?}` | Runs a server tool through its own handler, checks and limits. `save` keeps its structured result as a variable, under a name that may be templated (`"sent_${car.id}"`); `append` adds it to a list. `restore: true` makes it leave an undo point whatever the undo settings, undone when the script ends. `restore: [[x, y, z], {x, y, z, toX, toY, toZ}]` instead reads those cells (block, metadata, tile-entity NBT; at most 4,096) before the call and writes them back: for a `/setblock` inside `server_run_commands`, which no undo point sees. An error stops the script unless `optional`. |
| `{waitUntil: {call, args, until, every?, timeout?}, save?}` | Calls until `until` holds, every `every` seconds (default 0.5) for up to `timeout` (default 30, at most 600). Saves `{met, seconds, polls, result}`. |
| `{forEach, as?, steps}` | Runs `steps` once per item of a list, with the item as `as` (default `it`) and its index as `<as>Index`. |
| `{repeat, until?, steps}` | Runs `steps` up to `repeat` times, stopping once `until` holds; `repeatIndex` counts from 0. A retry. |
| `{if, then, else?}` | Runs one branch. |
| `{include}` | Runs `defs.<name>`, a list of steps given once at the top level; `finally` can include the same reset an aborted run needs. |
| `{set: {name: value}}` | Sets variables. |
| `{sleep}` | Waits, in seconds (templated). |
| `{mark}`, `{sleepUntil, since?}` | `mark` notes the time under a name; `sleepUntil: 40, since: "alarm"` waits until 40 s after it, or after the start. `elapsed` and `since.<name>` are always seconds, for "+40 s into the alarm" exactly. |
| `{check, label?}` | A pass or a fail in the verdict. With `stopOnFail`, a fail stops the script. |
| `{row: {column: value}}` | Adds a row to the report table. |
| `{holdItem: {player, slot, item, count?, meta?, nbt?}}` | Puts an item in a hotbar slot, for a `server_use_item_on_block` step; the slot is given back at the end, or now with `{releaseItem: {player, slot}}`. A second `holdItem` in a held slot (a stick, then a config tool) keeps the first original, given back once. `nbt` is SNBT, `{csm_tool_mode:1}`. Needs `permissions.allowWorldEdits`. |
| `{restoreNow: true}` | Undoes everything restorable so far, now. |

**Templates.** Any string can hold `${...}`. A string that is exactly one `${...}` keeps the value's
type, so `"y": "${c.y + 1}"` is a number. Expressions take paths (`c.y`, `r.positions[0][1]`,
`r.positions[*][1]` for every match), `[lists]` and `{maps}` with indexing by any value
(`${ {n: [0, 1], s: [0, -1]}[face][0] }`, or a map in `vars` as `${BACK[face][0]}`), arithmetic,
comparisons, `&& || !`, `'strings'`, and the functions `len abs floor round min max sort unique
slice concat minBy maxBy meta`. `slice` is Python's (`slice(ys, 1)`), so a rotation is
`concat(slice(ys, 1), slice(ys, 0, 1))`; `minBy(list, 'distance')` is the nearest; `meta('mod:block:3')`
is 3. `hold` boxes, `sleep` and `save` names are templated too. A `hold` box is `[x0, z0, x1, z1]`, or
`[x0, y0, z0, x1, y1, z1]` to hold a Cubic Chunks world's saved cubes from `y0` to `y1` as well.

**Result shapes.** `server_find_blocks` in a box gives `positions` as `[x, y, z, palette index]`
arrays, with the palette's `block` as `id:meta`; around a point it gives `{x, y, z, metadata,
distance}` objects. `server_get_tile_entities` gives `tileEntities[n].nbt`, projected to `keys` when
asked, with the tag as the tile entity writes it (`nbt.data.open` where a mod nests it). The verdict is
the record: keep its `table` where the knowledge base keeps its logs.

**Conditions.** `until` is a `"${...}"` string, with the polled result as `result`, or an object
with a `path` into the result and one test: `anyIn` (some value is in a list), `equals`, `where` (the
items whose fields all match, at least one), `atLeast` (a count) or `none`. Values compare loosely,
so an NBT byte `1b` equals `true`.

```json
{"waitUntil": {"call": "server_get_tile_entities",
               "args": {"x": "${cx-2}", "y": "${c.y}", "z": "${cz-2}", "toX": "${cx+2}", "toY": "${c.y+1}", "toZ": "${cz+2}"},
               "until": {"path": "tileEntities[*]", "where": {"nbt.controllerY": "${c.y}", "nbt.open": true}},
               "every": 0.3, "timeout": 6},
 "save": "doors"}
```

**Putting the world back.** However the script ends (finished, a failed check with `stopOnFail`, an
error, `maxSeconds`, or a cancel) every `restore: true` call is undone and every `holdItem` slot
given back, last first, and then the `finally` steps run. They see the run's variables, `defs` and
marks, so `finally` can `include` the same reset the steps use. A `finally` that stops early (an
error, a missing def) makes `passed` false and names why in `finallyStopped`. Only an emergency stop
prevents it, since nothing writes then; `restoreFailures` names what was left. A `restore` cell
whose chunk unloaded meanwhile is loaded to be put back. A run that stopped early, or left anything
unrestored, is also logged as a warning in the game log, since a cancelled call's result reaches
nobody.

**Checked first.** Every step's tool and argument names are checked before the first step runs, so a
misspelt argument in step nine leaves steps one to eight unapplied. A step cannot call
`server_run_test`, the job tools, `server_stop` or `server_estop`. Through the companion, each step
needs its own tool's class.

**Under a player lease.** A script's steps run as their own callers, so a player you have leased
([`server_player_lease`](#server_player_lease)) refuses them. Give the script your `leaseToken`:
every step whose tool takes one, and `holdItem`, acts under it, unless the step names its own. A step
whose tool takes no `leaseToken` is called as it would be without one.

**The verdict.** `passed`, `checksPassed`, `checksFailed`, the first 20 `failures` by label,
`stopped` with the reason when it stopped early, `calls`, `seconds`, the `table` of rows as `columns`
and `rows`, and `restored`. Default `maxSeconds` is 300. A direct call may ask for up to 540, since
the orchestrator stops waiting for any call at 600 s; up to 1,800 only in a job. Run a long test as a
`server_job_submit` `kind: "test"` job: it survives the caller disconnecting, and its status carries
the verdict.

**A batch of reads.** `return: ["a", "b"]` adds `values`, the named variables as the script saved
them. Steps that each `call` a read and `save` it, then `return` them all, bring back several reads
(blocks, tile entities, entities, players) in one call and one turn, rather than one turn each.

#### `server_job_submit`

:material-alert: Destructive · `kind`, `args` required · optional `label`, `waitForSlot`, `pace`

`pace: {minTps, aloneMinTps, ignorePlayers}` runs the job gently: it waits below a TPS of your choice,
and its writes grow and shrink with the TPS. See [Pace, per job](../guide/jobs.md#pace-per-job).

Kinds `find_blocks` and `count_blocks` take those tools' box arguments over an area of any width, usually with `load: true`: the box is cut into parts 256 × 256 blocks square on the chunk grid, each loaded, read and given back in turn, and each part's result is a page with its `region`. This is where a search too wide for one call (over 512 chunks with `load: true`) goes.

Starts a long write or read as a background job and returns its id at once. `kind` is `apply_ops`,
`set_blocks`, `get_blocks`, `relight`, `test`, `pregen`, `build`, `plan_view` or `surface`. `args` are the arguments that tool takes, of any
size: the server splits them into ordinary calls and works through them at its own pace. A `test`
job runs one [`server_run_test`](#server_run_test) script, and its status carries the `verdict`. A
`pregen` job runs [`server_pregen_chunks`](#server_pregen_chunks) over an area of any size.
A `plan_view` job draws a [`server_plan_view`](#server_plan_view) of any size as one part, at the
server's pace with no call ceiling (a plan with `load: true` of some 4,000 chunks ran past the 600 s
any one call is given); the image is written to its file, as for the tool, and the reply (`path`,
legend, heights) is kept whole as the status's `result`. A `surface` job reads a box of any width as
`server_get_blocks` `mode: "surface"` with the same arguments, in tiles, and when it ends writes one
merged surface for the whole box under `world/mcmcp-surveys/` (palette, packed indices and heights,
as one surface read returns them); the status's `result.path` names the file, with `bytes`, `origin`,
`sizeX`, `sizeZ` and `paletteEntries`. The tiles stay readable as pages. A `surface` job takes a box
(`x`, `z`, `toX`, `toZ`, and `y`, `toY` to bound its height) like `find_blocks`. To
resume one that was interrupted, submit it again: chunks already generated are skipped. See
[Background jobs](../guide/jobs.md) for how parts are split, paced and retried.

Refused during an emergency stop. Job slots are limited: four queued or running per agent, eight
per player (all of a companion player's agents together) and sixteen per server. Several agents
building through one companion used to share four, so a serial test loop died when the others held
three. A refusal names the jobs holding the slots, and its `busy` block has `retryAfterMs` and the
`holders`. With `waitForSlot` (seconds, up to 120) the call waits for a slot instead.

#### `server_job_status`

:material-eye: Read-only · `id` required · optional `page`, `wait`

`budgetWaitMs` is how long the job has waited in all for the writes-per-minute budget: pacing, not a fault. A part whose chunk hold is refused gets its budget back before it is tried again.

A job keeps at most 256 MB of pages, and finished jobs 256 MB between them: past that the job that ended longest ago gives its pages up, and its status shows `pagesDropped` in place of `pages`.

`wait: 60` holds the call until the job's state changes (it finishes, fails, is paused or cancelled)
or 60 seconds pass, at most 120. Progress alone does not end the wait. One waiting call replaces a
poll every few seconds, and every poll is a turn.

A job's `state` (`queued`, `running`, `paused`, `done`, `failed`, `cancelled` or `interrupted`),
`partsDone` of `parts`, `percent`, `elapsedMs` and `etaMs`. Also:

- `pausedBy`: `owner`, `operator` or `estop`, while it is paused.
- `totals`: every part's counts summed. `undoDropped` among them counts undo points deleted to stay
  within the undo limits while the job ran.
- `undoWarning`: present once a part's write deleted undo history (or made a point over
  `undo.maxUndoMegabytes` on its own), naming the limit and how to keep undo. The job's earliest
  parts may then not be undoable. See [`server_undo`](#server_undo).
- `refused`: the first 100 refusals, each with its `list` and, for an op, its line in the whole list.
- `lastOp`: for an op replay, the last op finished. Resume an interrupted job from `lastOp + 1`.
- `pages`: for a `get_blocks` job, how many pages there are. Pass `page` to read one; it comes back
  in `content` as `{region, result}`.

#### `server_job_list`

:material-eye: Read-only

Your jobs, or every job on the endpoint, each as `server_job_status` describes it without its lists.
`estop` is present while the server is emergency-stopped.

`calls` lists your tool calls still running on the server, each with an id (`call-N`), its tool, how
long it has run and its progress. A companion player sees only their own agents' calls; the endpoint
itself sees all. A call's temporary chunk hold in [`server_keep_loaded`](#server_keep_loaded)'s list
names it, as `server_plan_view (call-57)`, so a hold can be traced to its call.

#### `server_job_cancel`, `server_job_pause`, `server_job_resume`

:material-cog: Idempotent · `id` required

Act on the job's next step. `server_job_cancel` also takes a `call-N` id from `server_job_list`: it
asks that running call to stop at its next step, as a client's `notifications/cancelled` would, and
the call's temporary hold goes as it ends. This is for a call a client moved to the background and
then dropped, which went on loading chunks. A cancelled job keeps what it already wrote, with its undo points. A
job paused by an operator is resumed only by an operator (`/mcmcp jobs resume`). Cancel and pause also
work during an emergency stop; resume does not.

#### `server_estop`

:material-cog: Idempotent · `reason` required

Sets the [emergency stop](../guide/jobs.md#the-emergency-stop): every call that changes the world or
moves a player is refused, running calls stop at their next step, every job pauses, and connected
clients stop driving their players. Use it when something is going wrong faster than it can be
fixed. It cannot lift the stop; only an operator can, with `/mcmcp estop reset`.

#### `server_relight`

:material-cog: Idempotent · `x`, `z` required · optional `y`, `toX`, `toY`, `toZ`, `dimension`, `load`

Recomputes block light and sky light over a box, then resends its chunks to the players who have
them. Bulk writes without neighbour updates leave stale dark patches on new facades and plazas, and
these stay until something else relights them. Changes no blocks, so it leaves no undo point.

At most 4,194,304 cells a call. Relighting costs far more per cell than reading, so limit `y`
to the height that was built. It runs in short slices with ticks between them. The reply gives
`cells` checked, `lightChanged` (cells whose light level changed), `chunksResent`,
`openSkyRaised` and `millis`.

Before it relights a chunk, it sets every cell of the box's columns that sees the sky to full sky
light, from the ground to the top of the world, whatever the box's `y` range. It also corrects any
column height that disagrees with the blocks (`heightsCorrected`). Vanilla's relight trusts both.
Vanilla creates a new 16-high section with sky light 0 when the first block written into it lies
under something. A cell left reading 0 then spreads darkness, and the chunk resend carries it to
every player as sharp, chunk-aligned black patches. Every write tool now repairs the sections it
creates, and re-running the relight over an affected box repairs ones written before.

Vanilla does nothing at a cell unless everything within 16 blocks of it is loaded, so with `load`
the relight also loads one chunk round the box. Cells it still could not relight are counted in
`skippedUnloadedNeighbours`.

#### `server_find_blocks`

:material-eye: Read-only · `x`, `z` required · `block` or `blocks` · optional `y`, `toX`, `toY`, `toZ`, `radius`, `limit`, `cursor`, `load`, `near`, `dimension`

Two shapes:

- **Cube**: `x`, `y`, `z` and `radius`. Searches expanding shells outward from the centre, so
  results are nearest-first and hitting `limit` (at most 500) returns the closest matches. Radius
  bounded by `limits.maxScanRadius`. Skips unloaded chunks. Searched in slices of about 25 ms with
  ticks between them.
- **Box**: `x`, `y`, `z` to `toX`, `toY`, `toZ`, as for [`server_count_blocks`](#server_count_blocks),
  up to 4,096 chunks. Lists every match as `[x, y, z, palette index]`. The `palette` gives each
  entry's `block`, `metadata` and `count` on the page. A page holds about `limit` matches (default
  1,000, at most 5,000). While `complete` is false, pass the returned `cursor`, with the same box,
  for the next page. `load: true` searches unloaded chunks too, in a box of at most 512 chunks
  (about 360 × 360 blocks). Loads are paced, so a wider box took minutes: it is refused before
  anything loads, with `requested`, `limit` and `unit: "chunks"` in the structured result. Split it.
  A long search reports progress every few seconds.

**Near** (box mode only): `near: {blocks, radius, mode}` keeps only the matches that have
(`mode: "with"`, the default) or lack (`"without"`) one of `near.blocks` within `radius` (1 to 8),
measured as box (Chebyshev) distance, so radius 1 is the 26 touching cells. A match is never its own
neighbour. With `"with"`, each position gains a fifth element, up to three nearby blocks' `[x, y, z]`,
nearest first. The join runs on the server: neighbours outside the box or in an adjacent chunk are
read from loaded chunks, and `load: true` loads the box's chunks widened by the radius. A match that
found nothing among the loaded cells but whose neighbourhood reaches an unloaded chunk could go
either way; it is left out of `positions` and counted in `near.unresolved`, with up to 100 of them in
`near.unresolvedPositions`. `near.checked` is how many matches were tested on the page; `limit` and
`cursor` count and page the kept ones. Cost grows with the cube of the radius, per match.

`near.faces: true` counts only the cells straight along an axis, so radius 1 is the 6 cells sharing
a face rather than 26. Air is a neighbour like any other, and an empty chunk section counts as air,
but only when `near.blocks` names it (`minecraft:air`, `*:air`): a namespace or `*` never sweeps it
in. Exposed surfaces are therefore `near: {blocks: ["minecraft:air"], radius: 1, faces: true}`.
Searching *for* air itself is refused: both shapes skip it, so use
[`server_count_blocks`](#server_count_blocks) with `includeAir: true` to measure it.

```json
{"x": 100, "y": 60, "z": 200, "toX": 180, "toY": 90, "toZ": 260,
 "blocks": ["csm:*fire_alarm*"], "near": {"blocks": ["csm:*panel*"], "radius": 8, "mode": "without"}}
```

```json
{"x": -4, "y": 223, "z": -246, "toX": 94, "toY": 223, "toZ": -170, "block": "minecraft:bedrock",
 "near": {"blocks": ["minecraft:air"], "radius": 1, "faces": true}}
```

`blocks` takes several ids, namespaces ending in `:`, or patterns with `*` anywhere, e.g.
`["csm:toilet_*", "csm:urinal_*", "csm:toilet_partition_*"]`. An unregistered exact id is an error,
never an empty result and never a search for air — see [Block ids](#block-ids). A namespace or
pattern may match nothing.

#### `server_find_voids`

:material-eye: Read-only · `x`, `y`, `z`, `toX`, `toY`, `toZ` required · optional `groundRule`, `see`, `natural`, `minCells`, `maxBodies`, `classify`, `fillPlan`, `dimension`, `load`

Finds the air and liquid buried under the ground of a box: caves and pockets under terrain, as
connected bodies, largest first. It reads the box on the server and answers with the bodies, where
finding the same pockets from the client meant pulling every cell of every tile across the wire.
Set `y` below the deepest void you want found and `toY` above the highest ground.

- **Ground.** A column's ground is the top of its highest run of `groundRule` solid blocks (default
  3), looking through air, liquid and the `see` blocks, so a canopy or a pond is not ground. `see`
  (default `["@vegetation"]`) takes ids, patterns and presets as `ignore` does in
  [`server_get_blocks`](#server_get_blocks) surface mode.
- **Bodies.** Buried air, liquid and see-through cells joined face to face are one body. Each has
  `cells`, `liquidCells`, `box`, `thinnestCover` (blocks of ground over its shallowest point; 1 is
  right under the top block), `touchesOpenAir` (a cave mouth rather than a sealed pocket),
  `touchesBoxEdge` (it may go on past the box) and `touchesUnloaded`. Up to `maxBodies` (default 50,
  at most 500) are listed, those of at least `minCells`; smaller ones are only counted.
- **`classify`** adds the non-natural blocks each body touches, which is how a build's basement
  shows among the caves. Stone, dirt, grass, gravel, sand, clay, ores, ice, snow and the like are
  natural; `natural` adds more.
- **`fillPlan`** adds each listed body's cells as boxes, `[x0, y0, z0, x1, y1, z1]`, at most 256 a
  body, to fill with [`server_apply_ops`](#server_apply_ops) (dry run first, which leaves an undo
  point) or [`server_set_blocks`](#server_set_blocks). The tool itself writes nothing.
- **Size.** At most `limits.maxPackedReadCells` cells a call: search a large area in tiles of whole
  columns, and a void at a tile's edge says `touchesBoxEdge`. It never touches an unloaded chunk;
  with `load: true` the chunks are held a piece at a time.

Through the companion, it is a read tool.

#### `server_find_dark`

:material-eye: Read-only · `x`, `y`, `z` or `positions` required · optional `toX`, `toY`, `toZ`, `below`, `standable`, `limit`, `cursor`, `dimension`, `load`

Checks that a place is lit: looks at the block light of every cell of a box a person can stand in, and
lists only those under `below` (default 8, under which mobs spawn).

- **Standable** means this cell and the one above are open and the one below is not. A torch, a sign
  or a carpet does not make a cell closed; water does. `standable: false` looks at every cell that is
  not a full opaque block instead, floating air included.
- **Block light only.** Sky light goes at night, so a cell under the limit counts as dark however
  bright its day is. `skyLight` is shown beside it, and `darkButSkyLit` counts the dark cells the sun
  lights.
- **`positions`** looks at exact cells instead of a box, `[[x, y, z], ...]`, up to 10,000. Those a
  person cannot stand in are counted in `notStandable`.
- The reply has `cellsChecked`, `darkCells`, `lowest` (the darkest cell), `histogram` (how many cells
  have each block light, 0 to 15) and `dark`, up to `limit` (default 200) rows of x, y, z, block
  light and sky light. With more, `next` is the `cursor` to continue from.
- **`unsettledChunks`** lists chunks where a dark cell on a chunk border has less light than the cell
  across it gives: the light stored there is stale, not the place unlit. Run
  [`server_relight`](#server_relight) with `load: true` over them before adding lamps.
- At most 4,194,304 cells a call. Unloaded chunks are counted in `unloadedCells`, never loaded, unless
  `load: true`, which holds them a piece at a time.

```json
{"below": 8, "cellsChecked": 4329, "darkCells": 2, "lowest": {"blockLight": 5, "at": [812, 71, -340]},
 "histogram": [0, 0, 0, 0, 0, 1, 0, 1, 12, 40, 310, 505, 900, 1210, 1350, 0],
 "dark": {"columns": ["x", "y", "z", "blockLight", "skyLight"],
          "rows": [[812, 71, -340, 5, 0], [813, 71, -340, 7, 0]]}, "chunks": {...}}
```

#### `server_nearby_entities`

:material-eye: Read-only · `x`, `y`, `z` required · optional `radius`, `dimension`, `type`

Entities within a radius (default 16, up to 128), with distances. Filter by namespaced type. Entity
searches are not bound by `maxScanRadius`; a radius past 128 is cut to it and the reply carries
`radiusRequested`.

#### `server_chisel_block`

:material-alert: Destructive · requires `permissions.allowWorldEdits` and Chisels & Bits · `x`, `y`, `z` or `blocks` · optional `palette`, `start`, `layers`, `boxes`, `faces`, `dimension`, `dry_run`, `load`

Sets the bits of Chisels & Bits blocks on the server: no client, no command block, nobody moved. It
takes the same `palette`, `start`, `layers`, `boxes` and `faces` as
[`client_chisel_block`](#client_chisel_block), builds the same tag with the same code, writes the
block and its tile-entity data directly, and reads each block back: `verified: true` means every bit
is what was asked for.

`blocks: [{x, y, z, start, layers, boxes, faces}]` chisels up to 256 at once, each with its own grids
and the call's `palette`, under one undo point. The reply counts `written` and `verified` and lists
the blocks that had a `problem`; signage over a district is one call per street, not one client trip
per sign. Neighbours are told of each block only once its bits are in. MCMCP names no C&B class; in a
game without C&B the tool says so.

#### `server_remove_entities`

:material-alert: Destructive · requires `permissions.allowWorldEdits` · `types`, `x`, `y`, `z` required · optional `toX`, `toY`, `toZ`, `dimension`, `includeNamed`, `dryRun`, `load`

Removes every entity of the given types in a block box: the villagers a test summoned, the items a
removed bed dropped. `types` takes ids (`minecraft:villager`; a bare name is vanilla's, and `item`
is a dropped item), namespaces ending in `:`, or patterns with `*`; `*` alone is every type.

- **Players are never removed.** Named entities are kept unless `includeNamed: true`, and counted
  in `keptNamed`, so a wide box does not take somebody's pet.
- **Removed outright**, with no death and no drops. On a server nobody is near, vanilla has stopped
  ticking entities (see [`server_world_info`](#server_world_info)), and a killed entity is only
  taken out of the world by the entity tick that is not running: `/kill` and selectors found
  nothing, and a villager at 0 health stayed. This works regardless.
- `dryRun: true` reports `wouldRemove` and removes nothing. The reply counts `byType` and lists the
  first 20 positions. At most 1,024 chunks and 10,000 entities a call. Not undoable.
- `load: true` loads the box's unloaded chunks for the call.

#### `server_get_entity_nbt`

:material-eye: Read-only · `uuid`, or `x`, `y`, `z` required · optional `radius`, `type`, `dimension`, `keys`, `maxChars`, `summary`, `load`

Reads an entity's server-side NBT with no player near. Mod entities keep their state here: an
Immersive Vehicles (MTS) vehicle's parts and fuel are in its NBT. Read it to see the layout before
writing with [`server_set_entity_nbt`](#server_set_entity_nbt).

- **Picking the entity.** `uuid` (as [`server_nearby_entities`](#server_nearby_entities) lists it)
  finds a loaded entity in `dimension`, or in any dimension when that is left out. Or `x`, `y`, `z`
  picks the nearest entity within `radius` (default 4, up to 128), of `type` when given (an id, a
  bare vanilla name, a namespace ending in `:`, or a pattern with `*`). The reply's `matched` counts
  the candidates and `others` lists up to five more, so a guess is visible as one. Players are never
  picked: use [`server_player_state`](#server_player_state). `load: true` loads the search box's
  chunks; an entity in an unloaded chunk is not found by UUID.
- Returns `nbt`, with `keys`, `maxChars` (default 8,192, up to 65,536) and `summary` working as in
  [`server_get_tile_entities`](#server_get_tile_entities).

```json
{"entity": {"uuid": "…", "type": "minecraft:villager", ..., "distance": 0.5}, "matched": 2,
 "others": [...], "nbt": {"Invulnerable": 0}, "chunks": {...}}
```

#### `server_set_entity_nbt`

:material-alert: Destructive · requires `permissions.allowWorldEdits` · `nbt`, and `uuid` or `x`, `y`, `z` required · optional `radius`, `type`, `dimension`, `resync`, `maxChars`, `load`

Merges NBT into an entity's server-side NBT, as `/entitydata` does but with no player near and no
command-length limit. The entity is picked exactly as
[`server_get_entity_nbt`](#server_get_entity_nbt) picks it; read it there first to see the layout.

- **The merge.** `nbt` (an SNBT string, or a JSON object) is merged into what the entity writes,
  then read back into the entity. Nested compounds merge; a list or any other value is replaced
  whole. UUID and position stay unless the patch names `Pos`, `Motion` or `Rotation`. `UUIDMost`,
  `UUIDLeast` and `Dimension` are refused: the world finds an entity by them, and changing either
  under a live entity loses it rather than moving it.
- **The reply is read back from the entity**, not echoed from the patch. `changes` gives each
  top-level key that differs, `{before, after}` (a value over `maxChars` comes back as a summary).
  `notKept` names patch keys the entity read back differently: it clamped, normalised or ignored
  them. `restore` is SNBT that writes the changed keys back; keys the write `added` cannot be
  removed by a merge. Not undoable.
- `resync` (default true) sends the entity afresh to players who can see it, since some mod state is
  sent to clients only when an entity appears.

```json
{"entity": {"uuid": "…", "type": "minecraft:villager", ...}, "matched": 1,
 "changed": 1, "changes": {"Invulnerable": {"before": 0, "after": 1}},
 "restore": "{Invulnerable:0b}", "resynced": true, "chunks": {...}}
```

#### `server_world_info`

:material-eye: Read-only · no arguments

Server identity, mean tick time, derived TPS, and per-dimension time, weather, difficulty, loaded
chunk count, entity count and spawn point.

Each dimension also says `entitiesTicking`, and `idleTicks` while it is empty. Vanilla stops ticking
every entity and tile entity in a dimension that has had no player and no forced chunk for 300
ticks (15 seconds), and nothing else shows it: TPS stays at 20, world time advances, reads find the
chunks loaded and `/blockdata` succeeds. A machine tested on a server nobody has joined does nothing,
and looks broken. A forced chunk keeps the dimension ticking, so
[`server_keep_loaded`](#server_keep_loaded) over the area under test is the fix. A dimension that has
stopped adds a line to `warnings`.

`entitiesTicking` is observed, not inferred from that rule. A few times a second MCMCP notes some
entities vanilla would tick, players first, and vanilla's idle count, then looks again after the
world's tick. A mod that cancels the entity update (a pauser, lag limiter or tick skipper) moves
neither, and the rule alone would have said `true` for a world where nothing ticked. When it is
`false`, `entitiesTickingReason` says which: `idleCutoff` for vanilla's rule, `suppressed` for
another mod. A forced chunk does not help with the second.

Worth checking before an expensive scan: ticks are 50 ms apart, so a mean above 50 ms means the
server is already behind. MCMCP's own work runs within a budget each tick, taking turns between
callers ([`health.mcmcpTickBudgetMs`](configuration.md#mcmcptickbudgetms)), so a slow server
slows every call.

### Performance

The ladder for a slow tick: [`server_tick_stats`](#server_tick_stats) says whether there is a
problem, [`server_profile_ticking`](#server_profile_ticking) names the block,
[`server_profile_sections`](#server_profile_sections) names the phase, and
[`game_cpu_sample`](#game_cpu_sample) names the method. None of them uses ASM or a mixin — they
read hooks Forge and vanilla already have.

#### `server_tick_stats`

:material-eye: Read-only · no arguments

TPS and tick duration over the last 5 seconds, 1 minute and 5 minutes: mean, min, median, p95, p99
and max in milliseconds, plus `ticksOver50Ms` — and, when that is not zero, `ofThoseDuringGc`: how
many of the slow ticks were under way during a garbage collection. "Seven slow ticks" is a block to
go hunting for; "seven slow ticks, six of them during a collection" is a heap setting. It is a
coincidence in time, reported because it is very probably the explanation, not because it must be.
A window is omitted when the server has not been up
long enough for it to differ from the one before it. `dimensions` splits the last 100 ticks by
dimension — mean and worst — which is the only thing that says *which world* a slow tick belongs to
without running a profile. Each also says `entitiesTicking` (see
[`server_world_info`](#server_world_info)): a healthy tick in a dimension that has stopped ticking
its machines is fast because it does nothing.

```json
{"last5s": {"samples": 100, "meanMs": 5.4, "minMs": 3.98, "medianMs": 4.9, "p95Ms": 9.1,
            "p99Ms": 31.6, "maxMs": 74.4, "tps": 20.0, "ticksOver50Ms": 1},
 "dimensions": [{"dim": 0, "meanMs": 4.9, "maxMs": 71.2}, {"dim": -1, "meanMs": 0.3, "maxMs": 1.1}]}
```

`server_world_info` reports only a mean over 100 ticks, which cannot tell a server that is uniformly
slow from one that hitches once a minute. A high mean is steady load; a low median with a high max
is a hitch. Measure before and after a change to see what it cost.

`lastHitch` is the latest tick over half a second in the last five minutes: `ms`, `secondsAgo`,
`cause` (`autosave`, `chunkLoading` or `unknown`), `saveMs`, `chunkLoads` and `pendingTileEntities`
(those that arrived while tile entities were ticking), with the one before it as `before`.
`tileEntities` counts the loaded tile entities of each dimension.

On a server with the [companion](../guide/companion.md) on, a `companion` block lists each connected
player's call slots: `runningCalls`, `waitingCalls` and `callSlots`, with who holds a slot and who
waits for one (`caller`, `tool`, `runningSeconds` or `waitingSeconds`, and `priority` when it is not
normal). A companion caller sees their own player's; the endpoint itself sees every player's.

#### `server_profile_ticking`

:material-eye: Read-only

| Argument | Type | Notes |
| --- | --- | --- |
| `duration_seconds` | integer 1–30 | Default 5, which already fills the per-object history. |
| `top` | integer 1–50 | Default 15. Rows per list. |
| `dimension` | integer | Only this dimension. Default: all loaded. |

Times every ticking tile entity and entity and reports the most expensive. **This is the tool that
names the block behind a slow tick.** Costs are microseconds per tick; the whole tick has 50,000.

```json
{"tileEntities": {
   "tracked": 74, "totalMicrosPerTick": 44.3,
   "costliest": [{"block": "minecraft:hopper", "pos": {"x": -212, "y": 75, "z": 196}, "dim": 0,
                  "meanMicros": 5.5, "maxMicros": 37.8}],
   "byType": [{"block": "minecraft:hopper", "class": "net.minecraft.tileentity.TileEntityHopper",
               "count": 36, "totalMicros": 25.4, "worstMicros": 5.5}]},
 "entities": {"tracked": 334, "totalMicrosPerTick": 1528.9, "costliest": [], "byType": []},
 "chunks": [{"dim": 0, "chunkX": -13, "chunkZ": 12, "totalMicros": 35.4,
             "tileEntities": 35, "entities": 4}],
 "ticksObserved": 101, "meanTickMs": 3.0}
```

`costliest` answers "which one"; `byType` answers "which kind" — forty cheap blocks of one type
outweigh one expensive one, and only `byType` shows it; `chunks` answers "where".

It uses the hooks Forge put in `World.updateEntities` for `/forge track`, so it needs no bytecode
changes — and it resets any `/forge track` in progress. Means are taken over the updates that
actually happened; Forge's own average divides by a fixed 99 and under-reports anything that ticked
for less than five seconds.

**In singleplayer** the tracker is shared: it is one object in Forge, and the client's world calls it
from the client thread while the integrated server calls it from its own. It is not thread-safe, and
the two at once crashed the client ("Ticking block entity", an NPE in `TimeTracker.trackEnd`). While
the window is open, the server's world ticks and the client's tick take turns, so only one is ever
inside it. The client runs a little slower for those seconds; a dedicated server is not affected.

!!! note "What it cannot see"

    Only `update()` is timed. Work a block does anywhere else — neighbour updates, scheduled and
    random ticks, event handlers, packet handling — is not attributed here. If the tick is slow and
    this report does not add up to it, [`server_profile_sections`](#server_profile_sections) shows
    which phase holds the rest, and [`game_cpu_sample`](#game_cpu_sample) finds it by method.
    Players are not tracked, and a passenger's cost is charged to its vehicle.

#### `server_census`

:material-eye: Read-only

| Argument | Type | Notes |
| --- | --- | --- |
| `top` | integer 1–50 | Default 10. Rows per list. |
| `dimension` | integer | Only this dimension. Default: all loaded. |

Counts what is loaded, per dimension: entities by type, tile entities by block with how many of them
tick, and the most crowded chunks with what fills them.

```json
{"dimensions": [{"dim": 0, "loadedChunks": 625,
  "entities": {"total": 334, "byType": [{"entity": "minecraft:sheep", "count": 148}]},
  "tileEntities": {"total": 74, "ticking": 67,
                   "byType": [{"block": "minecraft:hopper", "count": 36, "ticking": 36}]},
  "crowdedChunks": [{"chunkX": -13, "chunkZ": 12, "entities": 4, "tileEntities": 35,
                     "mostly": "minecraft:hopper x35"}]}]}
```

[`server_profile_ticking`](#server_profile_ticking) ranks objects by what each one costs, and the
commonest cause of a slow tick is not on that list: nothing is expensive, there are simply four
thousand of it. This is also the quick check that a farm or a test build has not leaked entities.

#### `server_profile_sections`

:material-eye: Read-only

| Argument | Type | Notes |
| --- | --- | --- |
| `duration_seconds` | integer 1–30 | Default 5. |
| `min_percent` | number 0.1–50 | Default 1. Hide sections below this share of the tick. |
| `max_depth` | integer 1–12 | Default 8. |

Runs the vanilla section profiler — what `/debug start` records — and returns the tick by phase as
an indented text tree: share of the tick, and approximate milliseconds per tick.

```text
# percent of tick, ~ms per tick (mean tick 5.4 ms)
levels 98.2% 5.3ms
 world 98.0% 5.29ms
  tick 96.3% 5.2ms
   entities 64.2% 3.46ms
   tickBlocks 28.6% 1.55ms
    pollingChunks 28.5% 1.54ms
     tickBlocks 21.2% 1.14ms
      randomTick 10.3% 0.56ms
```

The server profiler's section stacks are guarded from server start, whether or not the endpoint is
on and whoever turns profiling on (this tool, `/debug`, spark): an `endSection` that closes a section
never opened, which used to crash the server, is ignored, and so is any profiler call from a thread
other than the server's (an asynchronous world editor). A `NOTE` line above the tree counts either,
since the sections around them may be misattributed.

This is where scheduled and random block ticks show up (`tickPending`, `tickBlocks`), and block
entities are broken down by registry key under `blockEntities`. `unspecified` is time spent in a
section but in none of its sub-sections. The profiler reports shares only; the milliseconds are the
share multiplied by the measured mean tick. If `/debug` was already recording, it is left running.

### Building

#### `server_save_world`

:material-cog: Idempotent · optional `players`

Flushes every loaded dimension to disk, the same call `/save-all` makes.

Worth having as a tool because an **integrated** server has no `/save-all` — that command is
registered by the dedicated server only — and its autosave interval is long enough that a session
can end with changes a tool already reported as applied still not on disk. The workaround that does
force a save, leaving the world, also unloads it and leaves a client wedged at the main menu.

Saves non-silently, so the familiar `Saving chunks for level ...` line still reaches the log; that
is the only externally visible confirmation the save happened. `players` (default true) also writes
player data. Saving blocks the server thread for its duration, which is noticeable on a large world.

#### `server_set_block`

:material-alert: Destructive · requires `permissions.allowWorldEdits`

One block. `block`, `x`, `y`, `z` required; optional `metadata`, `nbt`, `drops`, `dimension`. Returns the
previous and current state. A block in an unloaded chunk is an error and nothing is written. Hold
the area first, or use `server_set_blocks` with `load: true`. `nbt` is merged into the tile entity after placing, as for
`server_set_blocks`, and the result says whether it was `applied`, `unchanged` or found
`no_tile_entity`.

#### `server_set_blocks`

:material-alert: Destructive · requires `permissions.allowWorldEdits`

| Argument | Type | Notes |
| --- | --- | --- |
| `mode` | `fill` \| `list` | Inferred from whether `blocks` is present. |
| `block`, `metadata` | string, integer | Fill mode. |
| `x`,`y`,`z`,`toX`,`toY`,`toZ` | integer | Fill mode region. |
| `nbt` | string \| object | Fill mode: tile-entity data merged into every block filled. |
| `blocks` | array | List mode: `{x, y, z, block, metadata, upper, nbt}` objects. Leave `block` out, with `nbt`, to merge the NBT into the block already there. `upper` is a two-part block's second-half metadata (see below). |
| `replaceOnly` | string | Only write where the existing block matches this id. |
| `dimension` | integer | Default 0. |
| `load` | boolean | Default false. Load the chunks the write touches, and release them afterwards. |
| `pairTwoPart` | boolean | Default true. False writes every cell as given, deriving no second half. |
| `holdPhysics` | boolean | Palette mode. Default false. Keeps sand, gravel and fluids still until the call ends; see [holding physics](#holding-physics). |
| `drops` | string | `"discard"` (default) or `"keep"`: what an overwritten block drops. See **Drops** below. |

Fill a cuboid, or apply an explicit list. The intended shape of a build is: fill the bulk volumes
first, then one list call for the detail.

`replaceOnly: "minecraft:air"` builds without destroying anything already there.

**Counts always add up.** Every cell lands in exactly one count, so they sum to `attempted`:

| Count | Meaning |
| --- | --- |
| `written` | The block or its tile-entity data changed. |
| `unchanged` | It already held exactly that. |
| `skipped` | Excluded by `replaceOnly`. |
| `unloaded` | In a chunk that is not loaded. |
| `refused` | The world would not take it. `refusedAt` lists the first 20 with a `reason`, e.g. a metadata value the block has no state for. |
| `pairs.byPartner` | The upper half of a door whose lower half, in the same write, wrote it. |

Palette mode reports the same `attempted`, `written`, `unchanged` and `refused`, plus `conflicts`
and `skippedTileEntity`.

**Unloaded chunks.** Cells in chunks that aren't loaded are **not** written. They're counted as
`unloaded`, and the `chunks` block lists those chunks. Writing used to load such a chunk, or
generate one that never existed, which on a live server is a lag spike and unwanted terrain. Pass
`load: true`, or hold the area with [`server_keep_loaded`](#server_keep_loaded).

**Tile-entity data.** `nbt` on a placement (or on a fill) is merged into the tile entity after the
block is placed, exactly as `/blockdata` merges: name only the fields you care about. Give it as an
SNBT string (`'{CustomName:"Panel A",Mode:2b}'`) or a JSON object; JSON has one kind of number, so
use the SNBT string when a field must be a byte, short, long or float. SNBT has no `\n` escape — a
line break inside a string is a literal line feed. To edit a tile entity without restating its block,
give a list placement `nbt` and no `block`: the block and metadata already there are kept. The
response's `nbt` object counts `applied`,
`unchanged` and `noTileEntity`, with the first few positions that had none. Read it back with
`server_get_block` `nbt: true`.

**Request size.** One request is at most 4 MB, the limit of both the HTTP endpoint and the
orchestrator link. A list entry is about 65–75 bytes, so list mode fits about 50,000 placements a
call; palette mode packs a cell into a few bytes. A larger call is refused as a tool error that says
so, and nothing is written.

**Size.** `limits.maxBlockVolume` bounds one game-thread task, because that is how long one task
holds the tick loop. A larger region or list is written in batches of that size, one task after
another with ticks between, up to 32 batches per call — so clearing a scene is one call rather than
one per layer.

**Time.** A task is also cut by the clock. A write that is done within 100 ms lands in one tick. A
slower one goes on 25 ms at a time with ticks between, so it never freezes the server; the game's own
light update can take milliseconds a block under a wide roof. Neighbour updates wait until the whole
batch is in, however many tasks it took. Fluids and sand can move between tasks:
[`holdPhysics`](#holding-physics) stops that. `batches` in the response is the number of tasks.

**Two-part blocks.** Doors, tall plants (`minecraft:double_plant`) and beds are written whole, in
every mode. Written one cell at a time, a door's lower half sees no upper half and drops as an item.
So both halves are set with no neighbour updates, and neighbours are notified once both are in
place.

- Give the lower half (a bed's foot) and the other half is placed with it. In list mode, `upper`
  sets the second half's metadata, e.g. `8 + hinge` for a door. Otherwise it is derived: a door's
  upper half with the hinge on the left, a plant's top, a bed's head.
- If the write also lists the upper half in the cell above, that state is used, and the upper
  entry is counted under `pairs.byPartner` rather than written twice.
- A different door already in either cell is replaced, and its other half is removed, so no orphan
  half is left behind.
- The response's `pairs` object counts `byPartner`, `partnersAdded` (second halves the write did not
  list) and `oldHalvesCleared`. Any type with a `half` property of `lower`/`upper` stored in its
  metadata counts as a two-part block, which includes mods' doors built on `BlockDoor`. A `half` that
  is only drawn, such as the lacing of CSM's 2x2 crane mast, does not. A boolean `upper` or `top` stored
  in its metadata counts only with a second sign that it is a half: the half with it set drops
  nothing while the half with it clear drops an item, as CSM's closets, coolers and vending machines
  and LBE's cabinets do, or the block is named in
  [`writes.pairedBlocks`](configuration.md#pairedblocks). The half with it clear is the lower one. A
  flag with neither sign, such as a CSM cable tray's `top` (a tray hung high in its one cell), is
  written as given, and the block is named under `pairs.suspected`, with `pairs.suspectedCells`
  counting its cells in the write. A boolean of that name worked out from neighbours, such as a
  pipe's connection, is never stored and does not count. Blocks named in
  [`writes.notPairedBlocks`](configuration.md#notpairedblocks) (by default LBE's one-cell tables, which
  share the cabinets' class, flag and drops) never count.
- `pairs.derivedAt` names, by position, up to 32 second halves the write made up rather than was
  given. `pairTwoPart: false` turns pairing off for the call (in every mode, and in
  `server_apply_ops`): every cell is written exactly as given, and nothing is derived.
- A first half given alone keeps the second half already standing in the world when it belongs to it,
  with the hinge only that half stores. So a door whose halves came in two calls is not changed.
- `pairs.loneSecondHalves` counts second halves written with no first half in the call or the world,
  and `loneAt` names up to 32. Write their first halves next, or they are half a door.
- In palette mode, a two-part cell's `expectPalette` entry is checked against the world as the call
  found it. The lower half's write replaces the upper before the upper's own turn, and swapping a
  cooler's lower half would otherwise find its old upper gone and report a conflict.

**Light beside unloaded chunks.** The game updates the light round a block only when every chunk within
16 blocks of it is loaded, so a lamp near the edge of what is loaded used to light nothing beyond it,
or nothing at all, until something relit it. Any write that changes light there now finishes the job
itself: with `load: true` it loads those chunks, a few at a time, spreads the light and gives them back.
Without it, it says so. Either way the result has a `light` block: `settled` (cells whose light was
finished), or `cutAtUnloaded` with the `chunks` to run [`server_relight`](#server_relight) over with
`load: true`. The block is left out when there was nothing to finish.

**Neighbour updates.** Every mode notifies the neighbours of each changed cell, as `/setblock`
does, unless `neighbourUpdates: false`. They are told of the block that was there, as a player's
placement tells them, and of the block now there, as `/setblock` tells them, because some mods'
machines react only to one of the two: a redstone block written beside an elevator controller
powers it.

In list and palette mode the updates are held until each game-thread slice of the write is
complete, so a block several cells big is whole before any of its cells hears of a neighbour. Such
blocks check their other cells when a neighbour changes and remove themselves when one is missing:
CSM's 2×2 beds, LBE's casino cabinets. Written cell by cell with updates sent at once, a king bed
lost its head and a cabinet its top, each reported as written. Every cell is then read back:
`notKept` and `notKeptAt` list cells the world did not keep. A block that checks its support the
moment it is placed, as a torch does, gets no help from this and is reported the same way.

**Drops.** Overwriting a cell runs the old block's own break code, with neighbour updates or
without, and many blocks drop an item from there: a chest its contents, a door or a CSM bed itself.
A write is not a player breaking a block, so in every mode, and in `server_set_block`, those items
and experience orbs are cancelled as they spawn within a couple of cells of the cell being written
or of a neighbour being told of it. `itemsDropped` counts them and `drops` says `"discarded"`. Pass
`drops: "keep"` to leave them in the world (`drops: "kept"`). An item that spawns a tick later is not
caught; palette mode counts those too (`"discarded N, M left in the world"`). `server_apply_ops`
and `server_undo` discard drops the same way, without counting them.

**Undo.** Each call records what every block it changed was before, and names the record in
`undoPoint`; `server_undo` puts it back. See below.

**Palette mode.** `mode: "palette"` writes at district scale: up to `limits.maxWriteCells`
(1,048,576) cells a call, applied in game-thread batches, with one result.

| Argument | Notes |
| --- | --- |
| `palette` | Blocks the cells refer to by index: `"mod:block"`, `"mod:block:meta"`, `"mod:block meta"`, or `{block, metadata, nbt}` to set tile-entity data on every cell using that entry (one entry per distinct NBT). `"mcmcp:skip"` writes nothing. |
| `origin` | `{x, y, z}` the cells are relative to. Default 0, 0, 0. |
| `cells` | Flat numbers: `dx, dy, dz, paletteIndex` per cell, or five per cell with `expectPalette`. |
| `indices`, `sizeX`, `sizeY`, `sizeZ` | A dense box instead of `cells`: indices packed exactly as `server_get_blocks` `encoding: "packed"` returns them. A packed read can be written back elsewhere as it is, except palette entries marked `nonRoundTrip`: give those their `writeMeta`, or the block turns. |
| `expect` | Write a cell only if it holds this block now. `"mod:block"` matches any metadata. |
| `expectPalette` | Per-cell expectations: the fifth number of each cell indexes it, and `-1` means none. |
| `onConflict` | `skip` (default) writes the rest; `abort` writes nothing if any cell conflicts. |
| `skipIfTileEntity` | Leave cells holding a tile entity (signal heads, controllers, chests). |
| `neighbourUpdates` | Default true. `false` still updates clients and lighting but notifies no neighbour. Use it for removing wire or track networks without each removal recalculating them. |
| `holdPhysics` | Default false. Keeps gravity blocks and fluids still until the call ends. See below. |

The result counts `applied`, `unchanged`, `conflicts`, `skippedTileEntity`, `unloaded` and `failed`.
`conflictList` holds the first 50 conflicts as `{pos, expected, actual}`, so a generator can see
exactly which cells a person changed since it last read them, and leave them alone.
Writes per caller (each agent, companion player or job) are limited to `limits.writeCellsPerMinutePerCaller` (1,000,000) a minute. Past
that, the result is a `busy` error with `retryAfterMs`. A [job](#server_job_submit) is not refused:
its part waits for the budget, and its status `message` says so.

##### Holding physics

A large write runs in game-thread batches with world ticks between them, and sand, gravel and
fluids move on those ticks. In an excavation written air first and bottom up, sand above a cell just
dug fell before the slab over it was written, and a spring flowed through a wall cell still waiting
in a later batch. `holdPhysics: true` (palette mode, and `server_apply_ops`) stops that for the
length of the call.

Sand falls and a fluid flows only on a scheduled block tick, which the write schedules and a later
world tick runs. At the end of every batch that changed a cell at or next to a gravity block or
fluid, the call takes the pending ticks of gravity blocks (anything built on `BlockFalling`: sand,
gravel, concrete powder, anvils) and fluids (vanilla and Forge fluids) in the write's box and one
cell around it out of the world's queue, and keeps them. Other ticks in the box are put straight
back. A batch that changed nothing of the kind cannot have scheduled such a tick, and skips the
lookup, which walks every pending tick in the dimension. Nothing global is changed. When the call ends, every
held tick goes back with what was left of its delay, so whatever is still unsupported or open
moves from the next tick on. A cell written in a later call does not hold anything up: the hold
lasts one call, so order a large write so that each call ends supported.

The result has a `physics` object:

| Field | Meaning |
| --- | --- |
| `ticksHeld`, `ticksRestored` | Ticks taken out, and put back. A tick in a chunk unloaded by then is not put back. |
| `gravityUnsupported` | Gravity blocks among or next to the changed cells with nothing under them that holds them (air, water, lava or fire). |
| `fluidsExposed` | Fluid cells among or next to the changed cells with air, or something a fluid washes away, below or beside them. |
| `sample` | Up to 10 of those, as `[x, y, z, block]`. |
| `woken` | Cells counted above that had no held tick and were given one, as the write's neighbour updates would have. |

With `neighbourUpdates: false` (the default in `server_apply_ops`), cells that would move but had no
tick held are only reported: a write without neighbour updates never sets them moving either.

!!! warning "Direct writes bypass hooks"

    These do not fire block-place events. Claim protection, machinery callbacks and other mods'
    hooks do not run. On a world with protection mods, build through commands or player actions
    instead.

#### `server_copy_structure`

:material-alert: Destructive · requires `permissions.allowWorldEdits` · `x`, `y`, `z`, `toX`, `toY`, `toZ`, `to` required · optional `rotate`, `dimension`, `skipAir`, `tileEntities`, `expect`, `dryRun`, `neighbourUpdates`, `load`

| Argument | Notes |
| --- | --- |
| `x`, `y`, `z`, `toX`, `toY`, `toZ` | The source box, corners inclusive. |
| `to` | `[x, y, z]`: where the copy's **minimum corner** goes. |
| `rotate` | Degrees clockwise seen from above: `0` (default), `90`, `180`, `270`. At 90, north-facing becomes east-facing. |
| `skipAir` | Leave the destination as it is where the source is air. Default `false`: an exact copy, air included. |
| `tileEntities` | Copy tile-entity data. Default `true`. |
| `expect` | `"air"` writes nothing if a destination cell that would change already holds a block; the error lists a sample under `occupied`. Default `"any"`. |
| `dryRun` | Read, turn and diff, write nothing: the counts and a `sample` of changes. |

Copies a box of the world to another place, turned by quarter turns, without the cells leaving the
server. The copy fills `destination`, whose x and z sizes are the source's swapped at 90 and 270. The
whole source is read before anything is written, so the two boxes may overlap. From there it is
[`server_apply_ops`](#server_apply_ops)' own write: only cells that differ are written, two-part
blocks (doors, beds, tall furniture) land whole, drops are discarded, and the call leaves an undo
point. One call copies up to 4 × `limits.maxWriteCells` cells.

**How a state is turned.** The game's own `withRotation` first, which every vanilla block and many
mod blocks implement. A state it leaves unchanged is then turned by its property names and values as
the blockstate file spells them: a compass word in a value turns (`east` to `south`, `north_south`
to `east_west`, `ascending_north` to `ascending_east`), `x` and `z` change places on an odd turn
(`axis`, `up_x`, `lines_z`), a 16-step `rotation` moves four steps a quarter turn, and four
properties named `north`, `east`, `south` and `west` hand their values round (a railing's edges, a
fence's arms). `turned` counts the cells whose state changed.

**Tile entities.** Each one's saved data is set on the tile entity at its new place, and then its
own `rotate` hook is called, as a structure block's placement does. Block positions *inside* that
data are moved with the copy when they point into the source box, whatever key they are under: three
whole numbers named alike but for a final `x`, `y`, `z` (`x/y/z` in a nested tag, `linkX/linkY/linkZ`,
an `x` and `z` pair with no `y`), an int array of three, or a packed position. So a copied thermostat
runs the copied rooftop unit, not the original's. `nbt.moved` counts them by key shape. A position
that points *outside* the box is left as it was and counted under `nbt.outside`: the copy still
refers to the original's. An outside position is counted by its key, `"lp[3]: 15"` for an int array or
a list of three ints named `lp`, so a copied fire-alarm station still linked to another building's
panel shows in a dry run. A position whose y is outside the world (0-255 in vanilla) is not one (a mod's "not linked"
sentinel such as `[0, -500, 0]`): it is neither moved nor counted.

**What is not turned, and how the reply says so.**

- `unturned`: block ids whose state names a direction that has no value for where the turn points it
  (a block that can only face north or south, turned a quarter), with a count, and `unturnedAt`, the
  first twenty places they landed. They are copied facing as they did.
- `nbt.directionKeys`: tile entities that keep a `facing`, `rotation`, `dir` or the like in their
  data. Nothing here can turn that unless the mod's `rotate` hook does.
- `chiselledNotTurned`: Chisels & Bits blocks, whose shape is in their data.
- A direction that is part of a block's **id** or metadata variant (painted road markings) is not
  seen at all.
- `entitiesNotCopied`: item frames, paintings, armour stands and anything else that is an entity,
  not a block.

Undo restores the destination's blocks and their data as they were, including a cell whose block was
already right and only took new tile-entity data.

```json
{"name": "server_copy_structure", "arguments": {
  "x": -808, "y": 77, "z": -7001, "toX": -784, "toY": 84, "toZ": -6971,
  "to": [-900, 77, -7100], "rotate": 270, "expect": "air", "load": true}}
```

#### `server_undo`

:material-alert: Destructive · `op`, optional `id`, `force`, `limit`, `by`, `since`, `x`/`z`/`toX`/`toZ`

A write that is cancelled or times out part way still leaves an undo point for what it had written,
and the error reply names it: `undoPoint`, `partial` (`written`, and `of` and `lastIndex` for a batched write: how many cells, uses or blocks were asked for and the last one certainly done), and `timedOut` or `failed`, beside the
`busy` block, so one `server_undo` puts a half-written batch back. (A cancelled call's reply is a
protocol error and carries none of this; its undo point is in the server log.) A restore skips cells whose chunks unloaded while it ran and counts them in `unloaded`, with `unloadedNote` saying how to finish.

Lists the undo points block writes left, or puts one back.

Each `server_set_blocks` call records what every block it changed was before: the block and its
tile-entity data. `server_set_block` records one too, but only when `undo.recordSingleBlockWrites`
is on. The record is made as each block changes, for only the blocks that change, so there is no
extra pass over the region. It is kept in the world's `mcmcp-undo` folder, with a top-down map of
the area before and after. Each point names its writer in `by`: the companion player, or the agent
connection that called. Each writer keeps its newest `undo.maxUndoPoints` points, so several agents
building at once do not push each other's history out. All the connections of one client program
together keep at most `undo.maxUndoPointsPerClient` (500 by default), so a script that connects
afresh for each run does not leave a ring behind every time. All of them together stay within
`undo.maxUndoMegabytes` (64 MB by default), the oldest removed first, so an agent that builds around
the clock does not grow the save without limit.

What to delete is decided from an index kept in memory, so a write's cost does not grow with the
number of points in the world.

[`server_set_biomes`](#server_set_biomes) leaves points of `kind: "biomes"`, listed with their `columns`
(and `blocks: 0`). A restore of one holds the chunks its columns lie in (with `load: true`), refuses
where a column's biome has changed since unless `force: true`, and sends the chunks again to the
players who have them.

[`server_import_regions`](#server_import_regions) and [`server_regen_chunks`](#server_regen_chunks)
leave backups of `kind: "regions"` (ids `r<ms>`), listed with their `chunks`, area and `bytes`. They
are kept in `<world>/mcmcp-undo-regions/`, count toward none of the limits above, and are never
deleted on their own ([`game_storage`](#game_storage) kind `regionUndo` expires them). A restore
imports every region file of the backup back, whole, and leaves a backup of its own (`undoPoint`).
It has no `force`: chunks are put back as they were. Chunks the import created where there were none
are left (`createdLeft`). A backup a large job made may take more than one call: each call restores
regions for up to four minutes, records which are done, and returns `complete: false` with `next`
saying to call again with the same `id`; every call adds to the one restore backup. Through the
companion a restore needs `mcmcp.companion.regions` as well as `write`.

`server_set_blocks`, `server_apply_ops`, `server_copy_structure` and `server_set_biomes` take `undo: false` to leave no
undo point, for a writer that keeps its own restore records; a job passes it to each part. It is
ignored for a player's calls through the companion, which always leave a point.

The newest point is always kept, but one over `undo.maxUndoMegabytes` on its own lasts only until
the next write. A write whose point is that large says so in `undoWarning`, with its size, the limit,
and how to keep undo (raise the limit, `0` for none, or write in smaller jobs). A job part also
reports there, and in `undoDropped`, any older point deleted for size or past `undo.maxUndoPoints`,
since a long job is what pushes out its own first parts; an ordinary call does not, as an old point
giving way to a new one is the limit working.

| `op` | Does |
| --- | --- |
| `list` (default) | The points, newest first: `id`, `tool`, `at`, `blocks`, `from`/`to`, `by`, `yours`, image paths, and `restoredBy` or `undoes`. Filter with `by` (`"me"`, or part of a writer's name), `since` (epoch ms) and a box (`x`, `z`, `toX`, `toZ`), which the point's area must meet |
| `restore` | Puts point `id` back. Requires `permissions.allowWorldEdits` |

A restore first checks that every block it would put back is still what the write left. If any has
changed since, it refuses, names where, and changes nothing: restoring over later work is a
second mistake, not a fix. `force: true` restores anyway. A restore leaves an undo point of its own,
so it can be undone too.

A point can hold a cell whose block was left as it was and only its tile-entity data was changed (a
`server_apply_ops` `{nbt}` or `blockdata` merge, a `server_repair` data-only fix, copied data in
`server_copy_structure`, or `{nbt}` on a door or other pair that was already in place). Restoring it sets
the tile entity's whole tag from before back, so a field the write added is gone again. The
changed-since check looks at the block only, so data changed again after the write is overwritten
without a refusal.

The orchestrator app shows a server's undo points in its detail view, with the before and after
maps and a Restore button.

`/fill` and `/clone` run through `server_run_command` leave undo points too. The region the command
will write is read just before it runs, in the same game-thread task, and compared just after. A
clone with `move` covers its source as well. Relative coordinates mean what they mean to the
command.

Not covered:
- commands sent with `client_run_commands`, which reach the server as chat and never touch a world
  MCMCP can read;
- writes by players or by other mods.

### Players

#### `server_list_players`

:material-eye: Read-only · no arguments

Every connected player with position, dimension, health, ping and operator status. Names from here
are what the other player tools accept.

#### `server_player_state`

:material-eye: Read-only · `player` required

Full state, plus the block underfoot, the biome, and the world's time and weather.

An unknown name returns an error listing who *is* online — a model working from a stale plan needs to
see that the player it wanted has left.

#### `server_player_inventory`

:material-eye: Read-only · `player` required

Main inventory, hotbar, armour and both hands. Empty slots are omitted and reported as a count.

#### `server_teleport_player`

:material-alert: Destructive · requires `permissions.allowWorldEdits`

`player`, `x`, `y`, `z` required; optional `yaw`, `pitch`, `fly`, `leaseToken`.

Goes through the player's connection so the client actually moves. A bare `setPosition` desyncs the
player and gets them rubber-banded back by the movement check.

**Returns once the client has accepted the teleport** (`confirmed: true`, or false after two
seconds). Until it has, the client still holds the old position and facing, and a `client_look`
made in that window is overwritten when the teleport lands. That is why this, not `/tp` through
`server_run_command`, is the way to set a camera for a screenshot or a benchmark.

`fly: true` puts the player into flight before moving them, so a pose in mid-air holds instead of
falling to the ground a second later; it needs a game mode that allows flight, and the result says
if it was refused. `fly: false` lands them.

Gated on `allowWorldEdits` rather than `allowPlayerControl`: the latter governs driving your own
input on the client endpoint, which is bounded by what you could do anyway. Moving someone else is a
different thing.

### Using items and blocks

#### `server_use_item_on_block`

:material-alert: Destructive · `x`, `y`, `z`, `player` required · optional `face`, `hitX`/`hitY`/`hitZ`, `slot`, `sneak`, `container`, `load`, `settleTicks`, `leaseToken`

Uses the item in a hotbar slot on a block, as that player, **from any distance**. This is the click
that a span-wire tool (anchor A, then anchor B), a track tool or a door placement needs. It runs
the game's own right-click path as the real player:

- Forge's interact event fires, so claim and protection mods still decide.
- The item's and the block's own handlers run, and a placement fires the place event.
- Build height, spawn protection and the world border are checked as they would be for a click.
  Only reach is lifted.

The item must already be in the player's hotbar; `slot` picks it, and the player's selection is
restored afterwards. The reply has:
- the block before and after;
- the block on the clicked face after (where a placement lands);
- the item left in hand;
- `changed`, which says whether anything happened. Vanilla answers `pass` for some clicks that
  did act, so don't rely on `result` for that;
- `messages`: what the player was sent during the click, in the order it was sent, each
  `{type, text}` with `type` `chat`, `system` or `actionbar` (still delivered to the player). A
  mod that refuses a click says so here, where a bare `result` reads as success. A long list is cut
  and `messagesDropped` counts the rest;
- `placed`: the block the click put on the clicked face, or into the clicked cell itself when that
  was air or grass, where there was air or another replaceable block before it; `placedAt` says
  which cell. A wrong item that places a block instead of acting on the one clicked shows here.

`hitX`, `hitY` and `hitZ` say where on the block the click lands, each from 0 to 1 across it: `hitX`
west to east, `hitY` bottom to top, `hitZ` north to south. The default is the centre of the clicked
face: 0.5 on two axes, and 0 or 1 on the face's own axis.

**The cell beside the click.** An item places into the cell on the clicked face, which across a chunk
border is in another chunk. `load: true` holds that chunk too. If it is still not loaded when the click
is made, nothing is clicked: the call is a tool error with `refused: "unloadedNeighbour"`,
`chunk: [chunkX, chunkZ]`, the cell as `beside` and a `message`. Pass `load: true`, or hold the area
with [`server_keep_loaded`](#server_keep_loaded). A chunk that was never generated is refused as
`ungeneratedNeighbour` (or, for the clicked block's own chunk, with a message that says so):
`load: true` and holds never generate, so generate it with
[`server_pregen_chunks`](#server_pregen_chunks) or bring a player within view distance. Left to run, the use would load or generate that
chunk itself, and a block it placed there would be in neither `changed` nor the undo point. A plain
block item used on a replaceable block (tall grass, a snow layer) places into the clicked cell, so it
is not refused.

Through the companion, `player` is always you, and the tool needs `mcmcp.companion.use`. Every call
leaves an undo point for the clicked block and the one beside it.

#### `server_use_item_on_blocks`

:material-alert: Destructive · `player`, `uses` required · optional `item`, `slot`, `readBack`, `readBackKeys`, `stopOnError`, `load`, `leaseToken`

Many uses of an item in one call, in order: planting a street's trees, or linking a run of
signals. Each use is the same click as [`server_use_item_on_block`](#server_use_item_on_block).
`uses` is up to 1,000 `{x, y, z, face, hitX, hitY, hitZ, sneak, item}` objects.

Where the item comes from:

- `item: {id, meta, count, nbt}` lends the player an item for the call. It goes into the selected
  hotbar slot for each use, and the slot is put back exactly as it was, so the player's inventory
  never changes. One lent stack lasts the whole call, so a linking tool still has what its first
  click stored when the second click runs. A stack used up is replaced with a fresh one.
- `item` on a use lends that item for that use, for mixed presets in one call. The same item given
  twice is the same stack.
- `slot` uses the item already in that hotbar slot instead.

Through the companion, lending an item needs creative mode or operator rights. Without them, put the
item in your hotbar and pass `slot`.

The reply counts `attempted`, `ran`, `succeeded`, `changed`, `failed` and `refused`, and lists each
use's `result` and `changed`. A use outside the build limit, spawn protection or the world border is
`refused` with the reason. With `readBack`, each use also reports the block `after` and the block
`beside` it on the clicked face (where a placement lands), and with
`readBackKeys` the named tile-entity fields. `lentAfter` gives each lent stack's count at the end.
`stopOnError` stops at the first failed or refused use. One undo point covers the call.

Each use's result carries `messages` and `placed` as for
[`server_use_item_on_block`](#server_use_item_on_block). Two more ways to stop a run that is going
wrong: `expect: "no_place"` stops at the first use that puts a block on its clicked face (for a
linking tool that should place nothing), and `stopOnMessage`, a list of plain texts, stops at the first
use whose messages contain one of them, ignoring case. `stopReason` says which use stopped the call
and why. With `stopOnMessage` the uses run one to a task, since a use's messages are known only once
its task has finished.

**Unloaded chunks.** `load: true` holds each clicked block's chunk and the chunk its clicked face
opens onto, where the item places. A use whose chunk is not loaded when its turn comes is refused by
itself and the rest of the batch goes on. Its entry is
`{x, y, z, result: "refused", refused: "unloaded", chunk: [chunkX, chunkZ], i}` when the clicked
block's chunk is not loaded, and `refused: "unloadedNeighbour"` when the chunk of the cell on the
clicked face is not. Such a use is counted in `refused`, never in `changed`, and leaves nothing in
the undo point. A chunk that was never generated is told apart, as `refused: "ungenerated"` or
`"ungeneratedNeighbour"`: `load: true` and holds never generate, so passing them again changes
nothing. Generate those chunks with [`server_pregen_chunks`](#server_pregen_chunks), or bring a
player within view distance, first. The reply then carries one `unloadedHint` that says which kinds it
met and what to do about each, and with `load: true` the usual `chunks` block, whose `ungenerated`
counts the chunks that could not be loaded. Read the entries by `i`, and run the `unloaded` uses
again with `load: true` or with the area held by [`server_keep_loaded`](#server_keep_loaded). A plain
block item used on a replaceable block (tall grass, a snow layer) places into the clicked cell, so it
is not refused for its neighbour. In that one case the neighbour is not read, and with `readBack` it
reads back as `mcmcp:unloaded`.

#### `server_player_lease`

`player` required · optional `op` (`acquire`, `release`, `status`), `purpose`, `slots`, `leaseSeconds`, `waitSeconds`, `force`, `leaseToken`

Borrows a player that several agents share, for work spanning calls, such as linking devices with
an item held in a hotbar slot. While one agent holds the lease, other agents are refused when they
use that player in `server_use_item_on_block(s)` or `server_activate_block`, or move them with
`server_teleport_player`. A `client_screenshot` `bringPlayer` is refused the same way. The refusal
is a tool error with a `busy` block naming the holder and the purpose.

`slots` (0–8 hotbar, 9–35 inventory, 40 offhand) are recorded when the lease is granted. They are
put back when it ends; anything the agent left in one is moved to a free slot, or dropped at the
player's feet when there is none. `waitSeconds` (up to 120) queues the caller: first come, first
served, and a waiter that stops asking for five seconds loses its place.

A lease ends on `release`, after `leaseSeconds` (default 300) without the holder using the player,
when the player logs out, or when their companion access ends. `force` ends another agent's lease
and restores its slots; use it only for a lease you are sure is abandoned. Through the companion, a
player can lease only themselves.

**Helper scripts.** `acquire` returns a `leaseToken`. A script the agent starts reaches the server
on a connection of its own, so the server sees it as another caller and refuses it. To act under the
agent's lease, the script passes `leaseToken` to the four tools above, and to `release` to end the
lease. A token works only from the holder's own scope: the same companion player, or the direct
endpoint, whose callers all hold its auth token. A token that reaches another player's agent does
nothing. `client_screenshot` takes `leaseToken` too, for a `bringPlayer` trip under a lease you hold.

**A person.** A person can hold a player too, with [`/mcmcp lease hold`](commands.md#mcmcp-lease). An agent waits
for that like any other lease, but cannot take it over with `force`. A refusal's `busy` carries
`holder`, `heldForSeconds`, and `person: true` for a person's hold.

`server_teleport_player` and `bringPlayer` also wait while the player's own client has seen its
keyboard or mouse used in the last 10 s, and a camera trip whose player a person took over is not
moved back (`playerNotReturned`).

#### `server_activate_block`

:material-alert: Destructive · `x`, `y`, `z` required · optional `player`, `dimension`, `face`, `hitX`/`hitY`/`hitZ`, `sneak`, `container`, `load`, `settleTicks`, `leaseToken`

Right-clicks a block with an empty hand from any distance: press a button, open a controller, flip a
lever, open a container.

**Where the click lands.** `hitX`, `hitY` and `hitZ` are each 0 to 1 across the clicked block: `hitX`
west to east, `hitY` bottom to top, `hitZ` north to south. A control that acts by where it is hit
reads them: a door station with open, stop and close zones up its face picks one by `hitY`. The
default is the centre of the clicked face, and `face` defaults to `up`, so a call that names neither
hits the top of the block (`hitY` 1). To choose a zone, name the face the control is on and set the
fraction, for example `face: "north", hitY: 0.2`. An empty hand places nothing, so this tool is not
refused for an unloaded chunk beside the click, and `load: true` holds only the block's own chunk. A block reads the hand of the player clicking it, so for the click the
player's selection moves to an empty hotbar slot (the selected one if it is empty) and back again.
With no hotbar slot empty, the selected stack is set aside for the click and put back afterwards
(`setAside` names it). If the block puts an item in that slot meanwhile, the stack goes elsewhere in
the inventory, or on the ground when it is full, and the reply says so. A held tool is exactly what
some blocks refuse: CSM's crosswalk buttons ignore a click made holding their link tool.

**Why it did nothing.** Vanilla answers `result: "pass"` for an empty hand whether or not the block
reacted, so that field says nothing. `activated` is the block's own answer: the click goes through
the same steps as vanilla's, with each step's outcome kept. When it is `false`, `why` says which step
stopped it: a `RightClickBlock` listener cancelled the click or denied the block (a protection or
claims mod, usually), the click was made sneaking, or the block's `onBlockActivated` returned false.
The event's hit point is where the click lands on the block, not a ray traced from the player's eyes,
which from hundreds of blocks away hits something else. `changed` still says whether a block or the
open container changed; a button's press often changes neither. `server_use_item_on_block` gives the
same `why` for an item use that came back `pass` or `fail`.

The reply has `messages`, what the player was told during the click, as for
[`server_use_item_on_block`](#server_use_item_on_block), which
refuses an empty slot and points here.

**What happens a tick later.** `settleTicks` (up to 200; this tool and `server_use_item_on_block`)
keeps the block's chunk held, and so ticking, for that many ticks after the click. It then reads the
block and its clicked neighbour again into `settled` (`after`, `besideAfter`, `changedSinceClick`).
Use it for a button's release, a repeater, or a door that finishes on a later tick. The chunk matters
far from every player. A call with `load: true` gives the chunk back when it returns, and the game
drops a scheduled tick that comes due while its chunk is unloaded. A button pressed there stayed
pressed, and holding the chunk afterwards could not bring the tick back. A chunk already held by
`server_keep_loaded` ticks normally. Without `load: true`, a settle holds the chunk only if it is
loaded already, so it never loads one. If the wait or the read afterwards fails on a struggling
server, `settled` carries a `warning` and the click's own result stands: read the block before
pressing again.

**With nobody online.** Omit `player` and the click is made by MCMCP's own Forge fake player,
`[MCMCP]`, standing a block out from the clicked face in `dimension` (default 0). A headless
test on a server nobody has joined can press a call button this way. The result says
`fakePlayer: true`, because some mods treat fake players differently. The fake player holds
nothing, and anything a block hands it is discarded. Not through the companion, where `player` is
always you.

**Containers.** A container opened from more than about eight blocks away is closed by the server
on the next tick. Anything to do in it must happen in the same call, through `container`:

- `{"read": true}` lists its slots, excluding the player's own inventory.
- `{"button": n}` presses button `n` the way the container's own buttons do (vanilla's enchant-button
  path).

Text fields in modded GUIs are not reachable this way; use the client's GUI tools for those.

### Commands and chat

#### `server_run_command`

:material-alert: Destructive · requires `permissions.allowCommands`

`maxOutputLines` (1-2000, default 200) limits the output returned, and the whole output is cut at 64 KB: `outputTruncated` counts the lines left out and `outputCut` marks a line cut short.

| Argument | Notes |
| --- | --- |
| `command` | With or without the leading slash. |
| `asPlayer` | Run as this player, with their permission level and position. Omit for console authority. Refused, with a structured `busy`, while another agent holds that player's lease ([`server_player_lease`](#server_player_lease)); `leaseToken` acts under your own lease from another connection. |
| `profile` | Measure the command. See [Profiling a command](#profiling-a-command). |
| `at` | `{x, y, z, yaw?, pitch?}`, with `asPlayer` only: run the command with the player moved there, then put them back. See [`server_run_commands`](#server_run_commands). Its chunk is loaded for the call. |

Returns everything the command printed, plus its integer result. That matters: without captured
output, `/tp` failing because the target is offline and `/tp` failing because the coordinates are out
of range are the same integer.

A dedicated server often has no translation for a mod's message keys. A reply whose key it cannot
translate comes back as `key(arg, arg, ...)`, for example
`command.storm.list.entry(Tropical Depression Julian, StormObject, 3, 3, 3156, 2406, 1000,  (dying))`,
rather than as the bare key with the arguments lost.

A `/fill` or `/clone` leaves an undo point and names it in `undoPoint`, as `server_set_blocks` does.
See [`server_undo`](#server_undo).

`asPlayer` is what you want for anything using relative coordinates or `@s` — the command's origin is
that player's position.

Refuses names in `permissions.blockedCommands`.

`succeeded` is Minecraft's own verdict — false whenever the command returned 0. `error` is present
only when it failed with an error message (the red text a player would see). That includes no-ops:
`/blockdata` setting a value that is already set fails with `The data tag did not change`, which a
loop should treat as "already done".

**Running as the player.** With `asPlayer` (and always through the companion) the command runs as
that player, exactly as if they had typed it, so commands that act on "the sender", such as
`/gamemode 1` with no target, work. Its feedback is taken from the player's connection while the
command runs and comes back in `output`, instead of appearing in their chat. It comes back whatever
the `sendCommandFeedback` game rule says.

Through the companion a command with no `asPlayer` runs as the connected player, and the result says
so in `ranAsWhy`. To have such commands run as the server console, an operator grants that player the
`mcmcp.companion.command.console` permission node; world edits like `/fill` then borrow nobody's
identity. A command run as a player is refused while another agent holds that player's lease.

**Nobody else is told.** Vanilla echoes a command's success to every other operator as a grey
`[Name: ...]` chat line. A command run by a tool does not: the message goes to `output` and, cut to
2,000 characters, to the server log (when `logAdminCommands` is on). The echo was noise at an agent's
rate, and a `/blockdata` on a large tile entity made one too long for a chat packet, which
disconnected every operator online. One `output` line is cut at 8,000 characters and says how much
was left out; read a tile entity in full with [`server_get_block`](#server_get_block).

Commands whose point is a message — `tellraw`, `say`, `me`, `msg`, `tell`, `w` — are the exception:
their chat is returned in `output` **and** still delivered, and the result says `deliveredTo`. A
command's feedback and a message sent to its own player take the same path, so taking it all once
meant a `tellraw` an agent sent to its player came back as a success that nobody saw. Messages to
other players were never taken.

**Mods that veto commands.** Forge lets a mod cancel a command before it runs, and permission mods
(ForgeEssentials, for one) decide by who sent it, so MCMCP always shows them the real sender: the
player, or the server for console authority. A command a mod does cancel comes back
`succeeded: false` with `cancelled: true`, and the mod's reason, when it gave one to a player, is in
`output`. Forge reports a cancelled command as a success, which once made every command on a
ForgeEssentials server look done when none had run.

Two vanilla behaviours worth knowing when scripting tile-entity state:

- `/setblock` with a block state **replaces the tile entity**, so data set on it before is lost.
  Change tile-entity data with `/blockdata`, or with `nbt` on `server_set_block(s)`.
- SNBT rejects the two-character escape `\n` ("Invalid escape of 'n'"). A **literal line feed**
  inside a quoted string in `command` is accepted and stored as a newline — the only way to set a
  newline-separated text field with `/blockdata`.

##### Profiling a command

[`game_cpu_sample`](#game_cpu_sample) cannot profile a command: it blocks for its whole window and
an agent's calls run one at a time, so the sample is over before the command starts. Pass `profile`
to `server_run_command` or [`server_run_commands`](#server_run_commands) instead, `{}` for the
defaults:

```json
{"command": "fill 146 50 -2800 172 53 -2700 stone", "profile": {"top": 15, "min_percent": 2}}
```

| Option | Type | Notes |
| --- | --- | --- |
| `interval_ms` | integer 1–20 | Default 2. Milliseconds between stack samples. |
| `scope` | `commands` or `tick` | Default `commands`: sample only while the commands run. `tick` also samples the rest of the tick they ran in. |
| `top` | integer 1–50 | Default 15. Rows in `hottestFrames`, `byPackage` and `slowestCommands`. |
| `min_percent` | number 0.1–50 | Default 2. Prune tree branches below this share. |
| `max_lines` | integer 10–300 | Default 40. Cap on tree lines returned. |

The result gains:

- `tickMs`: how long the tick the command ran in took, as [`server_tick_stats`](#server_tick_stats)
  measures ticks. For a batch, the worst of its ticks. When a tick did not finish within 30 s of the
  commands, `tickMsUnknown` says so instead.
- `commandMs`: wall time inside the command. For a batch, the total. A `commandMs` close to `tickMs`
  means the command is the slow thing. A fast command in a slow tick set off work that ran after it
  returned; profile again with `scope: "tick"` to sample that work.
- `sample`: a stack sample of the server thread, taken only while the commands ran, in the shape
  [`game_cpu_sample`](#game_cpu_sample) uses: `samples`, `hottestFrames`, `byPackage`, the pruned call
  tree as text in `tree`, and the full tree written to
  `mcmcp/dumps/command-sample-<side>-<time>.json` and returned as `file`. Unlike `game_cpu_sample`,
  samples in which the thread was parked are kept and counted in `idlePercent`: a command waiting on
  a lock or on disk is time that command took. A command shorter than one interval gets no
  samples, and `sample.note` says so; `commandMs` is then the measurement.
- For [`server_run_commands`](#server_run_commands) only: `ticks` (how many ticks the commands ran
  in), `tickMsEach` (per tick, when there was more than one: `tickMs`, `commands`, `commandMs`, the
  first 50 ticks), `slowestCommands` (`i`, `commandMs`, `command`), and `commandMs` on each listed
  result.

Chunk loading before the commands, undo snapshots, and everything else in the call are not sampled.
While profiling, each game-thread task may take up to 60 s before the call gives up on it, instead
of the configured game-thread timeout, since the slow command is the one being looked for. Without
`profile` the commands are not timed and no sampler runs.

#### `server_broadcast`

Requires `permissions.allowChat` · `message` required

Chat message to every connected player. Worth using before acting on someone's world.

#### `server_tell_player`

Requires `permissions.allowChat` · `player`, `message` required

#### `server_run_commands`

:material-alert: Destructive · `commands` required · optional `asPlayer`, `leaseToken`, `at`, `stopOnError`, `allResults`, `maxOutputLines`, `filter`, `load`, `loadBoxes`, `loadMargin`, `profile`

Runs up to 10,000 commands in order in one call, with nothing sent to chat in between. It replaces
scripts that teleport a player around a region and send commands through chat in groups. The
result:

```json
{"commands": 301, "ran": 301, "succeeded": 300, "failed": 1, "ranAs": "server console",
 "results": [{"i": 150, "succeeded": false, "result": 0, "output": ["Cannot place block outside of the world"]}]}
```

- **Results.** `results` lists the commands that failed, or all of them with `allResults`. A
  command a mod cancelled is a failure with `cancelled: true`, and the top level counts them in
  `cancelled` (see [`server_run_command`](#server_run_command)).
- **Output.** Each listed command keeps its first `maxOutputLines` lines (default 20, up to 5,000),
  and the call keeps 1 MB of output in all; one with more carries `outputTruncated`, the number
  dropped, so a cut report never reads as a command that stopped partway. A `maxOutputLines` past
  5,000 is cut there, and a `warning` says so; so does a call that runs out of the 1 MB
  (`outputBudgetCut` counts the lines dropped).
- **`filter`** is a list of plain texts, not patterns. Only the output lines containing one of them
  (ignoring case) are kept, before `maxOutputLines` is applied, and `outputFiltered` counts the
  rest. Use it to read back one kind of line from a command that prints a great many. Every line is
  still read for "unloaded", whatever the filter keeps.
- **Blocked commands.** A command on `permissions.blockedCommands` refuses the whole call before
  anything runs.
- **Undo.** `/fill` and `/clone` leave one undo point for the call.
- **A data tag in the mode slot.** `/setblock x y z block meta {nbt}` leaves out
  `replace|keep|destroy`, and vanilla then takes the tag as the mode: it drops the tag and reports
  "Block placed", or fails on the next word when the tag has spaces. `replace` is put before the tag
  (vanilla's reading of the slot anyway, with the tag kept), the same for `/fill`, and a `warning`
  names the commands. `server_run_command` and `client_run_commands` do the same.
- **Tick time.** Commands run in game-thread slices of at most 25 ms, so a long list never holds
  up a tick.
- **Time limit.** A call that runs past two minutes stops and returns `nextIndex`.
- **Failures at the top.** When any command fails, a top-level `warning` says how many of how many,
  so a script that only checks that the call returned still sees them. `outsideLoadedChunks` counts
  those that answered "outside of the world", which vanilla says both for a y outside 0-255 and for
  an unloaded chunk; a chunk that was never generated is said so, since MCMCP does not generate
  terrain.
- **Loading.** On by default: the chunks the commands' coordinates name are loaded first and released
  afterwards. `load: false` runs the commands on whatever is already loaded. Relative coordinates
  resolve against `asPlayer`, or against world spawn for the console. `/setblock`, `/fill`, `/clone`
  and `/blockdata` are read exactly. Any other command is read by the shape of its numbers, since a
  mod's grammar is its own: two in a row are an `x z` column (LDME's
  `/elevator install x z facing y...`), six a box, and other runs of three or more are points.
  Runs continue across commas (`x,y,z;x,y,z`), and each box grows by 4 blocks. Vanilla commands whose
  numbers are counts (`/give`, `/effect`, `/xp` and the like) load nothing. `noCoordinatesRead`
  counts the commands nothing was read from.
- **`loadBoxes`** names more to load, each `[x0, z0, x1, z1]`, `[x, z, radius]` or
  `[x0, y0, z0, x1, y1, z1]`, for coordinates no command spells out. It implies `load`. The `y` of the
  last form matters only in a Cubic Chunks world, where it also loads the saved cubes of that range.
- **`loadMargin`** (0-64 blocks, default 0) grows every command's load box on x and z, for a command
  whose effect reaches past the coordinates it names. LDME's `/elevator install x z ...` names the
  controller column and builds doorways and call panels on the cab's front, which can be in the next
  chunk: with the default its doorways there answered `doors.landing_unloaded` while the install
  still succeeded. A margin of the cab's size covers it.
- **Unloaded replies.** Every reply is read: a command that says something was "unloaded" or "not
  loaded" (`landing_unloaded` included) is listed with `saysUnloaded: true` even if it succeeded. A JSON key that
  names the word and holds nothing (`"skippedUnloaded":[]`, `"chunksUnloaded":0`, false, null or
  an empty string) is a summary saying none were, and does not count. The top-level `warning` says how many did, how many of those still counted as succeeded, and quotes
  the first three such lines, so a silent partial install shows without reading every output.
- **Profiling.** `profile` times each command and samples the server thread while they run, to find
  the command behind a slow tick. See [Profiling a command](#profiling-a-command).
- **Running a command somewhere else.** Some mod commands read their sender's own position and take
  no coordinates (RCMC's `/rcmc station <name>` picks the track nearest the player). `at:
  {x, y, z, yaw?, pitch?}`, with `asPlayer`, moves the player there for each command and puts them
  back after it: position, rotation, motion and flying, in the same game-thread task, even when the
  command fails or throws. No tick runs in between, so nothing is sent to their client and nothing
  else on the server sees them move. A command may carry its own, as `{"command": "...", "at":
  {...}}` in `commands`, which wins over the call's. Each moved command is listed with `movedFrom`,
  where the player was, and the top level counts them in `moved`. Relative coordinates in a moved
  command resolve against `at`, and its chunk is loaded like the commands' own. A command that
  teleports the player itself is still put back, and its client told (`restore` says so); one that
  takes them to another dimension leaves them there. `at` without `asPlayer` is refused: the console
  has no position to move. With `profile`, a moved command's `commandMs` includes the move and the
  restore.
- **Through the companion,** commands run as you, as with [`server_run_command`](#server_run_command).

### Lifecycle

#### `server_stop`

:material-alert: Destructive · requires `permissions.allowProcessControl` · no arguments

Stops the server, exactly as `/stop` does: players are disconnected, every world is saved, and the
process exits.

Not reversible from here — nothing in MCMCP can start a server back up, because afterwards there is
no endpoint left to ask. On a shared server, use `server_broadcast` first.

`stop` is in `permissions.blockedCommands` by default and should stay there. A blocklist is how the
irreversible members of a whole command set are kept out; a tool is the opposite shape — one action,
one switch, and a reply that says what was actually stopped.

On a singleplayer client running an integrated server this stops the *world*, not the game: the
client returns to the main menu and keeps running. The reply's `dedicated` says which it was.
[`client_quit`](#client_quit) is what ends a client.

```json
{"stopping": true, "dedicated": true, "onlinePlayers": 0, "pid": 28056}
```

The reply is written and flushed before the shutdown begins. A dropped connection instead of a reply
would leave a caller unable to tell a clean stop from a crash, which is the one case where a clear
answer is worth most.

## Client endpoint

### State

#### `client_player_state`

:material-eye: Read-only · no arguments

The usual first call. Position, orientation, health, hunger, held item, block underfoot, biome, world
time and weather, what the crosshair is on, and render distance.

`usingItem` appears while the player is using an item — a drawn bow, a raised shield, food being
eaten, a mod's channelled ability — with the `hand`, the `item` and how many `ticks` it has been in
use. It is how a `client_key` `hold` is observed.

`window` says whether the client is running at a rate an agent can rely on: `focused`, the measured
`fps`, the `frameLimit`, whether MCMCP is keeping the client awake (`keepAwake`, and
`keepAwakeReplacedLimit` when it is overriding a lower limit), and `throttled`. A throttled client
loads and draws chunks slowly. Without this, a slow chunk and an empty one look the same from a
survey. `displayActive` (LWJGL's own idea of focus), `gamePaused` and the open `screen` say what a
throttled client was doing. See [`keepAwakeSeconds`](configuration.md#keepawakeseconds).

#### `client_looking_at`

:material-eye: Read-only · no arguments

What the crosshair is pointing at: a block with the face being looked at, an entity, or `miss`.

Separate from `client_player_state` because it is the one query called in a loop — look, check,
adjust, check again — and a full state response each time is wasteful.

#### `client_get_block`

:material-eye: Read-only · `x`, `y`, `z` required · optional `relative`, `nbt`, `nbt_source`,
`chisel_grid`

`nbt_source: "server"` runs `/blockdata x y z {}` as the player to read the server's whole tag. As it sends a command, it is refused during an emergency stop and while another agent holds the input exclusively. What did not fit is named under the tag's `~truncated`: each cut value's path with its `total` and `returned`, or `true` when a tag over 256 KB lost whole keys.

`relative: true` treats the coordinates as offsets from the player's block position.

`nbt: true` adds `blockEntity`, in the shape [`server_get_block`](#server_get_block) describes — but
with `"source": "client-synced"`, and that is the part to read. A client is sent only what the server
syncs so the block can be *drawn*, so a key missing here means "not synced", not "not set". It is
still the only NBT there is on a server you do not run, and it replaces sending `/blockdata` and
reading the reply out of chat.

`nbt_source: "server"` gets the server's whole tag instead, on a server you do not run, provided the
player is an operator. It sends `/blockdata x y z {}` as the player. Merging an empty tag changes
nothing, and vanilla answers "The data tag did not change: {…}" with the entire tag as the message's
argument. The tool reads that argument from the translated message itself, so the result is
structured and arrives whole however long it is. Scraping it out of chat was how a fire-alarm panel's
479-device `apps` string came back as some 500 wrapped lines mixed in with server broadcasts. The
result's `source` is `server-blockdata`.

A Chisels & Bits block's blob is decoded from either source, as [`server_get_block`](#server_get_block)
describes, `chisel_grid` included.

Positions outside the loaded view distance report `loaded: false` and nothing else. The client
genuinely does not know what is there and will not be told until it gets closer.

!!! note "Why this is not `World.isBlockLoaded(pos)`"
    On a client that call is always true, and the read behind it lands on a shared empty chunk that
    answers air, sky light 15 and Plains — a complete, plausible reading of open sky for terrain the
    client was never sent. `GameJson.isLoaded` asks the question that has an answer.

Carries the same `actualState` and `boundingBox` fields as
[`server_get_block`](#server_get_block) — and on the client is where `actualState` is most directly
the truth, since this is the side that draws the block.

#### `client_get_blocks`

:material-eye: Read-only · `x`, `y`, `z` required · optional `toX`, `toY`, `toZ`, `relative`, `mode`,
`blocks`, `exclude`, `tile_entities`, `per_layer`, `explicit_metadata`, `limit`, `nbt`

A region read over the chunks the client already holds, so it works on any server, including one
without MCMCP. Before this tool the only client-side read was `client_get_block`, one position per
call. Surveying one city parcel before clearing it took about 22,000 of those calls.

| `mode` | Returns |
|---|---|
| `summary` (default) | `counts` per block id, most common first; `per_layer: true` adds the same per `y` |
| `positions` | Each matching block's `[x,y,z]`, grouped by id, capped at `limit` (default 256, max 4096); the counts stay exact. Listed x first, then z, then y, so a capped list is cut at some x: `listed`, `truncated` and `listedThrough` come before the positions and say where |
| `find` | The same answer as `positions` for a box of any size. Needs `blocks` or `tile_entities`; `nbt: true` adds the first 64 listed matches' tile-entity NBT under `blockEntities`, keyed `"x,y,z"` |
| `heightmap` | `heights[z][x]`: the highest matching `y` in each column, `-1` where there is none |
| `surface` | The heightmap plus `blocks[z][x]`, which block is on top, as an index into `palette` |
| `underside` | `surface` from below: the lowest matching `y` at or above `y` in each column, and which block it is. With `y` one above the ground, the clearance under every deck and bridge in one read |

`blocks` and `exclude` take patterns. A whole id matches every metadata (`minecraft:wool`) unless it
names one (`minecraft:wool:14`). A bare path matches it in any namespace (`barrier`). `*` asks for a
substring (`*alarm*`). Plain substring matching was avoided on purpose, because `air` is a substring
of `oak_stairs`. Every mode but `summary` excludes air unless `exclude` is given.
In results a block with metadata 0 is named by its bare id (`minecraft:wheat`, never
`minecraft:wheat:0`), though a pattern may spell the `:0` out and still match it.
`explicit_metadata: true` names every block `id:metadata`, 0 included, which is easier to filter and
to compare between two reads.
`tile_entities: true` keeps only blocks the client holds a tile entity for.

Chunks outside the view distance are listed in `unloadedChunks` and skipped, never counted as air;
in a heightmap their columns are `null`. One read covers up to `limits.maxBlockVolume` × 8 blocks:
a client read of chunks already in memory is cheap, and the size of the answer is bounded by the mode
rather than the volume. `heightmap`, `surface` and `underside` are the exception: they stop at the
first match in each column, so they are limited to 128 × 128 columns instead and can cover the
world's whole height. With no match in a column the height is -1, or in a world that goes below 0,
one under its bottom (the reply's `layout` says which). A region too large for its mode is refused with a JSON body, `error`, `requested`,
`limit` and `unit`, so a script splitting a large survey can tell the refusal from an answer.

`find` is for locating something rare in an area far larger than one read: a block type along a
whole road corridor took about 400 tiled reads, each with a teleport, before it existed. It has no
volume cap, because its cost is set by the chunks the client holds rather than by the box. It
searches only loaded chunks within 32 chunks of the player, skips empty sections without reading
them, and works a few milliseconds at a time so the game keeps rendering between batches. A box
covering the whole world border returns in a fraction of a second. The reply gives
`chunksSearched`, and the rest of the box is counted in `chunksUnloaded`. Those chunks are listed in
`unloadedChunks` only when there are 64 or fewer. Move the player and search again to cover
the rest.

#### `client_marks`

`op`, optional `x`, `y`, `z`, `note`, `id`, `all`, `as_player`

The spots marked in this world, for an agent to look at. A player makes them with `/mark [note]`
while looking at a block, or with the "Mark this spot" key. A person can also drop a pin on the map
in the orchestrator app. Each mark has `x`, `y`, `z`, the `block`, the `note`, `by` (player or agent)
and `at`. A new mark also arrives at once, as a log message carrying the mark.

| `op` | Does |
| --- | --- |
| `list` (default) | The marks, newest first |
| `add` | Marks a spot for the player to see, with a `note`. Without `y` it marks the surface of that column |
| `clear` | Removes one by `id`, or every one with `all: true` |

Marks are kept per world: in the save folder in singleplayer, and under `mcmcp-marks/` and the
server's address otherwise. The newest 200 are kept.

#### `client_render_map`

:material-eye: Read-only · requires `permissions.allowScreenshots` · optional `x`, `z`, `radius`,
`toX`, `toZ`, `scale`, `y_max`, `highlight`, `grid`, `max_dimension`, `inline`

A top-down image of the chunks the client holds, drawn as a vanilla map would draw it. Each column
is coloured by its top block's map colour and shaded by height against the column to its north.
Water is shaded by depth. Coordinates are labelled on a grid. Unloaded chunks are hatched grey and
listed, and the player is a red cross. It works at any time of day and on any server.

| Argument | Notes |
| --- | --- |
| `x`, `z`, `radius` | Centre (default: the player) and blocks to each edge (default 128, max 1024) |
| `toX`, `toZ` | A box from (`x`, `z`) instead of a radius |
| `y_max` | Ignore everything above this height: set it under a roof or a deck to get a floor plan |
| `highlight` | Block patterns, as in `client_get_blocks`, painted magenta |
| `scale` | Blocks per pixel; by default the smallest that fits `max_dimension` |
| `grid` | Blocks between labelled grid lines; by default about eight lines; `0` for none |
| `max_dimension` | Long edge of the image, default 1024, at most 1568 |
| `inline` | Default `true`. The PNG is also saved under `screenshots/` with a resource link |

A small area is drawn several pixels to a block (up to 8) so it is readable. The result's `layout`
says how pixels map back to blocks, and `topBlocks` names the commonest top blocks. Blocks that
vanilla maps look through, such as glass, torches and flowers, are looked through here too.

#### `client_nearby_entities`

:material-eye: Read-only · optional `radius`, `type`

Limited to the client's entity tracking range, which is smaller than the server's view.

#### `client_inventory`

:material-eye: Read-only · no arguments

Slots 0–8 are the hotbar; 9–35 are the main inventory.

#### `client_connection_info`

:material-eye: Read-only · no arguments

Singleplayer or remote, server address, latency, and the player list.

Worth its own tool: singleplayer versus a shared server changes what a model should assume about
permissions, other people, and how reversible its actions are.

`otherConnections`, present only when there are any, lists every other connection the client has
open, each with `address`, `local` and `state` (`login` or `play`): a login still in progress, or a
server connection left running behind the world. Such a connection is still logged in and its packets
still reach the client; a world loaded over a multiplayer one used to leave exactly that behind, with
the server's clock fighting the world's (#255). `client_world_leave` closes them.

### Input

All input goes through `KeyBinding` state — the same path the keyboard handler uses — so it is subject
to reach distance, break progress, cooldowns and server-side movement checks exactly as a human's
input is.

#### `client_send_chat`

Requires `permissions.allowChat` · `message` required

Chat, or a command if prefixed with `/`. Runs at the player's own permission level.

**The reply is not in the result.** The server answers asynchronously into the chat window; read it
with `client_read_chat`.

256-character limit — the vanilla one. Longer messages are rejected by the server, not truncated.

The message takes the same route as pressing Enter in the chat box: Forge's `ClientChatEvent`, the
sent-message history, then Forge's client command handler, and only then the packet. The reply
reports `handledOnClient`, which is `true` when a client-side command consumed the message — in that
case no server reply is ever coming, and whatever the command printed went straight to the chat
window.

!!! warning "Client-side commands need the whole path"

    Sending through `EntityPlayerSP.sendChatMessage` alone only sends the packet, and that was this
    tool's original bug. Any command registered with Forge's `ClientCommandHandler` — MalisisCore's
    `/malisis` among them — never ran at all. It went to the server, which answered "Unknown
    command", which reads exactly like the mod having failed to register it. Mods that rewrite or
    cancel chat through `ClientChatEvent` were bypassed for the same reason.

!!! warning "Hidden chat sends nothing"

    With `chat_visibility` set to `hidden`, the server drops every chat message and command the
    player sends, and drops its own "cannot send" reply too. So `client_send_chat` and
    `client_run_commands` refuse while chat is hidden, rather than report `no_reply` for a command
    that never ran. Client-side commands still run. To keep chat out of a screenshot, set
    `chat_opacity` to 0, or take the shot with `from`.

#### `client_run_commands`

:material-alert: Destructive · Requires `permissions.allowChat` and `permissions.allowCommands` ·
`commands` required · optional `delay_ms`, `reply_timeout_ms`, `stop_on_error`, `check_loaded`,
`all_results`

At most 50 reply lines are kept per command; `repliesDropped` on an entry counts the rest. Collecting replies ends at the reply timeout plus two seconds, however much the server goes on printing.

Up to 1,000 commands in order, each sent the way `client_send_chat` sends one, with the server's
replies returned per command. Use it for scripted building instead of `client_send_chat` in a loop.
With that loop, a failed `/fill` in the middle of a batch was one red line among server
announcements, and the 300-line chat buffer could not hold a long batch's results.

**How replies are matched.** A server runs one player's commands in order and answers each before
reading the next. The tool sends one command, collects the system lines that arrive until they stop
(up to `reply_timeout_ms` for the first, then a short quiet window), and only then sends the next.
Player chat is ignored. A server broadcast that lands inside a command's window is counted as that
command's reply, and nothing can prevent that.

| `status` | Meaning |
|---|---|
| `ok` | Replied, and not in red |
| `error` | A reply was red, which is how vanilla, WorldEdit, FAWE and ForgeEssentials all report failure. Colour is the one signal that is the same across mods and client languages |
| `no_reply` | Nothing within `reply_timeout_ms`. Normal when the `sendCommandFeedback` gamerule is off; lower the timeout there |
| `client` | A client-side command handled it; `replies` are the lines it printed in chat (`error` instead when one was red) |
| `refused` | MCMCP's config refused it, or it does not start with `/` |
| `unloaded` | `check_loaded` found a chunk it touches not loaded on this client, so it was not sent |

`results` lists only the commands that were not `ok`, with their text and replies, unless
`all_results` is true. `counts` totals every status. One call stops after about 90 seconds, or at the
first failure with `stop_on_error`, and returns `nextIndex`: call again with the commands from there.

`check_loaded` understands `/fill`, `/setblock`, `/clone` and `/blockdata`, with absolute and `~`
coordinates. The server may have chunks loaded that the client does not, so it errs towards
skipping.

!!! warning "Command spam kicks non-operators"
    Vanilla kicks a player who is not an operator for sending more than about one message a tick,
    sustained. Operators are exempt. For anyone else, set `delay_ms`.

#### `client_send_payload`

:material-alert: Destructive · Requires `permissions.allowRawPayloads` (off by default) · `channel` required · optional `base64`, `hex`, `listenMs`

Sends one custom-payload packet on a mod's network channel to the server this client is on, with
exactly the bytes given, as a modified client could. A mod's server-side checks on what clients send
(op level, an index in range, a truncated message) never fire through its own GUI, which sends only
good messages; this tests that the server refuses a forged one. For a `SimpleNetworkWrapper` channel
the first byte is the message's discriminator.

The channel must be registered on this client, under the name the mod gave it. The payload is
`base64` or `hex` (spaces allowed), at most 32,767 bytes, since a larger one disconnects the player.
With no bytes the tool only listens. It then listens for `listenMs` (default 1,000, at most 10,000) for
payloads the server sends back on that channel and returns them as `received`, each with its `bytes`,
`base64` and `discriminator`; the reply says `sentBytes` and `listenedMs`, and at most 64 KB of replies
are kept (`receivedDropped` counts the rest). Replies are passed on untouched.

The packet reaches whatever server the client has joined, live ones included, so
`permissions.allowRawPayloads` is off by default: turn it on in a dev environment.

#### `client_command_block_run`

:material-alert: Destructive · Requires `permissions.allowCommands` · `command` required · optional
`command_block`, `keep_block`, `timeout_ms`

One command of up to 32,000 characters, run on the server through a command block. Chat carries at
most 256, and on a server you do not run the client is the only way in. That rules out anything
with large data: a Chisels & Bits voxel blob, a list of fifty linked positions, a long book.

It puts a command block in the first air block 2–6 above the player (or at `command_block`, which
must be air or an impulse command block), arms it with `/blockdata`, and sets the command with the
same `MC|AutoCmd` packet the command block's screen sends on Done, with *always active* on. That
packet carries up to 32,767 bytes, and the server runs the command on its next tick. No screen opens.
The result is then read back with `/blockdata x y z {}`, because the server never sends a command
block's result to anyone who has not opened it. `SuccessCount` is set to -1 beforehand, so "not run
yet" and "ran and failed" read differently. Finally the block is set back to air, unless
`keep_block` is true or the block was already there.

| Field | Meaning |
|---|---|
| `status` | `ok` (`successCount` > 0), `failed`, `no_result` (it had not run within `timeout_ms`), or `refused` |
| `successCount` | What the command returned; 0 is a failure |
| `lastOutput` | The block's last output line, timestamp removed. Errors always appear here; success messages only while the `commandBlockOutput` gamerule is on |
| `commandBlock`, `placed`, `removed` | Where it ran, and whether this call placed and removed the block |

!!! warning "What the server asks for"
    The server accepts the packet only from a player in **creative mode** with **operator level 2**,
    and only with `enable-command-block=true` in `server.properties`. The tool checks the first two
    itself before touching the world, and reports the server's refusal when the third is missing.

The command runs **as the command block**, not as the player: `~` and `@p` resolve from the block's
position, so use absolute coordinates. Operators see its feedback in chat as `[MCMCP: …]`, the name
the tool gives the block.

#### `client_set_block_nbt`

:material-alert: Destructive · Requires `permissions.allowCommands` · `x`, `y`, `z`, `nbt` required ·
optional `command_block`, `keep_block`, `timeout_ms`

`/blockdata x y z <nbt>` with no length limit, through
[`client_command_block_run`](#client_command_block_run), which has the same requirements. `nbt` is
an SNBT string or a JSON object, as for [`server_set_blocks`](#server_set_blocks). It merges as
`/blockdata` does: nested compounds merge, and a list or array replaces the old one whole.

Afterwards the server's tag is read back, and `written` lists the top-level keys that now hold what
was given. `differs` lists any that do not: a tile entity can normalise or refuse a value without
`/blockdata` failing.

#### `client_chisel_block`

:material-alert: Destructive · Requires `permissions.allowCommands` · `x`, `y`, `z` required ·
optional `palette`, `start`, `layers`, `boxes`, `faces`, `dry_run`, `command_block`, `keep_block`,
`timeout_ms`

Sets the bits of a Chisels & Bits block (lettering, logos and relief on a facade), on a server you
reach only as a player. With the server's own endpoint or its companion, use
[`server_chisel_block`](#server_chisel_block), which needs no client near the block. It builds the 16×16×16 voxel blob and the tile-entity tags around it, then
places or updates the block through [`client_command_block_run`](#client_command_block_run), with the
same requirements. Finally it reads the block back from the server and decodes it: `verified: true`
means every bit is what was asked for.

`palette` maps single characters to block states: `{"#": "minecraft:stone", "r":
"minecraft:wool[color=red]"}`. In every grid string, a space leaves a bit as it was, `.` makes it air,
and any other character is a palette key. Edits apply in order:

| Argument | Effect |
|---|---|
| `start` | `empty` (all air, the default), `existing` (the block there now: its bits if it is chiseled, or the whole block if it is plain stone or wood), or a palette key to fill with |
| `layers` | Every bit, in the shape [`client_get_block`](#client_get_block) `chisel_grid` returns: 16 layers from y 0 up, 16 rows from z 0 (north), 16 characters from x 0 (west) |
| `boxes` | `{from: [x,y,z], to: [x,y,z], key}`, inclusive, each 0–15 |
| `faces` | `{face, rows, depth}`: draw on one side, `rows` top first and left to right **as seen from outside that side**, each character `depth` bits deep. `up` and `down` read as a map, north at the top |

`faces` is usually the one you want. To engrave "HI" into a stone block's north side:

```json
{"x": 10, "y": 64, "z": -3, "palette": {"#": "minecraft:stone"}, "start": "#",
 "faces": [{"face": "north", "depth": 2, "rows": [
   "", "", "  ..  ..  ....  ", "  ..  ..   ..   ", "  ......   ..   ",
   "  ..  ..   ..   ", "  ..  ..  ....  "]}]}
```

The block placed is `chiselsandbits:chiseled_<material>` for the most common state's material, as
C&B chooses it. The tags C&B trusts rather than recomputes are worked out the way it would: `b`, the
most common state; `s`, which sides are solid for neighbours to cull against; `lv`, the light given
off; and `nc`, whether the block is a full opaque cube. The blob uses the compact format of numeric
state ids, which client and server share because Forge sends the server's id map at login. States
are passed through their id first, so a property an id cannot hold (a stair's `shape`) is dropped
before the write rather than reported as a mismatch after it.

`dry_run: true` builds everything and returns `blobBytes` and `commandChars` without writing. A
command block holds 32,000 characters, and a byte of blob costs about five as SNBT. Lettering in one
or two states is tens of bytes; eight states in a regular pattern measured 171 bytes (878
characters). Noise compresses badly.

#### `client_look`

Requires `permissions.allowPlayerControl`

| Argument | Notes |
| --- | --- |
| `yaw`, `pitch` | Absolute. |
| `deltaYaw`, `deltaPitch` | Relative. |
| `lookAtX`, `lookAtY`, `lookAtZ` | Aim at a world position — usually what you want. |

`lookAt*` computes the angles from the player's **eye** position. Aiming from the origin points the
camera about 1.6 blocks low.

Pitch is clamped to `[-90, 90]`; yaw is wrapped, so repeated relative turns do not accumulate without
bound.

Returns the angles **read back once the game has run with them** — two frames, because the mouse
turns the camera per frame, and one tick, because a mount clamps its rider and a server corrects a
player per tick; about 40 ms at 120 fps — with yaw as -180 to 180, and what the crosshair is now on. If the camera is no longer where it was put, the call is an error that says
where it ended up, whether the window has focus and whether the input lock is held. Writing the
rotation always succeeds; what goes wrong is something else turning the camera on the next frame —
almost always mouse movement reaching the window — and a reply that echoed the requested angles made
every screenshot after it silently wrong. [`client_input_lock`](#client_input_lock) is the remedy for
the mouse; when the player is riding, the error says so instead, since a boat allows its rider only
105° either side of its own heading.

#### `client_move`

Requires `permissions.allowPlayerControl` · `direction`, `ticks` required · optional `sprint`, `jump`,
`sneak`

Direction is relative to the camera. Use `client_look` first, then move forward.

Returns the **distance actually travelled**, which is zero if something was in the way. Check it.

20 ticks is roughly 4.3 blocks sprinting or 2.2 walking. Bounded by `limits.maxInputTicks`.

#### `client_key`

Requires `permissions.allowPlayerControl` · `key`, `keys` or `bindings`, optional `ticks`, `raw`, `rawKeys`, `listBindings`, `filter`, `hold`, `release`

The general-purpose input tool. Named bindings only: `forward`, `back`, `left`, `right`, `jump`,
`sneak`, `sprint`, `attack`, `use`, `drop`, `inventory`, `pickBlock`, `swapHands`.

Pass `keys` to hold a combination, such as `["sneak", "use"]` or `["sprint", "jump", "forward"]`.
Movement, `jump`, `sneak` and `sprint` go down one tick before any action key and stay down until it
releases. Minecraft handles clicks before it updates the player, so pressed in the same tick, sneak +
use would right-click as a player who is not sneaking yet and open the chest it was meant to place
against.

Each press of a binding or a named key also posts Forge's `KeyInputEvent`, with
`Keyboard.getEventKey()` set to its key, as a real press does, so a mod that opens its screen from that
event opens it. The reply says `keyInputEvent: true`.

Arbitrary key codes are not accepted for a normal hold. They are meaningless to a model, and could hit
any key another mod has bound.

**Raw holds.** Some mods read the keyboard themselves with LWJGL's `Keyboard.isKeyDown`, and never
see a keybinding hold. Immersive Vehicles reads every driving control that way. `raw: true` holds
the keys in LWJGL's own key state instead, and presses no keybinding. A named key holds the
key or mouse button it is bound to now. `rawKeys` names any keyboard key by its LWJGL name: `W`, `SPACE`,
`LSHIFT`, `NUMPAD8`, `F`. Up to 8 keys go down together. LWJGL refreshes that state from the
keyboard every frame, so the hold writes it back at the start of every client tick and render tick,
ahead of other mods' handlers. Raw holds release like any other: when `ticks` run out, on leaving
the world, and on an emergency stop. They also work as `client_key` steps in `client_sequence`.

`rawKeys` also takes the mouse buttons `MOUSE0` (left), `MOUSE1` (right) and `MOUSE2` (middle), so a raw
key and a raw button can be held together. A raw button is the click `client_interact` `raw: true`
makes, described there, so a keybinding on that button is pressed too. The reply's `mouse` lists each
button with the same fields, and `keysSeenHeld` says the same of the keys.

**Any binding by id.** `bindings` presses registered keybindings by their id, a mod's included:
`["key.ldic.hotbar_toggle"]`. The binding itself goes down — its pressed flag and its press counter
— so a mod reading `isKeyDown()` or `isPressed()` sees it, whatever key it is bound to, whether it
needs a modifier, or whether it is bound at all. Nothing else sharing its key is pressed. It combines
with `keys`, and state keys lead it by a tick as they do an action. The reply lists in
`pressedRead` the bindings something called `isPressed()` on during the hold; a press nobody read is
cleared at release so it cannot fire later. `listBindings: true` lists every id as
`[id, category, key]`, narrowed by `filter`.

**Holding while you look.** Calls to one instance run one after another, so a hold that returns at
its release can never be observed: a raised shield's barrier, a drawn bow or a channelled beam was
gone by the time a screenshot ran. `hold: true` presses the keys (any of the forms above) and returns
a tick later with them still down. They let go when `ticks` run out (default for a hold: the
config's `maxInputTicks`, which is also the most, so a crashed agent cannot leave a key stuck), at
`client_key {release: true}`, on leaving the world, and on an emergency stop. `release` lets go of
only what `hold` calls left down. In `client_sequence`: `key {use, hold}`, then `screenshot` and
`nearby_entities` steps, then `key {release}`.

#### `client_interact`

:material-alert: Destructive · requires `permissions.allowPlayerControl` · `action` required

`attack` is left click, `use` is right click. Acts on the current crosshair target — check
`client_looking_at` first. Reach is about 4.5 blocks in survival.

Breaking a block takes many ticks of held attack and depends on the tool held. Hold longer and
re-check rather than expecting one call to finish.

Set `sneak: true` to click while sneaking. With `use`, this places a block or uses the held item
against a block that would otherwise open or activate. Sneak leads by one tick, as in `client_key`.
For other combinations, use `client_key` with `keys`.

Returns the target before and after, plus the held item.

**Raw clicks.** Without `raw`, the attack or use keybinding is pressed, and no mouse event exists. A mod
that listens to Forge's `MouseEvent` or `InputEvent.MouseInputEvent`, or polls `Mouse.isButtonDown`,
sees nothing. `raw: true` presses the mouse button the action is bound to. Its press and release go into
LWJGL's own event queue, and the game reads them from there as it reads a person's: `MouseEvent`, then
the keybinding, then `MouseInputEvent`. `Mouse.isButtonDown` answers true for the whole hold. The
cursor does not move, and an unfocused game does not capture it.

The reply's `raw` says what became of the press:

| Field | Meaning |
| --- | --- |
| `button` | `MOUSE0`, `MOUSE1` or `MOUSE2`. |
| `pressDelivered` | The game took the press off its queue. |
| `seenHeld` | `Mouse.isButtonDown` reported the button down during the hold. |
| `cancelledByMod` | Present when a mod cancelled `MouseEvent`, so vanilla did not act on the press. |
| `cutShort` | Present when the button was let go early: `a screen opened` or `the world was left`. |

A click that opens a screen lets the button go at once, and no release is sent to that screen. `raw` is
refused, with nothing pressed, when a screen is already open, when the action is bound to a keyboard key,
or when LWJGL's mouse state cannot be reached.

!!! note "Post-action targets are brief"

    `client_look`, `client_move` and `client_interact` report their target as id, position and face
    only — enough to confirm where the camera landed or whether what you were aiming at changed.
    For the full block, with its state properties, bounding box, light levels and hardness, call
    `client_looking_at` or `client_get_block`. Those are what the detail is for; carrying it on
    every movement call made it 79% of a `client_move` response.

#### `client_use_on_block`

:material-alert: Destructive · requires `permissions.allowPlayerControl` · `x`, `y`, `z`, `face`
required · optional `hitX`, `hitY`, `hitZ`, `hand`, `sneak`, `yaw`, `pitch`

Right-click a named face of a named block with the held item, without aiming the camera: place a
block against it, open it, click a wire coil onto a connector. It runs what a real right-click on
that block runs — `PlayerControllerMP.processRightClickBlock`, so the item's `onItemUseFirst`, the
block's `onBlockActivated`, Forge's `RightClickBlock` event and the server's own reach check and
placement rules all apply. Only the ray trace that would have picked the target is skipped.

The block must be within reach of the player's eyes and must not be air. To place a block at P,
click the face of a neighbour of P that touches it.

`hitX`/`hitY`/`hitZ` are where on the block the click lands, as fractions 0–1, defaulting to the
centre of the face. Some mods pick what was clicked from this point; Immersive Engineering picks
the wire connector from it.

A placed block's facing is decided on the server from its copy of the player's rotation. `yaw` and
`pitch` are sent as a rotation packet just before the use packet and the real rotation just after,
so the server places as if the player faced that way and the camera never moves. `sneak` travels
the same way, as start- and stop-sneaking actions around the click.

Returns `result` (`success`, `pass` or `fail`), the hand that took it, the clicked block and the
block beside the clicked face before and after, and the held items afterwards.

#### `client_attack_block`

:material-alert: Destructive · requires `permissions.allowPlayerControl` · `x`, `y`, `z` required ·
optional `face`

Left-click a named block once, without aiming. In creative that breaks it. In survival it breaks
only a block that breaks instantly, and otherwise starts breaking it and stops again the next tick;
mine in survival by aiming with `client_look` and holding attack with `client_interact`.

Returns the block before and after, and `broken`.

#### `client_sequence`

:material-alert: Destructive · `steps` required · optional `stop_on_fail`

Run several client tools in one call, in order. Each step names a tool and its usual arguments and
runs through that tool's own handler, so it behaves exactly as the separate call would — ticks,
settling and permission checks included. Hand-placing one directional block was five calls (a
teleport, a slot, a look, a click, a read-back); now it is one.

```json
{"steps": [
  {"run_commands": {"commands": ["/tp @p 2000.5 7 -3.5"]}},
  {"select_slot": {"slot": 0}},
  {"use_on_block": {"x": 2000, "y": 6, "z": -1, "face": "up", "yaw": 180}},
  {"get_block": {"x": 2000, "y": 7, "z": -1},
   "expect": {"block": "realgrid:class_a_transformer_1wire"}}
]}
```

A step is an object with one key — the tool's name, with or without `client_` — whose value is the
tool's arguments. It may add:

- `expect`, checked against the step's result. Only the keys given are checked. Keys may be dotted
  (`mainHand.item`); `"*"` means present with any value and `null` means absent;
  `{"$contains": "x"}` and `{"$notContains": "x"}` test a string by substring, which is how to ask
  whether held-item NBT has a tag. A tool that answers in text only (`key`, `send_chat`) is
  checked as `{"text": "..."}`.
- `quiet: true`, which leaves a passing step's result out of the reply.

A `screenshot` step saves its frame and returns the path, never inline. It is how to catch a frame a
few ticks into an animation: `use_on_block`, then `wait {ticks: 6}`, then `screenshot {from, look_at,
settle_ms: 0}` shoots a door mid-swing, which a separate `client_screenshot` call arrives too late for.

A step fails when its tool reports an error or an expectation does not match. By default the
sequence stops there and returns `nextIndex`; `stop_on_fail: false` runs on. The first failure
is repeated at the top of the reply as `firstError`, so a loop that reads only each step's
`result` cannot miss it, and is sent as a warning log message, which the orchestrator app shows
under the game's messages. A step the client was too busy for keeps its `busy` block beside its
`error`. A click that was delivered and then left the client busy (a world starting) is not a
failure: it passes with `clientBusy` (see `client_gui_click`). Progress counts finished steps and names the one running; the last
report sums up the run (`21 ran: 20 passed, 1 failed`). Every step is checked
before any runs — the tool exists and may be a step, and every argument is one it declares — so a
misspelt argument in a late step changes nothing.

Steps can be the input, GUI and read tools: `select_slot`, `look`, `interact`, `use_on_block`,
`attack_block`, `key`, `move`, `fly`, `view`, `send_chat`, `run_commands`, `command_block_run`,
`set_block_nbt`, `chisel_block`, `wait`, `get_block`, `get_blocks`, `looking_at`, `player_state`,
`inventory`, `nearby_entities`, `read_chat` and the `gui_*` tools. Not the world lifecycle,
screenshots, profiling, or `client_sequence` itself.

Progress is reported per step, and a step's own progress — a long `client_wait` — is folded into
it, so a long sequence keeps itself alive through the orchestrator. One call stops starting steps
after about three minutes and returns `nextIndex`.

#### `client_input_lock`

Requires `permissions.allowPlayerControl` for `set` · `op` `set` (default, with `locked`) \| `status` \| `wait` \| `join` · optional `seconds`, `reason`, `exclusive`, `force`, `waitSeconds`, `token`, `agent`

Holds the human's own keyboard and mouse out of the game so a stray movement cannot disturb what a
model is doing. While locked, nothing from the physical keyboard or mouse reaches the game — no
camera movement, no clicks, no keys, no pause menu, and no auto-pause when the window loses focus.
MCMCP's own input tools are unaffected.

The OS cursor is not captured while locked (except on macOS), so the human can use the rest of their
desktop meanwhile — and a client that hangs mid-task cannot trap the cursor inside a frozen window.
The game otherwise still believes it has the mouse, so held-attack mining through `client_interact`
keeps working. Releasing the lock captures the cursor again if the game window is in front, and
otherwise waits for a click in it.

Three things release it, and a model cannot suppress any of them:

- **Pressing Escape twice** within about three quarters of a second. A single press does nothing.
- **Expiry.** `seconds` defaults to 300 and is capped by `limits.maxInputLockSeconds` (default 1800).
  Locking again before it runs out extends it.
- **Leaving the world**, and anything that stops MCMCP ticking. The blocking is work done every
  tick rather than a state the game is put into, so nothing can strand the input.

The lock says so on screen and in chat when it engages. Check `locked` in a later result rather than
assuming you still hold it — nothing notifies a model when a human takes it back.

**Several agents on one client.** The lock records which agent took it: through the orchestrator,
the agent connection a call came from (see [the orchestrator guide](../guide/orchestrator.md)), and
for a direct client, its session.

- `op: "status"` reports `{locked, holder, yours, exclusive, secondsLeft, reason}`, and
  [`client_runtime_info`](#client_runtime_info) carries the same as `inputLock`.
- `op: "wait"` returns once the client is free or the lock is yours, or after `waitSeconds`
  (default 60), with `free` saying which.
- `exclusive: true` keeps the others off: while it is held, every other agent's client tool that is
  not read-only — movement, clicks, GUI input, commands, screenshots, which can move the player — is
  refused with a `busy` tool error naming the holder, with `retryAfterMs`. Read-only tools still
  answer. Another agent's lock or release is refused too, unless it passes `force: true`, which is
  for a lock known to be abandoned.
- **Your own second connection.** A script that drives the client over a connection of its own (a
  direct HTTP session beside the agent's) is another caller, and an exclusive lock refuses it like
  anyone else. Taking an exclusive lock returns a `token` (`op: "status"` shows it to the holder
  again). The script calls `client_input_lock {op: "join", token: "..."}` once and is then let
  through until the lock ends, extensions included. It cannot set or release the lock, and its
  status shows `joined: true`. The holder's status counts `joinedConnections`.

#### `client_select_slot`

Requires `permissions.allowInventoryChanges` · `slot` 0–8

Do this before using an item or placing a block. Returns what is now held.

#### `client_fly`

Requires `permissions.allowPlayerControl` · optional `enabled` (default `true`)

Starts or stops creative flight, as double-tapping jump does, and stops the player in place. Teleport
to a ceiling, a facade or a sign out of reach from the ground, then fly, and the player hovers there
instead of falling. Before this, reaching a nine-block ceiling meant placing a barrier under every
spot the player stood on and removing it afterwards.

This works on servers that block `/fly`. The server honours the abilities packet whenever the player
is *allowed* to fly, and that permission comes from the game mode (creative or spectator), not from
a plugin command. A survival player is refused without anything being sent. Flight ends by itself
when the player lands.

### Debugging

#### `client_screenshot`

Requires `permissions.allowScreenshots` · optional `name`, `inline`, `max_dimension`, `from`,
`look_at`, `yaw`, `pitch`, `fov`, `fullbright`, `hideHud`, `settle_ms`, `refresh`, `remoteCamera`, `bringPlayer`, `bringWaitSeconds`, `burst`, `crop`, `views`, `notifyMods`, `agent`

Saves a PNG under `screenshots/` and returns the absolute path plus a `resource_link`.

**Other mods are not told.** MCMCP writes the file itself and does not post Forge's `ScreenshotEvent`,
so a mod that copies every screenshot to the clipboard (LoliASM's `copyScreenshotToClipboard`) leaves the
person's clipboard alone. `notifyMods: true` saves through the game instead, for a mod that should
handle the picture; it applies to every frame of `views` and `burst`. A person's own F2 is unchanged.

**More perspectives.** One perspective is the default. `views: [{from, look_at | yaw/pitch, fov?,
fullbright?}...]` (up to 31) adds more. Each is captured as its own frame (`<name>_2.png` onwards), with
this call's own view as frame 1. They are tiled into contact sheets of up to 9 frames, each no larger
than `max_dimension`, every frame labelled with its view's number. Up to 9 frames make one sheet,
`<name>_sheet.png`; more go on `<name>_sheet_1.png`, `<name>_sheet_2.png` and so on, all from one call
and, with `bringPlayer`, one trip. Several angles of a build are then one image and one call, rather
than a turn and a full-size image each. Returns `sheets` (each sheet's `path`, `frames`, `views` and
size), `sheet` and its size for the first, `frames` (paths) and `approximateTokens` for them all;
`inline: true` includes every sheet. More than 31 views is refused before the player is moved. Not
with `burst`. When no view was captured the call is an error, never a reply without a sheet.
A view that was captured but shows nothing stays on the sheet and is named in `blankViews`
(`[{view, why}]`, `why` being `"no terrain drawn"` or `"one dark colour"`), with a `warning` saying
how many; before #245 a frame of sky only went on the sheet with nothing said. `sectionsDrawn` lists
each view's drawn-section count by view number (`[152, 0]`; `null` for a view that failed or gave
no count, as a view from where the player stands does), and is left out in a game where the count
cannot be read.
With `bringPlayer`, the player is taken to the call's own camera once and held there until every
view has rendered, then brought back once. Before each extra view, the player is moved on to that
view's camera, under the same trip and lease, when this client does not yet hold the chunk under the
camera or it lies farther than the render distance reaches from where the player stands. A client
that is slow to be sent chunks therefore no longer fails a view 150 blocks off as "a chunk this client
does not hold". A view's own `bringPlayer: false` keeps the player where they are for it, and `true`
always moves them. `playerStoodAt` lists, per view, where the player was when it was drawn (`hopped`
when they were moved for it, view 1 included), and `hops` counts the moves, the one out to the first
camera included. A move that fails is listed in `failed` for that view, and the next view moves the
player again. A view that fails is listed in `failed` with its error, and the sheets are made of the
frames that rendered, rather than the whole call failing. If the return home fails, the call is an
error that still lists the sheets.

**While a world starts or stops.** The client thread draws no frame and runs no task for the seconds
the integrated server takes to start or to save and stop. A screenshot that lands then is a busy tool
error, not a bare timeout: it says the client is busy (`busy.clientBusy`: `world loading` or `world
stopping`, `busy.reason: "client_world_changing"`) and that nothing was captured, with
`busy.retryAfterMs`. Wait with `client_wait` (`worldLoaded`, or `screenOpen` for the main menu after a
leave) and take it again. Inside a `client_sequence` the failed step carries the same `busy` block.

**A burst.** `burst: {count, interval_ticks}` saves `count` frames (2-32), one every `interval_ticks`
(1-40, at 50 ms a tick) from the first, as `<name>_1.png` onwards, and returns `shots`: each one's
`path` and `atMs`, when after the first it was actually taken. A slow capture delays the next frame
rather than shifting the rest. Every other argument applies to each frame. Not with `inline`.

**A crop.** `crop: [x, y, width, height]` keeps only that part of the frame, in pixels, or as
fractions of it when all four are 0-1 (`[0.25, 0.25, 0.5, 0.5]` is the middle quarter). It is saved
beside the full frame as `<name>-crop.png` and returned as `path`, at full resolution, with
`crop.rect`, the frame's size and `crop.fullPath`. An image is charged by area however it is read,
inline or from the file, so the part under test costs a fraction of the frame and loses nothing.

**A view without moving the player.** `from: [x, y, z]` renders the frame from that eye position,
aimed at `look_at: [x, y, z]` or by `yaw`/`pitch`, without the HUD, hand, chat, open screen or
MCMCP's banners. Nothing changes on the server, so other players see nothing. The client can only
draw chunks it holds; a camera beyond them is a remote camera (below). The tool waits up to `settle_ms`
(default 5000) for the chunk meshes around the new viewpoint to be built. `view.meshesSettled` in
the result says whether they were. Settled means the client holds the chunks within two of the
camera's and its build queue has stayed empty across frames after they arrived; an empty queue alone
is not enough, since chunks still on their way from the server are not queued yet. When some never
arrived, `view.chunksMissingAtCamera` says how many. Chunks a remote camera asked the server for and
was not sent (never generated, terrain never populated, or not loaded) are not waited for, since they will not come:
`view.chunksNotSentAtCamera` says how many of the camera's were left out that way, and the frame shows
a gap there.

An empty queue is not enough for another reason too: when the renderer's grid follows the camera, every
section it moves is left with no mesh and nothing queued to build it. So every view, once the grid
stands at its camera, queues the sections the move left unbuilt (`view.remeshedSections`), again if
the grid moves after, and counts as settled only after that. This is what draws a view near the
player correctly after a far view of the same call: a contact sheet's frame at home after a remote
frame was a strip of terrain in a void. A sheet's view without `from`, after a remote view, waits for
the same round the player.

Nor does the queue hold a section that is being compiled at that moment (#275). With OptiFine that is
every section near the camera, so a room of slow blocks settled at once with nothing built round it,
and the frame was sky only from some points and complete from others, whatever `settle_ms` was. The
view now also waits until no section it can build is without a mesh. One that stays so for two seconds with
nothing queued is queued again. If some never finish, `view.meshesSettled` is `false` and
`view.sectionsUnfinished` says how many.

`hideHud: true` does the same for an ordinary shot from the player's eyes, as F1 does. Setting
`hideGUI` alone is not enough: vanilla still draws the whole in-game overlay, chat included, whenever
a screen is open. So for the capture the overlay and the open screen's drawing are cancelled outright,
and put back with everything else before the call returns.

A frame that comes out one dark colour carries a `warning`, in its text and structured result: it is
almost never the scene. The file is kept; check it before trusting it.

A view that drew no terrain is said so too (#245). `view.sectionsDrawn` is how many chunk sections the
frame drew terrain from (F3's "C:" count: sections in view whose mesh holds anything). At 0 the frame
is sky and nothing else: `view.blank` is `true`, and the `warning` says so, with what the view's own
counts suggest (chunks the remote camera was not sent, chunks missing at the camera, meshes not
settled). The file is kept; a camera aimed at open sky on purpose gets the same warning. In a game
where the renderer's count cannot be read, `sectionsDrawn` is left out and no frame is called blank. This is read
from the renderer after the frame, rather than guessed from the picture: a sky is a gradient, not one
colour.

Before a `from` view is given up as blank it is drawn once more with every section in front of the
camera shown, not only those the renderer reaches from it through open air (`view.cullingOff`). If that
draws nothing too, `view.cameraSection` says how the section the camera stands in was: `chunkLoaded`,
`mesh` (`built`, `empty` when it has nothing to draw, `queued`, `unbuilt`, or `none` outside the
renderer's grid) and `inView`, whether the renderer had it on its list to draw. An `empty` mesh with
the chunk loaded is a camera in open air, looking at sky. A contact sheet's `blankViews` entries carry
the same `cameraSection`.

A settled mesh can still lack the blocks a tile entity renderer draws (signal heads, chests, signs):
a chunk the client was just sent can compile before its tile entities exist, and then draws without
them until it is rebuilt. So the capture then checks every tile entity with a renderer in draw
distance of the camera against the renderer's lists, rebuilds the chunks of any missing, and lets
them settle again. `view.tileEntities` reports `inRange`, `drawn`, and `rebuilt`, `missing` and
`missingAt` when there were any.

**A view beyond the chunks this client holds: the remote camera** (#244). When the client lacks the
camera's chunk, one of the chunks within two of it, or the chunk it looks at, the server streams that
place's chunks to this client for the shot, as if a second viewer stood there
([`server_camera_chunks`](#server_camera_chunks)), and the frame is drawn from them. The player is
not moved, no [`server_player_lease`](#server_player_lease) is taken or checked, and the person
watching through the player sees nothing change. What is streamed is the camera and what it looks at
with three chunks round them, within the client's render distance of the camera, up to 289 chunks (17
x 17); when that is more, the seven chunks square round the camera and the fifteen round the subject.
The outer ring never draws: a section more than 24 blocks from the player is built only once its four
neighbouring chunks are loaded. The call waits for the streamed chunks to arrive, then for their
meshes to settle as for any `from` view.

Once the frame is taken, the chunks the stream added are dropped again, through the server, which
leaves alone any the player has since come within view of; when the server cannot be asked, the client
drops only those well beyond the server's view distance of the player. This runs however the call
ends, cancelled or failed. Chunks the client held before are kept, fresh. Then the player's own
sections, left unbuilt by the renderer's grid going to the camera and back, are queued for building
(`sectionsRemeshedAtHome`), so the player's view is not left void.

`view.remoteCamera` reports `chunksStreamed`, `ms`, `dropped`, `entitiesShown: false`, and any `notSent` (chunks the server
did not send; `ungenerated` of them never generated, `unpopulated` of them generated but with terrain
never populated, which the server sends nobody, the rest generated but not loaded, and `loadRefused`
when the player has no `load` access, so only chunks the server had loaded could be sent), `unlit`
(chunks sent whose light the server had not computed yet: their blocks are right, their shading may
not be), `notArrived`, `keptWatched` and `leftHeld`. A contact sheet or a
burst streams once per place and drops once, at the end, and its result carries one `remoteCamera`
for the whole call; a view whose chunks an earlier view of the same call streamed says `reused`.

The counts add up: `chunksStreamed + unlisted = dropped + keptWatched + leftHeld + alreadyHeld +
goneWithWorld`. `chunksStreamed` counts distinct chunks put on the client, once each, where two views
or a view's two boxes overlap; a chunk dropped part way through a sheet and streamed again counts
again. The rest are named only when not 0: `alreadyHeld`, sent fresh but held by the client before
and so kept; `keptWatched`, kept by the server because the player is being sent them; `leftHeld`, too
near the player to drop without the server; `unlisted`, sent by a stream that failed part way
without listing them, and dropped; `goneWithWorld`, let go with the world when the player left or
changed dimension. `countsUnbalanced: true` would mean a bug in this counting.

When the server has nothing to send for the camera's own chunk, the view is refused saying why, with
the counts and what to do: give the player `load` access, pass `bringPlayer: true`, or pregenerate
with [`server_pregen_chunks`](#server_pregen_chunks). `view.remoteCamera.cameraChunkNotSent` is
`true`, and `cameraChunkWhy` is `neverGenerated`, `unpopulated`, `beingSent` (left to the server's
own view of the player, and not arrived yet), `notLoaded`, or `unknown` when the
server's MCMCP is older and does not say. A chunk the server holds with its terrain populated is sent
whether or not the server has ticked it yet (#245): a built chunk the camera's own stream had just
loaded used to be withheld and reported as never generated. In
a contact sheet that view's entry in `failed` carries the same message and its `remoteCamera`.
Entities are not streamed (the server sends them by distance from the player), so item frames,
paintings, armour stands and mobs are missing from a remote frame. The chunks are a snapshot: blocks
that change during the call are not sent. In singleplayer the integrated server streams in the same
way. A server whose MCMCP has no `server_camera_chunks`, a server without MCMCP, or a player without
companion `read` access cannot stream: the view is then taken as before, refused if its camera is in
a chunk the client does not hold, and `view.remoteCamera.unavailable` says why. `remoteCamera: false`
turns it off.

**Moving the player instead.** `bringPlayer: true` moves the player to the camera first, so
the chunks there load, waits for them, captures, and puts the player back where they were, facing the
same way and flying or not as before. Where they started is taken once, before the first move, and
the trip always goes back there (#235): the result says `startedAt`, `hops` (moves made, the first
included), `returnedHome` and, when they are home, `playerReturnedTo`. These are at the top level of
the structured result, for one shot and a contact sheet alike, and also when the shot itself was
refused after the trip; a single shot keeps a copy under `view`, where it had them first. A move out that the server
started and had not finished when it answered, or never answered, may still be made later, so the
player is sent home behind it before the call reports its failure. Back home, the render sections the
move left with no mesh are queued for building (`sectionsRemeshedAtHome`), so the world is drawn
round the player without F3+A (#242; see `client_reload_chunks`). The return is retried; if
it still fails, the error says the player was left at the camera, and the next
`bringPlayer` call returns them to where they started, as long as nothing moved them meanwhile. When
the server answers that the player's other calls fill `companion.maxConcurrentCalls`, the trip keeps
asking instead of failing: the way out for what is left of `bringWaitSeconds`, the way home for a
minute an attempt. The move is the server's own
teleport: the integrated server's in singleplayer, and `server_teleport_player` over the companion on
a remote server, which needs the player's companion `write` access there. It needs creative or
spectator mode, because the player hovers at the camera, and a survival player put in the air is
kicked for flying. While the game window has focus it is refused unless the agent holds
[`client_input_lock`](#client_input_lock), since then a person may be the one playing.

Several agents can share one player, so `bringPlayer` takes the player's
[`server_player_lease`](#server_player_lease) for the trip and gives it back afterwards. While another
agent holds it (linking devices, or its own far photo), the call waits its turn in line, up to
`bringWaitSeconds` (default 30, at most 120), and `view.waitedForPlayerMs` and `view.waitedFor` say
how long and for whom. An agent that already holds the lease is never made to wait for itself.

**One screenshot at a time.** The camera, full-bright and a brought player belong to the whole
client, so `client_screenshot` calls on one client take turns, in the order they asked: each holds the
client for its whole call, trip and every view of a sheet included, and a plain shot waits too. Two
sub-agents sharing one connection once took `bringPlayer` shots at the same moment; one set its
camera over the other's mid-settle, and each got the other's frame. A waiting call sends progress so
it is not given up on, and is refused after its `bringWaitSeconds` plus 30 s. If the view standing at
capture is not the one the call set up, it returns an error, never another view's frame.

Sub-agents of one client share its connection, so they are one caller to the lease and to
`client_input_lock` unless they say otherwise. `agent: "<a short name>"` on `client_screenshot` and
`client_input_lock` makes each its own caller, so a lock or a lease is held by that agent alone.

**Stale views.** A client can still hold a chunk the server stopped sending it changes for, past the
server's view distance from the player, and a `from` view there showed a street of new houses as
bare grass, and two open doors closed. So on a remote server a `from` view (without `bringPlayer`,
and not a remote camera, whose chunks come fresh from the server) first has the server send those
chunks again, through
[`server_refresh_chunks`](#server_refresh_chunks): the camera, what it looks at and 40 blocks round
them, or the eleven chunks square round the subject when that is more. `view.refreshed` reports
`resent` and any `notSent`. `refresh: false` skips it.

When that could not be done (no companion access, a server without the tool, chunks the server has
not loaded and may not load for you), the view gets `view.stale: "possible"` and a `staleReason`,
and the result's text carries the same as a `WARNING`. The view distance is then the server's own if
it answered, and otherwise vanilla's 10 is assumed and the reason says so.

**The player's own overlays.** Vanilla draws the in-block, underwater and on-fire overlays over the
whole frame from where the player is, not from where the view is drawn. With `bringPlayer` the
player hovers at the camera, so in a room their head is in the ceiling, and interior frames came back
one dark colour. Those overlays are not drawn in a `from` view.

**`fullbright: true`** lights everything for this one frame, for night and interiors, without
touching world time. It raises gamma and gives the player night vision on this client only, with
no particles or icon, taken off again unless they already had it: OptiFine's custom lightmaps and
shaders ignore gamma but honour night vision. The result says `fullbrightApplied` and
`darkestLight` (0–255, how bright a cell with no light at all was drawn), so a fullbright that
did nothing shows. **`fov`** sets the field of view (10–130) for the frame.

All of these are put back in the same client-thread task that reads the frame, so the player never
sees a frame from the detached camera. If the call dies first, they are put back within a minute
anyway.

**Not inline by default.** An inline frame costs a model roughly `width × height / 750` tokens, spent
whether or not it ends up looking at the picture. Pass `inline: true` when it needs to see the frame.

**`max_dimension` caps what that costs.** It bounds the long edge of the inline copy only — the file
on disk is always full resolution. Without it, the price of a screenshot is set by however large the
player dragged the game window, which is not a property of the question being asked.

| Long edge | Approximate tokens | Good for |
|---|---|---|
| 640 | ~550 | Which screen is open, roughly where the player is looking |
| 1280 (default) | ~1,230 | Reading GUI labels and the F3 overlay |
| 1568 | ~1,850 | Fine detail — and the ceiling |

Above 1568 nothing is gained: the image is downscaled to that before it reaches the model either way,
having been paid for in transfer the whole distance. The tool clamps to it regardless of what is
asked for. Scaling is done in halving steps so small text survives the reduction.

The result reports `capturedWidth`/`capturedHeight`, the `inlineWidth`/`inlineHeight` actually sent,
and `approximateImageTokens`, so the cost of the size chosen is visible in the response.

Captures the last rendered frame, so open GUIs, chat and the F3 overlay all appear.

**A missing file is an error, never "saved".** If the frame cannot be written, the call is an error
that says why. With `notifyMods`, the game's own save can fail, or a mod can cancel it; the tool then
writes the frame itself, and the result's `fallback` says why the game's save failed. If a mod's handler
moved the file elsewhere, the result gives the real path and `redirected: true`, and has no resource
link, because the link resolves only under `screenshots/`.

#### `client_screen_stats`

:material-eye: Read-only · requires `permissions.allowScreenshots`

| Argument | Type | Notes |
| --- | --- | --- |
| `count` | integer 1–600 | Default 20. How many reads. |
| `interval_ms` | integer 0–5000 | Default 0: every rendered frame. |
| `x`, `y`, `width`, `height` | integer | Crop, in window pixels from the top-left, as in a screenshot. Default: the whole window. |
| `threshold` | number 0–255 | Default 8. Luminance difference that counts as a change, between consecutive reads (`steps`) and from the first (`changed`). |
| `output` | `summary` \| `samples` | Default `summary`: the figures only. `samples` also returns every read, as arrays. |
| `per_channel` | boolean | Default false. With `samples`, also mean red, green and blue per read. |

Reads the rendered frame repeatedly and returns each read's mean brightness — no image is saved or
sent. This is for effects too short for a screenshot to catch reliably: a strobe lit for 75 ms of
every second, a flicker, a light that should blink. Screenshots taken back to back land 100–250 ms
apart, so whether a burst hits the flash is luck; this reads at the frame rate.

```json
{"region": {"x": 600, "y": 300, "width": 200, "height": 200}, "reads": 60, "spanMs": 995,
 "minLum": 31.2, "maxLum": 188.4, "meanLum": 44.0, "maxDeltaFromFirst": 157.2, "changed": 5,
 "maxStep": {"delta": 157.2, "ms": 516, "from": 31.2, "to": 188.4}, "steps": 2,
 "firstSteps": [{"ms": 516, "from": 31.2, "to": 188.4}, {"ms": 600, "from": 186.9, "to": 31.5}]}
```

**A flicker is a step.** `changed` and `maxDeltaFromFirst` compare each read with the first, and a
moving camera drifts away from its first frame, which hides a one-frame dip inside the drift.
`maxStep` is the largest change between consecutive reads, `steps` counts those over `threshold`,
and `firstSteps` lists the first five. With `output: "samples"` the reads come back as
`"samples": {"ms": [...], "lum": [...]}`, which is still several kilobytes for a few hundred reads.
Ask for them only when the summary is not enough.

**Crop to the effect.** Averaged over the whole window, a small light is diluted by everything else
in view and may not cross the threshold at all. Luminance uses Rec. 709 weights on the stored
values — a relative brightness for spotting change, not a photometric measurement. Regions larger
than 250,000 pixels are averaged on a grid. One call may take at most 60 seconds.

#### `client_gui_state`

:material-eye: Read-only · no arguments

Whether a GUI is open and which one, window focus, whether a world is loaded, display size, and how
many synthetic key holds are still in flight.

`inGameFocus` is Minecraft's own flag: whether the game, rather than a screen, takes the mouse.
`windowFocused` is whether the window is actually the one in front. They differ for a client launched
in the background, which Minecraft can believe is focused until somebody clicks into it.

Call this when an input tool appears to have had no effect — an open GUI swallows movement keys.

`startupQuery` appears while Forge is asking something before a world can load: whether it is a
yes/no question or a notice, its text (first 2,000 characters), the buttons, and how to answer.
See `client_world_load`.

#### `client_read_chat`

:material-eye: Read-only · optional `lines`, `filter`

The rolling 300-line buffer of received chat: command output, other players, death messages, and
anything mods print to chat. This is how you see the result of `client_send_chat`.

| Argument | Type | Notes |
| --- | --- | --- |
| `lines` | integer 1–300 | Default 50. How many of the newest lines to return. |
| `filter` | string | Case-insensitive substring. Only matching lines are returned, the newest `lines` of them. |

You get the **newest** lines, the oldest of them first, so the latest line is the last one. The
filter is applied before the cut: `lines: 5` with a `filter` is the five newest matching lines, not
the matches among the five newest.

Each line reads `[HH:MM:SS] message`. Anything that is not ordinary player chat is tagged after the
time — `(SYSTEM)` for command output and server messages, `(GAME_INFO)` for the action bar, and
`(LOCAL)` for lines this client printed itself, such as a client-side command's output, which no
chat packet carries.

Returns text only, opening with `# N of M buffered line(s)`, then which lines they are
(`: the newest, oldest first`, or `: the newest of K matching, oldest first` under a filter). There is no structured form, for the
reason given under [`game_read_log`](#game_read_log).

#### `client_sounds`

:material-eye: Read-only · optional `filter`, `recentSeconds`, `waitFor`, `timeoutMs`

The sounds this client is playing now and what happened to sounds recently: `requested` (the game was
asked to play it, even when muted), `started` and `stopped`. Each has its sound id, category, volume,
pitch, position, whether it repeats and its class. It is how a muted client's sounds are checked:
at `sound_master` 0 nothing is played, so vanilla and Forge sounds show only as requested, and the reply
says so in `note`. Immersive Vehicles plays its sounds on OpenAL itself; they are read from it and show
as playing either way (`immersiveVehicles` says whether that was possible). Other mods that drive
OpenAL themselves are not seen.

- `filter` keeps only sounds whose id contains the text, ignoring case.
- `recentSeconds` (default 30, at most 600) is how far back events are listed, the newest 100 at
  most (`recentDropped`).
- `waitFor` blocks until a sound whose id contains that text is requested or starts, up to
  `timeoutMs` (default 10,000, at most 60,000); `conditionMet` says whether it came.
- `masterVolume` is in every reply.

#### `client_runtime_info`

:material-eye: Read-only · no arguments

Frame rate, heap usage, render distance, graphics settings, and the game and screenshot directories.
Roughly what F3 shows.

`memory.offHeap` reports **direct buffer** memory: `directUsedMb`, `directBuffers`, `directMaxMb`
and `directUsedPercentOfMax`. Minecraft's vertex buffers, LWJGL's scratch buffers and Netty's pools
live outside the heap, in a pool with its own ceiling. A client drawing a very dense chunk section
has died with `OutOfMemoryError: Direct buffer memory` while its heap had room to spare, so watch
this figure in stress tests, not only the heap. `directMaxFrom` says where the ceiling came from:
`-XX:MaxDirectMemorySize` when it was set, otherwise HotSpot's default, the maximum heap size.

Also `process`, with this game's `pid`, `startedAt` and `uptimeSeconds`:

```json
{"pid": 28056, "startedAt": "2026-09-11T08:14:02Z", "uptimeSeconds": 412}
```

!!! warning "If a freshly built change appears to have done nothing, check `startedAt` first"

    MCMCP's ports are fixed, and the game that bound them keeps them. A Gradle `runClient` forks its
    own JVM, so stopping the Gradle task leaves the **game** running and still holding `clientPort`.
    The next `runClient` produces a second game that cannot bind — and every call keeps reaching the
    first one.

    Nothing reports an error. The endpoint answers normally; it is just answering from the previous
    build. Two clients launched from one directory are identical in every other field MCMCP reports:
    same instance id, same game directory, same mod version. `pid` and `startedAt` are the only
    fields that tell them apart, and `mcmcp_instances` carries them too.

    [`client_quit`](#client_quit) is how to avoid getting there — stop cleanly, relaunch, re-measure.
    When a client has stopped responding and cannot be asked to quit, the pid is what you kill.

#### `client_reload_resources`

No arguments

One reload per 30 s; a second call inside that is refused with `busy.retryAfterMs`.

Reloads every client resource from disk — textures, models, sounds, language files and shaders —
exactly as F3+T does. The only way to re-run a mod's resource-reload listeners without restarting
the game, which is what makes it useful for iterating on shaders.

Starts the reload and does not wait for it: a full reload takes seconds and grows with the pack, so
blocking would report a timeout for a reload that is going fine. The game thread is busy throughout,
so the next tool call queues behind it and returns once the reload has finished.

### Performance

A block draws one of two ways, and only one can be timed per block. A **tile entity renderer** is
called once per block per frame through a public map, so it can be wrapped and attributed to a
position — [`client_profile_rendering`](#client_profile_rendering). A **baked model** is compiled
into its chunk's vertex buffer and drawn with everything else in the chunk; there is no per-block
call to time. Its cost appears as `terrain` and `updatechunks` in
[`client_profile_sections`](#client_profile_sections), and the way to measure one is the blunt one:
[`client_frame_stats`](#client_frame_stats) before and after placing a few hundred.

**A throttled client.** A client in the background can be held to a few frames a second, and a
profile taken then measures the throttle: its per-frame figures can look fine while its FPS and
percentiles mean nothing. `client_frame_stats` and `client_profile_rendering` carry the
[`window`](#client_player_state) block, and they, `client_profile_sections` and a client-side
`game_cpu_sample` carry a `warning` when the client was throttled at any point in the window they
measured. They also say how much of it: `unfocusedFraction` and `throttledFraction` are the share
of the measurement the window spent in the background or under 20 fps. `client_frame_stats` gives
them per window too. `keepAwake` raises only the frame-limit setting, which is how FPS Reducer
throttles. A background cap set any other way still applies: one was seen holding a client at
10 fps with its limit at 260, from a source not yet pinned down (possibly a renderer mod, the
graphics driver or the OS). It raises `renderWork` as well, so discard a throttled sample rather
than adjusting it.

#### `client_frame_stats`

:material-eye: Read-only

| Argument | Type | Notes |
| --- | --- | --- |
| `sample_seconds` | integer 0–30 | Default 0: report history. Otherwise measure a fresh window. |

FPS, the 1% low, and the frame-time distribution, for the last 5 seconds and last minute — or, with
`sample_seconds`, for exactly that window from now. Hold the camera still on the scene under test.

```json
{"sampled": {"fps": 120.1, "low1PercentFps": 87.7, "framesOver50Ms": 0,
   "frame":      {"samples": 360, "meanMs": 8.33, "medianMs": 8.33, "p95Ms": 9.8, "maxMs": 11.87},
   "renderWork": {"samples": 360, "meanMs": 1.37, "medianMs": 1.34, "p95Ms": 1.67, "maxMs": 4.39}},
 "settings": {"fpsLimit": 120, "vsync": true, "renderDistanceChunks": 12}}
```

!!! tip "Compare `renderWork`, not `fps`"

    `frame` is the interval the player sees, and it includes the frame limiter's wait. In the
    example the client is capped at 120, so `frame` reads 8.33 ms whether drawing took one
    millisecond or seven — a change that tripled render cost would not move it. `renderWork` is
    the CPU time spent drawing each frame and moves regardless. It is the number to compare before
    and after a change.

`low1PercentFps` is the mean of the slowest 1% of frames, as a rate: an average of 140 with a 1% low
of 20 is a game that hitches. When `framesOver50Ms` is not zero, `ofThoseDuringGc` says how many of
those frames coincided with a garbage collection, as [`server_tick_stats`](#server_tick_stats) does
for ticks.

#### `client_profile_sections`

:material-eye: Read-only

Same arguments and output as [`server_profile_sections`](#server_profile_sections), for the frame:
client tick, `terrain`, `updatechunks` (chunk rebuilds), `entities`, `blockentities`, `particles`,
`gui` and so on, as share of the frame and approximate milliseconds per frame.

The client only profiles while the F3 pie chart is on screen, and re-decides every frame — so this
turns F3 and the chart on for the duration and restores them afterwards. They will appear in any
screenshot taken meanwhile, and drawing F3 inflates the `gui` section.

A mod that skips its own `startSection` while profiling is off and still calls `endSection` (MTS
does) pops an empty section stack, which crashed the client. The profiler's stacks are guarded
before the profile starts: such a call is ignored, and the result's header counts them in a `NOTE`,
since the sections around them may be misattributed. With OptiFine loaded and no `terrain` section in
the tree, a second note says OptiFine replaced parts of the profiler. `display_update` is the buffer
swap, which includes waiting for vsync or the GPU; use `client_profile_rendering` or `game_cpu_sample`
for where the frame goes.

#### `client_trace`

:material-eye: Read-only

| Argument | Type | Notes |
| --- | --- | --- |
| `target` | string | `player` (default), `riding` (what the player rides), or an entity id. |
| `per` | `tick` \| `frame` | Default `tick`. |
| `samples` | integer | Default 200; at most 2,400 ticks or 7,200 frames, and two minutes. |
| `velocity` | boolean | Tick only: also record `motionX/Y/Z`. |
| `angleThreshold` | number | Degrees an angle's step must pass to be listed. Default 30. |
| `positionThreshold` | number | Blocks per sample² a change of velocity must pass. Default 0.25. |
| `output` | `summary` \| `columns` | Default `summary`. `columns` adds every sample inline, up to 2,000. |

Records a pose on every client tick, or every frame, in the game, so no sample is missed, and returns
what is odd about it rather than the run. For each column: the largest step and the tick it was at,
how many samples passed the threshold, the first 20 as `[tick, step]`, and `everyTicks` when most of
them recur at one interval — a server correction every fifth tick says so. The full trace goes to a
CSV under `mcmcp/dumps`, named in `file`.

**Raw yaw.** Yaw is `rotationYaw` as stored, not wrapped as snapshots report it. Wrapping maps x and
x + 360 to the same angle, which hides the one-tick whole-turn jump vanilla interpolates into an
on-screen spin, and turns every crossing of ±180 into a fake 359.9° step. Positions are judged on
change of velocity, so steady motion is not an outlier and a kink is.

**Frames.** `per: "frame"` samples the camera as drawn, from Forge's `CameraSetup` after every mod has
changed it: `cameraYaw` (Forge's convention, the entity's yaw + 180), `cameraPitch`, `cameraRoll`,
with the target's interpolated position, its raw yaw and the partial tick. Roll is otherwise
invisible to an agent.

#### `client_profile_rendering`

:material-eye: Read-only

| Argument | Type | Notes |
| --- | --- | --- |
| `duration_seconds` | integer 1–30 | Default 5. |
| `warmup_seconds` | integer 0–15 | Default 0. Run the timers this long first and discard it. |
| `top` | integer 1–1000 | Default 15. Rows per list; each is roughly 100 bytes of response. |
| `offset` | integer | Default 0. Skip this many of the costliest rows, to page. |
| `type` | string | Only rows for this block or entity id. |
| `x`, `y`, `z`, `radius` | integer | Only rows within `radius` blocks of the point on each axis (a box). All four together. |
| `min_micros` | number | Only rows costing at least this many µs per frame. |
| `gl_finish` | boolean | Default false. Wait for the GPU around each renderer call. |

Times every tile entity renderer and entity renderer call and reports the most expensive blocks and
entities in view, with position, and totals by type with the renderer's class. **This is the tool
that names the block or entity behind a slow frame.** Costs are microseconds per frame; at 60 FPS a
whole frame has 16,667.

```json
{"tileEntities": {"rendered": 27, "totalMicrosPerFrame": 78.1,
   "costliest": [{"block": "minecraft:ender_chest", "pos": {"x": -208, "y": 76, "z": 200},
                  "microsPerFrame": 4.6, "microsPerCall": 4.6, "framesDrawn": 361}],
   "byType": [{"block": "minecraft:ender_chest",
               "renderer": "net.minecraft.client.renderer.tileentity.TileEntityEnderChestRenderer",
               "count": 27, "totalMicrosPerFrame": 78.1, "worstMicrosPerFrame": 4.6,
               "microsPerCall": 2.9, "callStdDevMicros": 0.8}]},
 "entities": {"rendered": 0, "totalMicrosPerFrame": 0.0, "costliest": [], "byType": []},
 "frames": 361, "timerOverheadMicrosPerCall": 0.05, "meanRenderWorkMs": 1.5, "glFinish": false}
```

**Reading a low number.** `microsPerFrame` averages over every profiled frame, so a block that was
culled or out of view for part of the window reads low. `framesDrawn` (out of `frames`) and
`microsPerCall` tell "cheap on every frame" from "hardly drawn". `callStdDevMicros` per type says how
settled a figure is. `timerOverheadMicrosPerCall` is the wrapper's own cost, included once in every
call's figure — negligible for a two-microsecond renderer, not for a hundred cheap calls a frame.

**Warm up a freshly built scene.** Renderers that have barely run are measured before the JIT has
compiled them: a first window read up to twice the settled figure for mid-cost renderers.
`warmup_seconds` runs the timers that long first and discards it, in the same call.

**Filters and paging.** `type`, the `x`/`y`/`z`/`radius` box and `min_micros` apply before anything
is summed, so `byType` describes the same rows as `costliest`; `matched` says how many rows passed.
`rendered` and `totalMicrosPerFrame` stay whole-scene. `moreRows` says how many are left past
`offset + top`.

Every `byType` row has a `renderer`, taken from the wrapper at the call — `"unknown"` only if even
that was unavailable.

An entity's time includes its shadow and fire overlay. Players are not covered: their renderers live
in a separate private map.

Only what is actually being rendered is measured, so face the scene under test. By default
the times are CPU time submitting draw calls, which understates a renderer whose cost is on the GPU;
`gl_finish` drains the GPU before and after every call, which is more truthful for heavy geometry
and lowers FPS while it runs. A `FastTESR`'s time covers filling the shared vertex buffer, not the
batch's draw.

Works by swapping each registered renderer — in the tile entity dispatcher's map and the render
manager's — for a timing wrapper for the length of the profile, and putting the originals back
afterwards. A mod that fetches its own renderer out of either map *per frame* and casts it would
fail during that window. Vanilla never does, and it is rare in mods (fetching once at startup to add
a layer is the common pattern, and is unaffected); it is why the wrappers are never left in. One client profile runs at a time.

### GUI control

`client_gui_state` says *which* screen is open; these act on it. Between them they reach everything
before a player exists — the main menu, the world list — and everything whose real interface is a
screen rather than a block face.

Clicks go through the screen's own `mouseClicked` at the button's centre, not through
`actionPerformed`. Screens routinely override `mouseClicked` to do their own hit testing or to
refuse clicks while loading; calling `actionPerformed` would bypass all of it and fire actions the
real UI would have declined.

The exception is a screen that scales or moves its own drawing. It converts the mouse in its own
`mouseClicked` before hit testing, so a click at a button's stored centre is converted to somewhere
else and hits nothing — with no error, because nothing reports a miss. `client_gui_widgets` flags
such a screen with `overridesMouseClicked`, and `client_gui_click` with `mode: "press"` presses the
button directly instead.

#### `client_gui_widgets`

:material-eye: Read-only · no arguments

Buttons on the current screen with label, index, id, enabled/visible state and geometry, plus every
text field with its contents and focus.

Call this first: the other two address widgets by label or index, and this is where both come from.
Text fields are found by *type*, so they are listed even on a mod's own screen where no field name
could have been known in advance.

Positions are in the screen's own coordinates. The reply gives `screenWidth`/`screenHeight` beside
the game's `scaledWidth`/`scaledHeight`, and `screenScaled: true` when they differ: a screen laid
out at its own size, as LDIC's full-screen inventories are, reads the mouse with that size.

#### `client_gui_click`

Requires `permissions.allowPlayerControl` · optional `label`, `index`, `mode`, `waitForChange`

Click a button. `label` matches case-insensitively — exact first, then a unique substring, so
"Game Mode" finds "Game Mode: Survival". An ambiguous substring is an error rather than a
first-match guess.

`mode` is `click` (default) or `press`. `click` is a mouse click at the button's stored centre,
through the screen's own input handling. `press` runs the hit branch of vanilla's `mouseClicked`
against that one button: its `mousePressed`, Forge's `ActionPerformedEvent`s, the press sound and
the screen's `actionPerformed`. It is for screens that draw scaled — CSM's fire alarm panel draws
at 0.9 about the centre, and its RESET button ignored every click at its stored position. What
`press` skips is the screen's own click handling, which is where a screen refuses a click while
busy, so it is not the default.

Reports the screen before and after, whether it changed, and `via`: the path the click took.

**A button that waits on the server.** Respawn sends a packet, and the death screen closes only when
the server's answer arrives, a tick or more later. So `screenChanged: false` straight after the click
read as a failed respawn. `waitForChange: <ms>` (up to 5000) waits for the screen to change and ends
as soon as it does; `waitedMs` says how long it took. It defaults to 1000 on the death, connecting
and terrain screens and 0 elsewhere. A reply where the screen did not change carries a `note` saying
it is as of that moment. `client_gui_click_at` takes the same argument.

**A click that keeps the client busy.** "Play Selected World" starts the integrated server inside the
click's own handler, and the client thread then runs nothing else for seconds, so the look at the
screen afterwards cannot run. When the click itself was delivered (its press reached the screen, as
the click's own progress records), the reply is ok and carries `clientBusy` in place of the screen
after it: `world loading` or `world stopping` when the game shows that, otherwise `the click's own
handler is still running` or `client thread busy`. A `client_sequence` with `stop_on_fail` goes on to
its next step, which is usually `client_wait` with `waitFor: "worldLoaded"`. A click whose press never
reached the screen still fails. The same holds for `client_gui_click_at`.

#### `client_gui_text`

Requires `permissions.allowPlayerControl` · `text` required · optional `index`, `clear`, `submit`

Set a text field's contents.

Fields are found by **shape, not type** — anything exposing `String getText()` and `setText(String)`
qualifies, which is the convention vanilla and every mod widget framework examined so far follow.
Finding them needs a bounded walk of the screen's object graph, because widgets are often held in a
container's child list rather than as fields of the screen itself.

The value is **set outright rather than typed**. Replaying keystrokes depends on where the caret
happens to be, and a click leaves it in the middle of the existing text — so "clear and type" quietly
becomes "insert halfway through", and backspacing a fixed number of times either overshoots or leaves
a tail. Setting the string is the operation actually wanted.

The widget can still refuse part of the input to a length cap or character filter, so the reply
carries `textBefore`, the resulting `text`, and `fullyAccepted`.

Vanilla's `GuiTextField` is the exception to "found by shape": it is recognised by type and called
directly. In a released jar its methods have SRG names (`func_146179_b`), so a lookup of `getText`
finds them only in a dev client. Mod widgets keep their own method names and are still matched by
shape.

**The screen is told the text changed.** Setting a field bypasses the screen, and screens that
enable a button as you type do it in their key handler. Vanilla's Direct Connect is one: "Join
Server" stayed disabled after the address was set. So the field is focused (any other field is
unfocused) and sent one End keystroke. The field accepts End, the screen's handler runs, and the
caret moves to the end of the text. The reply reports `nudgedVia` (`keyPressed`, `keyTyped`, or
`none` when the field would not take focus), plus `buttonsChanged` listing each button that became
enabled or disabled.

!!! tip "Pre-filled fields"

    Some fields open already filled. Direct Connect shows the last address used. `client_gui_key`
    adds to that text, which gives `localhost:25565localhost:25565`. `client_gui_text` with the
    default `clear: true` replaces it.

!!! note "The graph walk stops at `java.*` and `net.minecraft.*`"

    A screen holds a `Minecraft` reference, and following it reaches the world, every loaded entity
    and the render stack. Values are shape-checked before that filter applies, so a vanilla text box
    held directly by a screen is still found.

#### `client_gui_click_at`

Requires `permissions.allowPlayerControl` · `x`, `y` required · optional `space`, `button`, `waitForChange`, `hover`, `holdMs`

Click a coordinate rather than a named widget.

**This is the fallback that makes modded screens reachable at all.** `client_gui_widgets` only sees
vanilla widgets, and many mods build their interfaces out of their own classes — SuperMartijn642's
Core Lib among them — so a screen full of controls can report zero buttons. Clicking a point needs
none of that.

The workflow is screenshot → read the pixel → click it, which is why `pixel` is the default space.
`gui` is the screen's own coordinate space, matching the positions `client_gui_widgets` reports. A
pixel goes to LWJGL as it is and the screen converts it with its own `width`/`height`, exactly as it
converts a real click, so a screen laid out at a size other than the game's `ScaledResolution`
(`screenScaled` in the reply) is clicked where the screenshot shows.

The click is delivered the way the game delivers one, over three real frames:

1. **hover** — LWJGL's cursor is set to the point with the button up, and a frame is drawn;
2. **press** — the button goes down, the press event goes through Forge's route
   (`MouseInputEvent.Pre`, the screen's own `handleMouseInput()`, then `MouseInputEvent.Post`), and
   a frame is drawn with the button held;
3. **release** — the button comes up at the same point and the release event goes the same way.

LWJGL refills the mouse from the real one every frame, so the point and button are written back at
the start of every client tick and render tick until the click is done. That is what lets scrolling
lists be clicked: vanilla's `GuiSlot` (the world list, Video Settings' rows), Forge's
`GuiScrollingList` (the mod list) and NanoVG frameworks such as OneConfig's read
`Mouse.isButtonDown` and the cursor while drawing, and never saw a click delivered inside one task.

The reply reports `via` — `lwjgl` for that path; `lwjgl-immediate` when the client drew no frame
within two seconds and the rest of the click was delivered at once; `mouseClicked` if LWJGL's state
could not be driven and the older direct call was used instead — plus `frames`, and
`handlesOwnMouseInput`, which says whether this screen takes over mouse handling rather than leaving
it to `GuiScreen`. `cancelledBy: "MouseInputEvent.Pre"` means a mod took the press in Forge's event
and handled it itself (LDIC's themed advancement tabs do), so the screen never saw it.

!!! warning "Why not just call `mouseClicked`?"

    Because it is one branch *inside* how a click is delivered, not the delivery itself. The real
    path is `handleInput()` → `handleMouseInput()` → `mouseClicked`, and a screen may override
    `handleMouseInput` and never reach the last step.

    MalisisCore's screens do exactly that: they hit-test against `Mouse.getX()/getY()` and dispatch
    to their own component tree. Until this tool drove LWJGL's state, every MalisisDoors,
    MalisisSwitches and MalisisCore screen was silently unclickable — the call returned success, the
    screen did not change, and nothing was logged. It produced a false bug report against a widget
    that was working perfectly. This is the mouse counterpart of the `handleKeyboardInput` problem
    described under `client_gui_key`.

    Forge adds two more steps around it: `handleInput()` posts `MouseInputEvent.Pre`, skipping the
    screen when it is cancelled, and `MouseInputEvent.Post` after it. Mods that skin vanilla screens
    handle clicks there, so a click that called `handleMouseInput()` directly missed them too.

**Hovering without a click.** `hover: true` moves the cursor to the point over the same frames and
clicks nothing. The cursor is then held there for `holdMs` (default 5000, up to 30000), written back
over every poll of the real mouse, so a tooltip drawn under it is still up when the next call takes a
screenshot. Any later click, scroll, drag or hover ends the hold. On a container screen the reply has
`hoveredSlot`: the slot number, its item, and the tooltip `lines`, as `client_item_tooltip` reads
them. `client_gui_state` reports the same `hoveredSlot` whenever the cursor is over one.

#### `client_gui_scroll`

Requires `permissions.allowPlayerControl` · `amount` or `toText` · optional `x`, `y`, `space`

Scroll a list. Clicks could select rows in a scrolling list, but nothing could scroll one: `GuiSlot`
scrolls only on the wheel or a drag of its bar, and ignores keys, so a Controls-screen category below
the first page could not be reached.

`amount` is wheel notches, -100 to 100; positive scrolls up, as a real wheel turned away does. Each
notch is one wheel event (`Mouse.getEventDWheel()`), delivered over frames through the same route as
a click, after a frame with the cursor at `x`/`y` (default: the middle of the screen). Lists scroll
only while the cursor is over them, and a vanilla list moves half a row a notch. `lists` in the reply
gives each vanilla list's `scrolled` and `maxScroll`, and the text says whether one moved.
`wheelCancelled` counts notches a mod took in `MouseInputEvent.Pre`.

`toText` instead finds the row containing that text (case-insensitive; an exact match wins) in a
vanilla-style list (`GuiListExtended`: Controls, the world list, resource packs, and mod lists built
on it). A row's text is read from its own fields: its strings, a key binding's name and category, a
button's label. The list is scrolled so the row sits a third of the way down its view, and the reply
gives `index`, `text`, `rowX`, `rowY` and `rowHeight` in GUI coordinates, ready for
`client_gui_click_at` with `space: "gui"`. A screen with no such list is refused with a pointer to
`amount`.

#### `client_gui_drag`

Requires `permissions.allowPlayerControl` · `from`, `to` required · optional `space`, `button`, `steps`

Press at `from: [x, y]`, move to `to: [x, y]` over `steps` frames (default 10, up to 60) with the
button held, and release there: a scrollbar, a slider, or a drag-and-drop. Each move is a motion event
through the screen's input route (vanilla turns it into `mouseClickMove`) and a frame drawn with
LWJGL's button down, which is what `GuiSlot`'s scrollbar follows while it draws.

#### `client_item_tooltip`

:material-eye: Read-only · optional `slot`, `containerSlot`, `shift`, `advanced`, `formatted`

The tooltip lines of an item the player has, as `ItemStack.getTooltip` returns them once Forge's
`ItemTooltipEvent` has run, so every line a mod adds is there. Needs no open screen. `slot` is
`mainhand` (default), `offhand`, `hovered` (the slot under the cursor on an open container screen) or
an inventory index (0-8 hotbar, 9-35 main, 36-39 armour, 40 offhand); `containerSlot` is a slot
number in the open container instead.

`shift: true` holds Shift where LWJGL reports it for the call, which is what
`GuiScreen.isShiftKeyDown()` reads, so "hold Shift for more" lines can be checked. `advanced` is the
F3+H view and defaults to the game's setting. `lines` are plain text; `formatted: true` adds them
with their colour codes.

#### `client_gui_key`

Requires `permissions.allowPlayerControl` · one of `text`, `key`, `lwjglKey`, `binding`; optional `repeat`

Send characters or a key to the open screen. The keyboard counterpart to
`client_gui_click_at`: a mod's own text widget is not a `GuiTextField`, so `client_gui_text` cannot
find it, but it still receives keys through the screen. Click the field first to focus it.

Dispatch is tried in order — the screen's own `charTyped(char)` / `keyPressed(int)` first, then
vanilla `keyTyped`. Those two names are vanilla's own from 1.13 onwards and several frameworks
mirror them, including Core Lib, which overrides `handleKeyboardInput` and never calls `keyTyped` at
all. The reply reports `dispatchedVia` so you can see which path was taken.

!!! warning "The symptom when this is missed is misleading"

    A screen that reimplements keyboard input still closes on Escape, because that is handled by the
    inherited `keyTyped` — while every character silently vanishes. It reads as a focus problem and
    is not one.

**A real key press.** `text` sends each character with key code 0, which a screen checking its own
key binding in `keyTyped(char, keyCode)` (`if (MY_KEY.isActiveAndMatches(keyCode)) close();`) never
matches (#239). `lwjglKey: "J"` presses a key by its LWJGL name (`J`, `F5`, `RETURN`, `LSHIFT`,
`NUMPAD1`; any case, and `ENTER`, `ESC`, `BACKSPACE`, `PAGEUP`, `PAGEDOWN`, `LALT`, `LCTRL`, `CAPSLOCK`
too), with its real key code and the character an unshifted press types (`j`). `binding:
"key.planuia.map"` presses whatever key that binding is set to now, with its modifier (Ctrl, Shift or
Alt) held; an unbound binding, or one on a mouse button, is refused.

Both go the way a person's press does, as `client_gui_click_at` does for the mouse: LWJGL's current
keyboard event is set to the key going down, Forge's `GuiScreenEvent.KeyboardInputEvent.Pre`, the
screen's `handleKeyboardInput()` (which calls `keyTyped` with the code and character, then
`Minecraft.dispatchKeypresses`), and `KeyboardInputEvent.Post`; then the same for the key coming up,
to whatever screen is open by then. `Keyboard.isKeyDown` reports the key held between the two, and
everything is put back after. So a screen that overrides `handleKeyboardInput` and reads LWJGL itself
sees the press too, and a mod that cancels it in `Pre` is named in `cancelledBy`. As with a person's
press, F11 toggles full screen and F2 takes the game's own screenshot. These events are not counted
as a person at the keyboard. The reply has `keyCode`, `keyName`, `character` and the screen after.
For a key in the world, with no screen open, use `client_key`.

#### `client_gui_close`

Requires `permissions.allowPlayerControl` · no arguments

Escape. Small, and the difference between a recoverable session and a stuck one — Minecraft opens the
pause menu whenever its window loses focus, and it stays until something closes it.

Escape goes to the screen's own key handler, so a screen that declines to close stays open and the
reply says so.

#### `client_gui_open`

Requires `permissions.allowPlayerControl` · `screen`, optional `text`, `modId`

Opens a screen for the other `client_gui_*` tools to drive, made exactly as the button that opens
it makes it, with the screen open now as its parent where it takes one, and shown through `displayGuiScreen` so
Forge's `GuiOpenEvent` fires and a mod that replaces the screen still does.

| Where | Screens |
| --- | --- |
| In a world | `pause` (the Escape menu, which pauses singleplayer), `chat` (prefilled with `text`), `advancements`, `statistics`, `lan` (your own world, not yet open to LAN) |
| With no world | `main`, `singleplayer` (the world list), `multiplayer` (the server list) |
| Anywhere | `options`, `sound`, `controls`, `video`, `language`, `resource_packs`, `skin`, `chat_options`, `mods`, `mod_config` |

A screen opened where it does not belong is refused as a tool error that says why. The main-menu
screens are refused over a world, and while a connection is open, because their own buttons start a
world or a connection without leaving the one running: leave first with `client_world_leave`, which
ends on the main menu. Screens return to whatever was open, or to the game, on Done.

`video` goes through the Options screen: it opens Options and presses its Video Settings button, so
a mod that swaps the video screen there (Celeritas does it in `GuiOptions.actionPerformed`) shows the
screen a player of that pack sees. Its Done therefore returns to Options. `via` says
`options button`, or `direct` when the open Options screen was not vanilla's and vanilla's Video
Settings was made directly instead.

`mods` opens Forge's mod list, and `mod_config` with `modId` opens that mod's own Config screen,
made by its `IModGuiFactory` exactly as the mod list's Config button makes it. The reply is an
error when the mod has no Config screen.

Escape is not a gameplay binding, so `client_key` cannot press it, and the pause menu otherwise opens
only when the window loses focus. Without this the Options screens were unreachable from in-world.

A mod can replace or cancel a screen as it opens, so the reply names the screen actually showing and
`opened` says whether it is the one asked for.

#### `client_options`

Requires `permissions.allowPlayerControl` to change anything · optional `set`, `persist`

Reads or changes game options without the Options screens. With no arguments it lists every option:
a boolean as its value, a number as `[value, min, max]`.

```json
{ "set": { "sound_master": 0, "render_distance": 8 } }
```

Volumes are `sound_<category>`, 0 to 1: `master`, `music`, `record`, `weather`, `block`, `hostile`,
`neutral`, `player`, `ambient`, `voice`. Everything else uses the game's option names in lower case
(`fov`, `gamma`, `render_distance`, `framerate_limit`, `auto_jump`, ...).

`language` is a locale code such as `de_de`. It switches the game's language as the Language screen
does: the setting, the language manager and a reload of the language files only, not every resource,
so it is quick. An unknown code is refused with nothing changed.

Options the game only cycles through take an index or a label, and are listed as
`[index, label, [labels]]`: `gui_scale` (`auto`, `small`, `normal`, `large`), `attack_indicator`
(`off`, `crosshair`, `hotbar`), `graphics`, `render_clouds`, `ambient_occlusion`, `particles`,
`chat_visibility`, `main_hand` and `narrator`. Each is stepped through the game's own cycle until it
reads back as asked, so every step has the button's side effects; a `gui_scale` change also lays the
open screen out again at the new scale, as Video Settings does.

```json
{ "set": { "gui_scale": "normal", "attack_indicator": 0 } }
```

Values go through the game's own setters, so a volume reaches the sound engine and a render distance
reaches the renderer, just as a slider would. The reply gives each option's `old` and `new` value.
Every name and value is checked before anything changes.

Like `client_view`, a change lasts until the game restarts. Pass `persist: true` to write
`options.txt` as well, although the Options screens save whatever is set when you press Done.

#### `client_view`

Requires `permissions.allowScreenshots` · optional `hideHud`, `perspective`, `pauseOnLostFocus`, `grabInputFocus`, `windowSize`, `dismissTutorial`

F1, F5, and the setting that makes unattended work possible.

Hiding the HUD removes the hotbar, crosshair, hand and chat from the frame, which is the difference
between a usable capture and a debug one. Both persist until changed.

`pauseOnLostFocus: false` stops Minecraft pausing when its window is backgrounded. Without it an
unattended session is unusable: the pause menu reopens faster than `client_gui_close` can dismiss it,
and it renders over every screenshot. The call also closes the menu if one is already open. It is a
runtime override and is deliberately not saved to `options.txt` — it disables a safety behaviour on
somebody's real client, so it resets on restart.

`windowSize: [width, height]` resizes the window's client area, from 320x240 up to 7680 a side, so a
fresh dev client stuck at 854x480 can shoot at 1920x1080 without touching the window from outside. It
sets a new LWJGL display mode and then runs `Minecraft.resize`, as leaving fullscreen does, which
re-lays out the open screen and rebuilds the framebuffer screenshots read. The reply's
`displayWidth`/`displayHeight` are what the game now draws at. Refused in fullscreen.
`options.txt`'s `overrideWidth`/`overrideHeight` set the size at startup instead.

`dismissTutorial: true` ends the first-run tutorial and clears the toasts on screen. "Look around"
otherwise stays over the top-right of every frame until the real mouse moves, which `client_look`
does not count as.

### Timing

#### `client_wait`

:material-eye: Read-only · optional `ticks`, `waitFor`, `screenName`, `chatContains`, `x`, `z`,
`radius`

Let game time pass, for a fixed duration or until the game reaches a state:
`worldLoaded`, `worldUnloaded`, `screenOpen`, `screenClosed`, `chat`, `chunksLoaded`,
`chunksRendered`.

`chunksLoaded` waits until the client holds every chunk within `radius` (default 64) of (`x`, `z`),
which defaults to the player. `chunksRendered` also waits until their meshes are built, which is what
a screenshot needs. Use one after a teleport, before surveying. On a timeout, `chunks.missingChunks`
lists what never arrived, and `beyondRenderDistance` says when some of the area could never load.

Prefer a condition over a fixed delay. A fixed sleep is a guess that fails intermittently when too
short and wastes every run when too long; a condition returns the moment it holds and reports
honestly when it timed out.

`worldLoaded` means world *and* player *and* terrain — the client spends several seconds on
`GuiDownloadTerrain` after the world exists, and during that window screenshots capture the loading
screen and block reads report `loaded=false` for terrain that is merely late.

`chat` only matches lines that arrive after the wait starts, so it cannot return instantly on
something from minutes ago.

If Forge stops a world load to ask something, a `worldLoaded`, `chunksLoaded` or `chunksRendered`
wait returns at once with `blockedOnStartupQuery` and the question under `startupQuery`, including
how to answer it. A poll that times out because a world launch is holding the client thread counts
as "not yet" rather than failing the wait.

`ticks` goes up to 6000 (5 minutes), including through the orchestrator. The wait reports progress
every 5 seconds, and the orchestrator only gives up on a call after 120 seconds with no answer and no
progress, so a long wait is not cut off.

### Worlds

Singleplayer world management, by calling `launchIntegratedServer` directly rather than clicking
through eight screens. One call with named arguments, indifferent to the client's language, and it
cannot half-succeed and strand the client on an intermediate screen.

#### `client_world_list`

:material-eye: Read-only · no arguments

Saved worlds, newest first, with game mode, cheats and last-played. `folderName` is what
`client_world_load` takes — not the display name, which is not unique.

#### `client_world_create`

:material-alert: Destructive · Requires `permissions.allowPlayerControl` · `name` required · optional
`worldType`, `gameMode`, `seed`, `generateStructures`, `allowCheats`, `hardcore`

`worldType` is `default`, `flat`, `largeBiomes`, `amplified`, `void`, or any world type a mod
registers, by its name (Cubic Chunks' `VanillaCubic`). An unknown one is refused with the list this
game has.

The folder name is made from `name` the way the game's own screen makes it: characters a file name cannot hold are replaced, and it is cut to 64.

Create a world and load it, leaving any world or connection first as
[`client_world_load`](#client_world_load) does. Marked destructive because it writes a save directory that leaving the
world does not undo. An existing save is never overwritten — the folder gets a suffix, and the reply
says which was used.

There is deliberately **no tool to delete a world**. The failure mode of getting that wrong is
somebody's survival save, and the recovery is nothing.

#### `client_world_load`

Requires `permissions.allowPlayerControl` · `folderName` required · optional `onModMismatch`

Marked destructive: it leaves the current world, and `onModMismatch: "continue"` can lose blocks and items. A `folderName` that is a path rather than a save's folder is refused.

Load an existing world, leaving any current one first.

**Everything open is left first**, the way the pause menu's Disconnect button leaves it and more:
every connection other than the world's own is closed (a login still in progress included), then
the quit is sent, the integrated server waited for, and the world unloaded; anything still open is
then closed too, each close waiting for the channel to shut. `leftFirst` in the reply says what was
there (`world`, `otherConnections`). Without the quit, a multiplayer connection stayed logged in
behind the new world: its packets are handled on Netty's thread whoever holds the connection, so the
server's time updates flickered the singleplayer sky, and a later `client_world_leave` could not reach
it because nothing in the game held it any more (#255). `client_world_create` and `client_connect`
leave the same way.

A world saved with a different set of mods makes Forge stop the load and ask whether to continue.
`onModMismatch` says what to do about that: `report` (the default) leaves the question up for an
answer — `client_wait` returns with it at once, `client_gui_state` shows it, and
`client_gui_click` answers it like any other screen. `continue` and `cancel` press FML's own Yes or
No as soon as the question is drawn, and the `client_wait worldLoaded` that follows reports what was
asked under `startupQueryAnswered`. `continue` may lose blocks and items from mods that are gone.

!!! note "Why tools keep working while Forge asks"

    The question is asked from inside `launchIntegratedServer`, which holds the client thread in a
    loop that never runs Minecraft's scheduled tasks — where every MCMCP tool's work normally goes.
    Each pass of that loop draws the question, though, and drawing it posts Forge's
    `BackgroundDrawnEvent`. While a world launch holds the client thread, MCMCP queues tool work
    there instead, so the prompt can be read and answered. Before this, every call ran into its
    timeout and nothing said why.

#### `client_world_leave`

Requires `permissions.allowPlayerControl` · no arguments

Back to the main menu, saving on the way out. On a multiplayer server it is a normal disconnect, so
it is also the counterpart of [`client_connect`](#client_connect).

It also closes a login still in progress and any connection left open behind a world (see
`otherConnections` in [`client_connection_info`](#client_connection_info)), with or without a world
loaded; `closedConnections` counts them.

#### `client_connect`

Requires `permissions.allowPlayerControl` · `address`, optional `radius` (0–4, default 2),
`timeout_seconds` (default 60)

Joins a multiplayer server by address (`host` or `host:port`), and returns once the player is in the
world and every chunk within `radius` of them has arrived. Any world or server the client is in is
left first, every other connection closed as `client_world_load` closes them (`closedConnections`),
and it works from any screen. It does not go through the server list, so it is
unaffected by mods that replace the multiplayer screen.

On success it returns `connected`, `position`, `elapsedMillis`, `playerCount` and up to 50 names in
`players`. If the server refuses or drops the connection, the call fails with the disconnect
screen's `reason` and `message`, such as Forge's list of missing mods, a whitelist kick, or
`Connection refused`.

#### `client_rejoin`

Requires `permissions.allowPlayerControl` · optional `radius` (0–4, default 2), `timeout_seconds`
(default 60)

Disconnects from the current multiplayer server, connects to it again, and returns once the player
is back and every chunk within `radius` of them has arrived. The server then resends every chunk and
tile entity, which is how to see a change the client is still drawing stale, such as a panel edited
with `/blockdata`. Before this tool, the client-side way was to teleport some 600 blocks away, wait
for the chunks to unload, and come back, which took about 45 seconds each time.

It refreshes only what the client is sent. The server never unloads the chunk, so server-side state
that a mod rebuilds on chunk unload stays as it was. Multiplayer only; a singleplayer world is left
and loaded again with `client_world_leave` and `client_world_load`.

#### `client_reload_chunks`

Optional `radius` (1–6 chunks each side, default 2), `force` (default false), `resend` (default
true), `waitSeconds` (0–30, default 10)

Checks whether the chunks around the player arrived and were drawn, and fixes what didn't. This is
F3+A for an agent, with a look first. After a long teleport the world around the player sometimes
stays empty until somebody presses F3+A. The check tells the causes apart:

- **`chunksAbsent`**: a chunk never arrived. With `resend` the tool asks the server, through the
  companion, to send the chunks again (`server_refresh_chunks`). Without companion access,
  `client_rejoin` makes the server resend everything.
- **`sectionsStranded`**: the usual cause (#242). When the renderer's grid of sections follows the
  view a long way, each section that changes place drops its mesh and is not marked for building
  (`RenderChunk.setPosition`); vanilla counts on the chunk packet that comes after the move to mark
  it. A section whose chunk the client already held, or whose packet came while the grid still stood
  at the camera, is never built, and an unbuilt section, air included, stops the renderer's search for
  what to draw. A player hovering in the air is ringed by such sections and sees nothing at all. These
  are counted whatever they hold, and only these are queued for building: cheaper than F3+A.
- **`sectionsUnbuilt`**: sections that hold blocks, aren't waiting to be built, and have no mesh.
  When enough are left after the above, the tool rebuilds every mesh with
  `RenderGlobal.loadRenderers()`, the call F3+A makes. `force` rebuilds whatever the check finds.

`sectionsQueued` counts sections marked to be built. Out-of-view sections stay queued until they
come into view, so a non-zero count is normal. The result has the check `before`, the `actions`
taken, the check `after` them, and `lastTeleportCheck`.

The client also runs this check by itself 6 and 16 seconds after any jump of 64 blocks or more,
whether MCMCP's teleport or anyone else's, and queues the stranded sections 1.5 seconds after it. It
logs what it found, and heals it while [`display.healChunksAfterTeleport`](configuration.md) is on
(the default). A `client_screenshot` with `bringPlayer` queues them as soon as the player is home
(`sectionsRemeshedAtHome`). Every `client_screenshot` with `from` queues them round the camera as
soon as the grid stands there (`remeshedSections`); one whose meshes have still not settled halfway
through its wait tries that again, or else rebuilds every mesh once, and says `rebuiltMeshes: true`.

!!! warning "Loading returns before the world is ready"

    `client_world_create` and `client_world_load` return as soon as loading has *started*. Generating
    spawn chunks blocks the client thread for far longer than a scheduled task is allowed, so waiting
    on the call itself reports a timeout for a world that is loading perfectly well.

    Follow both with `client_wait` and `waitFor: "worldLoaded"`.

### Lifecycle

#### `client_quit`

:material-alert: Destructive · requires `permissions.allowProcessControl`

| Argument | Notes |
| --- | --- |
| `leaveWorld` | Leave the current world first, so a singleplayer save is flushed. Defaults to `true`. |

Ends the client's process, exactly as the Quit Game button does.

Use this to restart a client rather than killing it from outside. That matters more than it sounds:
a game left running by a stopped launcher task goes on answering every call from a build you are no
longer working on, with no error to say so — see the warning under
[`client_runtime_info`](#client_runtime_info).

```json
{"quitting": true, "leftWorld": true, "wasSingleplayer": true, "pid": 28056}
```

The reply is written and flushed before the shutdown begins, so a caller can tell "quit worked" from
"quit crashed". After it, the endpoint stops answering and the port is released within a second or
two.

`leaveWorld: true` runs the full [`client_world_leave`](#client_world_leave) sequence and waits for
it, so `leftWorld` in the reply is a statement about a save that has actually completed. The leave
and the shutdown deliberately land in different ticks: squeezing them into one races the integrated
server's shutdown.

[`server_stop`](#server_stop) is the counterpart for a server.
