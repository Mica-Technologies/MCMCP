/*
 * The whole UI.
 *
 * No framework and no build step: this is a roster, a log and two kinds of prompt, and a bundler
 * would cost a second toolchain in the release pipeline for state management there is not enough
 * state to need. `withGlobalTauri` puts the API on `window.__TAURI__`, so there is no package to
 * install either.
 *
 * The refresh model is deliberately dumb: the backend emits one "something changed" event and this
 * re-reads what is on screen. Keeping a client-side model in step with a server-side one is where
 * bugs live, and this is a panel somebody uses to decide whether to let a model reshape their world
 * — being obviously correct beats being clever.
 */

const invoke = window.__TAURI__.core.invoke;
const listen = window.__TAURI__.event.listen;

/* Only the log filters hold state, because they are the one thing a refresh must not clobber. */
const filters = { text: "", instance: "", actor: "", level: "" };
let activePanel = "instances";

/* The latest activity snapshot, pushed by the backend on every change (at most ten a second). The
 * one place this file keeps a model of server state, and only because progress moves too fast to
 * re-read everything for: cards and the detail view paint from it without touching the rest. */
let activity = { running: [], recent: [], jobs: [], estops: {} };
/* The endpoint the detail view is showing, and the roster as last read, for its header. */
let detailInstance = null;
let lastInstances = [];

const $ = (id) => document.getElementById(id);

function escapeHtml(value) {
  return String(value ?? "").replace(/[&<>"']/g, (character) => ({
    "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;",
  })[character]);
}

function toast(message) {
  const existing = document.querySelector(".toast");
  if (existing) existing.remove();
  const element = document.createElement("div");
  element.className = "toast";
  element.textContent = message;
  document.body.appendChild(element);
  setTimeout(() => element.remove(), 2600);
}

/* Errors from a command are shown, never swallowed. A revoke that quietly failed would leave
 * somebody believing they had disconnected a game that is still being driven. */
async function call(command, args) {
  try {
    return await invoke(command, args);
  } catch (error) {
    toast(String(error));
    throw error;
  }
}

/* A colour per game, from its id: stable across restarts, shared by both endpoints of one
 * singleplayer world, and different enough between games to tell three cards apart at a glance. */
function colourFor(game) {
  let hash = 0;
  for (const character of String(game ?? "")) hash = (hash * 31 + character.codePointAt(0)) >>> 0;
  return `hsl(${hash % 360} 62% 64%)`;
}

/* The game an endpoint belongs to, from the roster; the endpoint itself when it is not listed. */
function gameOf(instance) {
  return lastInstances.find((candidate) => candidate.instance === instance)?.game ?? instance;
}

function formatDuration(millis) {
  if (millis < 1000) return `${Math.round(millis)} ms`;
  if (millis < 60_000) return `${(millis / 1000).toFixed(1)} s`;
  const minutes = Math.floor(millis / 60_000);
  return `${minutes} m ${Math.round((millis % 60_000) / 1000)} s`;
}

function formatAgo(millis) {
  const seconds = Math.max(0, Math.round((Date.now() - millis) / 1000));
  if (seconds < 60) return `${seconds}s ago`;
  if (seconds < 3600) return `${Math.floor(seconds / 60)}m ago`;
  return `${Math.floor(seconds / 3600)}h ago`;
}

/* "12 / 40" or "12" — and a bar that fills when the total is known and sweeps when it is not. */
function progressText(progress) {
  if (!progress) return "";
  // Against a total, whole units: a sequence's progress sits just above the steps finished while the
  // next one runs, and "12.001 / 40" says nothing "12 / 40" does not.
  const done = progress.total != null || Number.isInteger(progress.progress)
    ? Math.floor(progress.progress)
    : progress.progress.toFixed(1);
  return progress.total != null ? `${done} / ${progress.total}` : `${done}`;
}

function progressBar(progress) {
  const known = progress && progress.total != null && progress.total > 0;
  const percent = known ? Math.min(100, (progress.progress / progress.total) * 100) : 0;
  return `<div class="bar-track"><div class="bar-fill ${known ? "" : "is-unknown"}"
    style="width:${percent}%"></div></div>`;
}

// ---------------------------------------------------------------------------------
// Prompts
// ---------------------------------------------------------------------------------

async function renderPrompts() {
  const [approvals, gates] = await Promise.all([
    invoke("pending_approvals"),
    invoke("pending_gates"),
  ]);
  const container = $("prompts");
  container.hidden = approvals.length === 0 && gates.length === 0;
  container.innerHTML = "";

  for (const approval of approvals) {
    const element = document.createElement("div");
    element.className = "prompt";
    element.innerHTML = `
      <h3>A Minecraft instance wants to connect</h3>
      <p class="muted">Approve it only if you recognise it. It will be remembered.</p>
      <dl>
        <dt>Name</dt><dd>${escapeHtml(approval.label)}</dd>
        <dt>Id</dt><dd>${escapeHtml(approval.instance)}</dd>
        <dt>Folder</dt><dd>${escapeHtml(approval.game_directory ?? "(not reported)")}</dd>
        <dt>Side</dt><dd>${escapeHtml(approval.side)}</dd>
        <dt>Versions</dt><dd>Minecraft ${escapeHtml(approval.minecraft_version)} · MCMCP ${escapeHtml(approval.mod_version)}</dd>
      </dl>
      ${approval.worktrees_root ? `
      <label class="switch">
        <input type="checkbox" data-trust-worktrees />
        <span>Also trust worktrees of this instance (<code>${escapeHtml(approval.worktrees_root)}</code>)</span>
      </label>` : ""}
      <div class="actions">
        <button class="primary" data-answer="approve">Approve</button>
        <button data-answer="later">Not now</button>
        <button class="danger" data-answer="never">Never</button>
      </div>`;
    for (const button of element.querySelectorAll("[data-answer]")) {
      button.addEventListener("click", async () => {
        const trustWorktrees = element.querySelector("[data-trust-worktrees]")?.checked ?? false;
        await call("answer_approval", { id: approval.id, answer: button.dataset.answer, trustWorktrees });
      });
    }
    container.appendChild(element);
  }

  for (const gate of gates) {
    const element = document.createElement("div");
    element.className = "prompt is-gate";
    element.innerHTML = `
      <h3>Allow <code>${escapeHtml(gate.tool)}</code>?</h3>
      <p class="muted">${escapeHtml(gate.reason)}</p>
      <dl>
        <dt>Instance</dt><dd>${escapeHtml(gate.instance)}</dd>
        <dt>Arguments</dt><dd>${escapeHtml(JSON.stringify(gate.arguments))}</dd>
      </dl>
      <div class="actions">
        <button class="primary" data-allow="true">Allow once</button>
        <button class="danger" data-allow="false">Block</button>
      </div>`;
    for (const button of element.querySelectorAll("[data-allow]")) {
      button.addEventListener("click", async () => {
        await call("answer_gate", { id: gate.id, allow: button.dataset.allow === "true" });
      });
    }
    container.appendChild(element);
  }
}

// ---------------------------------------------------------------------------------
// Instances
// ---------------------------------------------------------------------------------

async function renderInstances() {
  const instances = await invoke("list_instances");
  const connected = instances.filter((instance) => instance.connected);

  // An orchestrator that could not bind the link port has an empty roster for a different reason
  // than one nobody has connected to: the games are all connected — to whichever process did bind
  // it. Saying "no game connected" there is true of this window and wrong about the machine.
  const failure = await invoke("link_failure");
  const dot = document.querySelector(".dot");
  dot.classList.toggle("is-live", !failure && connected.length > 0);
  dot.classList.toggle("is-down", Boolean(failure));
  $("subtitle").textContent = failure
    ? "not listening — another orchestrator has the port"
    : connected.length === 0
      ? "no game connected"
      : `${connected.length} connected · ${connected.reduce((sum, i) => sum + i.tools, 0)} tools`;
  $("subtitle").title = failure ?? "";
  $("link-failure").hidden = !failure;
  $("link-failure-detail").textContent = failure ?? "";

  const container = $("instances");
  container.innerHTML = "";
  $("instances-empty").hidden = instances.length > 0;

  for (const instance of instances) {
    const card = document.createElement("div");
    card.className = "card";
    card.dataset.instance = instance.instance;
    card.style.setProperty("--instance-colour", colourFor(instance.game));
    if (instance.focused) card.classList.add("is-focused");
    if (!instance.connected) card.classList.add("is-offline");

    const badges = [];
    if (instance.connected) badges.push('<span class="badge is-live">connected</span>');
    else if (instance.revoked) badges.push('<span class="badge is-revoked">revoked</span>');
    else badges.push('<span class="badge">not running</span>');
    if (instance.focused) badges.push('<span class="badge is-focused">focused</span>');

    card.innerHTML = `
      <div class="card-head">
        <div>
          <div class="card-name">${escapeHtml(instance.label)}</div>
          <div class="card-id">${escapeHtml(instance.instance)}</div>
        </div>
        <div>${badges.join(" ")}</div>
      </div>
      <dl>
        <dt>Folder</dt><dd>${escapeHtml(instance.game_directory ?? "—")}</dd>
        ${instance.connected ? `<dt>Side</dt><dd>${escapeHtml(instance.side)}</dd>` : ""}
        ${instance.connected ? `<dt>Tools</dt><dd>${instance.tools}</dd>` : ""}
        ${instance.http_endpoint ? `<dt>Direct</dt><dd>${escapeHtml(instance.http_endpoint)}</dd>` : ""}
        ${instance.pid != null ? `<dt>Process</dt><dd>${instance.pid}${instance.started_at ? ` · up since ${escapeHtml(instance.started_at)}` : ""}</dd>` : ""}
      </dl>
      ${instance.connected ? '<div class="activity-line"></div>' : ""}
      <div class="actions"></div>`;

    // Anywhere on the card but its controls opens the detail view.
    card.addEventListener("click", (event) => {
      if (event.target.closest("button, input")) return;
      openDetail(instance.instance);
    });

    const actions = card.querySelector(".actions");

    if (instance.connected && !instance.focused) {
      const focus = document.createElement("button");
      focus.textContent = "Focus";
      focus.title = "Send calls that do not name an instance to this one";
      focus.addEventListener("click", () => call("set_focus", { instance: instance.instance }));
      actions.appendChild(focus);
    }

    const rename = document.createElement("button");
    rename.textContent = "Rename";
    rename.addEventListener("click", async () => {
      // prompt() is blocked in a Tauri webview, so the rename happens in place.
      const field = document.createElement("input");
      field.value = instance.label;
      field.className = "rename";
      const commit = async () => {
        const label = field.value.trim();
        field.replaceWith(rename);
        if (label && label !== instance.label) {
          await call("set_label", { instance: instance.instance, label });
        }
      };
      field.addEventListener("keydown", (event) => {
        if (event.key === "Enter") commit();
        if (event.key === "Escape") field.replaceWith(rename);
      });
      field.addEventListener("blur", commit);
      rename.replaceWith(field);
      field.focus();
      field.select();
    });
    actions.appendChild(rename);

    if (instance.revoked) {
      const approve = document.createElement("button");
      approve.className = "primary";
      approve.textContent = "Un-revoke";
      approve.addEventListener("click", () => call("approve_known", { instance: instance.instance }));
      actions.appendChild(approve);
    } else {
      const revoke = document.createElement("button");
      revoke.className = "danger";
      revoke.textContent = "Revoke";
      revoke.title = "Disconnect it now and refuse it until you approve it again";
      revoke.addEventListener("click", () => call("revoke", { instance: instance.instance }));
      actions.appendChild(revoke);
    }

    container.appendChild(card);
  }
  lastInstances = instances;
  paintCardActivity();

  // The log's instance filter is populated from the same list, so it never offers a stale id.
  const select = $("log-instance");
  const chosen = select.value;
  select.innerHTML = '<option value="">All instances</option>';
  for (const instance of instances) {
    const option = document.createElement("option");
    option.value = instance.instance;
    // Labelled by side as well as name: a singleplayer world is two rows sharing one label, and a
    // filter offering the same word twice is a filter nobody can use.
    option.textContent = instance.side
      ? `${instance.label} (${instance.side})`
      : instance.label;
    select.appendChild(option);
  }
  select.value = chosen;
}

// ---------------------------------------------------------------------------------
// Log
// ---------------------------------------------------------------------------------

function formatTime(millis) {
  const date = new Date(millis);
  const pad = (value) => String(value).padStart(2, "0");
  return `${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(date.getSeconds())}`;
}

async function renderLog() {
  const events = await invoke("list_events", {
    query: {
      instance: filters.instance || null,
      actor: filters.actor || null,
      text: filters.text || null,
      min_level: filters.level || null,
      limit: 400,
    },
  });

  const container = $("log");
  container.innerHTML = "";
  $("log-empty").hidden = events.length > 0;

  for (const event of events) {
    const row = document.createElement("div");
    row.className = `row actor-${event.actor} level-${event.level}`;
    if (event.instance) row.style.setProperty("--instance-colour", colourFor(gameOf(event.instance)));
    row.innerHTML = `
      <span class="time">${event.instance ? '<span class="swatch"></span>' : ""}${formatTime(event.at)}</span>
      <span class="who">${escapeHtml(event.actor)}</span>
      <span class="summary">${escapeHtml(event.summary)}</span>`;

    // The one people actually reach for: something misbehaved and they want to paste it back into
    // the conversation that caused it.
    const copy = document.createElement("button");
    copy.className = "copy";
    copy.textContent = "copy";
    copy.addEventListener("click", async () => {
      const { summary, ...record } = event;
      await navigator.clipboard.writeText(JSON.stringify(record, null, 2));
      toast("Event copied as JSON");
    });
    row.appendChild(copy);
    container.appendChild(row);
  }

  // Pinned to the newest unless the reader has scrolled up to look at something.
  const nearBottom = container.scrollHeight - container.scrollTop - container.clientHeight < 80;
  if (nearBottom) container.scrollTop = container.scrollHeight;
}

// ---------------------------------------------------------------------------------
// Activity
// ---------------------------------------------------------------------------------

/* An emergency stop on this game, or on the server it is the companion of. */
function estopFor(instance) {
  const stops = activity.estops ?? {};
  const name = Object.keys(stops).find((stopped) => sameGame(stopped, instance));
  return name ? stops[name] : null;
}

const SETTLED_JOBS = ["done", "failed", "cancelled", "interrupted"];

/* A job's progress in the shape progressBar and progressText take. */
function jobProgress(job) {
  return { progress: job.percent ?? 0, total: 100, message: job.message };
}

/* One background job as a block: id, label, state, progress, and what it has written so far. */
function renderJob(job) {
  const element = document.createElement("div");
  element.className = "running-call";
  const totals = job.totals
    ? Object.entries(job.totals).map(([key, value]) => `${key} ${value}`).join(" · ")
    : "";
  const elapsed = job.elapsedMs != null ? ` · ${formatDuration(job.elapsedMs)}` : "";
  const eta = job.etaMs != null ? ` · ~${formatDuration(job.etaMs)} left` : "";
  element.innerHTML = `
    <div class="head">
      <span class="tool">${escapeHtml(job.kind)} ${escapeHtml(job.label ?? job.id)}</span>
      <span class="job-state-${escapeHtml(job.state)}">${escapeHtml(job.state)}${job.pausedBy ? ` (${escapeHtml(job.pausedBy.join(", "))})` : ""}
        · ${job.partsDone}/${job.parts} parts${elapsed}${eta}</span>
    </div>
    ${progressBar(jobProgress(job))}
    ${job.message && !SETTLED_JOBS.includes(job.state) ? `<div class="message">${escapeHtml(job.message)}</div>` : ""}
    <div class="args">${escapeHtml(job.id)} · ${escapeHtml(job.owner ?? "")} on ${escapeHtml(job.instance)}${job.lastOp != null ? ` · last op ${job.lastOp}` : ""}${totals ? ` · ${escapeHtml(totals)}` : ""}${job.error ? ` · ${escapeHtml(job.error)}` : ""}</div>`;
  return element;
}

/* Each card's one line: what is running, or the last thing that ran. */
function paintCardActivity() {
  for (const line of document.querySelectorAll(".card .activity-line")) {
    const instance = line.closest(".card").dataset.instance;
    const stop = estopFor(instance);
    if (stop) {
      line.innerHTML = `<div class="estop-line">EMERGENCY STOP · ${escapeHtml(stop.by)}: ${escapeHtml(stop.reason)}</div>`;
      continue;
    }
    const running = activity.running.filter((call) => call.instance === instance);
    if (running.length > 0) {
      const call = running[running.length - 1];
      const more = running.length > 1 ? ` (+${running.length - 1} more)` : "";
      const message = call.progress?.message ? ` · ${escapeHtml(call.progress.message)}` : "";
      line.innerHTML = `
        <div class="now"><span class="tool">${escapeHtml(call.tool)}</span>
          ${escapeHtml(progressText(call.progress))}${message}${more}</div>
        ${progressBar(call.progress)}`;
      continue;
    }
    const job = (activity.jobs ?? []).find((candidate) =>
      candidate.instance === instance && !SETTLED_JOBS.includes(candidate.state));
    if (job) {
      line.innerHTML = `
        <div class="now"><span class="tool">job ${escapeHtml(job.label ?? job.id)}</span>
          ${escapeHtml(job.state)} · ${job.percent ?? 0}%</div>
        ${progressBar(jobProgress(job))}`;
      continue;
    }
    const last = activity.recent.find((call) => call.instance === instance);
    line.innerHTML = last
      ? `last: ${escapeHtml(last.tool)} · ${formatDuration(last.duration_ms)} ·
         <span class="outcome-${last.outcome}">${last.outcome.replace("_", " ")}</span> ·
         ${formatAgo(last.started_at_ms + last.duration_ms)}`
      : "idle";
  }
}

function onActivity(snapshot) {
  const newestBefore = activity.recent[0]?.id;
  // The detail view's complete list survives a push, which carries only the newest calls.
  activity = { ...snapshot, detailRecent: activity.detailRecent };
  if (activePanel === "instances") paintCardActivity();
  if (activePanel === "detail") renderDetailActivity();
  if (activePanel === "tasks") paintTaskActivity();
  // A finished call is a new line in the log. The log is otherwise re-read on the slow poll, which
  // left a call that had plainly finished missing from it for up to four seconds.
  if (activePanel === "log" && snapshot.recent[0]?.id !== newestBefore) renderLog();
}

// ---------------------------------------------------------------------------------
// Detail
// ---------------------------------------------------------------------------------

function openDetail(instance) {
  detailInstance = instance;
  undoLoadedFor = null;
  $("detail-undo").innerHTML = "";
  marksLoadedFor = null;
  $("detail-marks").innerHTML = "";
  $("detail-pin").hidden = true;
  activity = { ...activity, detailRecent: [] };
  $("detail-gamelog").textContent = "";
  showPanel("detail");
  loadGameLog();
}

/* The header, alerts, messages and the full recent list: what changes rarely. */
async function renderDetail() {
  if (!detailInstance) return;
  const view = lastInstances.find((candidate) => candidate.instance === detailInstance);
  const detail = await invoke("instance_detail", { instance: detailInstance });

  const head = document.querySelector(".detail-head");
  head.style.setProperty("--instance-colour", colourFor(view?.game ?? detailInstance));
  $("detail-name").textContent = view?.label ?? detailInstance;
  $("detail-id").textContent = view?.side ? `${detailInstance} · ${view.side}` : detailInstance;
  $("detail-badges").innerHTML = view?.connected
    ? `<span class="badge is-live">connected</span>${view.focused ? ' <span class="badge is-focused">focused</span>' : ""}`
    : '<span class="badge">not running</span>';

  const isClient = view?.side === "client" && view?.connected;
  $("detail-marks-section").hidden = !isClient;
  if (isClient && marksLoadedFor !== detailInstance) loadMarks();

  const isServer = view?.side === "server" && view?.connected;
  $("detail-undo-section").hidden = !isServer;
  if (isServer && undoLoadedFor !== detailInstance) loadUndoPoints();

  const alert = $("detail-alert");
  if (detail.stalled_seconds != null) {
    alert.hidden = false;
    alert.textContent = `The game thread has been stalled for ${formatDuration(detail.stalled_seconds * 1000)}. ` +
      "Calls that need it will wait or time out; off-thread tools still answer.";
  } else if (detail.last_exit) {
    const exit = detail.last_exit;
    const report = exit.crashReport;
    const crash = report
      ? ` It crashed: ${[report.description, report.exception].filter(Boolean).join(" — ") || "see the report"} (${report.path}).`
      : "";
    alert.hidden = false;
    alert.textContent = `This game ended ${exit.endedSecondsAgo}s ago.${crash}`;
  } else {
    alert.hidden = true;
  }

  const messages = $("detail-messages");
  messages.innerHTML = "";
  $("detail-messages-empty").hidden = detail.messages.length > 0;
  for (const line of detail.messages.slice(-100)) {
    const row = document.createElement("div");
    const level = line.level === "warning" ? "warn" : line.level === "error" ? "error" : "info";
    row.className = `row message-row level-${level}`;
    row.innerHTML = `
      <span class="time">${formatTime(line.at_ms)}</span>
      <span class="who">${escapeHtml(line.level)}</span>
      <span class="summary">${escapeHtml(line.text)}</span>`;
    messages.appendChild(row);
  }

  // The pushed snapshot carries only the newest calls across every instance; this one is complete.
  activity = {
    ...activity,
    detailRecent: detail.activity.recent,
  };
  renderDetailActivity();
}

/* What is running and what just finished: repainted on every activity event. */
function renderDetailActivity() {
  if (!detailInstance) return;
  const jobs = (activity.jobs ?? []).filter((job) => sameGame(job.instance, detailInstance));
  const jobList = $("detail-jobs");
  jobList.innerHTML = jobs.length === 0 ? '<p class="muted">No background jobs.</p>' : "";
  for (const job of jobs) jobList.appendChild(renderJob(job));
  const stop = estopFor(detailInstance);
  if (stop) {
    const alert = $("detail-alert");
    alert.hidden = false;
    alert.textContent = `Emergency stop by ${stop.by}: ${stop.reason}. MCMCP refuses every write on this game until ` +
      "an operator runs /mcmcp estop reset; paused jobs then wait to be resumed.";
  }
  const running = activity.running.filter((call) => call.instance === detailInstance);
  const container = $("detail-running");
  container.innerHTML = running.length === 0 ? '<p class="muted">Nothing is running.</p>' : "";
  for (const call of running) {
    const element = document.createElement("div");
    element.className = "running-call";
    element.innerHTML = `
      <div class="head">
        <span class="tool">${escapeHtml(call.tool)}</span>
        <span>${escapeHtml(progressText(call.progress))} · ${formatDuration(Date.now() - call.started_at_ms)}</span>
      </div>
      ${progressBar(call.progress)}
      ${call.progress?.message ? `<div class="message">${escapeHtml(call.progress.message)}</div>` : ""}
      ${call.arguments ? `<div class="args">${escapeHtml(call.arguments)}</div>` : ""}`;
    container.appendChild(element);
  }

  // Newest pushed calls first, then the rest of the full list read when the view opened.
  const pushed = activity.recent.filter((call) => call.instance === detailInstance);
  const seen = new Set(pushed.map((call) => call.id));
  const recent = pushed.concat((activity.detailRecent ?? [])
    .filter((call) => call.instance === detailInstance && !seen.has(call.id)));

  const list = $("detail-recent");
  const open = new Set([...list.querySelectorAll(".recent-row.is-open")].map((row) => row.dataset.id));
  list.innerHTML = "";
  $("detail-recent-empty").hidden = recent.length > 0;
  for (const call of recent) {
    const row = document.createElement("div");
    row.className = `row recent-row ${call.outcome === "ok" ? "" : "level-error"}`;
    row.dataset.id = call.id;
    const detail = call.error ?? (call.last_progress
      ? `${progressText(call.last_progress)}${call.last_progress.message ? ` · ${call.last_progress.message}` : ""}`
      : "");
    row.innerHTML = `
      <span class="time">${formatTime(call.started_at_ms)}</span>
      <span class="who-tool">${escapeHtml(call.tool)}</span>
      <span>${formatDuration(call.duration_ms)}</span>
      <span class="outcome-${call.outcome}">${call.outcome.replace("_", " ")}</span>
      <span class="detail">${escapeHtml(detail)}</span>`;
    const toggle = (expand) => {
      row.classList.toggle("is-open", expand);
      row.querySelector(".args")?.remove();
      if (expand && call.arguments) {
        const args = document.createElement("span");
        args.className = "args";
        args.textContent = call.arguments;
        row.appendChild(args);
      }
    };
    row.addEventListener("click", () => toggle(!row.classList.contains("is-open")));
    if (open.has(String(call.id))) toggle(true);
    list.appendChild(row);
  }
}

// ---------------------------------------------------------------------------------
// Marks (in the detail view of a client endpoint)
// ---------------------------------------------------------------------------------

let marksLoadedFor = null;
/* The pin map as last fetched, and the block a click chose: {x, z, left, top}. */
let pinMap = null;
let pinTarget = null;

async function loadMarks() {
  const instance = detailInstance;
  if (!instance) return;
  marksLoadedFor = instance;
  const list = $("detail-marks");
  let marks;
  try {
    marks = (await invoke("marks", { instance })) ?? [];
  } catch (error) {
    list.innerHTML = `<p class="muted">Could not list marks: ${escapeHtml(error)}</p>`;
    return;
  }
  if (detailInstance !== instance) return;
  list.innerHTML = "";
  $("detail-marks-empty").hidden = marks.length > 0;
  for (const mark of marks) {
    const row = document.createElement("div");
    row.className = "row mark-row";
    const where = `${mark.x} ${mark.y} ${mark.z}${mark.block ? ` · ${mark.block}` : ""}`;
    row.innerHTML = `
      <span class="time">${formatTime(mark.at)}</span>
      <span class="who">${mark.by === "agent" ? "agent" : "you"}</span>
      <span class="summary">${escapeHtml(where)}${mark.note ? ` — ${escapeHtml(mark.note)}` : ""}</span>`;
    const remove = document.createElement("button");
    remove.className = "copy";
    remove.textContent = "remove";
    remove.addEventListener("click", async () => {
      await call("mark_clear", { instance, id: mark.id });
      loadMarks();
    });
    row.appendChild(remove);
    list.appendChild(row);
  }
}

async function showPinMap() {
  const panel = $("detail-pin");
  if (!panel.hidden) {
    panel.hidden = true;
    return;
  }
  panel.hidden = false;
  $("detail-pin-note").hidden = true;
  pinTarget = null;
  document.querySelector(".pin-stage .pin")?.remove();
  $("detail-pin-image").removeAttribute("src");
  try {
    pinMap = await call("pin_map", { instance: detailInstance });
    $("detail-pin-image").src = pinMap.image;
  } catch {
    panel.hidden = true;
  }
}

/* A click on the map, as a block column: the map says where it starts, how many blocks a sampled
 * column covers and how many pixels a column is drawn as; the image may be shown smaller than that. */
function pickPin(event) {
  if (!pinMap) return;
  const image = event.currentTarget;
  const shown = image.getBoundingClientRect();
  const fullPixelX = (event.clientX - shown.left) * (pinMap.width / shown.width);
  const fullPixelY = (event.clientY - shown.top) * (pinMap.width / shown.width);
  pinTarget = {
    x: pinMap.from.x + Math.floor(fullPixelX / pinMap.pixelsPerBlock) * pinMap.scale,
    z: pinMap.from.z + Math.floor(fullPixelY / pinMap.pixelsPerBlock) * pinMap.scale,
  };
  let pin = document.querySelector(".pin-stage .pin");
  if (!pin) {
    pin = document.createElement("span");
    pin.className = "pin";
    document.querySelector(".pin-stage").appendChild(pin);
  }
  pin.style.left = `${event.clientX - shown.left}px`;
  pin.style.top = `${event.clientY - shown.top}px`;
  $("detail-pin-note").hidden = false;
  $("detail-pin-text").placeholder = `What is at ${pinTarget.x}, ${pinTarget.z}? (Enter to drop the pin)`;
  $("detail-pin-text").focus();
}

async function dropPin() {
  if (!pinTarget) return;
  const mark = await call("mark_add", {
    instance: detailInstance, x: pinTarget.x, z: pinTarget.z, note: $("detail-pin-text").value.trim(),
  });
  toast(`Marked ${mark.x} ${mark.y} ${mark.z} for the agent`);
  $("detail-pin-text").value = "";
  $("detail-pin").hidden = true;
  loadMarks();
}

// ---------------------------------------------------------------------------------
// Undo points (in the detail view of a server endpoint)
// ---------------------------------------------------------------------------------

/* Read when the view opens and on Refresh, not on every poll: listing reads the game's files. */
let undoLoadedFor = null;
let armedRestore = null;
const undoImages = new Map();

async function loadUndoPoints() {
  const instance = detailInstance;
  if (!instance) return;
  undoLoadedFor = instance;
  const list = $("detail-undo");
  let points;
  try {
    points = (await invoke("undo_points", { instance }))?.points ?? [];
  } catch (error) {
    list.innerHTML = `<p class="muted">Could not list undo points: ${escapeHtml(error)}</p>`;
    return;
  }
  if (detailInstance !== instance) return;
  list.innerHTML = "";
  $("detail-undo-empty").hidden = points.length > 0;
  for (const point of points) list.appendChild(renderUndoPoint(instance, point));
}

function renderUndoPoint(instance, point) {
  const element = document.createElement("div");
  element.className = `undo-point${point.restoredBy ? " is-restored" : ""}`;
  const area = point.from && point.to
    ? `${point.from.x} ${point.from.y} ${point.from.z} → ${point.to.x} ${point.to.y} ${point.to.z}`
    : "";
  const note = point.restoredBy ? ` · restored (${escapeHtml(point.restoredBy)})`
    : point.undoes ? ` · undid ${escapeHtml(point.undoes)}` : "";
  element.innerHTML = `
    <div>
      <div class="what"><span class="tool">${escapeHtml(point.tool)}</span> · ${plural(point.blocks, "block")}</div>
      <div class="meta">${escapeHtml(formatDate(point.at))} · ${escapeHtml(area)}${note} · <code>${escapeHtml(point.id)}</code></div>
    </div>
    <div class="actions"></div>
    <div class="images"></div>`;

  const images = element.querySelector(".images");
  for (const [key, label] of [["beforeImage", "before"], ["afterImage", "after"]]) {
    if (!point[key]) continue;
    const figure = document.createElement("figure");
    figure.innerHTML = `<img alt="${label}"><figcaption>${label}</figcaption>`;
    images.appendChild(figure);
    if (!undoImages.has(point[key])) undoImages.set(point[key], invoke("undo_image", { path: point[key] }));
    undoImages.get(point[key]).then((source) => {
      if (source) figure.querySelector("img").src = source;
      else figure.remove();
    });
  }
  if (!images.childElementCount) images.remove();

  const actions = element.querySelector(".actions");
  const restore = (force) => {
    const button = document.createElement("button");
    const key = `${point.id}:${force}`;
    button.className = force ? "danger" : "";
    button.textContent = armedRestore === key ? "Really restore?" : force ? "Restore anyway" : "Restore";
    button.classList.toggle("is-armed", armedRestore === key);
    button.title = "Put back the blocks this write replaced. Needs a second click.";
    button.addEventListener("click", async () => {
      if (armedRestore !== key) {
        armedRestore = key;
        button.textContent = "Really restore?";
        button.classList.add("is-armed");
        setTimeout(() => {
          if (armedRestore === key) {
            armedRestore = null;
            button.textContent = force ? "Restore anyway" : "Restore";
            button.classList.remove("is-armed");
          }
        }, 3500);
        return;
      }
      armedRestore = null;
      button.disabled = true;
      try {
        const result = await invoke("undo_restore", { instance, id: point.id, force });
        toast(`Restored ${plural(result?.blocks ?? 0, "block")}`);
        loadUndoPoints();
      } catch (error) {
        // Blocks changed since the write: say where, and offer to restore over them.
        button.disabled = false;
        button.textContent = force ? "Restore anyway" : "Restore";
        button.classList.remove("is-armed");
        element.querySelector(".problem")?.remove();
        const problem = document.createElement("div");
        problem.className = "problem";
        problem.textContent = String(error);
        element.appendChild(problem);
        if (!force && String(error).includes("changed since")) actions.appendChild(restore(true));
      }
    });
    return button;
  };
  if (!point.restoredBy) actions.appendChild(restore(false));
  return element;
}

async function loadGameLog() {
  if (!detailInstance) return;
  const view = lastInstances.find((candidate) => candidate.instance === detailInstance);
  const target = $("detail-gamelog");
  if (view && !view.connected) {
    target.textContent = "Not running, so its log cannot be read through the link.";
    return;
  }
  try {
    target.textContent = (await invoke("game_log_tail", { instance: detailInstance, lines: 150 })) || "(empty)";
    target.scrollTop = target.scrollHeight;
  } catch (error) {
    target.textContent = `Could not read the log: ${error}`;
  }
}

// ---------------------------------------------------------------------------------
// Pipelines
// ---------------------------------------------------------------------------------

let pipelines = [];
/* Which pipelines and items a person opened, kept across the re-renders every change causes. */
const pipelineOpen = new Set();
const pipelineItemOpen = new Set();
/* The log open under a step, as "pipeline|path". */
let pipelineLog = null;
let armedCancel = null;

const ACTIVE_STATES = new Set(["queued", "running"]);
const ATTENTION_STATES = new Set(["paused", "failed", "interrupted"]);

/* The tab's own view choices, kept between launches: they are how a person reads the list. */
const PIPELINE_PREFS = "mcmcp.pipelines.view";
const pipelinePrefs = (() => {
  try { return JSON.parse(localStorage.getItem(PIPELINE_PREFS)) ?? {}; } catch { return {}; }
})();
function savePipelinePrefs() {
  pipelinePrefs.sort = $("pipeline-sort").value;
  pipelinePrefs.showArchived = $("pipeline-show-archived").checked;
  try { localStorage.setItem(PIPELINE_PREFS, JSON.stringify(pipelinePrefs)); } catch { /* private mode */ }
}
if (pipelinePrefs.sort && $("pipeline-sort").querySelector(`option[value="${CSS.escape(pipelinePrefs.sort)}"]`)) {
  $("pipeline-sort").value = pipelinePrefs.sort;
}
$("pipeline-show-archived").checked = !!pipelinePrefs.showArchived;

let pipelinesArchived = 0;

/* Running or queued first, then what waits for a person, then what is over. */
function pipelineRank(run) {
  if (ACTIVE_STATES.has(run.state)) return 0;
  if (ATTENTION_STATES.has(run.state)) return 1;
  return 2;
}
function pipelineElapsed(run) {
  return run.started ? (run.ended ?? Date.now()) - run.started : 0;
}
function pipelineName(run) {
  return (run.label ?? run.id).toLowerCase();
}
const PIPELINE_SORTS = {
  attention: (a, b) => pipelineRank(a) - pipelineRank(b) || b.created - a.created,
  newest: (a, b) => b.created - a.created,
  oldest: (a, b) => a.created - b.created,
  changed: (a, b) => (b.updated ?? b.created) - (a.updated ?? a.created),
  name: (a, b) => pipelineName(a).localeCompare(pipelineName(b)) || b.created - a.created,
  agent: (a, b) => (a.submittedBy || "").localeCompare(b.submittedBy || "") || b.created - a.created,
  duration: (a, b) => pipelineElapsed(b) - pipelineElapsed(a),
};

async function renderPipelines() {
  // A priority list a person has open would close under them on a re-render; the next change redraws.
  if (document.activeElement?.classList?.contains("pipeline-priority")) return;
  const showArchived = $("pipeline-show-archived").checked;
  const listed = await invoke("pipeline_list", { includeArchived: showArchived });
  pipelines = listed.runs ?? [];
  pipelinesArchived = listed.archived ?? 0;
  paintPipelineBadge();
  if (activePanel !== "pipelines") return;
  paintPipelineSlots(listed.slots);
  $("pipeline-show-archived-label").textContent =
    pipelinesArchived ? `Show archived (${pipelinesArchived})` : "Show archived";
  $("pipeline-archive-finished").disabled =
    !pipelines.some((run) => !run.archived && ["done", "cancelled"].includes(run.state));
  const stateFilter = $("pipeline-state").value;
  const search = $("pipeline-search").value.trim().toLowerCase();
  const sort = PIPELINE_SORTS[$("pipeline-sort").value] ?? PIPELINE_SORTS.attention;
  const visible = pipelines.filter((run) => {
    if (stateFilter === "active" && !ACTIVE_STATES.has(run.state)) return false;
    if (stateFilter === "attention" && !ATTENTION_STATES.has(run.state)) return false;
    if (stateFilter === "done" && run.state !== "done") return false;
    if (!search) return true;
    const haystack = [run.id, run.label, run.submittedBy, ...(run.steps ?? []).map((item) => item.item)]
      .join(" ").toLowerCase();
    return haystack.includes(search);
  }).sort(sort);
  const container = $("pipeline-list");
  // An open log keeps its text and where its reader scrolled to across the re-render.
  const previous = container.querySelector("pre.pipeline-log");
  const kept = previous ? {
    key: previous.dataset.log, text: previous.textContent, top: previous.scrollTop,
    atEnd: previous.scrollTop + previous.clientHeight >= previous.scrollHeight - 4,
  } : null;
  container.innerHTML = "";
  $("pipelines-empty").hidden = visible.length > 0 || pipelines.length > 0 || pipelinesArchived > 0;
  $("pipelines-none-match").hidden = visible.length > 0 || $("pipelines-empty").hidden === false;
  const byAgent = $("pipeline-sort").value === "agent";
  let group = null;
  for (const run of visible) {
    if (byAgent && (run.submittedBy || "unknown") !== group) {
      group = run.submittedBy || "unknown";
      const heading = document.createElement("h3");
      heading.className = "pipeline-group";
      heading.textContent = group;
      container.appendChild(heading);
    }
    container.appendChild(renderPipeline(run));
  }
  const target = pipelineLog && container.querySelector(`pre[data-log="${CSS.escape(pipelineLog)}"]`);
  if (target) {
    const same = kept && kept.key === pipelineLog;
    if (same) {
      target.textContent = kept.text;
      target.scrollTop = kept.atEnd ? target.scrollHeight : kept.top;
    }
    // Read again only while its step is still writing to it.
    if (!same || target.closest(".pipeline-step.status-running")) {
      loadPipelineLog(target, pipelineLog.slice(pipelineLog.indexOf("|") + 1), !same || kept.atEnd);
    }
  }
}

/* The tab carries a count of pipelines running, and turns warning-coloured when one needs a person. */
function paintPipelineBadge() {
  const badge = $("pipelines-badge");
  const running = pipelines.filter((run) => ACTIVE_STATES.has(run.state)).length;
  // A failed one counts for half a day: long enough to be seen, not forever. An archived one is
  // someone saying they have seen it.
  const attention = pipelines.filter((run) => !run.archived && ATTENTION_STATES.has(run.state) &&
    (!run.ended || Date.now() - run.ended < 12 * 3600 * 1000)).length;
  const count = running + attention;
  badge.hidden = count === 0;
  badge.textContent = String(count);
  badge.classList.toggle("is-attention", attention > 0);
  badge.title = `${running} running or queued, ${attention} waiting for someone`;
}

function pipelineItems(run) {
  return (run.steps ?? []).map((item) => {
    // The steps it has records for, then the ones still to come, in the spec's order.
    const recorded = new Map(item.steps.map((step) => [step.id, step]));
    const steps = (run.plan ?? item.steps.map((step) => step.id))
      .filter((id) => recorded.has(id) || !id.includes(".repair."))
      .map((id) => recorded.get(id) ?? { id, status: "pending" });
    for (const step of item.steps) if (!steps.some((known) => known.id === step.id)) steps.push(step);
    return { ...item, steps };
  });
}

function renderPipeline(run) {
  const element = document.createElement("div");
  element.className = `pipeline state-${run.state}${run.archived ? " is-archived" : ""}`;
  // Open by default while it runs or waits for someone; a person's own choice wins either way.
  const open = pipelineOpen.has(run.id) || (!pipelineOpen.has(`!${run.id}`) &&
    (ACTIVE_STATES.has(run.state) || (ATTENTION_STATES.has(run.state) && run === pipelines.find((r) => r.state === run.state))));
  const items = pipelineItems(run);
  const keyed = items.length > 1 || (items[0] && items[0].item);
  const settled = run.items.ok + run.items.failed + run.items.skipped;
  const elapsed = run.started ? (run.ended ?? Date.now()) - run.started : 0;
  const stop = run.stop && run.state !== "done" ? run.stop : null;
  element.innerHTML = `
    <div class="pipeline-head">
      <button class="ghost pipeline-toggle" title="${open ? "Fold" : "Open"}">${open ? "▾" : "▸"}</button>
      <div class="pipeline-title">
        <div><span class="pipeline-state">${escapeHtml(run.state)}</span>
          ${run.archived ? `<span class="pill">archived</span>` : ""}
          ${run.priority && run.state !== "queued" ? `<span class="pill" title="Queue priority">${escapeHtml(run.priority)}</span>` : ""}
          ${run.queuePosition ? `<span class="pill" title="Starts when a slot is free; 1 is next">#${run.queuePosition} in line</span>` : ""}
          <strong>${escapeHtml(run.label ?? run.id)}</strong>
          ${run.label ? `<code>${escapeHtml(run.id)}</code>` : ""}</div>
        <div class="task-list-meta">
          <span title="The MCP client that submitted it">by ${escapeHtml(run.submittedBy || "unknown")}</span>
          <span>started ${formatAgo(run.created)}</span>
          ${elapsed ? `<span>${run.ended ? "took" : ACTIVE_STATES.has(run.state) ? "running" : "ran"} ${formatDuration(elapsed)}</span>` : ""}
          ${keyed ? `<span>${settled}/${run.items.total} items</span>` : ""}
          ${run.items.failed ? `<span class="bad">${run.items.failed} failed</span>` : ""}
        </div>
      </div>
      <div class="actions"></div>
    </div>
    ${keyed ? progressBar({ progress: settled, total: run.items.total }) : ""}
    ${run.activity ? `<div class="pipeline-activity">${escapeHtml(run.activity)}</div>` : ""}
    ${stop ? `<div class="pipeline-stop kind-${escapeHtml(stop.kind)}">
        <strong>${escapeHtml(stop.kind)}</strong>${stop.item || stop.step ? ` at ${escapeHtml([stop.item, stop.step].filter(Boolean).join(" / "))}` : ""}:
        ${escapeHtml(stop.message)}</div>` : ""}
    <div class="pipeline-body"${open ? "" : " hidden"}>
      <pre class="pipeline-summary">${escapeHtml(run.summary)}</pre>
      <div class="pipeline-items"></div>
      ${run.directory ? `<div class="pipeline-files"><button class="ghost inline pipeline-folder">Open its folder</button>
        <code>${escapeHtml(run.directory)}</code></div>` : ""}
    </div>`;

  element.querySelector(".pipeline-toggle").addEventListener("click", () => {
    pipelineOpen.delete(open ? run.id : `!${run.id}`);
    pipelineOpen.add(open ? `!${run.id}` : run.id);
    renderPipelines();
  });
  element.querySelector(".pipeline-folder")?.addEventListener("click", () =>
    call("pipeline_open", { path: run.directory }));

  const actions = element.querySelector(".actions");
  const button = (label, title, handler, className = "") => {
    const control = document.createElement("button");
    control.textContent = label;
    control.title = title;
    if (className) control.className = className;
    control.addEventListener("click", handler);
    actions.appendChild(control);
    return control;
  };
  const control = async (op, extra = {}) => {
    await call("pipeline_control", { id: run.id, op, ...extra });
    renderPipelines();
  };
  if (run.state === "queued") {
    const priority = document.createElement("select");
    priority.className = "pipeline-priority";
    priority.title = "Queue priority: high starts before normal, normal before low";
    priority.innerHTML = ["high", "normal", "low"].map((p) => `<option value="${p}">${p}</option>`).join("");
    priority.value = run.priority ?? "normal";
    priority.addEventListener("change", () => {
      priority.blur();
      control("reprioritize", { priority: priority.value }).catch(() => renderPipelines());
    });
    priority.addEventListener("blur", () => renderPipelines());
    actions.appendChild(priority);
  }
  if (ACTIVE_STATES.has(run.state)) {
    button("Pause", "Pause once the step in flight ends", () => control("pause"));
  }
  if (run.state === "interrupted") {
    button("Rerun step", "Run again the step that was in flight when the orchestrator stopped", () =>
      control("resume", { rerun: true }));
    button("Skip step", "Count that step done and go on", () => control("resume", { skip: true }));
  } else if (run.state === "paused" || run.state === "failed") {
    button("Resume", "Carry on from the step that stopped it", () => control("resume"));
  }
  if (!["done", "cancelled"].includes(run.state)) {
    const cancel = button(armedCancel === run.id ? "Really cancel?" : "Cancel",
      "Stop it now: the step in flight is stopped and every process it started is ended.", async () => {
        if (armedCancel !== run.id) {
          armedCancel = run.id;
          renderPipelines();
          setTimeout(() => {
            if (armedCancel === run.id) {
              armedCancel = null;
              renderPipelines();
            }
          }, 3500);
          return;
        }
        armedCancel = null;
        await control("cancel");
      }, "danger");
    cancel.classList.toggle("is-armed", armedCancel === run.id);
  }
  // Only a stopped one: archiving a running pipeline would hide work that is happening.
  if (!ACTIVE_STATES.has(run.state)) {
    button(run.archived ? "Restore" : "Archive",
      run.archived ? "Bring it back into the list" : "Put it out of the way. Nothing is deleted; Show archived brings it back.",
      async () => {
        await call("pipeline_archive", { id: run.id, archived: !run.archived });
        renderPipelines();
      }, "ghost");
  }

  if (!open) return element;
  const list = element.querySelector(".pipeline-items");
  for (const item of items) {
    const key = `${run.id}|${item.item}`;
    const current = item.status === "running" || (stop && stop.item === item.item);
    const itemOpen = !keyed || pipelineItemOpen.has(key) || (current && !pipelineItemOpen.has(`!${key}`));
    const block = document.createElement("div");
    block.className = `pipeline-item status-${item.status}`;
    const done = item.steps.filter((step) => ["ok", "skipped"].includes(step.status)).length;
    if (keyed) {
      const head = document.createElement("div");
      head.className = "pipeline-item-head";
      head.innerHTML = `<span class="pill status-${escapeHtml(item.status)}">${escapeHtml(item.status)}</span>
        <span class="pipeline-item-key">${escapeHtml(item.item)}</span>
        <span class="muted">${done}/${item.steps.length} steps</span>`;
      head.addEventListener("click", () => {
        if (itemOpen) { pipelineItemOpen.delete(key); pipelineItemOpen.add(`!${key}`); }
        else { pipelineItemOpen.add(key); pipelineItemOpen.delete(`!${key}`); }
        renderPipelines();
      });
      block.appendChild(head);
    }
    if (itemOpen) {
      const steps = document.createElement("div");
      steps.className = "pipeline-steps";
      for (const step of item.steps) steps.appendChild(renderPipelineStep(run, step));
      block.appendChild(steps);
    }
    list.appendChild(block);
  }
  return element;
}

function renderPipelineStep(run, step) {
  const row = document.createElement("div");
  row.className = `pipeline-step status-${step.status}`;
  const files = step.files ?? [];
  row.innerHTML = `
    <span class="pill status-${escapeHtml(step.status)}">${escapeHtml(step.status)}</span>
    <span class="pipeline-step-id">${escapeHtml(step.id)}${step.attempts > 1 ? ` <span class="muted">×${step.attempts}</span>` : ""}</span>
    <span class="pipeline-step-line">${escapeHtml(step.line ?? "")}</span>
    <span class="muted">${step.ms != null ? formatDuration(step.ms) : ""}</span>`;
  if (step.log || files.length) {
    const links = document.createElement("div");
    links.className = "pipeline-step-links";
    if (step.log) {
      const logKey = `${run.id}|${step.log}`;
      const toggle = document.createElement("button");
      toggle.className = "ghost inline";
      toggle.textContent = pipelineLog === logKey ? "Hide log" : "Log";
      toggle.addEventListener("click", () => {
        pipelineLog = pipelineLog === logKey ? null : logKey;
        renderPipelines();
      });
      links.appendChild(toggle);
      const open = document.createElement("button");
      open.className = "ghost inline";
      open.textContent = "Open log";
      open.addEventListener("click", () => call("pipeline_open", { path: step.log }));
      links.appendChild(open);
    }
    for (const file of files.slice(0, 8)) {
      const link = document.createElement("button");
      link.className = "ghost inline";
      link.textContent = file.split(/[\\/]/).pop();
      link.title = file;
      link.addEventListener("click", () => call("pipeline_open", { path: file }));
      links.appendChild(link);
    }
    if (files.length > 8) links.append(` +${files.length - 8} more`);
    row.appendChild(links);
    if (step.log && pipelineLog === `${run.id}|${step.log}`) {
      const pre = document.createElement("pre");
      pre.className = "gamelog pipeline-log";
      pre.dataset.log = pipelineLog;
      pre.textContent = "Reading…";
      row.appendChild(pre);
    }
  }
  return row;
}

async function loadPipelineLog(target, path, toEnd) {
  try {
    const top = target.scrollTop;
    target.textContent = (await invoke("pipeline_log", { path })) || "(empty)";
    target.scrollTop = toEnd ? target.scrollHeight : top;
  } catch (error) {
    target.textContent = `Could not read the log: ${error}`;
  }
}

$("pipeline-state").addEventListener("change", () => renderPipelines());
$("pipeline-search").addEventListener("input", () => renderPipelines());
$("pipeline-sort").addEventListener("change", () => { savePipelinePrefs(); renderPipelines(); });
$("pipeline-show-archived").addEventListener("change", () => { savePipelinePrefs(); renderPipelines(); });
$("pipeline-archive-finished").addEventListener("click", async () => {
  await call("pipeline_archive_finished");
  renderPipelines();
});

/* How many run at once, and the low cap: a person's settings, so only here and in the CLI. */
const SLOT_CHOICES = [1, 2, 3, 4, 5, 6, 8, 10, 12, 16, 24, 32];
function fillSlotSelect(select, choices, current, none) {
  const values = none === undefined ? choices : ["", ...choices];
  const wanted = current === null || current === undefined ? "" : String(current);
  const all = values.map(String);
  if (!all.includes(wanted)) all.push(wanted);
  if (select.options.length !== all.length || [...select.options].some((option, i) => option.value !== all[i])) {
    select.innerHTML = all.map((value) =>
      `<option value="${value}">${value === "" ? none : value}</option>`).join("");
  }
  if (document.activeElement !== select) select.value = wanted;
}
function paintPipelineSlots(slots) {
  if (!slots) return;
  $("pipeline-slots-line").textContent = slots.line ?? "";
  fillSlotSelect($("pipeline-max-running"), SLOT_CHOICES, slots.maxRunning);
  fillSlotSelect($("pipeline-max-running-low"), [0, ...SLOT_CHOICES.slice(0, 6)], slots.maxRunningLow ?? null, "no cap");
}
async function savePipelineSlots() {
  const low = $("pipeline-max-running-low").value;
  await call("pipeline_set_limits", {
    maxRunning: Number($("pipeline-max-running").value),
    maxRunningLow: low === "" ? null : Number(low),
  }).catch(() => {});
  renderPipelines();
}
$("pipeline-max-running").addEventListener("change", savePipelineSlots);
$("pipeline-max-running-low").addEventListener("change", savePipelineSlots);

/* Changes arrive up to four times a second while a job moves; one render per frame is plenty. */
let pipelineRenderQueued = false;
listen("mcmcp://pipelines", () => {
  if (pipelineRenderQueued) return;
  pipelineRenderQueued = true;
  requestAnimationFrame(async () => {
    pipelineRenderQueued = false;
    await renderPipelines();
  });
});
// For the tab's badge, whichever panel is showing.
renderPipelines();

// ---------------------------------------------------------------------------------
// Tasks
// ---------------------------------------------------------------------------------

const STATUSES = ["todo", "doing", "done", "blocked", "skipped"];
let taskLists = [];
/* A delete needs a second click within a few seconds: browser dialogs block the webview, and a
 * list deleted by one stray click is gone for good. */
let armedDelete = null;

async function renderTasks() {
  taskLists = await invoke("task_lists");
  const showArchived = $("task-show-archived").checked;
  const instanceFilter = $("task-instance").value;

  // The instance filter offers every instance any list names, plus the connected ones.
  const select = $("task-instance");
  const chosen = select.value;
  const names = new Set(lastInstances.filter((i) => i.connected).map((i) => i.instance));
  for (const list of taskLists) for (const instance of list.instances ?? []) names.add(instance);
  select.innerHTML = '<option value="">All instances</option>';
  for (const name of [...names].sort()) {
    const option = document.createElement("option");
    option.value = name;
    option.textContent = name;
    select.appendChild(option);
  }
  select.value = names.has(chosen) ? chosen : "";

  // A re-render must not swallow what somebody is typing into an "add a task" box.
  const focused = document.activeElement?.id?.startsWith("task-add-") ? document.activeElement : null;
  const typing = focused ? { id: focused.id, value: focused.value } : null;

  const visible = taskLists.filter((list) =>
    (showArchived || !list.archived) &&
    (!select.value || (list.instances ?? []).some((named) => sameGame(named, select.value))));
  const container = $("task-lists");
  container.innerHTML = "";
  $("tasks-empty").hidden = visible.length > 0;

  for (const list of visible) container.appendChild(renderTaskList(list));

  if (typing) {
    const field = $(typing.id);
    if (field) {
      field.value = typing.value;
      field.focus();
    }
  }
  paintTaskActivity();
}

function renderTaskList(list) {
  const settled = list.tasks.filter((task) => task.status === "done" || task.status === "skipped").length;
  const element = document.createElement("div");
  element.className = `task-list${list.archived ? " is-archived" : ""}`;
  element.dataset.list = list.id;
  const chips = (list.instances ?? []).map((instance) =>
    `<span class="chip" style="--instance-colour:${colourFor(gameOf(instance))}"><span class="swatch"></span>${escapeHtml(instance)}</span>`);
  element.innerHTML = `
    <div class="task-list-head">
      <div>
        <div class="task-list-title">${escapeHtml(list.title)}</div>
        <div class="task-list-meta">
          <span>${settled}/${list.tasks.length} done</span>
          <span>updated ${formatAgo(list.updated_ms)}</span>
          <code>${escapeHtml(list.id)}</code>
          ${chips.join("")}
        </div>
      </div>
      <div class="actions"></div>
    </div>
    ${list.tasks.length ? progressBar({ progress: settled, total: list.tasks.length }) : ""}
    <div class="tasks"></div>
    ${list.archived ? "" : `<div class="task-add">
      <input id="task-add-${escapeHtml(list.id)}" type="text" placeholder="Add a task…" maxlength="200" />
      <button>Add</button></div>`}`;

  const actions = element.querySelector(".actions");
  const archive = document.createElement("button");
  archive.textContent = list.archived ? "Restore" : "Archive";
  archive.addEventListener("click", () => call("task_archive", { list: list.id, archived: !list.archived }));
  actions.appendChild(archive);

  const remove = document.createElement("button");
  remove.className = "danger";
  remove.textContent = armedDelete === list.id ? "Really delete?" : "Delete";
  remove.classList.toggle("is-armed", armedDelete === list.id);
  remove.title = "Delete the list and its file. Agents cannot do this.";
  remove.addEventListener("click", async () => {
    if (armedDelete !== list.id) {
      armedDelete = list.id;
      renderTasks();
      setTimeout(() => {
        if (armedDelete === list.id) {
          armedDelete = null;
          renderTasks();
        }
      }, 3500);
      return;
    }
    armedDelete = null;
    await call("task_delete", { list: list.id });
    renderTasks();
  });
  actions.appendChild(remove);

  const rows = element.querySelector(".tasks");
  for (const [position, task] of list.tasks.entries()) {
    const row = document.createElement("div");
    row.className = `task status-${task.status}`;
    row.dataset.status = task.status;
    row.innerHTML = `
      <span class="task-id">${escapeHtml(task.id)}</span>
      <select>${STATUSES.map((status) =>
        `<option value="${status}"${status === task.status ? " selected" : ""}>${status}</option>`).join("")}</select>
      <span class="task-title" title="${task.updated_by === "human" ? "last changed by you" : "last changed by the agent"}">${escapeHtml(task.title)}</span>
      ${task.note ? `<span class="task-note">${escapeHtml(task.note)}</span>` : ""}
      <span class="task-activity"></span>`;
    row.querySelector("select").addEventListener("change", (event) =>
      call("task_update", { list: list.id, task: task.id, status: event.target.value }));
    if (!list.archived) {
      const move = document.createElement("span");
      move.className = "task-move";
      for (const [label, to, title] of [["↑", position - 1, "Move up"], ["↓", position + 1, "Move down"]]) {
        const button = document.createElement("button");
        button.className = "ghost";
        button.textContent = label;
        button.title = title;
        button.disabled = to < 0 || to >= list.tasks.length;
        button.addEventListener("click", () => call("task_move", { list: list.id, task: task.id, position: to }));
        move.appendChild(button);
      }
      // Beside the title, so it lands in the fourth column and the note keeps its own row.
      row.querySelector(".task-title").after(move);
    }
    rows.appendChild(row);
  }

  const add = element.querySelector(".task-add");
  if (add) {
    const field = add.querySelector("input");
    const submit = async () => {
      const title = field.value.trim();
      if (!title) return;
      field.value = "";
      await call("task_add", { list: list.id, title });
    };
    add.querySelector("button").addEventListener("click", submit);
    field.addEventListener("keydown", (event) => { if (event.key === "Enter") submit(); });
  }
  return element;
}

/* A list naming one endpoint of a game covers the other too, as the game's own task line does: the
 * server half of a companion game is where its server_* calls run. */
function sameGame(named, instance) {
  return named === instance || named.split(".")[0] === String(instance).split(".")[0];
}

/* Beneath a task being worked on: what its list's instances are running right now. This is what
 * ties the plan to the work without the agent doing anything. */
function paintTaskActivity() {
  // Background jobs above the lists: long work no task row may be "doing" yet.
  const filter = $("task-instance").value;
  const jobs = (activity.jobs ?? []).filter((job) =>
    !SETTLED_JOBS.includes(job.state) && (!filter || sameGame(job.instance, filter)));
  const jobBox = $("task-jobs");
  jobBox.hidden = jobs.length === 0;
  jobBox.innerHTML = jobs.length ? "<h2>Background jobs</h2>" : "";
  for (const job of jobs) jobBox.appendChild(renderJob(job));
  for (const element of document.querySelectorAll(".task-list")) {
    const list = taskLists.find((candidate) => candidate.id === element.dataset.list);
    const instances = list?.instances ?? [];
    for (const row of element.querySelectorAll(".task")) {
      const slot = row.querySelector(".task-activity");
      const call = row.dataset.status === "doing"
        ? activity.running.find((running) => instances.some((named) => sameGame(named, running.instance)))
        : null;
      slot.innerHTML = call
        ? `<span>${escapeHtml(call.tool)} ${escapeHtml(progressText(call.progress))}${call.progress?.message ? ` · ${escapeHtml(call.progress.message)}` : ""}</span>${progressBar(call.progress)}`
        : "";
    }
  }
}

// ---------------------------------------------------------------------------------
// Sessions (flight recorder)
// ---------------------------------------------------------------------------------

/* Rows the window is given at once; the same number the app hands out. */
const SESSION_PAGE = 300;

let selectedSession = null;
/* The list as last drawn, so a poll that finds nothing new leaves it alone. */
let sessionsShown = "";
let sessionSummaries = [];
/* What the timeline holds: rows `start` to `end` of the session's `total`, after the instance filter.
 * `endMs` is the session's last event when drawn; a poll that sees it unchanged fetches nothing. */
let drawn = { id: null, instance: null, endMs: -1, start: 0, end: 0, total: 0, problems: [] };
/* Thumbnails by name. Read once each: they never change, and the poll would otherwise refetch them. */
const thumbnails = new Map();
/* Thumbnails are read as their rows come into view, not all at once when a page is drawn. */
const thumbnailObserver = new IntersectionObserver((entries) => {
  for (const entry of entries) {
    if (!entry.isIntersecting) continue;
    const image = entry.target;
    thumbnailObserver.unobserve(image);
    loadThumbnail(image.dataset.thumbnail).then((source) => {
      if (source) image.src = source;
      else image.remove();
    });
  }
}, { rootMargin: "400px" });

function plural(count, noun) {
  return `${count} ${noun}${count === 1 ? "" : "s"}`;
}

function formatDate(millis) {
  const date = new Date(millis);
  const today = new Date();
  const time = date.toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" });
  return date.toDateString() === today.toDateString()
    ? `Today ${time}`
    : date.getFullYear() === today.getFullYear()
      ? `${date.toLocaleDateString([], { month: "short", day: "numeric" })} ${time}`
      : date.toLocaleDateString([], { year: "numeric", month: "short", day: "numeric" });
}

async function renderSessions() {
  const sessions = await invoke("flight_sessions");
  sessionSummaries = sessions;
  $("sessions-empty").hidden = sessions.length > 0;
  if (!sessions.some((session) => session.id === selectedSession)) {
    selectedSession = sessions[0]?.id ?? null;
  }

  const shown = JSON.stringify([selectedSession, sessions]);
  if (shown !== sessionsShown) {
    sessionsShown = shown;
    const list = $("session-list");
    list.innerHTML = "";
    for (const session of sessions) {
      const item = document.createElement("div");
      item.className = `session-item${session.id === selectedSession ? " is-selected" : ""}`;
      const minutes = Math.max(1, Math.round((session.end_ms - session.start_ms) / 60_000));
      item.innerHTML = `
        <div class="when">${escapeHtml(formatDate(session.start_ms))}</div>
        <div class="counts">${minutes} min · ${plural(session.calls, "call")}${session.screenshots ? ` · ${plural(session.screenshots, "shot")}` : ""}
          ${session.errors ? `· <span class="problems">${plural(session.errors, "problem")}</span>` : ""}</div>
        <div class="counts">${session.instances.map((instance) =>
          `<span style="--instance-colour:${colourFor(gameOf(instance))}"><span class="swatch"></span>${escapeHtml(instance)}</span>`).join(" ")}</div>`;
      item.addEventListener("click", () => {
        selectedSession = session.id;
        renderSessions();
      });
      list.appendChild(item);
    }
  }
  await renderSessionTimeline();
}

function sessionPage(start) {
  return invoke("flight_session", {
    id: selectedSession,
    instance: $("session-instance").value || null,
    start: start ?? null,
  });
}

/* Brings the timeline up to date, fetching only what it does not already hold. A session nobody is
 * working in costs nothing to keep open; one still growing has its new rows added to the end. */
async function renderSessionTimeline() {
  const container = $("session-timeline");
  const summary = sessionSummaries.find((session) => session.id === selectedSession);
  if (!summary) {
    container.innerHTML = "";
    drawn = { id: null, instance: null, endMs: -1, start: 0, end: 0, total: 0, problems: [] };
    return;
  }
  const instance = $("session-instance").value || null;
  const same = drawn.id === summary.id && drawn.instance === instance;
  if (same && drawn.endMs === summary.end_ms) return;

  if (same && drawn.end === drawn.total) {
    // Following the newest end: add what arrived, unless so much did that a fresh page is simpler.
    const page = await sessionPage(drawn.end);
    if (page.start + page.events.length === page.total) {
      takePage(page, summary);
      appendRows(page.events, page.start);
      return;
    }
  } else if (same) {
    // Reading further back. Leave the view alone; "Show later" reaches what arrived.
    drawn.endMs = summary.end_ms;
    return;
  }
  await drawPage(await sessionPage(null), summary);
}

/* Replaces the timeline with one page. */
async function drawPage(page, summary = sessionSummaries.find((session) => session.id === selectedSession)) {
  const container = $("session-timeline");
  container.innerHTML = "";
  drawn.start = page.start;
  drawn.end = page.start;
  takePage(page, summary);
  appendRows(page.events, page.start);
}

function takePage(page, summary) {
  drawn.id = summary?.id ?? selectedSession;
  drawn.instance = $("session-instance").value || null;
  drawn.endMs = summary?.end_ms ?? drawn.endMs;
  drawn.total = page.total;
  drawn.problems = page.problems;

  // The instance filter offers what this session touched.
  const select = $("session-instance");
  const options = ["", ...page.instances];
  if ([...select.options].map((option) => option.value).join("\n") !== options.join("\n")) {
    const chosen = select.value;
    select.innerHTML = '<option value="">All instances</option>';
    for (const instance of page.instances) {
      const option = document.createElement("option");
      option.value = instance;
      option.textContent = instance;
      select.appendChild(option);
    }
    select.value = page.instances.includes(chosen) ? chosen : "";
  }
}

function appendRows(events, start) {
  const container = $("session-timeline");
  const later = $("session-later");
  const fragment = document.createDocumentFragment();
  events.forEach((event, offset) => fragment.appendChild(sessionRow(event, start + offset)));
  if (later) container.insertBefore(fragment, later);
  else container.appendChild(fragment);
  drawn.end = Math.max(drawn.end, start + events.length);
  drawControls();
}

function prependRows(events, start) {
  const panel = $("panel-sessions");
  const before = panel.scrollHeight;
  const fragment = document.createDocumentFragment();
  events.forEach((event, offset) => fragment.appendChild(sessionRow(event, start + offset)));
  const first = $("session-timeline").querySelector(".session-row");
  $("session-timeline").insertBefore(fragment, first);
  drawn.start = start;
  drawControls();
  // Keep what was being read where it was.
  panel.scrollTop += panel.scrollHeight - before;
}

/* "Show earlier" above the first row and "Show later" below the last, when there is more. */
function drawControls() {
  const container = $("session-timeline");
  for (const [id, wanted, text, onClick, atTop] of [
    ["session-earlier", drawn.start > 0, `Show earlier · ${drawn.start} more`, showEarlier, true],
    ["session-later", drawn.end < drawn.total, "Show later", showLater, false],
  ]) {
    let button = $(id);
    if (!wanted) {
      button?.remove();
      continue;
    }
    if (!button) {
      button = document.createElement("button");
      button.id = id;
      button.className = "ghost session-more";
      button.addEventListener("click", onClick);
      if (atTop) container.prepend(button);
      else container.appendChild(button);
    }
    button.textContent = text;
  }
}

async function showEarlier() {
  const start = Math.max(0, drawn.start - SESSION_PAGE);
  const page = await sessionPage(start);
  prependRows(page.events.slice(0, drawn.start - page.start), page.start);
}

async function showLater() {
  const page = await sessionPage(drawn.end);
  takePage(page, sessionSummaries.find((session) => session.id === selectedSession));
  appendRows(page.events, page.start);
}

function sessionRow(event, index) {
  const row = document.createElement("div");
  row.className = `row session-row actor-${event.actor} level-${event.level}`;
  row.dataset.index = index;
  if (event.instance) row.style.setProperty("--instance-colour", colourFor(gameOf(event.instance)));
  row.innerHTML = `
    <span class="time">${event.instance ? '<span class="swatch"></span>' : ""}${formatTime(event.at)}</span>
    <span class="who">${escapeHtml(event.actor === "human" ? "you" : event.actor)}</span>
    <span class="summary">${escapeHtml(event.summary)}</span>
    <span class="extra"></span>`;
  const extra = row.querySelector(".extra");
  if (event.detail) {
    const detail = document.createElement("span");
    detail.className = "detail";
    detail.textContent = event.detail;
    extra.appendChild(detail);
  }
  if (event.kind === "tool_call" && event.arguments && Object.keys(event.arguments).length) {
    const args = document.createElement("span");
    args.className = "args is-folded";
    args.title = "Click to show all";
    args.textContent = JSON.stringify(event.arguments);
    args.addEventListener("click", () => args.classList.toggle("is-folded"));
    extra.appendChild(args);
  }
  if (event.thumbnail) {
    const image = document.createElement("img");
    image.alt = "screenshot";
    image.dataset.thumbnail = event.thumbnail;
    extra.appendChild(image);
    thumbnailObserver.observe(image);
  }
  if (!extra.childElementCount) extra.remove();
  return row;
}

async function loadThumbnail(name) {
  if (!thumbnails.has(name)) thumbnails.set(name, invoke("thumbnail", { name }));
  return thumbnails.get(name);
}

/* Goes to the next warning, error, failed or blocked call: after the one last gone to while it is
 * still in view, otherwise after the first row in view. Wraps to the first, and one outside the rows
 * drawn is fetched with the rows around it. */
async function nextProblem() {
  const problems = drawn.problems;
  if (!problems.length) {
    toast("No problems in this session");
    return;
  }
  const view = $("panel-sessions").getBoundingClientRect();
  const rowOf = (index) => document.querySelector(`#session-timeline .session-row[data-index="${index}"]`);
  const highlighted = document.querySelector(".session-row.is-highlighted");
  let from;
  if (highlighted && highlighted.getBoundingClientRect().bottom > view.top
      && highlighted.getBoundingClientRect().top < view.bottom) {
    from = +highlighted.dataset.index;
  } else {
    const top = [...document.querySelectorAll("#session-timeline .session-row")]
      .find((row) => row.getBoundingClientRect().bottom > view.top + 60);
    from = top ? +top.dataset.index - 1 : drawn.start - 1;
  }
  const target = problems.find((index) => index > from) ?? problems[0];
  if (!rowOf(target)) {
    await drawPage(await sessionPage(Math.max(0, target - 20)));
  }
  const row = rowOf(target);
  if (!row) return;
  for (const highlighted of document.querySelectorAll(".session-row.is-highlighted")) highlighted.classList.remove("is-highlighted");
  row.classList.add("is-highlighted");
  row.scrollIntoView({ block: "center", behavior: "smooth" });
}

// ---------------------------------------------------------------------------------
// Data
// ---------------------------------------------------------------------------------

const AGES = [[null, "never"], [1, "1 day"], [7, "7 days"], [14, "14 days"], [30, "30 days"],
  [90, "90 days"], [365, "1 year"]];
/* Read when the tab opens and on Refresh: asking every game to measure its folder each poll is not
 * free, and these numbers do not move by the second. */
let dataShown = false;

function formatBytes(bytes) {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  if (bytes < 1024 ** 3) return `${(bytes / 1024 / 1024).toFixed(1)} MB`;
  return `${(bytes / 1024 ** 3).toFixed(2)} GB`;
}

function ageSelect(key, retention) {
  const select = document.createElement("select");
  const current = retention[key] ?? null;
  for (const [days, label] of AGES) {
    const option = document.createElement("option");
    option.value = days ?? "";
    option.textContent = label;
    select.appendChild(option);
  }
  // An age set elsewhere (the file, the CLI) that is not one of the choices still shows.
  if (current != null && !AGES.some(([days]) => days === current)) {
    const option = document.createElement("option");
    option.value = current;
    option.textContent = `${current} days`;
    select.appendChild(option);
  }
  select.value = current ?? "";
  select.addEventListener("change", async () => {
    await call("set_retention", { kind: key, days: select.value ? Number(select.value) : null });
    toast(select.value ? `${key} will expire after ${select.value} days` : `${key} will be kept`);
  });
  return select;
}

function dataRow(kind, retentionKey, retention) {
  const row = document.createElement("tr");
  row.innerHTML = `
    <td>${escapeHtml(kind.label)}${kind.note ? `<span class="note">${escapeHtml(kind.note)}</span>` : ""}</td>
    <td class="number">${formatBytes(kind.bytes)}</td>
    <td class="number">${kind.items}</td>
    <td class="number">${kind.oldestMs ?? kind.oldest_ms ? escapeHtml(formatDate(kind.oldestMs ?? kind.oldest_ms)) : "—"}</td>
    <td class="expiry"></td>`;
  const cell = row.querySelector(".expiry");
  if (kind.expirable === false) cell.innerHTML = '<span class="muted">—</span>';
  else cell.appendChild(ageSelect(retentionKey, retention));
  return row;
}

async function renderData() {
  dataShown = true;
  const overview = await invoke("storage_overview");
  const retention = overview.retention ?? {};
  $("data-state-dir").textContent = overview.stateDirectory;

  let total = 0;
  const body = $("data-orchestrator");
  body.innerHTML = "";
  for (const kind of overview.orchestrator) {
    total += kind.bytes;
    body.appendChild(dataRow(kind, kind.kind, retention));
  }

  const games = $("data-games");
  games.innerHTML = overview.games.length ? "" : '<p class="muted">No game is connected.</p>';
  for (const game of overview.games) {
    const section = document.createElement("div");
    section.className = "data-game";
    section.style.setProperty("--instance-colour", colourFor(game.game));
    section.innerHTML = `<h3><span class="swatch"></span>${escapeHtml(game.label)}
      <span class="muted">${escapeHtml(game.directory ?? "")}</span></h3>`;
    if (game.error) {
      section.insertAdjacentHTML("beforeend", `<p class="muted">Could not ask it: ${escapeHtml(game.error)}</p>`);
    } else {
      const table = document.createElement("table");
      table.className = "gating data-table";
      table.innerHTML = "<thead><tr><th>What</th><th>Size</th><th>Items</th><th>Oldest</th><th>Expire after</th></tr></thead><tbody></tbody>";
      for (const kind of game.kinds ?? []) {
        total += kind.bytes;
        table.querySelector("tbody").appendChild(dataRow(kind, `game.${kind.kind}`, retention));
      }
      section.appendChild(table);
    }
    games.appendChild(section);
  }
  $("data-total").textContent = `${formatBytes(total)} in all`;
}

// ---------------------------------------------------------------------------------
// Settings
// ---------------------------------------------------------------------------------

const CLASSES = ["read_only", "mutating", "destructive"];
const RULES = ["allow", "ask", "deny"];

function gatingRow(label, instance, rules) {
  const row = document.createElement("tr");
  const name = document.createElement("td");
  name.textContent = label;
  row.appendChild(name);

  for (const className of CLASSES) {
    const cell = document.createElement("td");
    const select = document.createElement("select");
    for (const rule of RULES) {
      const option = document.createElement("option");
      option.value = rule;
      option.textContent = rule;
      select.appendChild(option);
    }
    select.value = rules[className];
    select.addEventListener("change", () =>
      call("set_policy_rule", { instance, class: className, rule: select.value }),
    );
    cell.appendChild(select);
    row.appendChild(cell);
  }
  return row;
}

async function renderSettings() {
  const [settings, config] = await Promise.all([
    invoke("get_settings"),
    invoke("mcp_client_config"),
  ]);
  $("mcp-config").textContent = config;

  $("strict-approval").checked = settings.strict_approval;
  $("autostart").checked = settings.autostart;
  $("require-explicit").checked = settings.require_explicit_instance_for_destructive;
  // Both places, from one source. The header is what somebody glances at; the Settings row is
  // what they copy into a bug report.
  $("app-version").textContent = settings.version;
  $("app-version-detail").textContent = settings.version;
  $("state-dir").textContent = settings.state_directory;
  $("link-port").textContent = `127.0.0.1:${settings.link_port}`;
  $("empty-port").textContent = `127.0.0.1:${settings.link_port}`;

  const roots = $("trusted-roots");
  roots.innerHTML = "";
  for (const root of await invoke("trusted_roots")) {
    const item = document.createElement("li");
    item.innerHTML = `<code>${escapeHtml(root)}</code> <button class="ghost">Remove</button>`;
    item.querySelector("button").addEventListener("click", () =>
      call("remove_trusted_root", { directory: root }),
    );
    roots.appendChild(item);
  }

  const body = $("gating");
  body.innerHTML = "";
  body.appendChild(gatingRow("Every instance", null, settings.defaults));
  for (const [instance, rules] of Object.entries(settings.per_instance)) {
    body.appendChild(gatingRow(instance, instance, rules));
  }
}

// ---------------------------------------------------------------------------------
// Wiring
// ---------------------------------------------------------------------------------

async function refresh() {
  // Prompts always, whichever panel is showing: something is blocked while one is up.
  await renderPrompts();
  if (activePanel === "instances") await renderInstances();
  else if (activePanel === "log") await renderLog();
  else if (activePanel === "settings") await renderSettings();
  else if (activePanel === "tasks") await renderTasks();
  else if (activePanel === "pipelines") await renderPipelines();
  else if (activePanel === "sessions") await renderSessions();
  else if (activePanel === "data") {
    if (!dataShown) await renderData();
  }
  else if (activePanel === "detail") {
    // The header needs the roster, so it is read first.
    await renderInstances();
    await renderDetail();
    return;
  }

  // The roster feeds the header and the log's filter, so it is refreshed even when not visible.
  if (activePanel !== "instances") await renderInstances();
}

function showPanel(name) {
  activePanel = name;
  dataShown = false;
  for (const tab of document.querySelectorAll(".tab")) {
    // The detail view belongs to the Instances tab: it is one of them, looked at closely.
    tab.classList.toggle("is-active", tab.dataset.panel === (name === "detail" ? "instances" : name));
  }
  for (const panel of document.querySelectorAll(".panel")) {
    panel.hidden = panel.id !== `panel-${name}`;
  }
  refresh();
}

for (const tab of document.querySelectorAll(".tab")) {
  tab.addEventListener("click", () => showPanel(tab.dataset.panel));
}

$("log-search").addEventListener("input", (event) => {
  filters.text = event.target.value;
  renderLog();
});
for (const [id, key] of [["log-instance", "instance"], ["log-actor", "actor"], ["log-level", "level"]]) {
  $(id).addEventListener("change", (event) => {
    filters[key] = event.target.value;
    renderLog();
  });
}

$("log-export").addEventListener("click", async () => {
  const path = await call("export_events", { instance: filters.instance || null });
  toast(`Written to ${path}`);
});

$("copy-config").addEventListener("click", async () => {
  await navigator.clipboard.writeText($("mcp-config").textContent);
  toast("Configuration copied");
});

$("strict-approval").addEventListener("change", (event) =>
  call("set_strict_approval", { strict: event.target.checked }),
);
$("trusted-root-add").addEventListener("click", async () => {
  const directory = $("trusted-root-new").value.trim();
  if (!directory) return;
  await call("add_trusted_root", { directory });
  $("trusted-root-new").value = "";
});
$("require-explicit").addEventListener("change", (event) =>
  call("set_require_explicit_instance", { require: event.target.checked }),
);
$("autostart").addEventListener("change", async (event) => {
  try {
    await invoke("set_autostart", { enabled: event.target.checked });
  } catch (error) {
    // Put the box back to what the system actually says, rather than leaving it showing a state
    // that was never applied.
    toast(String(error));
    event.target.checked = await invoke("get_autostart");
  }
});

listen("mcmcp://changed", refresh);
listen("mcmcp://activity", (event) => onActivity(event.payload));
listen("mcmcp://tasks", () => { if (activePanel === "tasks") renderTasks(); });

$("task-new-create").addEventListener("click", async () => {
  const title = $("task-new").value.trim();
  if (!title) return;
  $("task-new").value = "";
  await call("task_create", { title });
});
$("task-new").addEventListener("keydown", (event) => {
  if (event.key === "Enter") $("task-new-create").click();
});
$("task-show-archived").addEventListener("change", renderTasks);

$("session-instance").addEventListener("change", renderSessionTimeline);

$("data-refresh").addEventListener("click", renderData);
$("data-clean").addEventListener("click", async () => {
  const done = await call("clean_up_now");
  toast(done.length ? `Removed: ${done.join("; ")}` : "Nothing was old enough to remove");
  renderData();
});
$("session-next-problem").addEventListener("click", nextProblem);
$("session-export").addEventListener("click", async () => {
  if (!selectedSession) return;
  const path = await call("export_session", { id: selectedSession, redact: $("session-redact").checked });
  toast(`Written to ${path}`);
});
$("task-instance").addEventListener("change", renderTasks);

$("detail-back").addEventListener("click", () => {
  detailInstance = null;
  showPanel("instances");
});
$("detail-log-refresh").addEventListener("click", loadGameLog);
$("detail-undo-refresh").addEventListener("click", loadUndoPoints);
$("detail-marks-refresh").addEventListener("click", loadMarks);
$("detail-pin-map").addEventListener("click", showPinMap);
$("detail-pin-image").addEventListener("click", pickPin);
$("detail-pin-drop").addEventListener("click", dropPin);
$("detail-pin-text").addEventListener("keydown", (event) => { if (event.key === "Enter") dropPin(); });

/* Elapsed times on running calls tick even when no progress arrives. */
setInterval(() => {
  if (activePanel === "detail" && activity.running.length > 0) renderDetailActivity();
}, 1000);

/* The game log is asked of the game, so it is re-read slowly and only while somebody is looking. */
setInterval(() => {
  if (activePanel === "detail") loadGameLog();
}, 10_000);

invoke("activity_snapshot").then(onActivity);

/* A slow poll behind the event. Events are the fast path; this is what keeps the window honest if
 * one is ever missed, which is cheap insurance for a panel somebody trusts to tell them what is
 * happening to their game. */
setInterval(refresh, 4000);

refresh();
