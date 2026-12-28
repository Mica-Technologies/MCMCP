# Pipelines: whole build recipes, unattended

A build is rarely one call. A typical lot goes generate → write → verify → repair → photo, and an
agent driving that by hand pays for every step twice: once to ask, once to read the answer. Across
a batch of lots, most of its context goes on "step 3 of 7 passed".

`mcmcp_pipeline` hands the orchestrator the whole recipe. It runs the steps, checks a gate after
each, retries what is worth retrying, queues for a shared player, and stops at the first failure
it cannot get past. The agent submits once and reads one summary of about ten lines at the end.

The runner is part of the orchestrator, so it works with every game the orchestrator can reach and
keeps going while the agent waits or does something else. Runs are saved after every step, so an
orchestrator restart picks them up where they stopped.

## A first pipeline

```json
{
  "label": "wings",
  "instance": "altotest-c1d0ee.server",
  "cwd": "E:/gitRepos/MCMCP-UIA-KB/builds/south-alto/commercial",
  "foreach": {"items": ["sa_blk_06_15_p1w", "sa_blk_06_17_p1w"], "as": "pid", "with": "out/${pid}/info.json"},
  "onItemFail": "next",
  "steps": [
    {"id": "gen", "run": ["py", "crun.py", "${pid}", "--from", "emit", "--to", "emit"],
     "retryOn": ["/overloaded|timed out/"]},
    {"id": "write", "job": "apply_ops", "opsFile": "out/${pid}/B.ops.txt", "expect": {"totals.failed": 0}},
    {"id": "verify", "tool": "server_verify", "args": {"target": "sa-commercial/${pid}"},
     "expect": {"differ": 0}, "attempts": 2,
     "repair": [{"id": "fix", "run": ["py", "crun.py", "${pid}", "--from", "fix", "--to", "fix"]}]},
    {"id": "as", "player": {"name": "MicaAlex"}, "steps": [
      {"id": "shot", "tool": "client_screenshot", "instance": "altotest-c1d0ee",
       "args": {"from": "${item.camera}", "look_at": "${item.centre}", "bringPlayer": true},
       "copyTo": "out/${pid}/shots", "format": "jpg"}
    ]}
  ]
}
```

Submit it as a tool call:

```
mcmcp_pipeline {op: "submit", spec: {...}, by: "UIA Agent"}
mcmcp_pipeline {op: "status", id: "p208v4", wait: 120}
```

or from a shell, where the command blocks until the pipeline stops and its exit code says how it
ended:

```bash
mcmcp-orchestrator pipeline submit spec.json --wait --by "UIA Agent"
mcmcp-orchestrator pipeline wait p208v4
```

| Exit | Meaning |
|------|---------|
| 0 | done |
| 1 | failed |
| 2 | paused: waiting for a lease, an emergency stop, a game, or a person |
| 3 | cancelled |
| 4 | interrupted: the orchestrator stopped while a step was running |
| 5 | the wait timed out (`--timeout-minutes`); the pipeline runs on |
| 6 | the command itself failed: no orchestrator, or a refused spec |

`submit` with `dryRun: true` (`--dry-run`) checks the spec without running it. It looks for unknown
tools and arguments, placeholders that name nothing, scripts outside a trusted folder, and steps the
gating policy would stop to ask about. It reports every problem at once.

## Steps

Every step can have an `id` (the summary and `${steps.<id>...}` use it), an `expect` gate, and these
optional fields:

| Field | Meaning |
|-------|---------|
| `attempts` | How many tries; 2 when a `repair` is given. |
| `repair` | Steps run between failed attempts. |
| `optional` | A failure is recorded and the pipeline goes on. |
| `retryOn` | Text or `/regex/` marking a failure as passing trouble (an overloaded server), retried after `retryDelaySeconds` (40), up to `retryMax` (12) times. These retries do not use up `attempts`. |
| `timeoutSeconds` | The longest the step may run. A tool call is cancelled at the limit, and a script's whole process tree is killed. |
| `when` / `unless` | A `${...}` placeholder; the step runs only when it is true (or false). |
| `idempotent` | Safe to run again if the orchestrator stopped while it ran. Without it, such a step waits for you to say `rerun` or `skip`. |
| `waitSeconds` | Tool steps on a read-only tool: call it again until `expect` passes, for up to this long (600 at most). For what arrives a moment after the step before it, such as a `client_read_chat` straight after `client_send_chat`. It may also be written inside `expect`. Repeated calls do not use up `attempts`. |

A step left without an `id` is named after its tool or script (`server_verify` is `verify`, `py
crun.py` is `crun`), and a second one of the same name is numbered: `sleep`, `sleep-2`. Two steps given
the same `id` by hand are refused, since `${steps.<id>}` would be ambiguous.

Each step does exactly one of these things:

`tool`
:   Any tool of any connected game: `{tool, args, instance?}`. With `copyTo` (a folder), the files the
    result names are copied there. `format: "jpg"`, `quality` (85) and `maxEdge` (1600) turn
    screenshots into capped JPEGs on the way. A file on another machine (a companion server's
    `server_plan_view`) is fetched first, by the `bytes` and `sha256` its result gives; see
    [files a tool writes](../reference/tools.md#files-a-tool-writes).

`job`
:   A [server job](jobs.md), submitted and waited for: `{job: "apply_ops", args?, opsFile?, pace?}`. An ops file
    is split into pieces under the link's frame and `apply_ops`' own 50,000-op cap. Job ids are
    recorded at once, so a retry or a resume picks up the same job and never writes twice. `pace` is
    [how gently to run it](jobs.md#pace-per-job).

`run`
:   A local program, with no shell: `{run: ["py", "crun.py", "${pid}"], cwd?, env?}`. Its output goes to a
    log in the pipeline's folder. It gets `MCMCP_PIPELINE_ID`, `MCMCP_PIPELINE_ITEM` and
    `MCMCP_PIPELINE_DIR`, and inside a player block `MCMCP_LEASE_TOKEN`, `MCMCP_LEASE_PLAYER` and
    `MCMCP_LEASE_INSTANCE`.

`player`
:   A block of steps that runs while the pipeline holds a player's lease:
    `{player: {name, slots?, waitMinutes? (30), leaseSeconds? (300), instance?, purpose?, inputLock?}, steps: [...]}`.
    See [Players](#players).

`sleep`, `note`
:   `{sleep: seconds}` waits. `{note: "text"}` records a line in the summary, with placeholders filled in.

`regions`
:   A whole region import or export as one step: `{regions: {op: "import" | "export", ...}, instance?}`,
    with the arguments `mcmcp_regions` takes. It keeps its place region by region, so a resume carries
    on from the first region not done, and its result holds the totals (`chunks.replaced`,
    `verify.mismatched`, ...) for a gate. `mcmcp_regions` submits exactly this; see
    [Region files](regions.md).

### Gates

`expect` maps paths in the result to what they must be:

```json
"expect": {"differ": 0, "totals.failed": 0, "block": {"in": ["minecraft:stone", "minecraft:air"]}}
```

A value compares for equality. An object of operators compares otherwise: `eq`, `ne`, `min`, `max`,
`lt`, `gt`, `in`, `contains`, `matches` (a regex), `exists`, `len`, `minLen`, `maxLen`.

- Tool and job steps also take `text` and `notText`, matched against the result's text.
- Run steps take `exit` (default 0), `stdout` and `notStdout` (a substring, or a `/regex/`), and `json`.
  `json` gates on the last JSON line the script printed, which is also the step's `result`.

A failed gate fails the step. Its `repair` and `attempts` come next, and after that the item fails.

### Placeholders

`${pid}` (the `as` name), `${item.x}` (from the item or its `with` file), `${vars.x}`, `${index}`,
`${steps.<id>.result.x}`, `${steps.<id>.line}`, `${lease.token}`, `${pipeline.id}` and
`${pipeline.directory}`. `$${` is a literal `${`. A string that is one placeholder keeps its value's
type, so `"from": "${item.camera}"` passes the array.

Placeholders are filled in inside `expect` as well as `args`, so a gate can name the item:
`"expect": {"text": "Taking control of MicaAlex at ${pid}"}`. Inside a `/regex/` the value is escaped,
so a pid with a `.` in it matches only itself. The regular expressions are Rust's, which have no
backreferences or look-around; a dry run says so when one uses them.

## Batches

`foreach` runs the steps once per item: `{items: [...], as: "pid", with: "out/${pid}/info.json"}`.
`with` names a JSON file read for each item, whose fields become `${item.*}`.

By default the first failed item stops the pipeline (`onItemFail: "stop"`). With `onItemFail: "next"`
a failed item is recorded and the batch goes on. To stop one fault that every item shares (a refused
write, a bad template) from failing the whole batch:

- `maxItemFailures` (default 3; 0 means no limit) stops the batch after that many failed items.
- `stopOnRepeatedFailure` (default true) stops it when two items in a row fail at the same step the
  same way, ignoring the item's own name and any numbers.

Resuming a stopped batch runs the items not yet run. Failed items stay failed.

## Players

A step that moves or uses a shared player runs inside a `player` block. The block asks for the
player's [lease](../reference/tools.md#server_player_lease) and queues for it, keeping its place for up to
`waitMinutes`. It renews the lease while long steps run and always releases it at the end.

- Tool steps inside the block get the lease's `leaseToken` automatically, and so does
  `client_screenshot` with `bringPlayer`, so a camera trip runs under the pipeline's lease rather than
  queueing behind it.
- Scripts get the token in their environment.
- If the lease is lost, the pipeline stops before the next step that needs it.
- A step that moves a player (`server_teleport_player`, or `bringPlayer`) is refused at submit unless
  it is inside a player block.
- `inputLock: "<client instance>"` locks that game client's keyboard and mouse for the block and gives
  them back however it ends, even on a failure or a cancel. `bringPlayer` needs it while the game
  window has focus, because a person may be playing.
- A `client_screenshot` from a far camera does not need `bringPlayer` on a server whose MCMCP has
  [`server_camera_chunks`](../reference/tools.md#server_camera_chunks): it is a remote camera, which
  streams that place's chunks for the shot and leaves the player where they are, so it needs no player
  block and does not queue for the lease. Use `bringPlayer` when the frame must show entities.
- A person can take a player for themselves with
  [`/mcmcp lease hold`](../reference/commands.md#mcmcp-lease), and no agent takes that over. A player
  someone is actively moving is not teleported until their keyboard and mouse have been quiet for 10 s.

If the lease is not granted in time, the pipeline **pauses** with nothing run as that player. The
summary says who holds the lease and for how long.

## Pauses, failures and resuming

A pipeline waits out a busy server by itself, for up to 30 minutes. It **pauses** instead of failing
in these cases, and a resume carries on from the same step:

- an emergency stop, or a server job paused by an operator or by the stop;
- a lease that was not granted in time;
- a game that has not been reachable for `instanceWaitSeconds` (600);
- a write whose link dropped mid-call, so whether it took effect is unknown. Resume with `rerun` or
  `skip` once you have checked the world.

```
mcmcp_pipeline {op: "resume", id: "p208v4"}                       # carry on
mcmcp_pipeline {op: "resume", id: "p208v4", rerun: true}          # run the in-flight step again
mcmcp_pipeline {op: "resume", id: "p208v4", from: "sa_06 / verify"}
mcmcp_pipeline {op: "resume", id: "p208v4", spec: {...}}          # with a corrected spec
mcmcp-orchestrator pipeline resume p208v4 --wait
mcmcp-orchestrator pipeline resume p208v4 --from player --spec fixed.json
```

What each option does depends on how the step it stopped at ended. A step can have **failed** (its
gate did not pass) or been **in flight** (the orchestrator stopped while it ran, so its effect is
unknown):

| Resume with | A failed step | A step in flight at a restart |
|-------------|---------------|-------------------------------|
| nothing | Runs again, in every item that failed. | Runs again if that is safe (read-only, `idempotent`, a job it can re-attach to); otherwise the resume is refused and asks for `rerun` or `skip`. |
| `rerun: true` | Runs again. | Runs again. |
| `skip: true` | The failed step the run stopped at is counted as skipped, and the pipeline goes on after it. Other items that failed run their failed step again. | Counted as skipped; the pipeline goes on after it. |
| `from: "step"` | When the failed step comes before `from`, it is skipped, not run again. `from` and every step after it run again. | The same. |

A player block around a step that is skipped or run again still runs again itself, to take the lease.
`from` with no item applies to every item that failed (or the one it stopped at). With an item,
`"sa_06 / verify"`, it applies to that item only. Steps already done stay done either way, so `from`
re-runs only the part of a failed item you name.

`spec` replaces the stored spec from then on: what you need when the mistake was in the spec itself
(a gate written wrong), since resuming the old spec would fail the same way. It must list the same
`foreach` items in the same order. It is checked as a submit is, and records are kept by step id.

`cancel` stops it: the call in flight is cancelled, a script's whole process tree is killed, and a
server job the step started is told to stop. A `regions` step is the exception: its import in
flight finishes, and the step stops before the next region.

## The queue: priority and how many run at once

A set number of pipelines run at once, 4 unless you change it. The rest wait as `queued` and start
as slots free up:

- **By priority, then in order of arrival.** A pipeline's `priority` is `high`, `normal` (the
  default) or `low`. Every queued `high` starts before any `normal`, and every `normal` before any
  `low`; within one priority, the first submitted starts first.
- **A running pipeline is never stopped for another.** Priority only decides who gets the next free
  slot. A `high` pipeline submitted while every slot is busy waits for one to free.
- **A resumed pipeline queues again with its priority**, at the back of that priority.

Set the priority in the spec (`"priority": "low"`), or when submitting, which wins over the spec's:

```
mcmcp_pipeline {op: "submit", spec: {...}, priority: "low"}
mcmcp-orchestrator pipeline submit sweep.json --priority low
```

Change it later, while it waits, with `reprioritize`. The pipeline keeps its place in arrival order
within its new priority. On a running pipeline, the change applies only to later queue decisions;
nothing stops.

```
mcmcp_pipeline {op: "reprioritize", id: "p208v4", priority: "high"}
mcmcp-orchestrator pipeline reprioritize p208v4 high
```

`list` starts with the slots (`running 2 of 4`). Each queued pipeline shows its priority and its
`queuePosition`, where 1 is the next to start once a slot is free. `status` on a queued pipeline
shows the same.

### How many run at once

Two settings decide it. Only a person can change them. Agents can read them in `list`, but no tool
changes them, because they decide how much of the machine and the games pipelines take.

- **The most running at once**: 1 to 32, default 4.
- **The most `low` pipelines running at once** (optional): a cap within that, so that a long
  background sweep never takes every slot. With no cap set, `low` pipelines are limited only by the
  first setting. A cap of 0 holds every `low` pipeline in the queue until you raise it. A `low`
  pipeline that this cap holds back does not hold back a `normal` one queued behind it.

Change them in the app's **Pipelines** tab (**At once** and **Low at most**, above the list), or from
a shell:

```bash
mcmcp-orchestrator pipeline config                        # print them
mcmcp-orchestrator pipeline config --max-running 6
mcmcp-orchestrator pipeline config --max-running-low 1    # 'none' removes the cap
```

A change takes effect while pipelines run. Raising a setting starts queued pipelines at once.
Lowering one stops nothing that is running: fewer start until enough have ended. The settings are
kept in `pipeline-settings.json` in the [state directory](orchestrator.md#where-state-lives). A
running orchestrator reads that file again every two seconds. A missing or damaged file means the
defaults.

## The summary

Every `status`, and every `wait` that ends, gives the same summary:

```
pipeline p208v4 'wings': FAILED at sa_06 / verify after 6m12s
  gate: verify: differ is 3, expected 0
  items: 1 ok, 1 failed of 2
  sa_06 failed  gen ok · write ops 2210, written 2210 · verify FAILED
    verify failed after 2 attempts: differ is 3, expected 0
    | fixed 12 cells
    log: .../pipelines/p208v4/logs/sa_06-fix-2.log
    undo: u1842, u1843
  sa_17 ok  gen ok · write ops 1980, written 1980 · verify differ 0
  logs: .../pipelines/p208v4
  resume: mcmcp_pipeline op resume id p208v4 | mcmcp-orchestrator pipeline resume p208v4 --wait
```

It stays about ten lines whatever the size of the batch. Failures come first, and each failed
script's last lines are shown inline. `status` with `detail: true` lists every step of every item.

## Safety

- **Run steps run scripts, not commands.** The working folder and the script must both be inside a
  [trusted folder](orchestrator.md#trusted-folders-approving-ahead-of-time), checked on their real
  paths. Inline code (`py -c`, `cmd /C`, `node -e`, `powershell -Command` and the like) is refused.
- **The gating policy applies.** A pipeline calls tools as its own caller (`pipeline-<id>`), through
  the same policy as any other call. A tool the policy would stop to ask about is refused at submit,
  because nobody is there to answer.
- **The emergency stop stops it.** A pipeline pauses on `/mcmcp estop` and does not resume by itself.

## Watching from the app

The orchestrator app has a **Pipelines** tab. Each run shows its label and id, who submitted it,
progress per item and per step, timings, the reason it stopped, and the logs and copied files. You
can resume, pause or cancel a run from there, and change a queued run's priority. Above the list,
the tab shows how many pipelines are running and lets you set
[how many run at once](#how-many-run-at-once). The tab's badge counts runs that are paused, or that
failed in the last 12 hours.

To keep the list short:

- **Sort** by what needs attention first (the default: running, then paused or failed, then finished),
  newest or oldest started, last changed, name, agent (grouped under each agent's name) or longest
  running. The choice is remembered.
- **Archive** a run that has stopped, or press **Archive all finished** for every done or cancelled
  one. An archived run leaves the list and the badge. Nothing is deleted: **Show archived** brings
  them back, each with a **Restore** button, and resuming an archived run restores it too. A running
  or queued run cannot be archived.

Agents can archive as well: `mcmcp_pipeline {op: "archive", id}` (or `ids: [...]`), `unarchive`, and
`list` leaves archived runs out unless given `includeArchived: true`. From a shell:
`mcmcp-orchestrator pipeline archive <id>...`, `unarchive`, and `list --all`.

Each run's folder holds `run.json` (the record), `logs/` and any copied files. These folders are
under `pipelines/` in the [state directory](orchestrator.md#where-state-lives).
