//! Running pipelines: the store that keeps them on disk, the executor, and `mcmcp_pipeline`.
//!
//! # How a step reaches a game
//!
//! Exactly as an agent's call does: a `tools/call` handed to the [`Router`] under the pipeline's own
//! [`Caller`], so gating, the activity view, the event log and the game's per-agent accounting all see
//! it. The pipeline is one more agent, with a name ("mcmcp-pipeline") and caps of its own.
//!
//! # Stopping
//!
//! The first failed gate stops the pipeline (or that item, with `onItemFail: next`), and nothing runs
//! blindly past it. What needs a person — a lease not granted in time, an emergency stop, a game that
//! went away, an owner's pause — *pauses* instead, which `resume` carries on from. A cancel stops the
//! call in flight and kills every process a step started.
//!
//! # Resuming
//!
//! Every step's outcome is on disk as it happens. Resuming runs the pipeline again from the top and
//! skips what is already done, so only the step that failed or paused, and what follows, runs. A step
//! that was in flight when the orchestrator stopped has an unknown effect: a job step re-attaches to
//! its server job, a step marked `idempotent` (or a read-only tool) runs again, and anything else
//! waits for the agent to say `rerun` or `skip`.

use anyhow::Result;
use serde_json::{Map, Value, json};
use std::collections::{BTreeMap, HashMap};
use std::future::Future;
use std::path::{Path, PathBuf};
use std::pin::Pin;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock, Weak};
use std::time::Duration;
use tokio::sync::{oneshot, watch};
use tracing::{debug, warn};

use super::expect;
use super::images;
use super::process;
use super::record::{self, ItemRecord, Run, State, Status, Stop};
use super::schedule::{Limits, Priority, Queue};
use super::spec::{self, Kind, OnItemFail, Spec, Step};
use super::template::{self, Scope};
use crate::caller::Caller;
use crate::control::Authority;
use crate::events::{Actor, Event, EventKind, Level, now_millis};
use crate::router::Router;

/// The client name a pipeline's calls carry to the game.
pub const CLIENT_NAME: &str = "mcmcp-pipeline";

/// The longest `status` waits, in seconds; a client gives up on a call that says nothing for longer.
pub const MAX_WAIT_SECONDS: u64 = 120;

/// The most one `job` step sends in one submit, in bytes of ops: under the link's 4 MiB frame.
const OPS_PER_SUBMIT_BYTES: usize = 2_500_000;

/// The most ops one submit sends: under `apply_ops`' own 50,000, whatever their length.
const OPS_PER_SUBMIT: usize = 40_000;

/// How long a step keeps retrying a server that says it is busy before failing.
const BUSY_PATIENCE: Duration = Duration::from_secs(30 * 60);

/// The most of a step's result kept in the record, in bytes of JSON.
const KEPT_RESULT_BYTES: usize = 16 * 1024;

/// What stopped a step, and so the item and maybe the pipeline.
#[derive(Debug)]
pub(super) enum Halt {
    /// A gate failed or the step could not run: the pipeline's `failed`.
    Failed {
        step: String,
        kind: &'static str,
        message: String,
    },
    /// Needs a person: the pipeline's `paused`.
    Pause {
        step: String,
        kind: &'static str,
        message: String,
    },
    Cancelled,
}

/// The live controls of a run that is queued or running.
struct Live {
    cancel: watch::Sender<bool>,
    pause: Arc<AtomicBool>,
}

struct Inner {
    runs: BTreeMap<String, Run>,
    live: HashMap<String, Live>,
}

/// Who runs and who waits (#250): the pure [`Queue`] decides, and this tells the chosen to go.
struct Scheduler {
    queue: Queue,
    limits: Limits,
    /// The go-ahead for each waiting run, taken when it is sent.
    go: HashMap<String, oneshot::Sender<()>>,
}

/// How often a running orchestrator looks for settings changed by `pipeline config`.
const SETTINGS_POLL: Duration = Duration::from_secs(2);

pub struct Pipelines {
    /// `None` keeps runs in memory only: tests.
    directory: Option<PathBuf>,
    /// For the trusted roots a `run` step must be under.
    state_directory: Option<PathBuf>,
    inner: Mutex<Inner>,
    router: OnceLock<Weak<Router>>,
    changed: watch::Sender<u64>,
    /// When both are held, this one is taken first, then `inner`.
    scheduler: Mutex<Scheduler>,
    next_request: AtomicU64,
}

impl Pipelines {
    pub fn in_memory() -> Self {
        Self::new(None, None, BTreeMap::new())
    }

    fn new(
        directory: Option<PathBuf>,
        state_directory: Option<PathBuf>,
        runs: BTreeMap<String, Run>,
    ) -> Self {
        let (changed, _) = watch::channel(0);
        let limits = state_directory.as_deref().map(Limits::load).unwrap_or_default();
        Self {
            directory,
            state_directory,
            inner: Mutex::new(Inner {
                runs,
                live: HashMap::new(),
            }),
            router: OnceLock::new(),
            changed,
            scheduler: Mutex::new(Scheduler {
                queue: Queue::default(),
                limits,
                go: HashMap::new(),
            }),
            next_request: AtomicU64::new(1),
        }
    }

    /// Reads every run kept in `directory`. One that was running when the orchestrator stopped is
    /// marked interrupted, with the step it was on.
    pub fn load(directory: impl Into<PathBuf>, state_directory: impl Into<PathBuf>) -> Result<Self> {
        let directory = directory.into();
        std::fs::create_dir_all(&directory)?;
        let mut runs = BTreeMap::new();
        for entry in std::fs::read_dir(&directory)? {
            let path = entry?.path();
            if path.extension().and_then(|extension| extension.to_str()) != Some("json") {
                continue;
            }
            let loaded = std::fs::read_to_string(&path)
                .map_err(anyhow::Error::from)
                .and_then(|text| serde_json::from_str::<Run>(&text).map_err(Into::into));
            match loaded {
                Ok(mut run) => {
                    if matches!(run.state, State::Running | State::Queued) {
                        interrupt(&mut run);
                        let text = serde_json::to_vec(&run).unwrap_or_default();
                        let _ = write_atomically(&path, &text);
                    }
                    runs.insert(run.id.clone(), run);
                }
                Err(error) => {
                    warn!(path = %path.display(), %error, "skipped a pipeline record that would not load")
                }
            }
        }
        Ok(Self::new(Some(directory), Some(state_directory.into()), runs))
    }

    /// Gives the pipelines the router their steps go through. Called once, after both exist.
    pub fn attach(&self, router: Weak<Router>) {
        let _ = self.router.set(router);
    }

    pub(super) fn router(&self) -> Option<Arc<Router>> {
        self.router.get().and_then(Weak::upgrade)
    }

    /// Wakes whenever a run changes.
    pub fn subscribe(&self) -> watch::Receiver<u64> {
        self.changed.subscribe()
    }

    pub fn get(&self, id: &str) -> Option<Run> {
        self.inner.lock().expect("pipelines lock").runs.get(id).cloned()
    }

    /// The pipeline a task list mirrors, and its state: `None` for a list an agent or a person keeps.
    pub fn mirrored_by(&self, task_list: &str) -> Option<(String, State)> {
        self.inner
            .lock()
            .expect("pipelines lock")
            .runs
            .values()
            .find(|run| run.task_list.as_deref() == Some(task_list))
            .map(|run| (run.id.clone(), run.state))
    }

    /// Every run, newest first.
    pub fn all(&self) -> Vec<Run> {
        let mut runs: Vec<Run> = self
            .inner
            .lock()
            .expect("pipelines lock")
            .runs
            .values()
            .cloned()
            .collect();
        runs.sort_by_key(|run| std::cmp::Reverse(run.created_ms));
        runs
    }

    /// Changes a run, saves it, and tells waiters. Returns the run as changed.
    fn update(&self, id: &str, change: impl FnOnce(&mut Run)) -> Option<Run> {
        let run = {
            let mut inner = self.inner.lock().expect("pipelines lock");
            let run = inner.runs.get_mut(id)?;
            change(run);
            run.version += 1;
            run.updated_ms = now_millis();
            run.clone()
        };
        self.save(&run);
        self.changed.send_modify(|generation| *generation += 1);
        Some(run)
    }

    /// Archives a run, or brings one back. One still queued or running is refused: archiving it would
    /// hide work that is happening.
    pub fn set_archived(&self, id: &str, archived: bool) -> Result<Run, String> {
        let run = self.known(id)?;
        if archived && !run.state.is_stopped() {
            return Err(format!(
                "Pipeline {id} is {}; only one that has stopped can be archived. Cancel it first, or wait.",
                run.state.name()
            ));
        }
        if run.archived == archived {
            return Ok(run);
        }
        self.update(id, |run| run.archived = archived)
            .ok_or_else(|| format!("There is no pipeline '{id}'."))
    }

    /// Archives every done or cancelled run that is not archived yet. How many it archived.
    pub fn archive_finished(&self) -> usize {
        let finished: Vec<String> = self
            .all()
            .into_iter()
            .filter(|run| !run.archived && run.state.is_final())
            .map(|run| run.id)
            .collect();
        finished
            .iter()
            .filter(|id| self.set_archived(id, true).is_ok())
            .count()
    }

    fn save(&self, run: &Run) {
        let Some(directory) = &self.directory else {
            return;
        };
        match serde_json::to_vec(run) {
            Ok(bytes) => {
                if let Err(error) = write_atomically(&directory.join(format!("{}.json", run.id)), &bytes) {
                    warn!(%error, id = %run.id, "could not save a pipeline record");
                }
            }
            Err(error) => warn!(%error, "could not serialise a pipeline record"),
        }
    }

    fn run_directory(&self, id: &str) -> PathBuf {
        match &self.directory {
            Some(directory) => directory.join(id),
            None => std::env::temp_dir().join("mcmcp-pipelines").join(id),
        }
    }

    // ------------------------------------------------------------------
    // The tool
    // ------------------------------------------------------------------

    /// `mcmcp_pipeline`. Every refusal is a tool error naming what to do instead.
    pub async fn tool(self: Arc<Self>, arguments: &Map<String, Value>, submitted_by: &str) -> Value {
        let op = arguments.get("op").and_then(Value::as_str).unwrap_or("status");
        let id = arguments
            .get("id")
            .and_then(Value::as_str)
            .map(str::trim)
            .unwrap_or("");
        let result = match op {
            "submit" => self.submit(arguments, submitted_by).await,
            "status" => self.status(id, arguments).await,
            "list" => Ok(self.list(arguments)),
            "cancel" => self.cancel(id),
            "pause" => self.pause(id),
            "resume" => self.resume(id, arguments).await,
            "archive" | "unarchive" => self.archive_op(id, arguments, op == "archive"),
            "reprioritize" => self.reprioritize_op(id, arguments),
            "help" => Ok(json!({"help": HELP})),
            other => Err(format!(
                "'op' is submit, status, list, cancel, pause, resume, reprioritize, archive, unarchive or \
                 help, not '{other}'."
            )),
        };
        match result {
            Ok(value) => structured(value),
            Err(message) => error_result(&message),
        }
    }

    /// `reprioritize {id, priority}`.
    fn reprioritize_op(&self, id: &str, arguments: &Map<String, Value>) -> Result<Value, String> {
        let priority = match arguments.get("priority").and_then(Value::as_str) {
            Some(text) => Priority::parse(text)?,
            None => return Err("Give 'priority': high, normal or low.".into()),
        };
        let run = self.reprioritize(id, priority)?;
        let mut answer = run.to_json(false, now_millis());
        if let Some(position) = self.queue_position(id) {
            answer["queuePosition"] = json!(position);
        }
        answer["slots"] = json!(self.slots()["line"]);
        Ok(answer)
    }

    /// `priority` as an argument: `None` when not given.
    fn priority_argument(arguments: &Map<String, Value>) -> Result<Option<Priority>, String> {
        match arguments.get("priority") {
            None | Some(Value::Null) => Ok(None),
            Some(Value::String(text)) => Priority::parse(text).map(Some),
            Some(_) => Err("'priority' is high, normal or low.".into()),
        }
    }

    fn known(&self, id: &str) -> Result<Run, String> {
        if id.is_empty() {
            return Err("Give 'id': the pipeline's id, as submit returned it. op 'list' lists them.".into());
        }
        self.get(id).ok_or_else(|| {
            let recent: Vec<String> = self.all().into_iter().take(5).map(|run| run.id).collect();
            format!(
                "There is no pipeline '{id}'.{}",
                if recent.is_empty() {
                    String::new()
                } else {
                    format!(" Recent: {}.", recent.join(", "))
                }
            )
        })
    }

    async fn submit(
        self: &Arc<Self>,
        arguments: &Map<String, Value>,
        submitted_by: &str,
    ) -> Result<Value, String> {
        let Some(raw) = arguments.get("spec") else {
            return Err(
                "Give 'spec': the pipeline, {label?, instance?, cwd?, foreach?, steps: [...]}. op 'help' \
                        describes it."
                    .into(),
            );
        };
        // A spec handed over as a JSON string (a model sometimes does) is read as the JSON it holds.
        let raw = match raw {
            Value::String(text) => serde_json::from_str::<Value>(text)
                .map_err(|error| format!("'spec' is text that is not JSON: {error}"))?,
            other => other.clone(),
        };
        let dry = arguments.get("dryRun").and_then(Value::as_bool).unwrap_or(false);
        let priority_override = Self::priority_argument(arguments)?;
        let spec = match spec::parse_all(&raw) {
            Ok(spec) => spec,
            // Every problem the spec has, in one answer: a dry run that named one at a time cost a
            // submit per mistake (#245).
            Err(problems) if dry => {
                return Ok(json!({
                    "dryRun": true,
                    "ok": false,
                    "problems": problems,
                    "note": "Nothing ran. The spec did not parse; fix these and dry-run again (the checks \
                             against the games run once it parses).",
                }));
            }
            Err(problems) => {
                return Err(format!(
                    "Not submitted; nothing ran. {} problem(s): {}",
                    problems.len(),
                    problems.join(" | ")
                ));
            }
        };
        let router = self
            .router()
            .ok_or("The orchestrator is not ready to run pipelines yet.")?;
        let check = self.check(&spec, &router).await;
        if dry {
            return Ok(json!({
                "dryRun": true,
                "ok": check.problems.is_empty(),
                "problems": check.problems,
                "warnings": check.warnings,
                "plan": check.plan,
                "note": if check.problems.is_empty() {
                    "Nothing ran. Submit the same spec without dryRun to run it."
                } else {
                    "Nothing ran. Fix the problems and dry-run again."
                },
            }));
        }
        if !check.problems.is_empty() {
            return Err(format!(
                "Not submitted; nothing ran. {} problem(s): {}",
                check.problems.len(),
                check
                    .problems
                    .iter()
                    .take(8)
                    .cloned()
                    .collect::<Vec<_>>()
                    .join(" | ")
            ));
        }
        let id = self.new_id();
        let directory = self.run_directory(&id);
        let items: Vec<ItemRecord> = match &spec.foreach {
            Some(foreach) => foreach
                .items
                .iter()
                .map(|item| ItemRecord::new(&item_key(item)))
                .collect(),
            None => vec![ItemRecord::new("")],
        };
        let run = Run {
            id: id.clone(),
            label: spec.label.clone(),
            spec: raw,
            state: State::Queued,
            created_ms: now_millis(),
            started_ms: None,
            ended_ms: None,
            // Who, as a person watching would know them: the agent's own name for itself, and the
            // MCP client it came through.
            submitted_by: match arguments
                .get("by")
                .and_then(Value::as_str)
                .map(str::trim)
                .filter(|by| !by.is_empty())
            {
                // The client's name when it gave one; "agent" says nothing beside an agent's own name.
                Some(by) if submitted_by == "agent" => record::first_chars(by, 60),
                Some(by) => format!("{} ({submitted_by})", record::first_chars(by, 60)),
                None => submitted_by.to_string(),
            },
            items,
            stop: None,
            activity: None,
            task_list: None,
            directory: directory.display().to_string().replace('\\', "/"),
            version: 0,
            updated_ms: 0,
            archived: false,
            priority: priority_override.or(spec.priority).unwrap_or_default(),
        };
        self.inner
            .lock()
            .expect("pipelines lock")
            .runs
            .insert(id.clone(), run.clone());
        self.save(&run);
        if spec.task_list {
            self.create_task_list(&id, &spec, &router);
        }
        self.start(&id);
        let mut answer = self
            .get(&id)
            .map(|run| run.to_json(false, now_millis()))
            .unwrap_or_default();
        let queued = match self.queue_position(&id) {
            Some(position) => format!(
                "Queued ({}, {position} in line). ",
                self.slots()["line"].as_str().unwrap_or("")
            ),
            None => "Started. ".to_string(),
        };
        answer["note"] = json!(format!(
            "{queued}Wait for it with op 'status' and 'wait' (up to {MAX_WAIT_SECONDS} s a call), or from a \
             shell, `mcmcp-orchestrator pipeline wait {id}`, which blocks until it stops and exits 0 done, 1 \
             failed, 2 paused, 3 cancelled, 4 interrupted."
        ));
        if !check.warnings.is_empty() {
            answer["warnings"] = json!(check.warnings);
        }
        Ok(answer)
    }

    fn new_id(&self) -> String {
        let inner = self.inner.lock().expect("pipelines lock");
        let base = now_millis() / 1000 % 1_000_000;
        let mut n = 0u64;
        loop {
            let id = format!("p{}", to_base36(base * 10 + n));
            if !inner.runs.contains_key(&id) {
                return id;
            }
            n += 1;
        }
    }

    async fn status(&self, id: &str, arguments: &Map<String, Value>) -> Result<Value, String> {
        let run = self.known(id)?;
        let wait = arguments
            .get("wait")
            .and_then(Value::as_u64)
            .unwrap_or(0)
            .min(MAX_WAIT_SECONDS);
        let detail = arguments.get("detail").and_then(Value::as_bool).unwrap_or(false);
        let run = if wait > 0 && !run.state.is_stopped() {
            self.wait_until_stopped(id, Duration::from_secs(wait))
                .await
                .unwrap_or(run)
        } else {
            run
        };
        let mut answer = run.to_json(detail, now_millis());
        if let Some(position) = self.queue_position(id) {
            answer["queuePosition"] = json!(position);
            answer["slots"] = json!(self.slots()["line"]);
        }
        Ok(answer)
    }

    /// Waits until the run is no longer queued or running, or `limit` passes. The run as it is then.
    pub async fn wait_until_stopped(&self, id: &str, limit: Duration) -> Option<Run> {
        let mut changes = self.subscribe();
        let deadline = tokio::time::Instant::now() + limit;
        loop {
            let run = self.get(id)?;
            if run.state.is_stopped() {
                return Some(run);
            }
            match tokio::time::timeout_at(deadline, changes.changed()).await {
                Ok(Ok(())) => continue,
                _ => return self.get(id),
            }
        }
    }

    /// `archive` / `unarchive`: one run by `id`, or several by `ids`.
    fn archive_op(&self, id: &str, arguments: &Map<String, Value>, archived: bool) -> Result<Value, String> {
        let mut ids: Vec<String> = arguments
            .get("ids")
            .and_then(Value::as_array)
            .map(|ids| {
                ids.iter()
                    .filter_map(Value::as_str)
                    .map(|id| id.trim().to_string())
                    .filter(|id| !id.is_empty())
                    .collect()
            })
            .unwrap_or_default();
        if !id.is_empty() {
            ids.push(id.to_string());
        }
        if ids.is_empty() {
            return Err("Give 'id' (or 'ids'): the pipeline(s) to archive. op 'list' lists them.".into());
        }
        let mut done = Vec::new();
        let mut refused = Vec::new();
        for id in ids.iter().take(200) {
            match self.set_archived(id, archived) {
                Ok(run) => done.push(run.id),
                Err(problem) => refused.push(problem),
            }
        }
        if done.is_empty() {
            return Err(refused.join(" "));
        }
        let mut answer = json!({});
        answer[if archived { "archived" } else { "unarchived" }] = json!(done);
        if !refused.is_empty() {
            answer["refused"] = json!(refused);
        }
        Ok(answer)
    }

    fn list(&self, arguments: &Map<String, Value>) -> Value {
        let limit = arguments
            .get("limit")
            .and_then(Value::as_u64)
            .unwrap_or(20)
            .clamp(1, 200) as usize;
        let include_archived = arguments
            .get("includeArchived")
            .and_then(Value::as_bool)
            .unwrap_or(false);
        let now = now_millis();
        let all = self.all();
        let archived = all.iter().filter(|run| run.archived).count();
        let runs: Vec<Value> = all
            .into_iter()
            .filter(|run| include_archived || !run.archived)
            .take(limit)
            .map(|run| {
                let mut line = json!({
                    "id": run.id,
                    "state": run.state.name(),
                    "created": run.created_ms,
                    "line": run.summary(now).lines().next().unwrap_or("").to_string(),
                });
                if let Some(label) = &run.label {
                    line["label"] = json!(label);
                }
                if run.archived {
                    line["archived"] = json!(true);
                }
                if run.state == State::Queued || !run.priority.is_normal() {
                    line["priority"] = json!(run.priority.name());
                }
                if let Some(position) = self.queue_position(&run.id) {
                    line["queuePosition"] = json!(position);
                }
                line
            })
            .collect();
        let slots = self.slots();
        let mut answer = json!({ "slots": slots["line"], "pipelines": runs });
        if archived > 0 && !include_archived {
            answer["archivedHidden"] = json!(archived);
        }
        answer
    }

    fn cancel(&self, id: &str) -> Result<Value, String> {
        let run = self.known(id)?;
        if run.state.is_final() {
            return Err(format!("Pipeline {id} has already ended ({}).", run.state.name()));
        }
        let live = {
            let inner = self.inner.lock().expect("pipelines lock");
            inner.live.get(id).map(|live| live.cancel.clone())
        };
        match live {
            Some(cancel) => {
                let _ = cancel.send(true);
                self.update(id, |run| {
                    run.activity = Some("cancelling: stopping the step in flight".into())
                });
            }
            None => {
                self.update(id, |run| {
                    run.state = State::Cancelled;
                    run.ended_ms = Some(now_millis());
                    run.stop = Some(Stop {
                        item: String::new(),
                        step: String::new(),
                        kind: "cancelled".into(),
                        message: "Cancelled while it was stopped.".into(),
                    });
                });
            }
        }
        Ok(self
            .get(id)
            .map(|run| run.to_json(false, now_millis()))
            .unwrap_or_default())
    }

    fn pause(&self, id: &str) -> Result<Value, String> {
        let run = self.known(id)?;
        let flag = {
            let inner = self.inner.lock().expect("pipelines lock");
            inner.live.get(id).map(|live| Arc::clone(&live.pause))
        };
        let Some(flag) = flag else {
            return Err(format!("Pipeline {id} is not running ({}).", run.state.name()));
        };
        flag.store(true, Ordering::SeqCst);
        self.update(id, |run| {
            run.activity = Some("pausing once the step in flight ends".into());
        });
        let mut answer = self
            .get(id)
            .map(|run| run.to_json(false, now_millis()))
            .unwrap_or_default();
        answer["note"] =
            json!("It pauses when the step in flight ends; a process or a write is not cut off half way.");
        Ok(answer)
    }

    /// `resume`. What each option does to a step that failed, as against one that was in flight when
    /// the orchestrator stopped (interrupted), is the table in [`HELP`]; keep the two in step.
    async fn resume(self: &Arc<Self>, id: &str, arguments: &Map<String, Value>) -> Result<Value, String> {
        let run = self.known(id)?;
        if !matches!(run.state, State::Paused | State::Failed | State::Interrupted) {
            return Err(format!(
                "Pipeline {id} is {}; only a paused, failed or interrupted one resumes.",
                run.state.name()
            ));
        }
        // A corrected spec replaces the stored one from here on: what a gate written wrong needs, since
        // resuming the old spec would fail the same way. Records are kept by step id.
        let replacement = match arguments.get("spec") {
            None | Some(Value::Null) => None,
            Some(raw) => {
                let raw = match raw {
                    Value::String(text) => serde_json::from_str::<Value>(text)
                        .map_err(|error| format!("'spec' is text that is not JSON: {error}"))?,
                    other => other.clone(),
                };
                let spec = spec::parse(&raw)?;
                let keys: Vec<String> = match &spec.foreach {
                    Some(foreach) => foreach.items.iter().map(item_key).collect(),
                    None => vec![String::new()],
                };
                let old: Vec<&str> = run.items.iter().map(|item| item.key.as_str()).collect();
                if keys.iter().map(String::as_str).ne(old.iter().copied()) {
                    return Err(
                        "'spec': a resumed pipeline keeps its items, and this spec's foreach names different \
                         ones. Give the same items in the same order, or submit it as a new pipeline."
                            .into(),
                    );
                }
                let router = self
                    .router()
                    .ok_or("The orchestrator is not ready to run pipelines yet.")?;
                let check = self.check(&spec, &router).await;
                if !check.problems.is_empty() {
                    return Err(format!(
                        "Not resumed; the new spec has {} problem(s): {}",
                        check.problems.len(),
                        check
                            .problems
                            .iter()
                            .take(8)
                            .cloned()
                            .collect::<Vec<_>>()
                            .join(" | ")
                    ));
                }
                Some((raw, spec))
            }
        };
        let spec = match &replacement {
            Some((_, spec)) => spec.clone(),
            None => spec::parse(&run.spec)?,
        };
        let rerun = arguments.get("rerun").and_then(Value::as_bool).unwrap_or(false);
        let skip = arguments.get("skip").and_then(Value::as_bool).unwrap_or(false);
        if rerun && skip {
            return Err("Say rerun or skip, not both.".into());
        }
        let from = arguments
            .get("from")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|from| !from.is_empty());
        let all_steps = spec::walk(&spec.steps);
        let order: Vec<String> = all_steps.iter().map(|step| step.id.clone()).collect();
        // 'from' is checked before anything changes, so a mistyped one changes nothing.
        let from = match from {
            None => None,
            Some(from) => {
                let (item_key, step_id) = match from.split_once('/') {
                    Some((item, step)) => (Some(item.trim().to_string()), step.trim().to_string()),
                    None => (None, from.to_string()),
                };
                if let Some(key) = &item_key
                    && !run.items.iter().any(|item| &item.key == key)
                {
                    return Err(format!("'from': there is no item '{key}'."));
                }
                let Some(position) = order.iter().position(|id| *id == step_id) else {
                    return Err(format!(
                        "'from': there is no step '{step_id}'. Steps: {}.",
                        order.join(", ")
                    ));
                };
                Some((item_key, position))
            }
        };
        // What was in flight when it stopped and needs a decision.
        let mut undecided = Vec::new();
        for item in &run.items {
            for record in &item.steps {
                if record.status != Status::Interrupted {
                    continue;
                }
                let Some(step) = all_steps.iter().find(|step| step.id == record.id) else {
                    continue;
                };
                if !safe_to_rerun(step, record) {
                    undecided.push(where_(&item.key, &record.id));
                }
            }
        }
        if !undecided.is_empty() && !rerun && !skip && from.is_none() {
            return Err(format!(
                "These were running when the orchestrator stopped, so whether they took effect is unknown: {}. \
                 Check the world, then resume with rerun: true to run them again, or skip: true to count them \
                 done.",
                undecided.join(", ")
            ));
        }
        let from_label = arguments
            .get("from")
            .and_then(Value::as_str)
            .map(str::trim)
            .unwrap_or("")
            .to_string();
        let mut passed_over = 0usize;
        self.update(id, |run| {
            if let Some((raw, spec)) = &replacement {
                run.spec = raw.clone();
                run.label = spec.label.clone();
                if let Some(priority) = spec.priority {
                    run.priority = priority;
                }
            }
            if let Some((item_key, position)) = &from {
                // An item named applies to that item; none, to every item that did not finish: the one
                // it stopped at, and with onItemFail next every one that failed.
                let targets: Vec<usize> = match item_key {
                    Some(key) => run
                        .items
                        .iter()
                        .position(|item| &item.key == key)
                        .into_iter()
                        .collect(),
                    None => {
                        let mut targets: Vec<usize> =
                            run.items
                                .iter()
                                .enumerate()
                                .filter(|(_, item)| {
                                    matches!(
                                        item.status,
                                        Status::Failed | Status::Interrupted | Status::Running
                                    ) || item.steps.iter().any(|step| {
                                        matches!(step.status, Status::Failed | Status::Interrupted)
                                    })
                                })
                                .map(|(index, _)| index)
                                .collect();
                        if let Some(stop) = &run.stop
                            && let Some(index) = run.items.iter().position(|item| item.key == stop.item)
                            && !targets.contains(&index)
                        {
                            targets.push(index);
                        }
                        targets
                    }
                };
                for index in targets {
                    let item = &mut run.items[index];
                    // Before 'from': a step that failed or was cut off is passed over, not run again.
                    // That is what starting from a later step means.
                    for earlier in &order[..*position] {
                        if let Some(record) = item.steps.iter_mut().find(|record| &record.id == earlier)
                            && matches!(record.status, Status::Failed | Status::Interrupted)
                        {
                            record.status = Status::Skipped;
                            record.line = format!("passed over: resumed from '{from_label}'");
                            passed_over += 1;
                        }
                    }
                    for later in &order[*position..] {
                        if let Some(record) = item.steps.iter_mut().find(|record| &record.id == later) {
                            record.status = Status::Pending;
                        }
                    }
                    // A player block around a step that runs again runs again too, to take the lease.
                    for step in &all_steps {
                        if let Kind::Player { steps, .. } = &step.kind
                            && spec::walk(steps)
                                .iter()
                                .any(|inner| order[*position..].contains(&inner.id))
                            && let Some(record) = item.steps.iter_mut().find(|record| record.id == step.id)
                        {
                            record.status = Status::Pending;
                        }
                    }
                    item.status = Status::Pending;
                }
            }
            // skip passes over a failed step only where the run stopped: in a batch with onItemFail
            // next, other items' failures are not waved through by a skip meant for this one.
            let stopped_at = run
                .stop
                .as_ref()
                .map(|stop| (stop.item.clone(), stop.step.clone()));
            for item in &mut run.items {
                for record in &mut item.steps {
                    let player_block = all_steps
                        .iter()
                        .any(|step| step.id == record.id && matches!(step.kind, Kind::Player { .. }));
                    let is_stop = stopped_at.as_ref().is_some_and(|(stop_item, stop_step)| {
                        *stop_item == item.key && *stop_step == record.id
                    });
                    match record.status {
                        // skip: the step that stopped it, failed or cut off, counts as passed over. A
                        // player block is not itself skipped: it runs again around what is left.
                        Status::Interrupted | Status::Failed
                            if skip && !player_block && (record.status == Status::Interrupted || is_stop) =>
                        {
                            record.line = format!(
                                "skipped by resume (it had {})",
                                if record.status == Status::Failed {
                                    "failed"
                                } else {
                                    "been in flight when the orchestrator stopped"
                                }
                            );
                            record.status = Status::Skipped;
                        }
                        Status::Interrupted | Status::Failed | Status::Running => {
                            record.status = Status::Pending
                        }
                        _ => {}
                    }
                }
                if matches!(
                    item.status,
                    Status::Failed | Status::Interrupted | Status::Running
                ) {
                    item.status = Status::Pending;
                }
            }
            run.state = State::Queued;
            run.stop = None;
            run.ended_ms = None;
            run.archived = false;
            run.activity = Some("resumed".into());
        });
        self.start(id);
        let mut answer = self
            .get(id)
            .map(|run| run.to_json(false, now_millis()))
            .unwrap_or_default();
        if passed_over > 0 {
            answer["passedOver"] = json!(passed_over);
        }
        if replacement.is_some() {
            answer["specReplaced"] = json!(true);
        }
        Ok(answer)
    }

    // ------------------------------------------------------------------
    // Checking before running
    // ------------------------------------------------------------------

    async fn check(&self, spec: &Spec, router: &Router) -> Check {
        let mut check = Check::default();
        let aggregate = router.tool_catalogue().await;
        let definitions: HashMap<String, &Value> = aggregate
            .tools
            .iter()
            .filter_map(|tool| Some((tool.get("name")?.as_str()?.to_string(), tool)))
            .collect();
        let roots = self.trusted_roots();
        let items: Vec<Value> = match &spec.foreach {
            Some(foreach) => foreach.items.clone(),
            None => vec![Value::Null],
        };
        let all_steps = spec::walk(&spec.steps);
        let step_ids: Vec<&str> = all_steps.iter().map(|step| step.id.as_str()).collect();
        for (index, item) in items.iter().enumerate() {
            let key = item_key(item);
            let mut scope = match base_scope(spec, "pDRY", "", index, item) {
                Ok(scope) => scope,
                Err(problem) => {
                    check.problems.push(problem);
                    continue;
                }
            };
            let cwd = match resolve_cwd(spec, &scope, None) {
                Ok(cwd) => cwd,
                Err(problem) => {
                    check.problems.push(problem);
                    continue;
                }
            };
            if let Err(problem) = load_with(spec, &mut scope, cwd.as_deref()) {
                check.problems.push(where_note(&key, &problem));
                continue;
            }
            let mut plan_steps = Vec::new();
            for step in &all_steps {
                let problems_before = check.problems.len();
                // Placeholders naming later results are checked by name only: there is nothing to
                // read yet.
                for text in strings_of(step) {
                    for placeholder in template::placeholders(&text) {
                        let root = placeholder.split('.').next().unwrap_or("");
                        if root == "steps" {
                            let named = placeholder.split('.').nth(1).unwrap_or("");
                            if !step_ids.contains(&named) {
                                check.problems.push(where_note(
                                    &key,
                                    &format!(
                                        "step '{}': '${{{placeholder}}}' names no step. Steps: {}.",
                                        step.id,
                                        step_ids.join(", ")
                                    ),
                                ));
                            }
                        } else if root == "lease" {
                            if !in_player_block(&spec.steps, &step.id) {
                                check.problems.push(where_note(
                                    &key,
                                    &format!(
                                        "step '{}': '${{{placeholder}}}' is only set inside a player block.",
                                        step.id
                                    ),
                                ));
                            }
                        } else if let Err(problem) = scope.lookup(&placeholder) {
                            check
                                .problems
                                .push(where_note(&key, &format!("step '{}': {problem}", step.id)));
                        }
                    }
                }
                let mut planned = json!({"id": step.id, "kind": step.kind.name()});
                match &step.kind {
                    Kind::Tool {
                        tool, args, instance, ..
                    } => {
                        planned["tool"] = json!(tool);
                        let instance = instance.clone().or_else(|| spec.instance.clone());
                        planned["instance"] = json!(instance);
                        if index == 0
                            && step.wait_seconds > 0
                            && !step.idempotent
                            && definitions.contains_key(tool.as_str())
                            && !router.tool_is_read_only(tool)
                        {
                            check.problems.push(format!(
                                "step '{}': waitSeconds calls {tool} again until its expect passes, and {tool} \
                                 is not read-only, so each call could change something again. Wait with a \
                                 read-only check after it instead, or mark the step idempotent if repeating \
                                 it is harmless.",
                                step.id
                            ));
                        }
                        match definitions.get(tool.as_str()) {
                            None => check.problems.push(format!(
                                "step '{}': no connected game offers '{tool}'{}.",
                                step.id,
                                router
                                    .closest_tool(tool)
                                    .map(|close| format!("; did you mean '{close}'?"))
                                    .unwrap_or_default()
                            )),
                            Some(definition) => {
                                if index == 0
                                    && let Some(unknown) = unknown_arguments(definition, args)
                                {
                                    check.problems.push(format!("step '{}': {unknown}", step.id));
                                }
                            }
                        }
                        if index == 0
                            && let Some(problem) = router.would_gate(tool, instance.as_deref())
                        {
                            check.problems.push(format!("step '{}': {problem}", step.id));
                        }
                        if index == 0 && moves_player(tool, args) && !in_player_block(&spec.steps, &step.id) {
                            check.problems.push(format!(
                                "step '{}': {tool}{} moves a player, so it goes inside a player block, \
                                 which holds their lease while it runs; another agent's linking or photo is \
                                 otherwise moved out from under them.",
                                step.id,
                                if tool == "server_teleport_player" {
                                    ""
                                } else {
                                    " with bringPlayer"
                                }
                            ));
                        }
                    }
                    Kind::Job {
                        kind,
                        ops_file,
                        instance: job_instance,
                        ..
                    } => {
                        planned["job"] = json!(kind);
                        // The tools it calls go through the same policy a tool step does.
                        if index == 0 {
                            let instance = job_instance.clone().or_else(|| spec.instance.clone());
                            for tool in ["server_job_submit", "server_job_status", "server_job_cancel"] {
                                if let Some(problem) = router.would_gate(tool, instance.as_deref()) {
                                    check.problems.push(format!("step '{}': {problem}", step.id));
                                }
                            }
                        }
                        if !definitions.contains_key("server_job_submit") {
                            check.problems.push(format!(
                                "step '{}': no connected game offers server_job_submit.",
                                step.id
                            ));
                        }
                        if let Some(file) = ops_file {
                            match template::expand_text(file, &scope) {
                                Ok(file) => {
                                    let path = resolve_path(cwd.as_deref(), &file);
                                    if !path.is_file() {
                                        check.problems.push(where_note(
                                            &key,
                                            &format!(
                                                "step '{}': the ops file {} does not exist.",
                                                step.id,
                                                path.display()
                                            ),
                                        ));
                                    } else {
                                        planned["opsFile"] = json!(path.display().to_string());
                                    }
                                }
                                Err(problem) if problem.contains("steps.") => {}
                                Err(problem) => check.problems.push(where_note(&key, &problem)),
                            }
                        }
                    }
                    Kind::Run {
                        argv, cwd: step_cwd, ..
                    } => {
                        let expanded: Vec<String> = argv
                            .iter()
                            .map(|part| template::expand_text(part, &scope).unwrap_or_else(|_| part.clone()))
                            .collect();
                        planned["run"] = json!(expanded);
                        match resolve_cwd(spec, &scope, step_cwd.as_deref()) {
                            Ok(Some(directory)) => {
                                planned["cwd"] = json!(directory.display().to_string());
                                if !directory.is_dir() {
                                    check.problems.push(where_note(
                                        &key,
                                        &format!("step '{}': the folder {} does not exist.", step.id, directory.display()),
                                    ));
                                }
                                match trusted(&roots, &directory, &expanded) {
                                    Ok(()) => {}
                                    // An earlier step may write it; checked again when it runs.
                                    Err(problem) if problem.contains("does not exist") => check
                                        .warnings
                                        .push(format!("step '{}': {problem} (checked again when it runs)", step.id)),
                                    Err(problem) => check.problems.push(format!("step '{}': {problem}", step.id)),
                                }
                            }
                            Ok(None) => check.problems.push(format!(
                                "step '{}': a run step needs a folder to run in: give 'cwd' on the pipeline or \
                                 the step.",
                                step.id
                            )),
                            Err(problem) => check.problems.push(where_note(&key, &problem)),
                        }
                    }
                    Kind::Player { player, instance, .. } => {
                        planned["player"] = json!(player);
                        if index == 0
                            && let Some(problem) = router.would_gate(
                                "server_player_lease",
                                instance.as_deref().or(spec.instance.as_deref()),
                            )
                        {
                            check.problems.push(format!("step '{}': {problem}", step.id));
                        }
                        if !definitions.contains_key("server_player_lease") {
                            check.problems.push(format!(
                                "step '{}': no connected game offers server_player_lease, which a player block \
                                 needs.",
                                step.id
                            ));
                        }
                        if instance.is_none() && spec.instance.is_none() {
                            check.warnings.push(format!(
                                "step '{}': the lease goes to the focused instance; name the server with \
                                 'player.instance' or the pipeline's 'instance' so focus cannot move it.",
                                step.id
                            ));
                        }
                    }
                    Kind::Regions {
                        args,
                        instance: step_instance,
                    } => {
                        let instance = step_instance.clone().or_else(|| spec.instance.clone());
                        let op = args.get("op").and_then(Value::as_str).unwrap_or("");
                        planned["regions"] = json!(op);
                        let (main, file_tool) = if op == "import" {
                            (super::regions::IMPORT_TOOL, crate::files::PUT_TOOL)
                        } else {
                            (super::regions::EXPORT_TOOL, crate::files::FETCH_TOOL)
                        };
                        for tool in [main, file_tool] {
                            if !definitions.contains_key(tool) {
                                check.problems.push(format!(
                                    "step '{}': no connected game offers {tool}, which a regions {op} needs.",
                                    step.id
                                ));
                            } else if index == 0
                                && let Some(problem) = router.would_gate(tool, instance.as_deref())
                            {
                                check.problems.push(format!("step '{}': {problem}", step.id));
                            }
                        }
                        // Placeholders are filled in when it runs; a plain one is checked now.
                        if index == 0
                            && !strings_of(step).iter().any(|text| text.contains("${"))
                            && let Err(problem) = super::regions::check_args(args)
                        {
                            check.problems.push(format!("step '{}': {problem}", step.id));
                        }
                    }
                    Kind::Sleep { .. } | Kind::Note { .. } => {}
                }
                if check.problems.len() > problems_before + 20 {
                    break;
                }
                if index == 0 {
                    plan_steps.push(planned);
                }
            }
            if index == 0 {
                check.plan.push(json!({"item": key, "steps": plan_steps}));
            } else if index < 3 {
                check.plan.push(json!({"item": key}));
            }
            if check.problems.len() > 40 {
                check.problems.push("... and more; fix these first.".into());
                break;
            }
        }
        if items.len() > 3 {
            check.plan.push(json!({"more": items.len() - 3}));
        }
        check
    }

    fn trusted_roots(&self) -> crate::trust::TrustedRoots {
        self.state_directory
            .as_ref()
            .map(|directory| crate::trust::trusted_roots_path(directory))
            .and_then(|path| crate::trust::TrustedRoots::load(&path).ok())
            .unwrap_or_default()
    }

    // ------------------------------------------------------------------
    // Running
    // ------------------------------------------------------------------

    /// Queues a run with its priority and starts it once the scheduler gives it a slot. A cancel
    /// while it waits takes it out of the queue; it never starts.
    fn start(self: &Arc<Self>, id: &str) {
        let priority = self.get(id).map(|run| run.priority).unwrap_or_default();
        let (go_tx, go_rx) = oneshot::channel();
        let (cancel_tx, cancel_rx) = watch::channel(false);
        let pause = Arc::new(AtomicBool::new(false));
        {
            let mut scheduler = self.scheduler.lock().expect("scheduler lock");
            if !scheduler.queue.enqueue(id, priority) {
                // Already waiting or running: a second task for it would run it twice.
                warn!(id, "a pipeline already in the queue was started again; ignored");
                return;
            }
            scheduler.go.insert(id.to_string(), go_tx);
            // Live before the scheduler lock is let go, so a cancel can never find the run queued
            // with nothing to tell it.
            self.inner.lock().expect("pipelines lock").live.insert(
                id.to_string(),
                Live {
                    cancel: cancel_tx,
                    pause: Arc::clone(&pause),
                },
            );
        }
        let pipelines = Arc::clone(self);
        let id = id.to_string();
        tokio::spawn(async move {
            let started = tokio::select! {
                go = go_rx => go.is_ok(),
                _ = wait_cancel(cancel_rx.clone()) => false,
            };
            let outcome = if started {
                pipelines.execute(&id, cancel_rx, pause).await
            } else {
                Err(Halt::Cancelled)
            };
            pipelines.release(&id);
            pipelines.finish(&id, outcome);
        });
        self.dispatch();
    }

    /// Starts every queued run the settings allow now.
    fn dispatch(&self) {
        let mut scheduler = self.scheduler.lock().expect("scheduler lock");
        loop {
            let limits = scheduler.limits;
            let started = scheduler.queue.start_next(&limits);
            if started.is_empty() {
                return;
            }
            let mut freed = false;
            for id in started {
                let sent = scheduler.go.remove(&id).is_some_and(|go| go.send(()).is_ok());
                if !sent {
                    // Its task has gone (it was cancelled as it was chosen): give the slot back.
                    scheduler.queue.remove(&id);
                    freed = true;
                }
            }
            if !freed {
                return;
            }
        }
    }

    /// A run left the queue or stopped running: its slot goes to the next in line.
    fn release(&self, id: &str) {
        {
            let mut scheduler = self.scheduler.lock().expect("scheduler lock");
            scheduler.queue.remove(id);
            scheduler.go.remove(id);
        }
        self.dispatch();
    }

    /// How many pipelines may run at once, as set now.
    pub fn limits(&self) -> Limits {
        self.scheduler.lock().expect("scheduler lock").limits
    }

    /// Changes how many run at once: a person's operation. Saved, and in force at once: a raise
    /// starts queued runs now; a lowering stops none that run.
    pub fn set_limits(
        &self,
        max_running: Option<usize>,
        max_running_low: Option<Option<usize>>,
        authority: Authority,
    ) -> Result<Limits> {
        let mut limits = self.limits();
        limits.set(max_running, max_running_low, authority)?;
        if let Some(state) = &self.state_directory {
            limits.save(state)?;
        }
        self.apply_limits(limits);
        Ok(limits)
    }

    fn apply_limits(&self, limits: Limits) {
        {
            let mut scheduler = self.scheduler.lock().expect("scheduler lock");
            if scheduler.limits == limits {
                return;
            }
            scheduler.limits = limits;
        }
        self.dispatch();
        self.changed.send_modify(|generation| *generation += 1);
    }

    /// Follows the settings file, which `mcmcp-orchestrator pipeline config` writes while this runs.
    /// Runs for as long as the orchestrator does.
    pub async fn watch_settings(self: Arc<Self>) {
        let Some(state) = self.state_directory.clone() else {
            return;
        };
        loop {
            tokio::time::sleep(SETTINGS_POLL).await;
            self.apply_limits(Limits::load(&state));
        }
    }

    /// The slots as the list shows them: "running 2 of 4", and the numbers behind it.
    pub fn slots(&self) -> Value {
        let scheduler = self.scheduler.lock().expect("scheduler lock");
        let running = scheduler.queue.running();
        let running_low = scheduler.queue.running_low();
        let mut slots = json!({
            "line": scheduler.limits.describe(running, running_low),
            "running": running,
            "maxRunning": scheduler.limits.max_running,
            "queued": scheduler.queue.waiting().len(),
        });
        if let Some(low) = scheduler.limits.max_running_low {
            slots["runningLow"] = json!(running_low);
            slots["maxRunningLow"] = json!(low);
        }
        slots
    }

    /// 1 for the next to start (were every cap open); `None` if it is not waiting.
    pub fn queue_position(&self, id: &str) -> Option<usize> {
        self.scheduler.lock().expect("scheduler lock").queue.position(id)
    }

    /// Gives a pipeline a new priority. One waiting moves in the queue; one running is never
    /// stopped, and the priority only counts toward the low cap from now on.
    pub fn reprioritize(&self, id: &str, priority: Priority) -> Result<Run, String> {
        let run = self.known(id)?;
        if run.state.is_final() {
            return Err(format!("Pipeline {id} has ended ({}).", run.state.name()));
        }
        let run = self
            .update(id, |run| run.priority = priority)
            .ok_or_else(|| format!("There is no pipeline '{id}'."))?;
        self.scheduler
            .lock()
            .expect("scheduler lock")
            .queue
            .reprioritize(id, priority);
        self.dispatch();
        Ok(run)
    }

    fn finish(&self, id: &str, outcome: Result<(), Halt>) {
        self.inner.lock().expect("pipelines lock").live.remove(id);
        let run = self.update(id, |run| {
            run.activity = None;
            match outcome {
                Ok(()) => {
                    let failed = run.items.iter().any(|item| item.status == Status::Failed);
                    if failed {
                        // onItemFail: next — the batch ran to its end with failures on the way.
                        run.state = State::Failed;
                        let first = run.items.iter().find(|item| item.status == Status::Failed);
                        let step = first
                            .and_then(|item| item.steps.iter().find(|step| step.status == Status::Failed && !step.optional))
                            .map(|step| (step.id.clone(), step.line.clone()))
                            .unwrap_or_default();
                        run.stop = Some(Stop {
                            item: first.map(|item| item.key.clone()).unwrap_or_default(),
                            step: step.0,
                            kind: "gate".into(),
                            message: format!(
                                "{} item(s) failed and were passed over (onItemFail: next). First: {}",
                                run.items.iter().filter(|item| item.status == Status::Failed).count(),
                                step.1
                            ),
                        });
                    } else {
                        run.state = State::Done;
                        run.stop = None;
                    }
                    run.ended_ms = Some(now_millis());
                }
                Err(Halt::Failed { step, kind, message }) => {
                    run.state = State::Failed;
                    run.ended_ms = Some(now_millis());
                    let item = current_item(run);
                    run.stop = Some(Stop { item, step, kind: kind.into(), message });
                }
                Err(Halt::Pause { step, kind, message }) => {
                    run.state = State::Paused;
                    let item = current_item(run);
                    run.stop = Some(Stop { item, step, kind: kind.into(), message });
                }
                Err(Halt::Cancelled) => {
                    // Cancelled before it had a slot: nothing ran.
                    let queued = run.state == State::Queued;
                    run.state = State::Cancelled;
                    run.ended_ms = Some(now_millis());
                    let item = current_item(run);
                    let step = run.position().map(|at| at.rsplit(" / ").next().unwrap_or("").to_string()).unwrap_or_default();
                    for record in run.items.iter_mut().flat_map(|item| item.steps.iter_mut()) {
                        if record.status == Status::Running {
                            record.status = Status::Failed;
                            record.line = "cancelled while it ran; what it did before stays".into();
                        }
                    }
                    for item in &mut run.items {
                        if item.status == Status::Running {
                            item.status = Status::Failed;
                        }
                    }
                    run.stop = Some(Stop {
                        item,
                        step,
                        kind: "cancelled".into(),
                        message: if queued {
                            "Cancelled while it was queued; nothing ran.".into()
                        } else {
                            "Cancelled. The step in flight was stopped and every process it started was ended."
                                .into()
                        },
                    });
                }
            }
        });
        if let Some(run) = run {
            self.announce(&run, true);
            self.mirror_end(&run);
        }
    }

    async fn execute(
        self: &Arc<Self>,
        id: &str,
        cancel: watch::Receiver<bool>,
        pause: Arc<AtomicBool>,
    ) -> Result<(), Halt> {
        let Some(run) = self.get(id) else {
            return Err(Halt::Cancelled);
        };
        let spec = spec::parse(&run.spec).map_err(|message| Halt::Failed {
            step: String::new(),
            kind: "error",
            message,
        })?;
        let Some(router) = self.router() else {
            return Err(Halt::Pause {
                step: String::new(),
                kind: "error",
                message: "The orchestrator was shutting down.".into(),
            });
        };
        // The same id on every resume: a lease belongs to the caller that took it, and the game's
        // per-agent caps should count one pipeline as one agent however often it restarts.
        let caller = Arc::new(Caller::with_id(caller_id(id)));
        caller.observe(&json!({
            "method": "initialize",
            "params": {"clientInfo": {"name": format!("{CLIENT_NAME} {id}")}},
        }));
        self.update(id, |run| {
            run.state = State::Running;
            if run.started_ms.is_none() {
                run.started_ms = Some(now_millis());
            }
            run.activity = None;
        });
        if let Some(run) = self.get(id) {
            self.announce(&run, true);
        }
        // Made at once, so the folder the summary names exists even before a step writes a log.
        let _ = std::fs::create_dir_all(self.run_directory(id).join("logs"));
        let exec = Exec {
            pipelines: Arc::clone(self),
            router,
            id: id.to_string(),
            spec,
            caller,
            cancel,
            pause,
            directory: self.run_directory(id),
            inflight: Mutex::new(None),
        };
        exec.run_items().await
    }

    /// Tells attached clients and the event log about a change worth hearing about.
    fn announce(&self, run: &Run, log: bool) {
        let Some(router) = self.router() else {
            return;
        };
        let now = now_millis();
        let first = run.summary(now).lines().next().unwrap_or("").to_string();
        router.notify_clients(json!({
            "jsonrpc": "2.0",
            "method": "notifications/message",
            "params": {
                "level": if run.state == State::Failed { "warning" } else { "info" },
                "logger": "mcmcp.pipeline",
                "data": {"message": first, "pipeline": run.to_json(false, now)},
            },
        }));
        if log {
            router.events().record(Event::new(
                Actor::System,
                match run.state {
                    State::Failed => Level::Warn,
                    _ => Level::Info,
                },
                None,
                EventKind::Note { message: first },
            ));
        }
    }

    // ------------------------------------------------------------------
    // The task list a person watches
    // ------------------------------------------------------------------

    fn create_task_list(&self, id: &str, spec: &Spec, router: &Router) {
        let titles: Vec<String> = match &spec.foreach {
            Some(foreach) => foreach.items.iter().map(item_key).collect(),
            None => spec.steps.iter().map(|step| step.id.clone()).collect(),
        };
        if titles.len() > crate::tasks::MAX_TASKS {
            return;
        }
        let instances: Vec<String> = spec::walk(&spec.steps)
            .iter()
            .filter_map(|step| match &step.kind {
                Kind::Tool { instance, .. }
                | Kind::Job { instance, .. }
                | Kind::Player { instance, .. }
                | Kind::Regions { instance, .. } => instance.clone(),
                _ => None,
            })
            .chain(spec.instance.clone())
            .filter(|instance| !instance.contains("${"))
            .fold(Vec::new(), |mut all, instance| {
                if !all.contains(&instance) {
                    all.push(instance);
                }
                all
            });
        let title = format!(
            "Pipeline {id}{}",
            spec.label
                .as_deref()
                .map(|label| format!(": {label}"))
                .unwrap_or_default()
        );
        let title: String = title.chars().take(crate::tasks::MAX_TITLE_CHARS).collect();
        let titles: Vec<String> = titles
            .into_iter()
            .map(|title| {
                let title = if title.trim().is_empty() {
                    "item".to_string()
                } else {
                    title
                };
                title.chars().take(crate::tasks::MAX_TITLE_CHARS).collect()
            })
            .collect();
        match router
            .tasks()
            .create(&title, &titles, &instances, Authority::Model)
        {
            Ok(list) => {
                self.update(id, |run| run.task_list = Some(list.id));
            }
            Err(error) => debug!(%error, "no task list for a pipeline"),
        }
    }

    /// Marks a task (an item, or a step of a pipeline with no foreach) as it changes.
    fn mirror(&self, run_id: &str, task_index: usize, status: crate::tasks::Status, note: Option<String>) {
        let (Some(router), Some(list)) = (self.router(), self.get(run_id).and_then(|run| run.task_list))
        else {
            return;
        };
        let update = crate::tasks::TaskUpdate {
            task: (task_index + 1).to_string(),
            status: Some(status),
            note: note.map(|note| record::first_chars(&note, crate::tasks::MAX_NOTE_CHARS)),
            title: None,
        };
        if let Err(error) = router.tasks().update(&list, &[update], Authority::Model) {
            debug!(%error, "could not mirror a pipeline into its task list");
        }
    }

    fn mirror_end(&self, run: &Run) {
        if run.task_list.is_none() {
            return;
        }
        if let Some(stop) = &run.stop
            && run.state != State::Done
        {
            let index = if run.items.len() > 1 || !run.items[0].key.is_empty() {
                run.items.iter().position(|item| item.key == stop.item)
            } else {
                let spec = spec::parse(&run.spec).ok();
                spec.and_then(|spec| {
                    spec.steps.iter().position(|step| {
                        stop.step == step.id || stop.step.starts_with(&format!("{}.", step.id))
                    })
                })
            };
            if let Some(index) = index {
                self.mirror(
                    &run.id,
                    index,
                    crate::tasks::Status::Blocked,
                    Some(format!("{}: {}", run.state.name(), stop.message)),
                );
            }
        }
    }
}

/// The caller id a pipeline's calls are stamped with.
pub(crate) fn caller_id(id: &str) -> String {
    format!("pipeline-{id}")
}

#[derive(Default)]
struct Check {
    problems: Vec<String>,
    warnings: Vec<String>,
    plan: Vec<Value>,
}

/// One run being executed: what every step needs to hand.
pub(super) struct Exec {
    pub(super) pipelines: Arc<Pipelines>,
    pub(super) router: Arc<Router>,
    pub(super) id: String,
    pub(super) spec: Spec,
    pub(super) caller: Arc<Caller>,
    pub(super) cancel: watch::Receiver<bool>,
    pub(super) pause: Arc<AtomicBool>,
    pub(super) directory: PathBuf,
    /// The request id of the tool call in flight, for a timeout to cancel.
    inflight: Mutex<Option<String>>,
}

/// The item being run and what its steps can see.
pub(super) struct ItemCtx {
    pub(super) index: usize,
    pub(super) key: String,
    pub(super) scope: Scope,
    pub(super) cwd: Option<PathBuf>,
    lease: Option<LeaseCtx>,
}

#[derive(Clone)]
struct LeaseCtx {
    player: String,
    instance: Option<String>,
    token: String,
    lost: Arc<AtomicBool>,
}

/// What one attempt of a step came to.
pub(super) struct Attempt {
    pub(super) passed: bool,
    pub(super) line: String,
    pub(super) result: Value,
    pub(super) files: Vec<String>,
    pub(super) log: Option<String>,
    /// Output a `retryOn` can match: a process's output, a tool's text.
    pub(super) output: String,
}

impl Attempt {
    pub(super) fn failed(line: impl Into<String>) -> Self {
        Self {
            passed: false,
            line: line.into(),
            result: Value::Null,
            files: Vec::new(),
            log: None,
            output: String::new(),
        }
    }
}

/// A tool's answer, taken apart.
pub(super) struct Called {
    pub(super) is_error: bool,
    pub(super) text: String,
    pub(super) structured: Option<Value>,
}

impl Called {
    /// The structured result, else the JSON the text holds, else the text itself.
    pub(super) fn value(&self) -> Value {
        if let Some(structured) = &self.structured {
            return structured.clone();
        }
        let body = strip_banner(&self.text);
        serde_json::from_str::<Value>(body)
            .ok()
            .filter(|value| value.is_object())
            .unwrap_or_else(|| json!({"text": body}))
    }
}

type Boxed<'a, T> = Pin<Box<dyn Future<Output = T> + Send + 'a>>;

impl Exec {
    pub(super) fn cancelled(&self) -> bool {
        *self.cancel.borrow()
    }

    pub(super) fn activity(&self, text: impl Into<String>) {
        let text = text.into();
        self.pipelines.update(&self.id, |run| run.activity = Some(text));
    }

    async fn run_items(&self) -> Result<(), Halt> {
        let items: Vec<Value> = match &self.spec.foreach {
            Some(foreach) => foreach.items.clone(),
            None => vec![Value::Null],
        };
        let keyed = self.spec.foreach.is_some();
        let mut breaker = Breaker {
            limit: self.spec.max_item_failures,
            on_repeat: self.spec.stop_on_repeated_failure,
            failures: 0,
            last: None,
        };
        for (index, item) in items.iter().enumerate() {
            let status = self.pipelines.get(&self.id).map(|run| run.items[index].status);
            if matches!(status, Some(Status::Ok | Status::Skipped)) {
                continue;
            }
            if status == Some(Status::Failed) && self.spec.on_item_fail == OnItemFail::Next {
                continue;
            }
            let key = item_key(item);
            let mut scope = base_scope(
                &self.spec,
                &self.id,
                &self.directory.display().to_string(),
                index,
                item,
            )
            .map_err(|message| Halt::Failed {
                step: String::new(),
                kind: "error",
                message,
            })?;
            let cwd = resolve_cwd(&self.spec, &scope, None).map_err(|message| Halt::Failed {
                step: String::new(),
                kind: "error",
                message,
            })?;
            if let Err(message) = load_with(&self.spec, &mut scope, cwd.as_deref()) {
                self.set_item(index, Status::Failed);
                let halt = Halt::Failed {
                    step: "foreach.with".into(),
                    kind: "error",
                    message,
                };
                if self.spec.on_item_fail == OnItemFail::Next {
                    self.item_failed(index, keyed, &halt);
                    if let Some(stop) = breaker.failed(&key, &halt) {
                        return Err(stop);
                    }
                    continue;
                }
                return Err(halt);
            }
            // Earlier results of this item, for a resumed run whose done steps are skipped.
            if let Some(run) = self.pipelines.get(&self.id) {
                for record in &run.items[index].steps {
                    if matches!(record.status, Status::Ok | Status::Failed | Status::Skipped) {
                        scope.set_in("steps", &record.id, step_scope(record));
                    }
                }
            }
            self.set_item(index, Status::Running);
            if keyed {
                self.pipelines
                    .mirror(&self.id, index, crate::tasks::Status::Doing, None);
            }
            let mut ctx = ItemCtx {
                index,
                key: key.clone(),
                scope,
                cwd,
                lease: None,
            };
            match self.run_steps(&self.spec.steps, &mut ctx, true).await {
                Ok(()) => {
                    breaker.last = None;
                    self.set_item(index, Status::Ok);
                    if keyed {
                        self.pipelines
                            .mirror(&self.id, index, crate::tasks::Status::Done, None);
                    }
                }
                Err(Halt::Failed { step, kind, message }) => {
                    self.set_item(index, Status::Failed);
                    let halt = Halt::Failed { step, kind, message };
                    if self.spec.on_item_fail == OnItemFail::Next {
                        self.item_failed(index, keyed, &halt);
                        if let Some(stop) = breaker.failed(&key, &halt) {
                            return Err(stop);
                        }
                        continue;
                    }
                    return Err(halt);
                }
                Err(Halt::Pause { step, kind, message }) => {
                    // Back to pending: resume runs this item again from the step that paused.
                    self.set_item(index, Status::Pending);
                    return Err(Halt::Pause { step, kind, message });
                }
                Err(Halt::Cancelled) => return Err(Halt::Cancelled),
            }
        }
        Ok(())
    }

    fn item_failed(&self, index: usize, keyed: bool, halt: &Halt) {
        if let Halt::Failed { step, message, .. } = halt {
            if keyed {
                self.pipelines.mirror(
                    &self.id,
                    index,
                    crate::tasks::Status::Blocked,
                    Some(format!("{step}: {message}")),
                );
            }
            if let Some(run) = self.pipelines.get(&self.id) {
                self.pipelines.announce(&run, false);
            }
        }
    }

    fn set_item(&self, index: usize, status: Status) {
        self.pipelines.update(&self.id, |run| {
            if let Some(item) = run.items.get_mut(index) {
                item.status = status;
            }
        });
    }

    pub(super) fn record(&self, ctx: &ItemCtx, id: &str, change: impl FnOnce(&mut record::StepRecord)) {
        let index = ctx.index;
        self.pipelines.update(&self.id, |run| {
            if let Some(item) = run.items.get_mut(index) {
                change(item.step_mut(id));
            }
        });
    }

    pub(super) fn record_of(&self, ctx: &ItemCtx, id: &str) -> Option<record::StepRecord> {
        self.pipelines
            .get(&self.id)?
            .items
            .get(ctx.index)?
            .step(id)
            .cloned()
    }

    fn run_steps<'a>(
        &'a self,
        steps: &'a [Step],
        ctx: &'a mut ItemCtx,
        top: bool,
    ) -> Boxed<'a, Result<(), Halt>> {
        Box::pin(async move {
            for (position, step) in steps.iter().enumerate() {
                if self.cancelled() {
                    return Err(Halt::Cancelled);
                }
                if self.pause.swap(false, Ordering::SeqCst) {
                    return Err(Halt::Pause {
                        step: step.id.clone(),
                        kind: "owner",
                        message: format!("Paused by request before '{}'. Resume to go on.", step.id),
                    });
                }
                if let Some(record) = self.record_of(ctx, &step.id)
                    && matches!(record.status, Status::Ok | Status::Skipped)
                {
                    continue;
                }
                if let Some(lease) = &ctx.lease
                    && lease.lost.load(Ordering::SeqCst)
                {
                    return Err(Halt::Pause {
                        step: step.id.clone(),
                        kind: "lease",
                        message: format!(
                            "The lease on {} was lost (it ran out or was taken over), so '{}' did not run as \
                             that player. Resume to take the lease again and go on.",
                            lease.player, step.id
                        ),
                    });
                }
                if !self.condition_holds(step, ctx) {
                    self.record(ctx, &step.id, |record| {
                        record.status = Status::Skipped;
                        record.line = "skipped: its condition did not hold".into();
                    });
                    continue;
                }
                let single = top && self.spec.foreach.is_none();
                if single {
                    self.pipelines
                        .mirror(&self.id, position, crate::tasks::Status::Doing, None);
                }
                self.run_step(step, ctx).await?;
                if single {
                    self.pipelines
                        .mirror(&self.id, position, crate::tasks::Status::Done, None);
                }
            }
            Ok(())
        })
    }

    fn condition_holds(&self, step: &Step, ctx: &ItemCtx) -> bool {
        let truthy = |text: &str| -> bool {
            match template::expand_str(text, &ctx.scope) {
                Ok(Value::Bool(value)) => value,
                Ok(Value::Null) => false,
                Ok(Value::Number(n)) => n.as_f64().is_some_and(|n| n != 0.0),
                Ok(Value::String(text)) => !text.is_empty() && text != "false" && text != "0",
                Ok(Value::Array(items)) => !items.is_empty(),
                Ok(Value::Object(map)) => !map.is_empty(),
                Err(_) => false,
            }
        };
        if let Some(when) = &step.when
            && !truthy(when)
        {
            return false;
        }
        if let Some(unless) = &step.unless
            && truthy(unless)
        {
            return false;
        }
        true
    }

    /// One step, with its attempts, repairs and retries; recorded as it goes.
    fn run_step<'a>(&'a self, step: &'a Step, ctx: &'a mut ItemCtx) -> Boxed<'a, Result<(), Halt>> {
        Box::pin(async move {
            if let Kind::Player { .. } = step.kind {
                return self.run_player(step, ctx).await;
            }
            let previous_attempts = self
                .record_of(ctx, &step.id)
                .map(|record| record.attempts)
                .unwrap_or(0);
            let mut attempt_number = 0u32;
            loop {
                attempt_number += 1;
                self.record(ctx, &step.id, |record| {
                    record.status = Status::Running;
                    record.attempts = previous_attempts + attempt_number;
                    record.started_ms = Some(now_millis());
                    record.ended_ms = None;
                    record.optional = step.optional;
                });
                self.activity(format!(
                    "{}{}{}",
                    if ctx.key.is_empty() {
                        String::new()
                    } else {
                        format!("{} / ", ctx.key)
                    },
                    step.id,
                    if attempt_number > 1 {
                        format!(" (attempt {attempt_number})")
                    } else {
                        String::new()
                    }
                ));
                let attempt = match self.attempt_with_retries(step, ctx).await {
                    Ok(attempt) => attempt,
                    Err(Halt::Cancelled) => {
                        // A server job does not stop because its pipeline did.
                        self.abandon(step, ctx, "the pipeline was cancelled").await;
                        return Err(Halt::Cancelled);
                    }
                    Err(Halt::Pause {
                        step: at,
                        kind,
                        message,
                    }) => {
                        // Resume runs a paused step again, unless whether it took effect is unknown:
                        // that waits for rerun or skip.
                        self.record(ctx, &step.id, |record| {
                            record.status = if kind == "incomplete" {
                                Status::Interrupted
                            } else {
                                Status::Pending
                            };
                            record.line = record::first_chars(&message, 300);
                        });
                        return Err(Halt::Pause {
                            step: at,
                            kind,
                            message,
                        });
                    }
                    Err(halt) => return Err(halt),
                };
                let passed = attempt.passed;
                let line = attempt.line.clone();
                self.record(ctx, &step.id, |record| {
                    record.status = if passed { Status::Ok } else { Status::Failed };
                    record.ended_ms = Some(now_millis());
                    record.line = attempt.line.clone();
                    // A failure that carries no job ids keeps the ones already recorded: a job may
                    // still be running, and the next attempt must find it rather than write twice.
                    let jobs = record.result.get("jobs").cloned();
                    let instance = record.result.get("instance").cloned();
                    record.result = keep_small(attempt.result.clone());
                    if let Some(jobs) = jobs
                        && record.result.get("jobs").is_none()
                    {
                        if !record.result.is_object() {
                            record.result = json!({});
                        }
                        record.result["jobs"] = jobs;
                        record.result["instance"] = instance.unwrap_or(Value::Null);
                    }
                    if !attempt.files.is_empty() {
                        record.files = attempt.files.clone();
                    }
                    if attempt.log.is_some() {
                        record.log = attempt.log.clone();
                    }
                    for point in undo_points(&attempt.result) {
                        if !record.undo.contains(&point) {
                            record.undo.push(point);
                        }
                    }
                    record.tail = if passed || attempt.log.is_none() {
                        Vec::new()
                    } else {
                        last_lines(&attempt.output, 5)
                    };
                });
                if let Some(record) = self.record_of(ctx, &step.id) {
                    ctx.scope.set_in("steps", &step.id, step_scope(&record));
                }
                if passed {
                    return Ok(());
                }
                if attempt_number < step.attempts {
                    if !step.repair.is_empty() {
                        self.activity(format!("{} failed ({line}); repairing", step.id));
                        // Every pass of the repair runs, not only the first: done steps are
                        // otherwise skipped.
                        for repair in spec::walk(&step.repair) {
                            self.record(ctx, &repair.id, |record| record.status = Status::Pending);
                        }
                        self.run_steps(&step.repair, ctx, false).await?;
                    }
                    continue;
                }
                if step.optional {
                    return Ok(());
                }
                return Err(Halt::Failed {
                    step: step.id.clone(),
                    kind: "gate",
                    message: if step.attempts > 1 {
                        format!("{line} (after {} attempts)", step.attempts)
                    } else {
                        line
                    },
                });
            }
        })
    }

    /// One attempt, retried while its output matches `retryOn` (passing trouble, not a failure).
    async fn attempt_with_retries(&self, step: &Step, ctx: &mut ItemCtx) -> Result<Attempt, Halt> {
        let mut retries = 0u32;
        loop {
            let attempt = if matches!(step.kind, Kind::Run { .. } | Kind::Regions { .. }) {
                // A process keeps its own timer, which kills it and all it started and writes the
                // log's footer; one here would only drop the future first. A regions step runs for
                // hours on a large job and keeps its own clock (giveUpMinutes); a timeout here would
                // cut a region's import off half way.
                self.attempt(step, ctx).await?
            } else {
                match tokio::time::timeout(Duration::from_secs(step.timeout_seconds), self.attempt(step, ctx))
                    .await
                {
                    Ok(attempt) => attempt?,
                    Err(_) => {
                        self.abandon(step, ctx, "the pipeline step timed out").await;
                        Attempt::failed(format!(
                            "did not finish within timeoutSeconds ({} s); the call was cancelled{}",
                            step.timeout_seconds,
                            if matches!(step.kind, Kind::Job { .. }) {
                                " and its server job told to stop"
                            } else {
                                ""
                            }
                        ))
                    }
                }
            };
            if attempt.passed || step.retry_on.is_empty() || retries >= step.retry_max {
                return Ok(attempt);
            }
            let haystack = format!("{}\n{}", attempt.output, attempt.line);
            let Some(matched) = step
                .retry_on
                .iter()
                .find(|pattern| expect::text_matches(pattern, &haystack))
            else {
                return Ok(attempt);
            };
            retries += 1;
            self.activity(format!(
                "{}: '{matched}' — retrying in {} s ({retries} of {})",
                step.id, step.retry_delay_seconds, step.retry_max
            ));
            self.sleep(Duration::from_secs(step.retry_delay_seconds)).await?;
        }
    }

    pub(super) async fn sleep(&self, duration: Duration) -> Result<(), Halt> {
        let mut cancel = self.cancel.clone();
        tokio::select! {
            _ = tokio::time::sleep(duration) => Ok(()),
            _ = wait_cancel_ref(&mut cancel) => Err(Halt::Cancelled),
        }
    }

    async fn attempt(&self, step: &Step, ctx: &mut ItemCtx) -> Result<Attempt, Halt> {
        let expand = |value: &Value| {
            template::expand(value, &ctx.scope).map_err(|message| Halt::Failed {
                step: step.id.clone(),
                kind: "error",
                message,
            })
        };
        let expand_text = |text: &str| {
            template::expand_text(text, &ctx.scope).map_err(|message| Halt::Failed {
                step: step.id.clone(),
                kind: "error",
                message,
            })
        };
        match &step.kind {
            Kind::Note { text } => {
                let text = expand_text(text)?;
                Ok(Attempt {
                    passed: true,
                    line: text.clone(),
                    result: json!({"text": text}),
                    files: Vec::new(),
                    log: None,
                    output: String::new(),
                })
            }
            Kind::Sleep { seconds } => {
                self.sleep(Duration::from_secs(*seconds)).await?;
                Ok(Attempt {
                    passed: true,
                    line: format!("slept {seconds} s"),
                    result: Value::Null,
                    files: Vec::new(),
                    log: None,
                    output: String::new(),
                })
            }
            Kind::Tool {
                tool,
                args,
                instance,
                copy,
            } => {
                let mut arguments = match expand(args)? {
                    Value::Object(map) => map,
                    _ => Map::new(),
                };
                let instance = match instance.as_ref().or(self.spec.instance.as_ref()) {
                    Some(instance) => Some(expand_text(instance)?),
                    None => None,
                };
                if let Some(lease) = &ctx.lease
                    && self.router.tool_takes(tool, "leaseToken")
                    && !arguments.contains_key("leaseToken")
                {
                    arguments.insert("leaseToken".into(), json!(lease.token));
                }
                let gates = expand_expect(&step.expect, &ctx.scope).map_err(|message| Halt::Failed {
                    step: step.id.clone(),
                    kind: "error",
                    message,
                })?;
                // waitSeconds: a read-only call asked again until its gate passes, for what arrives a
                // moment after the step before it (a chat line just sent). Checked at submit to be a
                // call that changes nothing.
                let deadline = tokio::time::Instant::now() + Duration::from_secs(step.wait_seconds);
                let mut polls = 0u32;
                let (called, value, mut failures) = loop {
                    let called = self
                        .call(step, tool, arguments.clone(), instance.as_deref(), true)
                        .await?;
                    let value = called.value();
                    let mut failures = Vec::new();
                    if called.is_error {
                        failures.push(record::first_chars(strip_banner(&called.text), 400));
                    }
                    failures.extend(gate(&gates, &value, &called.text, false));
                    let now = tokio::time::Instant::now();
                    if failures.is_empty() || step.wait_seconds == 0 || now >= deadline {
                        if !failures.is_empty() && polls > 0 {
                            failures.push(format!(
                                "still so after waiting {} s ({} calls)",
                                step.wait_seconds,
                                polls + 1
                            ));
                        }
                        break (called, value, failures);
                    }
                    polls += 1;
                    self.activity(format!("{}: waiting for its gate ({polls})", step.id));
                    let pause = Duration::from_millis(500 * u64::from(polls.min(4))).min(deadline - now);
                    self.sleep(pause).await?;
                };
                let mut files = Vec::new();
                if failures.is_empty()
                    && let Some(copy) = copy
                {
                    let target = resolve_path(ctx.cwd.as_deref(), &expand_text(&copy.directory)?);
                    match self.bring_here(&value, images::files_in(&value)).await {
                        Ok((here, scratch)) => {
                            match images::copy_all(&here, copy, &target) {
                                Ok(written) => files = written,
                                Err(error) => failures.push(format!("copyTo: {error:#}")),
                            }
                            if let Some(scratch) = scratch {
                                let _ = std::fs::remove_dir_all(scratch);
                            }
                        }
                        Err(error) => failures.push(format!("copyTo: {error:#}")),
                    }
                }
                let passed = failures.is_empty();
                Ok(Attempt {
                    passed,
                    line: if passed {
                        tool_line(&value, &called.text, files.len())
                    } else {
                        failures.join("; ")
                    },
                    result: value,
                    files,
                    log: None,
                    output: called.text,
                })
            }
            Kind::Job {
                kind,
                args,
                instance,
                ops_file,
                label,
                pace,
            } => {
                let arguments = match expand(args)? {
                    Value::Object(map) => map,
                    _ => Map::new(),
                };
                let instance = match instance.as_ref().or(self.spec.instance.as_ref()) {
                    Some(instance) => Some(expand_text(instance)?),
                    None => None,
                };
                let ops = match ops_file {
                    Some(file) => {
                        let path = resolve_path(ctx.cwd.as_deref(), &expand_text(file)?);
                        Some(read_ops(&path).map_err(|message| Halt::Failed {
                            step: step.id.clone(),
                            kind: "error",
                            message,
                        })?)
                    }
                    None => None,
                };
                let label = match label {
                    Some(label) => expand_text(label)?,
                    None => format!(
                        "pipeline {} {}{}",
                        self.id,
                        if ctx.key.is_empty() {
                            String::new()
                        } else {
                            format!("{} ", ctx.key)
                        },
                        step.id
                    ),
                };
                let pace = pace.as_ref().map(expand).transpose()?;
                self.run_job(step, ctx, kind, arguments, instance.as_deref(), ops, &label, pace)
                    .await
            }
            Kind::Run { argv, cwd, env } => self.run_process(step, ctx, argv, cwd.as_deref(), env).await,
            Kind::Regions { args, instance } => {
                let args = expand(args)?;
                let instance = match instance.as_ref().or(self.spec.instance.as_ref()) {
                    Some(instance) => Some(expand_text(instance)?),
                    None => None,
                };
                self.run_regions(step, ctx, &args, instance.as_deref()).await
            }
            Kind::Player { .. } => unreachable!("player blocks run in run_player"),
        }
    }

    // ------------------------------------------------------------------
    // Tool calls
    // ------------------------------------------------------------------

    /// The files a step's result names, each as a path on this machine: a remote game's file (a
    /// companion server's plan view) is fetched into a scratch folder first, by the hash its result
    /// gave (#240). Returns the paths and the scratch folder to remove once they are copied.
    async fn bring_here(&self, value: &Value, listed: Vec<String>) -> Result<(Vec<String>, Option<PathBuf>)> {
        let described = crate::files::descriptors(value);
        let instance = value.get("instance").and_then(Value::as_str);
        let mut here = Vec::new();
        let mut scratch: Option<PathBuf> = None;
        for (index, file) in listed.into_iter().enumerate() {
            let remote = !Path::new(&file).is_file();
            let descriptor = described.iter().find(|descriptor| descriptor.path == file);
            match (remote, descriptor, instance) {
                (true, Some(descriptor), Some(instance)) => {
                    let bytes = match self.router.fetch_file_from(instance, descriptor).await {
                        Ok(bytes) => bytes,
                        Err(error) => {
                            if let Some(scratch) = &scratch {
                                let _ = std::fs::remove_dir_all(scratch);
                            }
                            return Err(error);
                        }
                    };
                    let folder = scratch.get_or_insert_with(|| {
                        std::env::temp_dir().join(format!(
                            "mcmcp-pipeline-{}-{}",
                            std::process::id(),
                            self.pipelines.next_request.fetch_add(1, Ordering::Relaxed)
                        ))
                    });
                    let path = folder.join(format!("{index}")).join(descriptor.file_name());
                    crate::files::write_atomically(&path, &bytes)?;
                    here.push(path.display().to_string());
                }
                // A local file, or one with no description to fetch it by: copy_all says which.
                _ => here.push(file),
            }
        }
        Ok((here, scratch))
    }

    /// One tool call through the router, as this pipeline. Waits out a busy server and a game that
    /// is away; pauses the pipeline on an emergency stop. A cancel stops the call in flight.
    async fn call(
        &self,
        step: &Step,
        tool: &str,
        arguments: Map<String, Value>,
        instance: Option<&str>,
        retry_busy: bool,
    ) -> Result<Called, Halt> {
        self.call_for(&step.id, tool, arguments, instance, retry_busy, true)
            .await
    }

    /// [`Exec::call`], for the step `step_id`. With `cancellable` false a cancel never cuts the call
    /// off: it is seen before the call and in the waits between tries, and the call in flight runs to
    /// its end. What a regions step needs, which must not stop a region's import half way (#260).
    pub(super) async fn call_for(
        &self,
        step_id: &str,
        tool: &str,
        arguments: Map<String, Value>,
        instance: Option<&str>,
        retry_busy: bool,
        cancellable: bool,
    ) -> Result<Called, Halt> {
        let started = tokio::time::Instant::now();
        let mut away_since: Option<tokio::time::Instant> = None;
        loop {
            if self.cancelled() {
                return Err(Halt::Cancelled);
            }
            let mut sent = arguments.clone();
            if let Some(instance) = instance {
                sent.insert("instance".into(), json!(instance));
            }
            let request_id = format!(
                "pipeline-{}-{}",
                self.id,
                self.pipelines.next_request.fetch_add(1, Ordering::Relaxed)
            );
            let message = json!({
                "jsonrpc": "2.0",
                "id": request_id,
                "method": "tools/call",
                "params": {"name": tool, "arguments": Value::Object(sent)},
            });
            let router = Arc::clone(&self.router);
            let caller = Arc::clone(&self.caller);
            let handled = tokio::spawn(async move { router.handle_from(Some(&caller), message).await });
            let response = if cancellable {
                // Known to a step timeout, which drops this future and must still stop the call.
                *self.inflight.lock().expect("inflight lock") = Some(request_id.clone());
                let mut cancel = self.cancel.clone();
                let response = tokio::select! {
                    response = handled => response,
                    _ = wait_cancel_ref(&mut cancel) => {
                        self.cancel_request(&request_id, "the pipeline was cancelled").await;
                        return Err(Halt::Cancelled);
                    }
                };
                *self.inflight.lock().expect("inflight lock") = None;
                response
            } else {
                handled.await
            };
            let called = match response {
                Ok(Some(response)) => match response.get("result") {
                    Some(result) => Called {
                        is_error: result.get("isError").and_then(Value::as_bool).unwrap_or(false),
                        text: text_of(result),
                        structured: result.get("structuredContent").cloned(),
                    },
                    None => Called {
                        is_error: true,
                        text: response
                            .pointer("/error/message")
                            .and_then(Value::as_str)
                            .unwrap_or("the call failed")
                            .to_string(),
                        structured: None,
                    },
                },
                _ => Called {
                    is_error: true,
                    text: "the orchestrator did not answer the call".into(),
                    structured: None,
                },
            };
            if !called.is_error {
                return Ok(called);
            }
            let text = called.text.as_str();
            let busy = called
                .structured
                .as_ref()
                .and_then(|structured| structured.get("busy"));
            if called
                .structured
                .as_ref()
                .is_some_and(|structured| structured.get("estop").is_some())
                || text.contains("emergency-stopped")
            {
                return Err(Halt::Pause {
                    step: step_id.to_string(),
                    kind: "estop",
                    message: format!(
                        "MCMCP is emergency-stopped: {}. Once an operator lifts it, resume.",
                        record::first_chars(strip_banner(text), 300)
                    ),
                });
            }
            // The router marks a call that never reached a game, or lost it on the way; a tool's own
            // "player X is not connected" is a real answer and is not waited out.
            let addressing = called
                .structured
                .as_ref()
                .and_then(|structured| structured.pointer("/addressing/reason"))
                .and_then(Value::as_str);
            if addressing == Some("incomplete") && !self.router.tool_is_read_only(tool) {
                return Err(Halt::Pause {
                    step: step_id.to_string(),
                    kind: "incomplete",
                    message: format!(
                        "The link to {} dropped while {tool} ran, so whether it took effect is unknown. \
                         Check the world, then resume with rerun: true to run it again or skip: true to \
                         count it done.",
                        instance.unwrap_or("the game")
                    ),
                });
            }
            if addressing.is_some() {
                let since = *away_since.get_or_insert_with(tokio::time::Instant::now);
                let limit = Duration::from_secs(self.spec.instance_wait_seconds);
                if since.elapsed() >= limit {
                    return Err(Halt::Pause {
                        step: step_id.to_string(),
                        kind: "instance",
                        message: format!(
                            "{} for {} s: {}. Start it (or reconnect it), then resume.",
                            instance
                                .map(|name| format!("{name} was not reachable"))
                                .unwrap_or_else(|| "The game was not reachable".into()),
                            limit.as_secs(),
                            record::first_chars(strip_banner(text), 200)
                        ),
                    });
                }
                self.activity(format!(
                    "{}: waiting for {} to connect",
                    step_id,
                    instance.unwrap_or("the game")
                ));
                self.sleep(Duration::from_secs(5)).await?;
                continue;
            }
            away_since = None;
            if retry_busy
                && let Some(busy) = busy
                && !busy
                    .get("effectUnknown")
                    .and_then(Value::as_bool)
                    .unwrap_or(false)
                && !busy
                    .get("earlierStepsRan")
                    .and_then(Value::as_bool)
                    .unwrap_or(false)
                && started.elapsed() < BUSY_PATIENCE
            {
                let wait = busy
                    .get("retryAfterMs")
                    .and_then(Value::as_u64)
                    .unwrap_or(5000)
                    .clamp(1000, 60_000);
                let reason = busy.get("reason").and_then(Value::as_str).unwrap_or("busy");
                self.activity(format!(
                    "{}: server busy ({reason}); retrying in {} s",
                    step_id,
                    wait / 1000
                ));
                self.sleep(Duration::from_millis(wait)).await?;
                continue;
            }
            return Ok(called);
        }
    }

    /// Asks the router to stop a call it is still running for this pipeline.
    async fn cancel_request(&self, request_id: &str, reason: &str) {
        self.router
            .handle(json!({
                "jsonrpc": "2.0",
                "method": "notifications/cancelled",
                "params": {"requestId": request_id, "reason": reason},
            }))
            .await;
    }

    /// Starts a call that nothing waits for and a cancel does not stop: a release, a job cancel.
    fn fire(&self, tool: &str, mut arguments: Map<String, Value>, instance: Option<&str>) {
        if let Some(instance) = instance {
            arguments.insert("instance".into(), json!(instance));
        }
        let router = Arc::clone(&self.router);
        let caller = Arc::clone(&self.caller);
        let message = json!({
            "jsonrpc": "2.0",
            "id": format!("pipeline-{}-{}", self.id, self.pipelines.next_request.fetch_add(1, Ordering::Relaxed)),
            "method": "tools/call",
            "params": {"name": tool, "arguments": Value::Object(arguments)},
        });
        tokio::spawn(async move {
            router.handle_from(Some(&caller), message).await;
        });
    }

    /// Stops what a step left running when it was given up on (a timeout, a cancel): the call in
    /// flight, and any server job it started that has not finished.
    async fn abandon(&self, step: &Step, ctx: &ItemCtx, reason: &str) {
        let inflight = self.inflight.lock().expect("inflight lock").take();
        if let Some(request_id) = inflight {
            self.cancel_request(&request_id, reason).await;
        }
        if !matches!(step.kind, Kind::Job { .. }) {
            return;
        }
        let Some(record) = self.record_of(ctx, &step.id) else {
            return;
        };
        let instance = record.result.get("instance").and_then(Value::as_str);
        let mut jobs = record
            .result
            .get("jobs")
            .and_then(Value::as_array)
            .cloned()
            .unwrap_or_default();
        for job in &mut jobs {
            let state = job.get("state").and_then(Value::as_str).unwrap_or("");
            if matches!(state, "done" | "failed" | "cancelled" | "interrupted") {
                continue;
            }
            if let Some(id) = job.get("id").and_then(Value::as_str) {
                let mut arguments = Map::new();
                arguments.insert("id".into(), json!(id));
                self.fire("server_job_cancel", arguments, instance);
            }
            // So another attempt submits it again rather than waiting on a job told to stop.
            job["state"] = json!("cancelled");
        }
        self.record(ctx, &step.id, |record| {
            if record.result.is_object() {
                record.result["jobs"] = json!(jobs);
            }
        });
    }

    // ------------------------------------------------------------------
    // Server jobs
    // ------------------------------------------------------------------

    #[allow(clippy::too_many_arguments)]
    async fn run_job(
        &self,
        step: &Step,
        ctx: &mut ItemCtx,
        kind: &str,
        arguments: Map<String, Value>,
        instance: Option<&str>,
        ops: Option<Vec<String>>,
        label: &str,
        pace: Option<Value>,
    ) -> Result<Attempt, Halt> {
        // The pieces: one submit per piece of ops small enough for one link frame, else one.
        let pieces: Vec<Map<String, Value>> = match ops {
            Some(ops) => chunk_ops(ops)
                .into_iter()
                .map(|piece| {
                    let mut args = arguments.clone();
                    args.insert("ops".into(), json!(piece));
                    args
                })
                .collect(),
            None => vec![arguments],
        };
        // Jobs this step already started (a resumed or re-attached step), by piece.
        let earlier: Vec<Value> = self
            .record_of(ctx, &step.id)
            .and_then(|record| record.result.get("jobs").and_then(Value::as_array).cloned())
            .unwrap_or_default();
        let mut jobs: Vec<Value> = earlier.clone();
        let mut totals = Map::new();
        let mut undo: Vec<String> = Vec::new();
        let mut last_status = Value::Null;
        for (piece_index, args) in pieces.into_iter().enumerate() {
            let known = jobs
                .iter()
                .find(|job| job.get("piece").and_then(Value::as_u64) == Some(piece_index as u64))
                .cloned();
            let job_id = match known {
                Some(job) if job.get("state").and_then(Value::as_str) == Some("done") => {
                    if let Some(map) = job.get("totals").and_then(Value::as_object) {
                        add_totals(&mut totals, map);
                    }
                    continue;
                }
                // One that ended without finishing is submitted again: that is what another
                // attempt of the step means.
                Some(job)
                    if matches!(
                        job.get("state").and_then(Value::as_str),
                        Some("failed" | "cancelled" | "interrupted")
                    ) =>
                {
                    String::new()
                }
                Some(job) => job.get("id").and_then(Value::as_str).unwrap_or("").to_string(),
                None => String::new(),
            };
            let job_id = if job_id.is_empty() {
                let mut submit = Map::new();
                submit.insert("kind".into(), json!(kind));
                submit.insert("args".into(), Value::Object(args));
                submit.insert("label".into(), json!(label));
                submit.insert("waitForSlot".into(), json!(120));
                if let Some(pace) = &pace {
                    submit.insert("pace".into(), pace.clone());
                }
                self.activity(format!("{}: submitting job piece {}", step.id, piece_index + 1));
                let called = self
                    .call(step, "server_job_submit", submit, instance, true)
                    .await?;
                if called.is_error {
                    let mut attempt = Attempt::failed(format!(
                        "the job was not submitted: {}",
                        record::first_chars(strip_banner(&called.text), 400)
                    ));
                    attempt.result = json!({"jobs": jobs, "instance": instance});
                    return Ok(attempt);
                }
                let id = called
                    .value()
                    .get("id")
                    .and_then(Value::as_str)
                    .unwrap_or("")
                    .to_string();
                if id.is_empty() {
                    let mut attempt = Attempt::failed("server_job_submit returned no job id".to_string());
                    attempt.result = json!({"jobs": jobs, "instance": instance});
                    return Ok(attempt);
                }
                jobs.retain(|job| job.get("piece").and_then(Value::as_u64) != Some(piece_index as u64));
                jobs.push(json!({"piece": piece_index, "id": id, "state": "queued"}));
                // Kept before waiting, so a restart re-attaches to this job instead of writing twice.
                let kept = json!({"jobs": jobs.clone(), "instance": instance});
                self.record(ctx, &step.id, |record| record.result = kept);
                id
            } else {
                job_id
            };
            // Wait for it.
            loop {
                let mut status_args = Map::new();
                status_args.insert("id".into(), json!(job_id));
                status_args.insert("wait".into(), json!(60));
                let called = self
                    .call(step, "server_job_status", status_args, instance, true)
                    .await?;
                if called.is_error {
                    // The job may still be running: its id stays recorded, so another attempt or a
                    // resume picks it up rather than writing twice.
                    let mut attempt = Attempt::failed(format!(
                        "could not read job {job_id}: {}",
                        record::first_chars(strip_banner(&called.text), 300)
                    ));
                    attempt.result = json!({"jobs": jobs, "instance": instance});
                    return Ok(attempt);
                }
                let status = called.value();
                let state = status
                    .get("state")
                    .and_then(Value::as_str)
                    .unwrap_or("")
                    .to_string();
                for job in jobs.iter_mut() {
                    if job.get("id").and_then(Value::as_str) == Some(job_id.as_str()) {
                        job["state"] = json!(state);
                        if let Some(totals) = status.get("totals") {
                            job["totals"] = totals.clone();
                        }
                    }
                }
                match state.as_str() {
                    "done" => {
                        if let Some(map) = status.get("totals").and_then(Value::as_object) {
                            add_totals(&mut totals, map);
                        }
                        for point in undo_points(&status) {
                            if !undo.contains(&point) {
                                undo.push(point);
                            }
                        }
                        last_status = status;
                        let kept = json!({"jobs": jobs.clone(), "instance": instance});
                        self.record(ctx, &step.id, |record| record.result = kept);
                        break;
                    }
                    "failed" | "cancelled" | "interrupted" => {
                        let why = status
                            .get("error")
                            .and_then(Value::as_str)
                            .unwrap_or("no reason given");
                        let mut attempt = Attempt::failed(format!(
                            "job {job_id} {state}: {}",
                            record::first_chars(why, 400)
                        ));
                        attempt.result = json!({"jobs": jobs, "instance": instance, "status": status});
                        return Ok(attempt);
                    }
                    "paused" => {
                        let by: Vec<String> = status
                            .get("pausedBy")
                            .and_then(Value::as_array)
                            .map(|by| by.iter().filter_map(Value::as_str).map(str::to_string).collect())
                            .unwrap_or_default();
                        let kept = json!({"jobs": jobs.clone(), "instance": instance});
                        self.record(ctx, &step.id, |record| record.result = kept);
                        // A job paused by its owner is this pipeline's to resume; one an operator or
                        // an emergency stop paused waits for them, and so does the pipeline.
                        if by.iter().all(|by| by == "owner") {
                            let mut resume = Map::new();
                            resume.insert("id".into(), json!(job_id));
                            let _ = self
                                .call(step, "server_job_resume", resume, instance, true)
                                .await?;
                            continue;
                        }
                        return Err(Halt::Pause {
                            step: step.id.clone(),
                            kind: if by.iter().any(|by| by == "estop") {
                                "estop"
                            } else {
                                "job"
                            },
                            message: format!(
                                "Server job {job_id} is paused by {}. Once it may run again, resume the pipeline; \
                                 it picks the same job up.",
                                if by.is_empty() {
                                    "the server".to_string()
                                } else {
                                    by.join(" and ")
                                }
                            ),
                        });
                    }
                    _ => {
                        let percent = status.get("percent").and_then(Value::as_f64).unwrap_or(0.0);
                        let message = status.get("message").and_then(Value::as_str).unwrap_or("");
                        self.activity(format!(
                            "{}: job {job_id} {state} {percent:.0}% {}",
                            step.id,
                            record::first_chars(message, 80)
                        ));
                    }
                }
            }
        }
        let mut result = last_status;
        if !result.is_object() {
            result = json!({});
        }
        result["totals"] = Value::Object(totals.clone());
        if !undo.is_empty() {
            result["undoPoints"] = json!(undo);
        }
        result["jobs"] = json!(jobs);
        result["instance"] = json!(instance);
        result["state"] = json!("done");
        let failures = match expand_expect(&step.expect, &ctx.scope) {
            Ok(gates) => gate(&gates, &result, "", false),
            Err(message) => vec![message],
        };
        let passed = failures.is_empty();
        let mut counts: Vec<String> = totals
            .iter()
            .filter(|(_, value)| value.is_number())
            .take(4)
            .map(|(key, value)| format!("{key} {value}"))
            .collect();
        if jobs.len() > 1 {
            counts.push(format!("{} jobs", jobs.len()));
        }
        Ok(Attempt {
            passed,
            line: if passed {
                counts.join(", ")
            } else {
                failures.join("; ")
            },
            result,
            files: Vec::new(),
            log: None,
            output: String::new(),
        })
    }

    // ------------------------------------------------------------------
    // Local processes
    // ------------------------------------------------------------------

    async fn run_process(
        &self,
        step: &Step,
        ctx: &mut ItemCtx,
        argv: &[String],
        step_cwd: Option<&str>,
        step_env: &BTreeMap<String, String>,
    ) -> Result<Attempt, Halt> {
        let failed = |message: String| Halt::Failed {
            step: step.id.clone(),
            kind: "error",
            message,
        };
        let argv: Vec<String> = argv
            .iter()
            .map(|part| template::expand_text(part, &ctx.scope))
            .collect::<Result<_, _>>()
            .map_err(failed)?;
        let Some(cwd) = resolve_cwd(&self.spec, &ctx.scope, step_cwd).map_err(failed)? else {
            return Err(failed("a run step needs a folder to run in: give 'cwd'.".into()));
        };
        // Checked again here, not only at submit: a root can be removed while a pipeline waits.
        trusted(&self.pipelines.trusted_roots(), &cwd, &argv).map_err(|message| Halt::Failed {
            step: step.id.clone(),
            kind: "policy",
            message,
        })?;
        let mut env = BTreeMap::new();
        for (name, value) in self.spec.env.iter().chain(step_env.iter()) {
            env.insert(
                name.clone(),
                template::expand_text(value, &ctx.scope).map_err(failed)?,
            );
        }
        env.insert("MCMCP_PIPELINE_ID".into(), self.id.clone());
        env.insert("MCMCP_PIPELINE_ITEM".into(), ctx.key.clone());
        env.insert("MCMCP_PIPELINE_DIR".into(), self.directory.display().to_string());
        if let Some(lease) = &ctx.lease {
            env.insert("MCMCP_LEASE_TOKEN".into(), lease.token.clone());
            env.insert("MCMCP_LEASE_PLAYER".into(), lease.player.clone());
            if let Some(instance) = &lease.instance {
                env.insert("MCMCP_LEASE_INSTANCE".into(), instance.clone());
            }
        }
        let attempt_number = self
            .record_of(ctx, &step.id)
            .map(|record| record.attempts)
            .unwrap_or(1);
        let log = self.directory.join("logs").join(format!(
            "{}{}-{}.log",
            if ctx.key.is_empty() {
                String::new()
            } else {
                format!("{}-", safe_file(&ctx.key))
            },
            safe_file(&step.id),
            attempt_number
        ));
        let outcome = process::run(
            &argv,
            &cwd,
            &env,
            &log,
            Duration::from_secs(step.timeout_seconds),
            self.cancel.clone(),
        )
        .await;
        let outcome = match outcome {
            Ok(outcome) => outcome,
            Err(error) => {
                let mut attempt = Attempt::failed(format!("{error:#}"));
                attempt.log = Some(log.display().to_string().replace('\\', "/"));
                return Ok(attempt);
            }
        };
        if outcome.cancelled {
            return Err(Halt::Cancelled);
        }
        let log_text = log.display().to_string().replace('\\', "/");
        let json_line = expect::last_json_line(&outcome.output);
        let mut result = json_line.clone().unwrap_or_else(|| json!({}));
        if let Some(map) = result.as_object_mut() {
            map.insert("exit".into(), json!(outcome.exit));
        }
        let mut failures = Vec::new();
        if outcome.timed_out {
            failures.push(format!(
                "timed out after {} s; it was stopped with everything it started",
                step.timeout_seconds
            ));
        } else {
            let wanted = step.expect.get("exit").and_then(Value::as_i64).unwrap_or(0);
            if outcome.exit != Some(wanted as i32) {
                failures.push(match outcome.exit {
                    Some(code) => format!("exit {code}, expected {wanted}"),
                    None => "ended without an exit code".to_string(),
                });
            }
        }
        let gates = match expand_expect(&step.expect, &ctx.scope) {
            Ok(gates) => gates,
            Err(message) => {
                failures.push(message);
                Map::new()
            }
        };
        for (key, matcher) in &gates {
            match key.as_str() {
                "exit" => {}
                "stdout" => failures.extend(expect::check_text("stdout", matcher, &outcome.output, false)),
                "notStdout" => {
                    failures.extend(expect::check_text("notStdout", matcher, &outcome.output, true))
                }
                "json" => match (&json_line, matcher.as_object()) {
                    (Some(line), Some(map)) => failures.extend(expect::check(map, line)),
                    (None, _) => failures.push("expect.json: the script printed no JSON line".into()),
                    _ => {}
                },
                path => {
                    let mut one = Map::new();
                    one.insert(path.to_string(), matcher.clone());
                    failures.extend(expect::check(&one, &result));
                }
            }
        }
        let last_line = outcome
            .output
            .lines()
            .rev()
            .map(str::trim)
            .find(|line| !line.is_empty())
            .unwrap_or("")
            .to_string();
        let passed = failures.is_empty();
        let line = if passed {
            record::first_chars(&last_line, 120)
        } else {
            let mut text = failures.join("; ");
            if !last_line.is_empty() {
                text.push_str(&format!(
                    " — last output: {}",
                    record::first_chars(&last_line, 200)
                ));
            }
            text
        };
        Ok(Attempt {
            passed,
            line,
            result,
            files: Vec::new(),
            log: Some(log_text),
            output: outcome.output,
        })
    }

    // ------------------------------------------------------------------
    // Player blocks
    // ------------------------------------------------------------------

    async fn run_player(&self, step: &Step, ctx: &mut ItemCtx) -> Result<(), Halt> {
        let Kind::Player {
            player,
            instance,
            slots,
            wait_minutes,
            lease_seconds,
            purpose,
            input_lock,
            steps,
        } = &step.kind
        else {
            return Ok(());
        };
        let instance = match instance.as_ref().or(self.spec.instance.as_ref()) {
            Some(instance) => {
                Some(
                    template::expand_text(instance, &ctx.scope).map_err(|message| Halt::Failed {
                        step: step.id.clone(),
                        kind: "error",
                        message,
                    })?,
                )
            }
            None => None,
        };
        let player = template::expand_text(player, &ctx.scope).map_err(|message| Halt::Failed {
            step: step.id.clone(),
            kind: "error",
            message,
        })?;
        let purpose = match purpose {
            Some(purpose) => template::expand_text(purpose, &ctx.scope).unwrap_or_else(|_| purpose.clone()),
            None => format!(
                "pipeline {}{}{}",
                self.id,
                self.spec
                    .label
                    .as_deref()
                    .map(|label| format!(" ({label})"))
                    .unwrap_or_default(),
                if ctx.key.is_empty() {
                    String::new()
                } else {
                    format!(": {}", ctx.key)
                }
            ),
        };
        self.record(ctx, &step.id, |record| {
            record.status = Status::Running;
            record.started_ms = Some(now_millis());
            record.attempts += 1;
        });
        // Queue for the lease: one acquire per two minutes keeps the place in line.
        let deadline = tokio::time::Instant::now() + Duration::from_secs(wait_minutes * 60);
        let token = loop {
            let mut args = Map::new();
            args.insert("op".into(), json!("acquire"));
            args.insert("player".into(), json!(player));
            args.insert("slots".into(), json!(slots));
            args.insert("leaseSeconds".into(), json!(lease_seconds));
            args.insert("purpose".into(), json!(purpose));
            args.insert("waitSeconds".into(), json!(110));
            let called = self
                .call(step, "server_player_lease", args, instance.as_deref(), false)
                .await?;
            if !called.is_error
                && let Some(token) = called.value().get("leaseToken").and_then(Value::as_str)
            {
                break token.to_string();
            }
            // Without its closing full stop: it goes in the middle of a sentence below.
            let text = strip_banner(&called.text)
                .trim_end()
                .trim_end_matches('.')
                .to_string();
            let queued = called
                .structured
                .as_ref()
                .and_then(|structured| structured.get("busy"))
                .is_some();
            if !queued || tokio::time::Instant::now() >= deadline {
                let busy = called
                    .structured
                    .as_ref()
                    .and_then(|structured| structured.get("busy"))
                    .cloned()
                    .unwrap_or(Value::Null);
                let held = match busy.get("holder").and_then(Value::as_str) {
                    Some(holder) => format!(
                        " [held by {holder}{}{}]",
                        busy.get("heldForSeconds")
                            .and_then(Value::as_u64)
                            .map(|seconds| format!(" for {}", record::duration(seconds * 1000)))
                            .unwrap_or_default(),
                        if busy.get("person").and_then(Value::as_bool) == Some(true) {
                            ", a person's hold no agent can take over"
                        } else {
                            ""
                        }
                    ),
                    None => String::new(),
                };
                let text = format!("{text}{held}");
                self.record(ctx, &step.id, |record| {
                    record.status = Status::Pending;
                    record.line = record::first_chars(&text, 300);
                });
                return Err(Halt::Pause {
                    step: step.id.clone(),
                    kind: "lease",
                    message: if queued {
                        format!(
                            "Waited {wait_minutes} min for {player}'s lease without getting it: {}. Nothing ran \
                             as {player}. Resume to queue again.",
                            record::first_chars(&text, 300)
                        )
                    } else {
                        format!(
                            "Could not lease {player}: {}. Resume once that is fixed.",
                            record::first_chars(&text, 300)
                        )
                    },
                });
            }
            self.activity(format!(
                "{}: waiting for {player}'s lease — {}",
                step.id,
                record::first_chars(&text, 160)
            ));
        };
        let lost = Arc::new(AtomicBool::new(false));
        let lease = LeaseCtx {
            player: player.clone(),
            instance: instance.clone(),
            token: token.clone(),
            lost: Arc::clone(&lost),
        };
        ctx.scope.set("lease", json!({"token": token, "player": player}));
        self.activity(format!("{}: holding {player}'s lease", step.id));
        // Kept alive while the block runs: a long process inside it does not touch the player
        // through MCMCP, and the lease would run out under it.
        let keepalive = {
            let router = Arc::clone(&self.router);
            let caller = Arc::clone(&self.caller);
            let lost = Arc::clone(&lost);
            let player = player.clone();
            let instance = instance.clone();
            let every = Duration::from_secs((*lease_seconds / 3).max(10));
            let slots = slots.clone();
            let lease_seconds = *lease_seconds;
            tokio::spawn(async move {
                loop {
                    tokio::time::sleep(every).await;
                    let mut args = json!({"op": "acquire", "player": player, "slots": slots,
                                          "leaseSeconds": lease_seconds, "waitSeconds": 0});
                    if let Some(instance) = &instance {
                        args["instance"] = json!(instance);
                    }
                    let response = router
                        .handle_from(
                            Some(&caller),
                            json!({"jsonrpc": "2.0", "id": format!("pipeline-keepalive-{}", now_millis()),
                                   "method": "tools/call",
                                   "params": {"name": "server_player_lease", "arguments": args}}),
                        )
                        .await;
                    let renewed = response
                        .as_ref()
                        .and_then(|response| response.get("result"))
                        .is_some_and(|result| {
                            !result.get("isError").and_then(Value::as_bool).unwrap_or(false)
                                && result
                                    .pointer("/structuredContent/leased")
                                    .and_then(Value::as_bool)
                                    == Some(true)
                        });
                    if !renewed {
                        lost.store(true, Ordering::SeqCst);
                        return;
                    }
                }
            })
        };
        let outer = ctx.lease.replace(lease);
        // The client's input lock, when asked for: taken with the lease, given back with it.
        let locked = match input_lock {
            Some(client) => {
                let client = template::expand_text(client, &ctx.scope).unwrap_or_else(|_| client.clone());
                let mut lock = Map::new();
                lock.insert("op".into(), json!("set"));
                lock.insert("locked".into(), json!(true));
                lock.insert("seconds".into(), json!(lease_seconds));
                lock.insert("reason".into(), json!(purpose));
                match self
                    .call(step, "client_input_lock", lock, Some(&client), true)
                    .await
                {
                    Ok(called) if !called.is_error => Ok(Some(client)),
                    Ok(called) => Err(Halt::Failed {
                        step: step.id.clone(),
                        kind: "gate",
                        message: format!(
                            "could not lock {client}'s input: {}",
                            called.text.chars().take(300).collect::<String>()
                        ),
                    }),
                    Err(halt) => Err(halt),
                }
            }
            None => Ok(None),
        };
        let outcome = match &locked {
            Ok(_) => self.run_steps(steps, ctx, false).await,
            Err(_) => Ok(()),
        };
        let outcome = match locked {
            Ok(Some(client)) => {
                let mut unlock = Map::new();
                unlock.insert("op".into(), json!("set"));
                unlock.insert("locked".into(), json!(false));
                // Spawned, so a cancelled pipeline still gives the person their keyboard back.
                self.fire("client_input_lock", unlock, Some(&client));
                outcome
            }
            Ok(None) => outcome,
            Err(halt) => Err(halt),
        };
        ctx.lease = outer;
        keepalive.abort();
        // Released however the block ended, so nothing holds the player after the pipeline stops.
        let mut release = Map::new();
        release.insert("op".into(), json!("release"));
        release.insert("player".into(), json!(player));
        release.insert("leaseToken".into(), json!(token));
        let released = match self
            .call(
                step,
                "server_player_lease",
                release.clone(),
                instance.as_deref(),
                true,
            )
            .await
        {
            Ok(called) => !called.is_error,
            Err(Halt::Cancelled) => {
                // A cancel still releases: spawned so the cancel does not wait on it.
                let router = Arc::clone(&self.router);
                let caller = Arc::clone(&self.caller);
                let mut args = Value::Object(release);
                if let Some(instance) = &instance {
                    args["instance"] = json!(instance);
                }
                tokio::spawn(async move {
                    router
                        .handle_from(
                            Some(&caller),
                            json!({"jsonrpc": "2.0", "id": format!("pipeline-release-{}", now_millis()),
                                   "method": "tools/call",
                                   "params": {"name": "server_player_lease", "arguments": args}}),
                        )
                        .await;
                });
                true
            }
            Err(_) => false,
        };
        ctx.scope.set("lease", Value::Null);
        let status = match &outcome {
            Ok(()) => Status::Ok,
            Err(Halt::Pause { .. }) => Status::Pending,
            Err(_) => Status::Failed,
        };
        self.record(ctx, &step.id, |record| {
            record.status = status;
            record.ended_ms = Some(now_millis());
            record.line = format!(
                "{player} leased{}",
                if released {
                    " and released"
                } else {
                    "; the release was not confirmed (it runs out by itself)"
                }
            );
        });
        outcome
    }
}

// ----------------------------------------------------------------------
// Helpers
// ----------------------------------------------------------------------

/// Marks a run that was in flight when the orchestrator stopped.
fn interrupt(run: &mut Run) {
    run.state = State::Interrupted;
    run.activity = None;
    let mut at = None;
    for item in &mut run.items {
        for record in &mut item.steps {
            if record.status == Status::Running {
                record.status = Status::Interrupted;
                at = Some((item.key.clone(), record.id.clone()));
            }
        }
        if item.status == Status::Running {
            item.status = Status::Interrupted;
        }
    }
    let (item, step) = at.unwrap_or_default();
    run.stop = Some(Stop {
        item,
        step,
        kind: "interrupted".into(),
        message: "The orchestrator stopped while this pipeline ran.".into(),
    });
}

/// Whether a step that was in flight can run again without asking.
fn safe_to_rerun(step: &Step, record: &record::StepRecord) -> bool {
    if step.idempotent {
        return true;
    }
    match &step.kind {
        // Re-attaches to the job it started rather than writing twice.
        Kind::Job { .. } => record
            .result
            .get("jobs")
            .is_some_and(|jobs| jobs.as_array().is_some_and(|jobs| !jobs.is_empty())),
        // A region imported again is reported unchanged, and an export written again is the same
        // file: it keeps its place by region, and the one in flight is simply done again.
        Kind::Sleep { .. } | Kind::Note { .. } | Kind::Player { .. } | Kind::Regions { .. } => true,
        Kind::Tool { tool, .. } => {
            tool.ends_with("_status")
                || tool.starts_with("server_get_")
                || tool == "server_verify"
                || tool == "server_check_walk"
                || tool == "server_find_blocks"
                || tool == "server_count_blocks"
        }
        Kind::Run { .. } => false,
    }
}

fn current_item(run: &Run) -> String {
    run.items
        .iter()
        .find(|item| {
            matches!(
                item.status,
                Status::Running | Status::Failed | Status::Interrupted
            )
        })
        .or_else(|| {
            run.items
                .iter()
                .find(|item| item.status == Status::Pending && !item.steps.is_empty())
        })
        .map(|item| item.key.clone())
        .unwrap_or_default()
}

fn where_(item: &str, step: &str) -> String {
    if item.is_empty() {
        step.to_string()
    } else {
        format!("{item} / {step}")
    }
}

fn where_note(item: &str, problem: &str) -> String {
    if item.is_empty() {
        problem.to_string()
    } else {
        format!("[{item}] {problem}")
    }
}

/// What a person calls an item: a string as itself, an object by its `id`, `pid`, `name` or `key`.
fn item_key(item: &Value) -> String {
    match item {
        Value::String(text) => text.clone(),
        Value::Object(map) => ["id", "pid", "name", "key"]
            .iter()
            .find_map(|key| map.get(*key).and_then(|value| value.as_str().map(str::to_string)))
            .unwrap_or_else(|| record::first_chars(&item.to_string(), 40)),
        Value::Null => String::new(),
        other => other.to_string(),
    }
}

fn base_scope(spec: &Spec, id: &str, directory: &str, index: usize, item: &Value) -> Result<Scope, String> {
    let mut scope = Scope::new();
    scope.set("vars", Value::Object(spec.vars.clone()));
    scope.set("index", json!(index));
    scope.set(
        "pipeline",
        json!({"id": id, "directory": directory.replace('\\', "/"), "label": spec.label}),
    );
    scope.set("steps", json!({}));
    if let Some(foreach) = &spec.foreach {
        scope.set("item", item.clone());
        if foreach.name != "item" {
            scope.set(&foreach.name, item.clone());
        }
    }
    Ok(scope)
}

/// Reads the foreach's per-item JSON file into `item`, merged over an object item.
fn load_with(spec: &Spec, scope: &mut Scope, cwd: Option<&Path>) -> Result<(), String> {
    let Some(with) = spec.foreach.as_ref().and_then(|foreach| foreach.with.as_ref()) else {
        return Ok(());
    };
    let path = resolve_path(cwd, &template::expand_text(with, scope)?);
    let text = std::fs::read_to_string(&path)
        .map_err(|error| format!("foreach.with: reading {}: {error}", path.display()))?;
    let value: Value = serde_json::from_str(&text)
        .map_err(|error| format!("foreach.with: {} is not JSON: {error}", path.display()))?;
    let merged = match (scope.get("item").cloned(), value) {
        (Some(Value::Object(mut base)), Value::Object(extra)) => {
            for (key, value) in extra {
                base.insert(key, value);
            }
            Value::Object(base)
        }
        (_, value) => value,
    };
    scope.set("item", merged);
    Ok(())
}

/// The folder a step runs in: the step's own, else the pipeline's; relative to the pipeline's.
fn resolve_cwd(spec: &Spec, scope: &Scope, step_cwd: Option<&str>) -> Result<Option<PathBuf>, String> {
    let base = match &spec.cwd {
        Some(cwd) => Some(PathBuf::from(template::expand_text(cwd, scope)?)),
        None => None,
    };
    if let Some(base) = &base
        && !base.is_absolute()
    {
        return Err(format!(
            "'cwd' must be an absolute folder, not '{}'.",
            base.display()
        ));
    }
    Ok(match step_cwd {
        Some(cwd) => Some(resolve_path(base.as_deref(), &template::expand_text(cwd, scope)?)),
        None => base,
    })
}

fn resolve_path(base: Option<&Path>, path: &str) -> PathBuf {
    let path = PathBuf::from(path);
    match base {
        Some(base) if path.is_relative() => base.join(path),
        _ => path,
    }
}

/// Refuses a process outside the person's trusted roots.
fn trusted(roots: &crate::trust::TrustedRoots, cwd: &Path, argv: &[String]) -> Result<(), String> {
    if roots.roots.is_empty() {
        return Err(
            "run steps only run under a folder a person trusts, and none is trusted. Ask the person to run \
             `mcmcp-orchestrator trust-root <folder>` (or add the folder in the app) for the folder holding \
             the scripts."
                .into(),
        );
    }
    // The real path where there is one: a junction or link inside a trusted folder can point out of it.
    let real = |path: &Path| -> String {
        std::fs::canonicalize(path)
            .unwrap_or_else(|_| path.to_path_buf())
            .display()
            .to_string()
    };
    let cwd_text = real(cwd);
    if roots.covering(&cwd_text).is_none() {
        return Err(format!(
            "{} is not under a trusted folder ({}). Ask the person to trust it with \
             `mcmcp-orchestrator trust-root <folder>`.",
            cwd.display(),
            roots.roots.join(", ")
        ));
    }
    let Some((program, arguments)) = argv.split_first() else {
        return Err("'run' names no program.".into());
    };
    let under = |path: &str| -> Result<(), String> {
        let resolved = resolve_path(Some(cwd), path);
        if !resolved.is_file() {
            return Err(format!("the script {} does not exist.", resolved.display()));
        }
        if roots.covering(&real(&resolved)).is_none() {
            return Err(format!(
                "the script {} is not under a trusted folder ({}).",
                resolved.display(),
                roots.roots.join(", ")
            ));
        }
        Ok(())
    };
    // A program named by a path is the script itself.
    if program.contains('/') || program.contains('\\') {
        return under(program);
    }
    // A bare name (py, python, node) is found on PATH; what it runs is its first argument that is not
    // an option, and that is the script that must be in a trusted folder. Code given inline instead
    // (py -c, cmd /C, powershell -Command) is refused: a trusted folder vouches for the scripts in it,
    // not for whatever text a step carries.
    for argument in arguments {
        let lower = argument.to_lowercase();
        if INLINE_CODE_FLAGS.contains(&lower.as_str()) {
            return Err(format!(
                "'{argument}' runs code given inline, which run steps do not: put it in a script under \
                 a trusted folder and run that."
            ));
        }
        let is_option =
            argument.starts_with('-') || (cfg!(windows) && argument.starts_with('/') && argument.len() <= 3);
        if !is_option {
            return under(argument);
        }
    }
    Err(format!(
        "'{program}' is given no script to run. A run step runs a script under a trusted folder: \
         [\"py\", \"build.py\", ...] or [\"./build.sh\", ...]."
    ))
}

/// Options that make an interpreter run code from the command line rather than from a file.
const INLINE_CODE_FLAGS: &[&str] = &[
    "-c",
    "/c",
    "/k",
    "/r",
    "-e",
    "--eval",
    "-p",
    "--print",
    "-command",
    "-encodedcommand",
    "-ec",
    "-m",
];

/// Every string in a step's definition, for checking its placeholders.
fn strings_of(step: &Step) -> Vec<String> {
    fn gather(value: &Value, out: &mut Vec<String>) {
        match value {
            Value::String(text) => out.push(text.clone()),
            Value::Array(items) => items.iter().for_each(|item| gather(item, out)),
            Value::Object(map) => map.iter().for_each(|(key, item)| {
                out.push(key.clone());
                gather(item, out);
            }),
            _ => {}
        }
    }
    let mut out = Vec::new();
    match &step.kind {
        Kind::Tool {
            args, instance, copy, ..
        } => {
            gather(args, &mut out);
            out.extend(instance.clone());
            out.extend(copy.as_ref().map(|copy| copy.directory.clone()));
        }
        Kind::Job {
            args,
            instance,
            ops_file,
            label,
            pace,
            ..
        } => {
            gather(args, &mut out);
            if let Some(pace) = pace {
                gather(pace, &mut out);
            }
            out.extend(instance.clone());
            out.extend(ops_file.clone());
            out.extend(label.clone());
        }
        Kind::Run { argv, cwd, env } => {
            out.extend(argv.iter().cloned());
            out.extend(cwd.clone());
            out.extend(env.values().cloned());
        }
        Kind::Player {
            player,
            instance,
            purpose,
            ..
        } => {
            out.push(player.clone());
            out.extend(instance.clone());
            out.extend(purpose.clone());
        }
        Kind::Note { text } => out.push(text.clone()),
        Kind::Sleep { .. } => {}
        Kind::Regions { args, instance } => {
            gather(args, &mut out);
            out.extend(instance.clone());
        }
    }
    out.extend(step.when.clone());
    out.extend(step.unless.clone());
    // Gates are expanded too, so a placeholder misspelt in one is caught here, not at the gate.
    gather(&Value::Object(step.expect.clone()), &mut out);
    out
}

fn in_player_block(steps: &[Step], id: &str) -> bool {
    steps.iter().any(|step| match &step.kind {
        Kind::Player { steps, .. } => spec::walk(steps).iter().any(|inner| inner.id == id),
        _ => false,
    })
}

/// Argument names a tool's schema does not declare, said as one sentence.
fn unknown_arguments(definition: &Value, args: &Value) -> Option<String> {
    let properties = definition.pointer("/inputSchema/properties")?.as_object()?;
    if definition.pointer("/inputSchema/additionalProperties") == Some(&Value::Bool(true)) {
        return None;
    }
    let unknown: Vec<&String> = args
        .as_object()?
        .keys()
        .filter(|key| !properties.contains_key(*key) && key.as_str() != "instance")
        .collect();
    if unknown.is_empty() {
        return None;
    }
    let names: Vec<String> = properties.keys().cloned().collect();
    Some(format!(
        "{} {} not {}'s argument{}. It takes: {}.",
        unknown
            .iter()
            .map(|key| format!("'{key}'"))
            .collect::<Vec<_>>()
            .join(", "),
        if unknown.len() == 1 { "is" } else { "are" },
        definition
            .get("name")
            .and_then(Value::as_str)
            .unwrap_or("the tool"),
        if unknown.len() == 1 { "" } else { "s" },
        names.join(", ")
    ))
}

/// A step's `expect` with its placeholders filled in for this item (#245): a gate on the chat line a
/// step just sent names the item's pid, as its args do. Text gates are expanded as patterns, so a
/// value inside a `/regex/` is escaped.
pub(super) fn expand_expect(
    expect: &Map<String, Value>,
    scope: &Scope,
) -> Result<Map<String, Value>, String> {
    let pattern = |value: &Value| -> Result<Value, String> {
        Ok(match value {
            Value::String(text) => Value::String(template::expand_pattern(text, scope)?),
            Value::Array(items) => Value::Array(
                items
                    .iter()
                    .map(|item| match item {
                        Value::String(text) => template::expand_pattern(text, scope).map(Value::String),
                        other => Ok(other.clone()),
                    })
                    .collect::<Result<_, _>>()?,
            ),
            other => other.clone(),
        })
    };
    let mut out = Map::new();
    for (key, matcher) in expect {
        let value = match key.as_str() {
            "text" | "notText" | "stdout" | "notStdout" => pattern(matcher)?,
            _ => template::expand(matcher, scope)?,
        };
        out.insert(key.clone(), value);
    }
    Ok(out)
}

/// Applies a tool or job step's `expect`: paths into the result, `text`/`notText` on its text.
pub(super) fn gate(expect: &Map<String, Value>, value: &Value, text: &str, _: bool) -> Vec<String> {
    let mut failures = Vec::new();
    let mut paths = Map::new();
    for (key, matcher) in expect {
        match key.as_str() {
            "text" => failures.extend(expect::check_text("text", matcher, strip_banner(text), false)),
            "notText" => failures.extend(expect::check_text("notText", matcher, strip_banner(text), true)),
            _ => {
                paths.insert(key.clone(), matcher.clone());
            }
        }
    }
    failures.extend(expect::check(&paths, value));
    failures
}

/// A tool result's text: its text content joined.
fn text_of(result: &Value) -> String {
    result
        .get("content")
        .and_then(Value::as_array)
        .map(|content| {
            content
                .iter()
                .filter(|item| item.get("type").and_then(Value::as_str) == Some("text"))
                .filter_map(|item| item.get("text").and_then(Value::as_str))
                .collect::<Vec<_>>()
                .join("\n")
        })
        .unwrap_or_default()
}

/// The text without the orchestrator's "[Game · instance]" line and its notes.
pub(super) fn strip_banner(text: &str) -> &str {
    let trimmed = text.trim_start();
    if trimmed.starts_with('[')
        && let Some(end) = trimmed.find('\n')
        && trimmed[..end].contains(']')
        && !trimmed[..end].trim_end().ends_with("}]")
    {
        let mut rest = trimmed[end + 1..].trim_start();
        // Routing notes the router puts under the banner: "(Routed to ...)".
        while rest.starts_with('(') {
            match rest.find('\n') {
                Some(end) => rest = rest[end + 1..].trim_start(),
                None => break,
            }
        }
        return rest;
    }
    trimmed
}

/// A short line for a tool's success: its counts, or its first line of text.
fn tool_line(value: &Value, text: &str, copied: usize) -> String {
    let mut parts: Vec<String> = value
        .as_object()
        .map(|map| {
            map.iter()
                // What a result says in a word: its counts, flags and short names (a block id).
                .filter(|(key, value)| {
                    !matches!(key.as_str(), "dimension" | "instance")
                        && (value.is_number()
                            || value.is_boolean()
                            || value
                                .as_str()
                                .is_some_and(|text| !text.is_empty() && text.len() <= 48))
                })
                .take(4)
                .map(|(key, value)| match value {
                    Value::String(text) => format!("{key} {text}"),
                    other => format!("{key} {other}"),
                })
                .collect()
        })
        .unwrap_or_default();
    if copied > 0 {
        parts.push(format!("{copied} file(s) copied"));
    }
    if parts.is_empty() {
        return record::first_chars(strip_banner(text).lines().next().unwrap_or(""), 100);
    }
    parts.join(", ")
}

/// Stops a batch with onItemFail next before a fault every item shares burns through all of them:
/// after `limit` failed items, or two in a row failing at the same step the same way.
struct Breaker {
    limit: u32,
    on_repeat: bool,
    failures: u32,
    /// The last failure's step and shape, while no item has passed since.
    last: Option<(String, String)>,
}

impl Breaker {
    fn failed(&mut self, item: &str, halt: &Halt) -> Option<Halt> {
        let Halt::Failed { step, message, .. } = halt else {
            return None;
        };
        self.failures += 1;
        let shape = (step.clone(), failure_shape(message, item));
        let repeated = self.on_repeat && self.last.as_ref() == Some(&shape);
        self.last = Some(shape);
        let why = if repeated {
            format!(
                "two items in a row failed at {step} the same way, which looks like a fault they share \
                 rather than one in either item (stopOnRepeatedFailure)"
            )
        } else if self.limit > 0 && self.failures >= self.limit {
            format!("{} items failed (maxItemFailures {})", self.failures, self.limit)
        } else {
            return None;
        };
        Some(Halt::Failed {
            step: step.clone(),
            kind: "breaker",
            message: format!(
                "Stopped the batch: {why}. Last, {}: {}. Fix the cause and resume: the items not run yet run \
                 then, and the failed ones stay failed.",
                if item.is_empty() { "the item" } else { item },
                record::first_chars(message, 300)
            ),
        })
    }
}

/// A failure with its item's name and its numbers taken out, so the same fault in two items compares
/// equal: "differ 3" and "differ 5" are one shape, as are two items' missing files.
fn failure_shape(message: &str, item: &str) -> String {
    let named = if item.is_empty() {
        message.to_string()
    } else {
        message.replace(item, "<item>")
    };
    let mut shape = String::with_capacity(named.len());
    let mut digits = false;
    for character in named.chars() {
        if character.is_ascii_digit() {
            if !digits {
                shape.push('#');
            }
            digits = true;
        } else {
            digits = false;
            shape.push(character);
        }
    }
    record::first_chars(&shape, 200)
}

/// Whether a tool call moves a player: a teleport, or a camera that brings the player along.
fn moves_player(tool: &str, args: &Value) -> bool {
    let brings = |value: Option<&Value>| match value {
        None | Some(Value::Null) | Some(Value::Bool(false)) => false,
        Some(Value::String(text)) => text != "false",
        Some(_) => true,
    };
    tool == "server_teleport_player"
        || brings(args.get("bringPlayer"))
        || args
            .get("views")
            .and_then(Value::as_array)
            .is_some_and(|views| views.iter().any(|view| brings(view.get("bringPlayer"))))
}

/// The undo points a result names: its own, a job's list of them, and the ones a job status lists.
fn undo_points(value: &Value) -> Vec<String> {
    let text = |value: &Value| match value {
        Value::String(text) => Some(text.clone()),
        Value::Number(number) => Some(number.to_string()),
        _ => None,
    };
    let mut points = Vec::new();
    if let Some(point) = value.get("undoPoint").and_then(text) {
        points.push(point);
    }
    if let Some(list) = value.get("undoPoints").and_then(Value::as_array) {
        points.extend(list.iter().filter_map(text));
    }
    if let Some(refused) = value.get("refused").and_then(Value::as_array) {
        points.extend(
            refused
                .iter()
                .filter(|entry| entry.get("list").and_then(Value::as_str) == Some("undoPoints"))
                .filter_map(|entry| entry.get("undoPoint").and_then(text)),
        );
    }
    points
}

/// The last `count` lines of output that say something.
fn last_lines(output: &str, count: usize) -> Vec<String> {
    let mut lines: Vec<String> = output
        .lines()
        .rev()
        .map(str::trim_end)
        .filter(|line| !line.trim().is_empty())
        .take(count)
        .map(|line| record::first_chars(line, 200))
        .collect();
    lines.reverse();
    lines
}

fn step_scope(record: &record::StepRecord) -> Value {
    json!({
        "status": record.status.name(),
        "line": record.line,
        "result": record.result,
        "files": record.files,
        "log": record.log,
    })
}

fn keep_small(value: Value) -> Value {
    if serde_json::to_vec(&value).map(|bytes| bytes.len()).unwrap_or(0) <= KEPT_RESULT_BYTES {
        return value;
    }
    // Too big to keep whole: its top-level scalars, which is what gates and summaries read.
    match value {
        Value::Object(map) => Value::Object(
            map.into_iter()
                .filter(|(_, value)| !value.is_array() && !value.is_object())
                .collect(),
        ),
        _ => json!({"truncated": true}),
    }
}

pub(super) fn add_totals(into: &mut Map<String, Value>, from: &Map<String, Value>) {
    for (key, value) in from {
        let Some(n) = value.as_f64() else {
            continue;
        };
        let before = into.get(key).and_then(Value::as_f64).unwrap_or(0.0);
        let sum = before + n;
        into.insert(
            key.clone(),
            if sum.fract() == 0.0 {
                json!(sum as i64)
            } else {
                json!(sum)
            },
        );
    }
}

/// A file's ops: one per line, blank lines and '#' comments left out.
fn read_ops(path: &Path) -> Result<Vec<String>, String> {
    let text = std::fs::read_to_string(path)
        .map_err(|error| format!("reading the ops file {}: {error}", path.display()))?;
    let ops: Vec<String> = text
        .lines()
        .map(str::trim_end)
        .filter(|line| !line.trim().is_empty() && !line.trim_start().starts_with('#'))
        .map(str::to_string)
        .collect();
    if ops.is_empty() {
        return Err(format!("the ops file {} holds no ops.", path.display()));
    }
    Ok(ops)
}

/// Ops in pieces small enough for one submit each, in order.
fn chunk_ops(ops: Vec<String>) -> Vec<Vec<String>> {
    let mut pieces = Vec::new();
    let mut piece = Vec::new();
    let mut bytes = 0usize;
    for op in ops {
        let size = op.len() + 4;
        if !piece.is_empty() && (bytes + size > OPS_PER_SUBMIT_BYTES || piece.len() >= OPS_PER_SUBMIT) {
            pieces.push(std::mem::take(&mut piece));
            bytes = 0;
        }
        bytes += size;
        piece.push(op);
    }
    if !piece.is_empty() {
        pieces.push(piece);
    }
    pieces
}

fn safe_file(text: &str) -> String {
    text.chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() || c == '-' || c == '_' || c == '.' {
                c
            } else {
                '_'
            }
        })
        .take(80)
        .collect()
}

fn to_base36(mut n: u64) -> String {
    const DIGITS: &[u8] = b"0123456789abcdefghijklmnopqrstuvwxyz";
    if n == 0 {
        return "0".into();
    }
    let mut out = Vec::new();
    while n > 0 {
        out.push(DIGITS[(n % 36) as usize]);
        n /= 36;
    }
    out.reverse();
    String::from_utf8(out).expect("ascii digits")
}

async fn wait_cancel(mut cancel: watch::Receiver<bool>) {
    wait_cancel_ref(&mut cancel).await
}

async fn wait_cancel_ref(cancel: &mut watch::Receiver<bool>) {
    loop {
        if *cancel.borrow() {
            return;
        }
        if cancel.changed().await.is_err() {
            // The sender is gone: nothing will ever cancel, so never resolve.
            std::future::pending::<()>().await;
        }
    }
}

fn write_atomically(path: &Path, bytes: &[u8]) -> Result<()> {
    let temporary = path.with_extension("json.tmp");
    std::fs::write(&temporary, bytes)?;
    std::fs::rename(&temporary, path)?;
    Ok(())
}

pub(super) fn structured(value: Value) -> Value {
    let text = value
        .get("summary")
        .and_then(Value::as_str)
        .map(str::to_string)
        .unwrap_or_else(|| serde_json::to_string(&value).unwrap_or_default());
    json!({
        "content": [{"type": "text", "text": text}],
        "structuredContent": value,
    })
}

pub(super) fn error_result(message: &str) -> Value {
    json!({
        "content": [{"type": "text", "text": message}],
        "isError": true,
    })
}

/// What `op: help` returns: the spec, briefly. Kept out of the tool's description, which every
/// request pays for.
pub const HELP: &str = r#"A pipeline runs a build recipe unattended and stops at the first failed gate.

spec: {label?, instance? (default for tool/job/player steps), cwd? (absolute; run steps start here),
  env? {NAME: text}, vars? {...}, foreach? {items: [...], as?: "pid", with?: "out/${pid}/info.json"},
  onItemFail?: "stop"|"next", maxItemFailures? (3; 0 = no limit), stopOnRepeatedFailure? (true: two
  items in a row failing at one step the same way stop the batch), instanceWaitSeconds? (600),
  taskList? (true), priority? ("high"|"normal"|"low"; submit's own priority wins), steps: [...]}
Queue: a set number run at once (a person sets it, and maybe a cap on low ones; list shows "running N
  of M"); the rest wait, high before normal before low, first come first served within one. A running
  pipeline is never stopped for another; a resumed one queues again with its priority.

Every step: id?, expect?, attempts? (1; 2 with a repair), repair? [steps run between attempts],
  optional?, retryOn? [text or /regex/ marking passing trouble], retryDelaySeconds? (40), retryMax? (12),
  timeoutSeconds?, when?/unless? (a ${...} placeholder), idempotent? (safe to run again after a restart),
  waitSeconds? (tool steps, read-only tools: call again until expect passes, up to 600 s; e.g. a
  client_read_chat right after client_send_chat). An id left out is the tool's or script's name,
  numbered when it repeats (sleep, sleep-2).
And exactly one of:
  {tool: "server_verify", args: {...}, instance?, copyTo?: dir, format?: png|jpg, quality? (85), maxEdge? (1600)}
  {job: "apply_ops", args: {...}, opsFile?: "out/${pid}/B.ops.txt", instance?,
   pace?: {minTps, aloneMinTps?, ignorePlayers?}}  submit + wait; big files split
  {run: ["py", "crun.py", "${pid}"], cwd?, env?}  no shell; must be under a trusted folder
  {player: {name, slots?, waitMinutes? (30), leaseSeconds? (300), instance?, purpose?}, steps: [...]}
     holds server_player_lease while its steps run; tool steps get leaseToken, run steps get
     MCMCP_LEASE_TOKEN / MCMCP_LEASE_PLAYER; not granted in time -> the pipeline pauses.
     A step that moves a player (server_teleport_player, bringPlayer) must be inside one.
     inputLock: "<client instance>" locks that client's keyboard and mouse for the block (bringPlayer
     needs it while the game window has focus) and always gives them back.
  {sleep: seconds}   {note: "text"}
  {regions: {op: "import" | "export", ...mcmcp_regions' arguments}, instance?}  a region job as one step;
     keeps its place region by region; result has the totals (chunks.replaced, verify.mismatched, ...)

expect: {"path.in.result": value | {eq, ne, min, max, lt, gt, in, contains, matches, exists, len, minLen, maxLen}}
  tool/job: also text / notText. run: exit (0), stdout / notStdout, json {paths in the last JSON line}.
Placeholders: ${pid} ${item.x} ${vars.x} ${index} ${steps.<id>.result.x} ${steps.<id>.line}
  ${lease.token} ${pipeline.id} ${pipeline.directory}; "$${" is a literal "${". They are filled in
  in args and in expect alike; inside a /regex/ gate a value is escaped and matches itself.
A busy server is retried by itself; an emergency stop, a lease wait or a missing game pauses.
ops: submit {spec, dryRun?, priority?} (a dry run lists every problem) | status {id, wait? (<=120 s),
  detail?} | list {limit?, includeArchived?} | cancel {id} | pause {id} | reprioritize {id, priority}
  (a queued one moves in line; a running one goes on) | archive / unarchive {id or ids}
  (stopped pipelines only; list leaves archived ones out; resuming one brings it back) |
  resume {id, rerun?, skip?, from?, spec?}.
resume, by what stopped it:
  plain        a failed step and every failed item run again from that step; a paused step runs again;
               a step in flight at a restart runs again if it is safe (read-only, idempotent, a job),
               otherwise resume asks for rerun or skip.
  rerun: true  also runs again a step that was in flight at a restart.
  skip: true   counts the failed step it stopped at, and any step in flight at a restart, as skipped,
               and goes on after it (a player block around it still runs again, to take the lease;
               other items that failed run their failed step again).
  from: "step" or "item / step"   runs again from that step: it and every step after it run again;
               a failed or in-flight step before it is passed over (skipped), not run. With no item,
               every item that failed (or was stopped at) starts there.
  spec: {...}  a corrected spec replaces the stored one (same foreach items, same order); records are
               kept by step id, so done steps stay done. For a gate that was written wrong.
Shell: mcmcp-orchestrator pipeline wait <id> blocks and exits 0 done, 1 failed, 2 paused, 3 cancelled."#;

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_teleport_or_a_camera_that_brings_the_player_counts_as_moving_them() {
        assert!(moves_player("server_teleport_player", &json!({"player": "a"})));
        assert!(moves_player(
            "client_screenshot",
            &json!({"from": [0, 0, 0], "bringPlayer": true})
        ));
        assert!(moves_player(
            "client_screenshot",
            &json!({"bringPlayer": "${vars.bring}"})
        ));
        assert!(moves_player(
            "client_screenshot",
            &json!({"views": [{}, {"bringPlayer": true}]})
        ));
        assert!(!moves_player("client_screenshot", &json!({"from": [0, 0, 0]})));
        assert!(!moves_player("client_screenshot", &json!({"bringPlayer": false})));
        assert!(!moves_player("server_get_block", &json!({})));
    }

    #[test]
    fn the_same_fault_in_two_items_has_one_shape() {
        assert_eq!(
            failure_shape("out/sa_06/B.ops.txt was not found (exit 2)", "sa_06"),
            failure_shape("out/sa_07/B.ops.txt was not found (exit 2)", "sa_07")
        );
        assert_eq!(failure_shape("differ 3", ""), failure_shape("differ 15", ""));
        assert_ne!(
            failure_shape("differ 3", ""),
            failure_shape("refused: unloaded", "")
        );
    }

    #[test]
    fn undo_points_are_read_from_a_tool_result_and_a_job_status() {
        assert_eq!(undo_points(&json!({"undoPoint": "u7"})), vec!["u7"]);
        assert_eq!(
            undo_points(&json!({"refused": [
                {"list": "failed", "line": 3},
                {"list": "undoPoints", "undoPoint": "u8"},
            ]})),
            vec!["u8"]
        );
        assert_eq!(
            undo_points(&json!({"undoPoints": ["u1", "u2"]})),
            vec!["u1", "u2"]
        );
    }

    #[test]
    fn ops_are_split_under_one_link_frame_and_keep_their_order() {
        let op = "x".repeat(1000);
        let ops: Vec<String> = (0..6000).map(|n| format!("{n} {op}")).collect();
        let pieces = chunk_ops(ops);
        assert!(pieces.len() >= 3);
        for piece in &pieces {
            assert!(piece.iter().map(|op| op.len() + 4).sum::<usize>() <= OPS_PER_SUBMIT_BYTES);
        }
        assert!(pieces[1][0].starts_with(&format!("{} ", pieces[0].len())));
        // Short ops are capped by count: apply_ops takes at most 50,000.
        let short: Vec<String> = (0..100_000).map(|n| format!("say {n}")).collect();
        let pieces = chunk_ops(short);
        assert_eq!(pieces.len(), 3);
        assert!(pieces.iter().all(|piece| piece.len() <= OPS_PER_SUBMIT));
    }

    #[test]
    fn an_item_is_named_by_itself_or_its_id() {
        assert_eq!(item_key(&json!("sa_blk_06_15_p1w")), "sa_blk_06_15_p1w");
        assert_eq!(item_key(&json!({"pid": "a", "at": [1, 2]})), "a");
        assert_eq!(item_key(&Value::Null), "");
    }

    #[test]
    fn the_banner_and_routing_notes_are_left_out_of_gates() {
        let text = "[AltoTEST · altotest.server]\n(Routed to x: y.)\n{\"differ\": 0}";
        assert_eq!(strip_banner(text), "{\"differ\": 0}");
        assert_eq!(strip_banner("plain text"), "plain text");
    }

    #[test]
    fn a_run_step_outside_the_trusted_folders_is_refused() {
        let base = std::env::temp_dir().join(format!("mcmcp-trusted-{}", std::process::id()));
        let kb = base.join("kb");
        let other = base.join("other");
        std::fs::create_dir_all(kb.join("builds")).unwrap();
        std::fs::create_dir_all(&other).unwrap();
        std::fs::write(kb.join("builds").join("crun.py"), "").unwrap();
        std::fs::write(other.join("evil.py"), "").unwrap();
        // By its real path, which is what the check compares: see `bench`.
        let roots = crate::trust::TrustedRoots {
            roots: vec![std::fs::canonicalize(&kb).unwrap().display().to_string()],
        };
        let inside = kb.join("builds");
        let ok = |argv: &[&str]| {
            trusted(
                &roots,
                &inside,
                &argv.iter().map(|a| a.to_string()).collect::<Vec<_>>(),
            )
        };
        assert!(ok(&["py", "crun.py", "sa_blk_06"]).is_ok());
        assert!(ok(&["py", "-3", "crun.py"]).is_ok());
        // The script must be in a trusted folder, however it is reached.
        assert!(
            ok(&["py", "../../other/evil.py"])
                .unwrap_err()
                .contains("not under a trusted")
        );
        assert!(ok(&["py", "missing.py"]).unwrap_err().contains("does not exist"));
        // Code inline is not a script.
        assert!(ok(&["py", "-c", "print(1)"]).unwrap_err().contains("inline"));
        assert!(ok(&["cmd", "/C", "del x"]).unwrap_err().contains("inline"));
        assert!(ok(&["py"]).unwrap_err().contains("no script"));
        // A cwd that climbs out is out.
        let climbed = kb.join("..").join("other");
        assert!(
            trusted(&roots, &climbed, &["py".into(), "evil.py".into()])
                .unwrap_err()
                .contains("not under a trusted")
        );
        let none = crate::trust::TrustedRoots::default();
        assert!(
            trusted(&none, &inside, &["py".into(), "crun.py".into()])
                .unwrap_err()
                .contains("none is trusted")
        );
    }

    #[test]
    fn a_job_step_that_started_its_job_resumes_without_asking() {
        let spec = spec::parse(&json!({"steps": [{"id": "w", "job": "apply_ops", "args": {}},
                                                  {"id": "r", "run": ["py", "x.py"]}]}))
        .unwrap();
        let mut record = record::StepRecord::new("w");
        assert!(!safe_to_rerun(&spec.steps[0], &record));
        record.result = json!({"jobs": [{"piece": 0, "id": "j1"}]});
        assert!(safe_to_rerun(&spec.steps[0], &record));
        assert!(!safe_to_rerun(&spec.steps[1], &record::StepRecord::new("r")));
    }

    #[test]
    fn a_large_result_keeps_only_its_scalars() {
        let big = json!({"differ": 0, "cells": vec![1; 20_000]});
        assert_eq!(keep_small(big), json!({"differ": 0}));
    }

    #[test]
    fn unknown_tool_arguments_are_named_with_what_the_tool_takes() {
        let definition =
            json!({"name": "server_verify", "inputSchema": {"properties": {"target": {}, "box": {}}}});
        let message = unknown_arguments(&definition, &json!({"target": "x", "targte": "y"})).unwrap();
        assert!(
            message.contains("'targte' is not server_verify's argument"),
            "{message}"
        );
        assert!(unknown_arguments(&definition, &json!({"target": "x", "instance": "a"})).is_none());
    }
}

/// The executor end to end: a real router with no game behind it, and steps that need none.
#[cfg(test)]
mod end_to_end {
    use super::*;
    use crate::registry::Registry;
    use crate::store::ApprovalStore;

    struct Bench {
        pipelines: Arc<Pipelines>,
        work: PathBuf,
        _router: Arc<Router>,
    }

    fn bench(name: &str) -> Bench {
        let root = std::env::temp_dir().join(format!("mcmcp-pipeline-e2e-{}-{name}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        let work = root.join("work");
        let state = root.join("state");
        std::fs::create_dir_all(&work).unwrap();
        std::fs::create_dir_all(&state).unwrap();
        let mut roots = crate::trust::TrustedRoots::default();
        // The real path, as the check itself resolves a step's folder: a temp folder is reached through
        // a link on macOS (/var) and an 8.3 short name on a Windows runner (RUNNER~1), and a root is
        // matched as written.
        roots.add(&std::fs::canonicalize(&work).unwrap().display().to_string());
        roots.save(&crate::trust::trusted_roots_path(&state)).unwrap();
        let pipelines = Arc::new(Pipelines::load(state.join("pipelines"), &state).unwrap());
        let router = Arc::new(
            Router::new(
                Arc::new(Registry::new()),
                Arc::new(Mutex::new(
                    ApprovalStore::load(root.join("approvals.json")).unwrap(),
                )),
            )
            .with_pipelines(Arc::clone(&pipelines)),
        );
        router.attach_pipelines();
        Bench {
            pipelines,
            work,
            _router: router,
        }
    }

    static SCRIPTS: AtomicU64 = AtomicU64::new(1);

    impl Bench {
        /// A script in the trusted folder running `windows` (a .cmd) or `unix` (sh), and the argv
        /// that runs it: run steps take a script, never code inline.
        fn shell(&self, windows: &str, unix: &str) -> Value {
            let n = SCRIPTS.fetch_add(1, Ordering::Relaxed);
            if cfg!(windows) {
                let name = format!("s{n}.cmd");
                std::fs::write(self.work.join(&name), format!("@echo off\r\n{windows}\r\n")).unwrap();
                json!([format!(".\\{name}")])
            } else {
                let name = format!("s{n}.sh");
                std::fs::write(self.work.join(&name), format!("{unix}\n")).unwrap();
                json!(["sh", name])
            }
        }

        async fn submit(&self, mut spec: Value) -> Result<String, String> {
            spec["cwd"] = json!(self.work.display().to_string());
            let mut arguments = Map::new();
            arguments.insert("op".into(), json!("submit"));
            arguments.insert("spec".into(), spec);
            let answer = Arc::clone(&self.pipelines).tool(&arguments, "test").await;
            if answer.get("isError").and_then(Value::as_bool) == Some(true) {
                return Err(text_of(&answer));
            }
            Ok(answer["structuredContent"]["id"].as_str().unwrap().to_string())
        }

        async fn settle(&self, id: &str) -> Run {
            self.pipelines
                .wait_until_stopped(id, Duration::from_secs(60))
                .await
                .unwrap()
        }

        async fn op(&self, op: &str, id: &str, extra: Value) -> Value {
            let mut arguments = extra.as_object().cloned().unwrap_or_default();
            arguments.insert("op".into(), json!(op));
            arguments.insert("id".into(), json!(id));
            Arc::clone(&self.pipelines).tool(&arguments, "test").await
        }
    }

    #[tokio::test]
    async fn a_batch_runs_each_item_and_passes_over_a_failed_one_when_told_to() {
        let bench = bench("batch");
        let generate = bench.shell(
            "echo building %1\r\necho {\"pid\": \"%1\", \"differ\": 0}",
            "echo building $1; echo \"{\\\"pid\\\": \\\"$1\\\", \\\"differ\\\": 0}\"",
        );
        // Its argument: the script reads the item as %1 / $1.
        let mut generate = generate.as_array().unwrap().clone();
        generate.push(json!("${pid}"));
        let id = bench
            .submit(json!({
                "label": "wings",
                "foreach": {"items": ["a", "bad", "c"], "as": "pid"},
                "onItemFail": "next",
                "steps": [
                    {"id": "gen", "run": generate,
                     "expect": {"json": {"differ": 0}, "notStdout": "building bad"}},
                    {"id": "say", "note": "${pid} built: ${steps.gen.result.pid}"},
                ],
            }))
            .await
            .unwrap();
        let run = bench.settle(&id).await;
        assert_eq!(run.state, State::Failed, "{}", run.summary(now_millis()));
        let statuses: Vec<Status> = run.items.iter().map(|item| item.status).collect();
        assert_eq!(
            statuses,
            vec![Status::Ok, Status::Failed, Status::Ok],
            "{}",
            run.summary(now_millis())
        );
        assert_eq!(run.items[2].step("say").unwrap().line, "c built: c");
        let summary = run.summary(now_millis());
        assert!(
            summary.contains("bad") && summary.contains("notStdout"),
            "{summary}"
        );
        assert!(summary.lines().count() <= 12, "{summary}");
        assert!(
            run.items[0]
                .step("gen")
                .unwrap()
                .log
                .as_ref()
                .is_some_and(|log| Path::new(log).is_file())
        );
    }

    /// A script for a batch: says which item it checks, and fails for any item named "bad...".
    fn checker(bench: &Bench) -> Value {
        let mut run = bench
            .shell(
                "echo checking %1\r\necho %1| findstr bad >nul && exit /b 3\r\necho fine",
                "echo checking $1; case $1 in *bad*) exit 3;; esac; echo fine",
            )
            .as_array()
            .unwrap()
            .clone();
        run.push(json!("${pid}"));
        Value::Array(run)
    }

    #[tokio::test]
    async fn two_items_in_a_row_failing_the_same_way_stop_the_batch() {
        let bench = bench("breaker-repeat");
        let id = bench
            .submit(json!({
                "foreach": {"items": ["ok1", "bad1", "bad2", "ok2"], "as": "pid"},
                "onItemFail": "next",
                "steps": [{"id": "check", "run": checker(&bench)}],
            }))
            .await
            .unwrap();
        let run = bench.settle(&id).await;
        let summary = run.summary(now_millis());
        assert_eq!(run.state, State::Failed, "{summary}");
        let statuses: Vec<Status> = run.items.iter().map(|item| item.status).collect();
        assert_eq!(
            statuses,
            vec![Status::Ok, Status::Failed, Status::Failed, Status::Pending],
            "{summary}"
        );
        assert_eq!(run.stop.as_ref().unwrap().kind, "breaker", "{summary}");
        assert!(summary.contains("same way"), "{summary}");
        let check = run.items[2].step("check").unwrap();
        assert!(
            check.tail.iter().any(|line| line.contains("checking bad2")),
            "a failure keeps its last lines: {:?}",
            check.tail
        );
        assert!(summary.contains("| checking bad2"), "{summary}");
        assert!(summary.contains("pipeline resume"), "{summary}");
    }

    #[tokio::test]
    async fn max_item_failures_stops_a_batch_whose_failures_differ() {
        let bench = bench("breaker-count");
        let id = bench
            .submit(json!({
                "foreach": {"items": ["bad1", "ok1", "bad2", "bad3"], "as": "pid"},
                "onItemFail": "next",
                "maxItemFailures": 2,
                "stopOnRepeatedFailure": false,
                "steps": [{"id": "check", "run": checker(&bench)}],
            }))
            .await
            .unwrap();
        let run = bench.settle(&id).await;
        let summary = run.summary(now_millis());
        let statuses: Vec<Status> = run.items.iter().map(|item| item.status).collect();
        assert_eq!(
            statuses,
            vec![Status::Failed, Status::Ok, Status::Failed, Status::Pending],
            "{summary}"
        );
        assert!(summary.contains("maxItemFailures 2"), "{summary}");
    }

    #[tokio::test]
    async fn a_batch_with_no_limit_runs_every_item() {
        let bench = bench("breaker-off");
        let id = bench
            .submit(json!({
                "foreach": {"items": ["bad1", "bad2", "bad3", "ok1"], "as": "pid"},
                "onItemFail": "next",
                "maxItemFailures": 0,
                "stopOnRepeatedFailure": false,
                "steps": [{"id": "check", "run": checker(&bench)}],
            }))
            .await
            .unwrap();
        let run = bench.settle(&id).await;
        assert_eq!(run.items[3].status, Status::Ok, "{}", run.summary(now_millis()));
    }

    #[tokio::test]
    async fn a_repair_runs_between_attempts_and_a_passing_retry_counts() {
        let bench = bench("repair");
        let id = bench
            .submit(json!({"steps": [{
                "id": "check",
                "run": bench.shell("if exist fixed.txt (echo fine) else (echo broken & exit 1)",
                             "if [ -f fixed.txt ]; then echo fine; else echo broken; exit 1; fi"),
                "repair": [{"id": "fix", "run": bench.shell("echo x> fixed.txt", "echo x > fixed.txt")}],
            }]}))
            .await
            .unwrap();
        let run = bench.settle(&id).await;
        assert_eq!(run.state, State::Done, "{}", run.summary(now_millis()));
        let check = run.items[0].step("check").unwrap();
        assert_eq!(check.attempts, 2);
        assert_eq!(check.line, "fine");
        assert_eq!(run.items[0].step("check.repair.fix").unwrap().status, Status::Ok);
    }

    #[tokio::test]
    async fn passing_trouble_named_by_retry_on_is_retried_not_failed() {
        let bench = bench("retry");
        let id = bench
            .submit(json!({"steps": [{
                "id": "flaky",
                "run": bench.shell(
                    "if exist once.txt (echo ok) else (echo x> once.txt & echo server overloaded & exit 1)",
                    "if [ -f once.txt ]; then echo ok; else echo x > once.txt; echo server overloaded; exit 1; fi"),
                "retryOn": ["/overload(ed)?/"],
                "retryDelaySeconds": 1,
            }]}))
            .await
            .unwrap();
        let run = bench.settle(&id).await;
        assert_eq!(run.state, State::Done, "{}", run.summary(now_millis()));
    }

    #[tokio::test]
    async fn a_failure_resumes_from_the_step_that_failed_and_done_steps_do_not_run_again() {
        let bench = bench("resume");
        let id = bench
            .submit(json!({"steps": [
                {"id": "count", "run": bench.shell("echo x>> count.txt", "echo x >> count.txt")},
                {"id": "need", "run": bench.shell("if exist ready.txt (echo ready) else (echo not ready & exit 1)",
                                            "if [ -f ready.txt ]; then echo ready; else echo not ready; exit 1; fi")},
            ]}))
            .await
            .unwrap();
        let run = bench.settle(&id).await;
        assert_eq!(run.state, State::Failed);
        assert_eq!(run.stop.as_ref().unwrap().step, "need");
        std::fs::write(bench.work.join("ready.txt"), "x").unwrap();
        let answer = bench.op("resume", &id, json!({})).await;
        assert!(answer.get("isError").is_none(), "{answer}");
        let run = bench.settle(&id).await;
        assert_eq!(run.state, State::Done, "{}", run.summary(now_millis()));
        let count = std::fs::read_to_string(bench.work.join("count.txt")).unwrap();
        assert_eq!(count.lines().count(), 1, "the done step ran again");
    }

    #[tokio::test]
    async fn a_cancel_stops_a_long_step_at_once() {
        let bench = bench("cancel");
        let id = bench
            .submit(json!({"steps": [
                {"id": "long", "run": bench.shell("ping -n 120 127.0.0.1 > nul", "sleep 120")},
                {"id": "after", "note": "never"},
            ]}))
            .await
            .unwrap();
        tokio::time::sleep(Duration::from_millis(800)).await;
        let started = std::time::Instant::now();
        let answer = bench.op("cancel", &id, json!({})).await;
        assert!(answer.get("isError").is_none(), "{answer}");
        let run = bench.settle(&id).await;
        assert_eq!(run.state, State::Cancelled);
        assert!(started.elapsed() < Duration::from_secs(10));
        assert!(run.items[0].step("after").is_none());
    }

    #[tokio::test]
    async fn a_step_timeout_ends_the_process_and_says_so_in_its_log() {
        let bench = bench("timeout");
        let id = bench
            .submit(json!({"steps": [{
                "id": "slow",
                "run": bench.shell("ping -n 120 127.0.0.1 > nul", "sleep 120"),
                "timeoutSeconds": 2,
            }]}))
            .await
            .unwrap();
        let started = std::time::Instant::now();
        let run = bench.settle(&id).await;
        assert!(started.elapsed() < Duration::from_secs(20));
        assert_eq!(run.state, State::Failed);
        let record = run.items[0].step("slow").unwrap();
        assert!(record.line.contains("timed out"), "{}", record.line);
        // The process's own timer ran, so the log was finished with its footer.
        let log = std::fs::read_to_string(record.log.as_ref().unwrap()).unwrap();
        assert!(log.contains("# "), "{log}");
    }

    #[tokio::test]
    async fn a_repair_runs_on_every_pass_not_only_the_first() {
        let bench = bench("repairs");
        let id = bench
            .submit(json!({"steps": [{
                "id": "check",
                "run": bench.shell(
                    "if exist fix2.txt (echo fine) else (echo broken & exit 1)",
                    "if [ -f fix2.txt ]; then echo fine; else echo broken; exit 1; fi"),
                "attempts": 3,
                // The first pass writes fix1, the second fix2: only a repair that runs twice passes.
                "repair": [{"id": "fix", "run": bench.shell(
                    "echo x>> fixes.txt & if exist fix1.txt (echo x> fix2.txt) else (echo x> fix1.txt)",
                    "echo x >> fixes.txt; if [ -f fix1.txt ]; then echo x > fix2.txt; else echo x > fix1.txt; fi")}],
            }]}))
            .await
            .unwrap();
        let run = bench.settle(&id).await;
        assert_eq!(run.state, State::Done, "{}", run.summary(now_millis()));
        assert_eq!(run.items[0].step("check").unwrap().attempts, 3);
        let fixes = std::fs::read_to_string(bench.work.join("fixes.txt")).unwrap();
        assert_eq!(fixes.lines().count(), 2, "the repair ran only once");
    }

    #[tokio::test]
    async fn the_owner_can_pause_between_steps_and_resume() {
        let bench = bench("pause");
        let id = bench
            .submit(json!({"steps": [{"id": "wait", "sleep": 2}, {"id": "after", "note": "went on"}]}))
            .await
            .unwrap();
        tokio::time::sleep(Duration::from_millis(300)).await;
        bench.op("pause", &id, json!({})).await;
        let run = bench.settle(&id).await;
        assert_eq!(run.state, State::Paused, "{}", run.summary(now_millis()));
        assert_eq!(run.stop.as_ref().unwrap().kind, "owner");
        bench.op("resume", &id, json!({})).await;
        let run = bench.settle(&id).await;
        assert_eq!(run.state, State::Done);
        assert_eq!(run.items[0].step("after").unwrap().line, "went on");
    }

    #[tokio::test]
    async fn problems_are_found_before_anything_runs() {
        let bench = bench("check");
        let error = bench
            .submit(json!({"steps": [
                {"id": "a", "note": "${pdi}"},
                {"id": "b", "run": ["py", "x.py"], "cwd": "C:/not/trusted/anywhere"},
                {"id": "c", "note": "${steps.nope.line}"},
            ]}))
            .await
            .unwrap_err();
        assert!(error.contains("Not submitted"), "{error}");
        assert!(error.contains("pdi"), "{error}");
        assert!(error.contains("names no step"), "{error}");
        assert!(bench.pipelines.all().is_empty());
    }

    #[tokio::test]
    async fn a_run_in_flight_at_a_restart_is_interrupted_and_waits_for_a_decision() {
        let bench = bench("restart");
        let id = bench
            .submit(
                json!({"steps": [{"id": "long", "run": bench.shell("ping -n 120 127.0.0.1 > nul", "sleep 120")}]}),
            )
            .await
            .unwrap();
        tokio::time::sleep(Duration::from_millis(800)).await;
        // What a restart finds on disk: the record as it was while the step ran.
        let directory = bench.pipelines.directory.clone().unwrap();
        let state = directory.parent().unwrap().to_path_buf();
        let reloaded = Arc::new(Pipelines::load(&directory, &state).unwrap());
        bench.op("cancel", &id, json!({})).await;
        let run = reloaded.get(&id).unwrap();
        assert_eq!(run.state, State::Interrupted);
        assert_eq!(run.items[0].step("long").unwrap().status, Status::Interrupted);
        let mut arguments = Map::new();
        arguments.insert("op".into(), json!("resume"));
        arguments.insert("id".into(), json!(id));
        let answer = Arc::clone(&reloaded).tool(&arguments, "test").await;
        assert!(text_of(&answer).contains("rerun: true"), "{answer}");
    }

    /// A game on the bench's router, and what the orchestrator sends it.
    fn game(bench: &Bench, id: &str) -> (Arc<crate::instance::Instance>, tokio::sync::mpsc::Receiver<Value>) {
        let (sender, outbound) = tokio::sync::mpsc::channel(32);
        let instance = Arc::new(crate::instance::Instance::new(
            crate::instance::InstanceInfo {
                id: id.into(),
                approval_id: id.into(),
                label: id.into(),
                side: crate::link::protocol::Side::Client,
                game_directory: None,
                mod_version: "test".into(),
                minecraft_version: "1.12.2".into(),
                endpoint_url: None,
                pid: None,
                started_at: None,
                via: None,
            },
            sender,
        ));
        bench._router.registry().insert(Arc::clone(&instance));
        (instance, outbound)
    }

    /// The next `activity` frame's task, passing over anything else sent.
    async fn next_task(outbound: &mut tokio::sync::mpsc::Receiver<Value>) -> Value {
        loop {
            let frame = tokio::time::timeout(Duration::from_secs(30), outbound.recv())
                .await
                .expect("an activity frame in time")
                .expect("the link is open");
            if frame["type"] == "activity" {
                return frame["task"].clone();
            }
        }
    }

    #[tokio::test]
    async fn a_pipeline_that_ended_with_failed_items_leaves_the_game_line_by_itself() {
        // #274: 'pa0vy' failed with items blocked, was archived, and stayed on the game's line for days.
        let bench = bench("banner-failed");
        let (_alpha, mut outbound) = game(&bench, "alpha");
        tokio::spawn(Arc::clone(&bench._router).watch_tasks());
        let mut step = bench
            .shell("if \"%1\"==\"bad\" exit /b 1", "[ \"$1\" != bad ]")
            .as_array()
            .unwrap()
            .clone();
        step.push(json!("${pid}"));
        let id = bench
            .submit(json!({
                "label": "clear shells",
                "instance": "alpha",
                "foreach": {"items": ["a", "bad", "c"], "as": "pid"},
                "onItemFail": "next",
                "steps": [{"id": "run", "run": step}],
            }))
            .await
            .unwrap();
        assert_eq!(bench.settle(&id).await.state, State::Failed);

        // Whatever was shown while it ran, the last word is that nothing is running.
        let mut shown = Vec::new();
        loop {
            let task = next_task(&mut outbound).await;
            if task.is_null() {
                break;
            }
            shown.push(task);
        }
        assert!(
            shown
                .iter()
                .any(|task| task["caller"] == format!("pipeline-{id}")),
            "{shown:?}"
        );

        // A game that connects afterwards is not told of it either, archived or not.
        let (_beta, mut fresh) = game(&bench, "alpha");
        for archived in [false, true] {
            bench.pipelines.set_archived(&id, archived).unwrap();
            bench
                ._router
                .handle_upstream(crate::instance::UpstreamEvent::Connected {
                    instance: "alpha".into(),
                })
                .await;
            while let Ok(frame) = fresh.try_recv() {
                assert!(frame["type"] != "activity" || frame["task"].is_null(), "{frame}");
            }
        }
    }

    #[tokio::test]
    async fn an_ended_pipeline_hides_neither_a_running_one_nor_behind_an_agents_leftovers() {
        let bench = bench("banner-order");
        let (_alpha, mut outbound) = game(&bench, "alpha");
        let tasks = bench._router.tasks();
        tasks
            .create(
                "Abandoned",
                &["left doing".to_string()],
                &["alpha".to_string()],
                Authority::Model,
            )
            .unwrap();
        tokio::time::sleep(Duration::from_millis(5)).await;
        let mut spec = bench.long();
        spec["instance"] = json!("alpha");
        spec["label"] = json!("running");
        let running = bench.submit(spec.clone()).await.unwrap();
        bench.until(&running, State::Running).await;
        spec["label"] = json!("over");
        let over = bench.submit(spec).await.unwrap();
        bench.until(&over, State::Running).await;
        bench.op("cancel", &over, json!({})).await;
        bench.until(&over, State::Cancelled).await;

        // The ended one changed last; the running one behind it is what the game shows.
        bench._router.announce_tasks().await;
        let task = next_task(&mut outbound).await;
        assert!(task["list"].as_str().unwrap().ends_with(": running"), "{task}");
        assert_eq!(task["caller"], format!("pipeline-{running}"));

        // With both over, the line clears rather than reviving the agent's old list (#63).
        bench.op("cancel", &running, json!({})).await;
        bench.until(&running, State::Cancelled).await;
        bench._router.announce_tasks().await;
        assert!(next_task(&mut outbound).await.is_null());
    }

    impl Bench {
        /// A pipeline that holds its slot until cancelled.
        fn long(&self) -> Value {
            json!({"steps": [{"id": "long", "run": self.shell("ping -n 120 127.0.0.1 > nul", "sleep 120")}]})
        }

        async fn until(&self, id: &str, state: State) -> Run {
            let deadline = std::time::Instant::now() + Duration::from_secs(30);
            loop {
                let run = self.pipelines.get(id).unwrap();
                if run.state == state {
                    return run;
                }
                assert!(
                    std::time::Instant::now() < deadline,
                    "{id} never became {}: {}",
                    state.name(),
                    run.summary(now_millis())
                );
                tokio::time::sleep(Duration::from_millis(50)).await;
            }
        }

        fn one_at_a_time(&self) {
            self.pipelines
                .set_limits(Some(1), Some(None), Authority::Human)
                .unwrap();
        }
    }

    #[tokio::test]
    async fn a_high_priority_pipeline_takes_the_next_free_slot_before_earlier_normal_ones() {
        let bench = bench("priority");
        bench.one_at_a_time();
        let holder = bench.submit(bench.long()).await.unwrap();
        bench.until(&holder, State::Running).await;
        let normal = bench
            .submit(json!({"steps": [{"id": "n", "note": "normal"}]}))
            .await
            .unwrap();
        let high = bench
            .submit(json!({"priority": "high", "steps": [{"id": "h", "note": "high"}]}))
            .await
            .unwrap();
        assert_eq!(bench.pipelines.get(&normal).unwrap().state, State::Queued);
        assert_eq!(bench.pipelines.queue_position(&high), Some(1));
        assert_eq!(bench.pipelines.queue_position(&normal), Some(2));
        let listed = bench.op("list", "", json!({})).await;
        assert_eq!(listed["structuredContent"]["slots"], "running 1 of 1", "{listed}");
        // The running one is never stopped for the high one: it waits for the slot.
        assert_eq!(bench.pipelines.get(&holder).unwrap().state, State::Running);
        bench.op("cancel", &holder, json!({})).await;
        let high = bench.settle(&high).await;
        let normal = bench.settle(&normal).await;
        assert_eq!(high.state, State::Done);
        assert_eq!(normal.state, State::Done);
        assert!(high.ended_ms.unwrap() <= normal.started_ms.unwrap());
    }

    #[tokio::test]
    async fn a_pipeline_cancelled_while_queued_never_runs_and_frees_its_place() {
        let bench = bench("cancel-queued");
        bench.one_at_a_time();
        let holder = bench.submit(bench.long()).await.unwrap();
        bench.until(&holder, State::Running).await;
        let waiting = bench
            .submit(json!({"steps": [{"id": "never", "note": "ran"}]}))
            .await
            .unwrap();
        let answer = bench.op("cancel", &waiting, json!({})).await;
        assert!(answer.get("isError").is_none(), "{answer}");
        let run = bench.settle(&waiting).await;
        assert_eq!(run.state, State::Cancelled);
        assert!(run.started_ms.is_none());
        assert!(run.items[0].step("never").is_none());
        assert!(run.stop.as_ref().unwrap().message.contains("while it was queued"));
        assert_eq!(bench.pipelines.queue_position(&waiting), None);
        assert_eq!(bench.pipelines.slots()["queued"], 0);
        bench.op("cancel", &holder, json!({})).await;
        bench.settle(&holder).await;
        assert_eq!(bench.pipelines.slots()["running"], 0);
    }

    #[tokio::test]
    async fn raising_the_cap_starts_a_queued_pipeline_at_once_and_lowering_it_stops_none() {
        let bench = bench("raise");
        bench.one_at_a_time();
        let first = bench.submit(bench.long()).await.unwrap();
        bench.until(&first, State::Running).await;
        let second = bench.submit(bench.long()).await.unwrap();
        tokio::time::sleep(Duration::from_millis(300)).await;
        assert_eq!(bench.pipelines.get(&second).unwrap().state, State::Queued);
        bench
            .pipelines
            .set_limits(Some(2), None, Authority::Human)
            .unwrap();
        bench.until(&second, State::Running).await;
        bench.one_at_a_time();
        tokio::time::sleep(Duration::from_millis(300)).await;
        assert_eq!(bench.pipelines.get(&first).unwrap().state, State::Running);
        assert_eq!(bench.pipelines.get(&second).unwrap().state, State::Running);
        assert_eq!(bench.pipelines.slots()["line"], "running 2 of 1");
        bench.op("cancel", &first, json!({})).await;
        bench.op("cancel", &second, json!({})).await;
        bench.settle(&first).await;
        bench.settle(&second).await;
    }

    #[tokio::test]
    async fn a_resumed_pipeline_queues_again_with_its_priority_and_can_be_reprioritized() {
        let bench = bench("resume-queue");
        let failing = bench
            .submit(json!({"priority": "low", "steps": [
                {"id": "fails", "run": bench.shell("exit /b 1", "exit 1")},
            ]}))
            .await
            .unwrap();
        assert_eq!(bench.settle(&failing).await.state, State::Failed);
        bench.one_at_a_time();
        let holder = bench.submit(bench.long()).await.unwrap();
        bench.until(&holder, State::Running).await;
        bench.op("resume", &failing, json!({})).await;
        let run = bench.pipelines.get(&failing).unwrap();
        assert_eq!(run.state, State::Queued);
        assert_eq!(run.priority, Priority::Low);
        assert!(run.summary(now_millis()).contains("QUEUED, low priority"));
        let normal = bench
            .submit(json!({"steps": [{"id": "n", "note": "normal"}]}))
            .await
            .unwrap();
        assert_eq!(bench.pipelines.queue_position(&normal), Some(1));
        let answer = bench
            .op("reprioritize", &failing, json!({"priority": "high"}))
            .await;
        assert_eq!(answer["structuredContent"]["queuePosition"], 1, "{answer}");
        assert_eq!(bench.pipelines.get(&failing).unwrap().priority, Priority::High);
        let refused = bench
            .op("reprioritize", &failing, json!({"priority": "soon"}))
            .await;
        assert_eq!(refused["isError"], true);
        bench.op("cancel", &failing, json!({})).await;
        bench.op("cancel", &normal, json!({})).await;
        bench.op("cancel", &holder, json!({})).await;
        bench.settle(&holder).await;
    }

    #[tokio::test]
    async fn the_low_cap_keeps_a_second_low_pipeline_waiting_while_a_normal_one_starts() {
        let bench = bench("low-cap");
        bench
            .pipelines
            .set_limits(Some(4), Some(Some(1)), Authority::Human)
            .unwrap();
        let sweep = bench
            .submit({
                let mut spec = bench.long();
                spec["priority"] = json!("low");
                spec
            })
            .await
            .unwrap();
        bench.until(&sweep, State::Running).await;
        let mut arguments = Map::new();
        arguments.insert("op".into(), json!("submit"));
        arguments.insert("priority".into(), json!("low"));
        let mut spec = bench.long();
        spec["cwd"] = json!(bench.work.display().to_string());
        arguments.insert("spec".into(), spec);
        let answer = Arc::clone(&bench.pipelines).tool(&arguments, "test").await;
        let second = answer["structuredContent"]["id"].as_str().unwrap().to_string();
        let build = bench
            .submit(json!({"steps": [{"id": "n", "note": "build"}]}))
            .await
            .unwrap();
        assert_eq!(bench.settle(&build).await.state, State::Done);
        assert_eq!(bench.pipelines.get(&second).unwrap().state, State::Queued);
        assert_eq!(bench.pipelines.slots()["line"], "running 1 of 4 (low: 1 of 1)");
        bench.op("cancel", &second, json!({})).await;
        bench.op("cancel", &sweep, json!({})).await;
        bench.settle(&sweep).await;
    }

    #[tokio::test]
    async fn an_agent_cannot_change_how_many_pipelines_run() {
        let bench = bench("settings-human");
        assert!(
            bench
                .pipelines
                .set_limits(Some(9), None, Authority::Model)
                .is_err()
        );
        assert_eq!(bench.pipelines.limits(), Limits::default());
        let answer = bench.op("config", "", json!({"maxRunning": 9})).await;
        assert_eq!(answer["isError"], true);
        // A person's change is saved where `pipeline config` and a restart read it.
        bench
            .pipelines
            .set_limits(Some(6), None, Authority::Human)
            .unwrap();
        let state = bench.pipelines.state_directory.clone().unwrap();
        assert_eq!(Limits::load(&state).max_running, 6);
    }
}
