//! Which queued pipeline starts next (#250).
//!
//! # Why
//!
//! The queue was first come, first served behind a fixed four slots. One lead session had a handful
//! of build batches that agents were waiting on and about nineteen long, unhurried proof sweeps in
//! the queue at once: in submit order, the sweeps either starved the builds or waited hours behind
//! them. A pipeline now carries a priority, and a person sets how many run at once and, optionally,
//! how many of those may be `low`.
//!
//! # Rules
//!
//! - Queued pipelines start in priority order (`high`, `normal`, `low`), first come first served
//!   within one priority.
//! - A running pipeline is never pre-empted. Lowering a cap only holds back what is queued.
//! - A `low` pipeline the low cap holds back does not hold back a `normal` one queued behind it.
//!
//! [`Queue`] is the decision and nothing else: no clock, no tasks, no locks. The runner holds it
//! under a lock and does what it says, which is what makes the ordering testable on its own.

use anyhow::{Context, Result};
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;
use std::path::{Path, PathBuf};

use crate::control::Authority;

/// How soon a queued pipeline starts, against the others waiting.
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash, Default, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Priority {
    High,
    #[default]
    Normal,
    Low,
}

impl Priority {
    pub fn name(self) -> &'static str {
        match self {
            Priority::High => "high",
            Priority::Normal => "normal",
            Priority::Low => "low",
        }
    }

    pub fn parse(text: &str) -> Result<Self, String> {
        match text.trim().to_ascii_lowercase().as_str() {
            "high" => Ok(Priority::High),
            "normal" => Ok(Priority::Normal),
            "low" => Ok(Priority::Low),
            other => Err(format!("'priority' is high, normal or low, not '{other}'.")),
        }
    }

    pub fn is_normal(&self) -> bool {
        *self == Priority::Normal
    }
}

/// The most pipelines a person may let run at once.
pub const MAX_RUNNING_CEILING: usize = 32;

/// How many pipelines run at once. A person's setting, kept in the state directory.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Limits {
    #[serde(default = "default_max_running")]
    pub max_running: usize,
    /// At most this many `low` pipelines at once, within `max_running`. `None`: no cap of its own.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub max_running_low: Option<usize>,
}

fn default_max_running() -> usize {
    4
}

impl Default for Limits {
    fn default() -> Self {
        Self {
            max_running: default_max_running(),
            max_running_low: None,
        }
    }
}

impl Limits {
    pub fn path(state: &Path) -> PathBuf {
        state.join("pipeline-settings.json")
    }

    /// Reads the settings; a missing or damaged file is the defaults, never an error. A value out of
    /// range is brought into it.
    pub fn load(state: &Path) -> Self {
        std::fs::read_to_string(Self::path(state))
            .ok()
            .and_then(|text| serde_json::from_str::<Limits>(&text).ok())
            .unwrap_or_default()
            .bounded()
    }

    pub fn save(&self, state: &Path) -> Result<()> {
        let path = Self::path(state);
        let temporary = path.with_extension("json.tmp");
        std::fs::write(&temporary, serde_json::to_vec_pretty(self)?)?;
        std::fs::rename(&temporary, &path).with_context(|| format!("replacing {}", path.display()))?;
        Ok(())
    }

    fn bounded(self) -> Self {
        Self {
            max_running: self.max_running.clamp(1, MAX_RUNNING_CEILING),
            max_running_low: self.max_running_low.map(|low| low.min(MAX_RUNNING_CEILING)),
        }
    }

    /// Changes the caps. `max_running_low: Some(None)` removes the low cap; `None` leaves it. A
    /// person's operation: it decides how much of the machine and the games pipelines take.
    pub fn set(
        &mut self,
        max_running: Option<usize>,
        max_running_low: Option<Option<usize>>,
        authority: Authority,
    ) -> Result<()> {
        authority.require_human("Changing how many pipelines run at once")?;
        if let Some(max) = max_running {
            anyhow::ensure!(
                (1..=MAX_RUNNING_CEILING).contains(&max),
                "the most pipelines running at once is 1 to {MAX_RUNNING_CEILING}, not {max}"
            );
            self.max_running = max;
        }
        if let Some(low) = max_running_low {
            if let Some(low) = low {
                anyhow::ensure!(
                    low <= MAX_RUNNING_CEILING,
                    "the low cap is 0 to {MAX_RUNNING_CEILING} (0 holds every low pipeline), not {low}"
                );
            }
            self.max_running_low = low;
        }
        Ok(())
    }

    /// "running 2 of 4", with the low cap when there is one.
    pub fn describe(&self, running: usize, running_low: usize) -> String {
        match self.max_running_low {
            Some(low) => format!(
                "running {running} of {} (low: {running_low} of {low})",
                self.max_running
            ),
            None => format!("running {running} of {}", self.max_running),
        }
    }
}

#[derive(Debug, Clone)]
struct Waiting {
    id: String,
    priority: Priority,
    /// Order of arrival: first come, first served within a priority.
    seq: u64,
}

/// What is waiting and what is running, and the one decision: who starts next.
#[derive(Debug, Default)]
pub struct Queue {
    waiting: Vec<Waiting>,
    running: BTreeMap<String, Priority>,
    next_seq: u64,
}

impl Queue {
    /// Adds a pipeline at the back of its priority. False, and nothing changes, if it is already
    /// waiting or running: a pipeline is never in the queue twice.
    pub fn enqueue(&mut self, id: &str, priority: Priority) -> bool {
        if self.contains(id) {
            return false;
        }
        self.waiting.push(Waiting {
            id: id.to_string(),
            priority,
            seq: self.next_seq,
        });
        self.next_seq += 1;
        true
    }

    pub fn contains(&self, id: &str) -> bool {
        self.running.contains_key(id) || self.waiting.iter().any(|waiting| waiting.id == id)
    }

    pub fn is_running(&self, id: &str) -> bool {
        self.running.contains_key(id)
    }

    /// Gives a pipeline a new priority. One waiting keeps its place in arrival order; one running
    /// goes on running and counts toward the low cap as its new priority. False if it is neither.
    pub fn reprioritize(&mut self, id: &str, priority: Priority) -> bool {
        if let Some(running) = self.running.get_mut(id) {
            *running = priority;
            return true;
        }
        match self.waiting.iter_mut().find(|waiting| waiting.id == id) {
            Some(waiting) => {
                waiting.priority = priority;
                true
            }
            None => false,
        }
    }

    /// Takes a pipeline out, waiting or running: it was cancelled, or it ended.
    pub fn remove(&mut self, id: &str) -> bool {
        let before = self.waiting.len();
        self.waiting.retain(|waiting| waiting.id != id);
        self.running.remove(id).is_some() || self.waiting.len() != before
    }

    pub fn running(&self) -> usize {
        self.running.len()
    }

    pub fn running_low(&self) -> usize {
        self.running
            .values()
            .filter(|priority| **priority == Priority::Low)
            .count()
    }

    /// Waiting pipelines in the order they would start were every cap open.
    pub fn waiting(&self) -> Vec<(String, Priority)> {
        let mut order: Vec<&Waiting> = self.waiting.iter().collect();
        order.sort_by_key(|waiting| (waiting.priority, waiting.seq));
        order
            .into_iter()
            .map(|waiting| (waiting.id.clone(), waiting.priority))
            .collect()
    }

    /// 1 for the next to start, were every cap open. `None` if it is not waiting.
    pub fn position(&self, id: &str) -> Option<usize> {
        self.waiting()
            .iter()
            .position(|(waiting, _)| waiting == id)
            .map(|index| index + 1)
    }

    /// The waiting pipeline that may start now, if any.
    pub fn next(&self, limits: &Limits) -> Option<&str> {
        if self.running.len() >= limits.max_running {
            return None;
        }
        let low_full = limits
            .max_running_low
            .is_some_and(|cap| self.running_low() >= cap);
        self.waiting
            .iter()
            .filter(|waiting| !(low_full && waiting.priority == Priority::Low))
            .min_by_key(|waiting| (waiting.priority, waiting.seq))
            .map(|waiting| waiting.id.as_str())
    }

    /// Moves every pipeline that may start now from waiting to running, in order. Their ids.
    pub fn start_next(&mut self, limits: &Limits) -> Vec<String> {
        let mut started = Vec::new();
        while let Some(id) = self.next(limits).map(str::to_string) {
            let index = self
                .waiting
                .iter()
                .position(|waiting| waiting.id == id)
                .expect("next names a waiting pipeline");
            let waiting = self.waiting.remove(index);
            self.running.insert(waiting.id.clone(), waiting.priority);
            started.push(waiting.id);
        }
        started
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn limits(max: usize, low: Option<usize>) -> Limits {
        Limits {
            max_running: max,
            max_running_low: low,
        }
    }

    fn queue(entries: &[(&str, Priority)]) -> Queue {
        let mut queue = Queue::default();
        for (id, priority) in entries {
            assert!(queue.enqueue(id, *priority));
        }
        queue
    }

    #[test]
    fn queued_pipelines_start_by_priority_and_in_arrival_order_within_one() {
        let mut queue = queue(&[
            ("low1", Priority::Low),
            ("n1", Priority::Normal),
            ("low2", Priority::Low),
            ("high1", Priority::High),
            ("n2", Priority::Normal),
        ]);
        assert_eq!(queue.position("high1"), Some(1));
        assert_eq!(queue.position("low2"), Some(5));
        assert_eq!(
            queue.start_next(&limits(5, None)),
            vec!["high1", "n1", "n2", "low1", "low2"]
        );
    }

    #[test]
    fn no_more_start_than_the_cap_and_a_finished_one_frees_its_slot() {
        let mut queue = queue(&[
            ("a", Priority::Normal),
            ("b", Priority::Normal),
            ("c", Priority::Normal),
        ]);
        let limits = limits(2, None);
        assert_eq!(queue.start_next(&limits), vec!["a", "b"]);
        assert!(queue.start_next(&limits).is_empty());
        assert!(queue.remove("a"));
        assert_eq!(queue.start_next(&limits), vec!["c"]);
        assert_eq!(queue.running(), 2);
    }

    #[test]
    fn a_running_pipeline_is_never_pre_empted_by_a_higher_priority_arrival() {
        let mut queue = queue(&[("sweep", Priority::Low)]);
        let limits = limits(1, None);
        assert_eq!(queue.start_next(&limits), vec!["sweep"]);
        queue.enqueue("build", Priority::High);
        assert!(queue.start_next(&limits).is_empty());
        assert!(queue.is_running("sweep"));
        queue.remove("sweep");
        assert_eq!(queue.start_next(&limits), vec!["build"]);
    }

    #[test]
    fn the_low_cap_holds_back_low_pipelines_but_not_the_normal_ones_behind_them() {
        let mut queue = queue(&[
            ("low1", Priority::Low),
            ("low2", Priority::Low),
            ("low3", Priority::Low),
            ("n1", Priority::Normal),
        ]);
        // Normal first by priority, then one low: the cap is 1.
        assert_eq!(queue.start_next(&limits(4, Some(1))), vec!["n1", "low1"]);
        assert_eq!(queue.running_low(), 1);
        queue.enqueue("n2", Priority::Normal);
        assert_eq!(queue.start_next(&limits(4, Some(1))), vec!["n2"]);
        assert!(queue.start_next(&limits(4, Some(1))).is_empty());
        // The low one ends: the next low takes its place.
        queue.remove("low1");
        assert_eq!(queue.start_next(&limits(4, Some(1))), vec!["low2"]);
    }

    #[test]
    fn a_low_cap_of_zero_holds_every_low_pipeline_in_the_queue() {
        let mut queue = queue(&[("low1", Priority::Low), ("n1", Priority::Normal)]);
        assert_eq!(queue.start_next(&limits(4, Some(0))), vec!["n1"]);
        assert!(queue.start_next(&limits(4, Some(0))).is_empty());
        assert_eq!(queue.start_next(&limits(4, None)), vec!["low1"]);
    }

    #[test]
    fn raising_the_cap_starts_waiting_pipelines_at_once_and_lowering_it_stops_none() {
        let mut queue = queue(&[
            ("a", Priority::Normal),
            ("b", Priority::Normal),
            ("c", Priority::Normal),
            ("d", Priority::Normal),
        ]);
        assert_eq!(queue.start_next(&limits(1, None)), vec!["a"]);
        assert_eq!(queue.start_next(&limits(3, None)), vec!["b", "c"]);
        // Lowered under what runs: nothing stops, nothing more starts until enough have ended.
        assert!(queue.start_next(&limits(1, None)).is_empty());
        assert_eq!(queue.running(), 3);
        queue.remove("a");
        queue.remove("b");
        assert!(queue.start_next(&limits(1, None)).is_empty());
        queue.remove("c");
        assert_eq!(queue.start_next(&limits(1, None)), vec!["d"]);
    }

    #[test]
    fn a_pipeline_cancelled_while_queued_leaves_the_queue_and_never_starts() {
        let mut queue = queue(&[("a", Priority::Normal), ("b", Priority::Normal)]);
        assert!(queue.remove("a"));
        assert!(!queue.contains("a"));
        assert!(!queue.remove("a"));
        assert_eq!(queue.start_next(&limits(4, None)), vec!["b"]);
    }

    #[test]
    fn a_pipeline_is_never_queued_twice() {
        let mut queue = queue(&[("a", Priority::Normal)]);
        assert!(!queue.enqueue("a", Priority::High));
        assert_eq!(queue.start_next(&limits(4, None)), vec!["a"]);
        assert!(!queue.enqueue("a", Priority::Normal));
        assert!(queue.start_next(&limits(4, None)).is_empty());
    }

    #[test]
    fn a_resumed_pipeline_queues_again_at_the_back_of_its_priority() {
        let mut queue = queue(&[("old", Priority::Low)]);
        assert_eq!(queue.start_next(&limits(1, None)), vec!["old"]);
        queue.enqueue("later-low", Priority::Low);
        queue.enqueue("normal", Priority::Normal);
        // It paused: it leaves, and resuming puts it back with its priority.
        queue.remove("old");
        queue.enqueue("old", Priority::Low);
        assert_eq!(
            queue.waiting(),
            vec![
                ("normal".to_string(), Priority::Normal),
                ("later-low".to_string(), Priority::Low),
                ("old".to_string(), Priority::Low),
            ]
        );
    }

    #[test]
    fn reprioritizing_a_queued_pipeline_moves_it_and_keeps_its_arrival_order() {
        let mut queue = queue(&[
            ("n1", Priority::Normal),
            ("low1", Priority::Low),
            ("n2", Priority::Normal),
        ]);
        assert!(queue.reprioritize("low1", Priority::Normal));
        assert_eq!(queue.position("low1"), Some(2));
        assert!(queue.reprioritize("n2", Priority::High));
        assert_eq!(queue.position("n2"), Some(1));
        assert!(!queue.reprioritize("nobody", Priority::High));
    }

    #[test]
    fn a_running_pipeline_made_low_counts_toward_the_low_cap() {
        let mut queue = queue(&[("a", Priority::Normal), ("low1", Priority::Low)]);
        assert_eq!(queue.start_next(&limits(1, Some(1))), vec!["a"]);
        assert!(queue.reprioritize("a", Priority::Low));
        queue.enqueue("b", Priority::Normal);
        let limits = limits(3, Some(1));
        assert_eq!(queue.start_next(&limits), vec!["b"]);
    }

    #[test]
    fn settings_out_of_range_or_damaged_fall_back_to_what_is_allowed() {
        let state = std::env::temp_dir().join(format!("mcmcp-limits-{}", std::process::id()));
        std::fs::create_dir_all(&state).unwrap();
        assert_eq!(Limits::load(&state), Limits::default());
        std::fs::write(Limits::path(&state), "{not json").unwrap();
        assert_eq!(Limits::load(&state), Limits::default());
        std::fs::write(Limits::path(&state), r#"{"maxRunning": 0, "maxRunningLow": 99}"#).unwrap();
        assert_eq!(Limits::load(&state), limits(1, Some(MAX_RUNNING_CEILING)));
        let mut set = Limits::default();
        set.set(Some(6), Some(Some(1)), Authority::Human).unwrap();
        set.save(&state).unwrap();
        assert_eq!(Limits::load(&state), limits(6, Some(1)));
        let _ = std::fs::remove_dir_all(&state);
    }

    #[test]
    fn only_a_person_may_change_how_many_pipelines_run() {
        let mut set = Limits::default();
        assert!(set.set(Some(8), None, Authority::Model).is_err());
        assert_eq!(set, Limits::default());
        assert!(set.set(Some(0), None, Authority::Human).is_err());
        set.set(None, Some(Some(2)), Authority::Human).unwrap();
        set.set(None, Some(None), Authority::Human).unwrap();
        assert_eq!(set, Limits::default());
        assert_eq!(set.describe(2, 0), "running 2 of 4");
        set.max_running_low = Some(1);
        assert_eq!(set.describe(2, 1), "running 2 of 4 (low: 1 of 1)");
    }
}
