//! The headless MCMCP orchestrator.
//!
//! This binary is the whole product minus the window. The desktop app in Phase 3 links the same
//! core crate and answers the same channels; nothing it does is unavailable here. That is deliberate
//! and is the rule the design is built on — the GUI is a client of the core, not a privileged layer
//! inside it — and the only way to keep it honest is for the headless path to be the one that gets
//! used.
//!
//! Logging goes to **stderr**, always. `serve --stdio` puts MCP traffic on stdout, and a stray log
//! line there is a protocol violation that presents as an MCP client silently failing to start.

use anyhow::{Context, Result};
use clap::{Parser, Subcommand};
use mcmcp_orchestrator_core::control::Authority;
use mcmcp_orchestrator_core::events::{Actor, EventLog, Filter, Level};
use mcmcp_orchestrator_core::link::listener::{ApprovalOutcome, ApprovalRequest, LinkContext};
use mcmcp_orchestrator_core::policy::{Class, Rule};
use mcmcp_orchestrator_core::registry::Registry;
use mcmcp_orchestrator_core::router::Router;
use mcmcp_orchestrator_core::store::ApprovalStore;
use mcmcp_orchestrator_core::tasks::TaskStore;
use mcmcp_orchestrator_core::trust::TrustedRoots;
use mcmcp_orchestrator_core::{catalogue, control, event_relay, link, paths, stdio};
use std::io::Write;
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tokio::net::TcpListener;
use tokio::sync::mpsc;
use tracing::{debug, info, warn};

#[derive(Parser)]
#[command(
    name = "mcmcp-orchestrator",
    version,
    about = "One MCP endpoint for every linked Minecraft instance"
)]
struct Cli {
    /// Port game instances dial. Must match `orchestrator.orchestratorPort` in each game's config.
    #[arg(long, default_value_t = 25580, global = true)]
    link_port: u16,

    /// Where approvals and caches live. Overrides the platform default.
    #[arg(long, global = true)]
    state_dir: Option<String>,

    #[command(subcommand)]
    command: Command,
}

#[derive(Subcommand)]
enum Command {
    /// Accept instance links and serve MCP over stdin/stdout.
    Serve {
        /// Refuse instances that have not been approved, instead of approving on first connection.
        ///
        /// Trust on first use is the default because the alternative in a headless process is an
        /// instance that can never be approved: nothing is on screen to ask. With this set, an
        /// unknown instance is refused with `pending-approval` and keeps retrying, so approving it
        /// later connects it without restarting anything.
        #[arg(long)]
        strict_approval: bool,

        /// Accept links but do not serve MCP on stdout. For proving a link works.
        #[arg(long)]
        no_stdio: bool,

        /// Port for the game events WebSocket (`ws://127.0.0.1:<port>/events`). 0 turns it off.
        #[arg(long, default_value_t = mcmcp_orchestrator_core::events_ws::DEFAULT_EVENTS_PORT)]
        events_port: u16,
    },
    /// Stream game events — chat, joins, leaves, deaths, advancements, commands — from every linked
    /// game, one JSON object per line on stdout.
    ///
    /// Made for a watcher such as Claude Code's Monitor: each line is one notification. Every event
    /// carries its `instance` and a `cursor`; pass the last cursor seen per game back with --resume
    /// after a restart and nothing in between is lost. Notice lines (`link`, `orchestrator`,
    /// `unsupported`, `reset`, `missed`, `error`) say when the stream itself changed, so silence
    /// always means nothing happened. Needs the orchestrator app running.
    Events {
        /// Only these event types: chat, join, leave, death, advancement, command.
        #[arg(long, value_delimiter = ',')]
        types: Vec<String>,

        /// Only events about these players (case-insensitive names).
        #[arg(long, value_delimiter = ',')]
        players: Vec<String>,

        /// Never events about these players: usually the agent's own.
        #[arg(long, value_delimiter = ',')]
        exclude_players: Vec<String>,

        /// Only events whose text contains this, case-insensitively, such as "@Claude".
        #[arg(long)]
        contains: Option<String>,

        /// Only these instances (repeatable). Every connected game by default.
        #[arg(long)]
        instance: Vec<String>,

        /// Resume a game from a cursor an earlier line carried (repeatable, one per game).
        #[arg(long)]
        resume: Vec<String>,

        /// Start each game from the oldest event it still holds, rather than from now.
        #[arg(long)]
        backlog: bool,

        /// Port the orchestrator app's MCP socket listens on.
        #[arg(long, default_value_t = mcmcp_orchestrator_core::mcp_socket::DEFAULT_MCP_PORT)]
        port: u16,

        /// Print the WebSocket URL for these filters, token included, and exit.
        #[arg(long)]
        ws_url: bool,

        /// The WebSocket port --ws-url names.
        #[arg(long, default_value_t = mcmcp_orchestrator_core::events_ws::DEFAULT_EVENTS_PORT)]
        events_port: u16,
    },
    /// Bridge an MCP client's stdio to a running orchestrator app.
    ///
    /// This is what goes in an MCP client's configuration when the desktop app is what serves it:
    /// the app cannot use stdio itself, because its own stdin and stdout belong to whatever
    /// launched it, and an MCP client expects to spawn what it talks to.
    Shim {
        /// Port the app is listening on.
        #[arg(long, default_value_t = mcmcp_orchestrator_core::mcp_socket::DEFAULT_MCP_PORT)]
        mcp_port: u16,

        /// Do not try to start the app if nothing is listening.
        #[arg(long)]
        no_launch: bool,
    },

    /// List instances the orchestrator knows about, connected or not.
    Instances,

    /// Approve an instance so it may connect.
    ///
    /// Only needed with --strict-approval; the default approves on first use.
    Approve {
        /// The instance id, as shown by `instances`.
        instance: String,
    },

    /// Revoke an instance. A running orchestrator disconnects it within a couple of seconds.
    Revoke { instance: String },

    /// Rename an instance, so it can be told apart from the others.
    Label { instance: String, label: String },

    /// Approve, ahead of time, every new instance whose game directory is under this one.
    ///
    /// For agent worktrees: `trust-root <repo>/.claude/worktrees` covers every dev client an agent
    /// starts from one, so none of them waits on a click nobody is there to give. Each is still
    /// logged and listed, and can be revoked. Ignored while strict approval is on.
    TrustRoot {
        /// The directory. Relative paths are taken from the current directory.
        directory: String,
    },

    /// Stop trusting a directory added with `trust-root`. Instances already approved stay approved.
    UntrustRoot { directory: String },

    /// List the trusted directories.
    TrustedRoots,

    /// Read or change the gating policy.
    Policy {
        /// Which class of tool: read-only, mutating, or destructive.
        #[arg(long, value_parser = parse_class)]
        class: Option<Class>,

        /// What to do with it: allow, ask, or deny. `ask` needs the desktop app; headless denies.
        #[arg(long, value_parser = parse_rule)]
        rule: Option<Rule>,

        /// Apply to one instance rather than to the default for all of them.
        #[arg(long)]
        instance: Option<String>,

        /// Require destructive calls to name their instance rather than following focus.
        #[arg(long)]
        require_explicit_instance: Option<bool>,
    },

    /// Run, watch and control build pipelines (`mcmcp_pipeline`) from a shell. Needs the app running.
    ///
    /// `wait` blocks until the pipeline stops and exits with what happened — 0 done, 1 failed,
    /// 2 paused, 3 cancelled, 4 interrupted, 5 still running when --timeout-minutes passed — after
    /// printing its short summary. Made for a watcher such as Claude Code's background commands:
    /// the exit is the wake-up, and the summary is the whole report.
    Pipeline {
        #[command(subcommand)]
        op: PipelineOp,

        /// Port the orchestrator app's MCP socket listens on.
        #[arg(long, default_value_t = mcmcp_orchestrator_core::mcp_socket::DEFAULT_MCP_PORT, global = true)]
        port: u16,

        /// Print the JSON status rather than the summary.
        #[arg(long, global = true)]
        json: bool,
    },
    /// Read the event log.
    Log {
        /// Only this instance.
        #[arg(long)]
        instance: Option<String>,

        /// Only this actor: model, human, or system.
        #[arg(long, value_parser = parse_actor)]
        actor: Option<Actor>,

        /// Substring to search the rendered summaries for.
        #[arg(long)]
        grep: Option<String>,

        /// How many entries to show.
        #[arg(long, default_value_t = 50)]
        limit: usize,

        /// Print each entry as JSON, for pasting into a conversation or a bug report.
        #[arg(long)]
        json: bool,
    },
}

#[derive(Subcommand)]
enum PipelineOp {
    /// Submit a pipeline from a JSON file (its spec, or {"spec": ...}). Prints its summary, id first.
    Submit {
        /// The spec file; '-' reads stdin.
        file: String,
        /// Check and expand every step, run nothing.
        #[arg(long)]
        dry_run: bool,
        /// Then wait for it, as `pipeline wait` does.
        #[arg(long)]
        wait: bool,
        /// With --wait: give up waiting after this many minutes (exit 5). The pipeline runs on.
        #[arg(long)]
        timeout_minutes: Option<u64>,
        /// Who is submitting, as the person watching knows you ("UIA Agent"). Shown in the app.
        #[arg(long)]
        by: Option<String>,
        /// Where it waits in the queue: high, normal or low. Overrides the spec's own.
        #[arg(long)]
        priority: Option<String>,
    },
    /// Move a pipeline in the queue: high, normal or low. One already running goes on running.
    Reprioritize { id: String, priority: String },
    /// Show, or change, how many pipelines run at once. Saved in the state directory; a running
    /// orchestrator picks a change up within a couple of seconds. A person's setting: no tool
    /// changes it.
    Config {
        /// The most pipelines running at once (1 to 32; default 4).
        #[arg(long)]
        max_running: Option<usize>,
        /// The most `low` pipelines running at once, within --max-running; 'none' removes the cap.
        #[arg(long)]
        max_running_low: Option<String>,
    },
    /// Block until the pipeline stops; print its summary; exit 0 done, 1 failed, 2 paused,
    /// 3 cancelled, 4 interrupted, 5 timed out waiting.
    Wait {
        id: String,
        /// Give up waiting after this many minutes (exit 5). The pipeline runs on.
        #[arg(long)]
        timeout_minutes: Option<u64>,
    },
    /// Its summary now.
    Status {
        id: String,
        /// Every step of every item.
        #[arg(long)]
        detail: bool,
    },
    /// Recent pipelines, newest first. Archived ones are left out unless --all.
    List {
        #[arg(long, default_value_t = 20)]
        limit: u64,
        /// Include archived pipelines.
        #[arg(long)]
        all: bool,
    },
    /// Stop it: the step in flight is stopped and every process it started is ended.
    Cancel { id: String },
    /// Pause it once the step in flight ends.
    Pause { id: String },
    /// Put stopped pipelines out of the way: `list` and the app leave them out. Nothing is deleted.
    Archive {
        #[arg(required = true)]
        ids: Vec<String>,
    },
    /// Bring archived pipelines back.
    Unarchive {
        #[arg(required = true)]
        ids: Vec<String>,
    },
    /// Carry on from where it stopped. With no option, a failed step (in every failed item) runs
    /// again; a step in flight at a restart runs again only if that is safe, otherwise it asks for
    /// --rerun or --skip.
    Resume {
        id: String,
        /// Run again the step that was in flight when the orchestrator stopped.
        #[arg(long)]
        rerun: bool,
        /// Count the failed step it stopped at (and any step in flight at a restart) as skipped, and go on.
        #[arg(long)]
        skip: bool,
        /// Run again from this step ('step', in every failed item, or 'item / step'): it and every
        /// step after it run; a failed step before it is skipped, not run again.
        #[arg(long)]
        from: Option<String>,
        /// A corrected spec file to run from now on (same foreach items); done steps stay done.
        #[arg(long)]
        spec: Option<String>,
        /// Then wait for it, as `pipeline wait` does.
        #[arg(long)]
        wait: bool,
        /// With --wait: give up waiting after this many minutes (exit 5). The pipeline runs on.
        #[arg(long)]
        timeout_minutes: Option<u64>,
    },
}

fn parse_class(value: &str) -> Result<Class, String> {
    match value.replace('-', "_").to_lowercase().as_str() {
        "read_only" | "readonly" | "read" => Ok(Class::ReadOnly),
        "mutating" | "mutate" | "write" => Ok(Class::Mutating),
        "destructive" => Ok(Class::Destructive),
        other => Err(format!(
            "unknown class '{other}'; expected read-only, mutating or destructive"
        )),
    }
}

fn parse_rule(value: &str) -> Result<Rule, String> {
    match value.to_lowercase().as_str() {
        "allow" => Ok(Rule::Allow),
        "ask" => Ok(Rule::Ask),
        "deny" => Ok(Rule::Deny),
        other => Err(format!("unknown rule '{other}'; expected allow, ask or deny")),
    }
}

fn parse_actor(value: &str) -> Result<Actor, String> {
    match value.to_lowercase().as_str() {
        "model" => Ok(Actor::Model),
        "human" | "person" => Ok(Actor::Human),
        "system" => Ok(Actor::System),
        other => Err(format!(
            "unknown actor '{other}'; expected model, human or system"
        )),
    }
}

#[tokio::main]
async fn main() -> Result<()> {
    let cli = Cli::parse();

    // The state directory has to exist before the log inside it can be opened. `--state-dir` is
    // applied first for the same reason: it decides where that directory is.
    if let Some(state_dir) = &cli.state_dir {
        // SAFETY: set once, before any task that reads it is spawned.
        unsafe { std::env::set_var("MCMCP_ORCHESTRATOR_HOME", state_dir) };
    }
    let _ = paths::ensure_state_directory();

    // stderr, always — stdout belongs to MCP — and a file beside it, so a run launched detached
    // still leaves its warnings somewhere readable.
    mcmcp_orchestrator_core::logging::init();

    match cli.command {
        Command::Serve {
            strict_approval,
            no_stdio,
            events_port,
        } => serve(cli.link_port, !strict_approval, no_stdio, events_port).await,
        Command::Events {
            types,
            players,
            exclude_players,
            contains,
            instance,
            resume,
            backlog,
            port,
            ws_url,
            events_port,
        } => {
            let mut subscription = event_relay::Subscription {
                types: types.into_iter().map(|kind| kind.to_lowercase()).collect(),
                players,
                exclude_players,
                contains: contains.filter(|text| !text.is_empty()),
                instances: instance,
                backlog,
                ..Default::default()
            };
            for cursor in &resume {
                subscription
                    .add_resume(cursor)
                    .map_err(|error| anyhow::anyhow!(error))?;
            }
            subscription.validate().map_err(|error| anyhow::anyhow!(error))?;
            if ws_url {
                print_ws_url(&subscription, events_port)
            } else {
                stream_events(subscription, port).await
            }
        }
        Command::Shim { mcp_port, no_launch } => {
            let result = shim(mcp_port, !no_launch).await;
            // Exit here rather than returning. Returning drops the runtime, and the drop waits for
            // the stdin pump's blocking read, which tokio cannot cancel. An MCP client between calls
            // writes nothing, so a shim whose app had gone kept running, looking connected to its
            // client and holding the installed binary locked against an upgrade.
            let code = match result {
                Ok(()) => 0,
                Err(error) => {
                    warn!(error = %format!("{error:#}"), "the shim stopped");
                    // Not eprintln!: that panics if the client has already closed stderr.
                    let _ = writeln!(std::io::stderr(), "Error: {error:?}");
                    1
                }
            };
            std::process::exit(code);
        }
        Command::Instances => list_instances(),
        Command::Approve { instance } => approve(&instance),
        Command::Revoke { instance } => revoke(&instance),
        Command::Label { instance, label } => set_label(&instance, &label),
        Command::TrustRoot { directory } => trust_root(&directory),
        Command::UntrustRoot { directory } => untrust_root(&directory),
        Command::TrustedRoots => list_trusted_roots(),
        Command::Policy {
            class,
            rule,
            instance,
            require_explicit_instance,
        } => policy_command(class, rule, instance.as_deref(), require_explicit_instance),
        Command::Log {
            instance,
            actor,
            grep,
            limit,
            json,
        } => show_log(instance, actor, grep, limit, json),
        Command::Pipeline { op, port, json } => {
            let code = match pipeline_command(op, port, json).await {
                Ok(code) => code,
                Err(error) => {
                    let _ = writeln!(std::io::stderr(), "Error: {error:#}");
                    6
                }
            };
            std::process::exit(code);
        }
    }
}

/// One `mcmcp_pipeline` call through the app; the tool's structured result, or its error text.
async fn pipeline_call(
    call: &event_relay::SocketCall,
    arguments: serde_json::Value,
) -> Result<std::result::Result<serde_json::Value, String>> {
    use event_relay::McpCall;
    let result = call
        .call(
            "tools/call",
            serde_json::json!({"name": "mcmcp_pipeline", "arguments": arguments}),
        )
        .await?;
    let text = result
        .pointer("/content/0/text")
        .and_then(serde_json::Value::as_str)
        .unwrap_or("")
        .to_string();
    if result.get("isError").and_then(serde_json::Value::as_bool) == Some(true) {
        return Ok(Err(text));
    }
    Ok(Ok(result
        .get("structuredContent")
        .cloned()
        .unwrap_or(serde_json::Value::Null)))
}

async fn connect_app(port: u16) -> Result<event_relay::SocketCall> {
    use mcmcp_orchestrator_core::mcp_socket;
    let token = mcp_socket::read_token(&paths::state_directory()?)
        .context("reading the orchestrator's token; start the orchestrator app once to create it")?;
    event_relay::SocketCall::connect(port, &token).await
}

fn print_pipeline(value: &serde_json::Value, json: bool) {
    if json {
        println!("{}", serde_json::to_string(value).unwrap_or_default());
    } else if let Some(summary) = value.get("summary").and_then(serde_json::Value::as_str) {
        println!("{summary}");
    } else {
        println!("{}", serde_json::to_string(value).unwrap_or_default());
    }
}

/// A spec from a JSON file ('-' is stdin): the spec itself, or {"spec": ...}.
fn read_spec_file(file: &str) -> Result<serde_json::Value> {
    let text = if file == "-" {
        let mut text = String::new();
        std::io::Read::read_to_string(&mut std::io::stdin(), &mut text)?;
        text
    } else {
        std::fs::read_to_string(file).with_context(|| format!("reading {file}"))?
    };
    let mut spec: serde_json::Value =
        serde_json::from_str(&text).with_context(|| format!("{file} is not JSON"))?;
    if let Some(inner) = spec.get("spec").filter(|_| spec.get("steps").is_none()) {
        spec = inner.clone();
    }
    Ok(spec)
}

/// Runs `pipeline <op>`; the process's exit code.
async fn pipeline_command(op: PipelineOp, port: u16, json: bool) -> Result<i32> {
    use serde_json::json;
    // A person's setting, so not through the tool the app serves to agents: the file, as `policy`.
    let op = match op {
        PipelineOp::Config {
            max_running,
            max_running_low,
        } => {
            pipeline_config(max_running, max_running_low.as_deref(), json)?;
            return Ok(0);
        }
        op => op,
    };
    let call = connect_app(port).await?;
    let (arguments, then_wait) = match op {
        PipelineOp::Submit {
            file,
            dry_run,
            wait,
            timeout_minutes,
            by,
            priority,
        } => {
            let spec = read_spec_file(&file)?;
            let mut arguments = json!({"op": "submit", "spec": spec, "dryRun": dry_run});
            if let Some(by) = by {
                arguments["by"] = json!(by);
            }
            if let Some(priority) = priority {
                arguments["priority"] = json!(priority);
            }
            (arguments, (wait && !dry_run).then_some(timeout_minutes))
        }
        PipelineOp::Wait { id, timeout_minutes } => {
            return wait_for_pipeline(call, port, &id, timeout_minutes, json).await;
        }
        PipelineOp::Status { id, detail } => (json!({"op": "status", "id": id, "detail": detail}), None),
        PipelineOp::List { limit, all } => {
            match pipeline_call(
                &call,
                json!({"op": "list", "limit": limit, "includeArchived": all}),
            )
            .await?
            {
                Ok(value) => {
                    if json {
                        println!("{}", serde_json::to_string(&value).unwrap_or_default());
                    } else {
                        if let Some(slots) = value["slots"].as_str() {
                            println!("{slots}");
                        }
                        for run in value["pipelines"].as_array().into_iter().flatten() {
                            let state = match run["queuePosition"].as_u64() {
                                Some(position) => format!("queued #{position}"),
                                None => run["state"].as_str().unwrap_or("").to_string(),
                            };
                            println!(
                                "{:<10} {:<11} {}",
                                run["id"].as_str().unwrap_or(""),
                                state,
                                run["line"].as_str().unwrap_or("")
                            );
                        }
                    }
                    return Ok(0);
                }
                Err(message) => {
                    eprintln!("{message}");
                    return Ok(6);
                }
            }
        }
        PipelineOp::Cancel { id } => (json!({"op": "cancel", "id": id}), None),
        PipelineOp::Pause { id } => (json!({"op": "pause", "id": id}), None),
        PipelineOp::Reprioritize { id, priority } => (
            json!({"op": "reprioritize", "id": id, "priority": priority}),
            None,
        ),
        PipelineOp::Config { .. } => unreachable!("answered above, without the app"),
        PipelineOp::Archive { ids } => (json!({"op": "archive", "ids": ids}), None),
        PipelineOp::Unarchive { ids } => (json!({"op": "unarchive", "ids": ids}), None),
        PipelineOp::Resume {
            id,
            rerun,
            skip,
            from,
            spec,
            wait,
            timeout_minutes,
        } => {
            let mut arguments = json!({"op": "resume", "id": id, "rerun": rerun, "skip": skip});
            if let Some(from) = from {
                arguments["from"] = json!(from);
            }
            if let Some(file) = spec {
                arguments["spec"] = read_spec_file(&file)?;
            }
            (arguments, wait.then_some(timeout_minutes))
        }
    };
    match pipeline_call(&call, arguments).await? {
        Ok(value) => {
            if let Some(timeout) = then_wait
                && let Some(id) = value.get("id").and_then(serde_json::Value::as_str)
            {
                eprintln!("{id} running; waiting");
                let id = id.to_string();
                return wait_for_pipeline(call, port, &id, timeout, json).await;
            }
            if value.get("dryRun").is_some() {
                println!("{}", serde_json::to_string_pretty(&value).unwrap_or_default());
                return Ok(if value["ok"].as_bool() == Some(true) { 0 } else { 1 });
            }
            print_pipeline(&value, json);
            Ok(0)
        }
        Err(message) => {
            eprintln!("{message}");
            Ok(6)
        }
    }
}

/// `pipeline config`: prints how many pipelines run at once, after changing it if asked. Writes the
/// settings file as a person ([`Authority::Human`]); the running orchestrator follows the file.
fn pipeline_config(max_running: Option<usize>, max_running_low: Option<&str>, json: bool) -> Result<()> {
    use mcmcp_orchestrator_core::pipeline::schedule::Limits;
    let state = paths::ensure_state_directory()?;
    let mut limits = Limits::load(&state);
    let low = match max_running_low.map(str::trim) {
        None => None,
        Some(text) if ["none", "off", "unset"].contains(&text.to_ascii_lowercase().as_str()) => Some(None),
        Some(text) => Some(Some(text.parse::<usize>().with_context(|| {
            format!("--max-running-low is a number or 'none', not '{text}'")
        })?)),
    };
    if max_running.is_some() || low.is_some() {
        limits.set(max_running, low, Authority::Human)?;
        limits.save(&state)?;
        if !json {
            println!(
                "Saved to {}. A running orchestrator picks this up within a couple of seconds: a raise \
                 starts queued pipelines then; a lowering stops none that run.",
                Limits::path(&state).display()
            );
        }
    }
    if json {
        println!("{}", serde_json::to_string(&limits)?);
    } else {
        println!("max running:     {}", limits.max_running);
        println!(
            "max running low: {}",
            limits
                .max_running_low
                .map(|low| low.to_string())
                .unwrap_or_else(|| "none".into())
        );
    }
    Ok(())
}

/// Waits for a pipeline to stop, over as many two-minute status calls as it takes, reconnecting if
/// the app restarts. Prints the summary and returns the state's exit code.
async fn wait_for_pipeline(
    mut call: event_relay::SocketCall,
    port: u16,
    id: &str,
    timeout_minutes: Option<u64>,
    json: bool,
) -> Result<i32> {
    use event_relay::McpCall;
    use serde_json::json;
    let deadline =
        timeout_minutes.map(|minutes| tokio::time::Instant::now() + Duration::from_secs(minutes * 60));
    let mut away_since: Option<tokio::time::Instant> = None;
    loop {
        let wait = match deadline {
            Some(deadline) => deadline
                .saturating_duration_since(tokio::time::Instant::now())
                .as_secs()
                .min(110),
            None => 110,
        };
        match pipeline_call(&call, json!({"op": "status", "id": id, "wait": wait})).await {
            Ok(Ok(value)) => {
                away_since = None;
                let state = value["state"].as_str().unwrap_or("");
                let stopped = !matches!(state, "queued" | "running");
                let timed_out = deadline.is_some_and(|deadline| tokio::time::Instant::now() >= deadline);
                if stopped || timed_out {
                    print_pipeline(&value, json);
                    return Ok(if stopped {
                        value["exitCode"].as_i64().unwrap_or(5) as i32
                    } else {
                        5
                    });
                }
            }
            Ok(Err(message)) => {
                eprintln!("{message}");
                return Ok(6);
            }
            Err(error) => {
                // The app went away: it restarts, and the pipeline comes back interrupted.
                let since = *away_since.get_or_insert_with(tokio::time::Instant::now);
                if since.elapsed() > Duration::from_secs(600) {
                    return Err(error.context("the orchestrator app has been away for 10 minutes"));
                }
                tokio::time::sleep(Duration::from_secs(5)).await;
                if call.is_closed()
                    && let Ok(again) = connect_app(port).await
                {
                    call = again;
                }
            }
        }
    }
}

/// Relays an MCP client's stdio to and from the app; see [`mcmcp_orchestrator_core::shim`].
///
/// A pump rather than a translator: lines pass through byte for byte, and the relay parses them only
/// enough to answer, hold and replay across a lost connection.
///
/// Reads the token from the state directory rather than taking one as an argument. An MCP client
/// configuration containing a secret is a secret in a file people paste into issues.
async fn shim(mcp_port: u16, may_launch: bool) -> Result<()> {
    use mcmcp_orchestrator_core::{mcp_socket, shim};

    let state = paths::state_directory()?;

    // The shim lives as long as its client: closing stdin is how MCP says it is done, and the app
    // going away is no longer a reason to end (#159) — the relay answers what was in flight and
    // reattaches, so the client's session, and every tool in it, survives an app restart.
    shim::run(tokio::io::stdin(), tokio::io::stdout(), move |launch| {
        let state = state.clone();
        async move {
            let stream = match connect(mcp_port).await {
                Ok(stream) => stream,
                Err(_) if launch && may_launch => {
                    // Nothing listening. Starting the app is the entire point of the shim being a
                    // separate process: an MCP client connecting is what brings the orchestrator
                    // up, so there is no "did I remember to start it?" step.
                    launch_app()?;
                    wait_for_app(mcp_port).await?
                }
                Err(error) => {
                    anyhow::bail!(
                        "nothing is listening on 127.0.0.1:{mcp_port} ({error}). Start the MCMCP \
                         Orchestrator app, or drop --no-launch and this will start it."
                    );
                }
            };
            // Read on every attempt: the app writes it on its first run, which may be this one.
            let token = mcp_socket::read_token(&state).context(
                "reading the orchestrator's token. It is written when the app first runs; if it has \
                 never run on this machine, start it once.",
            )?;
            shim::attach(stream, &token).await
        }
    })
    .await
}

/// Prints the events WebSocket URL for a subscription, token included.
///
/// The token is what makes the URL work, and it lives in a file whose path differs by platform; a
/// watcher that needs a URL asks for this rather than assembling one. It is the events token, which
/// opens the event stream and nothing else: never the MCP token, which a URL would leak into shell
/// history and transcripts. Created here if no orchestrator has made it yet; one started later reads
/// the same file.
fn print_ws_url(subscription: &event_relay::Subscription, events_port: u16) -> Result<()> {
    let token = mcmcp_orchestrator_core::mcp_socket::ensure_events_token(&paths::state_directory()?)
        .context("preparing the events token")?;
    let mut url = format!(
        "ws://127.0.0.1:{events_port}/events?token={}",
        event_relay::percent_encode(&token)
    );
    let query = subscription.to_query();
    if !query.is_empty() {
        url.push('&');
        url.push_str(&query);
    }
    println!("{url}");
    Ok(())
}

/// One line on stdout, flushed: a watcher that reads lines sees each the moment it is written.
///
/// False once stdout is gone, which is the watcher saying it has stopped.
fn emit_line(line: &serde_json::Value) -> bool {
    let mut out = std::io::stdout().lock();
    let text = serde_json::to_string(line).unwrap_or_default();
    writeln!(out, "{text}").is_ok() && out.flush().is_ok()
}

/// Streams events to stdout until stdout closes, reconnecting to the app if it goes away.
///
/// The first connection failing is an error: nothing is running, and a watcher should hear that at
/// once. After that, losing the app is a notice line and a retry, with every game's cursor kept, so a
/// restarted app picks the stream up where it stopped.
async fn stream_events(subscription: event_relay::Subscription, port: u16) -> Result<()> {
    use mcmcp_orchestrator_core::mcp_socket;
    use serde_json::json;

    let state = paths::state_directory()?;
    let states = event_relay::States::default();
    let mut connected_once = false;
    let mut backoff = Duration::from_secs(1);
    loop {
        let attached = match mcp_socket::read_token(&state) {
            Ok(token) => event_relay::SocketCall::connect(port, &token).await,
            Err(error) => Err(error
                .context("reading the orchestrator's token; start the orchestrator app once to create it")),
        };
        let call = match attached {
            Ok(call) => call,
            Err(error) if !connected_once => {
                emit_line(&json!({"type": "error", "message": format!("{error:#}")}));
                return Err(error);
            }
            Err(error) => {
                debug!(error = %format!("{error:#}"), "the orchestrator is still away");
                tokio::time::sleep(backoff).await;
                backoff = (backoff * 2).min(Duration::from_secs(30));
                continue;
            }
        };
        if connected_once {
            emit_line(&json!({"type": "orchestrator", "state": "up"}));
        }
        connected_once = true;
        backoff = Duration::from_secs(1);

        let (sink, mut lines) = mpsc::channel::<serde_json::Value>(256);
        let relay = tokio::spawn(event_relay::run_with(
            Arc::new(call),
            subscription.clone(),
            sink,
            Arc::clone(&states),
        ));
        while let Some(line) = lines.recv().await {
            if !emit_line(&line) {
                relay.abort();
                return Ok(());
            }
        }
        // The relay ended, so the app did: it only returns once its transport has closed.
        let reason = match relay.await {
            Ok(Err(error)) => format!("{error:#}"),
            _ => "the connection closed".to_string(),
        };
        if !emit_line(&json!({"type": "orchestrator", "state": "down", "message": reason})) {
            return Ok(());
        }
        tokio::time::sleep(backoff).await;
    }
}

async fn connect(port: u16) -> Result<tokio::net::TcpStream> {
    Ok(tokio::net::TcpStream::connect(("127.0.0.1", port)).await?)
}

/// Starts the desktop app beside this process and leaves it running.
///
/// Looked for next to this binary first, which is where an installer puts them both.
fn launch_app() -> Result<()> {
    let executable = std::env::current_exe()?;
    let directory = executable.parent().unwrap_or_else(|| std::path::Path::new("."));
    let candidate = directory.join(if cfg!(windows) {
        "mcmcp-orchestrator-app.exe"
    } else {
        "mcmcp-orchestrator-app"
    });

    let program = if candidate.exists() {
        candidate
    } else {
        "mcmcp-orchestrator-app".into()
    };
    info!(app = %program.display(), "starting the orchestrator app");
    // Detached, with no stdio. The app outlives this shim, and a spawn that inherits handles leaves
    // it holding this shim's stdout (a Claude Code session's MCP pipe) and stderr (a pipe that breaks
    // the moment that session closes). The app logs to its own file and has no use for either.
    let mut command = std::process::Command::new(&program);
    command
        .stdin(std::process::Stdio::null())
        .stdout(std::process::Stdio::null())
        .stderr(std::process::Stdio::null());
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        const DETACHED_PROCESS: u32 = 0x0000_0008;
        const CREATE_NEW_PROCESS_GROUP: u32 = 0x0000_0200;
        command.creation_flags(DETACHED_PROCESS | CREATE_NEW_PROCESS_GROUP);
    }
    command.spawn().with_context(|| {
        format!(
            "could not start {}. Install the MCMCP Orchestrator app, or start it yourself and run \
             this again.",
            program.display()
        )
    })?;
    Ok(())
}

/// Waits for the app to come up, rather than racing it.
async fn wait_for_app(port: u16) -> Result<tokio::net::TcpStream> {
    for _ in 0..60 {
        tokio::time::sleep(Duration::from_millis(250)).await;
        if let Ok(stream) = connect(port).await {
            return Ok(stream);
        }
    }
    anyhow::bail!("the orchestrator app did not start listening on 127.0.0.1:{port} within 15s")
}

// ----------------------------------------------------------------------------------
// Human-only operations
//
// These are the ones a model must never reach. The authority check lives in the core so
// there is exactly one of it; running them here is what "the CLI can do everything,
// because the CLI is you" means.
// ----------------------------------------------------------------------------------

/// Turns whatever a person typed into the game id the store is keyed by.
///
/// Approval, revocation and labelling are per game; routing is per endpoint. Someone copying an id
/// out of a tool result or the app's roster has an endpoint id in hand, and refusing it because the
/// store has never heard of `atm9-3f2a1c.client` would be technically true and useless.
fn game_of(store: &mcmcp_orchestrator_core::store::ApprovalStore, instance: &str) -> Option<String> {
    store.game_of(instance)
}

fn approve(instance: &str) -> Result<()> {
    let store = open_store()?;
    let mut store = store.lock().expect("store lock");
    let known = game_of(&store, instance).and_then(|game| store.get(&game).cloned());
    let Some(known) = known else {
        anyhow::bail!(
            "this orchestrator has never seen an instance called '{instance}'. It has to connect \
             once before it can be approved — start the game, then run this again."
        );
    };
    // Re-approving through the stored hash: the raw secret is not here and must not be.
    store.approve_known(
        &known.id,
        &known.secret_hash,
        &known.label,
        known.game_directory.as_deref(),
    );
    store.save()?;
    println!("Approved {instance}. It will connect on its next attempt, within about 30 seconds.");
    Ok(())
}

fn revoke(instance: &str) -> Result<()> {
    let store = open_store()?;
    let mut store = store.lock().expect("store lock");
    let game = game_of(&store, instance);
    if !game.map(|game| store.revoke(&game)).unwrap_or(false) {
        anyhow::bail!("this orchestrator has never seen an instance called '{instance}'");
    }
    store.save()?;
    println!(
        "Revoked {instance}. A running orchestrator disconnects it within a couple of seconds; it \
         will keep retrying and being refused until you approve it again."
    );
    Ok(())
}

fn set_label(instance: &str, label: &str) -> Result<()> {
    let store = open_store()?;
    let mut store = store.lock().expect("store lock");
    let game = game_of(&store, instance);
    // Renames the game, which is to say both of its endpoints. The label is what somebody typed to
    // mean "this Minecraft install", not "the client half of it".
    if !game.map(|game| store.set_label(&game, label)).unwrap_or(false) {
        anyhow::bail!("this orchestrator has never seen an instance called '{instance}'");
    }
    store.save()?;
    println!("{instance} is now \"{label}\".");
    Ok(())
}

fn trust_root(directory: &str) -> Result<()> {
    paths::ensure_state_directory()?;
    let path = paths::trusted_roots_path()?;
    let mut roots = TrustedRoots::load(&path)?;
    // Absolute, so the root means the same thing to the app as it did in this shell. Not
    // canonicalised: that would resolve links, and on Windows add a `\\?\` prefix nobody typed.
    let absolute = std::path::absolute(directory)
        .with_context(|| format!("making {directory} absolute"))?
        .display()
        .to_string();
    if !roots.add(&absolute) {
        println!("{absolute} is already trusted.");
        return Ok(());
    }
    roots.save(&path)?;
    println!(
        "Trusted {absolute}. A new instance whose game directory is under it is approved when it \
         first connects{}, and pipelines may run the scripts in it.",
        if open_store()?.lock().expect("store lock").strict_approval() {
            " — but strict approval is on, which overrides this until it is turned off"
        } else {
            ""
        }
    );
    if !std::path::Path::new(&absolute).is_dir() {
        println!("(It does not exist yet; that is fine if it will.)");
    }
    Ok(())
}

fn untrust_root(directory: &str) -> Result<()> {
    let path = paths::trusted_roots_path()?;
    let mut roots = TrustedRoots::load(&path)?;
    // Either spelling: as listed, or as typed relative to here.
    let absolute = std::path::absolute(directory)
        .map(|path| path.display().to_string())
        .unwrap_or_else(|_| directory.to_string());
    if !(roots.remove(directory) | roots.remove(&absolute)) {
        anyhow::bail!("{directory} is not a trusted root; `trusted-roots` lists them");
    }
    roots.save(&path)?;
    println!(
        "No longer trusting {directory}. Instances already approved from under it stay approved; \
         revoke them to undo that."
    );
    Ok(())
}

fn list_trusted_roots() -> Result<()> {
    let roots = TrustedRoots::load(&paths::trusted_roots_path()?)?;
    if roots.roots.is_empty() {
        println!("No trusted roots. Add one with `trust-root <directory>`.");
    }
    for root in &roots.roots {
        println!("{root}");
    }
    Ok(())
}

fn policy_command(
    class: Option<Class>,
    rule: Option<Rule>,
    instance: Option<&str>,
    require_explicit_instance: Option<bool>,
) -> Result<()> {
    let state = paths::ensure_state_directory()?;
    let path = control::policy_path(&state);
    let mut policy = control::load_policy(&path)?;

    let mut changed = false;
    match (class, rule) {
        (Some(class), Some(rule)) => {
            policy.set_rule(instance, class, rule);
            changed = true;
        }
        (Some(_), None) | (None, Some(_)) => {
            anyhow::bail!("--class and --rule go together; give both or neither");
        }
        (None, None) => {}
    }
    if let Some(require) = require_explicit_instance {
        policy.require_explicit_instance_for_destructive = require;
        changed = true;
    }

    if changed {
        control::save_policy(&path, &policy)?;
        println!(
            "Saved to {}. A running orchestrator picks this up within a couple of seconds.",
            path.display()
        );
    }

    println!(
        "default          read-only={:?} mutating={:?} destructive={:?}",
        policy.defaults.read_only, policy.defaults.mutating, policy.defaults.destructive
    );
    for (id, rules) in &policy.per_instance {
        println!(
            "{id:<16} read-only={:?} mutating={:?} destructive={:?}",
            rules.read_only, rules.mutating, rules.destructive
        );
    }
    println!(
        "destructive calls must name their instance: {}",
        policy.require_explicit_instance_for_destructive
    );
    Ok(())
}

fn show_log(
    instance: Option<String>,
    actor: Option<Actor>,
    grep: Option<String>,
    limit: usize,
    as_json: bool,
) -> Result<()> {
    // Read from the file rather than a running process: the most valuable moment for this log is
    // after something went wrong, which is frequently after the thing that went wrong stopped.
    let path = paths::event_log_path()?;
    let text = match std::fs::read_to_string(&path) {
        Ok(text) => text,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
            println!("No events recorded yet ({}).", path.display());
            return Ok(());
        }
        Err(error) => return Err(error.into()),
    };

    let filter = Filter {
        instance,
        actor,
        text: grep,
        ..Filter::default()
    };
    let log = EventLog::in_memory();
    for line in text.lines() {
        if line.trim().is_empty() {
            continue;
        }
        // A truncated final line is normal — the file is appended to by a live process.
        if let Ok(event) = serde_json::from_str(line) {
            log.record(event);
        }
    }

    for event in log.slice(&filter, limit) {
        if as_json {
            println!("{}", serde_json::to_string(&event)?);
        } else {
            let marker = match event.level {
                Level::Error => "!!",
                Level::Warn => " !",
                _ => "  ",
            };
            println!("{marker} {:>14} {:?} {}", event.at, event.actor, event.summary());
        }
    }
    Ok(())
}

fn open_store() -> Result<Arc<Mutex<ApprovalStore>>> {
    paths::ensure_state_directory()?;
    let path = paths::approval_store_path()?;
    let store = ApprovalStore::load(&path)
        .with_context(|| format!("loading the approval store at {}", path.display()))?;
    Ok(Arc::new(Mutex::new(store)))
}

fn list_instances() -> Result<()> {
    let store = open_store()?;
    let store = store.lock().expect("store lock");

    let known: Vec<_> = store.all().collect();
    if known.is_empty() {
        println!("No instances have connected yet.");
        return Ok(());
    }
    for instance in known {
        let state = if instance.revoked { "revoked" } else { "approved" };
        println!(
            "{:<24} {:<10} {}",
            instance.id,
            state,
            instance
                .game_directory
                .as_deref()
                .unwrap_or("(unknown directory)")
        );
        println!("{:<24} {}", "", instance.label);
        if !instance.endpoints.is_empty() {
            // The game id is what an approval is filed under; these are what a call can be routed
            // to. A singleplayer world has both, and they are not interchangeable.
            let addressable: Vec<String> = instance
                .endpoints
                .iter()
                .map(|side| format!("{}.{side}", instance.id))
                .collect();
            println!("{:<24} {}", "", addressable.join("  "));
        }
    }
    Ok(())
}

async fn serve(link_port: u16, trust_on_first_use: bool, no_stdio: bool, events_port: u16) -> Result<()> {
    let store = open_store()?;
    store
        .lock()
        .expect("store lock")
        .set_strict_approval(!trust_on_first_use);

    let registry = Arc::new(Registry::new());
    let (events_tx, mut events_rx) = mpsc::unbounded_channel();
    let (approvals_tx, approvals_rx) = mpsc::channel::<ApprovalRequest>(8);

    spawn_approver(approvals_rx, trust_on_first_use);

    // The event log goes to disk as well as memory. The most valuable moment for it is after
    // something has gone wrong, which is frequently after the process that recorded it stopped.
    let events = EventLog::with_file(paths::event_log_path()?, EVENT_LOG_LIMIT_BYTES);
    let policy_path = control::policy_path(&paths::state_directory()?);
    let policy = Arc::new(Mutex::new(control::load_policy(&policy_path)?));

    let router = Arc::new(
        Router::new(Arc::clone(&registry), Arc::clone(&store))
            .with_events(events.clone())
            .with_policy(Arc::clone(&policy))
            .with_tasks(Arc::new(TaskStore::load(paths::tasks_directory()?)?))
            .with_pipelines(Arc::new(mcmcp_orchestrator_core::pipeline::Pipelines::load(
                paths::pipelines_directory()?,
                paths::state_directory()?,
            )?))
            .with_thumbnails(paths::thumbnails_directory()?),
    );
    router.attach_pipelines();
    tokio::spawn(router.pipelines().watch_settings());
    tokio::spawn(Arc::clone(&router).watch_tasks());
    tokio::spawn(mcmcp_orchestrator_core::storage::retention_loop(
        Arc::clone(&router),
        paths::state_directory()?,
    ));

    // Seed the tool surface from the last session. Without this, a client that connects before any
    // game is up sees only the roster tool and plans around having no others.
    let cache_path = paths::catalogue_cache_path()?;
    if let Some(cached) = catalogue::load_cache(&cache_path) {
        info!(tools = cached.tools.len(), "restored the cached tool catalogue");
        router.restore_cache(cached);
    }

    // Instance traffic reaches the client through the router, which rewrites what changed meaning
    // on the way across — resource URIs, log lines, catalogue changes.
    {
        let router = Arc::clone(&router);
        let cache_path = cache_path.clone();
        tokio::spawn(async move {
            while let Some(event) = events_rx.recv().await {
                router.handle_upstream(event).await;
                // Persist after each change rather than at exit: the orchestrator is killed far
                // more often than it is asked to stop, and a cache only written on a clean exit is
                // a cache that is usually stale.
                if let Some(aggregate) = router.cached_aggregate()
                    && let Err(error) = catalogue::save_cache(&cache_path, &aggregate)
                {
                    warn!(%error, "could not save the catalogue cache");
                }
            }
        });
    }

    spawn_control_watcher(
        Arc::clone(&store),
        Arc::clone(&policy),
        Arc::clone(&registry),
        policy_path,
        events.clone(),
    );

    let address = format!("127.0.0.1:{link_port}");
    let listener = match TcpListener::bind(&address).await {
        Ok(listener) => listener,
        Err(error) if error.kind() == std::io::ErrorKind::AddrInUse => {
            // Almost always a second orchestrator, and the advice is to use that one rather than
            // this. Worth saying: an MCP client sees only that the command exited, and "address in
            // use" on its own leaves somebody hunting for which address and whose.
            anyhow::bail!(
                concat!(
                    "Another orchestrator is already listening on {}. ",
                    "Only one can accept instance links at a time.\n",
                    "\n",
                    "If the desktop app is running, point your MCP client at it instead:\n",
                    "    mcmcp-orchestrator shim\n",
                    "\n",
                    "To run a second one anyway — a separate set of games on a separate port — ",
                    "give it its own with --link-port and its own state with --state-dir, and set ",
                    "orchestrator.orchestratorPort to match in each game's config."
                ),
                address
            );
        }
        Err(error) => {
            return Err(error).with_context(|| format!("binding the link listener on {address}"));
        }
    };

    let context = LinkContext {
        registry: Arc::clone(&registry),
        store,
        events: events_tx,
        approvals: approvals_tx,
        trusted_roots: paths::trusted_roots_path().ok(),
        event_log: Some(events),
    };

    let links = tokio::spawn(link::listener::serve(listener, context));
    mcmcp_orchestrator_core::events_ws::spawn_listener(Arc::clone(&router), events_port);

    if no_stdio {
        info!("serving links only; MCP over stdio is disabled");
        tokio::select! {
            result = links => result.unwrap_or(Ok(())),
            _ = tokio::signal::ctrl_c() => {
                info!("shutting down");
                Ok(())
            }
        }
    } else {
        // stdio owns the lifetime from here: when the client closes stdin it is gone, and there is
        // nothing left to orchestrate for.
        let result = stdio::serve(router).await;
        links.abort();
        result
    }
}

/// How often the running orchestrator re-reads the files the CLI writes.
///
/// Short enough that `revoke` feels immediate; long enough that it is two small file reads a second
/// rather than anything worth thinking about.
const CONTROL_POLL: Duration = Duration::from_secs(2);

/// Bytes before the event log rotates. One previous file is kept.
const EVENT_LOG_LIMIT_BYTES: u64 = 8 * 1024 * 1024;

/// Watches the approval store and the policy file, and acts on what changed.
///
/// This is what makes file-based control equivalent to a control socket rather than a poor
/// substitute for one. Writing a file is how the CLI sends a message; this is what receives it. The
/// case that would otherwise be wrong is revocation: without this, revoking an instance would leave
/// it connected until it happened to reconnect, which for a healthy link is never.
fn spawn_control_watcher(
    store: Arc<Mutex<ApprovalStore>>,
    policy: Arc<Mutex<mcmcp_orchestrator_core::policy::Policy>>,
    registry: Arc<Registry>,
    policy_path: std::path::PathBuf,
    events: EventLog,
) {
    tokio::spawn(async move {
        let store_path = match paths::approval_store_path() {
            Ok(path) => path,
            Err(error) => {
                warn!(%error, "control watcher could not resolve the approval store");
                return;
            }
        };

        loop {
            tokio::time::sleep(CONTROL_POLL).await;

            // Reload the approvals and disconnect anything that was revoked while connected.
            match ApprovalStore::load(&store_path) {
                Ok(reloaded) => {
                    // Matched on the game rather than the endpoint id. A revocation is filed
                    // against the game, so comparing endpoint ids against the store would find
                    // nothing and leave a revoked instance connected until it happened to drop.
                    let revoked: Vec<String> = registry
                        .all()
                        .into_iter()
                        .filter(|handle| {
                            reloaded
                                .get(&handle.info().approval_id)
                                .map(|known| known.revoked)
                                .unwrap_or(false)
                        })
                        .map(|handle| handle.id())
                        .collect();

                    // Swap the contents rather than the Arc: the link listener holds the same one.
                    if let Ok(mut current) = store.lock() {
                        *current = reloaded;
                    }

                    for id in revoked {
                        if let Some(instance) = registry.get(&id) {
                            events.note_about(
                                Actor::Human,
                                Some(id.clone()),
                                instance.info().label,
                                "revoked; disconnecting",
                            );
                            info!(instance = %id, label = %instance.info().label, "revoked; disconnecting");
                            instance.mark_closed();
                            registry.remove(&id, &instance);
                        }
                    }
                }
                // A half-written store is what a concurrent save looks like; the next poll gets it.
                Err(error) => debug!(%error, "could not reload the approval store"),
            }

            match control::load_policy(&policy_path) {
                Ok(reloaded) => {
                    if let Ok(mut current) = policy.lock() {
                        *current = reloaded;
                    }
                }
                Err(error) => debug!(%error, "could not reload the gating policy"),
            }
        }
    });
}

/// Answers approval requests by policy.
///
/// This is the seam the desktop app replaces with a dialog. It is a task reading a channel, not an
/// interface implemented by the GUI, which is what makes "no privileged back door" structural rather
/// than a promise.
fn spawn_approver(mut requests: mpsc::Receiver<ApprovalRequest>, trust_on_first_use: bool) {
    tokio::spawn(async move {
        while let Some(request) = requests.recv().await {
            let hello = &request.hello;
            let outcome = if trust_on_first_use {
                info!(
                    instance = %hello.instance_id,
                    label = %hello.label,
                    side = hello.side.as_str(),
                    directory = hello.game_directory.as_deref().unwrap_or("(unknown)"),
                    "approving a new instance on first use"
                );
                ApprovalOutcome::Approve
            } else {
                warn!(
                    instance = %hello.instance_id,
                    label = %hello.label,
                    directory = hello.game_directory.as_deref().unwrap_or("(unknown)"),
                    "refusing an unapproved instance; approve it and it will connect on its next retry"
                );
                ApprovalOutcome::Pending
            };
            let _ = request.respond.send(outcome);
        }
    });
}
