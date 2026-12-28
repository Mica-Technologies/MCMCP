//! Pipelines against a scripted game: the steps that go through the router to a server.
//!
//! The game here keeps a little state — leases, jobs, an emergency stop — and answers the way the
//! mod's own tools do, in the shapes the runner reads: `busy` on a lease still queued, `leased` on a
//! renewal, job states and `pausedBy`, an emergency-stop refusal.

use serde_json::{Map, Value, json};
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use super::record::{Run, State, Status};
use super::runner::Pipelines;
use crate::events::now_millis;
use crate::instance::{Catalogue, Instance, InstanceInfo, UpstreamEvent};
use crate::link::protocol::Side;
use crate::registry::Registry;
use crate::router::Router;
use crate::store::ApprovalStore;

/// What the scripted server does and what it was asked.
#[derive(Default)]
struct Game {
    /// Answers to give a lease acquire before granting it.
    lease_busy: u32,
    /// Answers to give `server_job_status` as an error before answering it.
    status_errors: u32,
    /// The state a job reports once: `paused` by `estop` on its first status, for instance.
    job_paused_by: Option<&'static str>,
    estop: bool,
    /// Everything called: tool name and arguments.
    calls: Vec<(String, Value)>,
    jobs: Vec<String>,
    lease_held: bool,
    /// What client_read_chat answers with, once it has answered with nothing this many times.
    chat: String,
    chat_hidden_calls: u32,
}

struct Bench {
    pipelines: Arc<Pipelines>,
    game: Arc<Mutex<Game>>,
    work: PathBuf,
    _router: Arc<Router>,
}

fn tool(name: &str, properties: &[&str], read_only: bool) -> Value {
    let properties: Map<String, Value> = properties
        .iter()
        .map(|property| (property.to_string(), json!({"type": "string"})))
        .collect();
    json!({
        "name": name,
        "description": name,
        "inputSchema": {"type": "object", "properties": properties},
        "annotations": {"readOnlyHint": read_only, "destructiveHint": !read_only},
    })
}

fn answer(game: &mut Game, name: &str, arguments: &Value) -> Value {
    game.calls.push((name.to_string(), arguments.clone()));
    let error = |text: &str, structured: Value| json!({"content": [{"type": "text", "text": text}], "isError": true, "structuredContent": structured});
    let ok = |structured: Value| json!({"content": [{"type": "text", "text": structured.to_string()}], "structuredContent": structured});
    if game.estop && name != "server_player_lease" {
        return error(
            "Refused: MCMCP is emergency-stopped on this server (by an operator).",
            json!({}),
        );
    }
    match name {
        "server_player_lease" => match arguments["op"].as_str().unwrap_or("") {
            "acquire" if game.lease_held => {
                ok(json!({"leased": true, "player": "Builder", "leaseToken": "tok-1"}))
            }
            "acquire" if game.lease_busy > 0 => {
                game.lease_busy -= 1;
                error(
                    "Not leased after 110 s: UIA holds Builder for another 40 s, and you were number 1 in line.",
                    json!({"busy": {"reason": "leased", "placeInLine": 1, "retryAfterMs": 5000}}),
                )
            }
            "acquire" => {
                game.lease_held = true;
                ok(json!({"leased": true, "player": "Builder", "leaseToken": "tok-1"}))
            }
            "release" => {
                game.lease_held = false;
                ok(json!({"released": true}))
            }
            _ => ok(json!({})),
        },
        "server_job_submit" => {
            let id = format!("j{}", game.jobs.len() + 1);
            game.jobs.push(id.clone());
            ok(json!({"id": id, "state": "queued"}))
        }
        "server_job_status" => {
            if game.status_errors > 0 {
                game.status_errors -= 1;
                return error("could not read the job: the server is busy saving", json!({}));
            }
            if let Some(by) = game.job_paused_by.take() {
                return ok(json!({"id": arguments["id"], "state": "paused", "pausedBy": [by]}));
            }
            let ops = game
                .calls
                .iter()
                .find(|(tool, _)| tool == "server_job_submit")
                .and_then(|(_, args)| args["args"]["ops"].as_array().map(Vec::len))
                .unwrap_or(0);
            ok(json!({"id": arguments["id"], "state": "done", "totals": {"placed": ops, "failed": 0}}))
        }
        "server_job_resume" | "server_job_cancel" => ok(json!({"id": arguments["id"]})),
        "server_verify" => ok(json!({"differ": 0, "checked": 12})),
        "client_input_lock" => ok(json!({"locked": arguments["locked"]})),
        "client_read_chat" => {
            if game.chat_hidden_calls > 0 {
                game.chat_hidden_calls -= 1;
                return ok(json!({"lines": []}));
            }
            let text = game.chat.clone();
            json!({"content": [{"type": "text", "text": text}], "structuredContent": {"lines": [text]}})
        }
        "client_send_chat" => ok(json!({"sent": true})),
        _ => error("unknown tool", json!({})),
    }
}

fn bench(name: &str, game: Game) -> Bench {
    let root = std::env::temp_dir().join(format!("mcmcp-pipeline-game-{}-{name}", std::process::id()));
    let _ = std::fs::remove_dir_all(&root);
    let work = root.join("work");
    let state = root.join("state");
    std::fs::create_dir_all(&work).unwrap();
    std::fs::create_dir_all(&state).unwrap();
    let mut roots = crate::trust::TrustedRoots::default();
    roots.add(&work.display().to_string());
    roots.save(&crate::trust::trusted_roots_path(&state)).unwrap();

    let (sender, mut outbound) = tokio::sync::mpsc::channel::<Value>(64);
    let instance = Arc::new(Instance::new(
        InstanceInfo {
            id: "srv".into(),
            approval_id: "srv".into(),
            label: "srv".into(),
            side: Side::Server,
            game_directory: None,
            mod_version: "test".into(),
            minecraft_version: "1.12.2".into(),
            endpoint_url: None,
            pid: Some(1),
            started_at: Some("start".into()),
            via: None,
        },
        sender,
    ));
    instance.set_catalogue(Catalogue {
        tools: vec![
            tool(
                "server_player_lease",
                &[
                    "op",
                    "player",
                    "slots",
                    "leaseSeconds",
                    "purpose",
                    "waitSeconds",
                    "leaseToken",
                ],
                false,
            ),
            tool(
                "server_job_submit",
                &["kind", "args", "label", "waitForSlot"],
                false,
            ),
            tool("server_job_status", &["id", "wait"], true),
            tool("server_job_resume", &["id"], false),
            tool("server_job_cancel", &["id"], false),
            tool("server_verify", &["target", "leaseToken"], true),
            tool("client_input_lock", &["op", "locked", "seconds", "reason"], false),
            tool("client_read_chat", &["lines", "filter"], true),
            tool("client_send_chat", &["message"], false),
        ],
        ..Catalogue::default()
    });
    let game = Arc::new(Mutex::new(game));
    {
        let answering = Arc::clone(&instance);
        let game = Arc::clone(&game);
        tokio::spawn(async move {
            while let Some(request) = outbound.recv().await {
                let Some(id) = crate::jsonrpc::id_of(&request) else {
                    continue;
                };
                let name = request["params"]["name"].as_str().unwrap_or("").to_string();
                let result = answer(&mut game.lock().unwrap(), &name, &request["params"]["arguments"]);
                answering.complete(json!({"jsonrpc": "2.0", "id": id, "result": result}));
            }
        });
    }
    let registry = Arc::new(Registry::new());
    registry.insert(Arc::clone(&instance));
    let pipelines = Arc::new(Pipelines::load(state.join("pipelines"), &state).unwrap());
    let router = Arc::new(
        Router::new(
            Arc::clone(&registry),
            Arc::new(Mutex::new(
                ApprovalStore::load(root.join("approvals.json")).unwrap(),
            )),
        )
        .with_pipelines(Arc::clone(&pipelines)),
    );
    router.attach_pipelines();
    Bench {
        pipelines,
        game,
        work,
        _router: router,
    }
}

impl Bench {
    async fn connect(&self) {
        self._router
            .handle_upstream(UpstreamEvent::Connected {
                instance: "srv".into(),
            })
            .await;
    }

    async fn run(&self, mut spec: Value) -> Run {
        self.connect().await;
        spec["cwd"] = json!(self.work.display().to_string());
        let mut arguments = Map::new();
        arguments.insert("op".into(), json!("submit"));
        arguments.insert("spec".into(), spec);
        let answer = Arc::clone(&self.pipelines).tool(&arguments, "test").await;
        assert!(answer.get("isError").is_none(), "{answer}");
        let id = answer["structuredContent"]["id"].as_str().unwrap().to_string();
        self.pipelines
            .wait_until_stopped(&id, Duration::from_secs(60))
            .await
            .unwrap()
    }

    fn called(&self, tool: &str) -> Vec<Value> {
        self.game
            .lock()
            .unwrap()
            .calls
            .iter()
            .filter(|(name, _)| name == tool)
            .map(|(_, arguments)| arguments.clone())
            .collect()
    }
}

#[tokio::test]
async fn a_job_step_sends_its_ops_file_and_reports_the_jobs_totals() {
    let bench = bench("job", Game::default());
    std::fs::write(
        bench.work.join("B.ops.txt"),
        "# a comment\nsetblock 1 2 3 stone\n\nsetblock 1 3 3 stone\n",
    )
    .unwrap();
    let run = bench
        .run(json!({"instance": "srv", "steps": [
            {"id": "write", "job": "apply_ops", "opsFile": "B.ops.txt", "expect": {"totals.failed": 0},
             "pace": {"minTps": 19, "ignorePlayers": ["Builder"], "aloneMinTps": 15}},
        ]}))
        .await;
    assert_eq!(run.state, State::Done, "{}", run.summary(now_millis()));
    let submitted = bench.called("server_job_submit");
    assert_eq!(submitted.len(), 1);
    assert_eq!(
        submitted[0]["args"]["ops"],
        json!(["setblock 1 2 3 stone", "setblock 1 3 3 stone"])
    );
    assert_eq!(submitted[0]["pace"]["minTps"], 19);
    assert_eq!(submitted[0]["pace"]["ignorePlayers"], json!(["Builder"]));
    let record = run.items[0].step("write").unwrap();
    assert_eq!(record.result["totals"]["placed"], 2);
    assert_eq!(record.result["jobs"][0]["id"], "j1");
}

#[tokio::test]
async fn a_job_that_could_not_be_read_is_picked_up_again_not_submitted_twice() {
    let bench = bench(
        "job-reread",
        Game {
            status_errors: 1,
            ..Game::default()
        },
    );
    std::fs::write(bench.work.join("B.ops.txt"), "setblock 1 2 3 stone\n").unwrap();
    let run = bench
        .run(json!({"instance": "srv", "steps": [
            {"id": "write", "job": "apply_ops", "opsFile": "B.ops.txt", "attempts": 2},
        ]}))
        .await;
    assert_eq!(run.state, State::Done, "{}", run.summary(now_millis()));
    assert_eq!(
        bench.called("server_job_submit").len(),
        1,
        "the job was written twice"
    );
    assert_eq!(run.items[0].step("write").unwrap().attempts, 2);
}

#[tokio::test]
async fn a_job_paused_by_an_emergency_stop_pauses_the_pipeline_and_resume_picks_the_job_up() {
    let bench = bench(
        "job-estop",
        Game {
            job_paused_by: Some("estop"),
            ..Game::default()
        },
    );
    std::fs::write(bench.work.join("B.ops.txt"), "setblock 1 2 3 stone\n").unwrap();
    let run = bench
        .run(json!({"instance": "srv", "steps": [{"id": "write", "job": "apply_ops", "opsFile": "B.ops.txt"}]}))
        .await;
    assert_eq!(run.state, State::Paused, "{}", run.summary(now_millis()));
    assert_eq!(run.stop.as_ref().unwrap().kind, "estop");
    let mut arguments = Map::new();
    arguments.insert("op".into(), json!("resume"));
    arguments.insert("id".into(), json!(run.id));
    let answer = Arc::clone(&bench.pipelines).tool(&arguments, "test").await;
    assert!(answer.get("isError").is_none(), "{answer}");
    let run = bench
        .pipelines
        .wait_until_stopped(&run.id, Duration::from_secs(60))
        .await
        .unwrap();
    assert_eq!(run.state, State::Done, "{}", run.summary(now_millis()));
    assert_eq!(bench.called("server_job_submit").len(), 1);
}

#[tokio::test]
async fn a_player_block_queues_for_the_lease_hands_on_its_token_and_releases_it() {
    let bench = bench(
        "lease",
        Game {
            lease_busy: 2,
            ..Game::default()
        },
    );
    let run = bench
        .run(json!({"instance": "srv", "steps": [
            {"id": "as", "player": {"name": "Builder", "waitMinutes": 5}, "steps": [
                {"id": "check", "tool": "server_verify", "args": {"target": "wing"}, "expect": {"differ": 0}},
            ]},
        ]}))
        .await;
    assert_eq!(run.state, State::Done, "{}", run.summary(now_millis()));
    let leases = bench.called("server_player_lease");
    let acquires = leases.iter().filter(|call| call["op"] == "acquire").count();
    assert!(
        acquires >= 3,
        "it should have asked again while queued: {leases:?}"
    );
    assert_eq!(bench.called("server_verify")[0]["leaseToken"], "tok-1");
    assert_eq!(leases.last().unwrap()["op"], "release");
    assert!(!bench.game.lock().unwrap().lease_held);
    assert_eq!(run.items[0].step("as.check").unwrap().status, Status::Ok);
}

#[tokio::test]
async fn a_player_block_gives_the_input_lock_back_even_when_a_step_fails() {
    let bench = bench("inputlock", Game::default());
    let run = bench
        .run(json!({"instance": "srv", "steps": [
            {"id": "as", "player": {"name": "Builder", "inputLock": "srv"}, "steps": [
                {"id": "check", "tool": "server_verify", "args": {"target": "wing"}, "expect": {"differ": 1}},
            ]},
        ]}))
        .await;
    assert_eq!(run.state, State::Failed, "{}", run.summary(now_millis()));
    // The unlock is sent without waiting on it, so give it a moment to arrive.
    for _ in 0..50 {
        if bench.called("client_input_lock").len() >= 2 {
            break;
        }
        tokio::time::sleep(Duration::from_millis(20)).await;
    }
    let locks = bench.called("client_input_lock");
    assert_eq!(locks.len(), 2, "{locks:?}");
    assert_eq!(locks[0]["locked"], true);
    assert_eq!(locks[1]["locked"], false);
    assert!(!bench.game.lock().unwrap().lease_held);
}

#[tokio::test]
async fn a_lease_not_granted_in_time_pauses_with_nothing_run_as_the_player() {
    let bench = bench(
        "lease-wait",
        Game {
            lease_busy: 100,
            ..Game::default()
        },
    );
    let run = bench
        .run(json!({"instance": "srv", "steps": [
            {"id": "as", "player": {"name": "Builder", "waitMinutes": 0}, "steps": [
                {"id": "check", "tool": "server_verify", "args": {"target": "wing"}},
            ]},
        ]}))
        .await;
    assert_eq!(run.state, State::Paused, "{}", run.summary(now_millis()));
    assert_eq!(run.stop.as_ref().unwrap().kind, "lease");
    assert!(bench.called("server_verify").is_empty());
}

#[tokio::test]
async fn an_emergency_stop_pauses_rather_than_fails() {
    let bench = bench(
        "estop",
        Game {
            estop: true,
            ..Game::default()
        },
    );
    let run = bench
        .run(json!({"instance": "srv", "steps": [{"id": "check", "tool": "server_verify", "args": {"target": "x"}}]}))
        .await;
    assert_eq!(run.state, State::Paused, "{}", run.summary(now_millis()));
    assert_eq!(run.stop.as_ref().unwrap().kind, "estop");
}

#[tokio::test]
async fn a_game_that_is_not_there_is_waited_for_then_paused_for() {
    let bench = bench("away", Game::default());
    let run = bench
        .run(json!({"instance": "elsewhere", "instanceWaitSeconds": 0,
                    "steps": [{"id": "check", "tool": "server_verify", "args": {"target": "x"}}]}))
        .await;
    assert_eq!(run.state, State::Paused, "{}", run.summary(now_millis()));
    assert_eq!(run.stop.as_ref().unwrap().kind, "instance");
}

#[tokio::test]
async fn a_tool_gate_reads_the_structured_result() {
    let bench = bench("gate", Game::default());
    let run = bench
        .run(json!({"instance": "srv", "steps": [
            {"id": "check", "tool": "server_verify", "args": {"target": "x"}, "expect": {"differ": {"gt": 0}}},
        ]}))
        .await;
    assert_eq!(run.state, State::Failed);
    assert!(
        run.items[0].step("check").unwrap().line.contains("differ"),
        "{}",
        run.summary(now_millis())
    );
}

#[tokio::test]
async fn a_step_the_policy_would_ask_a_person_about_is_refused_before_anything_runs() {
    let bench = bench("gated", Game::default());
    bench.connect().await;
    bench._router.policy().lock().unwrap().set_rule(
        None,
        crate::policy::Class::Destructive,
        crate::policy::Rule::Ask,
    );
    std::fs::write(bench.work.join("B.ops.txt"), "setblock 1 2 3 stone\n").unwrap();
    let mut arguments = Map::new();
    arguments.insert("op".into(), json!("submit"));
    arguments.insert(
        "spec".into(),
        json!({"instance": "srv", "cwd": bench.work.display().to_string(),
               "steps": [{"id": "write", "job": "apply_ops", "opsFile": "B.ops.txt"}]}),
    );
    let answer = Arc::clone(&bench.pipelines).tool(&arguments, "test").await;
    let text = answer["content"][0]["text"].as_str().unwrap_or("");
    assert_eq!(answer["isError"], true, "{answer}");
    assert!(text.contains("cannot wait on a prompt"), "{text}");
    assert!(bench.called("server_job_submit").is_empty());
}

// ----------------------------------------------------------------------------------------------
// #245: placeholders in gates, waiting for a gate, every problem in a dry run, resuming past a
// failure, archiving.
// ----------------------------------------------------------------------------------------------

impl Bench {
    /// One `mcmcp_pipeline` call; the whole tool result.
    async fn op(&self, arguments: Value) -> Value {
        let Value::Object(arguments) = arguments else {
            panic!("arguments are an object")
        };
        Arc::clone(&self.pipelines).tool(&arguments, "test").await
    }

    async fn resume(&self, mut arguments: Value) -> Run {
        let id = arguments["id"].as_str().unwrap().to_string();
        arguments["op"] = json!("resume");
        let answer = self.op(arguments).await;
        assert!(answer.get("isError").is_none(), "{answer}");
        self.pipelines
            .wait_until_stopped(&id, Duration::from_secs(60))
            .await
            .unwrap()
    }
}

fn chat_game(chat: &str, hidden: u32) -> Game {
    Game {
        chat: chat.into(),
        chat_hidden_calls: hidden,
        ..Game::default()
    }
}

#[tokio::test]
async fn a_placeholder_in_a_gate_is_filled_in_for_the_item_and_escaped_inside_a_regex() {
    let bench = bench(
        "expect-placeholder",
        chat_game("Taking control of MicaAlex at a.b", 0),
    );
    let run = bench
        .run(json!({"instance": "srv", "foreach": {"items": ["a.b"], "as": "pid"}, "steps": [
            {"id": "plain", "tool": "client_read_chat", "expect": {"text": "Taking control of MicaAlex at ${pid}"}},
            {"id": "regex", "tool": "client_read_chat", "expect": {"text": "/at ${pid}$/"}},
        ]}))
        .await;
    assert_eq!(run.state, State::Done, "{}", run.summary(now_millis()));

    // The '.' in the pid is the character, not any character.
    let bench = bench_named("expect-escaped", chat_game("at aXb", 0));
    let run = bench
        .run(
            json!({"instance": "srv", "foreach": {"items": ["a.b"], "as": "pid"}, "steps": [
                {"id": "regex", "tool": "client_read_chat", "expect": {"text": "/at ${pid}$/"}},
            ]}),
        )
        .await;
    assert_eq!(run.state, State::Failed, "{}", run.summary(now_millis()));
}

fn bench_named(name: &str, game: Game) -> Bench {
    bench(name, game)
}

#[tokio::test]
async fn a_read_only_gate_with_wait_seconds_is_asked_again_until_its_line_arrives() {
    let bench = bench("wait-seconds", chat_game("[Claude] hello", 2));
    let run = bench
        .run(json!({"instance": "srv", "steps": [
            {"id": "send", "tool": "client_send_chat", "args": {"message": "hello"}},
            {"id": "read", "tool": "client_read_chat", "expect": {"text": "hello", "waitSeconds": 10}},
        ]}))
        .await;
    assert_eq!(run.state, State::Done, "{}", run.summary(now_millis()));
    assert_eq!(bench.called("client_read_chat").len(), 3);
    assert_eq!(
        run.items[0].step("read").unwrap().attempts,
        1,
        "polls are not attempts"
    );
}

#[tokio::test]
async fn wait_seconds_on_a_tool_that_writes_is_refused_before_anything_runs() {
    let bench = bench("wait-seconds-write", Game::default());
    bench.connect().await;
    let answer = bench
        .op(
            json!({"op": "submit", "dryRun": true, "spec": {"instance": "srv", "steps": [
                {"id": "send", "tool": "client_send_chat", "args": {"message": "x"}, "waitSeconds": 5,
                 "expect": {"sent": true}},
            ]}}),
        )
        .await;
    let problems = answer["structuredContent"]["problems"].to_string();
    assert!(problems.contains("not read-only"), "{answer}");
}

#[tokio::test]
async fn a_dry_run_lists_every_problem_in_the_spec_at_once() {
    let bench = bench("dry-all", Game::default());
    bench.connect().await;
    let answer = bench
        .op(json!({"op": "submit", "dryRun": true, "spec": {"steps": [
            {"id": "a", "run": ["py", "x.py"], "expect": {"notStdout": "/(a)\\1/"}},
            {"id": "b", "sleep": 1},
            {"id": "b", "sleep": 1},
            {"id": "c", "tool": "server_verify", "atempts": 2},
        ]}}))
        .await;
    let structured = &answer["structuredContent"];
    assert_eq!(structured["ok"], false, "{answer}");
    let problems = structured["problems"].as_array().unwrap();
    let text = structured["problems"].to_string();
    assert!(problems.len() >= 3, "{text}");
    assert!(text.contains("backreferences"), "{text}");
    assert!(text.contains("Two steps have the id 'b'"), "{text}");
    assert!(text.contains("'atempts'"), "{text}");
}

/// A pipeline over two items whose chat gate never matches: both fail at 'read'.
fn failing_chat_spec() -> Value {
    json!({"instance": "srv", "onItemFail": "next", "stopOnRepeatedFailure": false,
        "foreach": {"items": ["one", "two"], "as": "pid"}, "steps": [
        {"id": "build", "tool": "server_verify"},
        {"id": "read", "tool": "client_read_chat", "expect": {"text": "nobody said this"}},
        {"id": "after", "tool": "server_verify"},
    ]})
}

#[tokio::test]
async fn resume_from_a_later_step_passes_over_the_failed_one_in_every_failed_item() {
    let bench = bench("resume-from", chat_game("something else", 0));
    let run = bench.run(failing_chat_spec()).await;
    assert_eq!(run.state, State::Failed, "{}", run.summary(now_millis()));
    let builds = bench.called("server_verify").len();
    let run = bench.resume(json!({"id": run.id, "from": "after"})).await;
    assert_eq!(run.state, State::Done, "{}", run.summary(now_millis()));
    for item in &run.items {
        assert_eq!(item.step("read").unwrap().status, Status::Skipped, "{}", item.key);
        assert_eq!(item.step("after").unwrap().status, Status::Ok, "{}", item.key);
    }
    // 'after' in each item, and 'build' (done) not again; 'read' not again either.
    assert_eq!(bench.called("server_verify").len(), builds + 2);
    assert_eq!(bench.called("client_read_chat").len(), 2);
}

#[tokio::test]
async fn resume_with_skip_passes_over_the_failed_step_it_stopped_at_and_no_other_items() {
    let bench = bench("resume-skip", chat_game("something else", 0));
    let run = bench.run(failing_chat_spec()).await;
    let stop = run.stop.clone().unwrap();
    assert_eq!((stop.item.as_str(), stop.step.as_str()), ("one", "read"));
    let run = bench.resume(json!({"id": run.id, "skip": true})).await;
    let one = &run.items[0];
    assert_eq!(one.step("read").unwrap().status, Status::Skipped);
    assert_eq!(one.step("after").unwrap().status, Status::Ok);
    // The other item failed the same gate; a skip meant for the stop does not wave it through.
    let two = &run.items[1];
    assert_eq!(two.step("read").unwrap().status, Status::Failed);
    assert_eq!(run.state, State::Failed, "{}", run.summary(now_millis()));
    assert_eq!(
        bench.called("client_read_chat").len(),
        3,
        "two's gate ran again, one's did not"
    );
}

#[tokio::test]
async fn resume_with_a_corrected_spec_runs_the_fixed_gate_and_keeps_what_was_done() {
    let bench = bench("resume-spec", chat_game("hello from one and two", 0));
    let run = bench.run(failing_chat_spec()).await;
    assert_eq!(run.state, State::Failed);
    let mut fixed = failing_chat_spec();
    fixed["cwd"] = json!(bench.work.display().to_string());
    fixed["steps"][1]["expect"]["text"] = json!("${pid}");
    let run = bench.resume(json!({"id": run.id, "spec": fixed})).await;
    assert_eq!(run.state, State::Done, "{}", run.summary(now_millis()));
    // build ran once per item, at first; after ran once per item, now.
    assert_eq!(bench.called("server_verify").len(), 4);

    // Different items are refused: records are matched to items by key.
    let run = bench.run(failing_chat_spec()).await;
    let mut other = failing_chat_spec();
    other["foreach"]["items"] = json!(["one", "three"]);
    let answer = bench
        .op(json!({"op": "resume", "id": run.id, "spec": other}))
        .await;
    assert_eq!(answer["isError"], true, "{answer}");
}

#[tokio::test]
async fn an_archived_pipeline_leaves_the_list_until_asked_for_and_a_running_one_cannot_be_archived() {
    let bench = bench("archive", chat_game("something else", 0));
    let done = bench
        .run(json!({"instance": "srv", "steps": [{"id": "v", "tool": "server_verify"}]}))
        .await;
    assert_eq!(done.state, State::Done);
    let answer = bench.op(json!({"op": "archive", "id": done.id})).await;
    assert!(answer.get("isError").is_none(), "{answer}");
    let listed = bench.op(json!({"op": "list"})).await;
    assert_eq!(listed["structuredContent"]["pipelines"], json!([]), "{listed}");
    assert_eq!(listed["structuredContent"]["archivedHidden"], 1);
    let listed = bench.op(json!({"op": "list", "includeArchived": true})).await;
    assert_eq!(
        listed["structuredContent"]["pipelines"][0]["archived"], true,
        "{listed}"
    );

    // A failed one, archived, comes back when it is resumed.
    let failed = bench.run(failing_chat_spec()).await;
    assert!(bench.pipelines.set_archived(&failed.id, true).is_ok());
    let resumed = bench.resume(json!({"id": failed.id, "skip": true})).await;
    assert!(!resumed.archived);

    // Running: refused.
    bench.connect().await;
    let mut spec = json!({"steps": [{"sleep": 30}]});
    spec["cwd"] = json!(bench.work.display().to_string());
    let started = bench.op(json!({"op": "submit", "spec": spec})).await;
    let id = started["structuredContent"]["id"].as_str().unwrap().to_string();
    let refused = bench.op(json!({"op": "archive", "id": id})).await;
    assert_eq!(refused["isError"], true, "{refused}");
    bench.op(json!({"op": "cancel", "id": id})).await;

    // Archive all finished takes the done one only.
    assert!(bench.pipelines.set_archived(&done.id, false).is_ok());
    bench
        .pipelines
        .wait_until_stopped(&id, Duration::from_secs(10))
        .await;
    let archived = bench.pipelines.archive_finished();
    // The resumed one failed again in its other item, so it is not finished and stays.
    assert_eq!(resumed.state, State::Failed);
    assert_eq!(archived, 2, "the done one and the cancelled one");
}
