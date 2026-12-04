//! A pipeline as submitted: what to run, read from the JSON a model or a script wrote.
//!
//! Parsed by hand from a `Value` rather than through serde's derive, for the messages: a model writes
//! these, and "step 'verify' (3rd): 'attemps' is not a step field; did you mean 'attempts'?" gets the
//! next submit right where serde's "unknown field" often does not.
//!
//! Placeholders (`${...}`) stay as written here; they are filled in for each item as it runs, since
//! some name results of steps that have not run yet.

use serde_json::{Map, Value};
use std::collections::BTreeMap;

use super::expect;

/// The most steps one pipeline may have, counting the steps inside player blocks and repairs.
pub const MAX_STEPS: usize = 200;
/// The most items a foreach may run over.
pub const MAX_ITEMS: usize = 500;
/// The most attempts one step may be given.
pub const MAX_ATTEMPTS: u32 = 10;
/// The longest a `run` step may be allowed, in seconds: a day.
pub const MAX_RUN_SECONDS: u64 = 86_400;
/// The default for a `run` step: half an hour.
pub const DEFAULT_RUN_SECONDS: u64 = 1_800;
/// The longest a player block waits for its lease before pausing, in minutes.
pub const MAX_LEASE_WAIT_MINUTES: u64 = 24 * 60;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum OnItemFail {
    /// Stop the whole pipeline at the first item that fails (the default).
    Stop,
    /// Record the failure and go on with the next item, as `wrun.py` does.
    Next,
}

#[derive(Debug, Clone)]
pub struct Foreach {
    pub items: Vec<Value>,
    /// The name each item goes by in placeholders, besides `item`.
    pub name: String,
    /// A JSON file read for each item, whose contents become `item` (a placeholder path).
    pub with: Option<String>,
}

#[derive(Debug, Clone)]
pub struct Spec {
    pub label: Option<String>,
    pub instance: Option<String>,
    pub cwd: Option<String>,
    pub env: BTreeMap<String, String>,
    pub vars: Map<String, Value>,
    pub foreach: Option<Foreach>,
    pub on_item_fail: OnItemFail,
    /// With onItemFail next: how many failed items stop the batch. 0 never stops it.
    pub max_item_failures: u32,
    /// With onItemFail next: two items in a row failing at the same step the same way stop the batch.
    pub stop_on_repeated_failure: bool,
    pub steps: Vec<Step>,
    /// How long a step waits for its game to be connected before the pipeline pauses.
    pub instance_wait_seconds: u64,
    /// Placeholders a person can read in the summary: what each item is called.
    pub task_list: bool,
}

#[derive(Debug, Clone)]
pub struct Step {
    pub id: String,
    pub kind: Kind,
    /// Result paths and their matchers. See [`expect`].
    pub expect: Map<String, Value>,
    pub attempts: u32,
    /// Run between failed attempts.
    pub repair: Vec<Step>,
    /// A failure is recorded and the pipeline goes on.
    pub optional: bool,
    /// Output that marks a failure as passing trouble (a busy server), retried without counting as
    /// an attempt.
    pub retry_on: Vec<String>,
    pub retry_delay_seconds: u64,
    pub retry_max: u32,
    pub timeout_seconds: u64,
    /// Skip this step unless this placeholder is truthy, or skip when it is falsy with `unless`.
    pub when: Option<String>,
    pub unless: Option<String>,
    /// May be run again after an interruption without asking: it changes nothing, or doing it twice
    /// is harmless.
    pub idempotent: bool,
}

#[derive(Debug, Clone)]
pub enum Kind {
    Tool {
        tool: String,
        args: Value,
        instance: Option<String>,
        copy: Option<CopyTo>,
    },
    Job {
        kind: String,
        args: Value,
        instance: Option<String>,
        /// A local file of ops, one per line, sent as the job's `ops`.
        ops_file: Option<String>,
        label: Option<String>,
    },
    Run {
        argv: Vec<String>,
        cwd: Option<String>,
        env: BTreeMap<String, String>,
    },
    Player {
        player: String,
        instance: Option<String>,
        slots: Vec<i64>,
        wait_minutes: u64,
        lease_seconds: u64,
        purpose: Option<String>,
        /// A game client whose keyboard and mouse are locked while the block runs, and given back
        /// however it ends: what a bringPlayer trip needs while the game window has focus.
        input_lock: Option<String>,
        steps: Vec<Step>,
    },
    Sleep {
        seconds: u64,
    },
    Note {
        text: String,
    },
}

impl Kind {
    pub fn name(&self) -> &'static str {
        match self {
            Kind::Tool { .. } => "tool",
            Kind::Job { .. } => "job",
            Kind::Run { .. } => "run",
            Kind::Player { .. } => "player",
            Kind::Sleep { .. } => "sleep",
            Kind::Note { .. } => "note",
        }
    }
}

/// Where a tool step's files (screenshots) are copied, and as what.
#[derive(Debug, Clone)]
pub struct CopyTo {
    pub directory: String,
    /// `png` (a copy) or `jpg` (converted).
    pub format: String,
    pub quality: u8,
    /// Long edge in pixels; 0 keeps the size. JPEG only.
    pub max_edge: u32,
}

const TOP_FIELDS: &[&str] = &[
    "label",
    "instance",
    "cwd",
    "env",
    "vars",
    "foreach",
    "onItemFail",
    "maxItemFailures",
    "stopOnRepeatedFailure",
    "steps",
    "instanceWaitSeconds",
    "taskList",
];
const STEP_FIELDS: &[&str] = &[
    "id",
    "tool",
    "args",
    "instance",
    "copyTo",
    "format",
    "quality",
    "maxEdge",
    "job",
    "opsFile",
    "jobLabel",
    "run",
    "cwd",
    "env",
    "player",
    "steps",
    "sleep",
    "note",
    "expect",
    "attempts",
    "repair",
    "optional",
    "retryOn",
    "retryDelaySeconds",
    "retryMax",
    "timeoutSeconds",
    "when",
    "unless",
    "idempotent",
];
const PLAYER_FIELDS: &[&str] = &[
    "name",
    "instance",
    "slots",
    "waitMinutes",
    "leaseSeconds",
    "purpose",
    "inputLock",
];
const FOREACH_FIELDS: &[&str] = &["items", "as", "with"];

/// Parses a pipeline. The error is one sentence a model can act on.
pub fn parse(value: &Value) -> Result<Spec, String> {
    let Some(top) = value.as_object() else {
        return Err("A pipeline is a JSON object with 'steps'.".into());
    };
    unknown_fields("the pipeline", top, TOP_FIELDS)?;
    let foreach = match top.get("foreach") {
        None | Some(Value::Null) => None,
        Some(Value::Array(items)) => Some(foreach_of(&Map::from_iter([(
            "items".to_string(),
            Value::Array(items.clone()),
        )]))?),
        Some(Value::Object(map)) => Some(foreach_of(map)?),
        Some(_) => return Err("'foreach' is a list of items, or {items, as, with}.".into()),
    };
    let on_item_fail = match top.get("onItemFail").and_then(Value::as_str) {
        None | Some("stop") => OnItemFail::Stop,
        Some("next") => OnItemFail::Next,
        Some(other) => return Err(format!("'onItemFail' is 'stop' or 'next', not '{other}'.")),
    };
    let Some(steps) = top.get("steps").and_then(Value::as_array) else {
        return Err("A pipeline needs 'steps': a list of steps.".into());
    };
    let mut count = 0usize;
    let steps = steps_of(steps, "", &mut count)?;
    if steps.is_empty() {
        return Err("'steps' is empty: there is nothing to run.".into());
    }
    let mut ids = std::collections::HashSet::new();
    check_ids(&steps, &mut ids)?;
    Ok(Spec {
        label: string(top, "label")?,
        instance: string(top, "instance")?,
        cwd: string(top, "cwd")?,
        env: string_map(top, "env")?,
        vars: match top.get("vars") {
            None | Some(Value::Null) => Map::new(),
            Some(Value::Object(vars)) => vars.clone(),
            Some(_) => return Err("'vars' is an object of names to values.".into()),
        },
        foreach,
        on_item_fail,
        max_item_failures: match top.get("maxItemFailures") {
            None | Some(Value::Null) => 3,
            Some(value) => value
                .as_u64()
                .ok_or("'maxItemFailures' is a whole number: 0 never stops the batch.")?
                .min(1_000_000) as u32,
        },
        stop_on_repeated_failure: match top.get("stopOnRepeatedFailure") {
            None | Some(Value::Null) => true,
            Some(Value::Bool(on)) => *on,
            Some(_) => return Err("'stopOnRepeatedFailure' is true or false.".into()),
        },
        steps,
        instance_wait_seconds: top
            .get("instanceWaitSeconds")
            .and_then(Value::as_u64)
            .unwrap_or(600)
            .min(86_400),
        task_list: top.get("taskList").and_then(Value::as_bool).unwrap_or(true),
    })
}

fn foreach_of(map: &Map<String, Value>) -> Result<Foreach, String> {
    unknown_fields("'foreach'", map, FOREACH_FIELDS)?;
    let Some(items) = map.get("items").and_then(Value::as_array) else {
        return Err("'foreach' needs 'items': a list of strings or objects.".into());
    };
    if items.is_empty() {
        return Err("'foreach.items' is empty: there is nothing to run.".into());
    }
    if items.len() > MAX_ITEMS {
        return Err(format!(
            "'foreach.items' has {} items; one pipeline runs at most {MAX_ITEMS}. Split the batch.",
            items.len()
        ));
    }
    let name = string(map, "as")?.unwrap_or_else(|| "item".into());
    if name.is_empty() || !name.chars().all(|c| c.is_ascii_alphanumeric() || c == '_') {
        return Err(format!(
            "'foreach.as' is a plain name such as 'pid', not '{name}'."
        ));
    }
    for reserved in ["vars", "steps", "pipeline", "lease", "index"] {
        if name == reserved {
            return Err(format!(
                "'foreach.as' cannot be '{reserved}', which names something else."
            ));
        }
    }
    Ok(Foreach {
        items: items.clone(),
        name,
        with: string(map, "with")?,
    })
}

fn steps_of(raw: &[Value], parent: &str, count: &mut usize) -> Result<Vec<Step>, String> {
    let mut steps = Vec::with_capacity(raw.len());
    for (index, value) in raw.iter().enumerate() {
        *count += 1;
        if *count > MAX_STEPS {
            return Err(format!(
                "That pipeline has more than {MAX_STEPS} steps, counting those in player blocks and \
                 repairs. Use foreach for repeated work."
            ));
        }
        steps.push(step_of(value, index, parent, count)?);
    }
    Ok(steps)
}

fn ordinal(index: usize) -> String {
    let n = index + 1;
    let suffix = match (n % 10, n % 100) {
        (1, 11) | (2, 12) | (3, 13) => "th",
        (1, _) => "st",
        (2, _) => "nd",
        (3, _) => "rd",
        _ => "th",
    };
    format!("{n}{suffix}")
}

fn step_of(value: &Value, index: usize, parent: &str, count: &mut usize) -> Result<Step, String> {
    let Some(map) = value.as_object() else {
        return Err(format!(
            "The {} step{} is not an object.",
            ordinal(index),
            in_parent(parent)
        ));
    };
    let id = match map.get("id") {
        None => {
            // A readable default: the tool's or job's name, or the script's, so a summary says
            // "verify" and not "3".
            let base = default_id(map).unwrap_or_else(|| format!("step{}", index + 1));
            if parent.is_empty() {
                base
            } else {
                format!("{parent}.{base}")
            }
        }
        Some(Value::String(id)) if valid_id(id) => {
            if parent.is_empty() {
                id.clone()
            } else {
                format!("{parent}.{id}")
            }
        }
        Some(other) => {
            return Err(format!(
                "The {} step's id {other} is not a plain name (letters, digits, '_' and '-').",
                ordinal(index)
            ));
        }
    };
    let named = |message: String| format!("Step '{id}': {message}");
    unknown_fields(&format!("step '{id}'"), map, STEP_FIELDS)?;
    let kinds: Vec<&str> = ["tool", "job", "run", "player", "sleep", "note"]
        .into_iter()
        .filter(|key| map.contains_key(*key))
        .collect();
    let kind = match kinds.as_slice() {
        [one] => *one,
        [] => {
            return Err(named(
                "says nothing to do: give one of 'tool', 'job', 'run', 'player', 'sleep' or 'note'.".into(),
            ));
        }
        many => {
            return Err(named(format!(
                "gives {} at once; a step does one thing.",
                many.join(" and ")
            )));
        }
    };
    let instance = string(map, "instance").map_err(&named)?;
    let kind = match kind {
        "tool" => {
            let tool = string(map, "tool").map_err(&named)?.unwrap_or_default();
            if tool.is_empty() {
                return Err(named("'tool' is the tool's name.".into()));
            }
            if tool.starts_with("mcmcp_pipeline") {
                return Err(named("a pipeline cannot start or control pipelines.".into()));
            }
            let copy = match string(map, "copyTo").map_err(&named)? {
                None => None,
                Some(directory) => {
                    let format = string(map, "format")
                        .map_err(&named)?
                        .unwrap_or_else(|| "png".into());
                    let format = match format.to_ascii_lowercase().as_str() {
                        "png" => "png".to_string(),
                        "jpg" | "jpeg" => "jpg".to_string(),
                        other => return Err(named(format!("'format' is png or jpg, not '{other}'."))),
                    };
                    Some(CopyTo {
                        directory,
                        format,
                        quality: map
                            .get("quality")
                            .and_then(Value::as_u64)
                            .unwrap_or(85)
                            .clamp(30, 100) as u8,
                        max_edge: map
                            .get("maxEdge")
                            .and_then(Value::as_u64)
                            .unwrap_or(1600)
                            .min(8192) as u32,
                    })
                }
            };
            Kind::Tool {
                tool,
                args: object_or_empty(map, "args").map_err(&named)?,
                instance,
                copy,
            }
        }
        "job" => {
            let kind = string(map, "job").map_err(&named)?.unwrap_or_default();
            if kind.is_empty() {
                return Err(named(
                    "'job' is the job's kind, as server_job_submit takes it.".into(),
                ));
            }
            let ops_file = string(map, "opsFile").map_err(&named)?;
            if ops_file.is_some() && kind != "apply_ops" {
                return Err(named("'opsFile' is for an apply_ops job.".into()));
            }
            Kind::Job {
                kind,
                args: object_or_empty(map, "args").map_err(&named)?,
                instance,
                ops_file,
                label: string(map, "jobLabel").map_err(&named)?,
            }
        }
        "run" => {
            let argv: Vec<String> = match map.get("run") {
                Some(Value::Array(parts)) => parts
                    .iter()
                    .map(|part| match part {
                        Value::String(text) => Ok(text.clone()),
                        Value::Number(n) => Ok(n.to_string()),
                        _ => Err(named(
                            "'run' is a list of strings: the program, then its arguments.".into(),
                        )),
                    })
                    .collect::<Result<_, _>>()?,
                _ => {
                    return Err(named(
                        "'run' is a list: the program, then its arguments, e.g. [\"py\", \"crun.py\", \
                         \"${pid}\"]. No shell runs it."
                            .into(),
                    ));
                }
            };
            if argv.first().is_none_or(|program| program.trim().is_empty()) {
                return Err(named("'run' names no program.".into()));
            }
            Kind::Run {
                argv,
                cwd: string(map, "cwd").map_err(&named)?,
                env: string_map(map, "env").map_err(&named)?,
            }
        }
        "player" => {
            let Some(player) = map.get("player").and_then(Value::as_object) else {
                return Err(named(
                    "'player' is {name, slots?, waitMinutes?, leaseSeconds?, instance?, purpose?}, with \
                     the steps to run under the lease in 'steps'."
                        .into(),
                ));
            };
            unknown_fields(&format!("step '{id}' player"), player, PLAYER_FIELDS)?;
            let name = string(player, "name").map_err(&named)?.unwrap_or_default();
            if name.is_empty() {
                return Err(named("'player.name' is the player to lease.".into()));
            }
            let Some(inner) = map.get("steps").and_then(Value::as_array) else {
                return Err(named(
                    "a player block runs its 'steps' under the lease; it has none.".into(),
                ));
            };
            let steps = steps_of(inner, &id, count)?;
            if steps.iter().any(|step| matches!(step.kind, Kind::Player { .. })) {
                return Err(named("a player block cannot hold another.".into()));
            }
            let slots = match player.get("slots") {
                None => Vec::new(),
                Some(Value::Array(slots)) => slots
                    .iter()
                    .map(|slot| {
                        slot.as_i64()
                            .filter(|slot| (0..=35).contains(slot) || *slot == 40)
                            .ok_or_else(|| named("'player.slots' are 0-35, or 40 for the offhand.".into()))
                    })
                    .collect::<Result<_, _>>()?,
                Some(_) => return Err(named("'player.slots' is a list of slot numbers.".into())),
            };
            Kind::Player {
                player: name,
                instance: string(player, "instance").map_err(&named)?.or(instance),
                slots,
                wait_minutes: player
                    .get("waitMinutes")
                    .and_then(Value::as_u64)
                    .unwrap_or(30)
                    .min(MAX_LEASE_WAIT_MINUTES),
                lease_seconds: player
                    .get("leaseSeconds")
                    .and_then(Value::as_u64)
                    .unwrap_or(300)
                    .clamp(30, 3600),
                purpose: string(player, "purpose").map_err(&named)?,
                input_lock: string(player, "inputLock").map_err(&named)?,
                steps,
            }
        }
        "sleep" => Kind::Sleep {
            seconds: map
                .get("sleep")
                .and_then(Value::as_u64)
                .ok_or_else(|| named("'sleep' is a number of seconds.".into()))?
                .min(86_400),
        },
        _ => Kind::Note {
            text: string(map, "note").map_err(&named)?.unwrap_or_default(),
        },
    };
    let expect = match map.get("expect") {
        None | Some(Value::Null) => Map::new(),
        Some(Value::Object(expect)) => expect.clone(),
        Some(_) => {
            return Err(named(
                "'expect' is an object of result paths to what they must be.".into(),
            ));
        }
    };
    for (path, matcher) in &expect {
        match (path.as_str(), &kind) {
            ("stdout" | "notStdout", Kind::Run { .. })
            | ("text" | "notText", Kind::Tool { .. } | Kind::Job { .. }) => {
                expect::validate_text(path, matcher).map_err(&named)?
            }
            ("exit", Kind::Run { .. }) if !matcher.is_i64() => {
                return Err(named(
                    "'expect.exit' is the exit code the process must end with.".into(),
                ));
            }
            ("json", Kind::Run { .. }) => {
                let Some(json) = matcher.as_object() else {
                    return Err(named(
                        "'expect.json' is an object of paths in the script's last JSON line.".into(),
                    ));
                };
                for (inner, matcher) in json {
                    expect::validate(inner, matcher).map_err(&named)?;
                }
            }
            _ => expect::validate(path, matcher).map_err(&named)?,
        }
    }
    let repair = match map.get("repair") {
        None | Some(Value::Null) => Vec::new(),
        Some(Value::Array(repair)) => {
            let steps = steps_of(repair, &format!("{id}.repair"), count)?;
            if steps.iter().any(|step| matches!(step.kind, Kind::Player { .. })) {
                return Err(named(
                    "a repair cannot be a player block; put the player block around the step.".into(),
                ));
            }
            steps
        }
        Some(_) => return Err(named("'repair' is a list of steps.".into())),
    };
    let attempts = map
        .get("attempts")
        .and_then(Value::as_u64)
        .unwrap_or(if repair.is_empty() { 1 } else { 2 });
    if attempts == 0 || attempts > MAX_ATTEMPTS as u64 {
        return Err(named(format!("'attempts' is 1 to {MAX_ATTEMPTS}.")));
    }
    let retry_on = match map.get("retryOn") {
        None | Some(Value::Null) => Vec::new(),
        Some(Value::String(one)) => vec![one.clone()],
        Some(Value::Array(many)) => many
            .iter()
            .filter_map(Value::as_str)
            .map(str::to_string)
            .collect(),
        Some(_) => {
            return Err(named(
                "'retryOn' is text, or a list of texts, found in a passing failure.".into(),
            ));
        }
    };
    for pattern in &retry_on {
        expect::validate_text("retryOn", &Value::String(pattern.clone())).map_err(&named)?;
    }
    let default_timeout = match &kind {
        Kind::Run { .. } => DEFAULT_RUN_SECONDS,
        Kind::Job { .. } => 6 * 3600,
        _ => 3600,
    };
    Ok(Step {
        expect,
        attempts: attempts as u32,
        repair,
        optional: map.get("optional").and_then(Value::as_bool).unwrap_or(false),
        retry_on,
        retry_delay_seconds: map
            .get("retryDelaySeconds")
            .and_then(Value::as_u64)
            .unwrap_or(40)
            .clamp(1, 3600),
        retry_max: map
            .get("retryMax")
            .and_then(Value::as_u64)
            .unwrap_or(12)
            .min(1000) as u32,
        timeout_seconds: map
            .get("timeoutSeconds")
            .and_then(Value::as_u64)
            .unwrap_or(default_timeout)
            .clamp(1, MAX_RUN_SECONDS),
        when: string(map, "when").map_err(&named)?,
        unless: string(map, "unless").map_err(&named)?,
        idempotent: map.get("idempotent").and_then(Value::as_bool).unwrap_or(false),
        id,
        kind,
    })
}

fn in_parent(parent: &str) -> String {
    if parent.is_empty() {
        String::new()
    } else {
        format!(" of '{parent}'")
    }
}

fn default_id(map: &Map<String, Value>) -> Option<String> {
    let raw = if let Some(tool) = map.get("tool").and_then(Value::as_str) {
        tool.trim_start_matches("server_")
            .trim_start_matches("client_")
            .to_string()
    } else if let Some(job) = map.get("job").and_then(Value::as_str) {
        format!("job_{job}")
    } else if let Some(run) = map.get("run").and_then(Value::as_array) {
        // The script, not the interpreter: "py crun.py ..." is "crun".
        let script = run
            .iter()
            .filter_map(Value::as_str)
            .skip(1)
            .find(|part| !part.starts_with('-'))
            .or_else(|| run.first().and_then(Value::as_str))?;
        let file = script.rsplit(['/', '\\']).next().unwrap_or(script);
        file.split('.').next().unwrap_or(file).to_string()
    } else if map.contains_key("player") {
        "player".into()
    } else if map.contains_key("sleep") {
        "sleep".into()
    } else {
        return None;
    };
    let cleaned: String = raw
        .chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() || c == '_' || c == '-' {
                c
            } else {
                '_'
            }
        })
        .collect();
    (!cleaned.is_empty()).then_some(cleaned)
}

fn valid_id(id: &str) -> bool {
    !id.is_empty()
        && id.len() <= 60
        && id
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || c == '_' || c == '-')
}

/// Makes ids unique within the pipeline: a second `crun` becomes `crun-2`. Explicit duplicates are
/// refused, since a `${steps.<id>}` naming one would be ambiguous.
fn check_ids(steps: &[Step], seen: &mut std::collections::HashSet<String>) -> Result<(), String> {
    for step in steps {
        if !seen.insert(step.id.clone()) {
            return Err(format!(
                "Two steps have the id '{}'. Give each step that shares a tool or script its own 'id'.",
                step.id
            ));
        }
        check_ids(&step.repair, seen)?;
        if let Kind::Player { steps, .. } = &step.kind {
            check_ids(steps, seen)?;
        }
    }
    Ok(())
}

fn unknown_fields(what: &str, map: &Map<String, Value>, known: &[&str]) -> Result<(), String> {
    for key in map.keys() {
        if !known.contains(&key.as_str()) {
            let known_owned: Vec<String> = known.iter().map(|k| k.to_string()).collect();
            let hint = crate::router::closest_name(key, &known_owned)
                .map(|close| format!(" Did you mean '{close}'?"))
                .unwrap_or_default();
            return Err(format!(
                "{what}: '{key}' is not a field here.{hint} Fields: {}.",
                known.join(", ")
            ));
        }
    }
    Ok(())
}

fn string(map: &Map<String, Value>, key: &str) -> Result<Option<String>, String> {
    match map.get(key) {
        None | Some(Value::Null) => Ok(None),
        Some(Value::String(text)) => Ok(Some(text.clone())),
        Some(_) => Err(format!("'{key}' is text.")),
    }
}

fn string_map(map: &Map<String, Value>, key: &str) -> Result<BTreeMap<String, String>, String> {
    match map.get(key) {
        None | Some(Value::Null) => Ok(BTreeMap::new()),
        Some(Value::Object(entries)) => entries
            .iter()
            .map(|(name, value)| match value {
                Value::String(text) => Ok((name.clone(), text.clone())),
                Value::Number(_) | Value::Bool(_) => Ok((name.clone(), value.to_string())),
                _ => Err(format!("'{key}.{name}' is text.")),
            })
            .collect(),
        Some(_) => Err(format!("'{key}' is an object of names to text.")),
    }
}

fn object_or_empty(map: &Map<String, Value>, key: &str) -> Result<Value, String> {
    match map.get(key) {
        None | Some(Value::Null) => Ok(Value::Object(Map::new())),
        Some(Value::Object(object)) => Ok(Value::Object(object.clone())),
        Some(_) => Err(format!("'{key}' is an object: the tool's arguments.")),
    }
}

/// Every step, depth first, with repairs and player blocks' steps: what a dry run walks.
pub fn walk(steps: &[Step]) -> Vec<&Step> {
    let mut all = Vec::new();
    for step in steps {
        all.push(step);
        all.extend(walk(&step.repair));
        if let Kind::Player { steps, .. } = &step.kind {
            all.extend(walk(steps));
        }
    }
    all
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn wing_batch() -> Value {
        json!({
            "label": "wings after-link",
            "instance": "altotest-c1d0ee.server",
            "cwd": "E:/kb/builds/south-alto/commercial",
            "foreach": {"items": ["sa_blk_06_15_p1w", "sa_blk_06_16_p1w"], "as": "pid", "with": "out/${pid}/info.json"},
            "onItemFail": "next",
            "steps": [
                {"run": ["py", "crun.py", "${pid}", "--from", "lift", "--to", "lift"], "retryOn": ["Refused before it ran"]},
                {"id": "write", "job": "apply_ops", "opsFile": "out/${pid}/B.ops.txt", "args": {"expect": "guarded"}},
                {"id": "verify", "tool": "server_verify", "args": {"target": "sa-commercial/${pid}"},
                 "expect": {"differ": 0}, "repair": [{"run": ["py", "cdrive.py", "${pid}", "--repair"]}]},
                {"player": {"name": "MicaAlex", "slots": [8]}, "steps": [
                    {"run": ["py", "cfa.py", "${pid}", "--link"], "expect": {"stdout": "0 missing appliances"}}
                ]},
                {"tool": "client_screenshot", "instance": "altotest-c1d0ee.client", "args": {"views": []},
                 "copyTo": "E:/kb/shots/${pid}", "format": "jpg"}
            ]
        })
    }

    #[test]
    fn a_wing_batch_parses_with_readable_default_ids() {
        let spec = parse(&wing_batch()).unwrap();
        let ids: Vec<&str> = walk(&spec.steps).iter().map(|step| step.id.as_str()).collect();
        assert_eq!(
            ids,
            vec![
                "crun",
                "write",
                "verify",
                "verify.repair.cdrive",
                "player",
                "player.cfa",
                "screenshot"
            ]
        );
        assert_eq!(spec.on_item_fail, OnItemFail::Next);
        assert_eq!(spec.foreach.as_ref().unwrap().name, "pid");
        // A repair gives the step a second attempt by default: it would be pointless otherwise.
        assert_eq!(spec.steps[2].attempts, 2);
        match &spec.steps[4].kind {
            Kind::Tool { copy: Some(copy), .. } => assert_eq!(
                (copy.format.as_str(), copy.quality, copy.max_edge),
                ("jpg", 85, 1600)
            ),
            other => panic!("{other:?}"),
        }
    }

    #[test]
    fn a_misspelt_field_is_named_with_the_one_meant() {
        let error = parse(&json!({"steps": [{"tool": "server_verify", "attemps": 2}]})).unwrap_err();
        assert!(
            error.contains("'attemps'") && error.contains("Did you mean 'attempts'?"),
            "{error}"
        );
    }

    #[test]
    fn a_step_must_do_exactly_one_thing() {
        assert!(
            parse(&json!({"steps": [{"id": "x"}]}))
                .unwrap_err()
                .contains("says nothing to do")
        );
        assert!(
            parse(&json!({"steps": [{"tool": "a", "run": ["b"]}]}))
                .unwrap_err()
                .contains("tool and run")
        );
    }

    #[test]
    fn a_shell_string_is_refused_for_run() {
        let error = parse(&json!({"steps": [{"run": "py crun.py x"}]})).unwrap_err();
        assert!(error.contains("No shell runs it"), "{error}");
    }

    #[test]
    fn player_blocks_do_not_nest_and_repairs_are_not_player_blocks() {
        let nested = json!({"steps": [{"player": {"name": "A"}, "steps": [{"player": {"name": "B"}, "steps": [{"note": "x"}]}]}]});
        assert!(parse(&nested).unwrap_err().contains("cannot hold another"));
        let repair = json!({"steps": [{"tool": "t", "repair": [{"player": {"name": "A"}, "steps": [{"note": "x"}]}]}]});
        assert!(parse(&repair).unwrap_err().contains("cannot be a player block"));
    }

    #[test]
    fn duplicate_ids_are_refused_and_bad_gates_are_caught_at_submit() {
        let twice = json!({"steps": [{"tool": "server_verify"}, {"tool": "server_verify"}]});
        assert!(
            parse(&twice)
                .unwrap_err()
                .contains("Two steps have the id 'verify'")
        );
        let bad_gate = json!({"steps": [{"tool": "t", "expect": {"differ": {"mni": 0}}}]});
        assert!(parse(&bad_gate).unwrap_err().contains("'mni' is not an operator"));
        let bad_regex = json!({"steps": [{"run": ["x"], "expect": {"stdout": "/(/"}}]});
        assert!(parse(&bad_regex).is_err());
    }

    #[test]
    fn a_pipeline_cannot_drive_pipelines() {
        assert!(
            parse(&json!({"steps": [{"tool": "mcmcp_pipeline"}]}))
                .unwrap_err()
                .contains("cannot start")
        );
    }

    #[test]
    fn a_bare_list_is_a_foreach_of_items() {
        let spec = parse(&json!({"foreach": ["a", "b"], "steps": [{"note": "${item}"}]})).unwrap();
        assert_eq!(spec.foreach.unwrap().items.len(), 2);
    }
}
