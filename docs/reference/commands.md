# Commands

```
/mcmcp <status|link|tools|sessions|token|reload|restart|stop|companion|chunks|estop|jobs|kill|notices|lease>
```

One command, seven subcommands. It exists because the failure modes of an embedded network service are
otherwise invisible from inside the game: "is it listening", "did anything connect", "what is my
token" and "pick up my config edit" all have to be answerable without alt-tabbing to a log file.

## Permissions

**Operator only** — permission level 2, in full.

There is no read-only subset. Every subcommand either reveals the endpoint address, reveals the
token, or restarts the service. In singleplayer you have level 4 automatically.

## `/mcmcp status`

The first thing to run when something is not connecting.

```
MCMCP instance: modB dev (modb-dev-3f2a1c)
  client — 1 session(s), 32 tool(s)
    http http://127.0.0.1:25585/mcp — listening
    orchestrator link 127.0.0.1:25580 — connected
  server — 0 session(s), 18 tool(s)
    http http://127.0.0.1:25586/mcp — listening
    orchestrator link 127.0.0.1:25580 — retrying
```

The instance name and id come first, and are shown even when nothing is running. With several games
open at once it is the only thing that says which one is answering.

Each transport is reported separately, because "the endpoint is up" stopped being one fact. An
instance whose HTTP port was taken but whose orchestrator link is connected is a perfectly working
instance; one whose port is fine but whose link is down is a different problem entirely.

With nothing running it reports the configured intent, so you can tell "disabled" from "failed to
bind":

```
No MCMCP endpoint is running.
Client endpoint enabled: true, server endpoint enabled: false. Check the game log for bind errors.
```

An endpoint bound beyond loopback is called out, as is authentication being off:

```
    HTTP authentication is DISABLED.
    Bound beyond loopback and reachable from the network.
```

## `/mark [note]`

A client command, so it works on any server, with or without MCMCP. It marks the block you are
looking at, or the spot you are standing on, with the note, for an agent to read with
`client_marks`. The agent is told at once. The "Mark this spot" key does the same without a note;
it is unbound until you bind it in Controls.

## `/mcmcp link`

The orchestrator link in detail. Separate from `status` because the answers point in different
directions and someone chasing one is not chasing the other.

```
MCMCP orchestrator link for modB dev (modb-dev-3f2a1c):
  client -> 127.0.0.1:25580: connected — connected to MCMCP Orchestrator 26.8.26
    Named as mod B (dev) in the orchestrator.
  Agent's task: Signal tests (2/5 done): test each [doing]
```

The last line is the task an agent is working on in this game, as the orchestrator last sent it:
from a task list the agent keeps with `mcmcp_tasks`. It reads "No task from the orchestrator" when
there is none.

| State | What to do |
| --- | --- |
| `disabled in the config` | Set `orchestrator.enableOrchestratorLink=true`, then `/mcmcp restart` |
| `connecting` | Nothing; it is mid-handshake |
| `retrying` | Start the orchestrator app |
| `waiting to be approved in the orchestrator` | Approve this instance in the app — it has heard you |
| `connected` | Nothing |
| `stopped` | Something only you can clear; the message says which. The link will not retry |

`stopped` covers a mismatched instance secret, a revoked approval, and an unsupported link protocol
version. Everything else retries forever, including reasons this build has never heard of — a newer
orchestrator inventing one is likelier than a genuinely fatal condition.

## `/mcmcp tools`

Every tool name the running endpoints expose, grouped by endpoint.

Useful for confirming that a tool another mod registered actually arrived, and for seeing the
client/server split first-hand — the same registry, filtered per side.

## `/mcmcp sessions`

```
client endpoint sessions:
  claude-code 2.1.0 — protocol 2025-06-18, up 214s, 1 subscription(s)
  curl 1.0 — protocol 2025-06-18, up 3s, 0 subscription(s), NOT INITIALIZED
```

Client name and version come from the `clientInfo` block sent at `initialize`.

`NOT INITIALIZED` means `notifications/initialized` was never sent — the client completed the
handshake's first half and stopped. That session can only call `ping` until it finishes.

Check this if something is acting on your world that you did not ask for.

## `/mcmcp token`

Shows the bearer token.

To a player, as a **click-to-copy** component: clicking puts it in your chat input box, ready to copy,
without it ever appearing as chat text. That is deliberate — chat scrollback ends up in screenshots
and, on some setups, in logging plugins.

To a console sender, as plain text. A console operator already has the config file.

With `requireAuth` off it says so instead:

```
Authentication is disabled, so there is no token.
Any process that can reach the endpoint can control this game.
```

## `/mcmcp reload`

Re-reads `config/mcmcp.cfg`.

Permission and limit changes take effect immediately — they are read per call. **Network settings do
not**: the bind address, port and worker pool are fixed when the socket is created. The reply says so:

```
MCMCP config reloaded. Network settings take effect on '/mcmcp restart'.
```

## `/mcmcp companion`

```
/mcmcp companion [status|list|allow <player>|revoke <player>|regions allow|revoke <player>|on|off]
```

The [server companion](../guide/companion.md).

| Subcommand | Does |
| --- | --- |
| `status`, `list` (default) | On or off, the allowlist (with names where the server knows them), and each connected player's grants, sessions and running calls |
| `allow <player>` | Adds the player, by UUID when the server knows them, and saves the config. Takes effect at once: their client gets the server's tools without rejoining. |
| `revoke <player>` | Removes them. Anything they had running is stopped and their client stops offering the server's tools. |
| `regions allow <player>`, `regions revoke <player>` | Adds or removes the player on `companion.regionPlayers`, which gives them the `regions` class (whole-chunk import, export and regenerate) without a permission mod. They must also be allowed. Takes effect at once. `status` lists who is on it. |
| `on`, `off` | Turns the companion on or off for everyone, at once, and saves the config. |

`allow`, `revoke`, `regions`, `on` and `off` need operator level 3. They are **refused when they arrive through an
MCMCP tool call**, for example `server_run_command`. An agent with command access, running as an
operator, could otherwise widen its own reach or give access to someone else. These are for a person
at the console or in the game.

`/mcmcp reload` also re-checks everyone's companion access.

## `/mcmcp notices`

```
/mcmcp notices [chat|actionbar|summary|off|default]
```

How you, the operator typing it, see agents' activity notices. With no argument it says your current
choice. `chat` is a grey line per agent every ten seconds; `actionbar` shows that line above the
hotbar and keeps it out of chat; `summary` is one chat line per agent every five minutes, with a count
and the latest change; `off` mutes them. `default` goes back to the server's
[`companion.notifyMode`](configuration.md#notifymode). The choice is kept with your player, so it
lasts across restarts, and it changes nothing for anyone else. In game only.

## `/mcmcp chunks`

```
/mcmcp chunks [release <id>|release all]
```

What MCMCP holds loaded, and how the server is doing:
- the chunk-loading state (`ok`, `throttled` or `paused`), with mean tick time and heap after
  garbage collection;
- held chunks against `chunks.maxHeldChunks`;
- loads in the last minute, and requests waiting;
- each hold, with its owner and time left.

`release <id>` ends one hold, and `release all` ends every hold. The chunks MCMCP loaded are unloaded
straight away. See [Chunk loading](tools.md#chunk-loading).

## `/mcmcp estop`

```
/mcmcp estop [reason]      set the emergency stop
/mcmcp estop status        what is running, for whom, and the jobs and sessions
/mcmcp estop reset         lift it
```

Sets MCMCP's [emergency stop](../guide/jobs.md#the-emergency-stop): writes are refused, running calls
stop at their next step, jobs pause, and connected clients stop driving their players. The stop is
saved with the world. `reset` must be typed by a person: it is refused when it arrives through a tool
call. After a reset, jobs the stop paused stay paused until `/mcmcp jobs resume`.

## `/mcmcp jobs`

```
/mcmcp jobs [list]
/mcmcp jobs pause|resume|kill <id|all>
```

The server's [background jobs](../guide/jobs.md), with their owners and progress. An operator's pause
holds a job until an operator resumes it.

## `/mcmcp kill`

```
/mcmcp kill session <id>
/mcmcp kill player <name>
```

Closes one MCP session, or one player's companion sessions, and cancels their calls. Session ids are
in `/mcmcp estop status`. A player's client reconnects on its next call unless you also revoke their
access with `/mcmcp companion revoke`.

## `/mcmcp lease`

```
/mcmcp lease hold <player> [minutes] [reason]
/mcmcp lease release <player>
/mcmcp lease status <player>
```

Takes a player away from the agents while a person uses them: no agent moves the player or uses
their items until it is released. It works like an agent's
[`server_player_lease`](tools.md#server_player_lease), with two differences. No agent can take it
over, not even with `force`. And it can only be taken or ended by a person, never through a tool
call. `hold` lasts 60 minutes unless you give a number (up to 24 hours). An agent's lease on the
player ends at once, with its slots put back. Agents waiting for the player keep their places and go
next after `release`. `release` also ends an agent's lease. `status` says who holds the player, for
how long, and how many wait.

A person who is simply playing is protected as well: their client tells the server when its
keyboard or mouse is used. `server_teleport_player` and `bringPlayer` then wait until it has been
quiet for 10 s.

## `/mcmcp restart`

Stops both endpoints, re-reads the config, and starts whichever should be running. Then prints
`status`.

A full stop and start rather than mutating live settings, for the reason above: a "reload" that did
not rebind would silently apply only half the file.

Use this after a port conflict, after editing network settings, or when an endpoint is wedged.

## `/mcmcp stop`

Stops both endpoints immediately and releases the ports. Sessions are closed and any pending
server-to-client request is failed rather than left hanging.

```
MCMCP endpoints stopped. Use '/mcmcp restart' to bring them back.
```

The game keeps running. This is the fastest way to cut off access without quitting.

## Tab completion

Subcommand names complete on the first argument, `companion` subcommands on the second, and online
player names after `allow` and `revoke`.
