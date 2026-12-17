//! What a pipeline has done so far: its state, each item's steps and their outcomes, and the short
//! summary an agent reads instead of a transcript.
//!
//! This is the record that is written to disk after every step, so it is also what a restart reads
//! back. Plain data with serde, like the task lists.

use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

use super::schedule::Priority;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum State {
    Queued,
    Running,
    /// Stopped and waiting for someone: an owner's pause, a lease not granted in time, an
    /// emergency stop, a game that went away. `resume` carries on.
    Paused,
    Done,
    /// Stopped at a failed gate. `resume` (after fixing what failed) carries on from that step.
    Failed,
    Cancelled,
    /// The orchestrator stopped while it ran. `resume` carries on, asking about the step in flight.
    Interrupted,
}

impl State {
    pub fn name(self) -> &'static str {
        match self {
            State::Queued => "queued",
            State::Running => "running",
            State::Paused => "paused",
            State::Done => "done",
            State::Failed => "failed",
            State::Cancelled => "cancelled",
            State::Interrupted => "interrupted",
        }
    }

    /// Not running and not about to: what a waiter waits for.
    pub fn is_stopped(self) -> bool {
        !matches!(self, State::Queued | State::Running)
    }

    /// Over for good.
    pub fn is_final(self) -> bool {
        matches!(self, State::Done | State::Cancelled)
    }

    /// The exit code `pipeline wait` ends with in this state.
    pub fn exit_code(self) -> i32 {
        match self {
            State::Done => 0,
            State::Failed => 1,
            State::Paused => 2,
            State::Cancelled => 3,
            State::Interrupted => 4,
            State::Queued | State::Running => 5,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Status {
    Pending,
    Running,
    Ok,
    Failed,
    Skipped,
    /// Was running when the orchestrator stopped: whether it took effect is unknown.
    Interrupted,
}

impl Status {
    pub fn name(self) -> &'static str {
        match self {
            Status::Pending => "pending",
            Status::Running => "running",
            Status::Ok => "ok",
            Status::Failed => "failed",
            Status::Skipped => "skipped",
            Status::Interrupted => "interrupted",
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct StepRecord {
    pub id: String,
    pub status: Status,
    #[serde(default)]
    pub attempts: u32,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub started_ms: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub ended_ms: Option<u64>,
    /// One line: counts for a tool, the last output line for a process, why it failed.
    #[serde(default)]
    pub line: String,
    /// The step's result, kept small: what `${steps.<id>...}` reads.
    #[serde(default, skip_serializing_if = "Value::is_null")]
    pub result: Value,
    /// Files the step made or copied: screenshots, undo points, ops.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub files: Vec<String>,
    /// The process's output, for a run step.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub log: Option<String>,
    /// The undo points the step's writes made, to put the world back with server_undo.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub undo: Vec<String>,
    /// A failed run step's last lines of output, so the summary says why without opening the log.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub tail: Vec<String>,
    #[serde(default)]
    pub optional: bool,
    /// A regions step's place, region by region (#260): what a resume carries on from. Kept apart
    /// from `result`, which is cut to its scalars when large and replaced at the end of each attempt.
    #[serde(default, skip_serializing_if = "Value::is_null")]
    pub cursor: Value,
}

impl StepRecord {
    /// The totals of a step that keeps a cursor (a regions step), one line, shown whole on the
    /// summary's first line rather than cut with the other steps' lines. `line` stays what it is for
    /// every step: how it ended, or why it failed.
    pub fn totals_line(&self) -> Option<&str> {
        self.cursor
            .get("line")
            .and_then(Value::as_str)
            .filter(|line| !line.is_empty())
    }
    pub fn new(id: &str) -> Self {
        Self {
            id: id.to_string(),
            status: Status::Pending,
            attempts: 0,
            started_ms: None,
            ended_ms: None,
            line: String::new(),
            result: Value::Null,
            files: Vec::new(),
            log: None,
            undo: Vec::new(),
            tail: Vec::new(),
            optional: false,
            cursor: Value::Null,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ItemRecord {
    /// The item as a person names it: the pid. Empty for a pipeline with no foreach.
    pub key: String,
    pub status: Status,
    #[serde(default)]
    pub steps: Vec<StepRecord>,
}

impl ItemRecord {
    pub fn new(key: &str) -> Self {
        Self {
            key: key.to_string(),
            status: Status::Pending,
            steps: Vec::new(),
        }
    }

    pub fn step(&self, id: &str) -> Option<&StepRecord> {
        self.steps.iter().find(|step| step.id == id)
    }

    pub fn step_mut(&mut self, id: &str) -> &mut StepRecord {
        if let Some(index) = self.steps.iter().position(|step| step.id == id) {
            return &mut self.steps[index];
        }
        self.steps.push(StepRecord::new(id));
        self.steps.last_mut().expect("pushed just above")
    }
}

/// Where and why a pipeline stopped.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct Stop {
    /// The item's key, if there is a foreach.
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub item: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub step: String,
    /// owner, lease, estop, instance, job, gate, interrupted, cancelled, error, policy.
    pub kind: String,
    pub message: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Run {
    pub id: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub label: Option<String>,
    /// The pipeline as submitted, which is what a resume runs again.
    pub spec: Value,
    pub state: State,
    pub created_ms: u64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub started_ms: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub ended_ms: Option<u64>,
    /// Who submitted it: the client's name, or "cli".
    #[serde(default)]
    pub submitted_by: String,
    pub items: Vec<ItemRecord>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub stop: Option<Stop>,
    /// What it is doing now, while it runs: "waiting for MicaAlex's lease (2nd in line)".
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub activity: Option<String>,
    /// The mcmcp_tasks list mirroring it, for the person watching.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub task_list: Option<String>,
    /// Where its logs and copied files go.
    #[serde(default)]
    pub directory: String,
    /// Bumped on every change, so waiters can tell.
    #[serde(default)]
    pub version: u64,
    /// When it last changed: a step moved, it stopped, someone paused it. 0 in a record written
    /// before this was kept, where the latest of its other times stands in.
    #[serde(default, skip_serializing_if = "is_zero")]
    pub updated_ms: u64,
    /// Put out of the way by a person or an agent: left out of lists unless asked for. Nothing about
    /// the run itself changes, and a resume brings it back.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub archived: bool,
    /// Where it waits in the queue. A record written before priorities were kept is normal.
    #[serde(default, skip_serializing_if = "Priority::is_normal")]
    pub priority: Priority,
}

fn is_zero(value: &u64) -> bool {
    *value == 0
}

impl Run {
    /// When it last changed, for a record that predates `updated_ms` too.
    pub fn last_change(&self) -> u64 {
        [
            Some(self.updated_ms),
            self.ended_ms,
            self.started_ms,
            Some(self.created_ms),
        ]
        .into_iter()
        .flatten()
        .max()
        .unwrap_or(0)
    }

    /// The step in flight or stopped at, as "item / step".
    pub fn position(&self) -> Option<String> {
        if let Some(stop) = &self.stop
            && !stop.step.is_empty()
        {
            return Some(where_(&stop.item, &stop.step));
        }
        for item in &self.items {
            if let Some(step) = item.steps.iter().find(|step| step.status == Status::Running) {
                return Some(where_(&item.key, &step.id));
            }
        }
        None
    }

    fn counts(&self) -> (usize, usize, usize, usize) {
        let mut ok = 0;
        let mut failed = 0;
        let mut skipped = 0;
        let mut pending = 0;
        for item in &self.items {
            match item.status {
                Status::Ok => ok += 1,
                Status::Failed | Status::Interrupted => failed += 1,
                Status::Skipped => skipped += 1,
                Status::Pending | Status::Running => pending += 1,
            }
        }
        (ok, failed, skipped, pending)
    }

    /// The summary an agent reads: about ten lines, whatever the size of the batch.
    pub fn summary(&self, now_ms: u64) -> String {
        let mut lines = Vec::new();
        let label = self
            .label
            .as_deref()
            .map(|label| format!(" '{label}'"))
            .unwrap_or_default();
        let elapsed = match (self.started_ms, self.ended_ms) {
            (Some(start), Some(end)) => format!(" after {}", duration(end.saturating_sub(start))),
            (Some(start), None) => format!(", {} so far", duration(now_ms.saturating_sub(start))),
            _ => String::new(),
        };
        let at = match (&self.stop, self.state) {
            (Some(stop), State::Failed | State::Paused | State::Interrupted | State::Cancelled)
                if !stop.step.is_empty() =>
            {
                format!(" at {}", where_(&stop.item, &stop.step))
            }
            (_, State::Running) => self.position().map(|at| format!(" at {at}")).unwrap_or_default(),
            _ => String::new(),
        };
        let priority = if self.state == State::Queued {
            format!(", {} priority", self.priority.name())
        } else {
            String::new()
        };
        // A region job's totals ride on the first line: it is what wakes the agent (#260).
        let totals = self
            .items
            .iter()
            .flat_map(|item| item.steps.iter())
            .find_map(StepRecord::totals_line)
            .map(|line| format!(" · {line}"))
            .unwrap_or_default();
        lines.push(format!(
            "pipeline {}{label}: {}{priority}{at}{elapsed}{totals}",
            self.id,
            self.state.name().to_uppercase()
        ));
        if let Some(stop) = &self.stop
            && self.state != State::Done
        {
            lines.push(format!("  {}: {}", stop.kind, first_chars(&stop.message, 600)));
        }
        if let Some(activity) = &self.activity
            && !self.state.is_stopped()
        {
            lines.push(format!("  now: {activity}"));
        }
        let keyed = self.items.len() > 1 || self.items.first().is_some_and(|item| !item.key.is_empty());
        if keyed {
            let (ok, failed, skipped, pending) = self.counts();
            let mut parts = vec![format!("{ok} ok")];
            if failed > 0 {
                parts.push(format!("{failed} failed"));
            }
            if skipped > 0 {
                parts.push(format!("{skipped} skipped"));
            }
            if pending > 0 {
                parts.push(format!("{pending} not run"));
            }
            lines.push(format!("  items: {} of {}", parts.join(", "), self.items.len()));
        }
        // One line per item, failures and the one running first; ok ones fill what room is left.
        let mut shown = 0;
        let room = 8;
        let mut order: Vec<&ItemRecord> = self
            .items
            .iter()
            .filter(|item| item.status != Status::Pending)
            .collect();
        order.sort_by_key(|item| match item.status {
            Status::Failed | Status::Interrupted => 0,
            Status::Running => 1,
            _ => 2,
        });
        let mut hidden = 0;
        for item in order {
            if shown >= room {
                hidden += 1;
                continue;
            }
            lines.push(format!("  {}", item_line(item, keyed)));
            shown += 1;
        }
        if hidden > 0 {
            lines.push(format!(
                "  ... {hidden} more item(s); status with detail lists every one"
            ));
        }
        let files = self.files();
        if !files.is_empty() {
            let mut text = files.iter().take(6).cloned().collect::<Vec<_>>().join(" ; ");
            if files.len() > 6 {
                text.push_str(&format!(" ; +{} more", files.len() - 6));
            }
            lines.push(format!("  files: {text}"));
        }
        if !self.directory.is_empty() {
            lines.push(format!("  logs: {}", self.directory));
        }
        match self.state {
            State::Failed | State::Paused | State::Interrupted => lines.push(format!(
                "  resume: mcmcp_pipeline op resume id {id}{how} | mcmcp-orchestrator pipeline resume {id}{flag} --wait",
                id = self.id,
                how = if self.state == State::Interrupted {
                    " rerun true (or skip true)"
                } else {
                    ""
                },
                flag = if self.state == State::Interrupted { " --rerun" } else { "" },
            )),
            _ => {}
        }
        lines.join("\n")
    }

    /// Every file the steps recorded, in order, each once.
    pub fn files(&self) -> Vec<String> {
        let mut files: Vec<String> = Vec::new();
        for item in &self.items {
            for step in &item.steps {
                for file in &step.files {
                    if !files.contains(file) {
                        files.push(file.clone());
                    }
                }
            }
        }
        files
    }

    /// The structured status: the summary's facts as JSON, and with `detail`, every step.
    pub fn to_json(&self, detail: bool, now_ms: u64) -> Value {
        let (ok, failed, skipped, pending) = self.counts();
        let mut json = json!({
            "id": self.id,
            "state": self.state.name(),
            "items": {"total": self.items.len(), "ok": ok, "failed": failed, "skipped": skipped, "notRun": pending},
            "summary": self.summary(now_ms),
        });
        if let Some(label) = &self.label {
            json["label"] = json!(label);
        }
        if self.state == State::Queued || !self.priority.is_normal() {
            json["priority"] = json!(self.priority.name());
        }
        if let Some(stop) = &self.stop {
            json["stop"] = serde_json::to_value(stop).unwrap_or(Value::Null);
        }
        if let Some(position) = self.position() {
            json["at"] = json!(position);
        }
        if let Some(activity) = &self.activity
            && !self.state.is_stopped()
        {
            json["activity"] = json!(activity);
        }
        let files = self.files();
        if !files.is_empty() {
            json["files"] = json!(files);
        }
        if !self.directory.is_empty() {
            json["directory"] = json!(self.directory);
        }
        if let Some(list) = &self.task_list {
            json["taskList"] = json!(list);
        }
        json["exitCode"] = json!(self.state.exit_code());
        json["submittedBy"] = json!(self.submitted_by);
        json["created"] = json!(self.created_ms);
        if let Some(started) = self.started_ms {
            json["started"] = json!(started);
        }
        if let Some(ended) = self.ended_ms {
            json["ended"] = json!(ended);
        }
        json["updated"] = json!(self.last_change());
        if self.archived {
            json["archived"] = json!(true);
        }
        if detail {
            // Every step the spec has, in order, so a viewer can show what is still to come.
            if let Ok(spec) = super::spec::parse(&self.spec) {
                json["plan"] = json!(
                    super::spec::walk(&spec.steps)
                        .iter()
                        .map(|step| &step.id)
                        .collect::<Vec<_>>()
                );
            }
            json["steps"] = Value::Array(
                self.items
                    .iter()
                    .map(|item| {
                        json!({
                            "item": item.key,
                            "status": item.status.name(),
                            "steps": item.steps.iter().map(|step| {
                                let mut entry = json!({"id": step.id, "status": step.status.name()});
                                if step.attempts > 1 { entry["attempts"] = json!(step.attempts); }
                                if !step.line.is_empty() { entry["line"] = json!(step.line); }
                                if let Some(log) = &step.log { entry["log"] = json!(log); }
                                if !step.files.is_empty() { entry["files"] = json!(step.files); }
                                if let (Some(start), Some(end)) = (step.started_ms, step.ended_ms) {
                                    entry["ms"] = json!(end.saturating_sub(start));
                                }
                                entry
                            }).collect::<Vec<_>>(),
                        })
                    })
                    .collect(),
            );
        }
        json
    }
}

fn where_(item: &str, step: &str) -> String {
    if item.is_empty() {
        step.to_string()
    } else {
        format!("{item} / {step}")
    }
}

fn item_line(item: &ItemRecord, keyed: bool) -> String {
    let mut parts = Vec::new();
    let mut failure = None;
    for step in &item.steps {
        let text = match step.status {
            // Its totals are on the first line already.
            Status::Ok if step.line.is_empty() || step.totals_line().is_some() => step.id.clone(),
            Status::Ok => format!("{} {}", step.id, first_chars(&step.line, 60)),
            Status::Failed if step.optional => format!("{} failed (optional)", step.id),
            Status::Failed | Status::Interrupted => {
                failure = Some(step);
                format!("{} {}", step.id, step.status.name().to_uppercase())
            }
            Status::Running => format!("{} running", step.id),
            Status::Skipped => format!("{} skipped", step.id),
            Status::Pending => continue,
        };
        parts.push(text);
    }
    let head = if keyed {
        format!("{} {}", item.key, item.status.name())
    } else {
        "steps:".to_string()
    };
    let mut line = format!("{head}  {}", parts.join(" · "));
    let undo: Vec<&str> = item
        .steps
        .iter()
        .flat_map(|step| step.undo.iter().map(String::as_str))
        .collect();
    if !undo.is_empty() {
        let mut text = undo.iter().take(4).copied().collect::<Vec<_>>().join(", ");
        if undo.len() > 4 {
            text.push_str(&format!(" +{} more", undo.len() - 4));
        }
        line.push_str(&format!("\n    undo: {text}"));
    }
    if let Some(step) = failure {
        let attempts = if step.attempts > 1 {
            format!(" after {} attempts", step.attempts)
        } else {
            String::new()
        };
        line.push_str(&format!(
            "\n    {} failed{attempts}: {}",
            step.id,
            first_chars(&step.line, 400)
        ));
        for tail in &step.tail {
            line.push_str(&format!("\n    | {}", first_chars(tail, 200)));
        }
        if let Some(log) = &step.log {
            line.push_str(&format!("\n    log: {log}"));
        }
    }
    line
}

pub fn first_chars(text: &str, limit: usize) -> String {
    let text = text.trim();
    if text.chars().count() <= limit {
        return text.to_string();
    }
    let cut: String = text.chars().take(limit.saturating_sub(3)).collect();
    format!("{cut}...")
}

pub fn duration(ms: u64) -> String {
    let seconds = ms / 1000;
    if seconds < 90 {
        format!("{seconds}s")
    } else if seconds < 90 * 60 {
        format!("{}m", (seconds + 30) / 60)
    } else {
        format!("{}h{:02}m", seconds / 3600, (seconds % 3600) / 60)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn run_of(items: &[&str]) -> Run {
        Run {
            id: "p7".into(),
            label: Some("wings".into()),
            spec: json!({}),
            state: State::Running,
            created_ms: 0,
            started_ms: Some(0),
            ended_ms: None,
            submitted_by: "claude-code".into(),
            items: items.iter().map(|key| ItemRecord::new(key)).collect(),
            stop: None,
            activity: None,
            task_list: None,
            directory: "C:/state/pipelines/p7".into(),
            version: 0,
            updated_ms: 0,
            archived: false,
            priority: Priority::Normal,
        }
    }

    #[test]
    fn a_failed_batch_reads_in_a_few_lines_with_the_failure_in_full() {
        let mut run = run_of(&["a", "b", "c"]);
        for (key, ok) in [("a", true), ("b", false)] {
            let item = run.items.iter_mut().find(|item| item.key == key).unwrap();
            let write = item.step_mut("write");
            write.status = Status::Ok;
            write.line = "written 18420".into();
            let verify = item.step_mut("verify");
            verify.status = if ok { Status::Ok } else { Status::Failed };
            verify.attempts = if ok { 1 } else { 2 };
            verify.line = if ok {
                "differ 0".into()
            } else {
                "differ is 3, expected 0".into()
            };
            item.status = if ok { Status::Ok } else { Status::Failed };
        }
        run.state = State::Failed;
        run.ended_ms = Some(41 * 60 * 1000);
        run.stop = Some(Stop {
            item: "b".into(),
            step: "verify".into(),
            kind: "gate".into(),
            message: "differ is 3, expected 0".into(),
        });
        let text = run.summary(0);
        let lines: Vec<&str> = text.lines().collect();
        assert_eq!(lines[0], "pipeline p7 'wings': FAILED at b / verify after 41m");
        assert!(text.contains("items: 1 ok, 1 failed, 1 not run of 3"), "{text}");
        // The failed item comes first, with its failure in full.
        assert!(
            lines[3].starts_with("  b failed  write written 18420 · verify FAILED"),
            "{text}"
        );
        assert!(
            text.contains("verify failed after 2 attempts: differ is 3, expected 0"),
            "{text}"
        );
        assert!(text.contains("resume: mcmcp_pipeline op resume id p7"), "{text}");
        assert!(lines.len() <= 12, "{text}");
    }

    #[test]
    fn a_large_batch_stays_short() {
        let keys: Vec<String> = (0..40).map(|n| format!("pid{n}")).collect();
        let refs: Vec<&str> = keys.iter().map(String::as_str).collect();
        let mut run = run_of(&refs);
        for item in &mut run.items {
            item.status = Status::Ok;
            item.step_mut("crun").status = Status::Ok;
        }
        run.state = State::Done;
        let text = run.summary(0);
        assert!(text.contains("32 more item(s)"), "{text}");
        assert!(text.lines().count() <= 13, "{text}");
    }

    #[test]
    fn exit_codes_tell_a_waiting_script_what_happened() {
        assert_eq!(State::Done.exit_code(), 0);
        assert_eq!(State::Failed.exit_code(), 1);
        assert_eq!(State::Paused.exit_code(), 2);
        assert!(State::Paused.is_stopped() && !State::Running.is_stopped());
    }

    #[test]
    fn durations_read_naturally() {
        assert_eq!(duration(42_000), "42s");
        assert_eq!(duration(41 * 60_000), "41m");
        assert_eq!(duration(3 * 3_600_000 + 5 * 60_000), "3h05m");
    }
}
