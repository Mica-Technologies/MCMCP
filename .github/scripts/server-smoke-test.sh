#!/usr/bin/env bash
#
# Boot a dedicated server via `./gradlew runServer`, assert it starts, then drive a real MCP
# handshake against the server endpoint it exposes.
#
# Two distinct things are being checked here, and both are invisible to `./gradlew build`:
#
#   1. That the mod can LOAD on a dedicated server. A client-only class referenced from common
#      code, a client mod declared as a hard dependency, or a Side.CLIENT handler touching
#      Minecraft compiles perfectly and only fails at server startup. For MCMCP this is a live
#      risk on every commit — the mod is deliberately full of client-only code (ClientThreadBridge,
#      the screenshot and input tools) and the only thing keeping it off the server is the proxy
#      split. A missed import in common code breaks that silently.
#
#   2. That the MCP endpoint actually WORKS. Unit tests cover the wire format with no socket, and
#      a compiling transport proves nothing about whether it binds, authenticates, negotiates a
#      protocol version and lists tools. This drives the same sequence a real client does:
#      initialize -> notifications/initialized -> tools/list.
#
#   3. That the ORCHESTRATOR LINK dials out and serves the same dispatcher. A stub orchestrator
#      listens before the server starts, accepts the instance's outbound link, and drives the same
#      MCP sequence over it. LinkFraming and LinkHandshake are unit-tested against byte arrays,
#      which proves nothing about whether a socket is ever opened or whether what arrives on it
#      reaches the dispatcher. It also cross-checks the instance id from the handshake against the
#      one mcmcp_endpoint_info reports, because two sources for one fact is how they drift.
#
# `runServer` never returns on success, so it runs in the background while the log is tailed for a
# verdict, then gets shut down.
#
# Env:
#   SMOKE_TIMEOUT   seconds to wait for startup (default 900)
#   SMOKE_LOG       log file path (default server-smoke.log)
#   MCP_PORT        server-endpoint port (default 25588; see addon.gradle for how it is derived)
#   LINK_PORT       stub orchestrator port (default 25580, matching the mod's config default)

set -uo pipefail

TIMEOUT="${SMOKE_TIMEOUT:-900}"
LOG="${SMOKE_LOG:-server-smoke.log}"

# addon.gradle passes -Dmcmcp.dev.port=25587 to runServer, and McmcpConfig treats that as a BASE:
# clientPort = base, serverPort = base + 1. The server endpoint is therefore 25588.
MCP_PORT="${MCP_PORT:-25588}"

# The mod's orchestrator.orchestratorPort default. The stub has to be listening BEFORE the server
# starts: the link dials during FMLServerStartingEvent, and while it would retry with backoff, a
# stub started afterwards would turn a wiring bug into a timing-dependent pass.
LINK_PORT="${LINK_PORT:-25580}"
LINK_RESULT="$(mktemp)"
STUB_SCRIPT="$(dirname "$0")/stub-orchestrator.py"

# buildscript.properties sets separateRunDirectories = true, so runServer's working directory is
# run/server rather than run.
RUN_DIR="run/server"
CONFIG_FILE="${RUN_DIR}/config/mcmcp.cfg"

SUCCESS_RE='Done \([0-9.]+s\)!'
FAILURE_RE='Encountered an unexpected exception|MissingModsException|for invalid side|A fatal error has occurred|The state engine was in incorrect state|Failed to start the minecraft server|FML has found a problem'

# Write the EULA into both candidate directories. separateRunDirectories is true today, so
# run/server is the one that matters — but writing both keeps this working if it is ever flipped
# back. Getting it wrong is invisible locally, where an already-accepted run/eula.txt lingers from
# earlier manual runs, and only shows up on a clean CI checkout as "Minecraft EULA not accepted".
mkdir -p run "${RUN_DIR}"
printf 'eula=true\n' > run/eula.txt
printf 'eula=true\n' > "${RUN_DIR}/eula.txt"

PYTHON_BIN="$(command -v python3 || command -v python || true)"
if [ -z "$PYTHON_BIN" ]; then
  echo "==> FAIL: no python3 on PATH; the stub orchestrator needs it"
  exit 1
fi

echo "==> Starting stub orchestrator on 127.0.0.1:${LINK_PORT}"
"$PYTHON_BIN" "$STUB_SCRIPT" "$LINK_PORT" "$LINK_RESULT" "$TIMEOUT" &
STUB_PID=$!

# An emergency stop survives a restart; one left by an earlier local run would refuse every write.
rm -f "${RUN_DIR}/world/mcmcp-estop.json"

echo "==> Starting dedicated server (timeout ${TIMEOUT}s)"
./gradlew runServer \
  -Dhttp.socketTimeout=60000 -Dhttp.connectionTimeout=60000 \
  -Dorg.gradle.internal.http.socketTimeout=60000 \
  -Dorg.gradle.internal.http.connectionTimeout=60000 \
  > "$LOG" 2>&1 &
GRADLE_PID=$!

verdict="timeout"
elapsed=0
while [ "$elapsed" -lt "$TIMEOUT" ]; do
  if grep -qE "$FAILURE_RE" "$LOG" 2>/dev/null; then
    verdict="crash"
    break
  fi
  if grep -qE "$SUCCESS_RE" "$LOG" 2>/dev/null; then
    verdict="ok"
    break
  fi
  if ! kill -0 "$GRADLE_PID" 2>/dev/null; then
    # Gradle exited without ever printing "Done (" — build failure or early abort.
    verdict="exited"
    break
  fi
  sleep 5
  elapsed=$((elapsed + 5))
done

shutdown_server() {
  echo "==> Stopping server"
  kill "$STUB_PID" 2>/dev/null
  kill "$GRADLE_PID" 2>/dev/null
  # The Gradle wrapper spawns the server in a child JVM; kill that too so the runner does not
  # hang waiting on an orphan.
  pkill -f 'net.minecraft.server' 2>/dev/null
  pkill -f 'GradleWrapperMain' 2>/dev/null
  wait "$GRADLE_PID" 2>/dev/null
}

report_failure() {
  echo "==> FAIL: $1"
  echo "----- matching failure lines -----"
  grep -nE "$FAILURE_RE" "$LOG" | head -20
  echo "----- last 120 log lines -----"
  tail -120 "$LOG"
}

if [ "$verdict" != "ok" ]; then
  shutdown_server
  report_failure "dedicated server did not start (${verdict}, after ${elapsed}s)"
  exit 1
fi

echo "==> Server started after ${elapsed}s"
grep -E "$SUCCESS_RE" "$LOG" | head -1

# ---------------------------------------------------------------------------
# MCP handshake
# ---------------------------------------------------------------------------

mcp_failure() {
  echo "==> FAIL: $1"
  echo "----- MCMCP log lines -----"
  grep -n 'MCMCP' "$LOG" | tail -40
  echo "----- last 60 log lines -----"
  tail -60 "$LOG"
  shutdown_server
  exit 1
}

echo "==> Reading the generated API token from ${CONFIG_FILE}"
if [ ! -f "$CONFIG_FILE" ]; then
  mcp_failure "MCMCP never wrote a config file — the mod did not reach preInit"
fi

# The Forge config format is `S:authToken=<value>`; take the last match so a commented example
# above the real entry cannot win.
TOKEN="$(grep -E '^\s*S:authToken=' "$CONFIG_FILE" | tail -1 | cut -d= -f2- | tr -d '[:space:]')"
if [ -z "$TOKEN" ]; then
  mcp_failure "no authToken in ${CONFIG_FILE} — token generation did not run"
fi
echo "==> Token present (${#TOKEN} characters)"

# The endpoint binds during FMLServerStartingEvent, which fires just before "Done (". Give the
# socket a moment rather than racing it.
for _ in 1 2 3 4 5 6 7 8 9 10; do
  if curl -fsS --max-time 5 "http://127.0.0.1:${MCP_PORT}/mcp/health" > /dev/null 2>&1; then
    break
  fi
  sleep 2
done

echo "==> Health probe"
HEALTH="$(curl -fsS --max-time 5 "http://127.0.0.1:${MCP_PORT}/mcp/health" 2>&1)" \
  || mcp_failure "health endpoint did not respond on port ${MCP_PORT}: ${HEALTH}"
echo "    ${HEALTH}"
case "$HEALTH" in
  *'"side":"server"'*) ;;
  *) mcp_failure "health endpoint did not identify itself as the server side: ${HEALTH}" ;;
esac

# Authentication has to actually be enforced. A regression that accepts unauthenticated requests
# would pass every other check in this script.
echo "==> Rejecting an unauthenticated request"
UNAUTH_STATUS="$(curl -s -o /dev/null -w '%{http_code}' --max-time 5 \
  -X POST "http://127.0.0.1:${MCP_PORT}/mcp" \
  -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}')"
if [ "$UNAUTH_STATUS" != "401" ]; then
  mcp_failure "an unauthenticated initialize returned HTTP ${UNAUTH_STATUS}, expected 401"
fi

echo "==> initialize"
INIT_HEADERS="$(mktemp)"
INIT_BODY="$(curl -fsS --max-time 10 -D "$INIT_HEADERS" \
  -X POST "http://127.0.0.1:${MCP_PORT}/mcp" \
  -H "Authorization: Bearer ${TOKEN}" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json' \
  -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"mcmcp-smoke-test","version":"1.0"}}}' 2>&1)" \
  || mcp_failure "initialize request failed: ${INIT_BODY}"

echo "    ${INIT_BODY}"
case "$INIT_BODY" in
  *'"protocolVersion":"2025-06-18"'*) ;;
  *) mcp_failure "initialize did not negotiate 2025-06-18: ${INIT_BODY}" ;;
esac
case "$INIT_BODY" in
  *'"serverInfo"'*) ;;
  *) mcp_failure "initialize response has no serverInfo: ${INIT_BODY}" ;;
esac

SESSION_ID="$(grep -i '^Mcp-Session-Id:' "$INIT_HEADERS" | tail -1 | cut -d: -f2- | tr -d '[:space:]')"
rm -f "$INIT_HEADERS"
if [ -z "$SESSION_ID" ]; then
  mcp_failure "initialize did not return an Mcp-Session-Id header"
fi
echo "==> Session ${SESSION_ID}"

echo "==> notifications/initialized"
NOTIFY_STATUS="$(curl -s -o /dev/null -w '%{http_code}' --max-time 10 \
  -X POST "http://127.0.0.1:${MCP_PORT}/mcp" \
  -H "Authorization: Bearer ${TOKEN}" \
  -H "Mcp-Session-Id: ${SESSION_ID}" \
  -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","method":"notifications/initialized"}')"
if [ "$NOTIFY_STATUS" != "202" ]; then
  mcp_failure "notifications/initialized returned HTTP ${NOTIFY_STATUS}, expected 202"
fi

echo "==> tools/list"
TOOLS_BODY="$(curl -fsS --max-time 10 \
  -X POST "http://127.0.0.1:${MCP_PORT}/mcp" \
  -H "Authorization: Bearer ${TOKEN}" \
  -H "Mcp-Session-Id: ${SESSION_ID}" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json' \
  -d '{"jsonrpc":"2.0","id":2,"method":"tools/list"}' 2>&1)" \
  || mcp_failure "tools/list request failed: ${TOOLS_BODY}"

# Spot-check one tool from each registration path: a common one and a server-only one. If either
# is missing, registration ran but something filtered it out.
for expected in '"mcmcp_endpoint_info"' '"game_dump_registries"' '"server_get_blocks"' '"server_stop"' \
                '"server_profile_ticking"' '"server_census"' '"game_cpu_sample"' \
                '"game_heap_histogram"'; do
  case "$TOOLS_BODY" in
    *"$expected"*) echo "    found ${expected}" ;;
    *) mcp_failure "tools/list is missing ${expected}: ${TOOLS_BODY}" ;;
  esac
done

# A client-only tool listed on the server endpoint means the side filter is broken, which would
# hand a model a tool that can never work.
case "$TOOLS_BODY" in
  *'"client_screenshot"'*)
    mcp_failure "tools/list exposed the client-only tool client_screenshot on the server endpoint"
    ;;
esac

echo "==> tools/call mcmcp_endpoint_info"
CALL_BODY="$(curl -fsS --max-time 10 \
  -X POST "http://127.0.0.1:${MCP_PORT}/mcp" \
  -H "Authorization: Bearer ${TOKEN}" \
  -H "Mcp-Session-Id: ${SESSION_ID}" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json' \
  -d '{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"mcmcp_endpoint_info","arguments":{}}}' 2>&1)" \
  || mcp_failure "tools/call request failed: ${CALL_BODY}"

case "$CALL_BODY" in
  *'"isError":false'*) echo "    call succeeded" ;;
  *) mcp_failure "tools/call did not return a successful result: ${CALL_BODY}" ;;
esac
case "$CALL_BODY" in
  *'"side": "server"'*|*'"side":"server"'*) ;;
  *) mcp_failure "endpoint_info did not report the server side: ${CALL_BODY}" ;;
esac

# The process identity. It is what tells two games launched from one directory apart, and the
# failure it exists to prevent is silent -- a stale endpoint answering for a build nobody is
# working on -- so its absence has to be loud here instead.
case "$CALL_BODY" in
  *'"pid"'*) ;;
  *) mcp_failure "endpoint_info did not report a process id: ${CALL_BODY}" ;;
esac
case "$CALL_BODY" in
  *'"startedAt"'*) ;;
  *) mcp_failure "endpoint_info did not report a process start time: ${CALL_BODY}" ;;
esac

# The ticking profile is the one performance tool that cannot be unit-tested: it drives Forge's
# TimeTracker on the server thread and reads live tile entities back. One second is enough to prove
# the round trip -- enable, tick, read, reset -- on a real dedicated server, which is also where a
# client class leaking into PerformanceTools would surface.
echo "==> tools/call server_profile_ticking"
PROFILE_BODY="$(curl -fsS --max-time 30 \
  -X POST "http://127.0.0.1:${MCP_PORT}/mcp" \
  -H "Authorization: Bearer ${TOKEN}" \
  -H "Mcp-Session-Id: ${SESSION_ID}" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json' \
  -d '{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"server_profile_ticking","arguments":{"duration_seconds":1,"top":1}}}' 2>&1)" \
  || mcp_failure "server_profile_ticking request failed: ${PROFILE_BODY}"

case "$PROFILE_BODY" in
  *'"isError":false'*) echo "    call succeeded" ;;
  *) mcp_failure "server_profile_ticking did not return a successful result: ${PROFILE_BODY}" ;;
esac
# No ticks observed means the tick recorder never subscribed, and every tick statistic is empty.
case "$PROFILE_BODY" in
  *'ticksObserved\":0,'*|*'ticksObserved":0,'*)
    mcp_failure "server_profile_ticking observed no ticks: ${PROFILE_BODY}"
    ;;
  *'ticksObserved'*) ;;
  *) mcp_failure "server_profile_ticking did not report ticksObserved: ${PROFILE_BODY}" ;;
esac

# A misspelled argument must be refused, naming the real one, rather than ignored. Ignoring it ran
# the tool on a default nobody chose and reported success, which is the failure this guards.
echo "==> tools/call with a misspelled argument"
MISSPELT_BODY="$(curl -fsS --max-time 10 \
  -X POST "http://127.0.0.1:${MCP_PORT}/mcp" \
  -H "Authorization: Bearer ${TOKEN}" \
  -H "Mcp-Session-Id: ${SESSION_ID}" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json' \
  -d '{"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"server_profile_ticking","arguments":{"durationSeconds":1}}}' 2>&1)" \
  || mcp_failure "misspelled-argument request failed: ${MISSPELT_BODY}"

case "$MISSPELT_BODY" in
  *'"isError":true'*) ;;
  *) mcp_failure "a misspelled argument was not refused: ${MISSPELT_BODY}" ;;
esac
case "$MISSPELT_BODY" in
  *"did you mean 'duration_seconds'"*) echo "    refused, naming duration_seconds" ;;
  *) mcp_failure "the refusal did not name the real argument: ${MISSPELT_BODY}" ;;
esac

# A @SideOnly(CLIENT) method on a vanilla class is stripped from a dedicated server, but unlike a
# client class it does not fail at load: it throws NoSuchMethodError on the first call. Nothing
# above calls into those paths, so Biome.getBiomeName and CreativeTabs.getIndex shipped broken
# (issue #25). These calls reach the biome lookup and the creative tab of every vanilla item.
echo "==> tools/call server_world_info (for the spawn point)"
WORLD_BODY="$(curl -fsS --max-time 10 \
  -X POST "http://127.0.0.1:${MCP_PORT}/mcp" \
  -H "Authorization: Bearer ${TOKEN}" \
  -H "Mcp-Session-Id: ${SESSION_ID}" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json' \
  -d '{"jsonrpc":"2.0","id":6,"method":"tools/call","params":{"name":"server_world_info","arguments":{}}}' 2>&1)" \
  || mcp_failure "server_world_info request failed: ${WORLD_BODY}"

# Spawn chunks stay loaded on a dedicated server, so the spawn point is a position that is sure to
# reach the biome lookup rather than stop at loaded=false.
SPAWN="$(printf '%s' "$WORLD_BODY" | "$PYTHON_BIN" -c '
import json, sys
body = json.load(sys.stdin)
for dim in body["result"]["structuredContent"]["dimensions"]:
    if dim.get("dimension") == 0:
        p = dim["spawnPoint"]
        print(p["x"], p["y"], p["z"])
        break
' 2>&1)" || mcp_failure "could not read the overworld spawn point from server_world_info: ${WORLD_BODY}"
read -r SPAWN_X SPAWN_Y SPAWN_Z <<< "$SPAWN"

# No player ever joins this server, so the overworld stops ticking tile entities 300 ticks after it
# starts (#101). The idle count is read by reflection; -1 would mean the field was not found.
printf '%s' "$WORLD_BODY" | "$PYTHON_BIN" -c '
import json, sys
body = json.load(sys.stdin)
for dim in body["result"]["structuredContent"]["dimensions"]:
    assert "entitiesTicking" in dim, dim
    idle = dim.get("idleTicks", 0)
    assert idle != -1, "the idle tick count could not be read"
    # Observed (#140), so it lags the rule by up to a window of sampled ticks either side of the
    # cutoff. Nothing on this server cancels the update, so a stop is always vanilla'"'"'s.
    if idle < 300:
        assert dim["entitiesTicking"], dim
    elif idle > 400:
        assert not dim["entitiesTicking"], dim
    if not dim["entitiesTicking"]:
        assert dim["entitiesTickingReason"] == "idleCutoff", dim
    else:
        assert "entitiesTickingReason" not in dim, dim
' || mcp_failure "server_world_info did not report entitiesTicking consistently: ${WORLD_BODY}"
echo "    every dimension reports entitiesTicking"

echo "==> tools/call server_get_block at spawn (${SPAWN_X} ${SPAWN_Y} ${SPAWN_Z})"
BLOCK_BODY="$(curl -fsS --max-time 10 \
  -X POST "http://127.0.0.1:${MCP_PORT}/mcp" \
  -H "Authorization: Bearer ${TOKEN}" \
  -H "Mcp-Session-Id: ${SESSION_ID}" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json' \
  -d "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":{\"name\":\"server_get_block\",\"arguments\":{\"x\":${SPAWN_X},\"y\":${SPAWN_Y},\"z\":${SPAWN_Z}}}}" 2>&1)" \
  || mcp_failure "server_get_block request failed: ${BLOCK_BODY}"

case "$BLOCK_BODY" in
  *'"isError":false'*) ;;
  *) mcp_failure "server_get_block did not return a successful result: ${BLOCK_BODY}" ;;
esac
case "$BLOCK_BODY" in
  *'"biome":"minecraft:'*) echo "    call succeeded, biome reported" ;;
  *) mcp_failure "server_get_block did not report a biome id at spawn: ${BLOCK_BODY}" ;;
esac

echo "==> tools/call game_dump_registries for minecraft"
DUMP_BODY="$(curl -fsS --max-time 30 \
  -X POST "http://127.0.0.1:${MCP_PORT}/mcp" \
  -H "Authorization: Bearer ${TOKEN}" \
  -H "Mcp-Session-Id: ${SESSION_ID}" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json' \
  -d '{"jsonrpc":"2.0","id":8,"method":"tools/call","params":{"name":"game_dump_registries","arguments":{"namespace":"minecraft","display_names":false}}}' 2>&1)" \
  || mcp_failure "game_dump_registries request failed: ${DUMP_BODY}"

case "$DUMP_BODY" in
  *'"isError":false'*) echo "    call succeeded" ;;
  *) mcp_failure "game_dump_registries did not return a successful result: ${DUMP_BODY}" ;;
esac

# ---------------------------------------------------------------------------
# Undo points: write, list, restore, read back
# ---------------------------------------------------------------------------

# One tools/call; prints the body. $1 = id, $2 = tool, $3 = arguments as JSON.
mcp_call() {
  curl -fsS --max-time 60 \
    -X POST "http://127.0.0.1:${MCP_PORT}/mcp" \
    -H "Authorization: Bearer ${TOKEN}" \
    -H "Mcp-Session-Id: ${SESSION_ID}" \
    -H 'Content-Type: application/json' \
    -H 'Accept: application/json' \
    -d "{\"jsonrpc\":\"2.0\",\"id\":$1,\"method\":\"tools/call\",\"params\":{\"name\":\"$2\",\"arguments\":$3}}" 2>&1
}

# World edits are off by default. Turned on for this check through the config and /mcmcp reload,
# which is also how an operator would do it, and put back to whatever they were afterwards — a local
# run/server config may have had them on already.
echo "==> undo points: enable world edits"
WORLD_EDITS_WERE="$(grep -o 'B:allowWorldEdits=[a-z]*' "$CONFIG_FILE" | head -1)"
sed -i 's/B:allowWorldEdits=false/B:allowWorldEdits=true/' "$CONFIG_FILE"
# A cold CI runner's first ticks are slow enough to put the server in "paused", which refuses writes
# until it has been healthy for a while (#133). That is the health gate working, not a fault; wait it
# out rather than fail on it: first, because the reload below is refused while paused too, and then
# nothing says so. A server still refusing after a minute is a real failure.
for _ in $(seq 1 60); do
  HEALTH_BODY="$(mcp_call 19 game_health '{}')" || mcp_failure "game_health failed: ${HEALTH_BODY}"
  case "$HEALTH_BODY" in *'"refusesWrites":false'*) break ;; esac
  sleep 1
done
case "$HEALTH_BODY" in
  *'"refusesWrites":false'*) ;;
  *) mcp_failure "the server still refused writes a minute after start: ${HEALTH_BODY}" ;;
esac
RELOAD_BODY="$(mcp_call 20 server_run_command '{"command":"mcmcp reload"}')" \
  || mcp_failure "reloading the config failed: ${RELOAD_BODY}"
case "$RELOAD_BODY" in
  *'"isError":true'*) mcp_failure "the config reload was refused: ${RELOAD_BODY}" ;;
esac

UNDO_Y=$((SPAWN_Y + 40))
echo "==> undo points: fill gold at ${SPAWN_X} ${UNDO_Y} ${SPAWN_Z}"
FILL_BODY="$(mcp_call 21 server_set_blocks "{\"mode\":\"fill\",\"block\":\"minecraft:gold_block\",\"x\":${SPAWN_X},\"y\":${UNDO_Y},\"z\":${SPAWN_Z},\"toX\":$((SPAWN_X + 2)),\"toY\":$((UNDO_Y + 1)),\"toZ\":$((SPAWN_Z + 2))}")" \
  || mcp_failure "server_set_blocks request failed: ${FILL_BODY}"
UNDO_ID="$(printf '%s' "$FILL_BODY" | grep -o '"undoPoint":"u[0-9]*"' | head -1 | sed 's/.*"\(u[0-9]*\)"/\1/')"
[ -n "$UNDO_ID" ] || mcp_failure "server_set_blocks left no undo point: ${FILL_BODY}"
echo "    wrote 18 blocks, undo point ${UNDO_ID}"

LIST_BODY="$(mcp_call 22 server_undo '{"op":"list"}')" || mcp_failure "server_undo list failed: ${LIST_BODY}"
case "$LIST_BODY" in
  *"\"id\":\"${UNDO_ID}\""*) echo "    listed" ;;
  *) mcp_failure "server_undo list did not include ${UNDO_ID}: ${LIST_BODY}" ;;
esac
MINE_BODY="$(mcp_call 221 server_undo '{"op":"list","by":"me"}')" || mcp_failure "server_undo list by me failed: ${MINE_BODY}"
case "$MINE_BODY" in
  *"\"id\":\"${UNDO_ID}\""*'"yours":true'*) echo "    listed as this caller's own with by: me" ;;
  *) mcp_failure "server_undo list by me did not include ${UNDO_ID} as yours: ${MINE_BODY}" ;;
esac

RESTORE_BODY="$(mcp_call 23 server_undo "{\"op\":\"restore\",\"id\":\"${UNDO_ID}\"}")" \
  || mcp_failure "server_undo restore failed: ${RESTORE_BODY}"
case "$RESTORE_BODY" in
  *'"isError":false'*'"restored"'*|*'"restored"'*'"isError":false'*) echo "    restored" ;;
  *) mcp_failure "server_undo restore did not succeed: ${RESTORE_BODY}" ;;
esac

AFTER_BODY="$(mcp_call 24 server_get_block "{\"x\":$((SPAWN_X + 1)),\"y\":$((UNDO_Y + 1)),\"z\":$((SPAWN_Z + 1))}")" \
  || mcp_failure "server_get_block after restore failed: ${AFTER_BODY}"
case "$AFTER_BODY" in
  *'gold_block'*) mcp_failure "the gold is still there after the restore: ${AFTER_BODY}" ;;
  *) echo "    the block is back to what it was" ;;
esac

echo "==> undo points: /fill through server_run_command, then restore it"
CMD_BODY="$(mcp_call 26 server_run_command "{\"command\":\"fill ${SPAWN_X} ${UNDO_Y} ${SPAWN_Z} $((SPAWN_X + 1)) ${UNDO_Y} $((SPAWN_Z + 1)) minecraft:diamond_block\"}")" \
  || mcp_failure "the fill command failed: ${CMD_BODY}"
CMD_UNDO="$(printf '%s' "$CMD_BODY" | grep -o '"undoPoint":"u[0-9]*"' | head -1 | sed 's/.*"\(u[0-9]*\)"/\1/')"
[ -n "$CMD_UNDO" ] || mcp_failure "the fill command left no undo point: ${CMD_BODY}"
CMD_RESTORE="$(mcp_call 27 server_undo "{\"op\":\"restore\",\"id\":\"${CMD_UNDO}\"}")" \
  || mcp_failure "restoring the fill failed: ${CMD_RESTORE}"
CMD_AFTER="$(mcp_call 28 server_get_block "{\"x\":${SPAWN_X},\"y\":${UNDO_Y},\"z\":${SPAWN_Z}}")" \
  || mcp_failure "server_get_block after the fill restore failed: ${CMD_AFTER}"
case "$CMD_AFTER" in
  *'diamond_block'*) mcp_failure "the diamond is still there after restoring ${CMD_UNDO}: ${CMD_AFTER}" ;;
  *) echo "    /fill left ${CMD_UNDO}, and restoring it put the blocks back" ;;
esac

# Biomes written by column (#258): a dry run, the write, a read-back, an expectation that conflicts,
# the undo restore and a read-back. A mushroom island is never where a world spawns, so every column
# of the box changes. The spawn chunks are always loaded.
echo "==> server_set_biomes: dry run, write, read back, conflict, undo"
BIOME_BOX="\"x\":${SPAWN_X},\"z\":${SPAWN_Z},\"toX\":$((SPAWN_X + 3)),\"toZ\":$((SPAWN_Z + 3))"
BIOME_DRY="$(mcp_call 2580 server_set_biomes "{${BIOME_BOX},\"biome\":\"minecraft:mushroom_island\",\"dryRun\":true}")" \
  || mcp_failure "server_set_biomes dry run failed: ${BIOME_DRY}"
BIOME_SET="$(mcp_call 2581 server_set_biomes "{${BIOME_BOX},\"biome\":\"minecraft:mushroom_island\"}")" \
  || mcp_failure "server_set_biomes failed: ${BIOME_SET}"
BIOME_READ="$(mcp_call 2582 server_get_biomes "{${BIOME_BOX},\"step\":1,\"format\":\"grid\",\"predict\":false}")" \
  || mcp_failure "server_get_biomes after the biome write failed: ${BIOME_READ}"
BIOME_ABORT="$(mcp_call 2583 server_set_biomes "{${BIOME_BOX},\"biome\":\"minecraft:desert\",\"expect\":\"minecraft:plains\",\"onConflict\":\"abort\"}")" \
  || mcp_failure "server_set_biomes with an expectation failed outright: ${BIOME_ABORT}"
BIOME_UNDO="$(printf '%s' "$BIOME_SET" | grep -o '"undoPoint":"u[0-9]*"' | head -1 | sed 's/.*"\(u[0-9]*\)"/\1/')"
[ -n "$BIOME_UNDO" ] || mcp_failure "server_set_biomes left no undo point: ${BIOME_SET}"
BIOME_RESTORE="$(mcp_call 2584 server_undo "{\"op\":\"restore\",\"id\":\"${BIOME_UNDO}\"}")" \
  || mcp_failure "restoring the biome write failed: ${BIOME_RESTORE}"
BIOME_BACK="$(mcp_call 2585 server_get_biomes "{${BIOME_BOX},\"step\":1,\"format\":\"grid\",\"predict\":false}")" \
  || mcp_failure "server_get_biomes after the biome restore failed: ${BIOME_BACK}"
BIOME_EMPTY="$(mcp_call 2586 server_set_biomes "{\"x\":${SPAWN_X},\"z\":${SPAWN_Z},\"palette\":[\"minecraft:desert\"],\"cells\":[]}")" || true
printf '%s\n%s\n%s\n%s\n%s\n%s\n%s\n' "$BIOME_DRY" "$BIOME_SET" "$BIOME_READ" "$BIOME_ABORT" "$BIOME_RESTORE" \
  "$BIOME_BACK" "$BIOME_EMPTY" | "$PYTHON_BIN" -c '
import json, sys
rows = [json.loads(line)["result"] for line in sys.stdin if line.strip()]
dry, written, read, aborted, restore, back, empty = rows
for row in (dry, written, read, aborted, restore, back):
    assert not row.get("isError"), row
dry, written, read, aborted, restore, back = (row["structuredContent"] for row in (dry, written, read, aborted, restore, back))
assert dry["dryRun"] and dry["wouldChange"] == 16 and "undoPoint" not in dry, dry
assert dry["changes"][0]["to"] == "minecraft:mushroom_island", dry
assert written["changed"] == 16 and written["conflicts"] == 0 and written["undoPoint"], written
assert written["refresh"]["chunks"] >= 1, written
grid = read["grid"]
assert [grid["palette"][i] for i in grid["indexes"]] == ["minecraft:mushroom_island"] * 16, grid
assert aborted["aborted"] and aborted["conflicts"] == 16, aborted
assert restore["restored"] == written["undoPoint"] and restore["kind"] == "biomes" and restore["changed"] == 16, restore
grid = back["grid"]
assert "minecraft:mushroom_island" not in [grid["palette"][i] for i in grid["indexes"] if i >= 0], grid
assert empty.get("isError"), empty
' || mcp_failure "server_set_biomes did not write, read back and undo as it should"
echo "    16 columns written, read back, refused on a conflicting expectation, and put back by undo"

# Whole chunks as region files (#260): export a 2x2 box of the spawn chunks, send the files back in
# with game_put_file, build in the box, import a dry run and then the export over it, read back, undo
# the import from its backup and read back again. Then the two refusals: a registry naming a block
# this server lacks, and a region file whose header is garbage. The spawn chunks are always loaded,
# so this is the in-place path; nobody is online, so nothing waits for a player.
echo "==> region export, upload, import, verify and undo"
MCP_PORT="$MCP_PORT" MCP_TOKEN="$TOKEN" MCP_SESSION="$SESSION_ID" "$PYTHON_BIN" -c '
import base64, hashlib, json, os, sys, urllib.request

port, token, session = os.environ["MCP_PORT"], os.environ["MCP_TOKEN"], os.environ["MCP_SESSION"]
sx, sy, sz = (int(v) for v in sys.argv[1:4])
cx, cz = sx >> 4, sz >> 4
box = {"x": cx, "z": cz, "toX": cx + 1, "toZ": cz + 1}
region = [cx >> 5, cz >> 5]
counter = [2600]

def call(name, args):
    counter[0] += 1
    body = json.dumps({"jsonrpc": "2.0", "id": counter[0], "method": "tools/call",
                       "params": {"name": name, "arguments": args}}).encode("utf-8")
    request = urllib.request.Request("http://127.0.0.1:%s/mcp" % port, data=body, headers={
        "Authorization": "Bearer " + token, "Mcp-Session-Id": session,
        "Content-Type": "application/json", "Accept": "application/json"})
    with urllib.request.urlopen(request, timeout=300) as response:
        return json.loads(response.read().decode("utf-8"))["result"]

def ok(result, what):
    assert not result.get("isError"), (what, result)
    return result["structuredContent"]

def upload(group, name, data):
    digest = hashlib.sha256(data).hexdigest()
    step = 512 * 1024
    offset = 0
    while True:
        piece = data[offset:offset + step]
        args = {"group": group, "name": name, "offset": offset, "total": len(data),
                "data": base64.b64encode(piece).decode("ascii")}
        if offset + len(piece) == len(data):
            args["sha256"] = digest
        sent = ok(call("game_put_file", args), "upload " + name)
        offset += len(piece)
        if offset >= len(data):
            assert sent["complete"] and sent["sha256"] == digest and sent["received"] == len(data), sent
            return
        assert not sent["complete"], sent

def block_at(x, y, z):
    return json.dumps(ok(call("server_get_block", {"x": x, "y": y, "z": z}), "read back"))

# 0. Clear where the pillar goes: a world an earlier run was stopped in still has it, and an export
# that already holds the gold makes the keep check below see nothing to refuse.
gx, gy, gz = cx * 16 + 3, sy + 50, cz * 16 + 3
ok(call("server_set_blocks", {"mode": "fill", "block": "minecraft:air", "x": gx, "y": gy, "z": gz,
                              "toX": gx, "toY": gy + 2, "toZ": gz, "undo": False}), "clear")

# 1. Export.
exported = ok(call("server_export_regions", {"chunks": box, "name": "smoke-export"}), "export")
assert exported["chunks"]["exported"] == 4, exported
names = {}
for described in exported["files"]:
    assert described["path"] and described["bytes"] > 0 and len(described["sha256"]) == 64, described
    names[os.path.basename(described["path"])] = described
assert "registry.json" in names and "manifest.json" in names, names
assert any(name.endswith(".mca") for name in names), names

# 2. Upload every file to an inbox group.
call("game_put_file", {"group": "smoke-regions", "delete": True})
for name, described in names.items():
    with open(described["path"], "rb") as handle:
        data = handle.read()
    assert hashlib.sha256(data).hexdigest() == described["sha256"], name
    upload("smoke-regions", name, data)

# 3. Build in the box: a gold pillar the export does not have.
ok(call("server_set_blocks", {"mode": "fill", "block": "minecraft:gold_block", "x": gx, "y": gy, "z": gz,
                              "toX": gx, "toY": gy + 2, "toZ": gz}), "build")
assert "gold_block" in block_at(gx, gy + 1, gz)

source = {"inbox": "smoke-regions"}
# keep refuse (the default) finds the gold and refuses; keep off is what replaces built chunks.
kept = ok(call("server_import_regions", {"source": source, "region": region, "chunks": box}), "keep check")
assert kept["chunks"]["keptNonNatural"] >= 1 and kept.get("refusals"), kept

# 4. Dry run.
dry = ok(call("server_import_regions", {"source": source, "region": region, "chunks": box, "keep": "off"}), "dry run")
assert dry["mode"] == "dryRun" and dry["chunks"]["changed"] >= 1, dry
assert "blocksByMod" in dry and "remap" in dry and "lost" in dry["tileEntities"], dry

# 5. Apply.
applied = ok(call("server_import_regions", {"source": source, "region": region, "chunks": box, "keep": "off",
                                            "mode": "apply"}), "apply")
assert applied["chunks"]["replaced"] >= 1 and applied["chunks"]["pending"] == 0, applied
assert applied["verify"]["mismatched"] == 0 and applied["verify"]["checked"] >= 1, applied
backup = applied["backup"]["id"]
assert backup.startswith("r") and applied["backup"]["chunks"] >= 1, applied

# 6. Read back: the gold is gone, as the export had it.
assert "gold_block" not in block_at(gx, gy + 1, gz), "the import left the gold"
again = ok(call("server_import_regions", {"source": source, "region": region, "chunks": box, "keep": "off"}), "again")
# Called again, what it wrote reads as unchanged.
assert again["chunks"]["unchanged"] >= 1, again

# 7. Undo the import from its backup: the gold comes back.
listed = ok(call("server_undo", {"op": "list"}), "undo list")
assert any(point["id"] == backup and point.get("kind") == "regions" for point in listed["points"]), listed
restored = ok(call("server_undo", {"op": "restore", "id": backup}), "restore")
assert restored["complete"] and restored["chunks"]["replaced"] >= 1, restored
assert "gold_block" in block_at(gx, gy + 1, gz), "restoring the backup did not bring the gold back"

# 8. A registry naming a block this server lacks refuses before anything is written.
with open(names["registry.json"]["path"], "rb") as handle:
    table = json.loads(handle.read().decode("utf-8"))
stone = table["blocks"].pop("minecraft:stone")
table["blocks"]["nomod:nothing"] = stone
upload("smoke-regions", "bad-registry.json", json.dumps(table).encode("utf-8"))
refused = call("server_import_regions", {"source": source, "region": region, "chunks": box, "keep": "off",
                                         "registry": {"file": "bad-registry.json"}})
assert refused.get("isError") and "nomod:nothing" in json.dumps(refused), refused

# 9. A region file with a garbage header is a tool error, not a crash.
mca = [name for name in names if name == "r.%d.%d.mca" % tuple(region)][0]
with open(names[mca]["path"], "rb") as handle:
    data = bytearray(handle.read())
data[0:4096] = b"\xff" * 4096
call("game_put_file", {"group": "smoke-bad", "delete": True})
upload("smoke-bad", mca, bytes(data))
with open(names["registry.json"]["path"], "rb") as handle:
    upload("smoke-bad", "registry.json", handle.read())
broken = call("server_import_regions", {"source": {"inbox": "smoke-bad"}, "region": region, "chunks": box})
assert broken.get("isError") and "header" in json.dumps(broken), broken
# 10. Take the pillar away again. The restore brought it back, and it stands 3 blocks in from a chunk
# corner: with the spawn near that corner it is inside the boxes the later steps build and read.
ok(call("server_set_blocks", {"mode": "fill", "block": "minecraft:air", "x": gx, "y": gy, "z": gz,
                              "toX": gx, "toY": gy + 2, "toZ": gz, "undo": False}), "tidy")
assert "gold_block" not in block_at(gx, gy + 1, gz)
print("    exported 4 chunks, uploaded %d files, imported %d chunk(s) verified, undid backup %s"
      % (len(names), applied["chunks"]["replaced"], backup))
' "$SPAWN_X" "$SPAWN_Y" "$SPAWN_Z" || mcp_failure "region export, upload, import or undo did not work as it should"

# ---------------------------------------------------------------------------
# Chunk loading
#
# Nothing loads a chunk implicitly: a write into terrain that was never generated writes nothing and
# generates nothing. A hold loads what it needs and its release gives everything back at once,
# rather than at the next autosave.
# ---------------------------------------------------------------------------

echo "==> Region reads: packed and surface"
PACKED_BODY="$(mcp_call 44 server_get_blocks "{\"x\":${SPAWN_X},\"y\":$((SPAWN_Y - 4)),\"z\":${SPAWN_Z},\"toX\":$((SPAWN_X + 31)),\"toY\":$((SPAWN_Y + 3)),\"toZ\":$((SPAWN_Z + 31)),\"encoding\":\"packed\"}")" \
  || mcp_failure "packed read failed: ${PACKED_BODY}"
case "$PACKED_BODY" in
  *'"encoding":"rle-varint+zlib+base64"'*'"count":8192'*) echo "    8,192 cells packed" ;;
  *) mcp_failure "packed read did not return a packed index array: ${PACKED_BODY}" ;;
esac
SURFACE_BODY="$(mcp_call 45 server_get_blocks "{\"x\":${SPAWN_X},\"y\":255,\"z\":${SPAWN_Z},\"toX\":$((SPAWN_X + 15)),\"toY\":0,\"toZ\":$((SPAWN_Z + 15)),\"mode\":\"surface\"}")" \
  || mcp_failure "surface read failed: ${SURFACE_BODY}"
case "$SURFACE_BODY" in
  *'"mode":"surface"'*'"heights":'*) echo "    surface of 256 columns read" ;;
  *) mcp_failure "surface read did not return heights: ${SURFACE_BODY}" ;;
esac

echo "==> Region reads: boxes, slices and states"
BOX_Y=$((UNDO_Y + 10))
WOOL_BODY="$(mcp_call 570 server_set_blocks "{\"mode\":\"fill\",\"block\":\"minecraft:wool\",\"metadata\":3,\"x\":$((SPAWN_X + 1)),\"y\":${BOX_Y},\"z\":$((SPAWN_Z + 1)),\"toX\":$((SPAWN_X + 3)),\"toY\":$((BOX_Y + 1)),\"toZ\":$((SPAWN_Z + 3))}")" \
  || mcp_failure "the wool fill failed: ${WOOL_BODY}"
WOOL_UNDO="$(printf '%s' "$WOOL_BODY" | grep -o '"undoPoint":"u[0-9]*"' | head -1 | sed 's/.*"\(u[0-9]*\)"/\1/')"
BOXES_BODY="$(mcp_call 571 server_get_blocks "{\"x\":${SPAWN_X},\"y\":$((BOX_Y - 1)),\"z\":${SPAWN_Z},\"toX\":$((SPAWN_X + 4)),\"toY\":$((BOX_Y + 2)),\"toZ\":$((SPAWN_Z + 4)),\"format\":\"boxes\",\"states\":true}")" \
  || mcp_failure "boxes read failed: ${BOXES_BODY}"
case "$BOXES_BODY" in
  *"\"boxes\":[[1,$((SPAWN_X + 1)),${BOX_Y},$((SPAWN_Z + 1)),$((SPAWN_X + 3)),$((BOX_Y + 1)),$((SPAWN_Z + 3))]]"*) echo "    18 wool cells in 100 came back as one box" ;;
  *) mcp_failure "boxes read did not merge the wool into one box: ${BOXES_BODY}" ;;
esac
case "$BOXES_BODY" in
  *'"color":"light_blue"'*'"stateToString":{"color":"lightBlue"}'*) echo "    states named as blockstate JSON names them, with toString beside" ;;
  *) mcp_failure "states did not name light blue wool both ways: ${BOXES_BODY}" ;;
esac
SLICE_BODY="$(mcp_call 572 server_get_blocks "{\"x\":${SPAWN_X},\"y\":${BOX_Y},\"z\":${SPAWN_Z},\"toX\":$((SPAWN_X + 4)),\"toZ\":$((SPAWN_Z + 4)),\"format\":\"slice\"}")" \
  || mcp_failure "slice read failed: ${SLICE_BODY}"
case "$SLICE_BODY" in
  *"\"w\":\"minecraft:wool:3\""*"|.www.\""*) echo "    a floor plan drew the wool as w" ;;
  *) mcp_failure "slice read did not draw the wool: ${SLICE_BODY}" ;;
esac
STATES_BODY="$(mcp_call 573 game_block_states '{"block":"minecraft:wool","metas":[0,3]}')" \
  || mcp_failure "game_block_states failed: ${STATES_BODY}"
case "$STATES_BODY" in
  *'"meta":3'*'"color":"light_blue"'*'"validStates":16'*) echo "    game_block_states decoded wool meta 3 with no world write" ;;
  *) mcp_failure "game_block_states did not decode wool: ${STATES_BODY}" ;;
esac
[ -n "$WOOL_UNDO" ] && mcp_call 574 server_undo "{\"op\":\"restore\",\"id\":\"${WOOL_UNDO}\"}" > /dev/null

echo "==> Change tracking: MCMCP's own writes are not listed as someone else's"
TOKEN_BODY="$(mcp_call 46 server_changes_since "{\"x\":${SPAWN_X},\"z\":${SPAWN_Z},\"toX\":$((SPAWN_X + 15)),\"toZ\":$((SPAWN_Z + 15))}")" \
  || mcp_failure "server_changes_since failed: ${TOKEN_BODY}"
CHANGE_TOKEN="$(printf '%s' "$TOKEN_BODY" | grep -o '"token":"[0-9]*"' | head -1 | cut -d'"' -f4)"
[ -n "$CHANGE_TOKEN" ] || mcp_failure "no change token: ${TOKEN_BODY}"
mcp_call 47 server_set_blocks "{\"mode\":\"fill\",\"block\":\"minecraft:glass\",\"x\":$((SPAWN_X + 5)),\"y\":$((UNDO_Y + 4)),\"z\":$((SPAWN_Z + 5)),\"toX\":$((SPAWN_X + 6)),\"toZ\":$((SPAWN_Z + 6))}" > /dev/null \
  || mcp_failure "the tracked write failed"
SINCE_BODY="$(mcp_call 48 server_changes_since "{\"x\":${SPAWN_X},\"z\":${SPAWN_Z},\"toX\":$((SPAWN_X + 15)),\"toZ\":$((SPAWN_Z + 15)),\"since\":\"${CHANGE_TOKEN}\"}")" \
  || mcp_failure "server_changes_since with a token failed: ${SINCE_BODY}"
case "$SINCE_BODY" in
  *'"count":0'*'"overflow":false'*|*'"overflow":false'*'"count":0'*) echo "    MCMCP's write is not reported as an outside change" ;;
  *) mcp_failure "change tracking listed MCMCP's own write: ${SINCE_BODY}" ;;
esac

echo "==> Palette writes: a cell that no longer holds what was expected is not overwritten"
PX=$((SPAWN_X + 8)); PY=$((UNDO_Y + 6)); PZ=$((SPAWN_Z + 8))
mcp_call 49 server_set_blocks "{\"mode\":\"fill\",\"block\":\"minecraft:air\",\"x\":${PX},\"y\":${PY},\"z\":${PZ},\"toX\":$((PX + 3)),\"toZ\":${PZ}}" > /dev/null
mcp_call 50 server_set_block "{\"x\":$((PX + 1)),\"y\":${PY},\"z\":${PZ},\"block\":\"minecraft:stone\"}" > /dev/null
PALETTE_BODY="$(mcp_call 51 server_set_blocks "{\"mode\":\"palette\",\"palette\":[\"minecraft:wool:14\"],\"expect\":\"minecraft:air\",\"origin\":{\"x\":${PX},\"y\":${PY},\"z\":${PZ}},\"cells\":[0,0,0,0,1,0,0,0,2,0,0,0,3,0,0,0]}")" \
  || mcp_failure "palette write failed: ${PALETTE_BODY}"
case "$PALETTE_BODY" in
  *'"applied":3'*'"conflicts":1'*) echo "    3 written, the stone cell left as it was" ;;
  *) mcp_failure "compare-and-set did not skip the changed cell: ${PALETTE_BODY}" ;;
esac

# #219: a palette write with no cells drew a box round nothing, which is the whole integer range, and
# one entity lookup over it held the server thread until the server was killed. curl gives up after
# 60 s, so a hang fails here as a failed request rather than a hung job.
echo "==> Palette writes: a call with no cells answers at once and writes nothing (#219)"
EMPTY_BODY="$(mcp_call 5190 server_set_blocks "{\"mode\":\"palette\",\"palette\":[\"minecraft:wool:14\"],\"expectPalette\":[],\"onConflict\":\"abort\",\"skipIfTileEntity\":true,\"load\":true,\"origin\":{\"x\":${PX},\"y\":${PY},\"z\":${PZ}},\"cells\":[]}")" \
  || mcp_failure "a palette write with no cells did not answer: ${EMPTY_BODY}"
case "$EMPTY_BODY" in
  *'"isError":true'*) mcp_failure "a palette write with no cells was an error: ${EMPTY_BODY}" ;;
  *'"cells":0'*'"written":0'*) echo "    0 cells, 0 written" ;;
  *) mcp_failure "a palette write with no cells did not say it wrote nothing: ${EMPTY_BODY}" ;;
esac
echo "==> Palette writes: two cells at opposite ends of the world cost two cells, not the box between (#219)"
SPREAD_BODY="$(mcp_call 5191 server_set_blocks "{\"mode\":\"palette\",\"palette\":[\"minecraft:wool:14\"],\"origin\":{\"x\":0,\"y\":${PY},\"z\":0},\"cells\":[-29000000,0,-29000000,0, 29000000,0,29000000,0]}")" \
  || mcp_failure "a palette write of two far-apart cells did not answer: ${SPREAD_BODY}"
case "$SPREAD_BODY" in
  *'"written":0'*'"unloaded":2'*) echo "    both cells unloaded, nothing written, the server still ticking" ;;
  *) mcp_failure "a palette write of two far-apart cells did something else: ${SPREAD_BODY}" ;;
esac
echo "==> Palette writes: a cell outside the world is refused by name (#219)"
OUTSIDE_BODY="$(mcp_call 5192 server_set_blocks "{\"mode\":\"palette\",\"palette\":[\"minecraft:wool:14\"],\"origin\":{\"x\":2147483000,\"y\":${PY},\"z\":0},\"cells\":[0,0,0,0, 5000,0,0,0]}")" \
  || mcp_failure "a palette write outside the world did not answer: ${OUTSIDE_BODY}"
case "$OUTSIDE_BODY" in
  *"'origin.x' is 2147483000"*'outside the world'*'"isError":true'*) echo "    refused, naming the argument" ;;
  *) mcp_failure "a palette cell outside the world was not refused by name: ${OUTSIDE_BODY}" ;;
esac
TICK_BODY="$(mcp_call 5193 server_wait_tick '{"modulo":2}')" \
  || mcp_failure "the server did not tick after the #219 writes: ${TICK_BODY}"
case "$TICK_BODY" in
  *'"isError":true'*) mcp_failure "the server did not tick after the #219 writes: ${TICK_BODY}" ;;
esac

echo "==> server_run_commands: many commands, one structured reply"
RUN_BODY="$(mcp_call 52 server_run_commands "{\"commands\":[\"setblock ${PX} $((PY + 1)) ${PZ} minecraft:glowstone\",\"setblock 0 300 0 minecraft:stone\",\"say batch done\"]}")" \
  || mcp_failure "server_run_commands failed: ${RUN_BODY}"
case "$RUN_BODY" in
  *'"ran":3'*'"i":1,"succeeded":false'*) echo "    3 run, the out-of-world one reported as failed" ;;
  *) mcp_failure "server_run_commands did not report per command: ${RUN_BODY}" ;;
esac
case "$RUN_BODY" in
  *'"warning":"'*' of 3 command(s) failed; see results.'*) echo "    the failure is counted at the top, not only in its line" ;;
  *) mcp_failure "a failed command was not flagged at the top level: ${RUN_BODY}" ;;
esac
FAR_X=$((SPAWN_X + 3000))
FAR_BODY="$(mcp_call 609 server_run_commands "{\"commands\":[\"setblock ${FAR_X} 70 ${SPAWN_Z} minecraft:stone\"],\"load\":false}")" \
  || mcp_failure "a write with load off failed outright: ${FAR_BODY}"
case "$FAR_BODY" in
  *'"failed":1'*'"warning":'*'run them with load on'*) echo "    load: false into an unloaded chunk fails, and says to load" ;;
  *) mcp_failure "a write into an unloaded chunk with load off was not flagged: ${FAR_BODY}" ;;
esac
NEAR_BODY="$(mcp_call 610 server_run_commands "{\"commands\":[\"setblock ${FAR_X} 70 ${SPAWN_Z} minecraft:stone\"]}")" \
  || mcp_failure "a write with the default load failed outright: ${NEAR_BODY}"
case "$NEAR_BODY" in
  *'"chunks":{"inBox":1,'*'"ungenerated":1'*'never generated'*) echo "    by default the write tried to load its chunk, and says that one was never generated" ;;
  *) mcp_failure "the default did not try to load the chunk, or did not say why it could not: ${NEAR_BODY}" ;;
esac
LOADBOX_BODY="$(mcp_call 594 server_run_commands "{\"commands\":[\"say no coordinates here\"],\"loadBoxes\":[[$((SPAWN_X + 2000)),${SPAWN_Z},0]]}")" \
  || mcp_failure "server_run_commands with loadBoxes failed: ${LOADBOX_BODY}"
case "$LOADBOX_BODY" in
  *'"chunks":{"inBox":1,'*'"noCoordinatesRead":1'*) echo "    loadBoxes held a chunk no command named, and said none was read from the text" ;;
  *) mcp_failure "loadBoxes did not load its box: ${LOADBOX_BODY}" ;;
esac
PROF_BODY="$(mcp_call 611 server_run_command "{\"command\":\"fill ${SPAWN_X} $((UNDO_Y + 20)) ${SPAWN_Z} $((SPAWN_X + 15)) $((UNDO_Y + 23)) $((SPAWN_Z + 15)) minecraft:stone\",\"profile\":{\"interval_ms\":1}}")" \
  || mcp_failure "server_run_command with profile failed: ${PROF_BODY}"
case "$PROF_BODY" in
  *'"tickMs":'*'"commandMs":'*'"sample":{"scope":"commands"'*) echo "    profile measured the command's tick and its own time, and sampled it" ;;
  *) mcp_failure "server_run_command's profile did not report tickMs, commandMs and a sample: ${PROF_BODY}" ;;
esac
PROFS_BODY="$(mcp_call 612 server_run_commands "{\"commands\":[\"fill ${SPAWN_X} $((UNDO_Y + 20)) ${SPAWN_Z} $((SPAWN_X + 15)) $((UNDO_Y + 23)) $((SPAWN_Z + 15)) minecraft:air\",\"say profiled\"],\"profile\":{}}")" \
  || mcp_failure "server_run_commands with profile failed: ${PROFS_BODY}"
case "$PROFS_BODY" in
  *'"tickMs":'*'"slowestCommands":[{"i":0,'*'"sample":{'*) echo "    a profiled batch names its slowest command, the fill" ;;
  *) mcp_failure "server_run_commands' profile did not report the slowest command: ${PROFS_BODY}" ;;
esac
# at moves the player a command runs as (#127). No player joins this server, so what is checked is
# the refusal: the console has no position to move, and nothing runs.
AT_BODY="$(mcp_call 921 server_run_commands "{\"commands\":[{\"command\":\"say from there\",\"at\":{\"x\":${SPAWN_X},\"y\":70,\"z\":${SPAWN_Z}}}]}")" \
  || mcp_failure "server_run_commands with at failed outright: ${AT_BODY}"
case "$AT_BODY" in
  *'"isError":true'*'needs asPlayer'* | *'needs asPlayer'*'"isError":true'*) echo "    at without asPlayer is refused as a tool error" ;;
  *) mcp_failure "at without asPlayer was not refused: ${AT_BODY}" ;;
esac
AT_ONE_BODY="$(mcp_call 922 server_run_command "{\"command\":\"say from there\",\"at\":{\"x\":${SPAWN_X},\"y\":70,\"z\":${SPAWN_Z}}}")" \
  || mcp_failure "server_run_command with at failed outright: ${AT_ONE_BODY}"
case "$AT_ONE_BODY" in
  *'"isError":true'*'needs asPlayer'* | *'needs asPlayer'*'"isError":true'*) echo "    and so is server_run_command's" ;;
  *) mcp_failure "server_run_command's at without asPlayer was not refused: ${AT_ONE_BODY}" ;;
esac
# loadMargin grows each command's load box (#119): a point 16 blocks out each way is 3 x 3 chunks.
MARGIN_BODY="$(mcp_call 923 server_run_commands "{\"commands\":[\"setblock ${FAR_X} 70 ${SPAWN_Z} minecraft:stone\"],\"loadMargin\":16}")" \
  || mcp_failure "server_run_commands with loadMargin failed outright: ${MARGIN_BODY}"
case "$MARGIN_BODY" in
  *'"chunks":{"inBox":9,'*) echo "    loadMargin 16 grew one point's chunk to nine" ;;
  *) mcp_failure "loadMargin did not grow the load box: ${MARGIN_BODY}" ;;
esac
# A reply naming something unloaded is quoted at the top. The player name is echoed in the reply.
UNLOADED_BODY="$(mcp_call 924 server_run_commands "{\"commands\":[\"scoreboard players list landing_unloaded\"]}")" \
  || mcp_failure "server_run_commands with an unloaded reply failed outright: ${UNLOADED_BODY}"
case "$UNLOADED_BODY" in
  *'"saysUnloaded":true'*'"warning":"'*'replied that something was unloaded'*'#0 '*'landing_unloaded'*) echo "    a reply saying unloaded is quoted in the top-level warning" ;;
  *) mcp_failure "an unloaded reply was not quoted at the top: ${UNLOADED_BODY}" ;;
esac

echo "==> Tile entities: one call reads a box's, filtered, projected and paged"
TX=$((SPAWN_X + 12)); TY=$((UNDO_Y + 8)); TZ=$((SPAWN_Z + 12))
mcp_call 53 server_set_blocks "{\"mode\":\"palette\",\"palette\":[\"minecraft:chest\",{\"block\":\"minecraft:standing_sign\",\"nbt\":\"{Text1:\\\"{\\\\\\\"text\\\\\\\":\\\\\\\"Smoke\\\\\\\"}\\\"}\"}],\"origin\":{\"x\":${TX},\"y\":${TY},\"z\":${TZ}},\"cells\":[0,0,0,0,2,0,0,0,4,0,0,1]}" > /dev/null \
  || mcp_failure "placing tile entities failed"
TE_BODY="$(mcp_call 54 server_get_tile_entities "{\"x\":${TX},\"y\":${TY},\"z\":${TZ},\"toX\":$((TX + 4)),\"toY\":${TY},\"toZ\":${TZ},\"blocks\":[\"minecraft:chest\"],\"keys\":[\"id\"],\"limit\":1}")" \
  || mcp_failure "server_get_tile_entities failed: ${TE_BODY}"
case "$TE_BODY" in
  *'"matched":2'*'"returned":1'*'"next":1'*) echo "    2 chests matched, paged one at a time, the sign filtered out" ;;
  *) mcp_failure "server_get_tile_entities did not filter or page: ${TE_BODY}" ;;
esac
TE_POS_BODY="$(mcp_call 541 server_get_tile_entities "{\"positions\":[{\"x\":${TX},\"y\":${TY},\"z\":${TZ}},{\"x\":$((TX + 1)),\"y\":${TY},\"z\":${TZ}}],\"summary\":true}")" \
  || mcp_failure "server_get_tile_entities positions failed: ${TE_POS_BODY}"
case "$TE_POS_BODY" in
  *'"matched":1'*'"returned":2'*'"summary"'*'No tile entity here'*) echo "    positions: the chest summarised, the empty cell reported" ;;
  *) mcp_failure "server_get_tile_entities positions/summary wrong: ${TE_POS_BODY}" ;;
esac
TE_ALL_BODY="$(mcp_call 605 server_get_tile_entities "{\"x\":${TX},\"y\":${TY},\"z\":${TZ},\"toX\":$((TX + 4)),\"toY\":${TY},\"toZ\":${TZ},\"keys\":[\"id\"]}")" \
  || mcp_failure "reading every tile entity failed: ${TE_ALL_BODY}"
case "$TE_ALL_BODY" in
  *'"tileEntities":{"columns":['*'"rows":[['*) echo "    three tile entities came back as columns and rows" ;;
  *) mcp_failure "three tile entities were not a table: ${TE_ALL_BODY}" ;;
esac
# groupBy reads in server-thread slices chunk by chunk (#132), and still counts everything it read.
TE_GROUP_BODY="$(mcp_call 1001 server_get_tile_entities "{\"x\":${TX},\"y\":${TY},\"z\":${TZ},\"toX\":$((TX + 4)),\"toY\":${TY},\"toZ\":${TZ},\"groupBy\":[\"id\"]}")" \
  || mcp_failure "groupBy failed: ${TE_GROUP_BODY}"
case "$TE_GROUP_BODY" in
  *'"truncated"'*) mcp_failure "groupBy over three tile entities said it was truncated: ${TE_GROUP_BODY}" ;;
  *'"matched":3'*'"groupCount":2'*) echo "    groupBy: two chests and a sign in two groups" ;;
  *) mcp_failure "groupBy did not group the three tile entities: ${TE_GROUP_BODY}" ;;
esac

echo "==> Two-part blocks: a door's lower half brings its upper half, and replaces a different door"
DX=$((SPAWN_X + 16)); DY=$((UNDO_Y + 10)); DZ=$((SPAWN_Z + 16))
mcp_call 542 server_set_blocks "{\"mode\":\"fill\",\"block\":\"minecraft:stone\",\"x\":${DX},\"y\":${DY},\"z\":${DZ}}" > /dev/null
DOOR_BODY="$(mcp_call 543 server_set_blocks "{\"mode\":\"list\",\"blocks\":[{\"x\":${DX},\"y\":$((DY + 1)),\"z\":${DZ},\"block\":\"minecraft:wooden_door\",\"metadata\":1,\"upper\":9}]}")" \
  || mcp_failure "placing a door failed: ${DOOR_BODY}"
case "$DOOR_BODY" in
  *'"written":1'*'"partnersAdded":1'*) ;;
  *) mcp_failure "the door was not written as a pair: ${DOOR_BODY}" ;;
esac
UPPER_BODY="$(mcp_call 544 server_get_block "{\"x\":${DX},\"y\":$((DY + 2)),\"z\":${DZ}}")" \
  || mcp_failure "reading the upper half failed: ${UPPER_BODY}"
case "$UPPER_BODY" in
  *'wooden_door'*'"metadata":9'*) echo "    the upper half is there, with the hinge asked for" ;;
  *) mcp_failure "no upper half above the door: ${UPPER_BODY}" ;;
esac
SWAP_BODY="$(mcp_call 545 server_set_blocks "{\"mode\":\"palette\",\"palette\":[\"minecraft:iron_door:1\"],\"origin\":{\"x\":${DX},\"y\":$((DY + 1)),\"z\":${DZ}},\"cells\":[0,0,0,0]}")" \
  || mcp_failure "swapping the door failed: ${SWAP_BODY}"
SWAPPED_BODY="$(mcp_call 546 server_get_block "{\"x\":${DX},\"y\":$((DY + 2)),\"z\":${DZ}}")" \
  || mcp_failure "reading the swapped upper half failed: ${SWAPPED_BODY}"
case "$SWAPPED_BODY" in
  *'iron_door'*) echo "    a palette write swapped it for an iron door, both halves" ;;
  *) mcp_failure "the swap left the old upper half: ${SWAP_BODY} / ${SWAPPED_BODY}" ;;
esac
case "$SWAP_BODY" in
  *"\"derivedAt\":[{\"x\":${DX},\"y\":$((DY + 2)),\"z\":${DZ}}]"*) echo "    the made-up upper half is named in derivedAt" ;;
  *) mcp_failure "the derived upper half was not listed: ${SWAP_BODY}" ;;
esac
mcp_call 591 server_set_blocks "{\"mode\":\"fill\",\"block\":\"minecraft:stone\",\"x\":$((DX + 2)),\"y\":${DY},\"z\":${DZ}}" > /dev/null
ALONE_BODY="$(mcp_call 592 server_set_blocks "{\"mode\":\"list\",\"pairTwoPart\":false,\"neighbourUpdates\":false,\"blocks\":[{\"x\":$((DX + 2)),\"y\":$((DY + 1)),\"z\":${DZ},\"block\":\"minecraft:wooden_door\",\"metadata\":1}]}")" \
  || mcp_failure "writing an unpaired door failed: ${ALONE_BODY}"
ABOVE_BODY="$(mcp_call 593 server_get_block "{\"x\":$((DX + 2)),\"y\":$((DY + 2)),\"z\":${DZ}}")" \
  || mcp_failure "reading above the unpaired door failed: ${ABOVE_BODY}"
case "$ABOVE_BODY" in
  *'wooden_door'*) mcp_failure "pairTwoPart:false still derived an upper half: ${ALONE_BODY}" ;;
  *) echo "    pairTwoPart:false wrote the one cell given and nothing above it" ;;
esac

# Palette mode with pairing off counted every two-part cell as refused and wrote none of them (#262).
PALETTE_ALONE_BODY="$(mcp_call 594 server_set_blocks "{\"mode\":\"palette\",\"pairTwoPart\":false,\"neighbourUpdates\":false,\"palette\":[\"minecraft:iron_door:1\"],\"origin\":{\"x\":$((DX + 2)),\"y\":$((DY + 1)),\"z\":${DZ}},\"cells\":[0,0,0,0]}")" \
  || mcp_failure "palette write with pairTwoPart:false failed: ${PALETTE_ALONE_BODY}"
PALETTE_ALONE_READ="$(mcp_call 595 server_get_block "{\"x\":$((DX + 2)),\"y\":$((DY + 1)),\"z\":${DZ}}")"
case "$PALETTE_ALONE_READ" in
  *'iron_door'*) echo "    palette mode with pairTwoPart:false wrote its cell as given" ;;
  *) mcp_failure "palette mode with pairTwoPart:false did not write its cell: ${PALETTE_ALONE_BODY} / ${PALETTE_ALONE_READ}" ;;
esac

echo "==> Replaying fill and setblock lines on the server, writing only the difference"
AX=$((SPAWN_X + 20)); AY=$((UNDO_Y + 10)); AZ=$((SPAWN_Z + 20))
OPS="[\"fill ${AX} ${AY} ${AZ} $((AX + 2)) ${AY} $((AZ + 2)) minecraft:stone\",\"setblock $((AX + 1)) $((AY + 1)) $((AZ + 1)) minecraft:wooden_door 0\",\"setblock $((AX + 1)) $((AY + 2)) $((AZ + 1)) minecraft:wooden_door 8\",\"fill ${AX} ${AY} ${AZ} $((AX + 2)) ${AY} $((AZ + 2)) minecraft:planks 0 replace minecraft:stone\",\"setblock ${AX} $((AY + 1)) ${AZ} minecraft:glass\",\"say not a build op\"]"
mcp_call 553 server_set_blocks "{\"mode\":\"fill\",\"block\":\"minecraft:air\",\"x\":${AX},\"y\":${AY},\"z\":${AZ},\"toX\":$((AX + 2)),\"toY\":$((AY + 2)),\"toZ\":$((AZ + 2))}" > /dev/null
DRY_BODY="$(mcp_call 550 server_apply_ops "{\"ops\":${OPS},\"dryRun\":true}")" \
  || mcp_failure "server_apply_ops dry run failed: ${DRY_BODY}"
case "$DRY_BODY" in
  # The 'say' line is refused before the write and counts in refused and attempted (#150).
  *'"attempted":13'*'"wouldWrite":'*'"refused":1,"refusedLines":1'*'"refusedOps"'*'"sample"'*) ;;
  *) mcp_failure "the dry run did not replay the ops: ${DRY_BODY}" ;;
esac
APPLY_BODY="$(mcp_call 551 server_apply_ops "{\"ops\":${OPS}}")" \
  || mcp_failure "server_apply_ops failed: ${APPLY_BODY}"
case "$APPLY_BODY" in
  *'"attempted":13,"written":'*'"refused":1'*'"byPartner":1'*) ;;
  *) mcp_failure "server_apply_ops did not write the replay, door as a pair: ${APPLY_BODY}" ;;
esac
AGAIN_BODY="$(mcp_call 552 server_apply_ops "{\"ops\":${OPS}}")" \
  || mcp_failure "replaying again failed: ${AGAIN_BODY}"
case "$AGAIN_BODY" in
  *'"attempted":13,"written":0,"unchanged":12'*) echo "    replayed, door paired, and a second replay wrote nothing" ;;
  *) mcp_failure "a second replay was not all unchanged: ${AGAIN_BODY}" ;;
esac

echo "==> Counting and relighting a box on the server"
COUNT_BODY="$(mcp_call 548 server_count_blocks "{\"x\":${DX},\"y\":${DY},\"z\":${DZ},\"toY\":$((DY + 2)),\"include\":[\"minecraft:iron_door\",\"minecraft:stone\"]}")" \
  || mcp_failure "server_count_blocks failed: ${COUNT_BODY}"
case "$COUNT_BODY" in
  *'"counted":3'*'"block":"minecraft:iron_door","count":2'*) echo "    2 door halves and the stone under them, nothing else" ;;
  *) mcp_failure "server_count_blocks counted wrong: ${COUNT_BODY}" ;;
esac
RELIGHT_BODY="$(mcp_call 549 server_relight "{\"x\":${DX},\"y\":${DY},\"z\":${DZ},\"toX\":$((DX + 15)),\"toY\":$((DY + 3)),\"toZ\":$((DZ + 15))}")" \
  || mcp_failure "server_relight failed: ${RELIGHT_BODY}"
case "$RELIGHT_BODY" in
  *'"cells":1024'*) echo "    1,024 cells relit" ;;
  *) mcp_failure "server_relight did not relight the box: ${RELIGHT_BODY}" ;;
esac

echo "==> Watching blocks: a change made during a watch is recorded with its tick"
WX=$((PX + 2)); WY=$((PY + 2)); WZ=${PZ}
# The world outlives a local run, so clear what the last run left before watching for a change.
mcp_call 547 server_set_block "{\"x\":${WX},\"y\":${WY},\"z\":${WZ},\"block\":\"minecraft:air\"}" > /dev/null
WATCH_BODY="$(mcp_call 55 server_watch_blocks "{\"x\":${WX},\"y\":${WY},\"z\":${WZ},\"ticks\":2000,\"wait\":false,\"hold\":true}")" \
  || mcp_failure "server_watch_blocks start failed: ${WATCH_BODY}"
case "$WATCH_BODY" in
  *'"hold":"h'*) echo "    the watch holds its chunk for its span" ;;
  *) mcp_failure "a watch with hold: true took no hold: ${WATCH_BODY}" ;;
esac
WATCH_ID="$(printf '%s' "$WATCH_BODY" | grep -o '"id":"w[0-9]*"' | head -1 | cut -d'"' -f4)"
[ -n "$WATCH_ID" ] || mcp_failure "no watch id: ${WATCH_BODY}"
mcp_call 56 server_set_block "{\"x\":${WX},\"y\":${WY},\"z\":${WZ},\"block\":\"minecraft:wool\",\"metadata\":14}" > /dev/null \
  || mcp_failure "the watched write failed"
TICK_BODY="$(mcp_call 57 server_wait_tick '{"modulo":2}')" || mcp_failure "server_wait_tick failed: ${TICK_BODY}"
case "$TICK_BODY" in
  *'"tick":'*) echo "    waited for the next even tick" ;;
  *) mcp_failure "server_wait_tick did not return a tick: ${TICK_BODY}" ;;
esac

echo "==> Event subscriptions: a cursor, a misspelled type refused, and the /events stream"
EVENTS_BODY="$(mcp_call 6901 game_events_wait '{"since":0,"timeout_s":0}')" \
  || mcp_failure "game_events_wait failed: ${EVENTS_BODY}"
case "$EVENTS_BODY" in
  *'"structuredContent":{"stream":"'*'"next":'*) echo "    a peek returned a stream id and a cursor" ;;
  *) mcp_failure "game_events_wait returned no cursor: ${EVENTS_BODY}" ;;
esac
TYPO_BODY="$(mcp_call 6902 game_events_wait '{"types":["joins"],"timeout_s":0}')" \
  || mcp_failure "game_events_wait with a typo failed outright: ${TYPO_BODY}"
case "$TYPO_BODY" in
  *'Unknown event type'*'"isError":true'*) echo "    a misspelled type is refused, not waited on" ;;
  *) mcp_failure "a misspelled event type was not refused: ${TYPO_BODY}" ;;
esac
# The stream never ends by itself, so curl stops it after two seconds (exit 28) and the first line is read.
STREAM_BODY="$(curl -sS -N --max-time 2 -H "Authorization: Bearer ${TOKEN}" \
  "http://127.0.0.1:${MCP_PORT}/mcp/events?types=chat,join" 2>/dev/null || true)"
case "$STREAM_BODY" in
  '{"type":"hello","stream":"'*) echo "    /events opened with a hello line" ;;
  *) mcp_failure "/events did not open with a hello line: ${STREAM_BODY}" ;;
esac

STOP_BODY="$(mcp_call 58 server_watch_blocks "{\"op\":\"stop\",\"id\":\"${WATCH_ID}\"}")" \
  || mcp_failure "server_watch_blocks stop failed: ${STOP_BODY}"
case "$STOP_BODY" in
  *'"changeCount":1'*'wool[color=red]'*) echo "    the red wool was recorded as one change" ;;
  *) mcp_failure "the watch did not record the write: ${STOP_BODY}" ;;
esac

echo "==> Chunk loading: a write far outside the world generates nothing"
FAR_BODY="$(mcp_call 40 server_set_blocks '{"mode":"fill","block":"minecraft:glass","x":900000,"y":100,"z":900000,"toX":900001,"toZ":900001}')" \
  || mcp_failure "the far write failed: ${FAR_BODY}"
case "$FAR_BODY" in
  *'"written":0'*'"unloaded":4'*'"ungenerated":1'*) echo "    nothing written, the chunk reported as ungenerated" ;;
  *) mcp_failure "a write into ungenerated terrain did something: ${FAR_BODY}" ;;
esac

echo "==> Chunk loading: hold a region beside spawn, then release it"
HOLD_BODY="$(mcp_call 41 server_keep_loaded "{\"x\":$((SPAWN_X + 160)),\"z\":${SPAWN_Z},\"toX\":$((SPAWN_X + 191)),\"toZ\":$((SPAWN_Z + 31))}")" \
  || mcp_failure "server_keep_loaded failed: ${HOLD_BODY}"
HOLD_ID="$(printf '%s' "$HOLD_BODY" | grep -o '"id":"h[0-9]*"' | head -1 | cut -d'"' -f4)"
[ -n "$HOLD_ID" ] || mcp_failure "server_keep_loaded returned no hold id: ${HOLD_BODY}"
case "$HOLD_BODY" in
  *'"inBox":'*) echo "    held as ${HOLD_ID}" ;;
  *) mcp_failure "the hold reported no chunks block: ${HOLD_BODY}" ;;
esac
RELEASE_BODY="$(mcp_call 42 server_release_loaded "{\"id\":\"${HOLD_ID}\"}")" \
  || mcp_failure "server_release_loaded failed: ${RELEASE_BODY}"
case "$RELEASE_BODY" in
  *'"released":["'"${HOLD_ID}"'"]'*) echo "    release answered with JSON naming ${HOLD_ID}" ;;
  *) mcp_failure "server_release_loaded did not return its released ids as JSON: ${RELEASE_BODY}" ;;
esac
LIST_BODY="$(mcp_call 43 server_keep_loaded '{"op":"list"}')" || mcp_failure "op list failed: ${LIST_BODY}"
case "$LIST_BODY" in
  *'"heldChunks":0'*) echo "    released; MCMCP holds nothing" ;;
  *) mcp_failure "chunks still held after release: ${LIST_BODY}" ;;
esac

echo "==> Activating a block with nobody online: MCMCP's fake player flips a lever"
LX=$((SPAWN_X + 30)); LY=$((UNDO_Y + 12)); LZ=$((SPAWN_Z + 30))
mcp_call 560 server_set_blocks "{\"mode\":\"list\",\"blocks\":[{\"x\":${LX},\"y\":${LY},\"z\":${LZ},\"block\":\"minecraft:stone\"},{\"x\":${LX},\"y\":$((LY + 1)),\"z\":${LZ},\"block\":\"minecraft:lever\",\"metadata\":5}]}" > /dev/null \
  || mcp_failure "could not place the lever"
LEVER_BODY="$(mcp_call 561 server_activate_block "{\"x\":${LX},\"y\":$((LY + 1)),\"z\":${LZ}}")" \
  || mcp_failure "server_activate_block with no player failed: ${LEVER_BODY}"
case "$LEVER_BODY" in
  *'"fakePlayer":true'*'"changed":true'*|*'"changed":true'*'"fakePlayer":true'*) echo "    the lever flipped, clicked by the fake player" ;;
  *) mcp_failure "the fake player did not flip the lever: ${LEVER_BODY}" ;;
esac

# server_find_blocks near air (#135): the lever's stone stands in open sky, so it has air on four faces.
# Air was never a neighbour, which answered "0 matches" to every exposed-surface question.
EXPOSED_BODY="$(mcp_call 5601 server_find_blocks "{\"block\":\"minecraft:stone\",\"x\":${LX},\"y\":${LY},\"z\":${LZ},\"toX\":${LX},\"toY\":${LY},\"toZ\":${LZ},\"near\":{\"blocks\":[\"minecraft:air\"],\"radius\":1,\"faces\":true}}")" \
  || mcp_failure "server_find_blocks near air failed: ${EXPOSED_BODY}"
case "$EXPOSED_BODY" in
  *'"matches":1'*) echo "    found the stone by the air beside it" ;;
  *) mcp_failure "server_find_blocks did not see air as a neighbour: ${EXPOSED_BODY}" ;;
esac
AIR_FIND_BODY="$(mcp_call 5602 server_find_blocks "{\"block\":\"minecraft:air\",\"x\":${LX},\"y\":${LY},\"z\":${LZ},\"toX\":${LX},\"toY\":$((LY + 2)),\"toZ\":${LZ}}")" \
  || mcp_failure "server_find_blocks for air failed: ${AIR_FIND_BODY}"
case "$AIR_FIND_BODY" in
  *'does not list air'*) echo "    a search for air itself is refused, not answered with 0" ;;
  *) mcp_failure "a search for air was not refused: ${AIR_FIND_BODY}" ;;
esac

echo "==> Capturing a logger at DEBUG with no restart (#136)"
# MCMCP's own logger says "ignoring unknown notification" at DEBUG, which latest.log never shows.
mcp_call 5603 game_set_log_level '{"logger":"mcmcp","level":"DEBUG","durationSeconds":60}' > /dev/null \
  || mcp_failure "game_set_log_level failed"
curl -fsS --max-time 20 -X POST "http://127.0.0.1:${MCP_PORT}/mcp" \
  -H "Authorization: Bearer ${TOKEN}" -H "Mcp-Session-Id: ${SESSION_ID}" \
  -H 'Content-Type: application/json' -H 'Accept: application/json' \
  -d '{"jsonrpc":"2.0","method":"notifications/mcmcp_smoke_debug"}' > /dev/null 2>&1 || true
CAPTURED_BODY="$(mcp_call 5604 game_read_log '{"logger":"mcmcp","filter":"mcmcp_smoke_debug"}')" \
  || mcp_failure "game_read_log of a capture failed: ${CAPTURED_BODY}"
case "$CAPTURED_BODY" in
  *'/DEBUG] [mcmcp]: MCMCP ignoring unknown notification'*'mcmcp_smoke_debug'*) echo "    read a DEBUG line latest.log never gets" ;;
  *) mcp_failure "the DEBUG line was not captured: ${CAPTURED_BODY}" ;;
esac
RESTORE_BODY="$(mcp_call 5605 game_set_log_level '{"logger":"mcmcp","level":"default"}')" \
  || mcp_failure "putting the level back failed: ${RESTORE_BODY}"
case "$RESTORE_BODY" in
  *'"restored":true'*'"active":false'*) echo "    and put the level back" ;;
  *) mcp_failure "the level was not put back: ${RESTORE_BODY}" ;;
esac

echo "==> Reading a rolled .log.gz as text, and refusing one that is not (#213)"
printf '[00:00:01] [Server thread/INFO]: before\n[00:00:02] [Server thread/ERROR]: Error ticking smoke_gz_marker\n[00:00:03] [Server thread/INFO]: after\n' \
  | gzip -c > "${RUN_DIR}/logs/1999-01-01-1.log.gz"
GZ_BODY="$(mcp_call 5611 game_read_log '{"file":"1999-01-01-1.log.gz","filter":"error ticking","lines":5}')" \
  || mcp_failure "game_read_log of a .log.gz failed: ${GZ_BODY}"
case "$GZ_BODY" in
  *'1 line matching'*'smoke_gz_marker'*) echo "    the filter found the line inside the gzip" ;;
  *) mcp_failure "the gzipped log was not read as text: ${GZ_BODY}" ;;
esac
head -c 2048 /dev/urandom | tr '\n' 'x' | { printf 'BIN\0'; cat; } > "${RUN_DIR}/logs/1999-01-01-2.log.gz"
BIN_BODY="$(mcp_call 5612 game_read_log '{"file":"1999-01-01-2.log.gz","filter":"error"}')" || true
case "$BIN_BODY" in
  *'not a text log'*'"isError":true'*) echo "    a file that is not text is an error, not 0 matches" ;;
  *) mcp_failure "a binary log was not refused: ${BIN_BODY}" ;;
esac
LIST_BODY="$(mcp_call 5613 game_read_log '{"list":true}')" || mcp_failure "game_read_log list failed: ${LIST_BODY}"
case "$LIST_BODY" in
  *'1999-01-01-1.log.gz'*'gzip'*) echo "    list names the rolled logs" ;;
  *) mcp_failure "list did not name the rolled log: ${LIST_BODY}" ;;
esac
rm -f "${RUN_DIR}/logs/1999-01-01-1.log.gz" "${RUN_DIR}/logs/1999-01-01-2.log.gz"

echo "==> Removing entities with nobody near: two summoned villagers go, nothing else"
mcp_call 562 server_run_commands "{\"commands\":[\"summon minecraft:villager ${LX} $((LY + 1)) $((LZ + 2)) {NoAI:1b}\",\"summon minecraft:villager $((LX + 1)) $((LY + 1)) $((LZ + 2)) {NoAI:1b}\"]}" > /dev/null \
  || mcp_failure "could not summon the villagers"
# server_get_entity_nbt / server_set_entity_nbt (#126): the nearest villager's NBT is read, a key merged
# in, and the change reported before and after as the entity holds it, with the SNBT that puts it back.
ENBT_READ="$(mcp_call 5621 server_get_entity_nbt "{\"x\":${LX},\"y\":$((LY + 1)),\"z\":$((LZ + 2)),\"type\":\"villager\",\"keys\":[\"Invulnerable\"]}")" \
  || mcp_failure "server_get_entity_nbt failed: ${ENBT_READ}"
case "$ENBT_READ" in
  *'"matched":2'*'"nbt":{"Invulnerable":0}'*) echo "    read the nearest villager's NBT, narrowed to one key" ;;
  *) mcp_failure "server_get_entity_nbt did not read the villager: ${ENBT_READ}" ;;
esac
ENBT_WRITE="$(mcp_call 5622 server_set_entity_nbt "{\"x\":${LX},\"y\":$((LY + 1)),\"z\":$((LZ + 2)),\"type\":\"villager\",\"nbt\":\"{Invulnerable:1b}\"}")" \
  || mcp_failure "server_set_entity_nbt failed: ${ENBT_WRITE}"
case "$ENBT_WRITE" in
  *'"Invulnerable":{"before":0,"after":1}'*'"restore":"{'*'Invulnerable:0b'*) echo "    merged a key, reported before and after, and how to put it back" ;;
  *) mcp_failure "server_set_entity_nbt did not report the write: ${ENBT_WRITE}" ;;
esac
# server_census counts from a snapshot of the loaded lists (#137); the two villagers and the chest
# written above must be in it.
CENSUS_BODY="$(mcp_call 5623 server_census '{"dimension":0,"top":50}')" \
  || mcp_failure "server_census failed: ${CENSUS_BODY}"
printf '%s' "$CENSUS_BODY" | "$PYTHON_BIN" -c '
import json, sys
body = json.load(sys.stdin)["result"]
assert not body.get("isError"), body
dim = body["structuredContent"]["dimensions"][0]
villagers = [r for r in dim["entities"]["byType"] if r["entity"] == "minecraft:villager"]
assert villagers and villagers[0]["count"] >= 2, dim["entities"]
chests = [r for r in dim["tileEntities"]["byType"] if r["block"] == "minecraft:chest"]
assert chests, dim["tileEntities"]
' || mcp_failure "server_census did not count the villagers and the chest: ${CENSUS_BODY}"
echo "    server_census counts the villagers and the chest"
DRY_BODY="$(mcp_call 563 server_remove_entities "{\"types\":[\"villager\"],\"x\":$((LX - 2)),\"y\":${LY},\"z\":${LZ},\"toX\":$((LX + 3)),\"toY\":$((LY + 3)),\"toZ\":$((LZ + 4)),\"dryRun\":true}")" \
  || mcp_failure "server_remove_entities dry run failed: ${DRY_BODY}"
case "$DRY_BODY" in
  *'"wouldRemove":2'*) echo "    a dry run counts both" ;;
  *) mcp_failure "the dry run did not count two villagers: ${DRY_BODY}" ;;
esac
REMOVE_BODY="$(mcp_call 564 server_remove_entities "{\"types\":[\"villager\"],\"x\":$((LX - 2)),\"y\":${LY},\"z\":${LZ},\"toX\":$((LX + 3)),\"toY\":$((LY + 3)),\"toZ\":$((LZ + 4))}")" \
  || mcp_failure "server_remove_entities failed: ${REMOVE_BODY}"
AFTER_BODY="$(mcp_call 565 server_remove_entities "{\"types\":[\"villager\"],\"x\":$((LX - 2)),\"y\":${LY},\"z\":${LZ},\"toX\":$((LX + 3)),\"toY\":$((LY + 3)),\"toZ\":$((LZ + 4)),\"dryRun\":true}")" \
  || mcp_failure "the check after removing failed: ${AFTER_BODY}"
case "$REMOVE_BODY$AFTER_BODY" in
  *'"removed":2'*'"wouldRemove":0'*) echo "    both removed, none left" ;;
  *) mcp_failure "the villagers were not removed: ${REMOVE_BODY} then ${AFTER_BODY}" ;;
esac

echo "==> A block that checks its neighbours is whole before it hears from them (#85)"
# A cactus checks its footing only when a neighbour changes, as CSM's beds and LBE's cabinets check
# their other cells. Written before the sand under it, with a second cactus on top written in between,
# it is told of the one above at once, finds no sand, and drops. Held to the end of the slice, both
# stay. A cactus with no sand at all must be reported as not kept, and its drop counted.
NX=$((SPAWN_X + 40)); NY=$((UNDO_Y + 20)); NZ=$((SPAWN_Z + 40))
mcp_call 566 server_set_blocks "{\"mode\":\"fill\",\"block\":\"minecraft:air\",\"x\":${NX},\"y\":$((NY - 1)),\"z\":${NZ},\"toX\":$((NX + 7)),\"toY\":$((NY + 2)),\"toZ\":${NZ}}" > /dev/null
mcp_call 567 server_remove_entities "{\"types\":[\"item\"],\"x\":$((NX - 2)),\"y\":$((NY - 2)),\"z\":$((NZ - 2)),\"toX\":$((NX + 9)),\"toY\":$((NY + 4)),\"toZ\":$((NZ + 2))}" > /dev/null
CACTUS_BODY="$(mcp_call 568 server_set_blocks "{\"mode\":\"palette\",\"palette\":[\"minecraft:cactus\",\"minecraft:sand\",\"minecraft:stone\"],\"origin\":{\"x\":${NX},\"y\":${NY},\"z\":${NZ}},\"cells\":[0,1,0,0, 0,2,0,0, 0,0,0,1, 0,-1,0,2, 5,1,0,0, 6,1,0,2]}")" \
  || mcp_failure "the cactus write failed: ${CACTUS_BODY}"
CACTUS_AT="$(mcp_call 569 server_get_block "{\"x\":${NX},\"y\":$((NY + 1)),\"z\":${NZ}}")"
case "$CACTUS_AT" in
  *'minecraft:cactus'*) echo "    the cactus written before its sand stayed" ;;
  *) mcp_failure "the cactus written before its sand dropped: ${CACTUS_BODY} / ${CACTUS_AT}" ;;
esac
case "$CACTUS_BODY" in
  *'"notKept":1'*'"itemsDropped":1'*) echo "    the cactus with no sand was reported as not kept, and its drop counted" ;;
  *) mcp_failure "the cactus with no sand was not reported: ${CACTUS_BODY}" ;;
esac

echo "==> What an overwritten block drops is discarded and counted (#184)"
# A chest spills its contents from breakBlock when anything overwrites it, neighbour updates or not;
# a door's lower half drops the door when the upper half is taken away. Neither may be left lying.
DX=$((NX + 3)); DY=$((NY + 3))
mcp_call 575 server_set_blocks "{\"mode\":\"list\",\"blocks\":[{\"x\":${DX},\"y\":${DY},\"z\":${NZ},\"block\":\"minecraft:chest\",\"nbt\":\"{Items:[{Slot:0b,id:\\\"minecraft:diamond\\\",Count:3b}]}\"},{\"x\":$((DX + 2)),\"y\":$((DY - 1)),\"z\":${NZ},\"block\":\"minecraft:stone\"},{\"x\":$((DX + 2)),\"y\":${DY},\"z\":${NZ},\"block\":\"minecraft:wooden_door\"}]}" > /dev/null \
  || mcp_failure "could not place the chest and the door"
SPILL_BODY="$(mcp_call 576 server_set_blocks "{\"mode\":\"list\",\"neighbourUpdates\":false,\"blocks\":[{\"x\":${DX},\"y\":${DY},\"z\":${NZ},\"block\":\"minecraft:stone\"}]}")" \
  || mcp_failure "overwriting the chest failed: ${SPILL_BODY}"
case "$SPILL_BODY" in
  *'"itemsDropped":1'*'"drops":"discarded"'*) echo "    the chest's diamonds were discarded and counted, with neighbour updates off" ;;
  *) mcp_failure "the chest's spill was not discarded and counted: ${SPILL_BODY}" ;;
esac
DOOR_BODY="$(mcp_call 577 server_set_blocks "{\"mode\":\"list\",\"pairTwoPart\":false,\"blocks\":[{\"x\":$((DX + 2)),\"y\":$((DY + 1)),\"z\":${NZ},\"block\":\"minecraft:air\"}]}")" \
  || mcp_failure "taking the door's upper half failed: ${DOOR_BODY}"
case "$DOOR_BODY" in
  *'"itemsDropped":1'*'"drops":"discarded"'*) echo "    the door the lower half dropped was discarded and counted" ;;
  *) mcp_failure "the door's drop was not discarded and counted: ${DOOR_BODY}" ;;
esac
LEFT_BODY="$(mcp_call 578 server_remove_entities "{\"types\":[\"item\"],\"x\":$((DX - 3)),\"y\":$((DY - 3)),\"z\":$((NZ - 3)),\"toX\":$((DX + 5)),\"toY\":$((DY + 4)),\"toZ\":$((NZ + 3)),\"dryRun\":true}")" \
  || mcp_failure "counting the items left failed: ${LEFT_BODY}"
case "$LEFT_BODY" in
  *'"wouldRemove":0'*) echo "    no item left lying" ;;
  *) mcp_failure "items were left in the world: ${LEFT_BODY}" ;;
esac

echo "==> holdPhysics holds a write's sand still, then reports it and lets it fall (#118)"
# Sand on stone on a stone floor. Digging the stone out with holdPhysics takes the tick the dig gave
# the sand out of the world's queue for the call, reports the sand as unsupported, and puts the tick
# back at the end, so the sand drops onto the floor once the call returns.
HX=$((SPAWN_X + 46)); HY=$((UNDO_Y + 20)); HZ=$((SPAWN_Z + 46))
mcp_call 811 server_set_blocks "{\"mode\":\"fill\",\"block\":\"minecraft:air\",\"neighbourUpdates\":false,\"x\":${HX},\"y\":$((HY - 1)),\"z\":${HZ},\"toY\":$((HY + 3))}" > /dev/null
SETUP_BODY="$(mcp_call 812 server_set_blocks "{\"mode\":\"palette\",\"neighbourUpdates\":false,\"palette\":[\"minecraft:stone\",\"minecraft:sand\"],\"origin\":{\"x\":${HX},\"y\":${HY},\"z\":${HZ}},\"cells\":[0,-1,0,0, 0,0,0,0, 0,1,0,1]}")" \
  || mcp_failure "writing the sand on stone failed: ${SETUP_BODY}"
case "$SETUP_BODY" in
  *'"physics"'*) mcp_failure "a write without holdPhysics reported physics: ${SETUP_BODY}" ;;
esac
HOLD_BODY="$(mcp_call 813 server_set_blocks "{\"mode\":\"palette\",\"holdPhysics\":true,\"palette\":[\"minecraft:air\"],\"origin\":{\"x\":${HX},\"y\":${HY},\"z\":${HZ}},\"cells\":[0,0,0,0]}")" \
  || mcp_failure "the holdPhysics dig failed: ${HOLD_BODY}"
case "$HOLD_BODY" in
  *'"physics":{"ticksHeld":'[1-9]*'"gravityUnsupported":1,'*'minecraft:sand'*) echo "    the sand's tick was held and the sand reported unsupported" ;;
  *) mcp_failure "holdPhysics did not hold and report the sand: ${HOLD_BODY}" ;;
esac
sleep 1
FELL_BODY="$(mcp_call 814 server_get_block "{\"x\":${HX},\"y\":${HY},\"z\":${HZ}}")" \
  || mcp_failure "reading under the sand failed: ${FELL_BODY}"
case "$FELL_BODY" in
  *'minecraft:sand'*) echo "    and once the call ended its tick ran and it fell onto the floor" ;;
  *) mcp_failure "the held sand did not fall once the call ended: ${HOLD_BODY} / ${FELL_BODY}" ;;
esac

echo "==> Background jobs: an op replay and a paged read run to the end"
BX=$((SPAWN_X + 24)); BY=$((UNDO_Y + 10)); BZ=$((SPAWN_Z + 24))
JOB_BODY="$(mcp_call 60 server_job_submit "{\"kind\":\"apply_ops\",\"label\":\"smoke\",\"args\":{\"ops\":[\"fill ${BX} ${BY} ${BZ} $((BX + 3)) ${BY} $((BZ + 3)) minecraft:stone\",\"setblock ${BX} $((BY + 1)) ${BZ} minecraft:torch\"]}}")" \
  || mcp_failure "server_job_submit failed: ${JOB_BODY}"
JOB_ID="$(printf '%s' "$JOB_BODY" | grep -o '"id":"j[0-9a-z]*"' | head -1 | cut -d'"' -f4)"
[ -n "$JOB_ID" ] || mcp_failure "no job id: ${JOB_BODY}"
JOB_STATE=""
for _ in $(seq 1 30); do
  JOB_STATE="$(mcp_call 61 server_job_status "{\"id\":\"${JOB_ID}\"}")" || mcp_failure "server_job_status failed: ${JOB_STATE}"
  case "$JOB_STATE" in *'"state":"done"'*|*'"state":"failed"'*) break ;; esac
  sleep 1
done
case "$JOB_STATE" in
  *'"state":"done"'*'"lastOp":1'*'"totals":{'*'"attempted":17'*) echo "    ${JOB_ID} replayed both ops in the background" ;;
  *) mcp_failure "the apply_ops job did not finish: ${JOB_STATE}" ;;
esac
READ_JOB="$(mcp_call 62 server_job_submit "{\"kind\":\"get_blocks\",\"args\":{\"x\":${BX},\"y\":${BY},\"z\":${BZ},\"toX\":$((BX + 199)),\"toY\":${BY},\"toZ\":$((BZ + 199)),\"encoding\":\"packed\"}}")" \
  || mcp_failure "a get_blocks job failed to start: ${READ_JOB}"
READ_ID="$(printf '%s' "$READ_JOB" | grep -o '"id":"j[0-9a-z]*"' | head -1 | cut -d'"' -f4)"
for _ in $(seq 1 30); do
  READ_STATE="$(mcp_call 63 server_job_status "{\"id\":\"${READ_ID}\"}")" || mcp_failure "status failed: ${READ_STATE}"
  case "$READ_STATE" in *'"state":"done"'*|*'"state":"failed"'*) break ;; esac
  sleep 1
done
case "$READ_STATE" in
  *'"state":"done"'*'"parts":2'*'"pages":2'*) ;;
  *) mcp_failure "the 40,000-cell read did not finish in two pages: ${READ_STATE}" ;;
esac
PAGE_BODY="$(mcp_call 64 server_job_status "{\"id\":\"${READ_ID}\",\"page\":1}")" || mcp_failure "page read failed: ${PAGE_BODY}"
case "$PAGE_BODY" in
  *'"content":{"region":'*'"result":'*) echo "    a 200 x 200 read came back as two pages" ;;
  *) mcp_failure "page 1 had no region and result: ${PAGE_BODY}" ;;
esac

echo "==> Pregeneration (#138): new chunks are generated, a second pass resumes, and a job runs one"
# Somewhere no earlier run of this check has been: the world in run/server is kept between runs.
GX=$(( (RANDOM % 4000 + 2000) * 64 )); GZ=$(( (RANDOM % 4000 + 2000) * 64 ))
PREGEN_BODY="$(mcp_call 650 server_pregen_chunks "{\"x\":${GX},\"z\":${GZ},\"toX\":$((GX + 47)),\"toZ\":$((GZ + 47)),\"chunksPerTick\":4}")" \
  || mcp_failure "server_pregen_chunks failed: ${PREGEN_BODY}"
case "$PREGEN_BODY" in
  *'"isError":true'*) mcp_failure "server_pregen_chunks refused: ${PREGEN_BODY}" ;;
  *'"chunks":9,"generated":16,'*'"existing":0,'*) echo "    a 3 x 3 box and its margin generated: 16 chunks" ;;
  *) mcp_failure "the pass did not generate the box and its margin: ${PREGEN_BODY}" ;;
esac
# Ores are placed by population, not generation: a box of bare terrain would have none.
ORE_BODY="$(mcp_call 6501 server_count_blocks "{\"x\":$((GX + 16)),\"y\":1,\"z\":$((GZ + 16)),\"toX\":$((GX + 31)),\"toY\":128,\"toZ\":$((GZ + 31)),\"include\":[\"minecraft:coal_ore\",\"minecraft:iron_ore\"],\"load\":true}")" \
  || mcp_failure "counting ores in the new chunks failed: ${ORE_BODY}"
case "$ORE_BODY" in
  *'"counted":0'*|*'"isError":true'*) mcp_failure "the generated chunks were not populated: ${ORE_BODY}" ;;
  *'"counted":'*) echo "    and populated: the middle chunk has ores" ;;
  *) mcp_failure "server_count_blocks said nothing countable: ${ORE_BODY}" ;;
esac
AGAIN_BODY="$(mcp_call 651 server_pregen_chunks "{\"x\":${GX},\"z\":${GZ},\"toX\":$((GX + 47)),\"toZ\":$((GZ + 47))}")" \
  || mcp_failure "the second pass failed: ${AGAIN_BODY}"
case "$AGAIN_BODY" in
  *'"generated":0,"loadedToPopulate":0,'*'"existing":9,'*) echo "    the same box again touched nothing" ;;
  *) mcp_failure "a second pass over an existing box did work: ${AGAIN_BODY}" ;;
esac

# #220: vanilla tells all six neighbours of a changed block, and telling one reads it, which loads or
# generates its chunk. A write on a chunk's edge loaded the chunk beside it, in no hold.
echo "==> Writes: a block written on a chunk's edge does not load the chunk beside it (#220)"
EDGE_HOLD="$(mcp_call 6520 server_keep_loaded "{\"x\":$((GX + 32)),\"z\":$((GZ + 32)),\"toX\":$((GX + 47)),\"toZ\":$((GZ + 47))}")" \
  || mcp_failure "holding one pregenerated chunk failed: ${EDGE_HOLD}"
EDGE_ID="$(printf '%s' "$EDGE_HOLD" | grep -o '"id":"h[0-9]*"' | head -1 | cut -d'"' -f4)"
[ -n "$EDGE_ID" ] || mcp_failure "no hold id for the edge check: ${EDGE_HOLD}"
BESIDE_BEFORE="$(mcp_call 6521 server_get_block "{\"x\":$((GX + 48)),\"y\":200,\"z\":$((GZ + 40))}")"
EDGE_WRITE="$(mcp_call 6522 server_set_block "{\"x\":$((GX + 47)),\"y\":200,\"z\":$((GZ + 40)),\"block\":\"minecraft:redstone_block\"}")" \
  || mcp_failure "the edge write failed: ${EDGE_WRITE}"
case "$EDGE_WRITE" in *'"isError":true'*) mcp_failure "the edge write was refused: ${EDGE_WRITE}" ;; esac
BESIDE_AFTER="$(mcp_call 6523 server_get_block "{\"x\":$((GX + 48)),\"y\":200,\"z\":$((GZ + 40))}")"
case "$BESIDE_BEFORE" in
  *'"loaded":false'*)
    case "$BESIDE_AFTER" in
      *'"loaded":false'*) echo "    the chunk beside the write was neither loaded nor generated" ;;
      *) mcp_failure "a write on a chunk's edge loaded the chunk beside it: ${BESIDE_AFTER}" ;;
    esac ;;
  *) mcp_failure "the chunk beside the pregenerated box was loaded before the write: ${BESIDE_BEFORE}" ;;
esac
mcp_call 6524 server_release_loaded "{\"id\":\"${EDGE_ID}\"}" > /dev/null

echo "==> Reads: a count with load over more than 512 chunks is refused before anything loads (#220)"
WIDE_BODY="$(mcp_call 6525 server_count_blocks "{\"x\":${GX},\"y\":1,\"z\":${GZ},\"toX\":$((GX + 16000)),\"toY\":2,\"toZ\":$((GZ + 15)),\"load\":true}")" \
  || mcp_failure "the wide count did not answer: ${WIDE_BODY}"
case "$WIDE_BODY" in
  *'"limit":512'*'"unit":"chunks"'*) echo "    refused, with its size and the limit" ;;
  *) mcp_failure "a wide load count was not refused with its limit: ${WIDE_BODY}" ;;
esac
case "$WIDE_BODY" in
  *"server_job_submit kind 'count_blocks'"*) echo "    and names the job kind that takes it" ;;
  *) mcp_failure "the refusal did not say where a wide count goes: ${WIDE_BODY}" ;;
esac
# The job the refusal points to: the same arguments, a page per 256 x 256 blocks, each loaded in turn.
CJOB_BODY="$(mcp_call 6526 server_job_submit "{\"kind\":\"count_blocks\",\"args\":{\"x\":${GX},\"y\":1,\"z\":${GZ},\"toX\":$((GX + 47)),\"toY\":128,\"toZ\":$((GZ + 300)),\"include\":[\"minecraft:stone\"],\"load\":true}}")" \
  || mcp_failure "a count_blocks job failed to start: ${CJOB_BODY}"
CJOB_ID="$(printf '%s' "$CJOB_BODY" | grep -o '"id":"j[0-9a-z]*"' | head -1 | cut -d'"' -f4)"
[ -n "$CJOB_ID" ] || mcp_failure "no count_blocks job id: ${CJOB_BODY}"
for _ in $(seq 1 6); do
  CJOB_STATE="$(mcp_call 6527 server_job_status "{\"id\":\"${CJOB_ID}\",\"wait\":30}")" || mcp_failure "status failed: ${CJOB_STATE}"
  case "$CJOB_STATE" in *'"state":"done"'*|*'"state":"failed"'*) break ;; esac
done
case "$CJOB_STATE" in
  *'"state":"done"'*'"parts":2'*'"pages":2'*) echo "    ${CJOB_ID} counted a box two parts long, a page each" ;;
  *) mcp_failure "the count_blocks job did not finish with its pages: ${CJOB_STATE}" ;;
esac
CPAGE_BODY="$(mcp_call 6528 server_job_status "{\"id\":\"${CJOB_ID}\",\"page\":0}")" || mcp_failure "page failed: ${CPAGE_BODY}"
case "$CPAGE_BODY" in
  *'"region":'*'"minecraft:stone"'*) echo "    its first page has a region and the stone it counted" ;;
  *) mcp_failure "the count job's page had no region or count: ${CPAGE_BODY}" ;;
esac
PJOB_BODY="$(mcp_call 652 server_job_submit "{\"kind\":\"pregen\",\"args\":{\"centerX\":$((GX + 1000)),\"centerZ\":${GZ},\"radius\":200,\"chunksPerTick\":8}}")" \
  || mcp_failure "a pregen job failed to start: ${PJOB_BODY}"
PJOB_ID="$(printf '%s' "$PJOB_BODY" | grep -o '"id":"j[0-9a-z]*"' | head -1 | cut -d'"' -f4)"
[ -n "$PJOB_ID" ] || mcp_failure "no pregen job id: ${PJOB_BODY}"
for _ in $(seq 1 6); do
  PJOB_STATE="$(mcp_call 653 server_job_status "{\"id\":\"${PJOB_ID}\",\"wait\":30}")" || mcp_failure "status failed: ${PJOB_STATE}"
  case "$PJOB_STATE" in *'"state":"done"'*|*'"state":"failed"'*) break ;; esac
done
case "$PJOB_STATE" in
  *'"state":"done"'*'"parts":4'*'"generated":'*) echo "    ${PJOB_ID} generated a 400-block square in four parts" ;;
  *) mcp_failure "the pregen job did not finish: ${PJOB_STATE}" ;;
esac

echo "==> Tiled reads (#167): a load over more chunks than the hold cap is read a piece at a time"
# The cap lowered to 24 chunks, so an 8 x 8-chunk box round the pregenerated corner cannot be held at once.
# Before #167 this was refused ("Hold cap reached for you").
HELD_WAS="$(grep -o 'I:maxHeldChunksPerCaller=[0-9]*' "$CONFIG_FILE" | head -1)"
sed -i 's/I:maxHeldChunksPerCaller=[0-9]*/I:maxHeldChunksPerCaller=24/' "$CONFIG_FILE"
mcp_call 6540 server_run_command '{"command":"mcmcp reload"}' > /dev/null
TILED_BODY="$(mcp_call 6541 server_count_blocks "{\"x\":${GX},\"y\":1,\"z\":${GZ},\"toX\":$((GX + 127)),\"toY\":128,\"toZ\":$((GZ + 127)),\"include\":[\"minecraft:coal_ore\",\"minecraft:iron_ore\"],\"load\":true}")" \
  || mcp_failure "the tiled count failed: ${TILED_BODY}"
TILED_PLAN="$(mcp_call 6542 server_plan_view "{\"x\":${GX},\"z\":${GZ},\"toX\":$((GX + 127)),\"toZ\":$((GZ + 127)),\"load\":true,\"inline\":false,\"heights\":true}")" \
  || mcp_failure "the tiled plan failed: ${TILED_PLAN}"
TILED_SURFACE="$(mcp_call 6543 server_get_blocks "{\"x\":${GX},\"y\":0,\"z\":${GZ},\"toX\":$((GX + 127)),\"toY\":255,\"toZ\":$((GZ + 127)),\"mode\":\"surface\",\"load\":true}")" \
  || mcp_failure "the tiled surface read failed: ${TILED_SURFACE}"
sed -i "s/I:maxHeldChunksPerCaller=[0-9]*/${HELD_WAS:-I:maxHeldChunksPerCaller=512}/" "$CONFIG_FILE"
mcp_call 6544 server_run_command '{"command":"mcmcp reload"}' > /dev/null
case "$TILED_BODY" in
  *'"isError":true'*) mcp_failure "a count over the hold cap was refused: ${TILED_BODY}" ;;
  *'"counted":0'*) mcp_failure "the tiled count found no ores in the populated corner: ${TILED_BODY}" ;;
  *'"tiles":'*'"tilesRead":'*) echo "    server_count_blocks over 64 chunks with a 24-chunk cap: counted in pieces" ;;
  *) mcp_failure "the count did not say it was tiled: ${TILED_BODY}" ;;
esac
case "$TILED_PLAN" in
  *'"isError":true'*) mcp_failure "a plan over the hold cap was refused: ${TILED_PLAN}" ;;
  *'"heightRange":'*'"heights":'*'"tiles":'*) echo "    server_plan_view drew it in pieces, with its heights" ;;
  *) mcp_failure "the plan was not tiled or had no heights: ${TILED_PLAN}" ;;
esac
# The plan's file can be read back by its path, and is described by size and hash (#240).
case "$TILED_PLAN" in
  *'"bytes":'*'"sha256":'*) ;;
  *) mcp_failure "the plan's file had no bytes and sha256 beside its path: ${TILED_PLAN}" ;;
esac
# Parsed, not grepped: a Windows path's backslashes are escaped in the JSON.
FETCH_ARGS="$(printf '%s' "$TILED_PLAN" | "$PYTHON_BIN" -c '
import json, sys
result = json.load(sys.stdin)["result"]
body = result.get("structuredContent") or json.loads(result["content"][0]["text"])
print(json.dumps({"path": body["path"], "length": 16}))
')" || mcp_failure "the plan named no file path: ${TILED_PLAN}"
PLAN_FILE="$(printf '%s' "$FETCH_ARGS" | "$PYTHON_BIN" -c 'import json, sys; print(json.load(sys.stdin)["path"])')"
FETCHED="$(mcp_call 6545 game_fetch_file "$FETCH_ARGS")" \
  || mcp_failure "game_fetch_file failed: ${FETCHED}"
case "$FETCHED" in
  *'"isError":true'*) mcp_failure "the plan's own file could not be read back (${PLAN_FILE}): ${FETCHED}" ;;
  *'"length":16'*'"total":'*'"data":'*) echo "    game_fetch_file read the plan's file back" ;;
  *) mcp_failure "game_fetch_file gave no piece: ${FETCHED}" ;;
esac
REFUSED_FETCH="$(mcp_call 6546 game_fetch_file '{"path":"server.properties"}')" || true
case "$REFUSED_FETCH" in
  *'"isError":true'*) echo "    game_fetch_file refused a file no tool handed out" ;;
  *) mcp_failure "game_fetch_file read a file no tool handed out: ${REFUSED_FETCH}" ;;
esac
# Biomes per chunk over the same box, saying where each chunk came from and how long it took (#241).
BIOME_CHUNKS="$(mcp_call 6547 server_get_biomes "{\"x\":${GX},\"z\":${GZ},\"toX\":$((GX + 127)),\"toZ\":$((GZ + 127)),\"format\":\"chunks\"}")" \
  || mcp_failure "server_get_biomes chunks failed: ${BIOME_CHUNKS}"
case "$BIOME_CHUNKS" in
  *'"isError":true'*) mcp_failure "server_get_biomes chunks was refused: ${BIOME_CHUNKS}" ;;
  *'"dominant":'*'"mixed":'*'"reads":'*'"ms":'*'"complete":true'*) echo "    server_get_biomes gave a dominant biome per chunk, with its reads and times" ;;
  *) mcp_failure "server_get_biomes chunks had no per-chunk answer: ${BIOME_CHUNKS}" ;;
esac
case "$TILED_SURFACE" in
  *'"isError":true'*) mcp_failure "a surface read over the hold cap was refused: ${TILED_SURFACE}" ;;
  *'"mode":"surface"'*'"tiles":'*) echo "    server_get_blocks surface read it in pieces" ;;
  *) mcp_failure "the surface read was not tiled: ${TILED_SURFACE}" ;;
esac

echo "==> Build targets: save while writing, verify, break, verify, repair, protect"
VX=$((SPAWN_X + 60)); VY=$((UNDO_Y + 30)); VZ=$((SPAWN_Z + 60))
mcp_call 660 server_target '{"op":"delete","name":"smoke/*"}' > /dev/null
TGT_BODY="$(mcp_call 661 server_apply_ops "{\"ops\":[\"fill ${VX} ${VY} ${VZ} $((VX + 4)) $((VY + 2)) $((VZ + 4)) minecraft:stonebrick 0 hollow\",\"setblock $((VX + 2)) $((VY + 1)) ${VZ} minecraft:air\"],\"saveTarget\":\"smoke/shell\"}")" \
  || mcp_failure "apply_ops with saveTarget failed: ${TGT_BODY}"
case "$TGT_BODY" in
  *'"target":{"name":"smoke/shell"'*'"cells":75'*) echo "    a 5 x 3 x 5 hollow shell saved as smoke/shell (75 cells)" ;;
  *) mcp_failure "the target was not saved: ${TGT_BODY}" ;;
esac
VER_BODY="$(mcp_call 662 server_verify '{"target":"smoke/*"}')" || mcp_failure "server_verify failed: ${VER_BODY}"
case "$VER_BODY" in
  *'"matching":75,"differ":0'*) echo "    verify: 75 matching, 0 differ" ;;
  *) mcp_failure "a fresh build did not verify clean: ${VER_BODY}" ;;
esac
mcp_call 663 server_set_block "{\"x\":${VX},\"y\":$((VY + 1)),\"z\":${VZ},\"block\":\"minecraft:air\"}" > /dev/null \
  || mcp_failure "could not break the shell"
VER_BODY="$(mcp_call 664 server_verify '{"target":"smoke/shell"}')" || mcp_failure "server_verify failed: ${VER_BODY}"
case "$VER_BODY" in
  *'"differ":1'*'"missing":{"count":1'*) echo "    a broken wall block is found as missing" ;;
  *) mcp_failure "verify did not find the broken block: ${VER_BODY}" ;;
esac
REP_BODY="$(mcp_call 665 server_repair '{"target":"smoke/shell"}')" || mcp_failure "server_repair failed: ${REP_BODY}"
case "$REP_BODY" in
  *'"repair":{"cells":1,"written":1'*) ;;
  *) mcp_failure "repair did not write the one cell: ${REP_BODY}" ;;
esac
VER_BODY="$(mcp_call 666 server_verify '{"target":"smoke/shell"}')" || mcp_failure "server_verify failed: ${VER_BODY}"
case "$VER_BODY" in
  *'"differ":0'*) echo "    repair rewrote it from the target alone, and it verifies clean" ;;
  *) mcp_failure "the shell did not verify after repair: ${VER_BODY}" ;;
esac
# A hand edit: protect a cell as it is now, change it, and verify reports it apart; repair leaves it.
mcp_call 667 server_set_block "{\"x\":$((VX + 4)),\"y\":$((VY + 1)),\"z\":$((VZ + 2)),\"block\":\"minecraft:glass\"}" > /dev/null
PROT_BODY="$(mcp_call 668 server_target "{\"op\":\"protect\",\"name\":\"smoke/hand\",\"x\":$((VX + 4)),\"y\":$((VY + 1)),\"z\":$((VZ + 2))}")" \
  || mcp_failure "protect failed: ${PROT_BODY}"
mcp_call 669 server_set_block "{\"x\":$((VX + 4)),\"y\":$((VY + 1)),\"z\":$((VZ + 2)),\"block\":\"minecraft:stone\"}" > /dev/null
VER_BODY="$(mcp_call 670 server_verify '{"target":"smoke/*"}')" || mcp_failure "server_verify failed: ${VER_BODY}"
REP_BODY="$(mcp_call 671 server_repair '{"target":"smoke/*","dryRun":true}')" || mcp_failure "server_repair failed: ${REP_BODY}"
case "$VER_BODY$REP_BODY" in
  *'"differ":0'*'"protectedChanged":{"count":1'*'"repair":{"cells":0'*) echo "    a changed hand edit is reported apart, and repair leaves it alone" ;;
  *) mcp_failure "the protected cell was not handled: ${VER_BODY} / ${REP_BODY}" ;;
esac
LIST_BODY="$(mcp_call 672 server_target '{"op":"delete","name":"smoke/*"}')" || mcp_failure "delete failed: ${LIST_BODY}"
case "$LIST_BODY" in
  *'"deleted":["smoke/shell","smoke/hand"]'*) echo "    and both layers deleted by pattern" ;;
  *) mcp_failure "delete by pattern did not remove both layers: ${LIST_BODY}" ;;
esac

echo "==> Build targets keep tile-entity data, and verify's compareNbt checks it (#238)"
NX=$((VX + 8)); NY=$((VY + 1)); NZ=$((VZ + 2))
mcp_call 2380 server_target '{"op":"delete","name":"smoke-nbt"}' > /dev/null
NBT_BODY="$(mcp_call 2381 server_apply_ops "{\"ops\":[\"setblock ${NX} ${NY} ${NZ} minecraft:noteblock 0 replace {note:3b}\"],\"saveTarget\":\"smoke-nbt\"}")" \
  || mcp_failure "apply_ops with {nbt} and saveTarget failed: ${NBT_BODY}"
case "$NBT_BODY" in
  *'"target":{"name":"smoke-nbt"'*'"nbtCells":1'*) echo "    a note block's {note:3b} kept in the target" ;;
  *) mcp_failure "the op's tile-entity data was not kept in the target: ${NBT_BODY}" ;;
esac
VER_BODY="$(mcp_call 2382 server_verify '{"target":"smoke-nbt","compareNbt":["minecraft:noteblock"]}')" \
  || mcp_failure "server_verify failed: ${VER_BODY}"
case "$VER_BODY" in
  *'"nbt":{"compared":1,"differ":0'*) ;;
  *) mcp_failure "a fresh note block's data did not verify clean: ${VER_BODY}" ;;
esac
DATA_BODY="$(mcp_call 2383 server_apply_ops "{\"ops\":[\"blockdata ${NX} ${NY} ${NZ} {note:7b}\"]}")" \
  || mcp_failure "could not change the note block's data: ${DATA_BODY}"
case "$DATA_BODY" in
  *'"undoPoint":"u'*) echo "    a plain blockdata line leaves an undo point" ;;
  *) mcp_failure "a blockdata line that changed the data left no undo point: ${DATA_BODY}" ;;
esac
VER_BODY="$(mcp_call 2384 server_verify '{"target":"smoke-nbt"}')" || mcp_failure "server_verify failed: ${VER_BODY}"
case "$VER_BODY" in
  *'"nbt":'*) mcp_failure "a verify without compareNbt read tile-entity data: ${VER_BODY}" ;;
  *'"matching":1,"differ":0'*) echo "    without compareNbt, block states alone: still clean" ;;
  *) mcp_failure "the block-state verify changed: ${VER_BODY}" ;;
esac
VER_BODY="$(mcp_call 2385 server_verify '{"target":"smoke-nbt","compareNbt":["minecraft:noteblock"]}')" \
  || mcp_failure "server_verify failed: ${VER_BODY}"
case "$VER_BODY" in
  *'"matching":1,"differ":0'*'"nbt":{"compared":1,"differ":1,"samples":[{"at":['*'"keys":["note"]'*) \
    echo "    with compareNbt, the changed note is found apart, by key" ;;
  *) mcp_failure "compareNbt did not find the changed data: ${VER_BODY}" ;;
esac
REP_BODY="$(mcp_call 2386 server_repair '{"target":"smoke-nbt","compareNbt":["*"]}')" \
  || mcp_failure "server_repair failed: ${REP_BODY}"
case "$REP_BODY" in
  *'"nbtApplied":1'*'"nbtOnly":1'*) ;;
  *) mcp_failure "repair did not rewrite the data: ${REP_BODY}" ;;
esac
VER_BODY="$(mcp_call 2387 server_verify '{"target":"smoke-nbt","compareNbt":true}')" \
  || mcp_failure "server_verify failed: ${VER_BODY}"
case "$VER_BODY" in
  *'"nbt":{"compared":1,"differ":0'*) echo "    repair put the data back from the target alone" ;;
  *) mcp_failure "the data did not verify after repair: ${VER_BODY}" ;;
esac
# A data-only fix is a write like any other: it leaves an undo point, and undoing it puts note 7 back.
NBT_UNDO="$(printf '%s' "$REP_BODY" | grep -o '"undoPoints":\["u[0-9]*"' | head -1 | sed 's/.*"\(u[0-9]*\)"/\1/')"
[ -n "$NBT_UNDO" ] || mcp_failure "repair's data-only fix left no undo point: ${REP_BODY}"
RESTORE_BODY="$(mcp_call 2389 server_undo "{\"op\":\"restore\",\"id\":\"${NBT_UNDO}\"}")" \
  || mcp_failure "server_undo of the data-only fix failed: ${RESTORE_BODY}"
case "$RESTORE_BODY" in
  *'"isError":true'*) mcp_failure "server_undo of the data-only fix was refused: ${RESTORE_BODY}" ;;
  *'"restored"'*) ;;
  *) mcp_failure "server_undo of the data-only fix did not restore: ${RESTORE_BODY}" ;;
esac
NOTE_BODY="$(mcp_call 2390 server_get_block "{\"x\":${NX},\"y\":${NY},\"z\":${NZ},\"nbt\":true}")" \
  || mcp_failure "server_get_block after the data undo failed: ${NOTE_BODY}"
VER_BODY="$(mcp_call 2391 server_verify '{"target":"smoke-nbt","compareNbt":true}')" \
  || mcp_failure "server_verify failed: ${VER_BODY}"
case "$VER_BODY" in
  *'"nbt":{"compared":1,"differ":1'*'"keys":["note"]'*) ;;
  *) mcp_failure "undoing the data-only fix did not put the old data back: ${VER_BODY}" ;;
esac
case "$NOTE_BODY" in
  *'"note":7'[,}]*|*'note\":7'[,}]*) echo "    the data-only fix left undo point ${NBT_UNDO}, and undoing it put note 7 back" ;;
  *) mcp_failure "the note block does not hold note 7 after the undo: ${NOTE_BODY}" ;;
esac
# The same for a copy (#247): a note block copied onto one that is already there changes only the data,
# and that is in the copy's undo point too.
CX=$((NX + 2))
mcp_call 2392 server_apply_ops "{\"ops\":[\"setblock ${CX} ${NY} ${NZ} minecraft:noteblock 0 replace {note:3b}\"]}" > /dev/null \
  || mcp_failure "could not place the copy's destination note block"
COPY_NBT="$(mcp_call 2393 server_copy_structure "{\"x\":${NX},\"y\":${NY},\"z\":${NZ},\"toX\":${NX},\"toY\":${NY},\"toZ\":${NZ},\"to\":[${CX},${NY},${NZ}]}")" \
  || mcp_failure "server_copy_structure of the note block failed: ${COPY_NBT}"
COPY_UNDO="$(printf '%s' "$COPY_NBT" | grep -o '"undoPoint":"u[0-9]*"' | head -1 | sed 's/.*"\(u[0-9]*\)"/\1/')"
[ -n "$COPY_UNDO" ] || mcp_failure "a copy that changed only a note block's data left no undo point: ${COPY_NBT}"
RESTORE_BODY="$(mcp_call 2394 server_undo "{\"op\":\"restore\",\"id\":\"${COPY_UNDO}\"}")" \
  || mcp_failure "server_undo of the copy failed: ${RESTORE_BODY}"
case "$RESTORE_BODY" in
  *'"isError":true'*) mcp_failure "server_undo of the copy was refused: ${RESTORE_BODY}" ;;
  *'"restored"'*) ;;
  *) mcp_failure "server_undo of the copy did not restore: ${RESTORE_BODY}" ;;
esac
NOTE_BODY="$(mcp_call 2395 server_get_block "{\"x\":${CX},\"y\":${NY},\"z\":${NZ},\"nbt\":true}")" \
  || mcp_failure "server_get_block after the copy's undo failed: ${NOTE_BODY}"
case "$NOTE_BODY" in
  *'"note":3'[,}]*|*'note\":3'[,}]*) echo "    a copy that changed only data left undo point ${COPY_UNDO}, and undoing it put note 3 back" ;;
  *) mcp_failure "the copy's destination does not hold note 3 after the undo: ${NOTE_BODY}" ;;
esac
mcp_call 2388 server_target '{"op":"delete","name":"smoke-nbt"}' > /dev/null

echo "==> Space checks: a sealed room with a door, then a hole in its wall"
EX=$((SPAWN_X + 90)); EY=$((UNDO_Y + 50)); EZ=$((SPAWN_Z + 90))
ROOM_BODY="$(mcp_call 680 server_apply_ops "{\"ops\":[\"fill ${EX} ${EY} ${EZ} $((EX + 8)) $((EY + 6)) $((EZ + 8)) minecraft:air\",\"fill ${EX} ${EY} ${EZ} $((EX + 8)) ${EY} $((EZ + 8)) minecraft:stone\",\"fill $((EX + 2)) $((EY + 1)) $((EZ + 2)) $((EX + 6)) $((EY + 4)) $((EZ + 6)) minecraft:stonebrick 0 hollow\",\"setblock $((EX + 4)) $((EY + 2)) $((EZ + 2)) minecraft:wooden_door facing=south,half=lower\",\"setblock $((EX + 4)) $((EY + 3)) $((EZ + 2)) minecraft:wooden_door half=upper\"]}")" \
  || mcp_failure "could not build the room: ${ROOM_BODY}"
SEED="[$((EX + 4)),$((EY + 2)),$((EZ + 4))]"
ENC_BOX="[$((EX - 1)),$((EY - 1)),$((EZ - 1)),$((EX + 9)),$((EY + 7)),$((EZ + 9))]"
ENC_BODY="$(mcp_call 681 server_check_enclosure "{\"box\":${ENC_BOX},\"seeds\":[${SEED}]}")" || mcp_failure "server_check_enclosure failed: ${ENC_BODY}"
case "$ENC_BODY" in
  *'"interiorCells":18,"leakCells":0'*) echo "    sealed: 18 interior cells, no leaks (the closed door is a designed opening)" ;;
  *) mcp_failure "the sealed room did not check sealed: ${ENC_BODY}" ;;
esac
WALK_BODY="$(mcp_call 682 server_check_walk "{\"box\":[${EX},${EY},${EZ},$((EX + 8)),$((EY + 6)),$((EZ + 8))],\"seeds\":[{\"name\":\"inside\",\"at\":${SEED}}]}")" \
  || mcp_failure "server_check_walk failed: ${WALK_BODY}"
case "$WALK_BODY" in
  *'"doorsOpen":{"reached":66'*'"doorsClosed":{"reached":9'*) echo "    walk: 9 cells with the door shut, 66 with it open (inside, the doorway, the deck)" ;;
  *) mcp_failure "the walk did not reach what it should: ${WALK_BODY}" ;;
esac
mcp_call 683 server_set_block "{\"x\":$((EX + 6)),\"y\":$((EY + 2)),\"z\":$((EZ + 4)),\"block\":\"minecraft:air\"}" > /dev/null
ENC_BODY="$(mcp_call 684 server_check_enclosure "{\"box\":${ENC_BOX},\"seeds\":[${SEED}]}")" || mcp_failure "server_check_enclosure failed: ${ENC_BODY}"
case "$ENC_BODY" in
  *'"leakCells":0'*) mcp_failure "a hole in the wall was not found: ${ENC_BODY}" ;;
  *'"leakClusters":'*'"clusters":[{"count":'*) echo "    a missing wall block is found as a leak cluster" ;;
  *) mcp_failure "the leak was not reported as a cluster: ${ENC_BODY}" ;;
esac

echo "==> Walking through a block that collides only along an edge (#186): a ladder is not a wall"
# A corridor one cell wide, three long, with a ladder on its wall in the middle cell. The ladder's
# collision box is a thin slab against the wall, so the cell is walked through and the far end reached.
WX=$((SPAWN_X + 60)); WY=$((UNDO_Y + 70)); WZ=$((SPAWN_Z + 60))
mcp_call 6850 server_apply_ops "{\"load\":true,\"ops\":[\"fill $((WX - 1)) ${WY} $((WZ - 1)) $((WX + 3)) $((WY + 3)) $((WZ + 1)) minecraft:stone\",\"fill ${WX} $((WY + 1)) ${WZ} $((WX + 2)) $((WY + 2)) ${WZ} minecraft:air\",\"setblock $((WX + 1)) $((WY + 1)) ${WZ} minecraft:ladder facing=south\"]}" > /dev/null \
  || mcp_failure "could not build the corridor"
EDGE_BODY="$(mcp_call 6851 server_check_walk "{\"load\":true,\"box\":[$((WX - 1)),${WY},$((WZ - 1)),$((WX + 3)),$((WY + 3)),$((WZ + 1))],\"seeds\":[[${WX},$((WY + 1)),${WZ}]],\"probes\":[{\"name\":\"far end\",\"at\":[$((WX + 2)),$((WY + 1)),${WZ}]}],\"doors\":\"open\",\"minCluster\":1}")" \
  || mcp_failure "server_check_walk failed: ${EDGE_BODY}"
case "$EDGE_BODY" in
  *'"isError":true'*) mcp_failure "the corridor walk was refused: ${EDGE_BODY}" ;;
  *'"reached":3'*) echo "    all three cells are reached, the ladder's among them" ;;
  *) mcp_failure "the walk did not pass the ladder's cell: ${EDGE_BODY}" ;;
esac

echo "==> Copying a structure turned a quarter (#191): states, a door, a chest's contents, a linked position"
# A 5 x 3 x 4 box: stairs facing east, a chest facing north with diamonds in it, a door facing south, a
# standing sign, and an end gateway whose exit is the stairs' cell. Turned 90 degrees clockwise, north
# becomes east: each is read back where the turn puts it, facing where the turn points it.
SX=$((SPAWN_X + 60)); SY=$((UNDO_Y + 80)); SZ=$((SPAWN_Z + 60))
DX=${SX}; DY=$((SY + 10)); DZ=${SZ}
mcp_call 6860 server_apply_ops "{\"load\":true,\"ops\":[\"fill ${SX} ${SY} ${SZ} $((SX + 4)) $((DY + 3)) $((SZ + 4)) minecraft:air\",\"fill ${SX} ${SY} ${SZ} $((SX + 4)) ${SY} $((SZ + 3)) minecraft:stone\",\"setblock $((SX + 1)) $((SY + 1)) ${SZ} minecraft:oak_stairs facing=east,half=bottom,shape=straight\",\"setblock $((SX + 2)) $((SY + 1)) ${SZ} minecraft:chest facing=north replace {Items:[{Slot:0b,id:\\\"minecraft:diamond\\\",Count:3b,Damage:0s}]}\",\"setblock $((SX + 3)) $((SY + 1)) $((SZ + 1)) minecraft:wooden_door facing=south,half=lower\",\"setblock $((SX + 3)) $((SY + 2)) $((SZ + 1)) minecraft:wooden_door half=upper\",\"setblock ${SX} $((SY + 1)) $((SZ + 3)) minecraft:standing_sign rotation=0\",\"setblock $((SX + 4)) $((SY + 1)) $((SZ + 3)) minecraft:end_gateway 0 replace {ExactTeleport:1b,ExitPortal:{X:$((SX + 1)),Y:$((SY + 1)),Z:${SZ}}}\"]}" > /dev/null \
  || mcp_failure "could not build the structure to copy"
COPY_ARGS="\"x\":${SX},\"y\":${SY},\"z\":${SZ},\"toX\":$((SX + 4)),\"toY\":$((SY + 2)),\"toZ\":$((SZ + 3)),\"to\":[${DX},${DY},${DZ}],\"rotate\":90,\"load\":true"
COPY_DRY="$(mcp_call 6861 server_copy_structure "{${COPY_ARGS},\"dryRun\":true}")" || mcp_failure "server_copy_structure dry run failed: ${COPY_DRY}"
COPY_BODY="$(mcp_call 6862 server_copy_structure "{${COPY_ARGS}}")" || mcp_failure "server_copy_structure failed: ${COPY_BODY}"
read_block() {
  mcp_call "$1" server_get_block "{\"x\":$2,\"y\":$3,\"z\":$4,\"nbt\":true}"
}
printf '%s\n%s\n%s\n%s\n%s\n%s\n%s\n%s\n' "$COPY_DRY" "$COPY_BODY" \
  "$(read_block 6863 $((DX + 3)) $((DY + 1)) $((DZ + 1)))" \
  "$(read_block 6864 $((DX + 3)) $((DY + 1)) $((DZ + 2)))" \
  "$(read_block 6865 $((DX + 2)) $((DY + 1)) $((DZ + 3)))" \
  "$(read_block 6866 $((DX + 2)) $((DY + 2)) $((DZ + 3)))" \
  "$(read_block 6867 ${DX} $((DY + 1)) ${DZ})" \
  "$(read_block 6868 ${DX} $((DY + 1)) $((DZ + 4)))" \
  | "$PYTHON_BIN" -c '
import json, sys
dx, dy, dz = (int(v) for v in sys.argv[1:4])
rows = [json.loads(line)["result"] for line in sys.stdin if line.strip()]
for row in rows:
    assert not row.get("isError"), row
dry, copy, stairs, chest, door, door_top, sign, gateway = (row["structuredContent"] for row in rows)
assert dry["dryRun"] and dry["wouldWrite"] > 0 and "undoPoint" not in dry, dry
assert copy["rotate"] == 90 and copy["cells"] == 60, copy
# The door is written whole from its lower half, so its upper half is counted as done by its partner.
assert copy["written"] + copy.get("byPartner", 0) == dry["wouldWrite"], (copy, dry["wouldWrite"])
assert copy["destination"]["to"] == {"x": dx + 3, "y": dy + 2, "z": dz + 4}, copy["destination"]
assert copy["refused"] == 0 and "unturned" not in copy and copy.get("undoPoint"), copy
# The chest and the gateway take the data copied to them; a blank sign already holds the same as its source.
assert copy["nbt"]["tileEntities"] == 3 and copy["nbt"]["applied"] >= 2, copy["nbt"]
assert copy["nbt"]["applied"] + copy["nbt"]["unchanged"] == 3, copy["nbt"]
assert copy["nbt"]["moved"] == {"X/Y/Z": 1}, copy["nbt"]
assert stairs["block"] == "minecraft:oak_stairs" and stairs["state"]["facing"] == "south", stairs
assert chest["block"] == "minecraft:chest" and chest["state"]["facing"] == "east", chest
items = json.dumps(chest["blockEntity"])
assert "minecraft:diamond" in items, chest
assert door["block"] == "minecraft:wooden_door" and door["state"]["facing"] == "west" and door["state"]["half"] == "lower", door
assert door_top["block"] == "minecraft:wooden_door" and door_top["state"]["half"] == "upper", door_top
assert sign["block"] == "minecraft:standing_sign" and sign["state"]["rotation"] == "4", sign
exit_portal = json.dumps(gateway["blockEntity"]).replace(" ", "")
assert gateway["block"] == "minecraft:end_gateway", gateway
for part in ("X:%d" % (dx + 3), "Y:%d" % (dy + 1), "Z:%d" % (dz + 1)):
    assert part in exit_portal.replace("\"", ""), (part, exit_portal)
' "$DX" "$DY" "$DZ" || mcp_failure "the turned copy is not what the turn makes of the source: ${COPY_BODY}"
echo "    stairs, chest, door and sign face a quarter turn on; the chest kept its diamonds; the gateway's exit moved with the stairs"
OCCUPIED_BODY="$(mcp_call 6869 server_copy_structure "{${COPY_ARGS},\"rotate\":180,\"expect\":\"air\"}")" || mcp_failure "server_copy_structure with expect failed outright: ${OCCUPIED_BODY}"
case "$OCCUPIED_BODY" in
  *'"isError":true'*'"occupied":{"cells":'*) echo "    expect 'air' refuses a destination the first copy now stands in" ;;
  *) mcp_failure "expect 'air' did not refuse an occupied destination: ${OCCUPIED_BODY}" ;;
esac

echo "==> Chunks resent to a player (#187), and a command's echo kept to its caller (#196)"
REFRESH_BODY="$(mcp_call 6870 server_refresh_chunks "{\"player\":\"Nobody\",\"x\":${SPAWN_X},\"z\":${SPAWN_Z}}")" || mcp_failure "server_refresh_chunks failed outright: ${REFRESH_BODY}"
case "$REFRESH_BODY" in
  *"No player named 'Nobody'"*'"isError":true'*) echo "    a player who is not on the server is a tool error naming them" ;;
  *) mcp_failure "server_refresh_chunks did not refuse a player who is not connected: ${REFRESH_BODY}" ;;
esac
CAMERA_BODY="$(mcp_call 6873 server_camera_chunks "{\"player\":\"Nobody\",\"x\":${SPAWN_X},\"z\":${SPAWN_Z},\"load\":true}")" || mcp_failure "server_camera_chunks failed outright: ${CAMERA_BODY}"
case "$CAMERA_BODY" in
  *"No player named 'Nobody'"*'"isError":true'*) echo "    a remote camera's stream for a player who is not on the server is a tool error naming them (#244)" ;;
  *) mcp_failure "server_camera_chunks did not refuse a player who is not connected: ${CAMERA_BODY}" ;;
esac
DROP_BODY="$(mcp_call 6874 server_camera_chunks '{"op":"drop","player":"Nobody","chunkList":[0,0,1,1]}')" || mcp_failure "server_camera_chunks drop failed outright: ${DROP_BODY}"
case "$DROP_BODY" in
  *'"dropped":0'*) echo "    dropping a remote camera's chunks for a player who has gone does nothing, and says so" ;;
  *) mcp_failure "server_camera_chunks drop for a player who is not connected did not report nothing dropped: ${DROP_BODY}" ;;
esac
QUIET_BODY="$(mcp_call 6871 server_run_command '{"command":"time set 6000"}')" || mcp_failure "server_run_command failed: ${QUIET_BODY}"
case "$QUIET_BODY" in
  *'"succeeded":true'*'Set the time to 6000'*) echo "    a command's success message still comes back in its output" ;;
  *) mcp_failure "the command's own output was lost: ${QUIET_BODY}" ;;
esac

echo "==> Components: a door pair with its header, and railings that face the drop"
CX=$((SPAWN_X + 110)); CY=$((UNDO_Y + 50)); CZ=$((SPAWN_Z + 110))
mcp_call 690 server_target '{"op":"delete","name":"smoke-doors"}' > /dev/null
mcp_call 691 server_apply_ops "{\"ops\":[\"fill ${CX} ${CY} ${CZ} $((CX + 5)) $((CY + 4)) $((CZ + 2)) minecraft:air\",\"fill ${CX} ${CY} $((CZ + 1)) $((CX + 5)) ${CY} $((CZ + 1)) minecraft:stone\",\"fill ${CX} $((CY + 1)) $((CZ + 1)) $((CX + 5)) $((CY + 3)) $((CZ + 1)) minecraft:brick_block\",\"fill $((CX + 2)) $((CY + 1)) $((CZ + 1)) $((CX + 3)) $((CY + 3)) $((CZ + 1)) minecraft:air\"]}" > /dev/null \
  || mcp_failure "could not build the wall"
DOOR_BODY="$(mcp_call 692 server_place_doors "{\"openings\":[{\"x\":$((CX + 2)),\"y\":$((CY + 1)),\"z\":$((CZ + 1)),\"block\":\"minecraft:wooden_door\",\"facing\":\"S\",\"width\":2,\"header\":\"auto\"}],\"saveTarget\":\"smoke-doors\"}")" \
  || mcp_failure "server_place_doors failed: ${DOOR_BODY}"
case "$DOOR_BODY" in
  *'"pairs":1,"singles":0,"headers":2'*'"refused":0'*) echo "    a pair and the brick header over a 3-high opening" ;;
  *) mcp_failure "the door pair was not placed: ${DOOR_BODY}" ;;
esac
DVER_BODY="$(mcp_call 693 server_verify '{"target":"smoke-doors"}')" || mcp_failure "verify failed: ${DVER_BODY}"
case "$DVER_BODY" in
  *'"matching":6,"differ":0'*) echo "    and the halves and hinges hold in the world (verify: 0 differ)" ;;
  *) mcp_failure "the doors did not verify: ${DVER_BODY}" ;;
esac
mcp_call 694 server_target '{"op":"delete","name":"smoke-doors"}' > /dev/null
RX=$((CX + 10)); RY=$((CY + 2)); RZ=${CZ}
mcp_call 695 server_apply_ops "{\"ops\":[\"fill ${RX} $((RY - 4)) ${RZ} $((RX + 4)) $((RY + 2)) $((RZ + 4)) minecraft:air\",\"fill ${RX} ${RY} ${RZ} $((RX + 4)) ${RY} $((RZ + 4)) minecraft:stone\"]}" > /dev/null
RAIL_BODY="$(mcp_call 696 server_place_railing "{\"style\":\"minecraft:fence\",\"cells\":[[${RX},$((RY + 1)),${RZ}],[$((RX + 1)),$((RY + 1)),${RZ}],[$((RX + 2)),$((RY + 1)),${RZ}],[${RX},$((RY + 1)),$((RZ + 1))],[$((RX + 2)),$((RY + 1)),$((RZ + 2))]],\"dryRun\":true}")" \
  || mcp_failure "server_place_railing failed: ${RAIL_BODY}"
case "$RAIL_BODY" in
  *'"placed":4'*'"byEdges":{"N":2,"W":1,"NW":1}'*'"skipped":1'*) echo "    railings: north edge on the north side, both at the corner, an inner cell skipped" ;;
  *) mcp_failure "the railing edges were wrong: ${RAIL_BODY}" ;;
esac

echo "==> Build programs: a house from a spec, verified, and the same spec as a job"
HX=$((SPAWN_X + 130)); HY=$((UNDO_Y + 50)); HZ=$((SPAWN_Z + 130))
mcp_call 700 server_target '{"op":"delete","name":"smoke-house/*"}' > /dev/null
HOUSE="\"origin\":[${HX},${HY},${HZ}],\"palette\":{\"W\":\"minecraft:brick_block\",\"F\":\"minecraft:planks\",\"G\":\"minecraft:glass\",\"S\":\"minecraft:stone\"},\"parts\":[{\"shell\":[0,0,0,12,9,8],\"wall\":\"W\",\"floor\":\"F\",\"floorsEvery\":4,\"roof\":\"F\"},{\"repeat\":{\"box\":[2,2,0,3,3,0],\"fill\":\"G\"},\"step\":[4,0,0],\"count\":3},{\"mirror\":{\"box\":[1,10,1,1,12,1],\"fill\":\"S\"},\"axis\":\"x\",\"about\":6},{\"plan\":[\"SSSSS\"],\"at\":[4,0,-1]}]"
BUILD_BODY="$(mcp_call 701 server_build "{${HOUSE},\"saveTarget\":\"smoke-house/shell\"}")" || mcp_failure "server_build failed: ${BUILD_BODY}"
case "$BUILD_BODY" in
  *'"isError":true'*) mcp_failure "server_build refused: ${BUILD_BODY}" ;;
  *'"ops":15'*'"written":'*'"target":{"name":"smoke-house/shell"'*) echo "    a house from a 4-part spec: 15 ops, saved as smoke-house/shell" ;;
  *) mcp_failure "the house was not built: ${BUILD_BODY}" ;;
esac
HVER_BODY="$(mcp_call 702 server_verify '{"target":"smoke-house/*"}')" || mcp_failure "verify failed: ${HVER_BODY}"
case "$HVER_BODY" in
  *'"differ":0'*) echo "    and it verifies clean against its own target" ;;
  *) mcp_failure "the house did not verify: ${HVER_BODY}" ;;
esac
BJOB_BODY="$(mcp_call 703 server_job_submit "{\"kind\":\"build\",\"args\":{${HOUSE},\"dryRun\":true}}")" || mcp_failure "a build job failed to start: ${BJOB_BODY}"
BJOB_ID="$(printf '%s' "$BJOB_BODY" | grep -o '"id":"j[0-9a-z]*"' | head -1 | cut -d'"' -f4)"
[ -n "$BJOB_ID" ] || mcp_failure "no build job id: ${BJOB_BODY}"
BJOB_STATE="$(mcp_call 704 server_job_status "{\"id\":\"${BJOB_ID}\",\"wait\":30}")" || mcp_failure "status failed: ${BJOB_STATE}"
case "$BJOB_STATE" in
  *'"state":"done"'*'"wouldWrite":0'*) echo "    as a job it expands, replays, and finds nothing left to write" ;;
  *) mcp_failure "the build job did not finish clean: ${BJOB_STATE}" ;;
esac
# The house is 130 blocks out, past the spawn chunks: load for the break and the plan, or both can
# land on an unloaded chunk depending on how soon the server unloads it.
mcp_call 706 server_set_blocks "{\"mode\":\"list\",\"blocks\":[{\"x\":$((HX + 12)),\"y\":$((HY + 2)),\"z\":$((HZ + 4)),\"block\":\"minecraft:air\"}],\"load\":true}" > /dev/null
PLAN_BODY="$(mcp_call 707 server_plan_view '{"target":"smoke-house/*","diffTarget":"smoke-house/*","max_dimension":256,"load":true}')" \
  || mcp_failure "server_plan_view failed: ${PLAN_BODY}"
case "$PLAN_BODY" in
  *'"type":"image"'*'"differColumns":1'*|*'"differColumns":1'*'"type":"image"'*) echo "    plan view: the house drawn from the server, the one broken column in red" ;;
  *) mcp_failure "the plan view did not show the broken column: $(printf '%s' "$PLAN_BODY" | cut -c1-600)" ;;
esac
mcp_call 705 server_target '{"op":"delete","name":"smoke-house/*"}' > /dev/null

echo "==> Tile entities reloaded in place (#141): a chest keeps its contents"
KX=$((SPAWN_X + 170)); KY=$((UNDO_Y + 50)); KZ=$((SPAWN_Z + 170))
# load: true, as for the read below: 170 blocks out is past the spawn chunks, and placed without it
# the chest only landed while the chunk happened to still be loaded from the step before.
CHEST_PLACED="$(mcp_call 720 server_apply_ops "{\"load\":true,\"ops\":[\"setblock ${KX} ${KY} ${KZ} minecraft:chest 0 {Items:[{Slot:0b,id:\\\"minecraft:diamond\\\",Count:3b}]}\"]}")" \
  || mcp_failure "could not place the chest: ${CHEST_PLACED}"
case "$CHEST_PLACED" in
  *'"unloaded":0'*) ;;
  *) mcp_failure "the chest's chunk was not loaded for the write: ${CHEST_PLACED}" ;;
esac
RELOAD_TE="$(mcp_call 721 server_reload_tile_entities "{\"x\":$((KX - 1)),\"y\":${KY},\"z\":$((KZ - 1)),\"toX\":$((KX + 1)),\"toZ\":$((KZ + 1)),\"load\":true}")" \
  || mcp_failure "server_reload_tile_entities failed: ${RELOAD_TE}"
case "$RELOAD_TE" in
  *'"reloaded":1'*'"minecraft:chest":1'*) ;;
  *) mcp_failure "the chest was not reloaded: ${RELOAD_TE}" ;;
esac
CHEST_TE="$(mcp_call 722 server_get_tile_entities "{\"x\":${KX},\"y\":${KY},\"z\":${KZ},\"load\":true}")" || mcp_failure "reading the chest failed: ${CHEST_TE}"
case "$CHEST_TE" in
  *'minecraft:diamond'*) echo "    the chest went through an unload and load in place, diamonds and all" ;;
  *) mcp_failure "the chest lost its contents: ${CHEST_TE}" ;;
esac

echo "==> A shared player's lease (#144): status, and a refusal for a player not online"
# No player joins this server, so the lease itself is unit-tested (PlayerLeasesTest); this checks the
# tool is served and answers.
LEASE_STATUS="$(mcp_call 723 server_player_lease '{"op":"status","player":"Nobody"}')" \
  || mcp_failure "server_player_lease status failed: ${LEASE_STATUS}"
case "$LEASE_STATUS" in
  *'"leased":false'*) ;;
  *) mcp_failure "an unleased player did not read as unleased: ${LEASE_STATUS}" ;;
esac
LEASE_OFFLINE="$(mcp_call 724 server_player_lease '{"player":"Nobody","purpose":"smoke"}')" \
  || mcp_failure "server_player_lease acquire failed outright: ${LEASE_OFFLINE}"
case "$LEASE_OFFLINE" in
  *'"isError":true'*'is online'* | *'is online'*'"isError":true'*) echo "    status answers, and acquiring a player not online is a tool error" ;;
  *) mcp_failure "leasing a player not online was not refused: ${LEASE_OFFLINE}" ;;
esac

echo "==> A switchback stair core: planned, audited, built"
SX=$((SPAWN_X + 150)); SY=$((UNDO_Y + 60)); SZ=$((SPAWN_Z + 150))
STAIR_BODY="$(mcp_call 710 server_build_stair "{\"box\":[${SX},${SZ},$((SX + 11)),$((SZ + 8))],\"axis\":\"x\",\"width\":3,\"floors\":[${SY},$((SY + 8)),$((SY + 16)),$((SY + 24))],\"doors\":{\"${SY}\":[[$((SX + 2)),$((SZ + 8))]],\"$((SY + 8))\":[[$((SX + 2)),$((SZ + 8))]],\"$((SY + 16))\":[[$((SX + 2)),$((SZ + 8))]],\"$((SY + 24))\":[[$((SX + 2)),$((SZ + 8))]]},\"palette\":{\"floor\":\"minecraft:concrete:8\",\"wall\":\"minecraft:concrete:7\",\"tread\":\"minecraft:stone_brick_stairs\",\"rail\":\"minecraft:glass_pane\",\"sconce\":\"minecraft:torch\"}}")" \
  || mcp_failure "server_build_stair failed: ${STAIR_BODY}"
case "$STAIR_BODY" in
  *'"isError":true'*) mcp_failure "the stair was refused: ${STAIR_BODY}" ;;
  *'"cells":3519'*'"auditFailures":0'*'"refused":0'*) echo "    four floors: 3,519 cells, 6 flights, its own audit clean, every cell written" ;;
  *) mcp_failure "the stair was not built as planned: $(printf '%s' "$STAIR_BODY" | cut -c1-800)" ;;
esac
# Built once, the same stair again wants nothing: its door headers are kept, not cut open (#146).
AGAIN_STAIR="$(mcp_call 713 server_build_stair "{\"box\":[${SX},${SZ},$((SX + 11)),$((SZ + 8))],\"axis\":\"x\",\"width\":3,\"floors\":[${SY},$((SY + 8)),$((SY + 16)),$((SY + 24))],\"doors\":{\"${SY}\":[[$((SX + 2)),$((SZ + 8))]],\"$((SY + 8))\":[[$((SX + 2)),$((SZ + 8))]],\"$((SY + 16))\":[[$((SX + 2)),$((SZ + 8))]],\"$((SY + 24))\":[[$((SX + 2)),$((SZ + 8))]]},\"palette\":{\"floor\":\"minecraft:concrete:8\",\"wall\":\"minecraft:concrete:7\",\"tread\":\"minecraft:stone_brick_stairs\",\"rail\":\"minecraft:glass_pane\",\"sconce\":\"minecraft:torch\"},\"dryRun\":true}")" \
  || mcp_failure "the stair's dry rerun failed: ${AGAIN_STAIR}"
case "$AGAIN_STAIR" in
  *'"wouldWrite":0'*) echo "    a dry rerun of the built stair wants nothing" ;;
  *) mcp_failure "a dry rerun of the built stair wanted writes: $(printf '%s' "$AGAIN_STAIR" | cut -c1-1200)" ;;
esac
DEFAULT_STAIR="$(mcp_call 712 server_build_stair "{\"box\":[$((SX + 20)),${SZ},$((SX + 31)),$((SZ + 8))],\"axis\":\"x\",\"floors\":[${SY},$((SY + 8))],\"doors\":{\"${SY}\":[[$((SX + 22)),$((SZ + 8))]],\"$((SY + 8))\":[[$((SX + 22)),$((SZ + 8))]]},\"dryRun\":true}")" \
  || mcp_failure "server_build_stair with defaults failed: ${DEFAULT_STAIR}"
case "$DEFAULT_STAIR" in
  *'"auditFailures":0'*'"refused":0'*) echo "    with no palette, the defaults this game has (iron bars, torches) pass the audit" ;;
  *) mcp_failure "the default palette did not resolve cleanly: $(printf '%s' "$DEFAULT_STAIR" | cut -c1-800)" ;;
esac
NARROW_BODY="$(mcp_call 711 server_build_stair "{\"box\":[${SX},${SZ},$((SX + 6)),$((SZ + 13))],\"width\":3,\"floors\":[${SY},$((SY + 8))]}")" \
  || mcp_failure "server_build_stair failed: ${NARROW_BODY}"
case "$NARROW_BODY" in
  *'core needs'*'"isError":true'*) echo "    and a core too narrow is refused with the fix" ;;
  *) mcp_failure "a too-narrow core was not refused: ${NARROW_BODY}" ;;
esac

echo "==> Test scripts: power a lamp, wait for it, check, and put the world back"
LX=$((SPAWN_X + 30)); LY=$((UNDO_Y + 12)); LZ=$((SPAWN_Z + 30))
mcp_call 595 server_set_block "{\"x\":${LX},\"y\":${LY},\"z\":${LZ},\"block\":\"minecraft:redstone_lamp\"}" > /dev/null \
  || mcp_failure "placing the lamp failed"
# Single quotes keep the script's own ${...} away from the shell; the coordinates go in after.
SCRIPT='{"vars":{"x":LXV,"y":LYV,"z":LZV},"steps":[{"call":"server_set_block","args":{"x":"${x+1}","y":"${y}","z":"${z}","block":"minecraft:redstone_block"},"restore":true},{"waitUntil":{"call":"server_get_block","args":{"x":"${x}","y":"${y}","z":"${z}"},"until":{"path":"block","equals":"minecraft:lit_redstone_lamp"},"timeout":5,"every":0.1},"save":"lit"},{"check":"${lit.met}","label":"the lamp lit"},{"row":{"lamp":"${x}","lit":"${lit.met}","polls":"${lit.polls}"}}]}'
SCRIPT="${SCRIPT//LXV/$LX}"; SCRIPT="${SCRIPT//LYV/$LY}"; SCRIPT="${SCRIPT//LZV/$LZ}"
TEST_BODY="$(mcp_call 596 server_run_test "$SCRIPT")" || mcp_failure "server_run_test failed: ${TEST_BODY}"
case "$TEST_BODY" in
  *'"passed":true'*"\"table\":{\"columns\":[\"lamp\",\"lit\",\"polls\"],\"rows\":[[${LX},true,"*'"restored":1'*) echo "    the lamp lit, the check passed, one row, one restore" ;;
  *) mcp_failure "the lamp script did not pass and restore: ${TEST_BODY}" ;;
esac
BEHIND_BODY="$(mcp_call 597 server_get_block "{\"x\":$((LX + 1)),\"y\":${LY},\"z\":${LZ}}")" \
  || mcp_failure "reading the restored cell failed: ${BEHIND_BODY}"
case "$BEHIND_BODY" in
  *'redstone_block'*) mcp_failure "the redstone block was left behind: ${BEHIND_BODY}" ;;
  *) echo "    the redstone block is gone again" ;;
esac
BAD_BODY="$(mcp_call 598 server_run_test '{"steps":[{"check":"${true}"},{"call":"server_get_block","args":{"xx":1}}]}')" \
  || mcp_failure "server_run_test with a bad step failed outright: ${BAD_BODY}"
case "$BAD_BODY" in
  *'Nothing was run'*"Unknown argument 'xx'"*'"isError":true'*) echo "    a misspelt argument in step 2 stopped step 1 too" ;;
  *) mcp_failure "a bad step was not refused before running: ${BAD_BODY}" ;;
esac
TJOB_BODY="$(mcp_call 599 server_job_submit '{"kind":"test","label":"smoke test","args":{"steps":[{"check":"${1 + 1 == 2}","label":"arithmetic"}]}}')" \
  || mcp_failure "a test job failed to start: ${TJOB_BODY}"
TJOB_ID="$(printf '%s' "$TJOB_BODY" | grep -o '"id":"j[0-9a-z]*"' | head -1 | cut -d'"' -f4)"
# One call that waits, not a poll a second: it answers when the job's state changes.
TJOB_STATE="$(mcp_call 606 server_job_status "{\"id\":\"${TJOB_ID}\",\"wait\":30}")" || mcp_failure "status failed: ${TJOB_STATE}"
case "$TJOB_STATE" in *'"state":"running"'*|*'"state":"queued"'*)
  TJOB_STATE="$(mcp_call 607 server_job_status "{\"id\":\"${TJOB_ID}\",\"wait\":30}")" || mcp_failure "status failed: ${TJOB_STATE}" ;;
esac
case "$TJOB_STATE" in
  *'"state":"done"'*'"verdict":{"passed":true'*) echo "    a test job's verdict came back from a waiting status call" ;;
  *) mcp_failure "the test job did not give a verdict: ${TJOB_STATE}" ;;
esac
BATCH_SCRIPT='{"steps":[{"call":"server_get_block","args":{"x":BXV,"y":BYV,"z":BZV},"save":"a"},{"call":"server_world_info","args":{},"save":"w"}],"return":["a","w"]}'
BATCH_SCRIPT="${BATCH_SCRIPT//BXV/$LX}"; BATCH_SCRIPT="${BATCH_SCRIPT//BYV/$LY}"; BATCH_SCRIPT="${BATCH_SCRIPT//BZV/$LZ}"
BATCH_BODY="$(mcp_call 608 server_run_test "$BATCH_SCRIPT")" || mcp_failure "a batch of reads failed: ${BATCH_BODY}"
case "$BATCH_BODY" in
  *'"values":{"a":{'*'redstone_lamp'*'"w":{'*) echo "    two reads came back in one call through return" ;;
  *) mcp_failure "return did not hand back the saved reads: ${BATCH_BODY}" ;;
esac
echo "==> A script's leaseToken (#249) reaches steps that take one and leaves the rest alone"
LEASE_SCRIPT='{"leaseToken":"smoke-no-such-lease","steps":[{"call":"server_get_block","args":{"x":BXV,"y":BYV,"z":BZV},"save":"a"}],"return":["a"]}'
LEASE_SCRIPT="${LEASE_SCRIPT//BXV/$LX}"; LEASE_SCRIPT="${LEASE_SCRIPT//BYV/$LY}"; LEASE_SCRIPT="${LEASE_SCRIPT//BZV/$LZ}"
LEASE_RUN="$(mcp_call 7301 server_run_test "$LEASE_SCRIPT")" || mcp_failure "a script with a leaseToken failed outright: ${LEASE_RUN}"
case "$LEASE_RUN" in
  *'Unknown argument'*) mcp_failure "the script's leaseToken was handed to a step that takes none: ${LEASE_RUN}" ;;
  *'"values":{"a":{'*'redstone_lamp'*) echo "    a step with no leaseToken argument ran as it would without one" ;;
  *) mcp_failure "a script with a leaseToken did not run its read: ${LEASE_RUN}" ;;
esac

LEASE_JOB="$(mcp_call 7306 server_job_submit '{"kind":"test","label":"lease token job","args":{"leaseToken":"smoke-no-such-lease","steps":[{"call":"server_world_info","args":{}},{"check":"${1 == 1}","label":"ran"}]}}')" \
  || mcp_failure "a test job with a leaseToken failed to start: ${LEASE_JOB}"
LEASE_JOB_ID="$(printf '%s' "$LEASE_JOB" | grep -o '"id":"j[0-9a-z]*"' | head -1 | cut -d'"' -f4)"
LEASE_JOB_STATE="$(mcp_call 7307 server_job_status "{\"id\":\"${LEASE_JOB_ID}\",\"wait\":30}")" || mcp_failure "status failed: ${LEASE_JOB_STATE}"
case "$LEASE_JOB_STATE" in *'"state":"running"'*|*'"state":"queued"'*)
  LEASE_JOB_STATE="$(mcp_call 7308 server_job_status "{\"id\":\"${LEASE_JOB_ID}\",\"wait\":30}")" || mcp_failure "status failed: ${LEASE_JOB_STATE}" ;;
esac
case "$LEASE_JOB_STATE" in
  *'"state":"done"'*'"verdict":{"passed":true'*) echo "    and a test job takes a leaseToken too" ;;
  *) mcp_failure "a test job with a leaseToken did not pass: ${LEASE_JOB_STATE}" ;;
esac

echo "==> A vanilla world is still 0-255 in y (#248 must not widen it)"
HIGH_WRITE="$(mcp_call 7302 server_set_block "{\"x\":${LX},\"y\":256,\"z\":${LZ},\"block\":\"minecraft:stone\"}")" \
  || mcp_failure "a write at y 256 failed outright: ${HIGH_WRITE}"
case "$HIGH_WRITE" in
  *'"isError":true'*'y must be 0-255'* | *'y must be 0-255'*'"isError":true'*) ;;
  *) mcp_failure "a write at y 256 in a vanilla world was not refused as before: ${HIGH_WRITE}" ;;
esac
LOW_WRITE="$(mcp_call 7303 server_set_block "{\"x\":${LX},\"y\":-1,\"z\":${LZ},\"block\":\"minecraft:stone\"}")" \
  || mcp_failure "a write at y -1 failed outright: ${LOW_WRITE}"
case "$LOW_WRITE" in
  *'"isError":true'*'y must be 0-255'* | *'y must be 0-255'*'"isError":true'*) ;;
  *) mcp_failure "a write at y -1 in a vanilla world was not refused as before: ${LOW_WRITE}" ;;
esac
HIGH_READ="$(mcp_call 7304 server_get_blocks "{\"x\":${LX},\"y\":300,\"z\":${LZ},\"toX\":$((LX + 1)),\"toY\":310,\"toZ\":$((LZ + 1))}")" \
  || mcp_failure "a read above the world failed outright: ${HIGH_READ}"
case "$HIGH_READ" in
  *'wholly outside y 0-255'*) ;;
  *) mcp_failure "a read wholly above a vanilla world was not refused as before: ${HIGH_READ}" ;;
esac
VANILLA_INFO="$(mcp_call 7305 server_world_info '{}')" || mcp_failure "server_world_info failed: ${VANILLA_INFO}"
case "$VANILLA_INFO" in
  *'"cubic"'* | *'"y":"'*) mcp_failure "a vanilla world reported a height of its own: ${VANILLA_INFO}" ;;
  *) echo "    writes at y 256 and -1 and a read above 255 are refused as before, and world info adds nothing" ;;
esac

MORE_SCRIPT='{"vars":{"x":MXV,"y":MYV,"z":MZV},"defs":{"note":[{"set":{"noted":true}}]},"steps":[{"mark":"start"},{"call":"server_run_commands","args":{"commands":["setblock ${x} ${y} ${z} minecraft:diamond_block"]},"restore":[["${x}","${y}","${z}"]]},{"repeat":5,"until":"${repeatIndex >= 2}","steps":[{"call":"server_get_block","args":{"x":"${x}","y":"${y}","z":"${z}"},"append":"reads"}]},{"check":"${len(reads) == 3}","label":"repeat stopped at its until"},{"check":"${reads[0].block == '"'"'minecraft:diamond_block'"'"'}","label":"the command wrote"},{"sleepUntil":1,"since":"start"},{"check":"${since.start >= 1}","label":"slept until a second after the mark"},{"include":"note"},{"check":"${noted}","label":"include ran"}]}'
MORE_SCRIPT="${MORE_SCRIPT//MXV/$((LX + 5))}"; MORE_SCRIPT="${MORE_SCRIPT//MYV/$LY}"; MORE_SCRIPT="${MORE_SCRIPT//MZV/$LZ}"
MORE_BODY="$(mcp_call 603 server_run_test "$MORE_SCRIPT")" || mcp_failure "the second script failed: ${MORE_BODY}"
case "$MORE_BODY" in
  *'"passed":true'*'"checksPassed":4'*'"restored":1'*) echo "    repeat, append, sleepUntil, include, and a /setblock put back by its named cell" ;;
  *) mcp_failure "the second script did not pass: ${MORE_BODY}" ;;
esac
DIAMOND_BODY="$(mcp_call 604 server_get_block "{\"x\":$((LX + 5)),\"y\":${LY},\"z\":${LZ}}")" || mcp_failure "reading the named cell failed"
case "$DIAMOND_BODY" in
  *'diamond_block'*) mcp_failure "the /setblock inside a command was not put back: ${DIAMOND_BODY}" ;;
esac
CANCEL_SCRIPT='{"kind":"test","args":{"steps":[{"call":"server_set_block","args":{"x":CXV,"y":CYV,"z":CZV,"block":"minecraft:gold_block"},"restore":true},{"sleep":60}]}}'
CANCEL_SCRIPT="${CANCEL_SCRIPT//CXV/$((LX + 3))}"; CANCEL_SCRIPT="${CANCEL_SCRIPT//CYV/$LY}"; CANCEL_SCRIPT="${CANCEL_SCRIPT//CZV/$LZ}"
CJOB_BODY="$(mcp_call 600 server_job_submit "$CANCEL_SCRIPT")" || mcp_failure "the cancel test job failed to start: ${CJOB_BODY}"
CJOB_ID="$(printf '%s' "$CJOB_BODY" | grep -o '"id":"j[0-9a-z]*"' | head -1 | cut -d'"' -f4)"
sleep 3
mcp_call 601 server_job_cancel "{\"id\":\"${CJOB_ID}\"}" > /dev/null || mcp_failure "cancelling the test job failed"
for _ in $(seq 1 20); do
  CJOB_STATE="$(mcp_call 61 server_job_status "{\"id\":\"${CJOB_ID}\"}")" || mcp_failure "status failed: ${CJOB_STATE}"
  case "$CJOB_STATE" in *'"state":"running"'*|*'"state":"queued"'*) sleep 1 ;; *) break ;; esac
done
GOLD_BODY="$(mcp_call 602 server_get_block "{\"x\":$((LX + 3)),\"y\":${LY},\"z\":${LZ}}")" || mcp_failure "reading the cancelled job's cell failed"
case "$GOLD_BODY" in
  *'gold_block'*) mcp_failure "a cancelled test left its block behind: ${CJOB_STATE} / ${GOLD_BODY}" ;;
  *) case "$CJOB_STATE" in *'"state":"cancelled"'*'"stopped":"cancelled"'*) ;; *) mcp_failure "the cancelled test job did not end cancelled with its verdict: ${CJOB_STATE}" ;; esac
     echo "    a test cancelled mid-sleep ended cancelled and still put its block back" ;;
esac

echo "==> Surveys (#230, #226): a buried pocket found, a surface job merged into a file, a plan drawn as a job"
VX=$((LX + 40)); VZ=$((LZ + 40)); VTOP=$((LY - 2))
mcp_call 620 server_run_commands "{\"commands\":[\"fill $((VX - 4)) $((LY - 8)) $((VZ - 4)) $((VX + 4)) ${VTOP} $((VZ + 4)) minecraft:stone\",\"fill ${VX} $((LY - 6)) ${VZ} $((VX + 1)) $((LY - 5)) $((VZ + 1)) minecraft:air\"]}" > /dev/null \
  || mcp_failure "building the buried pocket failed"
VOID_BODY="$(mcp_call 621 server_find_voids "{\"x\":$((VX - 4)),\"y\":$((LY - 8)),\"z\":$((VZ - 4)),\"toX\":$((VX + 4)),\"toY\":${VTOP},\"toZ\":$((VZ + 4)),\"fillPlan\":true}")" \
  || mcp_failure "server_find_voids failed: ${VOID_BODY}"
case "$VOID_BODY" in
  *'"bodiesFound":1'*'"cells":8'*'"thinnestCover":3'*'"touchesOpenAir":false'*'"fill":[['*) echo "    a sealed 2 x 2 x 2 pocket three blocks down, with its fill box" ;;
  *) mcp_failure "server_find_voids did not find the pocket: ${VOID_BODY}" ;;
esac
for VKIND in surface plan_view; do
  if [ "$VKIND" = surface ]; then
    VARGS="{\"x\":$((VX - 4)),\"y\":0,\"z\":$((VZ - 4)),\"toX\":$((VX + 4)),\"toY\":255,\"toZ\":$((VZ + 4)),\"ignore\":[\"@vegetation\"]}"
  else
    VARGS="{\"x\":$((VX - 4)),\"z\":$((VZ - 4)),\"toX\":$((VX + 4)),\"toZ\":$((VZ + 4))}"
  fi
  VJOB_BODY="$(mcp_call 622 server_job_submit "{\"kind\":\"${VKIND}\",\"args\":${VARGS}}")" || mcp_failure "a ${VKIND} job failed to start: ${VJOB_BODY}"
  VJOB_ID="$(printf '%s' "$VJOB_BODY" | grep -o '"id":"j[0-9a-z]*"' | head -1 | cut -d'"' -f4)"
  for _ in $(seq 1 6); do
    VJOB_STATE="$(mcp_call 623 server_job_status "{\"id\":\"${VJOB_ID}\",\"wait\":20}")" || mcp_failure "status failed: ${VJOB_STATE}"
    case "$VJOB_STATE" in *'"state":"running"'*|*'"state":"queued"'*) ;; *) break ;; esac
  done
  case "$VJOB_STATE" in
    *'"state":"done"'*'"result":{'*'"path":'*) echo "    a ${VKIND} job finished with its file's path" ;;
    *) mcp_failure "the ${VKIND} job did not finish with a path: ${VJOB_STATE}" ;;
  esac
done

# Light, long NBT values, halves, pace and exports, one session, each on a spot of its own. The light at a
# chunk border needs chunks that exist and are not loaded: the square the pregen job made.
echo "==> light at unloaded borders, dark cells, long values, door halves, paced jobs, export removal"
MCP_PORT="$MCP_PORT" MCP_TOKEN="$TOKEN" MCP_SESSION="$SESSION_ID" "$PYTHON_BIN" -c '
import json, os, sys, time, urllib.request

port, token, session = os.environ["MCP_PORT"], os.environ["MCP_TOKEN"], os.environ["MCP_SESSION"]
lx, ly, lz, gx, gz = (int(v) for v in sys.argv[1:6])
counter = [9000]

def call(name, args):
    counter[0] += 1
    body = json.dumps({"jsonrpc": "2.0", "id": counter[0], "method": "tools/call",
                       "params": {"name": name, "arguments": args}}).encode("utf-8")
    request = urllib.request.Request("http://127.0.0.1:%s/mcp" % port, data=body, headers={
        "Authorization": "Bearer " + token, "Mcp-Session-Id": session,
        "Content-Type": "application/json", "Accept": "application/json"})
    with urllib.request.urlopen(request, timeout=300) as response:
        return json.loads(response.read().decode("utf-8"))["result"]

def ok(result, what):
    assert not result.get("isError"), (what, result)
    return result["structuredContent"]

def lights(cells):
    found = ok(call("server_find_dark", {"positions": cells, "standable": False, "below": 15, "load": True}), "light")
    assert found["cellsChecked"] == len(cells), found
    return {tuple(row[:3]): row[3] for row in found["dark"]["rows"]}

# 1. A lamp on a chunk edge, its neighbours not loaded (#266). First without load: the write says so.
edge = ((gx + 1000) >> 4 << 4) + 15
z = (gz >> 4 << 4) + 8
hold = ok(call("server_keep_loaded", {"x": edge, "z": z, "toX": edge, "toZ": z}), "hold")
lamp = {"x": edge, "y": 200, "z": z, "block": "minecraft:glowstone"}
cut = ok(call("server_set_blocks", {"mode": "list", "blocks": [lamp]}), "lamp")
assert cut["light"]["cutAtUnloaded"] >= 1 and cut["light"]["chunks"] == [[edge >> 4, z >> 4]], cut
beyond = [[edge + 1, 200, z], [edge + 3, 200, z], [edge - 3, 200, z]]
before = lights(beyond)
assert before[(edge + 3, 200, z)] == 0, before
ok(call("server_set_blocks", {"mode": "list", "blocks": [dict(lamp, block="minecraft:air")], "load": True}), "off")
# With load, ten chunks away: the chunks the last write lit linger a minute, where the game lights by itself.
z += 160
lamp["z"] = z
beyond = [[edge + 1, 200, z], [edge + 3, 200, z], [edge - 3, 200, z]]
for _ in range(90):
    if not any(ok(call("server_get_block", {"x": bx, "y": 200, "z": z}), "loaded")["loaded"] for bx in (edge, edge + 1)):
        break
    time.sleep(1)
lit = ok(call("server_set_blocks", {"mode": "list", "blocks": [lamp], "load": True}), "lamp with load")
assert lit["light"]["settled"] >= 1 and "cutAtUnloaded" not in lit["light"], lit
after = lights(beyond)
assert after == {(edge + 1, 200, z): 14, (edge + 3, 200, z): 12, (edge - 3, 200, z): 12}, after
gone = ok(call("server_set_blocks", {"mode": "list", "blocks": [dict(lamp, block="minecraft:air")], "load": True}), "off")
assert set(lights(beyond).values()) == {0}, (gone, lights(beyond))
ok(call("server_release_loaded", {"id": hold["id"]}), "release")

# 2. A sealed corridor 20 long with one torch (#267).
x, y, zz = lx + 60, ly, lz + 60
ok(call("server_set_blocks", {"mode": "fill", "block": "minecraft:stone", "x": x - 1, "y": y - 1, "z": zz - 1,
                              "toX": x + 20, "toY": y + 2, "toZ": zz + 1}), "shell")
ok(call("server_set_blocks", {"mode": "fill", "block": "minecraft:air", "x": x, "y": y, "z": zz,
                              "toX": x + 19, "toY": y + 1, "toZ": zz}), "inside")
ok(call("server_set_blocks", {"mode": "list", "blocks": [
    {"x": x, "y": y, "z": zz, "block": "minecraft:torch", "metadata": 5}]}), "torch")
box = {"x": x - 1, "y": y - 1, "z": zz - 1, "toX": x + 20, "toY": y + 1, "toZ": zz + 1}
dark = ok(call("server_find_dark", box), "dark")
# Light 14 at the torch, one less a cell: 8 at x + 6, and 7 at x + 7 is the first dark cell.
assert dark["cellsChecked"] == 20 and dark["darkCells"] == 13, dark
assert dark["dark"]["rows"][0][:4] == [x + 7, y, zz, 7] and sum(dark["histogram"]) == 20, dark
assert dark["lowest"]["blockLight"] == 0 and "unsettledChunks" not in dark, dark
paged = ok(call("server_find_dark", dict(box, limit=10)), "page one")
rest = ok(call("server_find_dark", dict(box, limit=10, cursor=paged["next"])), "page two")
assert len(paged["dark"]["rows"]) == 10 and len(rest["dark"]["rows"]) == 3 and "next" not in rest, rest

# 3. A value longer than one reply gives whole is named, and read in pages (#268).
text = "".join("%d," % i for i in range(9000))
ok(call("server_set_blocks", {"mode": "list", "blocks": [
    {"x": x, "y": y + 4, "z": zz, "block": "minecraft:chest", "metadata": 2, "nbt": {"CustomName": text}}]}), "chest")
at = [{"x": x, "y": y + 4, "z": zz}]
whole = ok(call("server_get_tile_entities", {"positions": at, "keys": ["CustomName"], "maxChars": 65536}), "read")
entry = whole["tileEntities"][0]
assert entry["truncatedValues"]["CustomName"]["total"] == len(text), str(entry)[-400:]
got, offset = "", 0
while offset is not None:
    page = ok(call("server_get_tile_entities", {"positions": at, "page": {"key": "CustomName", "offset": offset}}),
              "page")["tileEntities"][0]["page"]
    got += page["value"]
    offset = page.get("nextOffset")
assert got == text, (len(got), len(text))

# 4. The halves of a door in two calls keep the hinge, and a half on its own is reported (#271).
door = {"x": x + 4, "y": y + 3, "z": zz, "block": "minecraft:wooden_door"}
# A world kept from an earlier run still has the lower half, and then the upper one is not on its own.
ok(call("server_set_blocks", {"mode": "fill", "block": "minecraft:air", "x": x + 4, "y": y + 3, "z": zz,
                              "toX": x + 4, "toY": y + 4, "toZ": zz}), "no door yet")
lone = ok(call("server_set_blocks", {"mode": "list", "blocks": [dict(door, y=y + 4, metadata=9)]}), "upper")
assert lone["pairs"]["loneSecondHalves"] == 1, lone
ok(call("server_set_blocks", {"mode": "list", "blocks": [dict(door, metadata=1)]}), "lower")
assert ok(call("server_get_block", {"x": x + 4, "y": y + 4, "z": zz}), "hinge")["metadata"] == 9

# 5. A paced job runs, and a pace that cannot be meant is refused (#270).
stones = [{"x": x + i, "y": y + 8, "z": zz, "block": "minecraft:stone"} for i in range(15)]
job = ok(call("server_job_submit", {"kind": "set_blocks", "args": {"mode": "list", "blocks": stones},
                                    "pace": {"minTps": 2, "aloneMinTps": 1, "ignorePlayers": ["Nobody"]}}), "pace")
state = ok(call("server_job_status", {"id": job["id"], "wait": 60}), "status")
if state["state"] in ("queued", "running"):
    state = ok(call("server_job_status", {"id": job["id"], "wait": 60}), "status")
assert state["state"] == "done", state
bad = call("server_job_submit", {"kind": "set_blocks", "args": {"mode": "list", "blocks": stones}, "pace": {"minTps": 20}})
assert bad.get("isError"), bad

# 6. The export made earlier is listed and removed by name (#264); what tick stats and health now add.
names = [row["name"] for row in ok(call("server_list_exports", {"prefix": "smoke-"}), "exports")["exports"]]
assert "smoke-export" in names, names
removed = ok(call("server_remove_export", {"name": "smoke-export"}), "remove")
assert removed["files"] >= 3 and removed["bytes"] > 0, removed
assert call("server_remove_export", {"name": "smoke-export"}).get("isError")
stats = ok(call("server_tick_stats", {}), "stats")
assert "tileEntities" in stats, stats
health = ok(call("game_health", {}), "health")
assert health["mcmcpFiles"]["totalBytes"] > 0, health.get("mcmcpFiles")
print("    a lamp lit across a border it could not reach, 13 dark cells of 20, %d characters in pages" % len(text))
' "$LX" "$LY" "$LZ" "$GX" "$GZ" || mcp_failure "one of the light, long value, door, pace or export checks failed"

echo "==> Emergency stop: an agent can set it, and then nothing writes"
ESTOP_BODY="$(mcp_call 65 server_estop '{"reason":"smoke test"}')" || mcp_failure "server_estop failed: ${ESTOP_BODY}"
STOPPED_BODY="$(mcp_call 66 server_set_block "{\"x\":${BX},\"y\":$((BY + 2)),\"z\":${BZ},\"block\":\"minecraft:stone\"}")" \
  || mcp_failure "server_set_block during the stop failed at the protocol level: ${STOPPED_BODY}"
case "$STOPPED_BODY" in
  *'emergency-stopped'*'"isError":true'*) ;;
  *) mcp_failure "a write ran during an emergency stop: ${STOPPED_BODY}" ;;
esac
STOPPED_LIST="$(mcp_call 67 server_job_list '{}')" || mcp_failure "server_job_list failed: ${STOPPED_LIST}"
case "$STOPPED_LIST" in
  *'"estop":'*) echo "    writes refused, reads still answered" ;;
  *) mcp_failure "server_job_list did not report the stop: ${STOPPED_LIST}" ;;
esac
[ -f "${RUN_DIR}/world/mcmcp-estop.json" ] || mcp_failure "the emergency stop was not saved with the world"

sed -i "s/B:allowWorldEdits=true/${WORLD_EDITS_WERE:-B:allowWorldEdits=false}/" "$CONFIG_FILE"
mcp_call 25 server_run_command '{"command":"mcmcp reload"}' >/dev/null

# ---------------------------------------------------------------------------
# Request journal
#
# On by default on a dedicated server. Every call above should be in it as a start and an end, and
# game_health must say the journal is on, so an empty unfinished list is never a false all-clear.
# ---------------------------------------------------------------------------

# The companion is on by default on a dedicated server, with an empty allowlist. Its channel being
# registered is what lets players' MCMCP find it; nothing here can join as a player, so the live
# check of the companion itself is the local two-JVM run in docs/dev/testing.md.
echo "==> Checking the companion's generated config"
awk '/^companion \{/,/^\}/' "$CONFIG_FILE" | grep -q 'B:enabled=true' \
  || mcp_failure "companion.enabled is not on by default on a dedicated server"
grep -q 'S:allowedPlayers' "$CONFIG_FILE" || mcp_failure "companion.allowedPlayers was not generated"
grep -q 'Netty.*mcmcp:companion\|MCMCP companion mode' "$LOG" \
  || mcp_failure "the server never reported its companion mode at startup"
echo "    companion on, allowlist generated"

JOURNAL_FILE="${RUN_DIR}/mcmcp/journal/server-requests.log"
echo "==> Checking the request journal at ${JOURNAL_FILE}"
if [ ! -s "$JOURNAL_FILE" ]; then
  mcp_failure "no request journal at ${JOURNAL_FILE}; it should be on by default on a dedicated server"
fi
grep -q '"ev":"open"' "$JOURNAL_FILE" || mcp_failure "the journal has no open line"
grep -q '"ev":"start".*"tool":"server_get_block"' "$JOURNAL_FILE" \
  || mcp_failure "the journal has no start line for server_get_block"
grep -q '"ev":"end".*"status":"ok"' "$JOURNAL_FILE" || mcp_failure "the journal has no successful end line"
if grep -q '"blocks":\[' "$JOURNAL_FILE"; then
  mcp_failure "the journal stored a block list whole; arguments must be summarised"
fi
HEALTH_BODY="$(mcp_call 29 game_health '{}')" || mcp_failure "game_health failed: ${HEALTH_BODY}"
case "$HEALTH_BODY" in
  *'previousRun'*'journal'*'enabled'*) echo "    journal is on, and game_health reports the previous run" ;;
  *) mcp_failure "game_health did not report previousRun with the journal enabled: ${HEALTH_BODY}" ;;
esac
# The server's health, read off the server thread so it answers during a stall (#133).
SERVER_HEALTH_BODY="$(mcp_call 1002 game_health '{}')" || mcp_failure "game_health failed: ${SERVER_HEALTH_BODY}"
case "$SERVER_HEALTH_BODY" in
  *'"serverHealth":{"level":"'*'"refusesWrites":'*) echo "    game_health reports the server's health level" ;;
  *) mcp_failure "game_health did not report serverHealth: ${SERVER_HEALTH_BODY}" ;;
esac
awk '/^health \{/,/^\}/' "$CONFIG_FILE" | grep -q 'I:stallDumpSeconds=10' \
  || mcp_failure "health.stallDumpSeconds was not generated with its default"
if grep -q "MCMCP's server watchdog hit an error" "$LOG"; then
  mcp_failure "the server watchdog threw: see ${LOG}"
fi

# ---------------------------------------------------------------------------
# Orchestrator link
# ---------------------------------------------------------------------------

echo "==> Checking the instance identity in ${CONFIG_FILE}"
INSTANCE_ID="$(grep -E '^\s*S:instanceId=' "$CONFIG_FILE" | tail -1 | cut -d= -f2- | tr -d '[:space:]')"
INSTANCE_SECRET="$(grep -E '^\s*S:instanceSecret=' "$CONFIG_FILE" | tail -1 | cut -d= -f2- | tr -d '[:space:]')"
if [ -z "$INSTANCE_ID" ]; then
  mcp_failure "no instanceId in ${CONFIG_FILE} — identity generation did not run"
fi
if [ "${#INSTANCE_SECRET}" != "64" ]; then
  mcp_failure "instanceSecret is ${#INSTANCE_SECRET} characters, expected 64"
fi
echo "    instance ${INSTANCE_ID}"

# The stub writes its verdict when it finishes, which is some way after "Done (" — the link dials
# during server startup but the MCP sequence over it takes a moment. Poll rather than assuming.
echo "==> Waiting for the stub orchestrator's verdict"
link_waited=0
while [ "$link_waited" -lt 120 ]; do
  if [ -s "$LINK_RESULT" ]; then
    break
  fi
  if ! kill -0 "$STUB_PID" 2>/dev/null && [ ! -s "$LINK_RESULT" ]; then
    mcp_failure "the stub orchestrator exited without writing a verdict"
  fi
  sleep 2
  link_waited=$((link_waited + 2))
done

if [ ! -s "$LINK_RESULT" ]; then
  echo "----- MCMCP link log lines -----"
  grep -n 'orchestrator' "$LOG" | tail -20
  mcp_failure "the stub orchestrator never reported (waited ${link_waited}s); the link never connected"
fi

LINK_VERDICT="$(head -1 "$LINK_RESULT")"
echo "    ${LINK_VERDICT}"
sed -n '2,$p' "$LINK_RESULT" | sed 's/^/    /'
case "$LINK_VERDICT" in
  PASS) ;;
  *)
    echo "----- MCMCP link log lines -----"
    grep -n 'orchestrator' "$LOG" | tail -20
    mcp_failure "orchestrator link check failed: ${LINK_VERDICT}"
    ;;
esac

echo "==> DELETE session"
curl -fsS --max-time 5 -X DELETE "http://127.0.0.1:${MCP_PORT}/mcp" \
  -H "Authorization: Bearer ${TOKEN}" \
  -H "Mcp-Session-Id: ${SESSION_ID}" > /dev/null 2>&1 \
  || echo "    (session delete failed; not fatal)"

# ---------------------------------------------------------------------------
# server_stop
#
# The one tool whose success cannot be asserted from its own reply: a stop that answers and then
# does not stop looks exactly like a stop that worked. So this section ends the server for real and
# waits for the JVM to go, which is also what leaves the runner with nothing to clean up.
#
# A fresh session, because the one above has just been deleted.
# ---------------------------------------------------------------------------

echo "==> Re-initializing a session to call server_stop"
STOP_HEADERS="$(mktemp)"
curl -fsS --max-time 10 -D "$STOP_HEADERS" \
  -X POST "http://127.0.0.1:${MCP_PORT}/mcp" \
  -H "Authorization: Bearer ${TOKEN}" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json' \
  -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"mcmcp-smoke-test","version":"1.0"}}}' \
  > /dev/null 2>&1 \
  || mcp_failure "could not re-initialize a session for server_stop"

STOP_SESSION="$(grep -i '^Mcp-Session-Id:' "$STOP_HEADERS" | tail -1 | cut -d: -f2- | tr -d '[:space:]')"
rm -f "$STOP_HEADERS"
if [ -z "$STOP_SESSION" ]; then
  mcp_failure "the re-initialize did not return an Mcp-Session-Id header"
fi

curl -s -o /dev/null --max-time 10 \
  -X POST "http://127.0.0.1:${MCP_PORT}/mcp" \
  -H "Authorization: Bearer ${TOKEN}" \
  -H "Mcp-Session-Id: ${STOP_SESSION}" \
  -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","method":"notifications/initialized"}'

echo "==> tools/call server_stop"
STOP_BODY="$(curl -fsS --max-time 10 \
  -X POST "http://127.0.0.1:${MCP_PORT}/mcp" \
  -H "Authorization: Bearer ${TOKEN}" \
  -H "Mcp-Session-Id: ${STOP_SESSION}" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json' \
  -d '{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"server_stop","arguments":{}}}' 2>&1)" \
  || mcp_failure "server_stop request failed: ${STOP_BODY}"

# The reply has to arrive ahead of the shutdown. A caller that gets a dropped connection instead
# cannot tell a clean stop from a crash, which is the one case where a clear answer matters most.
case "$STOP_BODY" in
  *'"isError":false'*) echo "    server_stop answered before shutting down" ;;
  *) mcp_failure "server_stop did not return a successful result: ${STOP_BODY}" ;;
esac
case "$STOP_BODY" in
  *'"dedicated": true'*|*'"dedicated":true'*) ;;
  *) mcp_failure "server_stop did not report a dedicated server: ${STOP_BODY}" ;;
esac

echo "==> Waiting for the server process to exit"
stop_waited=0
while [ "$stop_waited" -lt 120 ]; do
  if ! pgrep -f 'net.minecraft.server' > /dev/null 2>&1; then
    break
  fi
  sleep 2
  stop_waited=$((stop_waited + 2))
done
if pgrep -f 'net.minecraft.server' > /dev/null 2>&1; then
  mcp_failure "server_stop answered but the server was still running ${stop_waited}s later"
fi
echo "    server exited after ${stop_waited}s"
rm -f "${RUN_DIR}/world/mcmcp-estop.json"

# A clean stop writes the journal's close line; a run without one is what previousRun calls unclean.
# Written as the server stops, which can trail the reply by a moment where pgrep is unavailable.
close_waited=0
while [ "$close_waited" -lt 30 ] && ! tail -1 "$JOURNAL_FILE" | grep -q '"ev":"close"'; do
  sleep 1
  close_waited=$((close_waited + 1))
done
tail -1 "$JOURNAL_FILE" | grep -q '"ev":"close"' \
  || mcp_failure "the journal's last line after a clean stop is not a close line: $(tail -1 "$JOURNAL_FILE")"
echo "    the journal recorded a clean exit"

shutdown_server
rm -f "$LINK_RESULT"
echo "==> PASS: dedicated server started, served a full MCP handshake over HTTP, linked to an orchestrator, and stopped itself on request"
exit 0
