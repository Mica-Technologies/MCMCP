#!/usr/bin/env python3
"""
Drives the orchestrator over stdio, with a real Minecraft instance linked to it.

This is the test that proves the whole idea works. Everything else checks a piece:

  * the mod's unit tests prove framing and handshake against byte arrays
  * the orchestrator's unit tests prove aggregation and routing against fixtures
  * server-smoke-test.sh proves the mod dials out and a stub can answer

None of those prove that a real game's catalogue, arriving over a real socket, comes back out of a
real MCP endpoint as one aggregated tool surface that a client can call through. That is what this
does, and it is the only place the two implementations of the link protocol meet outside a comment
promising they agree.

Usage:
    orchestrator-e2e.py <orchestrator-binary> <state-dir> [link-timeout-seconds]

Exits 0 on success, 1 on failure, printing what it checked either way.
"""

import json
import os
import subprocess
import sys
import time

# Which tools the orchestrator answers itself is READ from the catalogue, never listed here and
# never inferred. See split_tools.
def split_tools(tools):
    """Returns (orchestrator's own, routed to a game).

    Read from each tool's `_meta`, which the orchestrator stamps, rather than inferred. Two guesses
    have already been wrong: a hardcoded list went stale the moment a tool was added, and "a tool
    with no instance argument must be the orchestrator's" is wrong because mcmcp_read_logs takes an
    optional instance to narrow to one game.
    """
    own, routed = set(), []
    for tool in tools:
        answered_by = (tool.get("_meta") or {}).get("mcmcp/answeredBy")
        if answered_by == "orchestrator":
            own.add(tool.get("name"))
        else:
            routed.append(tool)
    return own, routed


class Failure(Exception):
    pass


class Orchestrator:
    """An orchestrator process, spoken to over stdio the way an MCP client does."""

    def __init__(self, binary, state_dir):
        environment = dict(os.environ)
        environment["MCMCP_LOG"] = "info"
        # LINK_PORT lets a local run sit beside an orchestrator app that already holds 25580; the
        # server's orchestrator.orchestratorPort has to name the same port.
        link_port = os.environ.get("LINK_PORT", "25580")
        self.process = subprocess.Popen(
            [binary, "--state-dir", state_dir, "serve", "--link-port", link_port],
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            env=environment,
            bufsize=0,
        )
        self.next_id = 1

    def send(self, message):
        line = (json.dumps(message) + "\n").encode("utf-8")
        self.process.stdin.write(line)
        self.process.stdin.flush()

    def read_message(self, timeout=180.0):
        deadline = time.time() + timeout
        while time.time() < deadline:
            line = self.process.stdout.readline()
            if not line:
                raise Failure("the orchestrator closed stdout")
            text = line.decode("utf-8").strip()
            if not text:
                continue
            return json.loads(text)
        raise Failure("timed out waiting for a message")

    def request(self, method, params=None, timeout=180.0):
        """Sends a request and returns its result, skipping notifications along the way.

        Skipping matters: the orchestrator pushes list_changed and log notifications whenever an
        instance connects, and treating the next frame as the answer would read one of those instead.
        """
        request_id = self.next_id
        self.next_id += 1
        message = {"jsonrpc": "2.0", "id": request_id, "method": method}
        if params is not None:
            message["params"] = params
        self.send(message)

        deadline = time.time() + timeout
        while time.time() < deadline:
            frame = self.read_message(timeout=max(1.0, deadline - time.time()))
            if frame.get("id") != request_id:
                continue
            if "error" in frame:
                raise Failure(f"{method} returned an error: {frame['error']}")
            return frame.get("result", {})
        raise Failure(f"no response to {method}")

    def notify(self, method, params=None):
        message = {"jsonrpc": "2.0", "method": method}
        if params is not None:
            message["params"] = params
        self.send(message)

    def stop(self):
        try:
            self.process.stdin.close()
        except Exception:
            pass
        try:
            self.process.wait(timeout=10)
        except Exception:
            self.process.kill()

    def stderr_tail(self, lines=25):
        try:
            self.process.stderr.flush()
        except Exception:
            pass
        try:
            data = self.process.stderr.read1(65536).decode("utf-8", "replace")
        except Exception:
            return "(no stderr captured)"
        return "\n".join(data.splitlines()[-lines:])


def wait_for_an_instance(orchestrator, timeout):
    """Polls mcmcp_instances until a game shows up.

    Polling rather than assuming: the mod retries its link on a backoff that grows to thirty
    seconds, so a game started before the orchestrator can take that long to appear. That is correct
    behaviour, and a test that did not allow for it would fail on timing rather than on substance.

    Waits for `ready`, not just `connected`: an instance is listed the moment its link is up, before
    the orchestrator has read its catalogue, and a tools/list in that window lacks the game's tools.
    That race failed this test once with nothing wrong in either half.
    """
    deadline = time.time() + timeout
    linked = []
    while time.time() < deadline:
        result = orchestrator.request("tools/call", {"name": "mcmcp_instances", "arguments": {}})
        structured = result.get("structuredContent") or {}
        linked = structured.get("connected") or []
        if any(entry.get("ready", True) for entry in linked):
            return [entry for entry in linked if entry.get("ready", True)]
        time.sleep(3)
    if linked:
        raise Failure(f"an instance linked but its catalogue never became ready within {timeout}s: "
                      f"{linked}")
    raise Failure(f"no instance linked within {timeout}s")


def check(orchestrator, link_timeout):
    checked = []

    initialize = orchestrator.request(
        "initialize",
        {
            "protocolVersion": "2025-06-18",
            "capabilities": {},
            "clientInfo": {"name": "mcmcp-e2e", "version": "1.0"},
        },
    )
    if initialize.get("protocolVersion") != "2025-06-18":
        raise Failure(f"initialize did not negotiate 2025-06-18: {initialize}")
    if initialize.get("serverInfo", {}).get("name") != "mcmcp-orchestrator":
        raise Failure(f"initialize did not identify the orchestrator: {initialize}")
    checked.append("initialize negotiated 2025-06-18")

    orchestrator.notify("notifications/initialized")

    connected = wait_for_an_instance(orchestrator, link_timeout)
    instance_id = connected[0]["instance"]
    checked.append(f"instance {instance_id} linked ({connected[0].get('side')})")

    # ---- the aggregated tool surface ----
    tools = orchestrator.request("tools/list").get("tools", [])
    names = {tool.get("name") for tool in tools}
    own, routed = split_tools(tools)

    if "mcmcp_instances" not in own:
        raise Failure(f"the orchestrator's roster tool is missing or was routed: {sorted(own)}")
    if "mcmcp_endpoint_info" not in names:
        raise Failure("the game's tools did not reach the aggregated catalogue")

    # The instance argument is the whole addressing model, so every routed tool must offer it. It
    # names no game (#139): an enum of ids rewrote every schema whenever a game was approved, so
    # the tool list must not mention the instance it was built from.
    for tool in routed:
        instance = tool["inputSchema"]["properties"].get("instance")
        if instance is None or instance.get("type") != "string":
            raise Failure(f"tool {tool['name']} has no instance argument")
        if "enum" in instance or instance_id in json.dumps(tool):
            raise Failure(f"tool {tool['name']}'s schema names a game: {instance}")
    checked.append(
        f"{len(tools)} tools aggregated: {len(routed)} routed and addressable, "
        f"{len(own)} answered by the orchestrator"
    )

    # ---- a real call, routed ----
    result = orchestrator.request(
        "tools/call", {"name": "mcmcp_endpoint_info", "arguments": {"instance": instance_id}}
    )
    if result.get("isError"):
        raise Failure(f"mcmcp_endpoint_info failed: {result}")

    # Every result must say which instance produced it. This is what protects a model from a human
    # moving focus underneath it, so it is not an optional nicety.
    meta = (result.get("_meta") or {}).get("mcmcp/instance") or {}
    if meta.get("id") != instance_id:
        raise Failure(f"the result did not carry its instance in _meta: {result.get('_meta')}")
    banner = (result.get("content") or [{}])[0].get("text", "")
    if instance_id not in banner:
        raise Failure(f"the result text did not name its instance: {banner!r}")

    # And the id the tool itself reports must agree with the one the handshake established.
    reported = ((result.get("structuredContent") or {}).get("instance"))
    if reported != instance_id:
        raise Failure(f"the tool reported instance {reported!r}, the route used {instance_id!r}")
    checked.append("a routed call came back stamped with its instance, three ways")

    # ---- addressing failures are tool errors, not protocol errors ----
    missing = orchestrator.request(
        "tools/call", {"name": "mcmcp_endpoint_info", "arguments": {"instance": "no-such-instance"}}
    )
    if not missing.get("isError"):
        raise Failure("naming an unknown instance should have been a tool error")
    text = (missing.get("content") or [{}])[0].get("text", "")
    if "no-such-instance" not in text:
        raise Failure(f"the error did not name what was asked for: {text!r}")
    checked.append("an unknown instance came back as a readable tool error")

    # ---- focus ----
    focus = orchestrator.request("tools/call", {"name": "mcmcp_focus", "arguments": {}})
    if (focus.get("structuredContent") or {}).get("focused") != instance_id:
        raise Failure(f"the only connected instance should be focused: {focus}")

    unaimed = orchestrator.request("tools/call", {"name": "mcmcp_endpoint_info", "arguments": {}})
    if unaimed.get("isError"):
        raise Failure(f"a call with no instance should follow focus: {unaimed}")
    checked.append("focus resolved an unaimed call")

    # ---- resources are namespaced per instance ----
    resources = orchestrator.request("resources/list").get("resources", [])
    if resources:
        uri = resources[0]["uri"]
        if f"//{instance_id}/" not in uri:
            raise Failure(f"resource URI {uri} does not name its instance")
        read = orchestrator.request("resources/read", {"uri": uri})
        if not read.get("contents"):
            raise Failure(f"reading {uri} returned nothing")
        if read["contents"][0].get("uri") != uri:
            raise Failure("a resource read came back with a URI the client did not ask for")
        checked.append(f"{len(resources)} resources namespaced, and one read back")

    # ---- a task list reaches the game it names ----
    # The orchestrator sends the game an `activity` control frame, which LinkProtocol.java and
    # protocol.rs must agree on. This is the one place that is proved: the game reports what it was
    # told through /mcmcp link.
    created = orchestrator.request("tools/call", {"name": "mcmcp_tasks", "arguments": {
        "op": "create", "title": "E2E job", "tasks": ["prove the activity frame"],
        "instances": [instance_id]}})
    if created.get("isError"):
        raise Failure(f"creating a task list failed: {created}")
    orchestrator.request("tools/call", {"name": "mcmcp_tasks", "arguments": {
        "op": "update", "list": "e2e-job", "updates": [{"task": "1", "status": "doing"}]}})
    deadline = time.time() + 15
    said = ""
    while time.time() < deadline:
        link = orchestrator.request("tools/call", {"name": "server_run_command", "arguments": {
            "command": "mcmcp link", "instance": instance_id}})
        said = " ".join(item.get("text", "") for item in link.get("content", []))
        if "prove the activity frame" in said and "doing" in said:
            break
        time.sleep(0.5)
    else:
        raise Failure(f"the game never reported the task it was sent; /mcmcp link said: {said!r}")
    checked.append("a task list reached the game it names, over the link's activity frame")

    # ---- region files, out and back in (#260) ----
    # Guarded: it runs once the game offers the region tools. A job is a pipeline, so the run ends
    # when its status stops; the files cross the link in pieces both ways.
    region_tools = {"server_export_regions", "server_import_regions", "game_put_file", "game_fetch_file"}
    if region_tools <= names:
        checked.extend(check_region_round_trip(orchestrator, instance_id))
    else:
        checked.append(f"region round trip skipped: the game lacks {sorted(region_tools - names)}")

    return checked


def region_job(orchestrator, arguments, what):
    """Starts a region job, waits for it to stop, and returns its final status."""
    started = orchestrator.request("tools/call", {"name": "mcmcp_regions", "arguments": arguments})
    if started.get("isError"):
        raise Failure(f"{what} was not started: {started}")
    job = started["structuredContent"]["id"]
    deadline = time.time() + 600
    while time.time() < deadline:
        status = orchestrator.request(
            "tools/call",
            {"name": "mcmcp_regions", "arguments": {"op": "status", "id": job, "wait": 60}},
            timeout=180.0,
        )
        state = (status.get("structuredContent") or {}).get("state")
        if state not in ("queued", "running"):
            if state != "done":
                raise Failure(f"{what} ended {state}: {status}")
            return status["structuredContent"]
    raise Failure(f"{what} did not finish within 600 s")


SERVER_CONFIG = os.path.join("run", "server", "config", "mcmcp.cfg")


def tool(orchestrator, instance_id, name, arguments, what):
    arguments = dict(arguments, instance=instance_id)
    result = orchestrator.request("tools/call", {"name": name, "arguments": arguments})
    if result.get("isError"):
        raise Failure(f"{what} was refused: {result}")
    return result


def allow_world_edits(orchestrator, instance_id):
    """Turns permissions.allowWorldEdits on for the applied import, as the smoke test does for its
    writes: a server's own config has it off, which is what a fresh CI server starts with. Returns
    the config text to put back, or None where it was on already."""
    with open(SERVER_CONFIG, "rb") as handle:
        before = handle.read()
    off = b"B:allowWorldEdits=false"
    if off not in before:
        return None
    with open(SERVER_CONFIG, "wb") as handle:
        handle.write(before.replace(off, b"B:allowWorldEdits=true"))
    # A cold runner's first ticks can leave the server paused, and a paused server refuses the reload.
    deadline = time.time() + 90
    while time.time() < deadline:
        health = tool(orchestrator, instance_id, "game_health", {}, "game_health")
        if '"refusesWrites":false' in json.dumps(health, separators=(",", ":")).replace("\\", ""):
            break
        time.sleep(1)
    tool(orchestrator, instance_id, "server_run_command", {"command": "mcmcp reload"}, "the config reload")
    return before


def check_region_round_trip(orchestrator, instance_id):
    config_before = allow_world_edits(orchestrator, instance_id)
    try:
        return region_round_trip(orchestrator, instance_id)
    finally:
        if config_before is not None:
            with open(SERVER_CONFIG, "wb") as handle:
                handle.write(config_before)


def region_round_trip(orchestrator, instance_id):
    import tempfile

    checked = []
    out = tempfile.mkdtemp(prefix="mcmcp-e2e-regions-")
    exported = region_job(orchestrator, {
        "op": "export", "instance": instance_id, "regions": [[0, 0]], "load": True, "saveTo": out,
    }, "the export")
    region = os.path.join(out, "region", "r.0.0.mca")
    for path in (region, os.path.join(out, "registry.json"), os.path.join(out, "manifest.json")):
        if not os.path.isfile(path):
            raise Failure(f"the export left no {path}: {exported}")
    checked.append(f"region 0,0 exported here: {exported.get('line')}")

    # The same chunks back in, as a dry run: nothing is unknown and nothing has changed.
    dry = region_job(orchestrator, {
        "op": "import", "instance": instance_id, "dir": os.path.join(out, "region"),
    }, "the dry-run import")
    chunks = (dry.get("totals") or {}).get("chunks") or {}
    if not chunks:
        raise Failure(f"the dry run reported no chunk counts: {dry}")
    checked.append(f"the export imported back as a dry run: {chunks}")

    applied = region_job(orchestrator, {
        "op": "import", "instance": instance_id, "dir": os.path.join(out, "region"),
        "dryRun": False, "nearPlayers": "replace", "giveUpMinutes": 1,
    }, "the applied import")
    verify = (applied.get("totals") or {}).get("verify") or {}
    if verify.get("mismatched", 0) != 0:
        raise Failure(f"the applied import's read-back found mismatches: {applied}")
    checked.append(f"and applied: {(applied.get('totals') or {}).get('chunks')}")
    import shutil
    shutil.rmtree(out, ignore_errors=True)
    return checked


def main():
    if len(sys.argv) < 3:
        sys.stderr.write("usage: orchestrator-e2e.py <orchestrator-binary> <state-dir> [timeout]\n")
        return 2

    binary = sys.argv[1]
    state_dir = sys.argv[2]
    link_timeout = float(sys.argv[3]) if len(sys.argv) > 3 else 120.0

    orchestrator = Orchestrator(binary, state_dir)
    try:
        checked = check(orchestrator, link_timeout)
    except Failure as failure:
        print(f"==> FAIL: {failure}")
        print("----- orchestrator stderr -----")
        print(orchestrator.stderr_tail())
        orchestrator.stop()
        return 1
    except Exception as error:  # noqa: BLE001
        print(f"==> FAIL: unexpected error: {error}")
        print("----- orchestrator stderr -----")
        print(orchestrator.stderr_tail())
        orchestrator.stop()
        return 1

    for line in checked:
        print(f"    {line}")
    orchestrator.stop()
    print("==> PASS: a real game was driven through the orchestrator's MCP endpoint")
    return 0


if __name__ == "__main__":
    sys.exit(main())
