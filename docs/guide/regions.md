# Region files: import and export on a live server

Terrain made off-line (a writer working from a height raster, a copy of the world edited in another
game) arrives as Anvil region files, `r.X.Z.mca`, 1024 chunks each. Through `server_set_blocks` a
job of a hundred regions takes most of a day and drags the server's TPS down the whole time.
Written as region files it takes a minute, but getting them into a running world used to mean
shutting the server down.

`mcmcp_regions` puts them in while the server runs. It sends each file from this machine to the
server through the game connection, so a remote server reached through the
[server companion](companion.md) works too (the player needs the `regions` class: `/mcmcp companion regions allow <player>`), and needs no shared folder. `server_import_regions`
then writes that file's chunks into the world, one region file a call. The job runs in the
background, keeps its place across orchestrator restarts, and wakes the agent once at the end with
one line of totals.

It works the other way too: `export` copies chunks out of the live world into region files here,
with a registry and a manifest, so an agent can work from a fresh snapshot of exactly the area it
needs.

## Importing

```
mcmcp_regions {op: "import", instance: "alto.server", dir: "E:/maps/west/region"}
```

This is a **dry run**: nothing in the world changes. Each region file is sent, and the game reports
what it would do: chunks changed, new and unchanged, blocks by mod, and tile entities that would be
lost. Read that, then run it for real:

```
mcmcp_regions {op: "import", instance: "alto.server", dir: "E:/maps/west/region", dryRun: false,
               only: {maxX: -6657}, keep: "skip"}
```

Where the files come from:

`files`
:   A list of absolute paths to `r.X.Z.mca` files. The region each holds is read from its name.

`dir`, `glob`
:   A folder, and a pattern for the names in it (`r.*.mca` unless given; `*` and `?` work). Only
    `r.X.Z.mca` names are taken, whatever the pattern lets through, and they run in order of region.
    An empty region file is left out.

`registry`
:   The source's block ids, which the game remaps to its own and refuses any it does not know:
    `registry.json` (what an export writes), `blocks.json` (a `biomes.json` beside it goes along) or
    the source world's `level.dat`. Left out, it is looked for beside the files and in the folder
    above them, which is where a world's `level.dat` sits.

`expect`
:   An export's `manifest.json`. The game compares each chunk against it, to flag or refuse chunks
    that changed live since the export (`onChanged`).

Every path is absolute and on the machine the orchestrator runs on. Files are only ever sent because
an agent named them in its own call; a game never asks for a file.

`dimension`, `chunks`, `only`, `keep`, `natural`, `nearPlayers`, `light`, `onChanged`, `backup` and
`verify` go to `server_import_regions` unchanged; see that tool's reference for what each one does.

### Players near a chunk

The game does not replace a chunk with a player near it. It reports those chunks as **pending**,
with who is near, and the region goes on a retry list. The job comes back to it after the other
regions, then every 30 seconds, until nothing is pending. If `giveUpMinutes` (30) pass with no chunk
making progress, the job stops with the list:

```
pipeline p6k2a1 'import 112 region file(s) from E:/maps/west/region': FAILED at import after 52m · {"regions":{"done":111,"total":112,"pending":1},"chunks":{"selected":114688,"replaced":98112,"created":1024,"unchanged":15528,"keptNonNatural":0,"pending":24,"failed":0},...,"pendingChunks":[{"chunk":[-668,-1065],"near":["Bob"]}],"pendingMore":23}
  gate: gave up after 30 min with no progress: 24 chunk(s) still pending in 1 region(s): [-668,-1065] near Bob. Resume once they are clear to try those again.
```

`mcmcp_regions {op: "resume", id}` tries those again once they are clear.

### Undo

An import that applies asks the game for a backup of every chunk it replaces. The first region's
call starts it, and every later call in the job is given its id and adds to the same one, so the
totals name one `backup.id` for the whole job.

## The totals

Status, and the notification that wakes the agent when the job ends, lead with one line:

```
{"regions":{"done":112,"total":112},"chunks":{"selected":114688,"replaced":88335,"created":10822,
 "unchanged":15519,"keptNonNatural":12,"pending":0,"failed":0},"verify":{"checked":99157,"mismatched":0},
 "backup":{"id":"bk-7","chunks":88335,"bytes":...},"ms":...}
```

(one line on the wire; wrapped here). Totals are worked out from each region's own counts, never
added up call by call: a region called again for its pending chunks reports what it wrote the first
time as unchanged, and that is not counted twice. A region that was in flight when the orchestrator
stopped is imported again on resume; what it had already written then counts as unchanged.

## Exporting

```
mcmcp_regions {op: "export", instance: "alto.server", chunks: {x: -672, z: -1088, toX: -449, toZ: -673},
               saveTo: "E:/maps/west-live"}
```

`chunks` (a box in chunk coordinates) or `regions` (`[[rx, rz], ...]`) says what to copy. The job
calls `server_export_regions` once per region, so no call goes over its chunk limit, fetches every
file it writes, and leaves:

```
E:/maps/west-live/region/r.-21.-34.mca ...
E:/maps/west-live/registry.json      one, merged from every call's
E:/maps/west-live/manifest.json      one, merged from every call's: chunk hashes and times
```

That folder goes straight back into an import: `registry.json` is found one folder above `region/`.

Once every file is here and matches its SHA-256, the job deletes the copies it made on the server.
`keepExported: true` leaves them. A job that failed or was cancelled deletes nothing; resume it, and
it deletes them when it finishes. If a copy cannot be deleted (an older MCMCP on the server, a file in
use, an emergency stop), the export still succeeds, and `serverCopies` in its totals says how many
were left and why.

To clear exports by hand, [`server_list_exports`](../reference/tools.md#server_list_exports) names
yours and [`server_remove_export`](../reference/tools.md#server_remove_export) deletes one.

## Watching and steering

```
mcmcp_regions {op: "status", id: "p6k2a1", wait: 120}
mcmcp_regions {op: "list"}
mcmcp_regions {op: "cancel", id: "p6k2a1"}
mcmcp_regions {op: "resume", id: "p6k2a1"}
```

A cancel takes effect between two calls, never in the middle of one: the region the game is working
on finishes and is counted, and no region starts after it. A cancelled job is over. To stop one and
carry on later, pause it from the Pipelines tab or with `mcmcp_pipeline {op: "pause", id}`.

`resume` carries on from the first region not done, after a failure, a pause or an orchestrator
restart, without asking whether the region in flight took effect: a region imported again is
reported unchanged.

However a job ends, the files it sent are taken back out of the game's inbox, unless
`keepUploaded` is set. A resume sends again what it still needs.

A region job is a [pipeline](pipelines.md) of one `regions` step. It waits in the same queue, and
counts toward the same limit on how many run at once, as every other pipeline. It shows in the
app's Pipelines tab, `mcmcp_pipeline` sees it, and from a shell `mcmcp-orchestrator pipeline wait
<id>` blocks until it ends.
