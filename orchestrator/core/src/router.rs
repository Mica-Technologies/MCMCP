//! The MCP surface presented to a client, and the routing behind it.
//!
//! # Errors here are tool errors, not protocol errors
//!
//! MCMCP's own rule, and it applies unchanged across the proxy: a JSON-RPC error is handled by the
//! client's plumbing and frequently never reaches the model, which then retries the identical call
//! forever. "That instance is no longer running", "you have two games open and did not say which",
//! and "that tool only exists on alpha" are all things a model must *read* and react to, so they
//! come back as successful responses carrying `isError: true`.
//!
//! Protocol errors are reserved for what they are for: a malformed or unroutable request.
//!
//! # Every result says which instance produced it
//!
//! Sticky focus has one dangerous failure: a human changes focus in the app, the model does not
//! know, and its next `client_move` drives the wrong game. Silently. So every routed result carries
//! the instance it acted on — in `_meta`, in a short prefix on the first text block, and in
//! `structuredContent` where that is safe. The model's own transcript then reminds it continuously
//! which game it is in, and a human focus change is visible on the very next call.

use serde_json::{Map, Value, json};
use std::collections::{BTreeMap, BTreeSet, HashMap};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::SystemTime;
use tracing::{debug, warn};

use crate::activity::{Activity, CallId, Outcome};
use crate::caller::Caller;
use crate::catalogue::{self, ALL_INSTANCES, Aggregate, Contribution, INSTANCE_ARGUMENT};
use crate::events::{Actor, Event, EventKind, EventLog, Level};
use crate::instance::{self, Catalogue, Instance, InstanceInfo, UpstreamEvent};
use crate::jsonrpc;
use crate::orchestrator_tools;
use crate::pipeline::record::State;
use crate::policy::{Decision, Policy};
use crate::registry::{FocusResolution, Registry};
use crate::store::ApprovalStore;
use crate::tasks::{Status, TaskList, TaskStore, TaskUpdate};

/// Protocol versions this orchestrator will negotiate with its client.
pub const SUPPORTED_PROTOCOL_VERSIONS: &[&str] = &["2025-06-18", "2025-03-26", "2024-11-05"];
pub const LATEST_PROTOCOL_VERSION: &str = "2025-06-18";

/// Tools the orchestrator answers itself, rather than routing to a game.
///
/// Defined in [`crate::orchestrator_tools`], which also documents what is deliberately *not* here:
/// approving a pairing, revoking one, and changing gating policy are human-only, because a model
/// that can approve an instance can widen its own reach.
pub use crate::orchestrator_tools::NAMES as ORCHESTRATOR_TOOLS;

/// How many notifications may queue for a client that has stopped reading.
///
/// Bounded on purpose. An MCP client that subscribes to a fast-changing resource and then stops
/// reading would otherwise grow a queue inside this process without limit. Dropping the oldest
/// keeps the newest world state, which is what a client catching up actually wants.
const DOWNSTREAM_CAPACITY: usize = 512;

/// The game tool the event relay long-polls.
pub const EVENTS_WAIT_TOOL: &str = "game_events_wait";

/// The `_meta` key the event relay sets on its own long polls.
///
/// A relay holds one `game_events_wait` open per game, all day. Recorded like a model's calls, each
/// minute's poll was a line in the event log, a row in the activity view and, read back by the flight
/// recorder, a session that never ended. Honoured on that one read-only tool only, so setting it can
/// hide nothing that changes a game.
pub const QUIET_META_KEY: &str = "mcmcp/quiet";

pub struct Router {
    registry: Arc<Registry>,
    store: Arc<Mutex<ApprovalStore>>,
    /// Notifications on their way to whichever MCP clients are attached.
    ///
    /// A broadcast rather than a single channel because there can legitimately be more than one:
    /// the desktop app serves a socket that any number of shims can attach to, and a resource
    /// update belongs to all of them. A lagging receiver drops the oldest messages rather than
    /// stalling the sender, which is the right trade — a client too slow to keep up with
    /// notifications must not be able to wedge a tool call.
    downstream: tokio::sync::broadcast::Sender<Value>,
    /// The last aggregate built while something was connected.
    ///
    /// Served when nothing is. Without it, relaunching a game client would empty and refill the
    /// tool surface every time — constant in a mod-development loop — and a client connecting before
    /// any game is up would see nothing but the roster tool and plan around having no others.
    cached: Mutex<Option<Aggregate>>,
    /// Client request id to the instance and instance-side id handling it, for cancellation, and
    /// the call's entry in [`Activity`] so a cancellation is shown as one.
    inflight: Mutex<HashMap<String, InFlight>>,
    /// The other direction: an id this orchestrator gave the client, to the instance waiting on it
    /// and the id that instance used.
    ///
    /// Two hops, two namespaces. The instance numbered its request without knowing anything about
    /// the client, and the client must not be handed an id another instance is also using.
    awaiting_client: Mutex<HashMap<String, (String, Value)>>,
    next_client_request: AtomicU64,
    /// Sequence for the progress tokens minted for calls that arrived without one.
    next_progress_token: AtomicU64,
    /// What the attached client said it could do at `initialize`.
    ///
    /// Consulted before forwarding a sampling or elicitation request, so a client that never
    /// declared the capability is told plainly rather than sent something it will not answer.
    client_capabilities: Mutex<Value>,
    protocol_version: Mutex<String>,
    initialized: AtomicBool,
    events: EventLog,
    policy: Arc<Mutex<Policy>>,
    /// Where an `Ask` decision goes to be answered.
    ///
    /// `None` in a headless process, and `Ask` then denies. There is nothing on screen to ask, and
    /// allowing what somebody explicitly asked to be prompted about fails in the direction that
    /// loses work. This is the same channel-shaped seam the approval flow uses, for the same
    /// reason: the GUI answers it without being a special case inside this code.
    gate: Mutex<Option<tokio::sync::mpsc::Sender<GateRequest>>>,
    /// Every endpoint's last ready catalogue, kept after the endpoint goes away.
    ///
    /// A singleplayer game is two endpoints, and the server one comes and goes with the world: open a
    /// world and ~20 `server_*` tools arrive, leave it and they are withdrawn. Every one of those was
    /// a `list_changed`, which re-bills the whole catalogue into the client's prompt, and an agent
    /// creating a world per test scenario paid it twice per scenario. So an endpoint that has gone
    /// keeps contributing its tools while another endpoint of the same game is still connected; a
    /// call to one of them is answered with why it cannot run instead.
    retained: Mutex<BTreeMap<String, Retained>>,
    /// The process each endpoint was when a routed call last reached it.
    ///
    /// A relaunch from the same directory keeps the instance id, so without this a model carries on
    /// against a fresh JVM — different world, nothing it set up — with every result still naming the
    /// same instance.
    last_process: Mutex<HashMap<String, ProcessIdentity>>,
    /// Per game: the session this orchestrator last saw, for reporting how it ended.
    sessions: Mutex<HashMap<String, GameSession>>,
    /// Calls in flight with their progress, recent calls, and each game's log messages.
    activity: Arc<Activity>,
    /// Agents' task lists. See [`crate::tasks`].
    tasks: Arc<TaskStore>,
    /// The last `activity` frame sent to each endpoint, so an unchanged one is not sent again.
    announced: Mutex<HashMap<String, Value>>,
    /// Where screenshot thumbnails go, for the flight recorder; `None` keeps none.
    thumbnails: Option<std::path::PathBuf>,
    next_thumbnail: AtomicU64,
    /// Build recipes running unattended (#243). See [`crate::pipeline`].
    pipelines: Arc<crate::pipeline::Pipelines>,
}

/// A routed call in flight: the instance handling it, the id that instance knows it by, and its
/// entry in [`Activity`].
type InFlight = (Arc<Instance>, String, CallId);

/// A game process as the link describes it: pid and start time.
type ProcessIdentity = (Option<i64>, Option<String>);

/// An endpoint's catalogue as it was when it was last ready.
#[derive(Clone)]
struct Retained {
    game: String,
    label: String,
    catalogue: Arc<Catalogue>,
    /// The departed endpoint's `via`, so its absence can be explained the right way.
    via: Option<String>,
}

/// One run of one game, as far as this orchestrator saw it.
struct GameSession {
    info: InstanceInfo,
    endpoints: BTreeSet<String>,
    connected_at: SystemTime,
    ended_at: Option<SystemTime>,
}

impl GameSession {
    /// The earliest a file from this session can be dated.
    ///
    /// A few seconds before the link came up rather than exactly then: Windows stamps file times from
    /// a clock that ticks coarsely, so a report written just after connecting can carry an earlier
    /// time. Nothing from a previous run can land in that window — a JVM takes far longer than that
    /// to start and link.
    fn since(&self) -> SystemTime {
        self.connected_at - std::time::Duration::from_secs(5)
    }
}

/// A call waiting on a human.
#[derive(Debug)]
pub struct GateRequest {
    pub instance: String,
    pub tool: String,
    pub arguments: Value,
    pub reason: String,
    pub respond: tokio::sync::oneshot::Sender<bool>,
}

impl Router {
    pub fn new(registry: Arc<Registry>, store: Arc<Mutex<ApprovalStore>>) -> Self {
        let (downstream, _) = tokio::sync::broadcast::channel(DOWNSTREAM_CAPACITY);
        Self {
            registry,
            store,
            downstream,
            cached: Mutex::new(None),
            inflight: Mutex::new(HashMap::new()),
            awaiting_client: Mutex::new(HashMap::new()),
            next_client_request: AtomicU64::new(1),
            next_progress_token: AtomicU64::new(1),
            client_capabilities: Mutex::new(json!({})),
            protocol_version: Mutex::new(LATEST_PROTOCOL_VERSION.to_string()),
            initialized: AtomicBool::new(false),
            events: EventLog::in_memory(),
            policy: Arc::new(Mutex::new(Policy::default())),
            gate: Mutex::new(None),
            retained: Mutex::new(BTreeMap::new()),
            last_process: Mutex::new(HashMap::new()),
            sessions: Mutex::new(HashMap::new()),
            activity: Arc::new(Activity::new()),
            tasks: Arc::new(TaskStore::in_memory()),
            announced: Mutex::new(HashMap::new()),
            thumbnails: None,
            next_thumbnail: AtomicU64::new(1),
            pipelines: Arc::new(crate::pipeline::Pipelines::in_memory()),
        }
    }

    /// Keeps pipelines in this store, on disk. Attach it once the router is in its `Arc`
    /// ([`Router::attach_pipelines`]): a pipeline's steps go through the router.
    pub fn with_pipelines(mut self, pipelines: Arc<crate::pipeline::Pipelines>) -> Self {
        self.pipelines = pipelines;
        self
    }

    /// Lets the pipelines reach this router. Called once, after it is shared.
    pub fn attach_pipelines(self: &Arc<Self>) {
        self.pipelines.attach(Arc::downgrade(self));
    }

    pub fn pipelines(&self) -> Arc<crate::pipeline::Pipelines> {
        Arc::clone(&self.pipelines)
    }

    /// Keeps a thumbnail of every screenshot a routed call takes, in `directory`.
    pub fn with_thumbnails(mut self, directory: std::path::PathBuf) -> Self {
        self.thumbnails = Some(directory);
        self
    }

    /// Keeps task lists in this store, on disk, instead of a throwaway in-memory one.
    pub fn with_tasks(mut self, tasks: Arc<TaskStore>) -> Self {
        self.tasks = tasks;
        self
    }

    pub fn tasks(&self) -> Arc<TaskStore> {
        Arc::clone(&self.tasks)
    }

    pub fn registry(&self) -> Arc<Registry> {
        Arc::clone(&self.registry)
    }

    /// Tells every game its current task whenever a list or a pipeline changes, for as long as the
    /// stores live. A pipeline's too, because its list says nothing when it ends: the items it never
    /// reached stay as they were (#274).
    ///
    /// Spawned once by whatever runs the router. A watch keeps only the latest change, so a burst of
    /// updates is announced once.
    pub async fn watch_tasks(self: Arc<Self>) {
        let mut lists = self.tasks.subscribe();
        let mut pipelines = self.pipelines.subscribe();
        loop {
            let changed = tokio::select! {
                changed = lists.changed() => changed,
                changed = pipelines.changed() => changed,
            };
            if changed.is_err() {
                return;
            }
            self.announce_tasks().await;
        }
    }

    /// Sends each connected endpoint the task it should show, where that changed.
    pub async fn announce_tasks(&self) {
        for instance in self.registry.all() {
            self.announce_task(&instance).await;
        }
    }

    async fn announce_task(&self, instance: &Arc<Instance>) {
        let info = instance.info();
        let frame = crate::link::protocol::activity(self.task_for(&info).as_ref());
        {
            let mut announced = self.announced.lock().expect("announced lock");
            // A game that was never sent a task shows none, so clearing it would be a wasted frame.
            let unchanged = match announced.get(&info.id) {
                Some(previous) => previous == &frame,
                None => frame["task"].is_null(),
            };
            if unchanged {
                return;
            }
            announced.insert(info.id.clone(), frame.clone());
        }
        instance.notify_raw(frame).await;
    }

    /// The task a game should show: from the most recently changed open list that names this
    /// endpoint or the other half of its game, if that list has anything left to do.
    ///
    /// A list mirroring a pipeline counts only while the pipeline is running or paused. One that ended
    /// leaves failed and never-reached items unsettled, and nobody goes back to settle them: five days
    /// after a pipeline failed, the game's line still said it was 17 of 29 done (#274).
    fn task_for(&self, info: &InstanceInfo) -> Option<crate::link::protocol::ActivityTask> {
        let belongs = |named: &str| {
            named == info.id
                || named.split(instance::ENDPOINT_SEPARATOR).next() == Some(info.approval_id.as_str())
        };
        // Only the newest list counts. Falling through to an older one when the newest is finished
        // put an abandoned list's leftover task on the game's line, and a leftover 'doing' kept the
        // line up for good (#63).
        //
        // A pipeline that is over is not a list anyone keeps, so it is passed over. Behind it, though,
        // only another live pipeline is shown: an agent's older list may be one of those leftovers.
        let mut passed_over = false;
        let (list, caller) = self
            .tasks
            .all(false)
            .into_iter()
            .filter(|list| list.instances.iter().any(|named| belongs(named)))
            .find_map(|list| match self.pipelines.mirrored_by(&list.id) {
                None => Some((!passed_over).then_some((list, None))),
                Some((id, State::Running | State::Paused)) => {
                    Some(Some((list, Some(crate::pipeline::runner::caller_id(&id)))))
                }
                Some(_) => {
                    passed_over = true;
                    None
                }
            })
            .flatten()?;
        let current = list.current()?;
        Some(crate::link::protocol::ActivityTask {
            list: list.title.clone(),
            progress: list.progress(),
            title: current.title.clone(),
            status: current.status.name().to_string(),
            caller,
        })
    }

    /// Records to this log instead of the throwaway in-memory one.
    pub fn with_events(mut self, events: EventLog) -> Self {
        self.events = events;
        self
    }

    pub fn with_policy(mut self, policy: Arc<Mutex<Policy>>) -> Self {
        self.policy = policy;
        self
    }

    /// Routes `Ask` decisions to whoever can put them on a screen.
    pub fn set_gate(&self, gate: tokio::sync::mpsc::Sender<GateRequest>) {
        *self.gate.lock().expect("gate lock") = Some(gate);
    }

    pub fn events(&self) -> &EventLog {
        &self.events
    }

    pub fn policy(&self) -> Arc<Mutex<Policy>> {
        Arc::clone(&self.policy)
    }

    /// What every game is doing right now. See [`crate::activity`].
    pub fn activity(&self) -> Arc<Activity> {
        Arc::clone(&self.activity)
    }

    /// Seeds the cached catalogue from disk, so a client connecting before any game is up still
    /// sees a real tool surface.
    pub fn restore_cache(&self, aggregate: Aggregate) {
        *self.cached.lock().expect("cache lock") = Some(aggregate);
    }

    /// A receiver for notifications bound for MCP clients.
    ///
    /// Each attached client gets its own. Dropping it simply stops delivery to that one.
    pub fn subscribe_downstream(&self) -> tokio::sync::broadcast::Receiver<Value> {
        self.downstream.subscribe()
    }

    /// Sends a notification to every attached client.
    ///
    /// A send with nobody attached is not an error: the orchestrator runs perfectly well with no
    /// MCP client connected, quietly accumulating instances until one arrives.
    fn notify_downstream(&self, message: Value) {
        let _ = self.downstream.send(message);
    }

    /// [`Router::notify_downstream`], for the orchestrator's own parts (pipelines) to tell clients.
    pub fn notify_clients(&self, message: Value) {
        self.notify_downstream(message);
    }

    /// The tool surface as a client sees it now.
    pub async fn tool_catalogue(&self) -> Aggregate {
        self.current_aggregate().await
    }

    /// The tool a mistyped name most likely meant, from what is connected or cached.
    pub fn closest_tool(&self, name: &str) -> Option<String> {
        let names: Vec<String> = self
            .tool_definitions()
            .iter()
            .filter_map(|tool| tool.get("name")?.as_str().map(str::to_string))
            .collect();
        closest_name(name, &names).map(str::to_string)
    }

    fn tool_definitions(&self) -> Vec<Value> {
        let mut tools: Vec<Value> = self
            .registry
            .all()
            .iter()
            .flat_map(|instance| instance.catalogue().tools.clone())
            .collect();
        if let Some(cached) = self.cached_aggregate() {
            tools.extend(cached.tools);
        }
        tools
    }

    fn tool_definition(&self, name: &str) -> Option<Value> {
        self.tool_definitions()
            .into_iter()
            .find(|tool| tool.get("name").and_then(Value::as_str) == Some(name))
    }

    /// Whether a tool declares an argument, by its definition in any game.
    pub fn tool_takes(&self, tool: &str, argument: &str) -> bool {
        self.tool_definition(tool)
            .and_then(|definition| {
                definition
                    .pointer("/inputSchema/properties")
                    .and_then(Value::as_object)
                    .map(|properties| properties.contains_key(argument))
            })
            .unwrap_or(false)
    }

    /// Whether a tool is annotated read-only, so running it again changes nothing.
    pub fn tool_is_read_only(&self, tool: &str) -> bool {
        self.tool_definition(tool)
            .and_then(|definition| {
                definition
                    .pointer("/annotations/readOnlyHint")
                    .and_then(Value::as_bool)
            })
            .unwrap_or(false)
    }

    /// Why the gating policy would stop a call to `tool` on `instance` before it ran, if it would:
    /// a pipeline cannot answer a prompt half way through the night, so it is refused at submit.
    pub fn would_gate(&self, tool: &str, instance: Option<&str>) -> Option<String> {
        let requested = instance.map(|instance| self.canonical_instance(instance));
        let FocusResolution::Resolved(id) = self.registry.resolve(requested.as_deref()) else {
            return None;
        };
        let instance = self.registry.get(&id)?;
        let definition = instance
            .catalogue()
            .tools
            .iter()
            .find(|candidate| candidate.get("name").and_then(Value::as_str) == Some(tool))
            .cloned()?;
        let decision = self.policy.lock().expect("policy lock").evaluate(
            &instance.id(),
            &instance.info().approval_id,
            &definition,
            requested.is_some(),
        );
        match decision {
            Decision::Allow => None,
            Decision::Deny { reason } => Some(format!(
                "the orchestrator's policy refuses {tool} on {id}: {reason}"
            )),
            Decision::Ask { reason } => Some(format!(
                "the orchestrator's policy asks a person before {tool} on {id} ({reason}), and a pipeline \
                 cannot wait on a prompt. Ask the person to allow it for this instance, or run that step yourself."
            )),
        }
    }

    pub fn cached_aggregate(&self) -> Option<Aggregate> {
        self.cached.lock().expect("cache lock").clone()
    }

    // ------------------------------------------------------------------
    // Dispatch
    // ------------------------------------------------------------------

    /// Handles one message from the client. Returns a response, or nothing for a notification.
    pub async fn handle(&self, message: Value) -> Option<Value> {
        self.handle_from(None, message).await
    }

    /// [`Router::handle`] for a message from a known connection, whose calls then name it to the
    /// game in `_meta` (see [`crate::caller`]).
    pub async fn handle_from(&self, caller: Option<&Caller>, message: Value) -> Option<Value> {
        let id = jsonrpc::id_of(&message);
        let Some(method) = jsonrpc::method_of(&message).map(str::to_string) else {
            // A response to something an *instance* asked, travelling back the other way.
            self.route_client_response(message).await;
            return None;
        };
        let params = message.get("params").cloned();

        if jsonrpc::is_notification(&message) {
            self.handle_notification(&method, params).await;
            return None;
        }

        let id = id?;
        let result = match method.as_str() {
            "initialize" => Ok(self.handle_initialize(params)),
            "ping" => Ok(json!({})),
            "tools/list" => Ok(self.handle_tools_list().await),
            "tools/call" => self.handle_tools_call(&id, params, caller).await,
            "resources/list" => Ok(self.handle_resources_list().await),
            "resources/templates/list" => Ok(self.handle_templates_list().await),
            "resources/read" => self.handle_resources_read(params).await,
            "resources/subscribe" => {
                self.handle_resource_subscription("resources/subscribe", params)
                    .await
            }
            "resources/unsubscribe" => {
                self.handle_resource_subscription("resources/unsubscribe", params)
                    .await
            }
            "prompts/list" => Ok(self.handle_prompts_list().await),
            "prompts/get" => self.handle_prompts_get(params).await,
            // Accepted and ignored: the orchestrator has no logging of its own to level, and
            // refusing would fail a client that sets it as a matter of course during startup.
            "logging/setLevel" => Ok(json!({})),
            "completion/complete" => Ok(json!({"completion": {"values": [], "hasMore": false}})),
            other => {
                return Some(jsonrpc::error(
                    Some(id),
                    jsonrpc::METHOD_NOT_FOUND,
                    &format!("unknown method: {other}"),
                ));
            }
        };

        match result {
            Ok(value) => Some(jsonrpc::result(id, value)),
            Err(error) => Some(jsonrpc::error(
                Some(id),
                jsonrpc::INTERNAL_ERROR,
                &error.to_string(),
            )),
        }
    }

    async fn handle_notification(&self, method: &str, params: Option<Value>) {
        match method {
            "notifications/initialized" => {
                self.initialized.store(true, Ordering::SeqCst);
            }
            "notifications/cancelled" => {
                let Some(request_id) = params
                    .as_ref()
                    .and_then(|params| params.get("requestId"))
                    .map(id_key)
                else {
                    return;
                };
                let reason = params
                    .as_ref()
                    .and_then(|params| params.get("reason"))
                    .and_then(Value::as_str)
                    .unwrap_or("the client cancelled this request")
                    .to_string();

                let target = self
                    .inflight
                    .lock()
                    .expect("inflight lock")
                    .get(&request_id)
                    .cloned();
                match target {
                    Some((instance, instance_request_id, call)) => {
                        // Finished here rather than when the answer comes back, which it may never:
                        // the later finish, with whatever the game said, is then ignored.
                        self.activity.finish(call, Outcome::Cancelled, Some(&reason));
                        // Translated, not forwarded: the instance only recognises the id we minted.
                        instance.cancel(&instance_request_id, &reason).await;
                        debug!(%request_id, "forwarded a cancellation");
                    }
                    None => debug!(%request_id, "cancellation for a request that already finished"),
                }
            }
            other => debug!(method = %other, "ignored a client notification"),
        }
    }

    fn handle_initialize(&self, params: Option<Value>) -> Value {
        let requested = params
            .as_ref()
            .and_then(|params| params.get("protocolVersion"))
            .and_then(Value::as_str)
            .unwrap_or(LATEST_PROTOCOL_VERSION);

        // Echo a version we both speak, falling back to our latest. Answering with something the
        // client did not offer is how a handshake fails in a way neither side can explain.
        let negotiated = if SUPPORTED_PROTOCOL_VERSIONS.contains(&requested) {
            requested.to_string()
        } else {
            LATEST_PROTOCOL_VERSION.to_string()
        };
        *self.protocol_version.lock().expect("protocol lock") = negotiated.clone();
        *self.client_capabilities.lock().expect("capabilities lock") = params
            .as_ref()
            .and_then(|params| params.get("capabilities"))
            .cloned()
            .unwrap_or_else(|| json!({}));

        json!({
            "protocolVersion": negotiated,
            "capabilities": {
                "tools": { "listChanged": true },
                "resources": { "subscribe": true, "listChanged": true },
                "prompts": { "listChanged": true },
                "logging": {},
            },
            "serverInfo": {
                "name": "mcmcp-orchestrator",
                "title": "MCMCP Orchestrator",
                "version": crate::VERSION,
            },
            "instructions": self.instructions(),
        })
    }

    fn instructions(&self) -> String {
        let mut text = String::from(
            "You are connected to several running Minecraft games through one MCMCP orchestrator.\n\n\
             Every tool here takes an optional `instance` argument naming which game to act on. Omit \
             it and the call goes to the focused instance. Call `mcmcp_instances` first to see what \
             is connected, what each one is, and which is focused — the games are usually different \
             worlds with different mods, and acting on the wrong one is rarely harmless.\n\n\
             Every result tells you which instance produced it. Trust that over your memory of what \
             was focused: a human can change focus at any time, and the result line is how you find \
             out.\n\n\
             For a job of several steps, keep a task list with `mcmcp_tasks`: the person watching \
             sees it live, and it survives restarts.\n\n\
             Any game tool takes `saveTo`, an absolute path on this machine: a file the result names \
             is copied there, and a result that is itself the data (a large read) is written there as \
             JSON, leaving you its counts and the file's path instead of the data.\n\n\
             Where a tool's description ends \"Available on:\", that is who had the tool when you \
             fetched the list. A game that connects afterwards has it too if it is the same kind \
             (client or server); `mcmcp_instances` is always current.\n\n",
        );
        let connected = self.registry.count();
        if connected == 0 {
            text.push_str(
                "No game is connected right now. The tools listed are from the last game that was, \
                 and calling one will report that nothing is running rather than acting.\n",
            );
        } else if connected == 1 {
            text.push_str("One game is connected, so `instance` can be omitted from every call.\n");
        }
        text
    }

    // ------------------------------------------------------------------
    // Catalogue
    // ------------------------------------------------------------------

    /// Records an event, filling in the instance's label so the log line names it.
    ///
    /// One funnel rather than a `.labelled(...)` on nine call sites: the next event added would have
    /// been the one that forgot, and an audit trail with a gap in it is worse than one with none.
    fn record_event(&self, event: Event) {
        let event = match event.instance.clone() {
            Some(id) => event.labelled(self.label_of(&id)),
            None => event,
        };
        self.events.record(event);
    }

    /// The label to put beside an instance id in a log line.
    ///
    /// Falls back to the id, because a log line that says which instance it is about is worth more
    /// than one that is missing a field. An id like `run-d0a639` is derived from a directory name
    /// and a few bytes of entropy; nobody reading an audit trail knows which game that is.
    fn label_of(&self, id: &str) -> String {
        self.registry
            .get(id)
            .map(|instance| instance.info().label)
            .unwrap_or_else(|| id.to_string())
    }

    /// The connected endpoint a caller meant by `requested`, when it is not an endpoint id itself.
    ///
    /// With no enum in the schema (#139) a model passes what it has: the game id a log line or the
    /// approval prompt showed (`pd-2`), or the label the person calls it by (`PDHEITrial`). Either
    /// one names an endpoint when exactly one connected endpoint has it, and is left as it is
    /// otherwise — a singleplayer game's two halves share both, and guessing between a client and a
    /// server is not something to do silently.
    fn canonical_instance(&self, requested: &str) -> String {
        if requested == ALL_INSTANCES || self.registry.get(requested).is_some() {
            return requested.to_string();
        }
        let wanted = requested.to_lowercase();
        let matches: Vec<String> = self
            .registry
            .all()
            .iter()
            .filter(|instance| {
                let info = instance.info();
                info.approval_id.to_lowercase() == wanted || info.label.to_lowercase() == wanted
            })
            .map(|instance| instance.id())
            .collect();
        match matches.as_slice() {
            [only] => only.clone(),
            _ => requested.to_string(),
        }
    }

    /// The game id an addressable instance is approved under.
    ///
    /// A live instance carries it; one that is only on disk is resolved by the store.
    fn approval_id_for(&self, addressable: &str) -> Option<String> {
        if let Some(instance) = self.registry.get(addressable) {
            return Some(instance.info().approval_id);
        }
        self.store.lock().ok()?.game_of(addressable)
    }

    async fn build_aggregate(&self) -> Aggregate {
        // Only instances that have actually loaded a catalogue. One that is linked but still being
        // brought up — or whose bootstrap is failing and retrying — contributes nothing, and letting
        // it into the aggregate does not merely omit its tools: the result is cached below, so an
        // instance that is up but not ready would overwrite the surface every other instance and
        // every previous session had. The `is_empty` fallback right underneath exists precisely so
        // the tool list does not collapse while a game is coming up; it has to cover this case too.
        let instances: Vec<_> = self
            .registry
            .all()
            .into_iter()
            .filter(|instance| instance.is_ready())
            .collect();
        if instances.is_empty() {
            // Nothing connected and ready: serve what was there last, so the tool surface does not
            // vanish between a game closing and the next one opening.
            if let Some(cached) = self.cached_aggregate() {
                return cached;
            }
            return Aggregate::default();
        }

        let mut contributions: Vec<Contribution> = instances
            .iter()
            .map(|instance| {
                let info = instance.info();
                Contribution {
                    id: info.id,
                    label: info.label,
                    catalogue: instance.catalogue(),
                }
            })
            .collect();

        // Endpoints that have gone, but whose game has not. Only while a sibling is still here: a
        // game that has closed entirely falls back to the cached surface above when it was the
        // last one, and otherwise its tools genuinely should leave with it.
        {
            let mut retained = self.retained.lock().expect("retained lock");
            for instance in &instances {
                let info = instance.info();
                retained.insert(
                    info.id,
                    Retained {
                        game: info.approval_id,
                        label: info.label,
                        catalogue: instance.catalogue(),
                        via: info.via,
                    },
                );
            }
            let connected = self.registry.all();
            let live_games: BTreeSet<String> = connected
                .iter()
                .map(|instance| instance.info().approval_id)
                .collect();
            for (id, kept) in retained.iter() {
                let present = connected
                    .iter()
                    .any(|instance| instance.id() == *id && instance.is_ready());
                if !present && live_games.contains(&kept.game) {
                    contributions.push(Contribution {
                        id: id.clone(),
                        label: kept.label.clone(),
                        catalogue: Arc::clone(&kept.catalogue),
                    });
                }
            }
        }
        // Sorted so the same set of endpoints aggregates identically whether an endpoint is live or
        // retained — which is what lets a world closing and reopening announce nothing.
        contributions.sort_by(|a, b| a.id.cmp(&b.id));

        let aggregate = catalogue::aggregate(&contributions);
        *self.cached.lock().expect("cache lock") = Some(aggregate.clone());
        aggregate
    }

    /// The aggregate a client's list request is answered from: the one last built.
    ///
    /// Every change to what is connected or what a game offers rebuilds it before announcing
    /// (`rebuild_and_announce`, a game's own `list_changed`), so it is current whenever a client has
    /// been told to re-list. Serving it rather than rebuilding keeps a re-list cheap and unable to
    /// fail during link churn (#159), and stops a list request from replacing the cache between a
    /// change and its announcement — which made the announcement compare against the new state and
    /// say nothing. Built only when nothing has been yet.
    async fn current_aggregate(&self) -> Aggregate {
        match self.cached_aggregate() {
            Some(aggregate) => aggregate,
            None => self.build_aggregate().await,
        }
    }

    async fn handle_tools_list(&self) -> Value {
        let mut tools = self.current_aggregate().await.tools;
        tools.extend(orchestrator_tools::definitions());
        json!({ "tools": tools })
    }

    async fn handle_resources_list(&self) -> Value {
        json!({ "resources": self.current_aggregate().await.resources })
    }

    async fn handle_templates_list(&self) -> Value {
        json!({ "resourceTemplates": self.current_aggregate().await.resource_templates })
    }

    async fn handle_prompts_list(&self) -> Value {
        let mut prompts = self.current_aggregate().await.prompts;
        prompts.push(orchestrator_tools::prompt_definition());
        json!({ "prompts": prompts })
    }

    // ------------------------------------------------------------------
    // Tool calls
    // ------------------------------------------------------------------

    async fn handle_tools_call(
        &self,
        client_request_id: &Value,
        params: Option<Value>,
        caller: Option<&Caller>,
    ) -> anyhow::Result<Value> {
        let params = params.unwrap_or_else(|| json!({}));
        let Some(name) = params.get("name").and_then(Value::as_str) else {
            anyhow::bail!("tools/call needs a tool name");
        };
        let mut arguments = params
            .get("arguments")
            .and_then(Value::as_object)
            .cloned()
            .unwrap_or_default();
        let quiet = is_quiet_call(name, &params);

        let requested_instance = arguments
            .remove(INSTANCE_ARGUMENT)
            .and_then(|value| value.as_str().map(str::to_string))
            .map(|requested| self.canonical_instance(&requested));

        if name == "mcmcp_pipeline" {
            if let Some(refusal) = self.unknown_orchestrator_argument(name, &arguments) {
                return Ok(refusal);
            }
            let submitted_by = caller
                .and_then(|caller| {
                    caller
                        .to_meta()
                        .get("name")
                        .and_then(Value::as_str)
                        .map(str::to_string)
                })
                .unwrap_or_else(|| "agent".to_string());
            return Ok(Arc::clone(&self.pipelines).tool(&arguments, &submitted_by).await);
        }

        if name == crate::pipeline::regions::TOOL {
            // A region job's instance is resolved once, at submit, and kept: put it back.
            if let Some(requested) = &requested_instance {
                arguments.insert(INSTANCE_ARGUMENT.to_string(), json!(requested));
            }
            if let Some(refusal) = self.unknown_orchestrator_argument(name, &arguments) {
                return Ok(refusal);
            }
            let submitted_by = caller
                .and_then(|caller| {
                    caller
                        .to_meta()
                        .get("name")
                        .and_then(Value::as_str)
                        .map(str::to_string)
                })
                .unwrap_or_else(|| "agent".to_string());
            return Ok(Arc::clone(&self.pipelines)
                .regions_tool(&arguments, &submitted_by)
                .await);
        }

        if ORCHESTRATOR_TOOLS.contains(&name) {
            // Put `instance` back: it was taken off above for routing, but `mcmcp_read_logs`
            // declares it as its own argument, and stripping it silently read every game's log
            // when one was asked for. Tools that do not declare it simply do not look at it.
            if let Some(requested) = &requested_instance {
                arguments.insert(INSTANCE_ARGUMENT.to_string(), json!(requested));
            }
            if let Some(refusal) = self.unknown_orchestrator_argument(name, &arguments) {
                return Ok(refusal);
            }
            return Ok(self.call_orchestrator_tool(name, &arguments).await);
        }

        // Carried out here, after the call, on this machine: the game cannot write to it (#240).
        let save_to = arguments
            .remove(crate::files::SAVE_TO_ARGUMENT)
            .and_then(|value| value.as_str().map(str::to_string));

        if requested_instance.as_deref() == Some(ALL_INSTANCES) {
            if save_to.is_some() {
                return Ok(tool_error(
                    "saveTo copies one game's file, so it cannot go with instance 'all'. Name the instance.",
                ));
            }
            return Ok(self.fan_out(name, &arguments).await);
        }

        let mut instance = match self.registry.resolve(requested_instance.as_deref()) {
            FocusResolution::Resolved(id) => match self.registry.get(&id) {
                Some(instance) => instance,
                // Disconnected between resolving and fetching. Rare, and a tool error rather than a
                // protocol one for the same reason as everything else here.
                None => {
                    return Ok(addressing_error(
                        &format!("instance '{id}' disconnected just now"),
                        "disconnected",
                    ));
                }
            },
            FocusResolution::NoInstances => {
                return Ok(addressing_error(
                    "No Minecraft instance is connected to this orchestrator right now. Start a game \
                     with MCMCP installed and the orchestrator link enabled, then try again.",
                    "none",
                ));
            }
            FocusResolution::Ambiguous(ids) => {
                return Ok(tool_error(&format!(
                    "More than one game is connected and none is focused, so this call has no \
                     unambiguous target. Pass instance as one of: {}. Or call mcmcp_focus to set a \
                     default for the rest of this session.",
                    ids.join(", ")
                )));
            }
            FocusResolution::Unknown(name) => {
                let connected = self.registry.ids();
                let crashed = self
                    .game_for_endpoint(&name)
                    .and_then(|game| self.last_exit_crash(&game))
                    .map(|report| format!(" It crashed: {}.", report.summary()))
                    .unwrap_or_default();
                // The schema no longer lists the ids (#139), so a near miss gets a suggestion.
                let suggestion = closest_name(&name, &connected)
                    .map(|close| format!(" Did you mean '{close}'?"))
                    .unwrap_or_default();
                return Ok(addressing_error(
                    &format!(
                        "There is no connected instance called '{name}'.{suggestion} Connected right now: \
                         {}.{crashed}",
                        if connected.is_empty() {
                            "nothing".to_string()
                        } else {
                            connected.join(", ")
                        }
                    ),
                    "unknown",
                ));
            }
        };

        // Focus names the endpoint, but a singleplayer game is two of them, and "the focused
        // instance has no server_run_command" is a true answer to a question nobody meant to ask
        // when the other half of the same game has it. With no instance named and exactly one
        // sibling offering the tool, that sibling is the only reading of the call; it goes there,
        // and the result says so. An explicitly named instance is never second-guessed.
        // A game that has just linked is listed a moment before its catalogue arrives, and a call in
        // that moment was told its tool "is not available": true for a few hundred milliseconds,
        // and read by a model as the tool being gone. Its endpoints get a short wait first.
        let game = instance.info().approval_id;
        for endpoint in self.registry.all() {
            if endpoint.info().approval_id == game && !endpoint.is_ready() {
                endpoint.wait_ready(CATALOGUE_WAIT).await;
            }
        }

        let mut rerouted_from: Option<String> = None;
        if requested_instance.is_none() && !instance.catalogue().has_tool(name) {
            let game = instance.info().approval_id;
            let siblings: Vec<Arc<Instance>> = self
                .registry
                .all()
                .into_iter()
                .filter(|candidate| {
                    candidate.id() != instance.id()
                        && candidate.info().approval_id == game
                        && candidate.is_ready()
                        && candidate.catalogue().has_tool(name)
                })
                .collect();
            if let [sibling] = siblings.as_slice() {
                rerouted_from = Some(instance.id());
                instance = Arc::clone(sibling);
            }
        }

        if !instance.catalogue().has_tool(name) {
            if let Some(message) = self.offline_sibling_message(&instance, name) {
                return Ok(tool_error(&message));
            }
            let owners: Vec<String> = self
                .registry
                .all()
                .iter()
                .filter(|candidate| candidate.catalogue().has_tool(name))
                .map(|candidate| candidate.id())
                .collect();
            let where_it_works = if owners.is_empty() {
                "No connected instance offers it.".to_string()
            } else {
                format!("It is available on: {}.", owners.join(", "))
            };
            return Ok(tool_error(&format!(
                "The tool '{}' is not available on instance '{}'. {where_it_works}",
                name,
                instance.id()
            )));
        }

        // Gate the call before it reaches a game. Refusals are tool errors so the model reads them
        // and can say what happened, rather than retrying into a wall.
        let definition = instance
            .catalogue()
            .tools
            .iter()
            .find(|tool| tool.get("name").and_then(Value::as_str) == Some(name))
            .cloned()
            .unwrap_or_else(|| json!({ "name": name }));
        let decision = {
            let policy = self.policy.lock().expect("policy lock");
            policy.evaluate(
                &instance.id(),
                &instance.info().approval_id,
                &definition,
                requested_instance.is_some(),
            )
        };
        // Rerouted calls stay subject to "destructive calls must name their instance": following a
        // focus that pointed somewhere else is exactly what that rule exists to stop. The refusal
        // names the instance to pass, since the focus it mentions is not where the call would go.
        let decision = match (decision, &rerouted_from) {
            (Decision::Deny { reason }, Some(focused)) => Decision::Deny {
                reason: format!(
                    "{reason} The focused instance {focused} has no '{name}'; pass instance='{}' \
                     to run it on the other half of that game.",
                    instance.id()
                ),
            },
            (decision, _) => decision,
        };
        if let Some(refusal) = self.apply_gate(decision, &instance.id(), name, &arguments).await {
            return Ok(refusal);
        }

        // Kept for the log before the map is moved into the forwarded params. Rust will not let
        // both happen to one value, and the clone is the honest cost of recording what was sent.
        let logged_arguments = Value::Object(arguments.clone());

        // Forward params minus the instance argument. `_meta` goes along, which is what carries the
        // client's progress token through to the game. A call that came without one gets a token
        // the orchestrator minted, so a long call's progress can keep it alive past
        // REQUEST_TIMEOUT; those notifications stop here rather than reaching a client that never
        // asked for them.
        let mut meta = params
            .get("_meta")
            .and_then(Value::as_object)
            .cloned()
            .unwrap_or_default();
        let (progress_token, minted) = match meta.get("progressToken") {
            Some(token) if !token.is_null() => (token.clone(), false),
            _ => {
                let sequence = self.next_progress_token.fetch_add(1, Ordering::Relaxed);
                let token = json!(format!("{}{sequence}", instance::MINTED_PROGRESS_PREFIX));
                meta.insert("progressToken".into(), token.clone());
                (token, true)
            }
        };
        // Set here, over anything the client sent under the same key: the game uses it to tell
        // agents apart, and an agent must not be able to speak as another.
        match caller {
            Some(caller) => {
                meta.insert(crate::caller::META_KEY.into(), caller.to_meta());
            }
            None => {
                meta.remove(crate::caller::META_KEY);
            }
        }
        // The orchestrator's own business; the game has no use for it.
        meta.remove(QUIET_META_KEY);
        let mut forwarded = Map::new();
        forwarded.insert("name".into(), json!(name));
        forwarded.insert("arguments".into(), Value::Object(arguments));
        forwarded.insert("_meta".into(), Value::Object(meta));
        let progress = instance.watch_progress(&progress_token, minted);

        // Notes for the model, placed under the banner. Worked out before the call so a restart is
        // reported even when the call itself fails.
        let mut notes = Vec::new();
        if let Some(focused) = &rerouted_from {
            notes.push(format!(
                "(Routed to {}: the focused instance {focused} has no {name}.)",
                instance.id()
            ));
        }
        if let Some(warning) = self.process_change_warning(&instance.info()) {
            notes.push(warning);
        }

        // One link frame carries the whole request. Refused here, in words, rather than handed to a
        // link that cannot send it (#62).
        let forwarded = Value::Object(forwarded);
        let request_bytes = wire_bytes(&forwarded);
        if request_bytes + FRAME_OVERHEAD > crate::link::framing::MAX_FRAME_BYTES {
            return Ok(tool_error(&oversized_call_message(name, request_bytes)));
        }

        let started = std::time::Instant::now();
        let instance_request_id = instance.mint_request_id();
        let tracking_key = id_key(client_request_id);
        let receiver = match instance
            .send(instance_request_id.clone(), "tools/call", Some(forwarded))
            .await
        {
            Ok(receiver) => receiver,
            Err(error) => {
                return Ok(addressing_error(
                    &format!("could not reach that instance: {error}"),
                    "unreachable",
                ));
            }
        };

        // Recorded once the call has reached the game: one that never got there was not activity. A
        // quiet call takes an id the activity view has never issued, so finishing it is a no-op.
        let call = if quiet {
            crate::activity::CallId(u64::MAX)
        } else {
            self.activity
                .start(&instance.id(), name, &logged_arguments, Some(&progress_token))
        };
        self.inflight.lock().expect("inflight lock").insert(
            tracking_key.clone(),
            (Arc::clone(&instance), instance_request_id.clone(), call),
        );

        let outcome = instance
            .await_response(
                &instance_request_id,
                "tools/call",
                receiver,
                Some(progress.notify()),
            )
            .await;
        drop(progress);
        self.inflight.lock().expect("inflight lock").remove(&tracking_key);

        let duration_ms = started.elapsed().as_millis() as u64;
        match outcome {
            Ok(mut result) => {
                let info = instance.info();
                let is_error = result.get("isError").and_then(Value::as_bool).unwrap_or(false);
                let declares_output_schema = instance
                    .catalogue()
                    .tools
                    .iter()
                    .find(|tool| tool.get("name").and_then(Value::as_str) == Some(name))
                    .is_some_and(|tool| tool.get("outputSchema").is_some());
                // Stamped before it is measured, deliberately: the event should record what the
                // client was actually sent, and the stamp is part of that.
                let last_progress = self.activity.finish(
                    call,
                    if is_error { Outcome::Error } else { Outcome::Ok },
                    if is_error { first_text(&result) } else { None },
                );
                let detail = if is_error {
                    first_text(&result).map(|text| truncate_chars(text, 300))
                } else {
                    last_progress.and_then(|progress| progress.message)
                };
                if !is_error {
                    notes.extend(
                        self.place_files(
                            &instance,
                            name,
                            &mut result,
                            save_to.as_deref(),
                            declares_output_schema,
                        )
                        .await,
                    );
                }
                let thumbnail = self.keep_thumbnail(&result);
                annotate_result(&mut result, &info.id, &info.label, declares_output_schema);
                stamp_process(&mut result, info.pid, info.started_at.as_deref());
                for note in notes.iter().rev() {
                    insert_after_banner(&mut result, note);
                }
                if quiet {
                    debug!(instance = %info.id, tool = %name, is_error, duration_ms, "a quiet call finished");
                    return Ok(result);
                }
                self.record_event(Event::new(
                    Actor::Model,
                    if is_error { Level::Warn } else { Level::Info },
                    Some(info.id.clone()),
                    EventKind::ToolCall {
                        tool: name.to_string(),
                        arguments: logged_arguments.clone(),
                        is_error,
                        duration_ms,
                        result_bytes: wire_bytes(&result),
                        detail,
                        thumbnail,
                    },
                ));
                Ok(result)
            }
            Err(error) => {
                let timed_out = error.downcast_ref::<instance::CallTimedOut>().is_some();
                self.activity.finish(
                    call,
                    if timed_out {
                        Outcome::TimedOut
                    } else {
                        Outcome::Error
                    },
                    Some(&error.to_string()),
                );
                let mut message = match error.downcast_ref::<instance::CallTimedOut>() {
                    // The orchestrator's limit, said as such: the game is usually fine and may
                    // still be running the call, so it is asked to stop rather than left to finish
                    // an action nobody will hear about.
                    Some(timed_out) => {
                        instance
                            .cancel(&instance_request_id, "the orchestrator stopped waiting for it")
                            .await;
                        format!(
                            "The orchestrator stopped waiting for instance '{}': {timed_out}. That is a \
                             limit in the orchestrator, not a sign the game hung, and the game was asked \
                             to cancel the call. Check the game's state before retrying.",
                            instance.id()
                        )
                    }
                    None => format!("instance '{}' did not complete that call: {error}", instance.id()),
                };
                for note in notes.iter().rev() {
                    message = format!("{note}\n{message}");
                }
                // Only a call the link lost is marked: one the orchestrator stopped waiting for may
                // still be running in the game.
                let result = if !timed_out {
                    addressing_error(&message, "incomplete")
                } else {
                    tool_error(&message)
                };
                if quiet {
                    debug!(instance = %instance.id(), tool = %name, %message, "a quiet call failed");
                    return Ok(result);
                }
                self.record_event(Event::new(
                    Actor::Model,
                    Level::Error,
                    Some(instance.id()),
                    EventKind::ToolCall {
                        tool: name.to_string(),
                        arguments: logged_arguments.clone(),
                        is_error: true,
                        duration_ms,
                        result_bytes: wire_bytes(&result),
                        detail: Some(truncate_chars(&message, 300)),
                        thumbnail: None,
                    },
                ));
                Ok(result)
            }
        }
    }

    /// Why a tool the focused game once offered cannot run right now, if that is the situation.
    ///
    /// The case this names is a singleplayer client with no world open: its server endpoint only
    /// exists while a world does, so `server_*` tools stay listed (see `retained`) but have nowhere
    /// to go. "Not available on this instance" would be true and useless; what the model needs is
    /// which endpoint owns the tool and how to bring it back.
    fn offline_sibling_message(&self, focused: &Instance, name: &str) -> Option<String> {
        let focused_info = focused.info();
        let owners: Vec<String> = self
            .retained
            .lock()
            .expect("retained lock")
            .iter()
            .filter(|(id, kept)| {
                kept.game == focused_info.approval_id
                    && **id != focused_info.id
                    && kept.catalogue.has_tool(name)
                    && !self.registry.get(id).is_some_and(|live| live.is_ready())
            })
            .map(|(id, _)| id.clone())
            .collect();
        let owner = owners.first()?;
        let via = self
            .retained
            .lock()
            .expect("retained lock")
            .get(owner)
            .and_then(|kept| kept.via.clone());
        let mut message = format!("The tool '{name}' belongs to {owner}, which is not running right now.");
        let server_suffix = format!("{}server", instance::ENDPOINT_SEPARATOR);
        if via.as_deref() == Some("companion") {
            message.push_str(
                " It was the MCMCP companion of the multiplayer server this game was playing on, and it \
                 exists only while the player is connected there and allowed to use it. Reconnect to \
                 the server; mcmcp_endpoint_info on the client says why the companion is unavailable.",
            );
        } else if owner.ends_with(&server_suffix) && focused_info.side.as_str() == "client" {
            message.push_str(
                " A singleplayer world's server endpoint only exists while a world is open: open \
                 one with client_world_load or client_world_create, then client_wait with \
                 waitFor=worldLoaded.",
            );
        }
        Some(message)
    }

    /// A warning when this endpoint is a different process than the last call reached.
    ///
    /// Recorded per endpoint and compared on every routed call, so the very next result after a
    /// relaunch says so — the same instance id is otherwise all a model ever sees.
    fn process_change_warning(&self, info: &InstanceInfo) -> Option<String> {
        let current = (info.pid, info.started_at.clone());
        let previous = self
            .last_process
            .lock()
            .expect("last process lock")
            .insert(info.id.clone(), current.clone())?;
        if previous == current {
            return None;
        }
        let pid = |pid: Option<i64>| pid.map_or_else(|| "?".to_string(), |pid| pid.to_string());
        Some(format!(
            "Warning: {} is a different game process than on your last call (pid {} → {}, started \
             {}). World state, open screens and anything you set up earlier may be gone.",
            info.id,
            pid(previous.0),
            pid(current.0),
            current.1.as_deref().unwrap_or("at an unknown time"),
        ))
    }

    /// Tracks the start of a game's session, so its end can be reported later.
    fn session_connected(&self, info: &InstanceInfo) {
        let mut sessions = self.sessions.lock().expect("sessions lock");
        let session = sessions
            .entry(info.approval_id.clone())
            .or_insert_with(|| GameSession {
                info: info.clone(),
                endpoints: BTreeSet::new(),
                connected_at: SystemTime::now(),
                ended_at: None,
            });
        // A new process, or a game that had gone entirely, is a new session: a crash report from
        // the previous one must not be attributed to this one's end.
        if session.ended_at.is_some() || session.info.pid != info.pid {
            session.connected_at = SystemTime::now();
            session.ended_at = None;
            session.endpoints.clear();
        }
        session.info = info.clone();
        session.endpoints.insert(info.id.clone());
    }

    /// Marks a game's session over once its last endpoint has gone.
    fn session_disconnected(&self, endpoint: &str) {
        let live_games: BTreeSet<String> = self
            .registry
            .all()
            .iter()
            .map(|instance| instance.info().approval_id)
            .collect();
        let mut sessions = self.sessions.lock().expect("sessions lock");
        for (game, session) in sessions.iter_mut() {
            if session.endpoints.contains(endpoint) && !live_games.contains(game) {
                session.ended_at.get_or_insert_with(SystemTime::now);
            }
        }
    }

    /// How a game that is no longer running ended, if this orchestrator saw it go.
    pub fn last_exit(&self, game: &str) -> Option<Value> {
        let sessions = self.sessions.lock().expect("sessions lock");
        let session = sessions.get(game)?;
        let ended_at = session.ended_at?;
        let directory = session.info.game_directory.as_deref().map(std::path::Path::new);
        let crash_report =
            directory.and_then(|directory| crate::crash::newest_crash_report(directory, session.since()));
        let jvm_error_log =
            directory.and_then(|directory| crate::crash::jvm_error_log(directory, session.info.pid));
        let journal =
            directory.and_then(|directory| crate::crash::journal_last_run(directory, session.info.pid));
        Some(json!({
            "endedSecondsAgo": ended_at.elapsed().map(|age| age.as_secs()).unwrap_or(0),
            "pid": session.info.pid,
            "crashReport": crash_report.map(|report| report.to_json()),
            "jvmErrorLog": jvm_error_log.map(|path| path.to_string_lossy().to_string()),
            "requestJournal": journal,
        }))
    }

    /// `mcmcp_tasks`: every refusal is a tool error naming what to do instead.
    fn tasks_tool(&self, arguments: &Map<String, Value>) -> Value {
        let op = arguments.get("op").and_then(Value::as_str).unwrap_or("list");
        let text = |key: &str| arguments.get(key).and_then(Value::as_str).map(str::to_string);
        let strings = |key: &str| -> Vec<String> {
            arguments
                .get(key)
                .and_then(Value::as_array)
                .map(|items| {
                    items
                        .iter()
                        .filter_map(|item| item.as_str().map(str::to_string))
                        .collect()
                })
                .unwrap_or_default()
        };
        let list_key = || {
            text("list")
                .ok_or_else(|| format!("op '{op}' needs 'list': a list's id or title. op 'list' shows them."))
        };
        let authority = crate::control::Authority::Model;

        let outcome: Result<(TaskList, String), String> = match op {
            "list" => {
                let include_archived = arguments
                    .get("include_archived")
                    .and_then(Value::as_bool)
                    .unwrap_or(false);
                let lists: Vec<Value> = self
                    .tasks
                    .all(include_archived)
                    .iter()
                    .map(TaskList::summary)
                    .collect();
                return structured_result(json!({ "lists": lists }));
            }
            "get" => list_key()
                .and_then(|key| self.tasks.get(&key))
                .map(|list| (list, String::new())),
            "create" => match text("title") {
                None => Err("op 'create' needs a 'title'.".into()),
                Some(title) => {
                    // A list that names no game is tied to no activity and no game's line; the
                    // focused game is nearly always the one meant.
                    let mut instances = strings("instances");
                    if instances.is_empty() {
                        instances.extend(self.registry.focus());
                    }
                    self.tasks
                        .create(&title, &strings("tasks"), &instances, authority)
                        .map(|list| {
                            let what = format!("created with {} tasks", list.tasks.len());
                            (list, what)
                        })
                }
            },
            "add" => list_key().and_then(|key| {
                let added = strings("tasks");
                self.tasks
                    .add(&key, &added, authority)
                    .map(|list| (list, format!("added {} tasks", added.len())))
            }),
            "update" => list_key().and_then(|key| {
                let updates = parse_task_updates(arguments.get("updates"))?;
                let what = updates
                    .iter()
                    .map(|update| match update.status {
                        Some(status) => format!("{} {}", update.task, status.name()),
                        None => format!("{} edited", update.task),
                    })
                    .collect::<Vec<_>>()
                    .join(", ");
                self.tasks
                    .update(&key, &updates, authority)
                    .map(|list| (list, what))
            }),
            "archive" => list_key()
                .and_then(|key| self.tasks.set_archived(&key, true))
                .map(|list| (list, "archived".to_string())),
            other => Err(format!(
                "Unknown op '{other}'; use list, get, create, add, update or archive."
            )),
        };

        match outcome {
            Ok((list, what)) => {
                if !what.is_empty() {
                    self.events.note(
                        Actor::Model,
                        None,
                        format!("task list '{}': {what} ({})", list.id, list.progress()),
                    );
                }
                structured_result(task_list_json(&list))
            }
            Err(message) => tool_error(&message),
        }
    }

    /// Carries out `saveTo` for the files a result describes, or says when a file is not on this
    /// machine (#240). Returns the notes for the model; with no output schema in the way, the paths
    /// written also go in the structured result as `savedTo`.
    async fn place_files(
        &self,
        instance: &Arc<Instance>,
        tool: &str,
        result: &mut Value,
        save_to: Option<&str>,
        declares_output_schema: bool,
    ) -> Vec<String> {
        use crate::files;
        let found = result
            .get("structuredContent")
            .map(files::descriptors)
            .unwrap_or_default();
        let mut notes = Vec::new();
        let Some(save_to) = save_to else {
            // Only checked here when nobody asked for a copy: a path the agent cannot open, said as
            // such, rather than discovered by a failed read later.
            for descriptor in &found {
                let local = {
                    let descriptor = descriptor.clone();
                    tokio::task::spawn_blocking(move || files::is_local(&descriptor))
                        .await
                        .unwrap_or(false)
                };
                if !local {
                    notes.push(format!(
                        "({} is on the game's machine, not this one. Pass saveTo, an absolute path here, \
                         to have the orchestrator copy it.)",
                        descriptor.path
                    ));
                }
            }
            return notes;
        };
        if found.is_empty() {
            if files::is_data_result(result) {
                // A result that is itself the data (tile entities, a block read): the result is the
                // file (#246). Ignoring saveTo here once left an agent with no before-dump and no error.
                notes.push(
                    self.save_result(tool, result, save_to, declares_output_schema)
                        .await,
                );
            } else {
                // A picture, or a file named without its hash (client_screenshot): not something to
                // write as JSON over the path asked for, and not to be dropped from the reply.
                notes.push(
                    "(saveTo: this result names no file the orchestrator can copy (no bytes and sha256 \
                     beside its path), so nothing was saved.)"
                        .to_string(),
                );
            }
            return notes;
        }
        let several = found.len() > 1;
        let mut saved = Vec::new();
        for descriptor in &found {
            match self.save_one(instance, descriptor, save_to, several).await {
                Ok(target) => {
                    notes.push(format!(
                        "(Saved {} to {} on this machine: {} bytes, SHA-256 checked.)",
                        descriptor.file_name(),
                        target,
                        descriptor.bytes
                    ));
                    saved.push(target);
                }
                Err(error) => notes.push(format!(
                    "(saveTo failed for {}: {error:#}. The file is still at path on the game's machine.)",
                    descriptor.path
                )),
            }
        }
        if !declares_output_schema
            && !saved.is_empty()
            && let Some(structured) = result.get_mut("structuredContent").and_then(Value::as_object_mut)
        {
            structured.insert(
                "savedTo".into(),
                if saved.len() == 1 {
                    json!(saved[0])
                } else {
                    json!(saved)
                },
            );
        }
        notes
    }

    /// Writes a result that names no file to `save_to`, as compact JSON, and leaves the model a digest
    /// in its place: the point of saveTo on a large read is to keep the data out of the context. A
    /// tool with an output schema keeps its result whole, which the schema promises. Returns the note.
    async fn save_result(
        &self,
        tool: &str,
        result: &mut Value,
        save_to: &str,
        declares_output_schema: bool,
    ) -> String {
        use crate::files;
        let Some(structured) = result.get("structuredContent").cloned() else {
            return "(saveTo: this result has no structured data to save, and names no file.)".to_string();
        };
        let file_name = format!("{tool}-{}.json", crate::events::now_millis());
        let target = match files::save_target(save_to, &file_name, false) {
            Ok(target) => target,
            Err(message) => return format!("(saveTo failed: {message}. Nothing was written.)"),
        };
        let state = crate::paths::state_directory().ok();
        // Against a .json name: an existing file is replaced only if it is JSON too.
        if let Err(message) = files::check_target(&target, &file_name, state.as_deref()) {
            return format!("(saveTo failed: {message}. Nothing was written.)");
        }
        let bytes = serde_json::to_vec(&structured).unwrap_or_default();
        let sha256 = files::sha256_hex(&bytes);
        let length = bytes.len();
        let written = target.clone();
        let outcome = tokio::task::spawn_blocking(move || files::write_atomically(&written, &bytes)).await;
        match outcome {
            Ok(Ok(())) => {}
            Ok(Err(error)) => return format!("(saveTo failed: {error}. Nothing was written.)"),
            Err(error) => return format!("(saveTo failed: {error}. Nothing was written.)"),
        }
        let path = files::shown(&target);
        if !declares_output_schema {
            let digest = files::result_digest(&structured, &path, length as u64, &sha256);
            result["structuredContent"] = digest.clone();
            result["content"] = json!([{ "type": "text", "text": digest.to_string() }]);
        }
        format!("(Saved the result to {path} on this machine: {length} bytes, SHA-256 {sha256}.)")
    }

    /// Copies one described file to where `save_to` says, fetching it from the game when it is not
    /// on this machine. Returns the path written.
    async fn save_one(
        &self,
        instance: &Arc<Instance>,
        descriptor: &crate::files::Descriptor,
        save_to: &str,
        several: bool,
    ) -> anyhow::Result<String> {
        use crate::files;
        let target = files::save_target(save_to, &descriptor.file_name(), several)
            .map_err(|message| anyhow::anyhow!(message))?;
        let state = crate::paths::state_directory().ok();
        files::check_target(&target, &descriptor.file_name(), state.as_deref())
            .map_err(|message| anyhow::anyhow!(message))?;
        let local = {
            let descriptor = descriptor.clone();
            tokio::task::spawn_blocking(move || files::is_local(&descriptor)).await?
        };
        let bytes = if local {
            tokio::fs::read(&descriptor.path).await?
        } else {
            self.fetch_file(instance, descriptor).await?
        };
        let written = target.clone();
        tokio::task::spawn_blocking(move || files::write_atomically(&written, &bytes)).await??;
        Ok(files::shown(&target))
    }

    /// A file a game handed out, read back in pieces through its `game_fetch_file` and checked
    /// against the hash its result gave. Not gated and not recorded as activity: it is part of the
    /// call that produced the file, which was.
    pub async fn fetch_file(
        &self,
        instance: &Arc<Instance>,
        descriptor: &crate::files::Descriptor,
    ) -> anyhow::Result<Vec<u8>> {
        use crate::files;
        use base64::Engine;
        if !instance.catalogue().has_tool(files::FETCH_TOOL) {
            anyhow::bail!(
                "instance '{}' has no {} (its MCMCP is older than this orchestrator), so its files cannot \
                 be copied here",
                instance.id(),
                files::FETCH_TOOL
            );
        }
        if descriptor.bytes > files::MAX_FETCH_BYTES {
            anyhow::bail!(
                "the file is {} bytes, over the {} bytes the orchestrator copies",
                descriptor.bytes,
                files::MAX_FETCH_BYTES
            );
        }
        let mut bytes = Vec::with_capacity(descriptor.bytes as usize);
        let mut busy_retries = 0;
        while (bytes.len() as u64) < descriptor.bytes || (descriptor.bytes == 0 && bytes.is_empty()) {
            let offset = bytes.len() as u64;
            let answer = instance
                .request(
                    "tools/call",
                    Some(json!({
                        "name": files::FETCH_TOOL,
                        "arguments": {
                            "path": descriptor.path,
                            "offset": offset,
                            "length": files::PIECE_BYTES,
                        },
                    })),
                )
                .await?;
            if answer.get("isError").and_then(Value::as_bool).unwrap_or(false) {
                // A companion server whose call slots are all taken says when to come back.
                if let Some(wait) = answer
                    .pointer("/structuredContent/busy/retryAfterMs")
                    .and_then(Value::as_u64)
                    && busy_retries < 5
                {
                    busy_retries += 1;
                    tokio::time::sleep(std::time::Duration::from_millis(wait.clamp(100, 10_000))).await;
                    continue;
                }
                anyhow::bail!("{}", first_text(&answer).unwrap_or("the game refused to read it"));
            }
            let data = answer
                .pointer("/structuredContent/data")
                .and_then(Value::as_str)
                .ok_or_else(|| anyhow::anyhow!("the game's answer carried no data"))?;
            let piece = base64::engine::general_purpose::STANDARD.decode(data)?;
            if piece.is_empty() {
                if descriptor.bytes == 0 {
                    break;
                }
                anyhow::bail!(
                    "the file ended at {offset} bytes, short of the {}",
                    descriptor.bytes
                );
            }
            bytes.extend_from_slice(&piece);
        }
        if bytes.len() as u64 != descriptor.bytes || files::sha256_hex(&bytes) != descriptor.sha256 {
            anyhow::bail!("the bytes read back do not match the file the tool described (it changed since)");
        }
        Ok(bytes)
    }

    /// The endpoint a call naming `requested` (or none: the focus) would go to, resolved now, so a
    /// long job keeps acting on that endpoint when focus moves. With no instance named and a focused
    /// endpoint that lacks `tool`, its one sibling in the same game that has it, as a routed call
    /// would go there.
    pub fn resolve_endpoint(&self, requested: Option<&str>, tool: &str) -> Result<String, String> {
        let requested = requested.map(|requested| self.canonical_instance(requested));
        let id = match self.registry.resolve(requested.as_deref()) {
            FocusResolution::Resolved(id) => id,
            FocusResolution::NoInstances => {
                return Err("No Minecraft instance is connected to this orchestrator right now.".into());
            }
            FocusResolution::Ambiguous(ids) => {
                return Err(format!(
                    "More than one game is connected and none is focused: pass instance as one of {}.",
                    ids.join(", ")
                ));
            }
            FocusResolution::Unknown(name) => {
                return Err(format!(
                    "There is no connected instance called '{name}'. Connected: {}.",
                    self.registry.ids().join(", ")
                ));
            }
        };
        let Some(instance) = self.registry.get(&id) else {
            return Err(format!("instance '{id}' disconnected just now"));
        };
        if instance.catalogue().has_tool(tool) {
            return Ok(id);
        }
        let owners: Vec<Arc<Instance>> = self
            .registry
            .all()
            .into_iter()
            .filter(|candidate| candidate.catalogue().has_tool(tool))
            .collect();
        if requested.is_none() {
            let game = instance.info().approval_id;
            let siblings: Vec<&Arc<Instance>> = owners
                .iter()
                .filter(|candidate| candidate.info().approval_id == game)
                .collect();
            if let [sibling] = siblings.as_slice() {
                return Ok(sibling.id());
            }
        }
        Err(format!(
            "Instance '{id}' has no {tool}. {}",
            if owners.is_empty() {
                "No connected instance offers it (its MCMCP may be older than this orchestrator).".to_string()
            } else {
                format!(
                    "It is available on: {}.",
                    owners
                        .iter()
                        .map(|owner| owner.id())
                        .collect::<Vec<_>>()
                        .join(", ")
                )
            }
        ))
    }

    /// Sends `bytes` to a game's inbox as `group/name` through its `game_put_file`, in pieces small
    /// enough for any link frame, the file's SHA-256 on the last (#260).
    ///
    /// Like [`Router::fetch_file`], the pieces go straight to the instance rather than through
    /// [`Router::handle_from`]: that records every call's arguments in the event log, and a 450 MB
    /// import would put 600 MB of base64 there. The caller is still stamped in `_meta`, so the game
    /// sees the upload and the import that reads it as one agent's; and one note per file goes in
    /// the log. The call that uses the file (`server_import_regions`) is routed, gated and logged.
    ///
    /// A busy game is waited out on the same piece. Any other refusal starts the file again from its
    /// first piece (offset 0 restarts it on the game's side), at most three times, and then the
    /// game's own words come back as the error.
    pub async fn put_file_to(
        &self,
        instance_id: &str,
        caller: Option<&Caller>,
        group: &str,
        name: &str,
        bytes: &[u8],
    ) -> anyhow::Result<Value> {
        use crate::files;
        const TRIES: u32 = 3;
        const BUSY_WAITS: u32 = 30;
        let instance = self
            .registry
            .get(instance_id)
            .ok_or_else(|| anyhow::anyhow!("instance '{instance_id}' is not connected"))?;
        if !instance.catalogue().has_tool(files::PUT_TOOL) {
            anyhow::bail!(
                "instance '{instance_id}' has no {} (its MCMCP is older than this orchestrator), so files \
                 cannot be sent to it",
                files::PUT_TOOL
            );
        }
        if !files::valid_inbox_name(group) || !files::valid_inbox_name(name) {
            anyhow::bail!("'{group}/{name}' is not a name a game inbox takes ([A-Za-z0-9._-], up to 80)");
        }
        let sha256 = files::sha256_hex(bytes);
        let meta = caller.map(|caller| json!({ crate::caller::META_KEY: caller.to_meta() }));
        let mut last_error = String::new();
        for _ in 0..TRIES {
            let mut offset = 0usize;
            let mut busy_waits = 0;
            let outcome: Result<Value, String> = loop {
                let (arguments, length) = files::put_piece(group, name, bytes, offset, &sha256);
                let mut params = json!({ "name": files::PUT_TOOL, "arguments": arguments });
                if let Some(meta) = &meta {
                    params["_meta"] = meta.clone();
                }
                let answer = match instance.request("tools/call", Some(params)).await {
                    Ok(answer) => answer,
                    Err(error) => break Err(format!("{error:#}")),
                };
                if answer.get("isError").and_then(Value::as_bool).unwrap_or(false) {
                    if let Some(wait) = answer
                        .pointer("/structuredContent/busy/retryAfterMs")
                        .and_then(Value::as_u64)
                        && busy_waits < BUSY_WAITS
                    {
                        busy_waits += 1;
                        tokio::time::sleep(std::time::Duration::from_millis(wait.clamp(100, 10_000))).await;
                        continue;
                    }
                    break Err(first_text(&answer)
                        .unwrap_or("the game refused the file")
                        .to_string());
                }
                offset += length;
                if offset >= bytes.len() {
                    let structured = answer.get("structuredContent").cloned().unwrap_or(Value::Null);
                    if structured.get("complete").and_then(Value::as_bool) == Some(false) {
                        break Err("the game did not report the file complete after its last piece".into());
                    }
                    break Ok(structured);
                }
            };
            match outcome {
                Ok(structured) => {
                    self.record_event(Event::new(
                        Actor::System,
                        Level::Info,
                        Some(instance_id.to_string()),
                        EventKind::Note {
                            message: format!(
                                "sent {name} ({} bytes, SHA-256 {}) to {instance_id}'s inbox '{group}'",
                                bytes.len(),
                                &sha256[..12]
                            ),
                        },
                    ));
                    return Ok(structured);
                }
                Err(error) => last_error = error,
            }
        }
        anyhow::bail!("sending {name} failed {TRIES} times from its start: {last_error}")
    }

    /// Removes a file, or with no name a whole group, from a game's inbox. What it removed, as the
    /// game counts it.
    pub async fn delete_uploaded(
        &self,
        instance_id: &str,
        caller: Option<&Caller>,
        group: &str,
        name: Option<&str>,
    ) -> anyhow::Result<u64> {
        let instance = self
            .registry
            .get(instance_id)
            .ok_or_else(|| anyhow::anyhow!("instance '{instance_id}' is not connected"))?;
        let mut arguments = json!({ "group": group, "delete": true });
        if let Some(name) = name {
            arguments["name"] = json!(name);
        }
        let mut params = json!({ "name": crate::files::PUT_TOOL, "arguments": arguments });
        if let Some(caller) = caller {
            params["_meta"] = json!({ crate::caller::META_KEY: caller.to_meta() });
        }
        let answer = instance.request("tools/call", Some(params)).await?;
        if answer.get("isError").and_then(Value::as_bool).unwrap_or(false) {
            anyhow::bail!(
                "{}",
                first_text(&answer).unwrap_or("the game refused to delete it")
            );
        }
        Ok(answer
            .pointer("/structuredContent/deleted")
            .and_then(Value::as_u64)
            .unwrap_or(0))
    }

    /// [`Router::fetch_file`] for an instance named by id, for the pipeline runner.
    pub async fn fetch_file_from(
        &self,
        instance_id: &str,
        descriptor: &crate::files::Descriptor,
    ) -> anyhow::Result<Vec<u8>> {
        let instance = self
            .registry
            .get(instance_id)
            .ok_or_else(|| anyhow::anyhow!("instance '{instance_id}' is not connected"))?;
        self.fetch_file(&instance, descriptor).await
    }

    /// Starts a thumbnail of the screenshot a result carries, if it carries one, and returns the
    /// name it will have.
    ///
    /// The name is chosen and returned at once so the event can record it; the image is decoded and
    /// shrunk on a blocking thread, off the call's path. If that fails the file simply never
    /// appears, and whatever shows the timeline treats a missing thumbnail as no thumbnail.
    fn keep_thumbnail(&self, result: &Value) -> Option<String> {
        let directory = self.thumbnails.clone()?;
        let source = screenshot_in(result)?;
        let name = format!(
            "{}-{}.png",
            crate::events::now_millis(),
            self.next_thumbnail.fetch_add(1, Ordering::Relaxed)
        );
        let file = name.clone();
        tokio::task::spawn_blocking(move || {
            let bytes = match source {
                Screenshot::Inline(bytes) => bytes,
                Screenshot::File(path) => match crate::thumbnail::read_screenshot(&path) {
                    Ok(bytes) => bytes,
                    Err(error) => {
                        debug!(%error, "no thumbnail: could not read the screenshot");
                        return;
                    }
                },
            };
            match crate::thumbnail::downscale_png(&bytes, crate::thumbnail::THUMBNAIL_EDGE) {
                Ok(png) => {
                    if let Err(error) = crate::thumbnail::save(&directory, &file, &png) {
                        warn!(%error, "could not save a thumbnail");
                    }
                }
                Err(error) => debug!(%error, "no thumbnail: not a usable PNG"),
            }
        });
        Some(name)
    }

    /// The last `lines` lines of one endpoint's game log, as `game_read_log` returns them.
    ///
    /// For a person looking at that game in the app. It asks the game, as `mcmcp_read_logs` does,
    /// rather than reading `latest.log` from disk: the orchestrator may not share a filesystem with
    /// the game, and the game already knows which file is its log.
    pub async fn game_log_tail(&self, endpoint: &str, lines: u64) -> anyhow::Result<String> {
        let result = self
            .call_as_person(endpoint, "game_read_log", json!({ "lines": lines.clamp(1, 500) }))
            .await?;
        Ok(first_text(&result).unwrap_or_default().to_string())
    }

    /// Calls a game's tool on a person's behalf, from the app.
    ///
    /// Straight to the game, past the gating policy: the policy exists to put a model's calls in
    /// front of a person, and this call is that person. A caller that changes something notes it in
    /// the log as the person's. A tool error comes back as an `Err` carrying the tool's own words.
    pub async fn call_as_person(
        &self,
        endpoint: &str,
        tool: &str,
        arguments: Value,
    ) -> anyhow::Result<Value> {
        let Some(instance) = self.registry.get(endpoint) else {
            anyhow::bail!("{endpoint} is not connected");
        };
        let result = instance
            .request(
                "tools/call",
                Some(json!({ "name": tool, "arguments": arguments })),
            )
            .await?;
        if result.get("isError").and_then(Value::as_bool) == Some(true) {
            anyhow::bail!("{}", first_text(&result).unwrap_or("the tool failed"));
        }
        Ok(result)
    }

    /// The game an endpoint id belongs to, whether or not it is still connected.
    fn game_for_endpoint(&self, endpoint: &str) -> Option<String> {
        let from_session = self
            .sessions
            .lock()
            .expect("sessions lock")
            .iter()
            .find(|(_, session)| session.endpoints.contains(endpoint))
            .map(|(game, _)| game.clone());
        from_session.or_else(|| self.approval_id_for(endpoint))
    }

    /// The crash report a departed game left, for an error about calling it.
    fn last_exit_crash(&self, game: &str) -> Option<crate::crash::CrashReport> {
        let sessions = self.sessions.lock().expect("sessions lock");
        let session = sessions.get(game)?;
        session.ended_at?;
        let directory = session.info.game_directory.as_deref()?;
        crate::crash::newest_crash_report(std::path::Path::new(directory), session.since())
    }

    /// Refuses an argument an orchestrator tool does not declare.
    ///
    /// The mod's rule, applied to the tools answered here: a misspelled argument that is silently
    /// ignored runs the call with a default nobody asked for, and the result reads as success.
    /// `instance` is always tolerated — the server instructions promise it on every tool.
    fn unknown_orchestrator_argument(&self, name: &str, arguments: &Map<String, Value>) -> Option<Value> {
        let definitions = orchestrator_tools::definitions();
        let definition = definitions
            .iter()
            .find(|tool| tool.get("name").and_then(Value::as_str) == Some(name))?;
        let valid: Vec<String> = definition
            .pointer("/inputSchema/properties")
            .and_then(Value::as_object)
            .map(|properties| properties.keys().cloned().collect())
            .unwrap_or_default();
        let unknown = arguments
            .keys()
            .find(|key| key.as_str() != INSTANCE_ARGUMENT && !valid.contains(key))?;
        let suggestion = closest_name(unknown, &valid)
            .map(|close| format!(" (did you mean '{close}'?)"))
            .unwrap_or_default();
        let listed = if valid.is_empty() {
            "none".to_string()
        } else {
            valid.join(", ")
        };
        Some(tool_error(&format!(
            "Unknown argument '{unknown}' for {name}{suggestion}. Valid arguments: {listed}."
        )))
    }

    /// Runs one read-only tool on every connected instance and returns all the answers together.
    ///
    /// Refused outright for anything that is not read-only, even though the schema does not offer
    /// the option there: a schema is a suggestion to a model, not a constraint on it, and the one
    /// call this must never serve is a destructive one aimed at every game at once.
    ///
    /// Failures do not abort the rest. The useful shape of "ask all three" is three answers, some of
    /// which may be "that one is not answering" — collapsing the whole call into one error because
    /// one instance is wedged would throw away the two that worked.
    async fn fan_out(&self, name: &str, arguments: &Map<String, Value>) -> Value {
        let instances = self.registry.all();
        if instances.is_empty() {
            return tool_error("No Minecraft instance is connected to this orchestrator right now.");
        }

        for instance in &instances {
            let definition = instance
                .catalogue()
                .tools
                .iter()
                .find(|tool| tool.get("name").and_then(Value::as_str) == Some(name))
                .cloned();
            if let Some(definition) = definition
                && crate::policy::Class::of(&definition) != crate::policy::Class::ReadOnly
            {
                return tool_error(&format!(
                    "'{name}' can change game state, so it cannot be run on every instance at once. \
                     Name one instance and call it again."
                ));
            }
        }

        // Concurrently, via spawn rather than a combinator crate: the whole point is not waiting
        // for three round trips in a row, and each one is a game thread that may be busy. Every
        // captured value is owned or an Arc, which is what makes the spawn 'static.
        let mut handles = Vec::with_capacity(instances.len());
        for instance in &instances {
            let instance = Arc::clone(instance);
            let arguments = arguments.clone();
            let name = name.to_string();
            let activity = Arc::clone(&self.activity);
            handles.push(tokio::spawn(async move {
                let arguments = Value::Object(arguments);
                let call = activity.start(&instance.id(), &name, &arguments, None);
                let outcome = instance
                    .request(
                        "tools/call",
                        Some(json!({ "name": name, "arguments": arguments })),
                    )
                    .await;
                let (ended, error) = match &outcome {
                    Ok(result) if result.get("isError").and_then(Value::as_bool) == Some(true) => {
                        (Outcome::Error, first_text(result).map(str::to_string))
                    }
                    Ok(_) => (Outcome::Ok, None),
                    Err(error) => (Outcome::Error, Some(error.to_string())),
                };
                activity.finish(call, ended, error.as_deref());
                (instance.info(), outcome)
            }));
        }

        let mut results = Vec::with_capacity(handles.len());
        for handle in handles {
            match handle.await {
                Ok(result) => results.push(result),
                // A panicked task must not take the other instances' answers with it.
                Err(error) => warn!(%error, "a fan-out call did not complete"),
            }
        }

        combine_fan_out(
            results
                .into_iter()
                .map(|(info, outcome)| FanOutAnswer {
                    label: info.label,
                    id: info.id,
                    outcome: outcome.map_err(|error| error.to_string()),
                })
                .collect(),
        )
    }

    /// Turns a policy decision into either nothing (proceed) or a tool error.
    async fn apply_gate(
        &self,
        decision: Decision,
        instance: &str,
        tool: &str,
        arguments: &Map<String, Value>,
    ) -> Option<Value> {
        let (reason, rule) = match decision {
            Decision::Allow => return None,
            Decision::Deny { reason } => (reason, "deny"),
            Decision::Ask { reason } => {
                let gate = self.gate.lock().expect("gate lock").clone();
                let Some(gate) = gate else {
                    // Headless. Denying is the safe direction; saying so is what stops it looking
                    // like a bug in the tool.
                    let message = format!(
                        "{reason}, and nothing is running that can ask. Run the orchestrator's \
                         desktop app to approve calls interactively, or change this rule with \
                         'mcmcp-orchestrator policy'."
                    );
                    self.record_event(Event::new(
                        Actor::System,
                        Level::Warn,
                        Some(instance.to_string()),
                        EventKind::ToolBlocked {
                            tool: tool.to_string(),
                            rule: "ask".into(),
                        },
                    ));
                    return Some(tool_error(&message));
                };

                let (respond, answer) = tokio::sync::oneshot::channel();
                let request = GateRequest {
                    instance: instance.to_string(),
                    tool: tool.to_string(),
                    arguments: Value::Object(arguments.clone()),
                    reason: reason.clone(),
                    respond,
                };
                if gate.send(request).await.is_err() || !answer.await.unwrap_or(false) {
                    self.record_event(Event::new(
                        Actor::Human,
                        Level::Warn,
                        Some(instance.to_string()),
                        EventKind::ToolBlocked {
                            tool: tool.to_string(),
                            rule: "ask".into(),
                        },
                    ));
                    return Some(tool_error(&format!("{reason}, and it was not approved.")));
                }
                return None;
            }
        };

        self.record_event(Event::new(
            Actor::System,
            Level::Warn,
            Some(instance.to_string()),
            EventKind::ToolBlocked {
                tool: tool.to_string(),
                rule: rule.into(),
            },
        ));
        Some(tool_error(&reason))
    }

    async fn call_orchestrator_tool(&self, name: &str, arguments: &Map<String, Value>) -> Value {
        match name {
            "mcmcp_instances" => {
                let focus = self.registry.focus();
                let connected: Vec<Value> = self
                    .registry
                    .all()
                    .iter()
                    .map(|instance| {
                        let info = instance.info();
                        let focused = focus.as_deref() == Some(info.id.as_str());
                        let mut summary = info.to_json(true, focused);
                        summary["tools"] = json!(instance.catalogue().tools.len());
                        // `connected` alone was misleading: an instance is registered the moment
                        // its link is up, which is before anyone has asked it what it can do. One
                        // still coming up — or stuck retrying — reported `connected: true` and
                        // `tools: 0`, and calls against it failed with "no connected instance
                        // offers it", which is exactly backwards.
                        summary["ready"] = json!(instance.is_ready());
                        // Only when stalled: it is the exception, and every byte here is re-read by
                        // every model that lists instances.
                        if let Some(stalled) = instance.stalled_for() {
                            summary["responding"] = json!(false);
                            summary["stalledSeconds"] = json!(stalled.as_secs());
                        }
                        summary
                    })
                    .collect();

                // Known-but-absent instances are listed too. "Where did my other game go" is a real
                // question, and an empty answer to it is much less useful than "known, not running".
                let connected_games: Vec<String> = self
                    .registry
                    .all()
                    .iter()
                    .map(|instance| instance.info().approval_id)
                    .collect();
                let mut known = Vec::new();
                if let Ok(store) = self.store.lock() {
                    for game in store.all() {
                        if game.revoked || connected_games.contains(&game.id) {
                            continue;
                        }
                        // One entry per game rather than per endpoint. An endpoint that is not
                        // running has nothing to say about itself, and listing two of them for one
                        // absent singleplayer world reads as two missing games.
                        known.push(json!({
                            "game": game.id,
                            "label": game.label,
                            "connected": false,
                            "gameDirectory": game.game_directory,
                            "lastExit": self.last_exit(&game.id),
                            "endpoints": game
                                .endpoints
                                .iter()
                                .map(|side| format!("{}{}{side}", game.id, instance::ENDPOINT_SEPARATOR))
                                .collect::<Vec<_>>(),
                        }));
                    }
                }

                let mut listing = json!({
                    "connected": connected,
                    "knownButNotRunning": known,
                    "focused": focus,
                });
                // Only when there is one: a link waiting on a human is the exception (#108).
                let strict = self
                    .store
                    .lock()
                    .map(|store| store.strict_approval())
                    .unwrap_or(true);
                let pending: Vec<Value> = self
                    .registry
                    .pending()
                    .into_iter()
                    .map(|approval| {
                        let mut entry = json!({
                            "game": approval.instance_id,
                            "label": approval.label,
                            "side": approval.side,
                            "gameDirectory": approval.game_directory,
                            "pid": approval.pid,
                            "waitingSeconds": approval.since.elapsed().as_secs(),
                        });
                        // The one-time fix a person can make so the next worktree never waits
                        // (#155). Not under strict approval, which a trusted root does not override.
                        if !strict {
                            entry["hint"] = json!(pending_hint(approval.game_directory.as_deref()));
                        }
                        entry
                    })
                    .collect();
                if !pending.is_empty() {
                    listing["pendingApproval"] = json!(pending);
                    listing["pendingNote"] = json!(
                        "Connected but not yet approved: ask the person to accept it in the \
                         orchestrator app's approval prompt. It appears under connected once approved."
                    );
                }
                // Only when there is one: a game refused for another's instance id (#188). Without
                // it the game is simply missing, and the roster gives no reason.
                let conflicts: Vec<Value> = self
                    .registry
                    .conflicts()
                    .into_iter()
                    .map(|conflict| {
                        json!({
                            "game": conflict.instance_id,
                            "label": conflict.label,
                            "side": conflict.side,
                            "gameDirectory": conflict.game_directory,
                            "pid": conflict.pid,
                            "connectedFrom": conflict.connected_directory,
                            "refusedSecondsAgo": conflict.seen.elapsed().as_secs(),
                        })
                    })
                    .collect();
                if !conflicts.is_empty() {
                    listing["conflicts"] = json!(conflicts);
                    listing["conflictNote"] = json!(
                        "Running but refused: each uses the instance id of the game connected from \
                         connectedFrom, because its config/mcmcp.cfg was copied from it. Clear \
                         identity.instanceId and identity.instanceSecret in the copy (gameDirectory) \
                         and restart it; it then asks to be approved as a game of its own."
                    );
                }
                structured_result(listing)
            }
            "mcmcp_focus" => {
                let Some(requested) = arguments.get("target").and_then(Value::as_str) else {
                    return structured_result(json!({
                        "focused": self.registry.focus(),
                        "connected": self.registry.ids(),
                    }));
                };
                let requested = &self.canonical_instance(requested);
                let previous = self.registry.focus();
                if self.registry.set_focus(requested) {
                    self.record_event(Event::new(
                        Actor::Model,
                        Level::Info,
                        Some(requested.to_string()),
                        EventKind::FocusChanged {
                            from: previous,
                            to: requested.to_string(),
                        },
                    ));
                    self.notify_downstream(jsonrpc::notification(
                        "notifications/message",
                        Some(json!({
                            "level": "info",
                            "logger": "mcmcp-orchestrator",
                            "data": format!("focus moved to {requested}"),
                        })),
                    ));
                    structured_result(json!({ "focused": requested }))
                } else {
                    let connected = self.registry.ids();
                    let suggestion = closest_name(requested, &connected)
                        .map(|close| format!(" Did you mean '{close}'?"))
                        .unwrap_or_default();
                    tool_error(&format!(
                        "There is no connected instance called '{requested}'.{suggestion} Connected \
                         right now: {}.",
                        connected.join(", ")
                    ))
                }
            }
            "mcmcp_set_label" => {
                let Some(target) = arguments.get("target").and_then(Value::as_str) else {
                    return tool_error("mcmcp_set_label needs a target instance");
                };
                let Some(label) = arguments.get("label").and_then(Value::as_str) else {
                    return tool_error("mcmcp_set_label needs a label");
                };
                // A label belongs to the game, not to one of its endpoints: it is what a person
                // typed to mean "this Minecraft install", and renaming a singleplayer world through
                // its client while its server kept the old name would be a bug, not a feature.
                let Some(game) = self.approval_id_for(target) else {
                    return tool_error(&format!(
                        "this orchestrator has never seen an instance called '{target}'"
                    ));
                };
                let renamed = {
                    let mut store = self.store.lock().expect("store lock");
                    let renamed = store.set_label(&game, label);
                    if renamed {
                        if let Err(error) = store.save() {
                            warn!(%error, "could not save the approval store after a rename");
                        }
                    }
                    renamed
                };
                if !renamed {
                    return tool_error(&format!(
                        "this orchestrator has never seen an instance called '{target}'"
                    ));
                }
                let previous = self
                    .registry
                    .get(target)
                    .map(|instance| instance.info().label)
                    .unwrap_or_default();
                for instance in self.registry.all() {
                    if instance.info().approval_id == game {
                        instance.set_label(label.to_string());
                    }
                }
                self.record_event(Event::new(
                    Actor::Model,
                    Level::Info,
                    Some(target.to_string()),
                    EventKind::LabelChanged {
                        from: previous,
                        to: label.to_string(),
                    },
                ));
                structured_result(json!({ "instance": target, "label": label }))
            }
            "mcmcp_compare_instances" => self.compare_instances().await,
            "mcmcp_read_logs" => self.read_logs(arguments).await,
            "mcmcp_tasks" => self.tasks_tool(arguments),
            other => tool_error(&format!("unknown orchestrator tool: {other}")),
        }
    }

    /// Reports what is different between the connected instances.
    ///
    /// The mods unique to an instance are the answer to "which one is the mod I am working on",
    /// which is the question somebody with three games open actually has. Reporting what they share
    /// as well would bury that under a hundred identical lines, so this reports only the
    /// differences — and says so when there are none.
    async fn compare_instances(&self) -> Value {
        let instances = self.registry.all();
        if instances.len() < 2 {
            return tool_error(
                "Comparing needs at least two connected instances; there \
                 are fewer than that right now. mcmcp_instances shows what is connected.",
            );
        }

        // Mod lists concurrently — each is a round trip to a game thread that may be busy.
        let mut handles = Vec::with_capacity(instances.len());
        for instance in &instances {
            let instance = Arc::clone(instance);
            handles.push(tokio::spawn(async move {
                let mods = instance
                    .request(
                        "tools/call",
                        Some(json!({ "name": "game_list_mods", "arguments": {} })),
                    )
                    .await
                    .ok()
                    .and_then(|result| {
                        result
                            .get("structuredContent")
                            .and_then(|structured| structured.get("mods"))
                            .and_then(Value::as_array)
                            .map(|mods| {
                                mods.iter()
                                    .filter_map(|entry| {
                                        entry.get("id").and_then(Value::as_str).map(str::to_string)
                                    })
                                    .collect::<std::collections::BTreeSet<String>>()
                            })
                    });
                (instance.info(), instance.catalogue(), mods)
            }));
        }

        let mut gathered = Vec::with_capacity(handles.len());
        for handle in handles {
            match handle.await {
                Ok(result) => gathered.push(result),
                Err(error) => warn!(%error, "a comparison call did not complete"),
            }
        }

        // What every instance has is not what anybody is asking about.
        let shared_mods: std::collections::BTreeSet<String> = gathered
            .iter()
            .filter_map(|(_, _, mods)| mods.clone())
            .reduce(|left, right| left.intersection(&right).cloned().collect())
            .unwrap_or_default();
        let shared_tools: std::collections::BTreeSet<String> = gathered
            .iter()
            .map(|(_, catalogue, _)| {
                catalogue
                    .tool_names()
                    .map(str::to_string)
                    .collect::<std::collections::BTreeSet<_>>()
            })
            .reduce(|left, right| left.intersection(&right).cloned().collect())
            .unwrap_or_default();

        let mut summaries = Vec::new();
        let mut lines = Vec::new();
        for (info, catalogue, mods) in &gathered {
            let unique_mods: Vec<String> = mods
                .as_ref()
                .map(|mods| mods.difference(&shared_mods).cloned().collect())
                .unwrap_or_default();
            let unique_tools: Vec<String> = catalogue
                .tool_names()
                .map(str::to_string)
                .filter(|name| !shared_tools.contains(name))
                .collect();

            lines.push(format!(
                "{} (\"{}\", {})\n  mods only here: {}\n  tools only here: {}",
                info.id,
                info.label,
                info.side.as_str(),
                if unique_mods.is_empty() {
                    "none".into()
                } else {
                    unique_mods.join(", ")
                },
                if unique_tools.is_empty() {
                    "none".into()
                } else if unique_tools.len() > 12 {
                    format!(
                        "{} and {} more",
                        unique_tools[..12].join(", "),
                        unique_tools.len() - 12
                    )
                } else {
                    unique_tools.join(", ")
                },
            ));

            summaries.push(json!({
                "instance": info.id,
                "label": info.label,
                "side": info.side.as_str(),
                "minecraftVersion": info.minecraft_version,
                "modVersion": info.mod_version,
                "gameDirectory": info.game_directory,
                "modsOnlyHere": unique_mods,
                "toolsOnlyHere": unique_tools,
                "modsReadable": mods.is_some(),
            }));
        }

        let mut text = format!("{} instances connected.\n\n", gathered.len());
        text.push_str(&lines.join("\n\n"));
        if gathered.iter().all(|(_, _, mods)| {
            mods.as_ref()
                .map(|mods| mods.difference(&shared_mods).count() == 0)
                .unwrap_or(true)
        }) {
            text.push_str(
                "\n\nNo instance has a mod the others lack. If you are trying to tell them apart, \
                 the game directory is the surest signal — or rename them with mcmcp_set_label.",
            );
        }

        json!({
            "content": [{ "type": "text", "text": text }],
            "structuredContent": {
                "instances": summaries,
                "sharedModCount": shared_mods.len(),
                "sharedToolCount": shared_tools.len(),
            },
            "isError": false,
        })
    }

    /// Reads several games' logs and interleaves them in time order.
    ///
    /// Reading each separately gives two lists to merge by eye, and the case this is for is exactly
    /// the one where order matters: a crash in one game right after an action in the other.
    ///
    /// Lines that do not start with a Minecraft timestamp keep their place relative to the line
    /// above rather than being dropped or floated to the top — a stack trace is a run of such lines
    /// and it belongs with the message that opened it.
    async fn read_logs(&self, arguments: &Map<String, Value>) -> Value {
        let requested = arguments.get("instance").and_then(Value::as_str);
        let instances: Vec<Arc<Instance>> = match requested {
            Some(id) => match self.registry.get(id) {
                Some(instance) => vec![instance],
                None => return tool_error(&format!("there is no connected instance called '{id}'")),
            },
            None => self.registry.all(),
        };
        if instances.is_empty() {
            return tool_error("No Minecraft instance is connected to this orchestrator right now.");
        }

        let lines = arguments
            .get("lines")
            .and_then(Value::as_u64)
            .unwrap_or(60)
            .clamp(1, 500);
        let filter = arguments
            .get("filter")
            .and_then(Value::as_str)
            .map(str::to_string);

        let mut handles = Vec::with_capacity(instances.len());
        for instance in &instances {
            let instance = Arc::clone(instance);
            let mut call = json!({ "lines": lines });
            if let Some(filter) = &filter {
                call["filter"] = json!(filter);
            }
            handles.push(tokio::spawn(async move {
                let outcome = instance
                    .request(
                        "tools/call",
                        Some(json!({ "name": "game_read_log", "arguments": call })),
                    )
                    .await;
                (instance.info(), outcome)
            }));
        }

        let mut tagged: Vec<(String, String, String)> = Vec::new();
        let mut problems = Vec::new();
        for handle in handles {
            let Ok((info, outcome)) = handle.await else {
                continue;
            };
            match outcome {
                Ok(result) => {
                    let text = result
                        .get("content")
                        .and_then(Value::as_array)
                        .and_then(|items| items.first())
                        .and_then(|item| item.get("text"))
                        .and_then(Value::as_str)
                        .unwrap_or("");
                    let mut last_stamp = String::new();
                    for line in text.lines() {
                        if let Some(stamp) = leading_timestamp(line) {
                            last_stamp = stamp;
                        }
                        tagged.push((last_stamp.clone(), info.label.clone(), line.to_string()));
                    }
                }
                Err(error) => problems.push(format!("{}: {error}", info.id)),
            }
        }

        // Stable sort: lines sharing a timestamp — and every continuation line, which inherits the
        // one above it — keep the order they were read in, so a stack trace stays a stack trace.
        tagged.sort_by(|left, right| left.0.cmp(&right.0));

        let width = instances
            .iter()
            .map(|i| i.info().label.chars().count())
            .max()
            .unwrap_or(0);
        let mut text = String::new();
        for (_, label, line) in &tagged {
            text.push_str(&format!("{label:<width$} | {line}\n"));
        }
        if text.is_empty() {
            text.push_str("Nothing matched.\n");
        }
        for problem in &problems {
            text.push_str(&format!("\n(could not read {problem})"));
        }

        json!({
            "content": [{ "type": "text", "text": text }],
            "structuredContent": {
                "lines": tagged.len(),
                "instances": instances.iter().map(|i| json!(i.id())).collect::<Vec<_>>(),
                "problems": problems,
            },
            "isError": !problems.is_empty(),
        })
    }

    // ------------------------------------------------------------------
    // Resources and prompts
    // ------------------------------------------------------------------

    async fn handle_resources_read(&self, params: Option<Value>) -> anyhow::Result<Value> {
        let params = params.unwrap_or_else(|| json!({}));
        let Some(uri) = params.get("uri").and_then(Value::as_str) else {
            anyhow::bail!("resources/read needs a uri");
        };
        let Some((instance_id, original)) = catalogue::unqualify_uri(uri) else {
            anyhow::bail!("{}", unqualified_uri_help(uri));
        };
        let Some(instance) = self.registry.get(&instance_id) else {
            // An unqualified URI does not fail to parse — `minecraft://game/mods` reads as instance
            // `game` — so the honest answer covers both cases at once rather than confidently
            // reporting a missing instance that was never named.
            anyhow::bail!(
                "instance '{instance_id}' is not connected. {}",
                unqualified_uri_help(uri)
            );
        };

        let mut result = instance
            .request("resources/read", Some(json!({ "uri": original })))
            .await?;
        // Rewrite the URIs on the way back, so what the client reads matches what it asked for.
        if let Some(contents) = result.get_mut("contents").and_then(Value::as_array_mut) {
            for entry in contents {
                if let Some(entry_uri) = entry.get("uri").and_then(Value::as_str)
                    && let Some(qualified) = catalogue::qualify_uri(&instance_id, entry_uri)
                {
                    entry["uri"] = json!(qualified);
                }
            }
        }
        Ok(result)
    }

    async fn handle_resource_subscription(
        &self,
        method: &str,
        params: Option<Value>,
    ) -> anyhow::Result<Value> {
        let params = params.unwrap_or_else(|| json!({}));
        let Some(uri) = params.get("uri").and_then(Value::as_str) else {
            anyhow::bail!("{method} needs a uri");
        };
        let Some((instance_id, original)) = catalogue::unqualify_uri(uri) else {
            anyhow::bail!("{}", unqualified_uri_help(uri));
        };
        let Some(instance) = self.registry.get(&instance_id) else {
            anyhow::bail!(
                "instance '{instance_id}' is not connected. {}",
                unqualified_uri_help(uri)
            );
        };
        instance.request(method, Some(json!({ "uri": original }))).await?;
        Ok(json!({}))
    }

    async fn handle_prompts_get(&self, params: Option<Value>) -> anyhow::Result<Value> {
        let params = params.unwrap_or_else(|| json!({}));
        let Some(name) = params.get("name").and_then(Value::as_str) else {
            anyhow::bail!("prompts/get needs a name");
        };
        let mut arguments = params
            .get("arguments")
            .and_then(Value::as_object)
            .cloned()
            .unwrap_or_default();

        if name == orchestrator_tools::COMPARE_PROMPT {
            let roster: Vec<Value> = self
                .registry
                .all()
                .iter()
                .map(|instance| instance.info().to_json(true, false))
                .collect();
            return Ok(orchestrator_tools::compare_prompt_messages(
                arguments
                    .get("action")
                    .and_then(Value::as_str)
                    .unwrap_or("(not specified)"),
                arguments.get("first").and_then(Value::as_str),
                arguments.get("second").and_then(Value::as_str),
                &roster,
            ));
        }
        let requested = arguments
            .remove(INSTANCE_ARGUMENT)
            .and_then(|value| value.as_str().map(str::to_string));

        let instance = match self.registry.resolve(requested.as_deref()) {
            FocusResolution::Resolved(id) => self
                .registry
                .get(&id)
                .ok_or_else(|| anyhow::anyhow!("instance '{id}' disconnected just now"))?,
            FocusResolution::NoInstances => anyhow::bail!("no Minecraft instance is connected"),
            FocusResolution::Ambiguous(ids) => anyhow::bail!(
                "more than one game is connected and none is focused; pass instance as one of: {}",
                ids.join(", ")
            ),
            FocusResolution::Unknown(name) => anyhow::bail!("there is no connected instance called '{name}'"),
        };

        instance
            .request(
                "prompts/get",
                Some(json!({ "name": name, "arguments": arguments })),
            )
            .await
    }
}

impl Router {
    // ------------------------------------------------------------------
    // Traffic coming the other way
    // ------------------------------------------------------------------

    /// Turns something an instance did into something the client should hear about.
    ///
    /// Nothing is forwarded verbatim without asking whether it still means the same thing on this
    /// side of the proxy. A resource URI that named `minecraft://game/mods` inside one game names
    /// nothing useful to a client watching three; a log line that said "player moved" needs to say
    /// which player's game.
    pub async fn handle_upstream(&self, event: UpstreamEvent) {
        match event {
            UpstreamEvent::Connected { instance } => {
                if let Some(handle) = self.registry.get(&instance) {
                    let info = handle.info();
                    self.session_connected(&info);
                    // A new link knows nothing of what was shown on the last one.
                    self.announced.lock().expect("announced lock").remove(&info.id);
                    self.announce_task(&handle).await;
                    self.record_event(Event::new(
                        Actor::System,
                        Level::Info,
                        Some(instance.clone()),
                        EventKind::InstanceLinked {
                            label: info.label,
                            side: info.side.as_str().to_string(),
                            game_directory: info.game_directory,
                        },
                    ));
                }
                self.rebuild_and_announce(&format!("instance {instance} connected"))
                    .await;
            }
            UpstreamEvent::BootstrapFailed {
                instance,
                stage,
                attempt,
                error,
            } => {
                self.record_event(Event::new(
                    Actor::System,
                    Level::Warn,
                    Some(instance),
                    EventKind::InstanceBootstrapFailed {
                        stage,
                        attempt,
                        error,
                    },
                ));
            }
            UpstreamEvent::Disconnected { instance } => {
                self.session_disconnected(&instance);
                self.record_event(Event::new(
                    Actor::System,
                    Level::Info,
                    Some(instance.clone()),
                    EventKind::InstanceUnlinked,
                ));
                // The catalogue is deliberately NOT cleared. It is what gets served while nothing is
                // connected, and dropping it would empty the tool surface every time a client is
                // relaunched — which in a mod-development loop is constantly.
                self.rebuild_and_announce(&format!("instance {instance} disconnected"))
                    .await;
            }
            UpstreamEvent::Notification { instance, message } => {
                self.forward_notification(&instance, message).await;
            }
            UpstreamEvent::Request { instance, message } => {
                self.forward_client_request(&instance, message).await;
            }
        }
    }

    async fn rebuild_and_announce(&self, reason: &str) {
        let before = self.cached_aggregate();
        let after = self.build_aggregate().await;
        self.announce_changes(before.as_ref(), &after);
        self.notify_downstream(jsonrpc::notification(
            "notifications/message",
            Some(json!({
                "level": "info",
                "logger": "mcmcp-orchestrator",
                "data": reason,
            })),
        ));
    }

    /// Tells the client which of its three lists actually moved.
    ///
    /// The comparison is the whole point, and skipping it is expensive in a way nothing downstream
    /// reports. A `list_changed` makes the host re-read `tools/list` and replace ~49 tool
    /// definitions — some 15k tokens — in the prompt it sends for every subsequent turn, which
    /// invalidates its prompt cache and re-bills the conversation so far. Announcing on every
    /// connect and disconnect therefore charged that to a mod-development loop whose whole shape is
    /// relaunching the game, for a catalogue that came back byte-identical: no schema names a game
    /// (#139) precisely so that comings and goings do not churn the catalogue, and the announcement
    /// was throwing that away.
    ///
    /// A first build has nothing to compare against and announces everything, which is right — the
    /// client asked at a point when there was no catalogue and needs to know one exists now.
    fn announce_changes(&self, before: Option<&Aggregate>, after: &Aggregate) {
        let (tools, resources, prompts) = match before {
            Some(before) => (
                before.tools != after.tools,
                before.resources != after.resources || before.resource_templates != after.resource_templates,
                before.prompts != after.prompts,
            ),
            None => (true, true, true),
        };

        for (changed, method) in [
            (tools, "notifications/tools/list_changed"),
            (resources, "notifications/resources/list_changed"),
            (prompts, "notifications/prompts/list_changed"),
        ] {
            if changed {
                self.notify_downstream(jsonrpc::notification(method, None));
            }
        }
    }

    /// Sends an instance's request on to the MCP client, under an id of our own.
    ///
    /// Refused here rather than forwarded when no client can answer it — a request that vanishes
    /// leaves a tool blocked inside the game until its own timeout, with no way to tell a slow
    /// answer from one that is never coming.
    async fn forward_client_request(&self, instance_id: &str, message: Value) {
        let Some(instance_request_id) = jsonrpc::id_of(&message) else {
            return;
        };
        let method = jsonrpc::method_of(&message).unwrap_or("").to_string();

        let capability = match method.as_str() {
            "sampling/createMessage" => Some("sampling"),
            "elicitation/create" => Some("elicitation"),
            "roots/list" => Some("roots"),
            _ => None,
        };

        let refusal = match capability {
            None => Some(format!(
                "this orchestrator does not forward '{method}' to an MCP client"
            )),
            Some(capability)
                if self
                    .client_capabilities
                    .lock()
                    .expect("capabilities lock")
                    .get(capability)
                    .is_none() =>
            {
                Some(format!(
                    "the MCP client attached to this orchestrator did not offer the '{capability}' \
                     capability, so '{method}' cannot be answered"
                ))
            }
            Some(_) => None,
        };

        if let Some(reason) = refusal {
            debug!(instance = %instance_id, label = %self.label_of(instance_id), %method, "refusing a server-to-client request");
            self.answer_instance(
                instance_id,
                jsonrpc::error(Some(instance_request_id), jsonrpc::METHOD_NOT_FOUND, &reason),
            )
            .await;
            return;
        }

        let sequence = self.next_client_request.fetch_add(1, Ordering::Relaxed);
        let client_request_id = format!("mcmcp-up-{sequence}");
        self.awaiting_client.lock().expect("awaiting lock").insert(
            client_request_id.clone(),
            (instance_id.to_string(), instance_request_id),
        );

        let mut forwarded = message;
        forwarded["id"] = json!(client_request_id);
        self.notify_downstream(forwarded);
    }

    /// Routes the client's answer back to the instance that asked.
    async fn route_client_response(&self, message: Value) {
        let Some(id) = jsonrpc::id_of(&message) else {
            return;
        };
        let key = id_key(&id);
        let waiting = self.awaiting_client.lock().expect("awaiting lock").remove(&key);
        let Some((instance_id, instance_request_id)) = waiting else {
            debug!(%key, "a client response arrived for a request nobody is waiting on");
            return;
        };

        // Rewritten to the id the instance used. It has never seen ours.
        let mut answer = message;
        answer["id"] = instance_request_id;
        self.answer_instance(&instance_id, answer).await;
    }

    async fn answer_instance(&self, instance_id: &str, frame: Value) {
        match self.registry.get(instance_id) {
            Some(instance) => instance.notify_raw(frame).await,
            // The game went away while its own question was in flight. Nothing to answer.
            None => {
                debug!(instance = %instance_id, label = %self.label_of(instance_id), "cannot answer; the instance disconnected")
            }
        }
    }

    async fn forward_notification(&self, instance_id: &str, message: Value) {
        let method = jsonrpc::method_of(&message).unwrap_or("").to_string();

        match method.as_str() {
            // A catalogue changed inside a game — another mod registered a tool, most likely. Re-read
            // it before telling the client, so the very next tools/list reflects reality rather than
            // producing a second round trip.
            "notifications/tools/list_changed"
            | "notifications/resources/list_changed"
            | "notifications/prompts/list_changed" => {
                if let Some(instance) = self.registry.get(instance_id)
                    && let Err(error) = instance.refresh_catalogue().await
                {
                    warn!(instance = %instance_id, label = %self.label_of(instance_id), %error, "could not re-read a catalogue");
                }
                // Compared rather than forwarded, for the reason in `announce_changes`. One game's
                // list_changed does not imply the aggregate moved: a tool that was already
                // contributed by another instance collapses into the same entry, and a re-register
                // of an identical tool is not a change at all.
                let before = self.cached_aggregate();
                let after = self.build_aggregate().await;
                self.announce_changes(before.as_ref(), &after);
            }

            "notifications/resources/updated" => {
                let mut forwarded = message;
                if let Some(uri) = forwarded
                    .get("params")
                    .and_then(|params| params.get("uri"))
                    .and_then(Value::as_str)
                    && let Some(qualified) = catalogue::qualify_uri(instance_id, uri)
                {
                    forwarded["params"]["uri"] = json!(qualified);
                    self.notify_downstream(forwarded);
                }
                // A resource update whose URI could not be qualified is dropped rather than sent
                // unqualified: a subscriber would get an update for a URI it never subscribed to.
            }

            "notifications/message" => {
                // Tag the log line with its game. Three instances all logging "player moved" is
                // otherwise unreadable, and log output is most valuable exactly when several are
                // running.
                let mut forwarded = message;
                if let Some(params) = forwarded.get_mut("params").and_then(Value::as_object_mut) {
                    let logger = params
                        .get("logger")
                        .and_then(Value::as_str)
                        .unwrap_or("mcmcp")
                        .to_string();
                    params.insert("logger".into(), json!(format!("{instance_id}/{logger}")));
                }
                if let Some(params) = message_params(&forwarded) {
                    self.activity.log(instance_id, params);
                    // Background jobs and the emergency stop report themselves as log lines with
                    // structured data; the activity view keeps their latest state for the app.
                    let logger = params.get("logger").and_then(Value::as_str).unwrap_or_default();
                    let data = params.get("data");
                    if logger.ends_with("/mcmcp.jobs") {
                        if let Some(job) = data.and_then(|data| data.get("job")) {
                            self.activity.job(instance_id, job);
                        }
                    } else if logger.ends_with("/mcmcp.estop") {
                        let active = data
                            .and_then(|data| data.get("active"))
                            .and_then(Value::as_bool)
                            .unwrap_or(false);
                        let stop = data.and_then(|data| data.get("estop")).filter(|_| active);
                        self.activity.estop(instance_id, stop);
                    }
                    // A mark is something a person (or an agent) did in the game, so it belongs in the
                    // durable record too — that is how it reaches the flight recorder.
                    if let Some(mark) = params.get("data").and_then(|data| data.get("mark")) {
                        let by = if mark.get("by").and_then(Value::as_str) == Some("agent") {
                            Actor::Model
                        } else {
                            Actor::Human
                        };
                        let text = params["data"]
                            .get("message")
                            .and_then(Value::as_str)
                            .unwrap_or("marked a spot")
                            .to_string();
                        self.events.note_about(
                            by,
                            Some(instance_id.to_string()),
                            self.label_of(instance_id),
                            text,
                        );
                    }
                }
                self.notify_downstream(forwarded);
            }

            // Every progress notification is a heartbeat for the call it belongs to. A client's own
            // token rides through unchanged, so there is nothing to translate; one the orchestrator
            // minted for its heartbeat stops here.
            "notifications/progress" => {
                let token = message
                    .get("params")
                    .and_then(|params| params.get("progressToken"))
                    .cloned()
                    .unwrap_or(Value::Null);
                // Recorded before deciding whether to forward: a minted token's progress stops here,
                // and it is exactly the progress of calls the client did not ask to watch that a
                // person watching the orchestrator wants to see.
                if let Some(params) = message_params(&message) {
                    self.activity.progress(instance_id, params);
                }
                let forward = match self.registry.get(instance_id) {
                    Some(instance) => instance.note_progress(&token),
                    None => true,
                };
                if forward {
                    self.notify_downstream(message);
                }
            }

            other => {
                debug!(instance = %instance_id, label = %self.label_of(instance_id), method = %other, "dropped an instance notification")
            }
        }
    }
}

/// A task list as a model reads it: the plan and where it stands, without bookkeeping fields.
fn task_list_json(list: &TaskList) -> Value {
    let tasks: Vec<Value> = list
        .tasks
        .iter()
        .map(|task| {
            let mut entry = json!({ "id": task.id, "title": task.title, "status": task.status.name() });
            if let Some(note) = &task.note {
                entry["note"] = json!(note);
            }
            entry
        })
        .collect();
    let mut json = json!({
        "id": list.id,
        "title": list.title,
        "progress": list.progress(),
        "tasks": tasks,
    });
    if list.archived {
        json["archived"] = json!(true);
    }
    if !list.instances.is_empty() {
        json["instances"] = json!(list.instances);
    }
    json
}

/// `updates` from a tool call. A task id may arrive as a number; models write `"task": 3`.
fn parse_task_updates(raw: Option<&Value>) -> Result<Vec<TaskUpdate>, String> {
    let Some(items) = raw.and_then(Value::as_array) else {
        return Err("op 'update' needs 'updates': [{\"task\": \"1\", \"status\": \"done\"}].".into());
    };
    items
        .iter()
        .map(|item| {
            let task = match item.get("task") {
                Some(Value::String(id)) => id.clone(),
                Some(Value::Number(id)) => id.to_string(),
                _ => return Err("every update needs 'task', the task's id.".to_string()),
            };
            let status =
                match item.get("status").and_then(Value::as_str) {
                    None => None,
                    Some(name) => Some(Status::parse(name).ok_or_else(|| {
                        format!("'{name}' is not a status; use {}.", Status::NAMES.join(", "))
                    })?),
                };
            Ok(TaskUpdate {
                task,
                status,
                note: item.get("note").and_then(Value::as_str).map(str::to_string),
                title: item.get("title").and_then(Value::as_str).map(str::to_string),
            })
        })
        .collect()
}

/// Where a result's screenshot is: inline, or a file the game saved.
enum Screenshot {
    Inline(Vec<u8>),
    File(std::path::PathBuf),
}

/// The screenshot a result carries: an inline PNG image block first, else a `.png` path in its
/// structured content, which is how `client_screenshot` reports a capture it did not inline.
fn screenshot_in(result: &Value) -> Option<Screenshot> {
    use base64::Engine;
    let inline = result
        .get("content")
        .and_then(Value::as_array)
        .into_iter()
        .flatten()
        .find(|block| {
            block.get("type").and_then(Value::as_str) == Some("image")
                && block.get("mimeType").and_then(Value::as_str) == Some("image/png")
        })
        .and_then(|block| block.get("data").and_then(Value::as_str))
        .and_then(|data| base64::engine::general_purpose::STANDARD.decode(data).ok());
    if let Some(bytes) = inline {
        return Some(Screenshot::Inline(bytes));
    }
    // A copy saveTo wrote here first: a game's own path may be on another machine (#240).
    let structured = result.get("structuredContent");
    let path = structured
        .and_then(|content| content.get("savedTo"))
        .and_then(Value::as_str)
        .or_else(|| {
            structured
                .and_then(|content| content.get("path"))
                .and_then(Value::as_str)
        })
        .filter(|path| path.to_ascii_lowercase().ends_with(".png"))?;
    Some(Screenshot::File(std::path::PathBuf::from(path)))
}

/// At most `limit` characters, cut on a character boundary.
fn truncate_chars(text: &str, limit: usize) -> String {
    if text.chars().count() <= limit {
        return text.to_string();
    }
    let mut cut: String = text.chars().take(limit).collect();
    cut.push('…');
    cut
}

/// A message's `params`, if it has them.
fn message_params(message: &Value) -> Option<&Value> {
    message.get("params").filter(|params| params.is_object())
}

/// The first text block of a result, which for a tool error is the reason.
fn first_text(result: &Value) -> Option<&str> {
    result
        .get("content")
        .and_then(Value::as_array)?
        .iter()
        .find_map(|block| block.get("text").and_then(Value::as_str))
}

// ------------------------------------------------------------------
// Result shaping
// ------------------------------------------------------------------

/// Stamps a routed result with the instance that produced it.
///
/// Three places, and each earns its keep:
///
/// - `_meta` is the spec's own out-of-band slot, so a host can surface it without parsing text.
/// - A prefix on the first text block puts it in the model's transcript, which is the one that
///   matters — it is read on every subsequent turn, so a focus change a human made is impossible to
///   miss.
/// - `structuredContent`, but **only when the tool declares no output schema**. Adding a field to
///   structured content that a schema says is closed would fail validation in a strict client, and
///   turning a working tool into a validation error to add a convenience is a bad trade.
pub fn annotate_result(result: &mut Value, instance_id: &str, label: &str, declares_output_schema: bool) {
    let Some(result) = result.as_object_mut() else {
        return;
    };

    let meta = result.entry("_meta").or_insert_with(|| json!({}));
    if let Some(meta) = meta.as_object_mut() {
        meta.insert(
            "mcmcp/instance".into(),
            json!({ "id": instance_id, "label": label }),
        );
    }

    if !declares_output_schema
        && let Some(structured) = result.get_mut("structuredContent").and_then(Value::as_object_mut)
    {
        structured.insert("instance".into(), json!(instance_id));
    }

    let banner = format!("[{label} · {instance_id}]");
    match result.get_mut("content").and_then(Value::as_array_mut) {
        Some(content) => {
            let first_text = content
                .iter_mut()
                .find(|item| item.get("type").and_then(Value::as_str) == Some("text"));
            match first_text {
                Some(item) => {
                    let existing = item.get("text").and_then(Value::as_str).unwrap_or("").to_string();
                    item["text"] = json!(format!("{banner}\n{existing}"));
                }
                // Content with no text at all — an image-only screenshot result. It still needs to
                // say where it came from, and a model comparing two games' screenshots needs it most.
                None => content.insert(0, json!({ "type": "text", "text": banner })),
            }
        }
        None => {
            result.insert("content".into(), json!([{ "type": "text", "text": banner }]));
        }
    }
}

/// Adds the process identity to the `_meta` instance stamp.
///
/// In `_meta` rather than the banner: it is for a client or a script to compare, and the banner is
/// paid for in a model's context on every call. The human-readable signal is the warning line a
/// process change adds.
pub fn stamp_process(result: &mut Value, pid: Option<i64>, started_at: Option<&str>) {
    if let Some(stamp) = result
        .pointer_mut("/_meta/mcmcp~1instance")
        .and_then(Value::as_object_mut)
    {
        stamp.insert("pid".into(), json!(pid));
        stamp.insert("startedAt".into(), json!(started_at));
    }
}

/// Puts a line directly under the instance banner of a stamped result.
///
/// Under it rather than above, so the first thing in every result is still which instance produced
/// it.
pub fn insert_after_banner(result: &mut Value, line: &str) {
    let Some(item) = result
        .get_mut("content")
        .and_then(Value::as_array_mut)
        .and_then(|content| {
            content
                .iter_mut()
                .find(|item| item.get("type").and_then(Value::as_str) == Some("text"))
        })
    else {
        return;
    };
    let existing = item.get("text").and_then(Value::as_str).unwrap_or("").to_string();
    item["text"] = json!(match existing.split_once('\n') {
        Some((banner, rest)) => format!("{banner}\n{line}\n{rest}"),
        None => format!("{existing}\n{line}"),
    });
}

/// The valid name an unknown one was most likely meant to be.
///
/// Case, underscores and hyphens are ignored first — `world_type` for `worldType` is the mistake
/// that happens — then a small edit distance catches typos. Nothing is suggested past that: a wrong
/// suggestion is worse than none.
pub fn closest_name<'a>(unknown: &str, valid: &'a [String]) -> Option<&'a str> {
    let fold = |text: &str| {
        text.chars()
            .filter(|c| *c != '_' && *c != '-')
            .flat_map(char::to_lowercase)
            .collect::<String>()
    };
    let target = fold(unknown);
    if let Some(exact) = valid.iter().find(|name| fold(name) == target) {
        return Some(exact);
    }
    valid
        .iter()
        .map(|name| (edit_distance(&fold(name), &target), name))
        .filter(|(distance, name)| *distance <= 2.max(name.len() / 4))
        .min_by_key(|(distance, _)| *distance)
        .map(|(_, name)| name.as_str())
}

fn edit_distance(a: &str, b: &str) -> usize {
    let b: Vec<char> = b.chars().collect();
    let mut row: Vec<usize> = (0..=b.len()).collect();
    for (i, ca) in a.chars().enumerate() {
        let mut previous = row[0];
        row[0] = i + 1;
        for (j, cb) in b.iter().enumerate() {
            let above = row[j + 1];
            row[j + 1] = (above + 1).min(row[j] + 1).min(previous + usize::from(ca != *cb));
            previous = above;
        }
    }
    row[b.len()]
}

/// One instance's answer to a fanned-out call, or why it has none.
pub struct FanOutAnswer {
    pub label: String,
    pub id: String,
    pub outcome: std::result::Result<Value, String>,
}

/// Merges the answers to an `instance: "*"` call into one result.
///
/// The text blocks are every instance's own, each under a banner naming it. `structuredContent` is
/// `{"byInstance": {...}}` — **but only when that is the whole answer.** A client may read
/// `structuredContent` in place of the text, and some do, so a `byInstance` holding less than the
/// text does is how an answer goes missing: a log read or a chat read is text alone, and fanned out
/// it used to come back as `{"byInstance": {"alpha": null}}` with the lines thrown away.
///
/// A refusal is the one text-only answer that can be carried across, as `{"error": ...}`, and it is
/// worth doing: a client-only tool fanned out over a client and a server is the ordinary case, and
/// it should not cost the client's structured answer.
pub fn combine_fan_out(answers: Vec<FanOutAnswer>) -> Value {
    let mut content = Vec::new();
    let mut structured = Map::new();
    let mut any_error = false;
    let mut all_structured = true;

    for answer in answers {
        let FanOutAnswer { label, id, outcome } = answer;
        match outcome {
            Ok(result) => {
                let is_error = result.get("isError").and_then(Value::as_bool).unwrap_or(false);
                any_error |= is_error;

                let items = result.get("content").and_then(Value::as_array);
                if let Some(items) = items {
                    content.push(json!({ "type": "text", "text": format!("[{label} · {id}]") }));
                    content.extend(items.iter().cloned());
                }

                match result.get("structuredContent") {
                    Some(value) if !value.is_null() => {
                        structured.insert(id, value.clone());
                    }
                    _ if is_error => {
                        let message = items
                            .into_iter()
                            .flatten()
                            .filter_map(|item| item.get("text").and_then(Value::as_str))
                            .collect::<Vec<_>>()
                            .join("\n");
                        structured.insert(id, json!({ "error": message }));
                    }
                    _ => all_structured = false,
                }
            }
            Err(error) => {
                any_error = true;
                content.push(json!({
                    "type": "text",
                    "text": format!("[{label} · {id}] did not answer: {error}"),
                }));
                structured.insert(id, json!({ "error": error }));
            }
        }
    }

    let mut combined = json!({ "content": content, "isError": any_error });
    if all_structured {
        combined["structuredContent"] = json!({ "byInstance": Value::Object(structured) });
    }
    combined
}

/// The sentence to add when a resource URI did not resolve.
///
/// Behind one confusing case: a URI that was never qualified does not *fail* to parse. Through this
/// orchestrator every resource names its instance first, so `minecraft://game/mods` reads as
/// instance `game` — and reporting only "instance 'game' is not connected" sends whoever is reading
/// off looking for a game they never had. Saying what the URIs look like here costs one line and
/// resolves both readings.
fn unqualified_uri_help(uri: &str) -> String {
    format!(
        "Through this orchestrator every resource URI names its instance first, like \
         minecraft://<instance>/game/mods — '{uri}' may be an unqualified URI from a single \
         instance. Call resources/list to see the current ones."
    )
}

/// How large `value` is on the wire, without building a copy of it to find out.
///
/// The obvious `to_string(&value).len()` would allocate the whole payload a second time, and the
/// payloads worth measuring are exactly the ones where that hurts — a region read or a log tail is
/// tens of kilobytes, and it is serialised again a moment later on its way downstream. Serialising
/// into a sink that counts and keeps nothing costs the traversal and no memory.
fn wire_bytes(value: &Value) -> usize {
    /// Counts what is written to it and discards it.
    struct Counter(usize);

    impl std::io::Write for Counter {
        fn write(&mut self, buffer: &[u8]) -> std::io::Result<usize> {
            self.0 += buffer.len();
            Ok(buffer.len())
        }

        fn flush(&mut self) -> std::io::Result<()> {
            Ok(())
        }
    }

    let mut counter = Counter(0);
    // A Value that came off the wire cannot fail to go back onto it, so a failure here is not
    // worth propagating through every call site; it would only mean an event says 0.
    match serde_json::to_writer(&mut counter, value) {
        Ok(()) => counter.0,
        Err(_) => 0,
    }
}

/// How long a call waits for a just-linked game's catalogue before deciding what it offers.
const CATALOGUE_WAIT: std::time::Duration = std::time::Duration::from_secs(10);

/// Room left in a link frame for the JSON-RPC envelope around a call's params.
const FRAME_OVERHEAD: usize = 256;

/// Why a call too large for one link frame was not sent, and how to split it.
fn oversized_call_message(tool: &str, bytes: usize) -> String {
    let limit = crate::link::framing::MAX_FRAME_BYTES;
    let hint = if tool == "server_set_blocks" {
        " A list entry is about 75 bytes, so list mode fits about 50,000 placements a call; mode \
         'palette' packs a cell into a few bytes and fits far more."
    } else {
        ""
    };
    format!(
        "This call is {bytes} bytes, over the {limit} one message to a game may be, so nothing was \
         sent. Split it into smaller calls.{hint}"
    )
}

/// What a `pendingApproval` entry says the person can run to pre-approve its kind (#155). Short: it
/// is read into a model's context every time the roster is.
///
/// A game in an agent worktree is pointed at the worktrees folder, which covers its siblings too;
/// any other at its own folder.
fn pending_hint(game_directory: Option<&str>) -> String {
    let root = game_directory.map(|directory| {
        let in_worktree = directory
            .replace('\\', "/")
            .to_lowercase()
            .contains("/.claude/worktrees/");
        match crate::trust::worktrees_root(directory) {
            Some(root) if in_worktree => root,
            _ => directory.to_string(),
        }
    });
    match root {
        Some(root) => format!("to pre-approve: mcmcp-orchestrator trust-root \"{root}\""),
        None => "to pre-approve: mcmcp-orchestrator trust-root <dir>".to_string(),
    }
}

/// A successful response carrying a failure the model must read.
/// Whether a call asked to stay out of the event log and activity view, and may: see [`QUIET_META_KEY`].
pub fn is_quiet_call(name: &str, params: &Value) -> bool {
    name == EVENTS_WAIT_TOOL
        && params
            .get("_meta")
            .and_then(|meta| meta.get(QUIET_META_KEY))
            .and_then(Value::as_bool)
            == Some(true)
}

pub fn tool_error(message: &str) -> Value {
    json!({
        "content": [{ "type": "text", "text": message }],
        "isError": true,
    })
}

/// A call that never reached a game, or lost it on the way: no game by that name, none connected,
/// the link gone. Marked, so the orchestrator's own callers (pipelines) can wait for the game to come
/// back rather than matching on words a tool's own errors could also use.
///
/// `reason` is `none`, `unknown`, `disconnected`, `unreachable` or `incomplete` (the link dropped
/// while the call ran, so whether it took effect is unknown).
pub fn addressing_error(message: &str, reason: &str) -> Value {
    json!({
        "content": [{ "type": "text", "text": message }],
        "isError": true,
        "structuredContent": { "addressing": { "reason": reason } },
    })
}

/// The orchestrator's own tools' results, in the same shape the mod's `ToolResult.structured` uses.
///
/// Compact rather than pretty for the reason given there: this text block is read into a model's
/// context and billed on every call, and pretty-printing buys readability nobody is present to use.
/// `mcmcp_read_logs` and `mcmcp_compare_instances` are the ones that make it matter — both return
/// arrays whose every element the pretty printer would put on its own indented line.
fn structured_result(value: Value) -> Value {
    json!({
        "content": [{ "type": "text", "text": serde_json::to_string(&value).unwrap_or_default() }],
        "structuredContent": value,
        "isError": false,
    })
}

/// A stable string key for a JSON-RPC id, which may be a string or a number.
fn id_key(id: &Value) -> String {
    match id {
        Value::String(text) => text.clone(),
        other => other.to_string(),
    }
}

/// The `[HH:MM:SS]` a Minecraft log line opens with, if it has one.
///
/// Used only for ordering, so the date is irrelevant: every line being merged came from the same
/// session within seconds of the others. Returned as a string because that is all the comparison
/// needs, and parsing it into a time would invite a timezone question nobody asked.
fn leading_timestamp(line: &str) -> Option<String> {
    let rest = line.strip_prefix('[')?;
    let (stamp, _) = rest.split_once(']')?;
    // "12:34:56" — the shape, not just the length, so an ordinary bracketed word is not mistaken
    // for a timestamp.
    let bytes = stamp.as_bytes();
    if bytes.len() == 8 && bytes[2] == b':' && bytes[5] == b':' {
        let digits = [0, 1, 3, 4, 6, 7]
            .iter()
            .all(|index| bytes[*index].is_ascii_digit());
        if digits {
            return Some(stamp.to_string());
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    use crate::instance::Catalogue;
    use crate::instance::{Instance, InstanceInfo, UpstreamEvent};
    use crate::link::protocol::Side;
    use crate::registry::Registry;
    use crate::store::ApprovalStore;
    use std::sync::Arc;

    fn router_with(instance_id: &str) -> (Arc<Router>, Arc<Instance>, tokio::sync::mpsc::Receiver<Value>) {
        router_with_thumbnails(instance_id, None)
    }

    fn router_with_thumbnails(
        instance_id: &str,
        thumbnails: Option<std::path::PathBuf>,
    ) -> (Arc<Router>, Arc<Instance>, tokio::sync::mpsc::Receiver<Value>) {
        let (sender, outbound) = tokio::sync::mpsc::channel(8);
        let instance = Arc::new(Instance::new(
            InstanceInfo {
                id: instance_id.into(),
                approval_id: instance_id.into(),
                label: instance_id.into(),
                side: Side::Client,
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
        let registry = Arc::new(Registry::new());
        registry.insert(Arc::clone(&instance));
        let mut router = Router::new(
            registry,
            Arc::new(Mutex::new(ApprovalStore::load("unused-in-tests.json").unwrap())),
        );
        if let Some(directory) = thumbnails {
            router = router.with_thumbnails(directory);
        }
        (Arc::new(router), instance, outbound)
    }

    async fn declare_client_capabilities(router: &Router, capabilities: Value) {
        router
            .handle(json!({
                "jsonrpc": "2.0", "id": 1, "method": "initialize",
                "params": { "protocolVersion": "2025-06-18", "capabilities": capabilities },
            }))
            .await;
    }

    #[tokio::test]
    async fn an_instance_that_never_loaded_a_catalogue_cannot_empty_the_tool_surface() {
        // The regression: an instance is registered as soon as its link is up, before it has been
        // asked what it can do. One whose bootstrap was still retrying contributed an empty
        // catalogue to the aggregate — and because the aggregate is cached, that emptiness replaced
        // the surface every previous session had, on disk. A game coming up wiped the tool list
        // instead of merely not adding to it yet.
        let (router, alpha, _outbound) = router_with("alpha");
        alpha.set_catalogue(Catalogue {
            tools: vec![json!({"name": "client_move", "description": "move"})],
            ..Catalogue::default()
        });
        let listed = router
            .handle(json!({"jsonrpc": "2.0", "id": 1, "method": "tools/list"}))
            .await
            .expect("tools/list answers");
        let names = tool_names(&listed);
        assert!(
            names.iter().any(|name| name.contains("client_move")),
            "a ready instance contributes its tools: {names:?}"
        );

        // alpha goes away and a fresh link arrives that has not been asked anything yet.
        router.registry.remove("alpha", &alpha);
        let (sender, _beta_outbound) = tokio::sync::mpsc::channel(8);
        let beta = Arc::new(Instance::new(
            InstanceInfo {
                id: "beta".into(),
                approval_id: "beta".into(),
                label: "beta".into(),
                side: Side::Client,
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
        assert!(!beta.is_ready());
        router.registry.insert(beta);

        let listed = router
            .handle(json!({"jsonrpc": "2.0", "id": 2, "method": "tools/list"}))
            .await
            .expect("tools/list answers");
        let names = tool_names(&listed);
        assert!(
            names.iter().any(|name| name.contains("client_move")),
            "the cached surface must survive a link that is still coming up: {names:?}"
        );
    }

    #[tokio::test]
    async fn a_call_to_a_game_whose_catalogue_is_still_coming_waits_for_it() {
        let (router, alpha, mut outbound) = router_with("alpha");
        assert!(!alpha.is_ready());
        let arriving = Arc::clone(&alpha);
        let instance_side = tokio::spawn(async move {
            tokio::time::sleep(std::time::Duration::from_millis(150)).await;
            arriving.set_catalogue(Catalogue {
                tools: vec![json!({ "name": "server_run_command", "description": "run" })],
                ..Catalogue::default()
            });
            let request = outbound
                .recv()
                .await
                .expect("the call is forwarded once the tools are known");
            arriving.complete(json!({
                "jsonrpc": "2.0",
                "id": jsonrpc::id_of(&request).unwrap(),
                "result": { "content": [{ "type": "text", "text": "ran" }], "isError": false },
            }));
        });
        let result = call(
            &router,
            json!({ "name": "server_run_command", "command": "say hi" }),
        )
        .await;
        instance_side.await.unwrap();
        assert_eq!(result["isError"], false, "{result}");
    }

    #[tokio::test]
    async fn a_call_too_large_for_the_link_is_refused_in_words_and_never_sent() {
        let (router, alpha, mut outbound) = router_with("alpha");
        alpha.set_catalogue(Catalogue {
            tools: vec![json!({ "name": "server_set_blocks", "description": "write" })],
            ..Catalogue::default()
        });
        let entry = json!({ "x": 1000, "y": 100, "z": -1000, "block": "minecraft:stone", "metadata": 0 });
        let blocks = vec![entry; 100_000];
        let result = call(&router, json!({ "name": "server_set_blocks", "blocks": blocks })).await;
        assert_eq!(result["isError"], true, "{result}");
        let text = text_of(&result);
        assert!(
            text.contains("nothing was sent") && text.contains("palette"),
            "{text}"
        );
        assert!(outbound.try_recv().is_err(), "an oversized call reached the link");
        drop(alpha);
    }

    #[tokio::test]
    async fn a_call_without_a_progress_token_gets_one_whose_progress_stays_in_the_orchestrator() {
        // The heartbeat that lets a 240 s client_wait outlive REQUEST_TIMEOUT. The client never
        // asked for progress, so the notifications that keep the call alive must not reach it.
        let (router, alpha, mut outbound) = router_with("alpha");
        alpha.set_catalogue(Catalogue {
            tools: vec![json!({
                "name": "client_wait", "description": "wait",
                "annotations": { "readOnlyHint": true },
            })],
            ..Catalogue::default()
        });
        router
            .handle_upstream(UpstreamEvent::Connected {
                instance: "alpha".into(),
            })
            .await;
        let mut downstream = router.subscribe_downstream();
        while downstream.try_recv().is_ok() {}

        let answering = Arc::clone(&alpha);
        let heartbeat_router = Arc::clone(&router);
        let instance_side = tokio::spawn(async move {
            let request = outbound.recv().await.expect("the call is forwarded");
            let token = request["params"]["_meta"]["progressToken"].clone();
            assert!(
                token
                    .as_str()
                    .is_some_and(|token| token.starts_with("orch-progress-")),
                "a minted token: {request}"
            );
            heartbeat_router
                .handle_upstream(UpstreamEvent::Notification {
                    instance: "alpha".into(),
                    message: json!({
                        "jsonrpc": "2.0", "method": "notifications/progress",
                        "params": { "progressToken": token, "progress": 5000, "total": 240000 },
                    }),
                })
                .await;
            answering.complete(json!({
                "jsonrpc": "2.0",
                "id": jsonrpc::id_of(&request).unwrap(),
                "result": { "content": [{ "type": "text", "text": "Waited." }], "isError": false },
            }));
        });

        let result = call(&router, json!({"name": "client_wait", "ticks": 4800})).await;
        instance_side.await.unwrap();
        assert_eq!(result["isError"], false, "{result}");
        while let Ok(message) = downstream.try_recv() {
            assert_ne!(
                jsonrpc::method_of(&message),
                Some("notifications/progress"),
                "the orchestrator's own heartbeat reached the client: {message}"
            );
        }
    }

    #[tokio::test]
    async fn a_running_call_shows_its_progress_in_activity_and_its_failure_once_it_ends() {
        // The progress of a call the client did not ask to watch stops in the orchestrator. It must
        // still reach Activity: that is the progress a person watching the app wants to see.
        let (router, alpha, mut outbound) = router_with("alpha");
        alpha.set_catalogue(Catalogue {
            tools: vec![json!({ "name": "client_sequence", "description": "steps" })],
            ..Catalogue::default()
        });
        router
            .handle_upstream(UpstreamEvent::Connected {
                instance: "alpha".into(),
            })
            .await;

        let answering = Arc::clone(&alpha);
        let game_router = Arc::clone(&router);
        let instance_side = tokio::spawn(async move {
            let request = outbound.recv().await.expect("the call is forwarded");
            let token = request["params"]["_meta"]["progressToken"].clone();
            game_router
                .handle_upstream(UpstreamEvent::Notification {
                    instance: "alpha".into(),
                    message: json!({
                        "jsonrpc": "2.0", "method": "notifications/progress",
                        "params": { "progressToken": token, "progress": 12, "total": 40,
                                    "message": "client_look" },
                    }),
                })
                .await;
            let running = game_router.activity().snapshot(None).running;
            assert_eq!(running.len(), 1, "{running:?}");
            assert_eq!(running[0].tool, "client_sequence");
            let progress = running[0].progress.clone().expect("progress was recorded");
            assert_eq!((progress.progress, progress.total), (12.0, Some(40.0)));
            assert_eq!(progress.message.as_deref(), Some("client_look"));

            answering.complete(json!({
                "jsonrpc": "2.0",
                "id": jsonrpc::id_of(&request).unwrap(),
                "result": { "content": [{ "type": "text", "text": "Step 12 failed." }],
                            "isError": true },
            }));
        });

        call(&router, json!({"name": "client_sequence", "steps": []})).await;
        instance_side.await.unwrap();

        let snapshot = router.activity().snapshot(Some("alpha"));
        assert!(snapshot.running.is_empty());
        let finished = &snapshot.recent[0];
        assert_eq!(finished.outcome, crate::activity::Outcome::Error);
        assert_eq!(finished.error.as_deref(), Some("Step 12 failed."));
        assert_eq!(finished.last_progress.as_ref().map(|p| p.progress), Some(12.0));
    }

    #[tokio::test]
    async fn a_model_keeps_a_task_list_through_mcmcp_tasks() {
        let (router, _alpha, _outbound) = router_with("alpha");
        let created = call(
            &router,
            json!({ "name": "mcmcp_tasks", "op": "create", "title": "Signal tests",
                    "tasks": ["place signals", "test each", "write it up"],
                    "instances": ["alpha"] }),
        )
        .await;
        assert_eq!(created["isError"], false, "{created}");
        assert_eq!(created["structuredContent"]["id"], "signal-tests");
        assert_eq!(created["structuredContent"]["progress"], "0/3 done");

        // A task id as a number, the way models write it, and a status in their words.
        let updated = call(
            &router,
            json!({ "name": "mcmcp_tasks", "op": "update", "list": "Signal tests",
                    "updates": [{ "task": 1, "status": "completed" },
                                { "task": "2", "status": "doing", "note": "3 of 8" }] }),
        )
        .await;
        assert_eq!(updated["isError"], false, "{updated}");
        assert_eq!(updated["structuredContent"]["progress"], "1/3 done");
        assert_eq!(updated["structuredContent"]["tasks"][1]["note"], "3 of 8");

        let listed = call(&router, json!({ "name": "mcmcp_tasks" })).await;
        let summary = &listed["structuredContent"]["lists"][0];
        assert_eq!(summary["current"]["title"], "test each");
        assert_eq!(summary["instances"], json!(["alpha"]));

        call(
            &router,
            json!({ "name": "mcmcp_tasks", "op": "archive", "list": "signal-tests" }),
        )
        .await;
        let after = call(&router, json!({ "name": "mcmcp_tasks" })).await;
        assert_eq!(after["structuredContent"]["lists"], json!([]));

        // The person watching sees each change in the log.
        let notes: Vec<String> = router
            .events()
            .slice(&crate::events::Filter::default(), 50)
            .iter()
            .map(|event| event.summary())
            .collect();
        assert!(
            notes.iter().any(|note| note.contains("1 done, 2 doing")),
            "{notes:?}"
        );
    }

    #[tokio::test]
    async fn a_game_is_told_its_current_task_once_per_change() {
        let (router, alpha, mut outbound) = router_with("alpha");
        call(
            &router,
            json!({ "name": "mcmcp_tasks", "op": "create", "title": "Job",
                    "tasks": ["first", "second"], "instances": ["alpha"] }),
        )
        .await;
        router.announce_tasks().await;
        let frame = outbound.recv().await.expect("an activity frame");
        assert_eq!(frame["type"], "activity");
        assert_eq!(frame["task"]["title"], "first");
        assert_eq!(frame["task"]["progress"], "0/2 done");

        // Unchanged: nothing more is sent.
        router.announce_tasks().await;
        assert!(outbound.try_recv().is_err());

        call(
            &router,
            json!({ "name": "mcmcp_tasks", "op": "update", "list": "job",
                    "updates": [{ "task": "1", "status": "done" }, { "task": "2", "status": "doing" }] }),
        )
        .await;
        router.announce_tasks().await;
        let frame = outbound.recv().await.expect("a changed frame");
        assert_eq!(
            (frame["task"]["title"].as_str(), frame["task"]["status"].as_str()),
            (Some("second"), Some("doing"))
        );

        // Archived: the game is told to clear it.
        call(
            &router,
            json!({ "name": "mcmcp_tasks", "op": "archive", "list": "job" }),
        )
        .await;
        router.announce_tasks().await;
        assert_eq!(
            outbound.recv().await.expect("a clearing frame")["task"],
            Value::Null
        );
        drop(alpha);
    }

    #[tokio::test]
    async fn a_list_created_without_instances_is_tied_to_the_focused_game() {
        let (router, alpha, mut outbound) = router_with("alpha");
        call(
            &router,
            json!({ "name": "mcmcp_tasks", "op": "create", "title": "Unnamed", "tasks": ["one"] }),
        )
        .await;
        assert_eq!(
            router.tasks().get("unnamed").unwrap().instances,
            vec!["alpha".to_string()]
        );
        router.announce_tasks().await;
        assert_eq!(
            outbound.recv().await.expect("an activity frame")["task"]["title"],
            "one"
        );
        drop(alpha);
    }

    #[tokio::test]
    async fn a_finished_list_clears_the_game_line_rather_than_reviving_an_older_one() {
        let (router, alpha, mut outbound) = router_with("alpha");
        call(
            &router,
            json!({ "name": "mcmcp_tasks", "op": "create", "title": "Abandoned",
                    "tasks": ["left doing"], "instances": ["alpha"] }),
        )
        .await;
        call(
            &router,
            json!({ "name": "mcmcp_tasks", "op": "update", "list": "abandoned",
                    "updates": [{ "task": "1", "status": "doing" }] }),
        )
        .await;
        // The newer list must be newer by the clock, which orders lists.
        tokio::time::sleep(std::time::Duration::from_millis(5)).await;
        call(
            &router,
            json!({ "name": "mcmcp_tasks", "op": "create", "title": "Current",
                    "tasks": ["only"], "instances": ["alpha"] }),
        )
        .await;
        router.announce_tasks().await;
        assert_eq!(
            outbound.recv().await.expect("an activity frame")["task"]["title"],
            "only"
        );

        call(
            &router,
            json!({ "name": "mcmcp_tasks", "op": "update", "list": "current",
                    "updates": [{ "task": "1", "status": "done" }] }),
        )
        .await;
        router.announce_tasks().await;
        assert_eq!(
            outbound.recv().await.expect("a clearing frame")["task"],
            Value::Null
        );
        drop(alpha);
    }

    #[tokio::test]
    async fn a_task_list_mistake_is_a_tool_error_that_says_what_to_do() {
        let (router, _alpha, _outbound) = router_with("alpha");
        let missing = call(&router, json!({ "name": "mcmcp_tasks", "op": "get" })).await;
        assert_eq!(missing["isError"], true);
        assert!(
            missing["content"][0]["text"]
                .as_str()
                .unwrap()
                .contains("needs 'list'")
        );

        let status = call(
            &router,
            json!({ "name": "mcmcp_tasks", "op": "update", "list": "x",
                    "updates": [{ "task": "1", "status": "finished" }] }),
        )
        .await;
        assert!(
            status["content"][0]["text"]
                .as_str()
                .unwrap()
                .contains("not a status")
        );

        let deletion = call(
            &router,
            json!({ "name": "mcmcp_tasks", "op": "delete", "list": "x" }),
        )
        .await;
        assert_eq!(
            deletion["isError"], true,
            "a model cannot delete a list: {deletion}"
        );
    }

    #[tokio::test]
    async fn a_screenshot_a_call_returns_is_kept_as_a_thumbnail_named_in_its_event() {
        use base64::Engine;
        let directory = std::env::temp_dir().join(format!("mcmcp-router-thumbs-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&directory);
        let (router, alpha, mut outbound) = router_with_thumbnails("alpha", Some(directory.clone()));
        alpha.set_catalogue(Catalogue {
            tools: vec![json!({ "name": "client_screenshot", "description": "shoot" })],
            ..Catalogue::default()
        });
        router
            .handle_upstream(UpstreamEvent::Connected {
                instance: "alpha".into(),
            })
            .await;

        let mut frame = Vec::new();
        {
            let mut encoder = png::Encoder::new(&mut frame, 640, 360);
            encoder.set_color(png::ColorType::Rgb);
            encoder.set_depth(png::BitDepth::Eight);
            encoder
                .write_header()
                .unwrap()
                .write_image_data(&vec![90u8; 640 * 360 * 3])
                .unwrap();
        }
        let data = base64::engine::general_purpose::STANDARD.encode(&frame);
        let answering = Arc::clone(&alpha);
        let game = tokio::spawn(async move {
            let request = outbound.recv().await.expect("the call is forwarded");
            answering.complete(json!({
                "jsonrpc": "2.0",
                "id": jsonrpc::id_of(&request).unwrap(),
                "result": { "content": [
                    { "type": "text", "text": "Screenshot saved." },
                    { "type": "image", "mimeType": "image/png", "data": data },
                ], "isError": false },
            }));
        });
        call(&router, json!({ "name": "client_screenshot" })).await;
        game.await.unwrap();

        let events = router.events().slice(&crate::events::Filter::default(), 50);
        let name = events
            .iter()
            .find_map(|event| match &event.kind {
                EventKind::ToolCall { thumbnail, .. } => thumbnail.clone(),
                _ => None,
            })
            .expect("the call's event names a thumbnail");
        // Written off the call's path, so give it a moment.
        let path = directory.join(&name);
        for _ in 0..100 {
            if path.exists() {
                break;
            }
            tokio::time::sleep(std::time::Duration::from_millis(20)).await;
        }
        let saved = png::Decoder::new(std::fs::File::open(&path).expect("the thumbnail was written"))
            .read_info()
            .unwrap();
        assert_eq!((saved.info().width, saved.info().height), (320, 180));
        let _ = std::fs::remove_dir_all(&directory);
    }

    #[tokio::test]
    async fn a_mark_made_in_the_game_is_recorded_as_the_persons() {
        let (router, _alpha, _outbound) = router_with("alpha");
        router
            .handle_upstream(UpstreamEvent::Notification {
                instance: "alpha".into(),
                message: json!({
                    "jsonrpc": "2.0", "method": "notifications/message",
                    "params": { "level": "notice", "logger": "mcmcp.marks", "data": {
                        "message": "Marked 1 64 2 (minecraft:stone): the broken signal",
                        "mark": { "id": "m1", "x": 1, "y": 64, "z": 2, "by": "player" },
                    } },
                }),
            })
            .await;
        let events = router.events().slice(&crate::events::Filter::default(), 10);
        let note = events.last().expect("the mark is in the log");
        assert_eq!(note.actor, Actor::Human);
        assert!(note.summary().contains("the broken signal"));
        assert_eq!(
            router.activity().logs("alpha")[0].text,
            "Marked 1 64 2 (minecraft:stone): the broken signal"
        );
    }

    #[tokio::test]
    async fn a_game_log_message_is_kept_for_its_instance() {
        let (router, _alpha, _outbound) = router_with("alpha");
        router
            .handle_upstream(UpstreamEvent::Notification {
                instance: "alpha".into(),
                message: json!({
                    "jsonrpc": "2.0", "method": "notifications/message",
                    "params": { "level": "warning", "logger": "mcmcp.client",
                                "data": "step 3 failed" },
                }),
            })
            .await;
        let logs = router.activity().logs("alpha");
        assert_eq!(logs.len(), 1);
        assert_eq!(logs[0].text, "step 3 failed");
        assert_eq!(logs[0].logger.as_deref(), Some("alpha/mcmcp.client"));
    }

    fn tool_names(response: &Value) -> Vec<String> {
        response["result"]["tools"]
            .as_array()
            .expect("tools is an array")
            .iter()
            .filter_map(|tool| tool.get("name").and_then(Value::as_str))
            .map(str::to_string)
            .collect()
    }

    #[tokio::test]
    async fn a_relaunched_game_with_the_same_tools_does_not_invalidate_the_clients_catalogue() {
        // The cost this guards is invisible from here and large. A `list_changed` makes the host
        // re-read tools/list and swap ~49 tool definitions — some 15k tokens — into the prompt it
        // sends for every later turn, discarding its prompt cache and re-billing the conversation so
        // far. Announcing on every connect charged that to the one loop the orchestrator exists to
        // serve: relaunching a dev client over and over, each time with a byte-identical catalogue.
        let (router, alpha, _outbound) = router_with("alpha");
        alpha.set_catalogue(Catalogue {
            tools: vec![json!({"name": "client_move", "description": "move"})],
            ..Catalogue::default()
        });

        // The first connect has no cached surface to compare against and must announce.
        router
            .handle_upstream(UpstreamEvent::Connected {
                instance: "alpha".into(),
            })
            .await;
        let mut downstream = router.subscribe_downstream();

        // A relaunch: the same instance, the same tools, the same focus.
        router
            .handle_upstream(UpstreamEvent::Disconnected {
                instance: "alpha".into(),
            })
            .await;
        router
            .handle_upstream(UpstreamEvent::Connected {
                instance: "alpha".into(),
            })
            .await;

        let mut announced = Vec::new();
        while let Ok(message) = downstream.try_recv() {
            if let Some(method) = jsonrpc::method_of(&message)
                && method.ends_with("list_changed")
            {
                announced.push(method.to_string());
            }
        }
        assert!(
            announced.is_empty(),
            "nothing about the surface moved, but it announced: {announced:?}"
        );
    }

    /// One endpoint of a game, answering every tools/call it receives with where it ran.
    fn endpoint(
        id: &str,
        game: &str,
        side: Side,
        tools: &[&str],
        pid: i64,
        game_directory: Option<&str>,
    ) -> Arc<Instance> {
        endpoint_via(id, game, side, tools, pid, game_directory, None)
    }

    fn endpoint_via(
        id: &str,
        game: &str,
        side: Side,
        tools: &[&str],
        pid: i64,
        game_directory: Option<&str>,
        via: Option<&str>,
    ) -> Arc<Instance> {
        let (sender, mut outbound) = tokio::sync::mpsc::channel::<Value>(8);
        let instance = Arc::new(Instance::new(
            InstanceInfo {
                id: id.into(),
                approval_id: game.into(),
                label: game.into(),
                side,
                game_directory: game_directory.map(str::to_string),
                mod_version: "test".into(),
                minecraft_version: "1.12.2".into(),
                endpoint_url: None,
                pid: Some(pid),
                started_at: Some(format!("start-{pid}")),
                via: via.map(str::to_string),
            },
            sender,
        ));
        instance.set_catalogue(Catalogue {
            tools: tools
                .iter()
                .map(|name| {
                    let destructive = name.starts_with("server_");
                    json!({
                        "name": name,
                        "description": name,
                        "annotations": { "readOnlyHint": !destructive, "destructiveHint": destructive },
                    })
                })
                .collect(),
            ..Catalogue::default()
        });
        let answering = Arc::clone(&instance);
        let ran_on = id.to_string();
        tokio::spawn(async move {
            while let Some(request) = outbound.recv().await {
                if let Some(request_id) = jsonrpc::id_of(&request) {
                    answering.complete(json!({
                        "jsonrpc": "2.0",
                        "id": request_id,
                        "result": {
                            "content": [{ "type": "text", "text": format!("ran on {ran_on}") }],
                            "isError": false,
                            // What the game was told about the caller, for the tests that check it.
                            "echoedCaller": request["params"]["_meta"][crate::caller::META_KEY].clone(),
                        },
                    }));
                }
            }
        });
        instance
    }

    async fn router_of(endpoints: &[Arc<Instance>]) -> Arc<Router> {
        let registry = Arc::new(Registry::new());
        let router = Arc::new(Router::new(
            Arc::clone(&registry),
            Arc::new(Mutex::new(ApprovalStore::load("unused-in-tests.json").unwrap())),
        ));
        for endpoint in endpoints {
            registry.insert(Arc::clone(endpoint));
            router
                .handle_upstream(UpstreamEvent::Connected {
                    instance: endpoint.id(),
                })
                .await;
        }
        router
    }

    /// Calls `name` with `_meta`, has the game answer, and returns what the game was sent.
    async fn call_answered(
        router: &Arc<Router>,
        alpha: &Arc<Instance>,
        outbound: &mut tokio::sync::mpsc::Receiver<Value>,
        name: &str,
        meta: Value,
    ) -> Value {
        let calling = {
            let router = Arc::clone(router);
            let name = name.to_string();
            tokio::spawn(async move {
                router
                    .handle(json!({
                        "jsonrpc": "2.0", "id": "q1", "method": "tools/call",
                        "params": { "name": name, "arguments": {}, "_meta": meta },
                    }))
                    .await
            })
        };
        let request = outbound.recv().await.expect("the call is forwarded");
        alpha.complete(json!({
            "jsonrpc": "2.0",
            "id": jsonrpc::id_of(&request).unwrap(),
            "result": { "content": [{ "type": "text", "text": "{}" }], "isError": false },
        }));
        calling.await.unwrap().expect("an answer");
        request
    }

    /// Answers one forwarded request with `result`, returning the request.
    async fn answer_next(
        alpha: &Arc<Instance>,
        outbound: &mut tokio::sync::mpsc::Receiver<Value>,
        result: Value,
    ) -> Value {
        let request = outbound.recv().await.expect("a request reaches the game");
        alpha.complete(json!({
            "jsonrpc": "2.0",
            "id": jsonrpc::id_of(&request).unwrap(),
            "result": result,
        }));
        request
    }

    #[tokio::test]
    async fn save_to_on_a_result_that_is_the_data_writes_it_here_and_hands_back_only_its_counts() {
        let (router, alpha, mut outbound) = router_with("alpha");
        alpha.set_catalogue(Catalogue {
            tools: vec![json!({ "name": "server_get_tile_entities", "description": "tes" })],
            ..Catalogue::default()
        });
        let folder = std::env::temp_dir().join(format!("mcmcp-save-result-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&folder);
        let target = folder.join("snap.json");
        let calling = {
            let router = Arc::clone(&router);
            let save_to = crate::files::shown(&target);
            tokio::spawn(async move {
                router
                    .handle(json!({
                        "jsonrpc": "2.0", "id": "t1", "method": "tools/call",
                        "params": { "name": "server_get_tile_entities",
                                    "arguments": { "x": 0, "y": 0, "z": 0, "saveTo": save_to } },
                    }))
                    .await
            })
        };
        let data = json!({"count": 2, "tileEntities": [{"id": "a", "nbt": "x".repeat(500)}, {"id": "b"}]});
        let call = answer_next(
            &alpha,
            &mut outbound,
            json!({ "content": [{"type": "text", "text": data.to_string()}], "structuredContent": data }),
        )
        .await;
        assert!(call["params"]["arguments"].get("saveTo").is_none(), "{call}");
        let response = calling.await.unwrap().expect("an answer");
        let written: Value =
            serde_json::from_slice(&std::fs::read(&target).expect("the file is written")).unwrap();
        assert_eq!(written, data);
        let structured = &response["result"]["structuredContent"];
        assert_eq!(structured["count"], 2, "{response}");
        assert_eq!(structured["sizes"]["tileEntities"], 2, "{response}");
        assert_eq!(structured["savedTo"]["path"], crate::files::shown(&target));
        assert!(
            !response.to_string().contains(&"x".repeat(500)),
            "the data stays out of the context: {response}"
        );
        let _ = std::fs::remove_dir_all(&folder);
    }

    #[tokio::test]
    async fn save_to_copies_a_file_from_a_remote_game_here_in_pieces_and_checks_its_hash() {
        use base64::Engine;
        let (router, alpha, mut outbound) = router_with("alpha");
        alpha.set_catalogue(Catalogue {
            tools: vec![
                json!({ "name": "server_plan_view", "description": "plan" }),
                json!({ "name": crate::files::FETCH_TOOL, "description": "fetch" }),
            ],
            ..Catalogue::default()
        });
        let folder = std::env::temp_dir().join(format!("mcmcp-save-to-{}", std::process::id()));
        let save_to = format!("{}/", crate::files::shown(&folder));
        let calling = {
            let router = Arc::clone(&router);
            let save_to = save_to.clone();
            tokio::spawn(async move {
                router
                    .handle(json!({
                        "jsonrpc": "2.0", "id": "p1", "method": "tools/call",
                        "params": { "name": "server_plan_view",
                                    "arguments": { "x": 0, "z": 0, "inline": false, "saveTo": save_to } },
                    }))
                    .await
            })
        };
        let picture = b"not really a png, but bytes".to_vec();
        let described = json!({
            "path": "/srv/other-machine/mcmcp-plans/plan-7.png",
            "bytes": picture.len(),
            "sha256": crate::files::sha256_hex(&picture),
        });
        let call = answer_next(
            &alpha,
            &mut outbound,
            json!({ "content": [{"type": "text", "text": "{}"}], "structuredContent": described }),
        )
        .await;
        assert!(
            call["params"]["arguments"].get("saveTo").is_none(),
            "saveTo is the orchestrator's to carry out, not the game's: {call}"
        );
        let (first, rest) = picture.split_at(10);
        let fetch = answer_next(
            &alpha,
            &mut outbound,
            json!({ "content": [], "structuredContent": {
                "data": base64::engine::general_purpose::STANDARD.encode(first) } }),
        )
        .await;
        assert_eq!(fetch["params"]["name"], crate::files::FETCH_TOOL);
        assert_eq!(fetch["params"]["arguments"]["offset"], 0);
        let second = answer_next(
            &alpha,
            &mut outbound,
            json!({ "content": [], "structuredContent": {
                "data": base64::engine::general_purpose::STANDARD.encode(rest) } }),
        )
        .await;
        assert_eq!(second["params"]["arguments"]["offset"], 10);
        let response = calling.await.unwrap().expect("an answer");
        let saved = folder.join("plan-7.png");
        assert_eq!(std::fs::read(&saved).unwrap(), picture);
        assert_eq!(
            response["result"]["structuredContent"]["savedTo"],
            crate::files::shown(&saved)
        );
        assert!(text_of(&response["result"]).contains("SHA-256 checked"));
        let _ = std::fs::remove_dir_all(&folder);
    }

    #[tokio::test]
    async fn a_file_on_another_machine_is_called_out_when_no_copy_was_asked_for() {
        let (router, alpha, mut outbound) = router_with("alpha");
        alpha.set_catalogue(Catalogue {
            tools: vec![json!({ "name": "server_plan_view", "description": "plan" })],
            ..Catalogue::default()
        });
        let calling = {
            let router = Arc::clone(&router);
            tokio::spawn(async move {
                router
                    .handle(json!({
                        "jsonrpc": "2.0", "id": "p2", "method": "tools/call",
                        "params": { "name": "server_plan_view", "arguments": {} },
                    }))
                    .await
            })
        };
        answer_next(
            &alpha,
            &mut outbound,
            json!({ "content": [{"type": "text", "text": "{}"}], "structuredContent": {
                "path": "/srv/nowhere-here/plan-8.png", "bytes": 3, "sha256": "abc" } }),
        )
        .await;
        let response = calling.await.unwrap().expect("an answer");
        assert!(text_of(&response["result"]).contains("not this one"));
    }

    #[tokio::test]
    async fn the_event_relays_quiet_polls_stay_out_of_the_log_and_the_activity_view() {
        let (router, alpha, mut outbound) = router_with("alpha");
        alpha.set_catalogue(Catalogue {
            tools: vec![
                json!({ "name": EVENTS_WAIT_TOOL, "description": "wait" }),
                json!({ "name": "client_move", "description": "move" }),
            ],
            ..Catalogue::default()
        });
        router
            .handle_upstream(UpstreamEvent::Connected {
                instance: "alpha".into(),
            })
            .await;
        let tool_calls = |router: &Router| {
            router
                .events()
                .slice(&crate::events::Filter::default(), 50)
                .iter()
                .filter(|event| matches!(event.kind, EventKind::ToolCall { .. }))
                .count()
        };

        let quiet = json!({ QUIET_META_KEY: true });
        let sent = call_answered(&router, &alpha, &mut outbound, EVENTS_WAIT_TOOL, quiet.clone()).await;
        assert!(
            sent["params"]["_meta"].get(QUIET_META_KEY).is_none(),
            "the flag is the orchestrator's own and is not forwarded: {sent}"
        );
        assert_eq!(tool_calls(&router), 0);
        assert!(router.activity().snapshot(None).recent.is_empty());

        // Honoured on that one read-only tool only: on anything else it hides nothing.
        call_answered(&router, &alpha, &mut outbound, "client_move", quiet).await;
        assert_eq!(tool_calls(&router), 1);
        // And a model's own wait, without the flag, is recorded like any call.
        call_answered(&router, &alpha, &mut outbound, EVENTS_WAIT_TOOL, json!({})).await;
        assert_eq!(tool_calls(&router), 2);
    }

    async fn call(router: &Router, arguments: Value) -> Value {
        let name = arguments["name"].clone();
        let mut arguments = arguments;
        arguments.as_object_mut().unwrap().remove("name");
        router
            .handle(json!({
                "jsonrpc": "2.0", "id": 7, "method": "tools/call",
                "params": { "name": name, "arguments": arguments },
            }))
            .await
            .expect("a response")["result"]
            .clone()
    }

    #[tokio::test]
    async fn a_game_id_or_label_names_the_one_endpoint_that_has_it() {
        // With no enum to pick from (#139), a model passes the game id it saw in a log line or the
        // approval prompt. It names an endpoint when only one connected endpoint has it.
        let alto = endpoint("alto-1.client", "alto-1", Side::Client, &["client_look"], 1, None);
        let pd = endpoint("pd-2.client", "pd-2", Side::Client, &["client_look"], 2, None);
        let router = router_of(&[alto, pd]).await;

        let result = call(&router, json!({ "name": "client_look", "instance": "pd-2" })).await;
        assert!(text_of(&result).contains("ran on pd-2.client"), "{result}");

        let result = call(&router, json!({ "name": "client_look", "instance": "ALTO-1" })).await;
        assert!(text_of(&result).contains("ran on alto-1.client"), "{result}");
    }

    #[tokio::test]
    async fn a_game_id_shared_by_a_client_and_a_server_is_not_guessed_between() {
        let client = endpoint("sp-3.client", "sp-3", Side::Client, &["client_look"], 3, None);
        let server = endpoint("sp-3.server", "sp-3", Side::Server, &["client_look"], 3, None);
        let router = router_of(&[client, server]).await;

        let result = call(&router, json!({ "name": "client_look", "instance": "sp-3" })).await;

        assert_eq!(result["isError"], true, "{result}");
        assert!(text_of(&result).contains("sp-3.client"), "{result}");
    }

    #[tokio::test]
    async fn a_mistyped_instance_is_answered_with_the_closest_connected_one() {
        let pd = endpoint("pd-2.client", "pd-2", Side::Client, &["client_look"], 2, None);
        let router = router_of(&[pd]).await;

        let result = call(
            &router,
            json!({ "name": "client_look", "instance": "pd-2.clint" }),
        )
        .await;
        assert_eq!(result["isError"], true, "{result}");
        assert!(
            text_of(&result).contains("Did you mean 'pd-2.client'?"),
            "{result}"
        );

        let result = call(&router, json!({ "name": "mcmcp_focus", "target": "pd-2.clint" })).await;
        assert!(
            text_of(&result).contains("Did you mean 'pd-2.client'?"),
            "{result}"
        );
    }

    #[tokio::test]
    async fn a_forwarded_call_names_its_connection_to_the_game_and_a_client_cannot_forge_one() {
        let client = endpoint("g.client", "g", Side::Client, &["client_look"], 1, None);
        let router = router_of(&[Arc::clone(&client)]).await;
        let caller = Caller::new();
        caller.observe(&json!({"method": "initialize", "params": {"clientInfo": {"name": "agent-a"}}}));
        let forged = json!({
            "jsonrpc": "2.0", "id": 8, "method": "tools/call",
            "params": {
                "name": "client_look", "arguments": {},
                "_meta": { "mcmcp/caller": { "id": "someone-else" } },
            },
        });

        let result = router
            .handle_from(Some(&caller), forged.clone())
            .await
            .expect("a response")["result"]
            .clone();
        assert_eq!(result["echoedCaller"]["id"], caller.id());
        assert_eq!(result["echoedCaller"]["name"], "agent-a");

        let anonymous = router.handle(forged).await.expect("a response")["result"].clone();
        assert!(
            anonymous["echoedCaller"].is_null(),
            "no connection, no caller: {anonymous}"
        );
    }

    fn text_of(result: &Value) -> String {
        result["content"]
            .as_array()
            .into_iter()
            .flatten()
            .filter_map(|item| item.get("text").and_then(Value::as_str))
            .collect::<Vec<_>>()
            .join("\n")
    }

    fn announced(downstream: &mut tokio::sync::broadcast::Receiver<Value>) -> Vec<String> {
        let mut announced = Vec::new();
        while let Ok(message) = downstream.try_recv() {
            if let Some(method) = jsonrpc::method_of(&message)
                && method.ends_with("list_changed")
            {
                announced.push(method.to_string());
            }
        }
        announced
    }

    #[tokio::test]
    async fn a_re_list_during_link_churn_cannot_swallow_the_announcement_of_the_change() {
        // A tools/list used to rebuild and cache the aggregate. One landing between a game linking
        // and the router handling that link replaced the cache first, so the change compared equal
        // and was never announced (#159).
        let first = endpoint("g.client", "g", Side::Client, &["client_look"], 1, None);
        let router = router_of(&[first]).await;
        let mut downstream = router.subscribe_downstream();

        let second = endpoint("h.server", "h", Side::Server, &["server_new_tool"], 1, None);
        router.registry.insert(Arc::clone(&second));
        let listed = router
            .handle(json!({"jsonrpc": "2.0", "id": 2, "method": "tools/list"}))
            .await
            .unwrap();
        assert!(!tool_names(&listed).contains(&"server_new_tool".to_string()));

        router
            .handle_upstream(UpstreamEvent::Connected {
                instance: "h.server".into(),
            })
            .await;
        assert!(announced(&mut downstream).contains(&"notifications/tools/list_changed".to_string()));
        let listed = router
            .handle(json!({"jsonrpc": "2.0", "id": 3, "method": "tools/list"}))
            .await
            .unwrap();
        assert!(tool_names(&listed).contains(&"server_new_tool".to_string()));
    }

    #[tokio::test]
    async fn leaving_and_reopening_a_world_neither_withdraws_the_server_tools_nor_announces_a_change() {
        let client = endpoint("g.client", "g", Side::Client, &["client_look"], 1, None);
        let server = endpoint("g.server", "g", Side::Server, &["server_run_command"], 1, None);
        let router = router_of(&[Arc::clone(&client), Arc::clone(&server)]).await;
        let mut downstream = router.subscribe_downstream();

        router.registry.remove("g.server", &server);
        router
            .handle_upstream(UpstreamEvent::Disconnected {
                instance: "g.server".into(),
            })
            .await;
        let listed = router
            .handle(json!({"jsonrpc": "2.0", "id": 2, "method": "tools/list"}))
            .await
            .unwrap();
        assert!(tool_names(&listed).contains(&"server_run_command".to_string()));

        let reopened = endpoint("g.server", "g", Side::Server, &["server_run_command"], 1, None);
        router.registry.insert(Arc::clone(&reopened));
        router
            .handle_upstream(UpstreamEvent::Connected {
                instance: "g.server".into(),
            })
            .await;

        let announced = announced(&mut downstream);
        assert!(
            announced.is_empty(),
            "a world closing and reopening announced {announced:?}"
        );
    }

    #[tokio::test]
    async fn a_game_that_closes_entirely_takes_its_tools_with_it_while_another_game_stays() {
        let alpha = endpoint("a.client", "a", Side::Client, &["client_look"], 1, None);
        let beta = endpoint("b.server", "b", Side::Server, &["beta_only"], 2, None);
        let router = router_of(&[Arc::clone(&alpha), Arc::clone(&beta)]).await;

        router.registry.remove("b.server", &beta);
        router
            .handle_upstream(UpstreamEvent::Disconnected {
                instance: "b.server".into(),
            })
            .await;
        let listed = router
            .handle(json!({"jsonrpc": "2.0", "id": 2, "method": "tools/list"}))
            .await
            .unwrap();
        assert!(!tool_names(&listed).contains(&"beta_only".to_string()));
    }

    #[tokio::test]
    async fn a_server_tool_called_with_the_client_focused_runs_on_the_same_games_server() {
        let client = endpoint("g.client", "g", Side::Client, &["client_look"], 1, None);
        let server = endpoint("g.server", "g", Side::Server, &["server_get_blocks"], 1, None);
        let router = router_of(&[client, server]).await;
        assert!(router.registry.set_focus("g.client"));

        let result = call(&router, json!({"name": "server_get_blocks"})).await;
        let text = text_of(&result);
        assert_eq!(result["isError"], json!(false), "{text}");
        assert!(text.contains("ran on g.server"), "{text}");
        assert!(text.contains("(Routed to g.server"), "{text}");
        assert!(
            text.starts_with('['),
            "the instance banner must stay first: {text}"
        );
    }

    #[tokio::test]
    async fn an_explicitly_named_instance_is_never_rerouted() {
        let client = endpoint("g.client", "g", Side::Client, &["client_look"], 1, None);
        let server = endpoint("g.server", "g", Side::Server, &["server_get_blocks"], 1, None);
        let router = router_of(&[client, server]).await;

        let result = call(
            &router,
            json!({"name": "server_get_blocks", "instance": "g.client"}),
        )
        .await;
        assert_eq!(result["isError"], json!(true));
        assert!(text_of(&result).contains("not available on instance 'g.client'"));
    }

    #[tokio::test]
    async fn another_games_endpoint_is_not_treated_as_a_sibling() {
        let alpha = endpoint("a.client", "a", Side::Client, &["client_look"], 1, None);
        let beta = endpoint("b.server", "b", Side::Server, &["server_get_blocks"], 2, None);
        let router = router_of(&[alpha, beta]).await;
        assert!(router.registry.set_focus("a.client"));

        let result = call(&router, json!({"name": "server_get_blocks"})).await;
        assert_eq!(result["isError"], json!(true));
        assert!(!text_of(&result).contains("ran on"));
    }

    #[tokio::test]
    async fn a_server_tool_with_no_world_open_says_how_to_open_one() {
        let client = endpoint("g.client", "g", Side::Client, &["client_look"], 1, None);
        let server = endpoint("g.server", "g", Side::Server, &["server_get_blocks"], 1, None);
        let router = router_of(&[client, Arc::clone(&server)]).await;
        router.registry.remove("g.server", &server);
        router
            .handle_upstream(UpstreamEvent::Disconnected {
                instance: "g.server".into(),
            })
            .await;

        let result = call(&router, json!({"name": "server_get_blocks"})).await;
        let text = text_of(&result);
        assert_eq!(result["isError"], json!(true));
        assert!(
            text.contains("belongs to g.server, which is not running"),
            "{text}"
        );
        assert!(text.contains("client_world_load"), "{text}");
    }

    #[tokio::test]
    async fn a_companion_server_that_has_gone_says_to_reconnect_rather_than_open_a_world() {
        let client = endpoint("g.client", "g", Side::Client, &["client_look"], 1, None);
        let server = endpoint_via(
            "g.server",
            "g",
            Side::Server,
            &["server_get_blocks"],
            1,
            None,
            Some("companion"),
        );
        let router = router_of(&[client, Arc::clone(&server)]).await;
        router.registry.remove("g.server", &server);
        router
            .handle_upstream(UpstreamEvent::Disconnected {
                instance: "g.server".into(),
            })
            .await;

        let result = call(&router, json!({"name": "server_get_blocks"})).await;
        let text = text_of(&result);
        assert_eq!(result["isError"], json!(true));
        assert!(text.contains("companion"), "{text}");
        assert!(text.contains("Reconnect to the server"), "{text}");
        assert!(!text.contains("client_world_load"), "{text}");
    }

    #[tokio::test]
    async fn a_rerouted_destructive_call_still_needs_its_instance_named_and_says_which() {
        let client = endpoint("g.client", "g", Side::Client, &["client_look"], 1, None);
        let server = endpoint("g.server", "g", Side::Server, &["server_set_block"], 1, None);
        let registry = Arc::new(Registry::new());
        let policy = Policy {
            require_explicit_instance_for_destructive: true,
            ..Policy::default()
        };
        let router = Arc::new(
            Router::new(
                Arc::clone(&registry),
                Arc::new(Mutex::new(ApprovalStore::load("unused-in-tests.json").unwrap())),
            )
            .with_policy(Arc::new(Mutex::new(policy))),
        );
        registry.insert(client);
        registry.insert(server);
        assert!(registry.set_focus("g.client"));

        let result = call(&router, json!({"name": "server_set_block"})).await;
        let text = text_of(&result);
        assert_eq!(result["isError"], json!(true), "{text}");
        assert!(text.contains("pass instance='g.server'"), "{text}");
    }

    #[tokio::test]
    async fn a_relaunched_game_process_is_called_out_on_the_next_result() {
        let first = endpoint("g.client", "g", Side::Client, &["client_look"], 100, None);
        let router = router_of(&[first]).await;
        let quiet = call(&router, json!({"name": "client_look"})).await;
        assert!(!text_of(&quiet).contains("Warning"));
        assert_eq!(quiet["_meta"]["mcmcp/instance"]["pid"], json!(100));

        let relaunched = endpoint("g.client", "g", Side::Client, &["client_look"], 200, None);
        router.registry.insert(relaunched);
        let warned = call(&router, json!({"name": "client_look"})).await;
        let text = text_of(&warned);
        assert!(text.contains("different game process"), "{text}");
        assert!(text.contains("pid 100 → 200"), "{text}");
        assert!(
            text.starts_with('['),
            "the instance banner must stay first: {text}"
        );

        let settled = call(&router, json!({"name": "client_look"})).await;
        assert!(
            !text_of(&settled).contains("Warning"),
            "warned twice for one relaunch"
        );
    }

    #[tokio::test]
    async fn a_game_that_crashed_reports_the_crash_once_it_has_gone() {
        let unique = SystemTime::now()
            .duration_since(SystemTime::UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let directory = std::env::temp_dir().join(format!("mcmcp-router-crash-{unique}"));
        std::fs::create_dir_all(directory.join("crash-reports")).unwrap();
        let client = endpoint(
            "g.client",
            "g",
            Side::Client,
            &["client_look"],
            77,
            directory.to_str(),
        );
        let router = router_of(&[Arc::clone(&client)]).await;
        std::fs::write(
            directory.join("crash-reports/crash-now-client.txt"),
            "Description: Unexpected error\n\njava.lang.OutOfMemoryError: Direct buffer memory\n",
        )
        .unwrap();
        assert!(router.last_exit("g").is_none(), "a running game has no last exit");

        router.registry.remove("g.client", &client);
        router
            .handle_upstream(UpstreamEvent::Disconnected {
                instance: "g.client".into(),
            })
            .await;

        let exit = router.last_exit("g").expect("the game was seen leaving");
        assert_eq!(exit["pid"], json!(77));
        assert_eq!(exit["crashReport"]["description"], json!("Unexpected error"));

        let result = call(&router, json!({"name": "client_look", "instance": "g.client"})).await;
        let text = text_of(&result);
        assert!(text.contains("It crashed: Unexpected error"), "{text}");
        let _ = std::fs::remove_dir_all(directory);
    }

    #[tokio::test]
    async fn an_orchestrator_tool_refuses_a_misspelled_argument_and_names_the_right_one() {
        let router = router_of(&[]).await;
        let result = call(&router, json!({"name": "mcmcp_focus", "tarGet_": "x"})).await;
        let text = text_of(&result);
        assert_eq!(result["isError"], json!(true));
        assert!(text.contains("did you mean 'target'?"), "{text}");
    }

    #[tokio::test]
    async fn an_orchestrator_tool_tolerates_the_instance_argument_every_tool_is_promised() {
        let router = router_of(&[]).await;
        let result = call(
            &router,
            json!({"name": "mcmcp_instances", "instance": "g.client"}),
        )
        .await;
        assert_eq!(result["isError"], json!(false), "{}", text_of(&result));
    }

    #[test]
    fn a_snake_case_spelling_of_a_camel_case_argument_is_recognised() {
        let valid = vec!["worldType".to_string(), "name".to_string()];
        assert_eq!(closest_name("world_type", &valid), Some("worldType"));
        assert_eq!(closest_name("nmae", &valid), Some("name"));
        assert_eq!(closest_name("seed", &valid), None);
    }

    #[tokio::test]
    async fn a_game_that_brings_new_tools_does_announce_them() {
        // The other half: gating must not become silence. A second game contributing a tool the
        // first lacks genuinely changes the surface, and a client that is not told keeps calling a
        // catalogue that is missing it.
        let (router, alpha, _outbound) = router_with("alpha");
        alpha.set_catalogue(Catalogue {
            tools: vec![json!({"name": "client_move", "description": "move"})],
            ..Catalogue::default()
        });
        router
            .handle_upstream(UpstreamEvent::Connected {
                instance: "alpha".into(),
            })
            .await;
        let mut downstream = router.subscribe_downstream();

        alpha.set_catalogue(Catalogue {
            tools: vec![
                json!({"name": "client_move", "description": "move"}),
                json!({"name": "csm_inspect", "description": "a mod registered this"}),
            ],
            ..Catalogue::default()
        });
        router
            .handle_upstream(UpstreamEvent::Connected {
                instance: "alpha".into(),
            })
            .await;

        let mut announced = Vec::new();
        while let Ok(message) = downstream.try_recv() {
            if let Some(method) = jsonrpc::method_of(&message)
                && method.ends_with("list_changed")
            {
                announced.push(method.to_string());
            }
        }
        assert!(
            announced.contains(&"notifications/tools/list_changed".to_string()),
            "the tool list moved and should have been announced; got {announced:?}"
        );
        assert!(
            !announced.contains(&"notifications/prompts/list_changed".to_string()),
            "no prompt changed; announcing one re-reads a list for nothing"
        );
    }

    #[tokio::test]
    async fn a_request_from_a_game_reaches_the_client_under_a_different_id() {
        // Two hops, two id namespaces. The game numbered its request knowing nothing about the
        // client, and two games would happily both use 7 — so the client must never see the raw one.
        let (router, _instance, _outbound) = router_with("alpha");
        declare_client_capabilities(&router, json!({"sampling": {}})).await;
        let mut downstream = router.subscribe_downstream();

        router
            .handle_upstream(UpstreamEvent::Request {
                instance: "alpha".into(),
                message: json!({
                    "jsonrpc": "2.0", "id": 7, "method": "sampling/createMessage",
                    "params": {"messages": []},
                }),
            })
            .await;

        let forwarded = downstream
            .recv()
            .await
            .expect("the request should reach the client");
        assert_eq!(jsonrpc::method_of(&forwarded), Some("sampling/createMessage"));
        assert_ne!(
            jsonrpc::id_of(&forwarded),
            Some(json!(7)),
            "the game's id must not leak through"
        );
        // The params travel untouched; only the envelope is rewritten.
        assert_eq!(forwarded["params"]["messages"], json!([]));
    }

    #[tokio::test]
    async fn the_clients_answer_comes_back_under_the_id_the_game_used() {
        // The half that actually matters: the game is waiting on id 7 and will ignore anything else,
        // so an answer under our id would hang the tool until its own timeout.
        let (router, _instance, mut outbound) = router_with("alpha");
        declare_client_capabilities(&router, json!({"sampling": {}})).await;
        let mut downstream = router.subscribe_downstream();

        router
            .handle_upstream(UpstreamEvent::Request {
                instance: "alpha".into(),
                message: json!({
                    "jsonrpc": "2.0", "id": 7, "method": "sampling/createMessage",
                    "params": {"messages": []},
                }),
            })
            .await;
        let forwarded = downstream.recv().await.unwrap();
        let client_id = jsonrpc::id_of(&forwarded).unwrap();

        router
            .handle(json!({
                "jsonrpc": "2.0", "id": client_id, "result": {"content": {"text": "hello"}},
            }))
            .await;

        let answer = outbound
            .recv()
            .await
            .expect("the answer should reach the instance");
        assert_eq!(jsonrpc::id_of(&answer), Some(json!(7)));
        assert_eq!(answer["result"]["content"]["text"], "hello");
    }

    #[tokio::test]
    async fn an_error_from_the_client_reaches_the_game_as_an_error() {
        // A refusal has to arrive as a refusal. Losing the error and delivering nothing would leave
        // the tool blocked, which is the one outcome worse than being told no.
        let (router, _instance, mut outbound) = router_with("alpha");
        declare_client_capabilities(&router, json!({"elicitation": {}})).await;
        let mut downstream = router.subscribe_downstream();

        router
            .handle_upstream(UpstreamEvent::Request {
                instance: "alpha".into(),
                message: json!({"jsonrpc": "2.0", "id": 2, "method": "elicitation/create"}),
            })
            .await;
        let client_id = jsonrpc::id_of(&downstream.recv().await.unwrap()).unwrap();

        router
            .handle(json!({
                "jsonrpc": "2.0", "id": client_id,
                "error": {"code": -32001, "message": "the user declined"},
            }))
            .await;

        let answer = outbound.recv().await.unwrap();
        assert_eq!(jsonrpc::id_of(&answer), Some(json!(2)));
        assert_eq!(answer["error"]["message"], "the user declined");
    }

    #[tokio::test]
    async fn a_capability_the_client_never_offered_is_refused_to_the_game_immediately() {
        // The instance was told optimistically that sampling exists, because it connects before any
        // client does. A request that simply vanished would block a tool until its own timeout with
        // no way to tell a slow answer from one that is never coming.
        let (router, _instance, mut outbound) = router_with("alpha");
        declare_client_capabilities(&router, json!({})).await;

        router
            .handle_upstream(UpstreamEvent::Request {
                instance: "alpha".into(),
                message: json!({"jsonrpc": "2.0", "id": 9, "method": "sampling/createMessage"}),
            })
            .await;

        let answer = outbound.recv().await.expect("a refusal must still be an answer");
        assert_eq!(jsonrpc::id_of(&answer), Some(json!(9)));
        let message = answer["error"]["message"].as_str().unwrap();
        assert!(message.contains("sampling"), "got: {message}");
    }

    #[tokio::test]
    async fn a_method_the_orchestrator_does_not_forward_is_refused_rather_than_dropped() {
        let (router, _instance, mut outbound) = router_with("alpha");
        declare_client_capabilities(&router, json!({"sampling": {}})).await;

        router
            .handle_upstream(UpstreamEvent::Request {
                instance: "alpha".into(),
                message: json!({"jsonrpc": "2.0", "id": 4, "method": "something/invented"}),
            })
            .await;

        let answer = outbound
            .recv()
            .await
            .expect("even an unknown method gets an answer");
        assert_eq!(jsonrpc::id_of(&answer), Some(json!(4)));
    }

    #[test]
    fn a_tool_error_is_a_successful_response_the_model_can_read() {
        // A JSON-RPC error is eaten by client plumbing and the model retries the identical call
        // forever. This has to arrive as text it reads.
        let error = tool_error("nothing is connected");

        assert_eq!(error["isError"], true);
        assert_eq!(error["content"][0]["text"], "nothing is connected");
    }

    #[test]
    fn every_result_says_which_instance_produced_it() {
        let mut result = json!({"content": [{"type": "text", "text": "you are at 10, 64, 20"}]});

        annotate_result(&mut result, "modb-dev", "modB dev", false);

        let text = result["content"][0]["text"].as_str().unwrap();
        assert!(text.starts_with("[modB dev · modb-dev]"));
        assert!(text.contains("you are at 10, 64, 20"));
        assert_eq!(result["_meta"]["mcmcp/instance"]["id"], "modb-dev");
    }

    #[test]
    fn an_image_only_result_still_says_where_it_came_from() {
        // A model comparing two games' screenshots needs this more than anywhere else.
        let mut result = json!({"content": [{"type": "image", "data": "...", "mimeType": "image/png"}]});

        annotate_result(&mut result, "alpha", "alpha", false);

        assert_eq!(result["content"][0]["type"], "text");
        assert_eq!(result["content"][1]["type"], "image");
    }

    fn answer(id: &str, outcome: std::result::Result<Value, String>) -> FanOutAnswer {
        FanOutAnswer {
            label: id.to_string(),
            id: id.to_string(),
            outcome,
        }
    }

    #[test]
    fn a_fanned_out_text_only_answer_is_not_hidden_behind_structured_content() {
        // game_read_log answers in text alone. A client that reads structuredContent as the whole
        // answer would otherwise be handed {"byInstance": {"alpha": null}} and no log lines.
        let combined = combine_fan_out(vec![
            answer(
                "alpha",
                Ok(json!({ "content": [{"type": "text", "text": "a log line"}] })),
            ),
            answer(
                "beta",
                Ok(json!({
                    "content": [{"type": "text", "text": "{\"x\":1}"}],
                    "structuredContent": {"x": 1},
                })),
            ),
        ]);

        assert!(combined.get("structuredContent").is_none());
        let text = serde_json::to_string(&combined["content"]).unwrap();
        assert!(text.contains("a log line") && text.contains("[alpha · alpha]"));
        assert_eq!(combined["isError"], false);
    }

    #[test]
    fn a_fan_out_keeps_by_instance_when_one_side_only_refuses() {
        // A client-only tool over a client and a server: the refusal has no structured content of
        // its own, and that must not cost the client's.
        let combined = combine_fan_out(vec![
            answer(
                "client",
                Ok(json!({
                    "content": [{"type": "text", "text": "{\"x\":1}"}],
                    "structuredContent": {"x": 1},
                })),
            ),
            answer(
                "server",
                Ok(json!({
                    "content": [{"type": "text", "text": "only available on the client"}],
                    "isError": true,
                })),
            ),
            answer("gone", Err("the link closed".to_string())),
        ]);

        let by_instance = &combined["structuredContent"]["byInstance"];
        assert_eq!(by_instance["client"]["x"], 1);
        assert_eq!(by_instance["server"]["error"], "only available on the client");
        assert_eq!(by_instance["gone"]["error"], "the link closed");
        assert_eq!(combined["isError"], true);
    }

    #[test]
    fn structured_content_is_stamped_only_when_no_output_schema_forbids_it() {
        // Adding a field to structured content that a schema declares closed would fail validation
        // in a strict client. Turning a working tool into a validation error is a bad trade for a
        // convenience that _meta already provides.
        let base = json!({
            "content": [{"type": "text", "text": "ok"}],
            "structuredContent": {"x": 1},
        });

        let mut lenient = base.clone();
        annotate_result(&mut lenient, "alpha", "alpha", false);
        assert_eq!(lenient["structuredContent"]["instance"], "alpha");

        let mut strict = base;
        annotate_result(&mut strict, "alpha", "alpha", true);
        assert!(strict["structuredContent"].get("instance").is_none());
        // _meta still carries it, so nothing is lost.
        assert_eq!(strict["_meta"]["mcmcp/instance"]["id"], "alpha");
    }

    #[test]
    fn a_result_with_no_content_gains_one_rather_than_being_left_unlabelled() {
        let mut result = json!({"isError": false});

        annotate_result(&mut result, "alpha", "alpha", false);

        assert_eq!(result["content"][0]["text"], "[alpha · alpha]");
    }

    #[test]
    fn the_orchestrator_offers_no_tool_that_approves_an_instance() {
        // The authorisation boundary, asserted rather than assumed. A model that can approve a
        // pairing can widen its own reach, which is exactly what an approval prompt prevents.
        let names: Vec<String> = orchestrator_tools::definitions()
            .iter()
            .map(|tool| tool["name"].as_str().unwrap().to_string())
            .collect();

        for forbidden in [
            "mcmcp_approve",
            "mcmcp_revoke",
            "mcmcp_policy_set",
            "mcmcp_strict",
        ] {
            assert!(
                !names.contains(&forbidden.to_string()),
                "{forbidden} must not be a tool"
            );
        }
        assert_eq!(names, ORCHESTRATOR_TOOLS);
    }

    #[test]
    fn orchestrator_tools_name_instances_by_a_plain_string() {
        let tools = orchestrator_tools::definitions();
        let focus = tools.iter().find(|tool| tool["name"] == "mcmcp_focus").unwrap();

        assert_eq!(focus["inputSchema"]["properties"]["target"]["type"], "string");
        assert!(focus["inputSchema"]["properties"]["target"].get("enum").is_none());
    }

    #[test]
    fn recognises_the_timestamp_a_minecraft_log_line_opens_with() {
        assert_eq!(
            leading_timestamp("[12:34:56] [Server thread/INFO]: Done"),
            Some("12:34:56".to_string())
        );
    }

    #[test]
    fn a_continuation_line_has_no_timestamp_of_its_own() {
        // Stack traces are runs of these. They inherit the stamp of the line above so they keep
        // their place beside it rather than floating to the top of a merged view.
        assert_eq!(leading_timestamp("	at net.minecraft.Foo.bar(Foo.java:12)"), None);
        assert_eq!(
            leading_timestamp("Caused by: java.lang.NullPointerException"),
            None
        );
    }

    #[test]
    fn an_ordinary_bracketed_word_is_not_mistaken_for_a_timestamp() {
        // The shape is checked, not just the brackets — otherwise "[FML]: ..." would sort as if it
        // carried a time.
        assert_eq!(leading_timestamp("[FML]: Searching for mods"), None);
        assert_eq!(leading_timestamp("[ab:cd:ef] not a time"), None);
        assert_eq!(leading_timestamp("[12:34:5] too short"), None);
        assert_eq!(leading_timestamp("no brackets at all"), None);
    }

    #[test]
    fn timestamps_sort_in_time_order_as_plain_strings() {
        // Fixed-width zero-padded HH:MM:SS compares correctly as text, which is why this never
        // parses a time and never has to ask what timezone the game was in.
        let mut stamps = ["12:34:56", "09:00:01", "12:04:56"];
        stamps.sort();

        assert_eq!(stamps, ["09:00:01", "12:04:56", "12:34:56"]);
    }

    #[test]
    fn a_numeric_request_id_gets_a_stable_tracking_key() {
        // Ids are legitimately numbers or strings, and cancellation has to find the same key the
        // call was filed under.
        assert_eq!(id_key(&json!(7)), "7");
        assert_eq!(id_key(&json!("7")), "7");
        assert_ne!(id_key(&json!(7)), id_key(&json!("seven")));
    }

    #[test]
    fn a_pending_worktree_game_is_pointed_at_the_root_that_covers_its_siblings_too() {
        assert_eq!(
            pending_hint(Some(r"E:\repo\.claude\worktrees\agent-a1\run")),
            r#"to pre-approve: mcmcp-orchestrator trust-root "E:\repo\.claude\worktrees""#
        );
        // Not a worktree: its own folder, since the worktrees root would not cover it.
        assert_eq!(
            pending_hint(Some(r"E:\modpacks\alto")),
            r#"to pre-approve: mcmcp-orchestrator trust-root "E:\modpacks\alto""#
        );
        assert!(pending_hint(None).ends_with("<dir>"));
    }
}
