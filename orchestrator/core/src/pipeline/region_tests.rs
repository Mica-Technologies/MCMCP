//! Region jobs against a scripted server (#260): files sent to its inbox in pieces, imported region
//! by region, pending chunks tried again, refusals and busy answers, a resume, and an export fetched
//! back and merged.
//!
//! The game keeps an inbox and answers `game_put_file`, `server_import_regions`,
//! `server_export_regions` and `game_fetch_file` in the shapes the mod's tools are specified to.

use base64::Engine;
use serde_json::{Map, Value, json};
use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use super::record::{Run, State};
use super::runner::Pipelines;
use crate::files;
use crate::instance::{Catalogue, Instance, InstanceInfo, UpstreamEvent};
use crate::link::protocol::Side;
use crate::registry::Registry;
use crate::router::Router;
use crate::store::ApprovalStore;

#[derive(Default)]
struct Game {
    calls: Vec<(String, Value)>,
    /// Files complete in the inbox, by (group, name).
    inbox: HashMap<(String, String), Vec<u8>>,
    partial: HashMap<(String, String), Vec<u8>>,
    /// Calls of a region that leave chunks pending before one clears them.
    pending_calls: HashMap<(i64, i64), u32>,
    /// A region whose chunks stay pending however often it is asked.
    pending_forever: Option<(i64, i64)>,
    /// A region the game refuses, with its words.
    refuse: Option<(i64, i64)>,
    /// Busy answers to give before the next import.
    busy: u32,
    /// Files an export describes, by path on the "game's machine".
    exported: HashMap<String, Vec<u8>>,
    /// A region whose exported files read back other than they were described.
    corrupt: Option<(i64, i64)>,
    /// A region whose export lists a file it could not describe.
    undescribed: Option<(i64, i64)>,
    /// A region whose export is refused.
    refuse_export: Option<(i64, i64)>,
    /// What a removal answers instead of removing.
    refuse_removal: Option<Value>,
    /// The game had an export under any prefix it is asked about.
    taken: bool,
    /// How long an export takes to answer.
    export_delay_ms: u64,
    /// How long an import takes to answer, and how many have been asked for (answered or not).
    import_delay_ms: u64,
    imports_started: u32,
}

fn region_of(arguments: &Value) -> (i64, i64) {
    (
        arguments["region"][0].as_i64().unwrap(),
        arguments["region"][1].as_i64().unwrap(),
    )
}

fn answer(game: &mut Game, name: &str, arguments: &Value) -> Value {
    // The pieces' data is left out of the record: a test reads what was asked, not the bytes.
    let mut recorded = arguments.clone();
    if let Some(object) = recorded.as_object_mut() {
        object.remove("data");
    }
    game.calls.push((name.to_string(), recorded));
    let error = |text: &str, structured: Value| json!({"content": [{"type": "text", "text": text}], "isError": true, "structuredContent": structured});
    let ok = |structured: Value| json!({"content": [{"type": "text", "text": structured.to_string()}], "structuredContent": structured});
    match name {
        "game_put_file" => {
            let group = arguments["group"].as_str().unwrap().to_string();
            if arguments["delete"] == true {
                let before = game.inbox.len();
                match arguments["name"].as_str() {
                    Some(file) => {
                        game.inbox.remove(&(group, file.to_string()));
                    }
                    None => game.inbox.retain(|(in_group, _), _| *in_group != group),
                }
                return ok(json!({"deleted": before - game.inbox.len()}));
            }
            let key = (group.clone(), arguments["name"].as_str().unwrap().to_string());
            let offset = arguments["offset"].as_u64().unwrap() as usize;
            let total = arguments["total"].as_u64().unwrap() as usize;
            let data = base64::engine::general_purpose::STANDARD
                .decode(arguments["data"].as_str().unwrap())
                .unwrap();
            let held = game.partial.entry(key.clone()).or_default();
            if offset == 0 {
                held.clear();
            }
            if held.len() != offset {
                return error("pieces out of order", json!({}));
            }
            held.extend_from_slice(&data);
            if held.len() < total {
                return ok(
                    json!({"group": key.0, "name": key.1, "received": held.len(), "total": total, "complete": false}),
                );
            }
            let bytes = game.partial.remove(&key).unwrap();
            let sha = files::sha256_hex(&bytes);
            if arguments["sha256"].as_str() != Some(sha.as_str()) {
                return error("the file's SHA-256 does not match", json!({}));
            }
            game.inbox.insert(key.clone(), bytes);
            ok(
                json!({"group": key.0, "name": key.1, "received": total, "total": total, "complete": true, "sha256": sha}),
            )
        }
        "server_import_regions" => {
            if game.busy > 0 {
                game.busy -= 1;
                return error(
                    "The server is busy: 3 calls ahead of this one.",
                    json!({"busy": {"reason": "queue", "retryAfterMs": 1000}}),
                );
            }
            let (x, z) = region_of(arguments);
            let group = arguments["source"]["inbox"].as_str().unwrap().to_string();
            let file = format!("r.{x}.{z}.mca");
            if !game.inbox.contains_key(&(group.clone(), file.clone())) {
                return error(&format!("{file} is not in the inbox '{group}'"), json!({}));
            }
            let registry = arguments["registry"]["file"].as_str().unwrap_or("").to_string();
            if !game.inbox.contains_key(&(group, registry.clone())) {
                return error(&format!("the registry {registry} is not in the inbox"), json!({}));
            }
            if game.refuse == Some((x, z)) {
                return error(
                    &format!(
                        "Refused {file}: unknown block 'mod:gone' (id 4012) in the source registry; nothing was written."
                    ),
                    json!({}),
                );
            }
            if arguments["mode"] == "dryRun" {
                return ok(
                    json!({"chunks": {"inFile": 1024, "selected": 1024, "changed": 1000, "new": 24, "unchanged": 0,
                                            "keptNonNatural": 0, "malformed": 0},
                                 "blocksByMod": {"minecraft": 900_000, "uia": 10},
                                 "tileEntities": {"lost": 1, "incoming": 2}, "remap": {"uia:road": [4000, 4100]}}),
                );
            }
            let earlier = game
                .calls
                .iter()
                .filter(|(tool, args)| tool == "server_import_regions" && region_of(args) == (x, z))
                .count();
            let near = json!([{"chunk": [x * 32 + 3, z * 32 + 4], "near": ["Bob"]}]);
            let backup = json!({"id": "bk-1", "chunks": 1000, "bytes": 4096});
            if game.pending_forever == Some((x, z)) {
                return ok(json!({"region": [x, z], "mode": "apply",
                                 "chunks": {"selected": 1024, "replaced": if earlier == 1 { 1000 } else { 0 }, "created": 0,
                                            "unchanged": if earlier == 1 { 0 } else { 1000 }, "keptNonNatural": 0,
                                            "pending": 24, "failed": 0},
                                 "pendingChunks": near, "backup": backup, "ms": 5}));
            }
            let left = game.pending_calls.entry((x, z)).or_insert(0);
            if *left > 0 {
                *left -= 1;
                return ok(json!({"region": [x, z], "mode": "apply",
                                 "chunks": {"selected": 1024, "replaced": 1000, "created": 0, "unchanged": 0,
                                            "keptNonNatural": 0, "pending": 24, "failed": 0},
                                 "pendingChunks": near, "tileEntities": {"removed": 2, "added": 3},
                                 "backup": backup, "verify": {"checked": 1000, "mismatched": 0}, "ms": 5}));
            }
            let retried = earlier > 1;
            ok(json!({"region": [x, z], "mode": "apply",
                      "chunks": {"selected": 1024, "replaced": if retried { 24 } else { 1000 }, "created": if retried { 0 } else { 24 },
                                 "unchanged": if retried { 1000 } else { 0 }, "keptNonNatural": 0, "pending": 0, "failed": 0},
                      "pendingChunks": [], "tileEntities": {"removed": 1, "added": 1},
                      "backup": backup, "verify": {"checked": if retried { 24 } else { 1024 }, "mismatched": 0}, "ms": 5}))
        }
        "server_export_regions" => {
            let (x, z) = region_of(&json!({"region": arguments["regions"][0]}));
            if game.refuse_export == Some((x, z)) {
                return error("The server is out of disk.", json!({}));
            }
            let mut described = Vec::new();
            if game.undescribed == Some((x, z)) {
                described.push(json!({"path": "/game/exports/unread.mca"}));
            }
            let files_here = [
                (
                    format!("r.{x}.{z}.mca"),
                    format!("region bytes {x} {z}").into_bytes(),
                ),
                (
                    "registry.json".to_string(),
                    json!({"blocks": {"minecraft:stone": 1}}).to_string().into_bytes(),
                ),
                (
                    "manifest.json".to_string(),
                    json!({"chunks": [{"chunk": [x * 32, z * 32], "sha256": "ab"}]})
                        .to_string()
                        .into_bytes(),
                ),
            ];
            for (file, bytes) in files_here {
                let path = format!("/game/exports/{}/{file}", arguments["name"].as_str().unwrap());
                described
                    .push(json!({"path": path, "bytes": bytes.len(), "sha256": files::sha256_hex(&bytes)}));
                let kept = if game.corrupt == Some((x, z)) {
                    vec![b'?'; bytes.len()]
                } else {
                    bytes
                };
                game.exported.insert(path, kept);
            }
            ok(json!({"files": described, "counts": {"chunks": 1024}}))
        }
        "server_list_exports" => {
            let rows = if game.taken {
                json!([{"name": "old"}])
            } else {
                json!([])
            };
            ok(json!({"exports": rows}))
        }
        "server_remove_export" => {
            if let Some(refusal) = &game.refuse_removal {
                return refusal.clone();
            }
            let folder = format!("/game/exports/{}/", arguments["name"].as_str().unwrap());
            let before = game.exported.len();
            game.exported.retain(|path, _| !path.starts_with(&folder));
            if game.exported.len() == before {
                return error("You have no such export.", json!({"notFound": true}));
            }
            ok(json!({"removed": arguments["name"], "files": before - game.exported.len(), "bytes": 1}))
        }
        "game_fetch_file" => {
            let bytes = game.exported[arguments["path"].as_str().unwrap()].clone();
            let offset = arguments["offset"].as_u64().unwrap() as usize;
            ok(
                json!({"data": base64::engine::general_purpose::STANDARD.encode(&bytes[offset.min(bytes.len())..])}),
            )
        }
        _ => error("unknown tool", json!({})),
    }
}

struct Bench {
    pipelines: Arc<Pipelines>,
    game: Arc<Mutex<Game>>,
    maps: PathBuf,
    router: Arc<Router>,
    registry: Arc<Registry>,
    root: PathBuf,
}

fn tool(name: &str, read_only: bool) -> Value {
    json!({"name": name, "description": name, "inputSchema": {"type": "object", "properties": {}},
           "annotations": {"readOnlyHint": read_only, "destructiveHint": !read_only}})
}

fn bench(name: &str, game: Game) -> Bench {
    bench_with(name, game, true)
}

/// A bench whose server can remove exports, or is of a version that cannot.
fn bench_with(name: &str, game: Game, removes: bool) -> Bench {
    let root = std::env::temp_dir().join(format!("mcmcp-regions-game-{}-{name}", std::process::id()));
    let _ = std::fs::remove_dir_all(&root);
    let maps = root.join("maps");
    let state = root.join("state");
    std::fs::create_dir_all(maps.join("region")).unwrap();
    std::fs::create_dir_all(&state).unwrap();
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
    let mut tools = vec![
        tool(files::PUT_TOOL, false),
        tool(files::FETCH_TOOL, true),
        tool(super::regions::IMPORT_TOOL, false),
        tool(super::regions::EXPORT_TOOL, false),
    ];
    if removes {
        tools.push(tool(super::regions::LIST_EXPORTS_TOOL, true));
        tools.push(tool(super::regions::REMOVE_EXPORT_TOOL, false));
    }
    instance.set_catalogue(Catalogue {
        tools,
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
                if name == super::regions::IMPORT_TOOL {
                    let delay = {
                        let mut game = game.lock().unwrap();
                        game.imports_started += 1;
                        game.import_delay_ms
                    };
                    if delay > 0 {
                        tokio::time::sleep(Duration::from_millis(delay)).await;
                    }
                }
                if name == super::regions::EXPORT_TOOL {
                    let delay = game.lock().unwrap().export_delay_ms;
                    if delay > 0 {
                        tokio::time::sleep(Duration::from_millis(delay)).await;
                    }
                }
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
        maps,
        router,
        registry,
        root,
    }
}

impl Bench {
    /// Writes region files (one of them over a piece long) and a registry beside them.
    fn write_regions(&self, regions: &[(i32, i32)]) -> Vec<PathBuf> {
        let folder = self.maps.join("region");
        std::fs::write(folder.join("registry.json"), br#"{"blocks": {"uia:road": 4000}}"#).unwrap();
        regions
            .iter()
            .enumerate()
            .map(|(index, (x, z))| {
                let path = folder.join(format!("r.{x}.{z}.mca"));
                let size = if index == 0 {
                    files::PIECE_BYTES as usize + 1000
                } else {
                    5000
                };
                std::fs::write(&path, vec![(index + 1) as u8; size]).unwrap();
                path
            })
            .collect()
    }

    async fn call(&self, arguments: Value) -> Value {
        self.router
            .handle_upstream(UpstreamEvent::Connected {
                instance: "srv".into(),
            })
            .await;
        let arguments: Map<String, Value> = arguments.as_object().unwrap().clone();
        Arc::clone(&self.pipelines).regions_tool(&arguments, "test").await
    }

    async fn start(&self, arguments: Value) -> String {
        let answer = self.call(arguments).await;
        assert!(answer.get("isError").is_none(), "{answer}");
        answer["structuredContent"]["id"].as_str().unwrap().to_string()
    }

    async fn finished(&self, id: &str) -> Run {
        self.pipelines
            .wait_until_stopped(id, Duration::from_secs(60))
            .await
            .unwrap()
    }

    fn imports(&self) -> Vec<Value> {
        self.called("server_import_regions")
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

    fn dir(&self) -> String {
        files::shown(&self.maps.join("region"))
    }
}

fn totals(run: &Run) -> Value {
    let record = run.items[0]
        .steps
        .iter()
        .find(|step| !step.cursor.is_null())
        .unwrap();
    serde_json::from_str(record.totals_line().unwrap()).unwrap()
}

#[tokio::test]
async fn an_import_sends_each_file_imports_it_and_comes_back_to_pending_chunks_after_the_others() {
    let mut game = Game::default();
    game.pending_calls.insert((-21, -34), 1);
    let bench = bench("import", game);
    bench.write_regions(&[(-21, -34), (-20, -34)]);
    let id = bench
        .start(
            json!({"op": "import", "dir": bench.dir(), "dryRun": false, "retrySeconds": 0, "keep": "skip"}),
        )
        .await;
    let run = bench.finished(&id).await;
    assert_eq!(run.state, State::Done, "{}", run.summary(0));

    // The pending region came back after the other, and the game was told the job's backup on every
    // call after the first.
    let order: Vec<Value> = bench
        .imports()
        .iter()
        .map(|call| call["region"].clone())
        .collect();
    assert_eq!(
        order,
        vec![json!([-21, -34]), json!([-20, -34]), json!([-21, -34])]
    );
    let imports = bench.imports();
    assert!(imports[0].get("backupId").is_none());
    assert!(imports[1..].iter().all(|call| call["backupId"] == "bk-1"));
    assert!(
        imports
            .iter()
            .all(|call| call["mode"] == "apply" && call["keep"] == "skip")
    );
    assert_eq!(imports[0]["registry"], json!({"file": "registry.json"}));

    // Totals: round one's 1000 plus round two's 24, and the 1000 the retry calls unchanged are not
    // counted again.
    let totals = totals(&run);
    assert_eq!(totals["regions"], json!({"done": 2, "total": 2}));
    assert_eq!(totals["chunks"]["replaced"], 1000 + 24 + 1000);
    assert_eq!(totals["chunks"]["created"], 24);
    assert_eq!(totals["chunks"]["unchanged"], 0);
    assert_eq!(totals["chunks"]["pending"], 0);
    assert_eq!(totals["backup"]["id"], "bk-1");
    assert!(
        run.summary(0)
            .lines()
            .next()
            .unwrap()
            .contains("\"replaced\":2024"),
        "{}",
        run.summary(0)
    );

    // The big file went in two pieces with the hash on the last; the registry was sent once; the
    // inbox is empty at the end.
    let puts = bench.called(files::PUT_TOOL);
    let first: Vec<&Value> = puts
        .iter()
        .filter(|put| put["name"] == "r.-21.-34.mca" && put.get("delete").is_none())
        .collect();
    assert_eq!(first.len(), 2);
    assert!(first[0].get("sha256").is_none() && first[1].get("sha256").is_some());
    assert_eq!(
        puts.iter().filter(|put| put["name"] == "registry.json").count(),
        1
    );
    assert!(bench.game.lock().unwrap().inbox.is_empty());
}

#[tokio::test]
async fn chunks_that_stay_pending_are_given_up_on_with_who_is_near() {
    let game = Game {
        pending_forever: Some((0, 0)),
        ..Game::default()
    };
    let bench = bench("give-up", game);
    bench.write_regions(&[(0, 0), (1, 0)]);
    let id = bench
        .start(json!({"op": "import", "dir": bench.dir(), "dryRun": false, "retrySeconds": 0, "giveUpMinutes": 0}))
        .await;
    let run = bench.finished(&id).await;
    assert_eq!(run.state, State::Failed);
    let stop = run.stop.as_ref().unwrap();
    assert!(stop.message.contains("gave up"), "{}", stop.message);
    assert!(
        stop.message
            .contains("24 chunk(s) still pending in 1 region(s): [3,4] near Bob"),
        "{}",
        stop.message
    );
    let totals = totals(&run);
    assert_eq!(totals["regions"]["done"], 1);
    assert_eq!(totals["pendingChunks"][0]["near"], json!(["Bob"]));
    // Its status says so in a few lines, and how to carry on.
    let status = bench.call(json!({"op": "status", "id": id})).await;
    let text = status["content"][0]["text"].as_str().unwrap();
    assert!(
        text.contains("near Bob") && text.contains("op: \"resume\""),
        "{text}"
    );
}

#[tokio::test]
async fn a_refused_region_stops_the_job_with_the_games_own_words_and_a_resume_skips_what_was_done() {
    let game = Game {
        refuse: Some((1, 0)),
        ..Game::default()
    };
    let bench = bench("refuse", game);
    bench.write_regions(&[(0, 0), (1, 0), (2, 0)]);
    let id = bench
        .start(json!({"op": "import", "dir": bench.dir(), "dryRun": false, "retrySeconds": 0}))
        .await;
    let run = bench.finished(&id).await;
    assert_eq!(run.state, State::Failed);
    let message = &run.stop.as_ref().unwrap().message;
    assert!(
        message.contains("r.1.0.mca: Refused r.1.0.mca: unknown block 'mod:gone' (id 4012)"),
        "{message}"
    );
    assert_eq!(bench.imports().len(), 2, "region 2 is never reached");
    assert!(
        bench.game.lock().unwrap().inbox.is_empty(),
        "what was sent for a stopped job is taken back out of the inbox"
    );

    // Fixed on the game's side, resumed: region 0 is not imported again.
    bench.game.lock().unwrap().refuse = None;
    let resumed = bench.call(json!({"op": "resume", "id": id})).await;
    assert!(resumed.get("isError").is_none(), "{resumed}");
    let run = bench.finished(&id).await;
    assert_eq!(run.state, State::Done, "{}", run.summary(0));
    let regions: Vec<Value> = bench
        .imports()
        .iter()
        .map(|call| call["region"].clone())
        .collect();
    assert_eq!(
        regions,
        vec![json!([0, 0]), json!([1, 0]), json!([1, 0]), json!([2, 0])]
    );
    assert_eq!(totals(&run)["regions"], json!({"done": 3, "total": 3}));
}

#[tokio::test]
async fn a_busy_server_is_waited_out_not_failed() {
    let game = Game {
        busy: 1,
        ..Game::default()
    };
    let bench = bench("busy", game);
    bench.write_regions(&[(5, 5)]);
    let id = bench
        .start(json!({"op": "import", "dir": bench.dir(), "dryRun": false, "retrySeconds": 0}))
        .await;
    let run = bench.finished(&id).await;
    assert_eq!(run.state, State::Done, "{}", run.summary(0));
    assert_eq!(bench.imports().len(), 2);
}

#[tokio::test]
async fn a_dry_run_is_the_default_and_sums_what_each_region_would_do() {
    let bench = bench("dry", Game::default());
    bench.write_regions(&[(0, 0), (0, 1)]);
    let answer = bench.call(json!({"op": "import", "dir": bench.dir()})).await;
    assert_eq!(answer["structuredContent"]["plan"]["mode"], "dryRun");
    let id = answer["structuredContent"]["id"].as_str().unwrap().to_string();
    let run = bench.finished(&id).await;
    assert_eq!(run.state, State::Done, "{}", run.summary(0));
    assert!(bench.imports().iter().all(|call| call["mode"] == "dryRun"));
    let totals = totals(&run);
    assert_eq!(totals["dryRun"], true);
    assert_eq!(totals["chunks"]["changed"], 2000);
    assert_eq!(totals["blocksByMod"]["uia"], 20);
}

#[tokio::test]
async fn a_relative_path_is_refused_before_anything_is_sent() {
    let bench = bench("relative", Game::default());
    let answer = bench
        .call(json!({"op": "import", "files": ["region/r.0.0.mca"]}))
        .await;
    assert_eq!(answer["isError"], true);
    let text = answer["content"][0]["text"].as_str().unwrap();
    assert!(
        text.contains("absolute") && text.contains("Nothing was started"),
        "{text}"
    );
    assert!(bench.game.lock().unwrap().calls.is_empty());
}

#[tokio::test]
async fn an_export_fetches_each_region_here_and_writes_one_registry_and_manifest() {
    let bench = bench("export", Game::default());
    let out = bench.maps.join("snapshot");
    let id = bench
        .start(json!({"op": "export", "regions": [[-1, 0], [0, 0]], "saveTo": files::shown(&out)}))
        .await;
    let run = bench.finished(&id).await;
    assert_eq!(run.state, State::Done, "{}", run.summary(0));
    assert_eq!(bench.called("server_export_regions").len(), 2);
    assert_eq!(
        std::fs::read(out.join("region").join("r.-1.0.mca")).unwrap(),
        b"region bytes -1 0"
    );
    assert!(out.join("region").join("r.0.0.mca").is_file());
    let manifest: Value = serde_json::from_slice(&std::fs::read(out.join("manifest.json")).unwrap()).unwrap();
    assert_eq!(manifest["chunks"].as_array().unwrap().len(), 2);
    let registry: Value = serde_json::from_slice(&std::fs::read(out.join("registry.json")).unwrap()).unwrap();
    assert_eq!(registry["blocks"]["minecraft:stone"], 1);
    assert_eq!(totals(&run)["regions"], json!({"done": 2, "total": 2}));
    assert_eq!(totals(&run)["counts"]["chunks"], 2048);
    // An export goes back into an import as it is: registry.json is found one folder up.
    let plan = super::regions::ImportPlan::parse(
        json!({"op": "import", "dir": files::shown(&out.join("region"))})
            .as_object()
            .unwrap(),
        None,
    )
    .unwrap();
    assert_eq!(plan.registry, out.join("registry.json"));
    let _: &Path = &out;
}

#[tokio::test]
async fn a_cancel_lets_the_import_in_flight_finish_and_count_and_starts_no_other_region() {
    let game = Game {
        import_delay_ms: 400,
        ..Game::default()
    };
    let bench = bench("cancel", game);
    bench.write_regions(&[(0, 0), (1, 0), (2, 0)]);
    let id = bench
        .start(json!({"op": "import", "dir": bench.dir(), "dryRun": false, "retrySeconds": 0}))
        .await;
    // Cancel while the game is still working on the first region.
    for _ in 0..500 {
        if bench.game.lock().unwrap().imports_started > 0 {
            break;
        }
        tokio::time::sleep(Duration::from_millis(10)).await;
    }
    assert!(
        bench.imports().is_empty(),
        "the cancel lands while the import is in flight"
    );
    let cancelled = bench.call(json!({"op": "cancel", "id": id})).await;
    assert!(cancelled.get("isError").is_none(), "{cancelled}");
    let run = bench.finished(&id).await;
    assert_eq!(run.state, State::Cancelled, "{}", run.summary(0));
    // The call in flight was answered and counted; no region started after it.
    assert_eq!(bench.imports().len(), 1);
    assert_eq!(bench.game.lock().unwrap().imports_started, 1);
    assert_eq!(totals(&run)["regions"], json!({"done": 1, "total": 3}));
    assert_eq!(totals(&run)["chunks"]["replaced"], 1000);
    // And what was sent for it is gone from the inbox.
    assert!(bench.game.lock().unwrap().inbox.is_empty());
}

#[tokio::test]
async fn the_mcmcp_regions_tool_is_reached_through_the_router_with_its_instance() {
    let bench = bench("router", Game::default());
    bench.write_regions(&[(0, 0)]);
    bench
        .router
        .handle_upstream(UpstreamEvent::Connected {
            instance: "srv".into(),
        })
        .await;
    let call = |id: u64, arguments: Value| {
        json!({"jsonrpc": "2.0", "id": id, "method": "tools/call",
               "params": {"name": super::regions::TOOL, "arguments": arguments}})
    };
    let started = bench
        .router
        .handle(call(
            1,
            json!({"op": "import", "instance": "srv", "dir": bench.dir(), "dryRun": true,
                   "keep": "skip", "nearPlayers": "wait", "waitSeconds": 5, "giveUpMinutes": 1}),
        ))
        .await
        .unwrap();
    let started = &started["result"];
    assert!(started.get("isError").is_none(), "{started}");
    assert_eq!(started["structuredContent"]["instance"], "srv");
    let id = started["structuredContent"]["id"].as_str().unwrap().to_string();

    let status = bench
        .router
        .handle(call(2, json!({"op": "status", "id": id, "wait": 30})))
        .await
        .unwrap();
    assert_eq!(status["result"]["structuredContent"]["state"], "done", "{status}");
    assert_eq!(bench.imports()[0]["waitSeconds"], 5);

    let listed = bench.router.handle(call(3, json!({"op": "list"}))).await.unwrap();
    assert_eq!(listed["result"]["structuredContent"]["jobs"][0]["id"], json!(id));

    let out = bench.maps.join("out");
    let exported = bench
        .router
        .handle(call(
            4,
            json!({"op": "export", "instance": "srv", "regions": [[0, 0]], "load": true,
                   "saveTo": files::shown(&out)}),
        ))
        .await
        .unwrap();
    assert!(exported["result"].get("isError").is_none(), "{exported}");
    let export_id = exported["result"]["structuredContent"]["id"]
        .as_str()
        .unwrap()
        .to_string();
    let run = bench.finished(&export_id).await;
    assert_eq!(run.state, State::Done, "{}", run.summary(0));
    assert_eq!(bench.called("server_export_regions")[0]["load"], true);

    // An argument the tool does not take is refused by name, not passed to the game.
    let refused = bench
        .router
        .handle(call(
            5,
            json!({"op": "import", "instance": "srv", "dir": bench.dir(), "colour": 3}),
        ))
        .await
        .unwrap();
    assert_eq!(refused["result"]["isError"], true, "{refused}");
}

#[tokio::test]
async fn after_a_restart_the_job_is_interrupted_and_resume_goes_on_from_the_first_region_not_done() {
    let game = Game {
        refuse: Some((1, 0)),
        ..Game::default()
    };
    let bench = bench("restart", game);
    bench.write_regions(&[(0, 0), (1, 0), (2, 0)]);
    let id = bench
        .start(json!({"op": "import", "dir": bench.dir(), "dryRun": false, "retrySeconds": 0}))
        .await;
    bench.finished(&id).await;
    // As if the orchestrator had stopped while region 1 ran: the record on disk says running.
    let path = bench
        .root
        .join("state")
        .join("pipelines")
        .join(format!("{id}.json"));
    let mut stored: Value = serde_json::from_slice(&std::fs::read(&path).unwrap()).unwrap();
    stored["state"] = json!("running");
    stored["stop"] = Value::Null;
    stored["items"][0]["status"] = json!("running");
    stored["items"][0]["steps"][0]["status"] = json!("running");
    std::fs::write(&path, serde_json::to_vec(&stored).unwrap()).unwrap();
    bench.game.lock().unwrap().refuse = None;

    let state = bench.root.join("state");
    let pipelines = Arc::new(Pipelines::load(state.join("pipelines"), &state).unwrap());
    assert_eq!(pipelines.get(&id).unwrap().state, State::Interrupted);
    let router = Arc::new(
        Router::new(
            Arc::clone(&bench.registry),
            Arc::new(Mutex::new(
                ApprovalStore::load(bench.root.join("approvals-2.json")).unwrap(),
            )),
        )
        .with_pipelines(Arc::clone(&pipelines)),
    );
    router.attach_pipelines();
    let mut arguments = Map::new();
    arguments.insert("op".into(), json!("resume"));
    arguments.insert("id".into(), json!(id));
    // No rerun or skip needed: a region done again is harmless.
    let resumed = Arc::clone(&pipelines).regions_tool(&arguments, "test").await;
    assert!(resumed.get("isError").is_none(), "{resumed}");
    let run = pipelines
        .wait_until_stopped(&id, Duration::from_secs(60))
        .await
        .unwrap();
    assert_eq!(run.state, State::Done, "{}", run.summary(0));
    let regions: Vec<Value> = bench
        .imports()
        .iter()
        .map(|call| call["region"].clone())
        .collect();
    assert_eq!(
        regions,
        vec![json!([0, 0]), json!([1, 0]), json!([1, 0]), json!([2, 0])]
    );
}

impl Bench {
    /// Exports two regions to `out` and waits for the job to stop.
    async fn export_two(&self, extra: Value) -> Run {
        let mut arguments = json!({"op": "export", "regions": [[0, 0], [1, 0]],
                                   "saveTo": files::shown(&self.maps.join("out"))});
        for (key, value) in extra.as_object().unwrap() {
            arguments[key] = value.clone();
        }
        let id = self.start(arguments).await;
        self.finished(&id).await
    }

    /// The export folders still on the server.
    fn on_server(&self) -> usize {
        let game = self.game.lock().unwrap();
        let folders: std::collections::HashSet<&str> = game
            .exported
            .keys()
            .filter_map(|path| path.rsplit_once('/').map(|(folder, _)| folder))
            .collect();
        folders.len()
    }

    fn removals(&self) -> usize {
        self.called(super::regions::REMOVE_EXPORT_TOOL).len()
    }
}

#[tokio::test]
async fn an_export_deletes_the_servers_copy_once_every_file_is_here_and_verified() {
    let bench = bench("clean", Game::default());
    let run = bench.export_two(json!({})).await;
    assert_eq!(run.state, State::Done, "{}", run.summary(0));
    assert_eq!(bench.on_server(), 0);
    assert_eq!(totals(&run)["serverCopies"], json!({"removed": 2, "left": 0}));
    // Exactly what it exported, after the last fetch.
    let exported: Vec<Value> = bench
        .called("server_export_regions")
        .iter()
        .map(|call| call["name"].clone())
        .collect();
    let removed: Vec<Value> = bench
        .called(super::regions::REMOVE_EXPORT_TOOL)
        .iter()
        .map(|call| call["name"].clone())
        .collect();
    assert_eq!(exported, removed);
    let calls = bench.game.lock().unwrap().calls.clone();
    let first_removal = calls
        .iter()
        .position(|(name, _)| name == super::regions::REMOVE_EXPORT_TOOL)
        .unwrap();
    assert!(
        calls[first_removal..]
            .iter()
            .all(|(name, _)| name == super::regions::REMOVE_EXPORT_TOOL)
    );
    assert!(bench.maps.join("out").join("region").join("r.1.0.mca").is_file());
}

#[tokio::test]
async fn keep_exported_leaves_the_servers_copy_and_asks_nothing_about_it() {
    let bench = bench("keep", Game::default());
    let run = bench.export_two(json!({"keepExported": true})).await;
    assert_eq!(run.state, State::Done, "{}", run.summary(0));
    assert_eq!(bench.on_server(), 2);
    assert_eq!(bench.removals(), 0);
    assert!(bench.called(super::regions::LIST_EXPORTS_TOOL).is_empty());
}

#[tokio::test]
async fn a_file_whose_hash_does_not_match_fails_the_export_and_deletes_nothing() {
    let game = Game {
        corrupt: Some((1, 0)),
        ..Game::default()
    };
    let bench = bench("corrupt", game);
    let run = bench.export_two(json!({})).await;
    assert_eq!(run.state, State::Failed);
    assert_eq!(bench.on_server(), 2, "the region that did match is kept too");
    assert_eq!(bench.removals(), 0);
}

#[tokio::test]
async fn an_export_listing_a_file_without_a_hash_is_kept() {
    let game = Game {
        undescribed: Some((1, 0)),
        ..Game::default()
    };
    let bench = bench("undescribed", game);
    let run = bench.export_two(json!({})).await;
    assert_eq!(run.state, State::Done, "{}", run.summary(0));
    assert_eq!(bench.on_server(), 1);
    let copies = &totals(&run)["serverCopies"];
    assert_eq!(copies["left"], 1);
    assert!(copies["why"].as_str().unwrap().contains("SHA-256"), "{copies}");
}

#[tokio::test]
async fn a_cancelled_export_deletes_nothing() {
    let game = Game {
        export_delay_ms: 300,
        ..Game::default()
    };
    let bench = bench("cancel-export", game);
    let id = bench
        .start(json!({"op": "export", "regions": [[0, 0], [1, 0], [2, 0]],
                      "saveTo": files::shown(&bench.maps.join("out"))}))
        .await;
    // Cancel with one region here and the next under way.
    for _ in 0..500 {
        if !bench.called("server_export_regions").is_empty() {
            break;
        }
        tokio::time::sleep(Duration::from_millis(10)).await;
    }
    bench.call(json!({"op": "cancel", "id": id})).await;
    let run = bench.finished(&id).await;
    assert_eq!(run.state, State::Cancelled, "{}", run.summary(0));
    assert!(bench.on_server() >= 1);
    assert_eq!(bench.removals(), 0);
}

#[tokio::test]
async fn an_older_server_that_cannot_remove_exports_still_exports_and_the_result_says_they_were_left() {
    let bench = bench_with("older", Game::default(), false);
    let run = bench.export_two(json!({})).await;
    assert_eq!(run.state, State::Done, "{}", run.summary(0));
    assert_eq!(bench.on_server(), 2);
    let copies = &totals(&run)["serverCopies"];
    assert_eq!(copies["left"], 2);
    assert!(
        copies["why"].as_str().unwrap().contains("server_remove_export"),
        "{copies}"
    );
}

#[tokio::test]
async fn a_removal_the_server_refuses_is_a_note_not_a_failure() {
    let game = Game {
        refuse_removal: Some(
            json!({"content": [{"type": "text", "text": "one may be in use"}], "isError": true}),
        ),
        ..Game::default()
    };
    let bench = bench("refused-removal", game);
    let run = bench.export_two(json!({})).await;
    assert_eq!(run.state, State::Done, "{}", run.summary(0));
    let copies = &totals(&run)["serverCopies"];
    assert_eq!(copies["left"], 2);
    assert!(copies["why"].as_str().unwrap().contains("in use"), "{copies}");
}

#[tokio::test]
async fn an_emergency_stop_during_the_clean_up_does_not_pause_a_finished_export() {
    let game = Game {
        refuse_removal: Some(
            json!({"content": [{"type": "text", "text": "MCMCP is emergency-stopped"}], "isError": true,
                   "structuredContent": {"estop": {"by": "op"}}}),
        ),
        ..Game::default()
    };
    let bench = bench("estop-removal", game);
    let run = bench.export_two(json!({})).await;
    assert_eq!(run.state, State::Done, "{}", run.summary(0));
    assert_eq!(bench.removals(), 1, "the first refusal ends the clean-up");
    assert_eq!(totals(&run)["serverCopies"]["left"], 2);
}

#[tokio::test]
async fn an_export_that_was_there_before_the_job_is_never_deleted() {
    let game = Game {
        taken: true,
        ..Game::default()
    };
    let bench = bench("taken", game);
    let run = bench.export_two(json!({})).await;
    assert_eq!(run.state, State::Done, "{}", run.summary(0));
    assert_eq!(bench.removals(), 0);
    assert_eq!(totals(&run)["serverCopies"]["left"], 2);
}

#[tokio::test]
async fn a_failed_export_keeps_its_copies_and_a_resume_finishes_and_deletes_them_all() {
    let game = Game {
        refuse_export: Some((1, 0)),
        ..Game::default()
    };
    let bench = bench("resume-export", game);
    let run = bench.export_two(json!({})).await;
    assert_eq!(run.state, State::Failed);
    assert_eq!(bench.on_server(), 1);
    assert_eq!(bench.removals(), 0);

    bench.game.lock().unwrap().refuse_export = None;
    let resumed = bench.call(json!({"op": "resume", "id": run.id})).await;
    assert!(resumed.get("isError").is_none(), "{resumed}");
    let run = bench.finished(&run.id).await;
    assert_eq!(run.state, State::Done, "{}", run.summary(0));
    assert_eq!(bench.on_server(), 0, "the region done before the stop too");
    assert_eq!(
        bench.called(super::regions::LIST_EXPORTS_TOOL).len(),
        1,
        "asked only before the job's first export"
    );
    let names: Vec<Value> = bench
        .called("server_export_regions")
        .iter()
        .map(|call| call["name"].clone())
        .collect();
    assert_eq!(
        names[1], names[2],
        "the resumed region goes into the job's own folder"
    );
}

#[tokio::test]
async fn a_copy_whose_files_here_are_gone_by_the_end_is_kept() {
    let game = Game {
        refuse_export: Some((1, 0)),
        ..Game::default()
    };
    let bench = bench("lost-here", game);
    let run = bench.export_two(json!({})).await;
    std::fs::remove_file(bench.maps.join("out").join("region").join("r.0.0.mca")).unwrap();
    bench.game.lock().unwrap().refuse_export = None;
    bench.call(json!({"op": "resume", "id": run.id})).await;
    let run = bench.finished(&run.id).await;
    assert_eq!(run.state, State::Done, "{}", run.summary(0));
    assert_eq!(
        bench.on_server(),
        1,
        "the server's is the only copy of region 0,0"
    );
}
