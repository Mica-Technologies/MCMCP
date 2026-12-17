//! Pipelines (#243): a whole build recipe handed to the orchestrator to run unattended.
//!
//! # Why
//!
//! Builder agents spent most of their tokens driving fixed sequences by hand — write, verify,
//! repair, wait for the shared player, link, shoot, register — and ran out of context half way
//! through recipes they had already planned. A pipeline is that recipe as data: the orchestrator
//! runs it, stops at the first failed gate, and wakes the agent once at the end.
//!
//! # Why here and not in the game
//!
//! Half of a real recipe is local: Python checks, registers kept through other services, logs in a
//! knowledge base. The orchestrator is the long-lived process on the agent's machine, it already
//! reaches every game, and it outlives any one agent session.
//!
//! # Layout
//!
//! - [`spec`] — the pipeline as written, parsed with messages a model can act on
//! - [`template`] — `${...}` placeholders
//! - [`expect`] — gates
//! - [`record`] — what has happened, and the summary
//! - [`process`] — local processes, in a Job Object so cancelling ends them all
//! - [`images`] — copying screenshots out as JPEG
//! - [`schedule`] — which queued pipeline starts next, and how many run at once
//! - [`runner`] — the executor, and the store that keeps runs on disk
//! - [`regions`] — region files into and out of a server (#260): `mcmcp_regions`, and the step it
//!   submits

pub mod expect;
#[cfg(test)]
mod game_tests;
pub mod images;
pub mod process;
pub mod record;
#[cfg(test)]
mod region_tests;
pub mod regions;
pub mod runner;
pub mod schedule;
pub mod spec;
pub mod template;

pub use runner::Pipelines;
