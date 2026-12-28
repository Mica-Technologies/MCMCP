//! Region files into and out of a running server (#260): `mcmcp_regions`, and the pipeline step it
//! submits.
//!
//! # Why a step, not a job system of its own
//!
//! A region import is long (a hundred files, hours on a busy server), must survive the orchestrator
//! restarting, must wake the agent once at the end, and must not run beside every other heavy job at
//! once. Pipelines already do all of that: a queue with a person-set limit, a record on disk after
//! every change, "interrupted" after a restart and `resume`, the wake-up notification, the app's
//! view and `pipeline wait`. So a region job is a pipeline of one step of a kind of its own,
//! `{regions: {op: "import" | "export", ...}}`, and `mcmcp_regions` is a thin front end that checks
//! the arguments, builds that pipeline and submits it. The step keeps its place region by region in
//! its record's `cursor`, as a job step keeps the server jobs it started.
//!
//! # What runs where
//!
//! The region files are on this machine and the server may be somewhere else, reached through a
//! player's game connection. Each file goes to the game's inbox through `game_put_file` in 1 MiB
//! pieces ([`crate::router::Router::put_file_to`]); then `server_import_regions` reads it from
//! there, one region file a call. An export goes the other way: `server_export_regions` writes files
//! on the game's machine and describes them, and the existing fetch path copies each one here.
//!
//! # The copies an export leaves on the server
//!
//! They are the job's to delete once everything is here (#264), and only then: each file's hash
//! matched, the job's own checks passed, and the copy is one this job made. The last is known from
//! the folders' names, which start with a prefix of this job's own that the server had nothing under
//! when the job began. Failing to delete is said in the result and fails nothing.
//!
//! # Chunks a player is standing in
//!
//! The game leaves those `pending` rather than pulling a chunk out from under a player. That is not
//! an error: the region goes on a retry list, is tried again after the others, and again every
//! `retrySeconds`, until nothing is pending or `giveUpMinutes` pass with no chunk making progress.
//! Then the job fails with the list of what is still pending and who is near, and `resume` tries
//! again.
//!
//! # Counting
//!
//! A region called again reports the chunks it wrote earlier as `unchanged`. Job totals are therefore
//! never added up call by call: each region keeps its own folded counts ([`fold_apply`]), and the
//! totals are the sum over regions, worked out fresh each time ([`totals`]).

use serde::de::DeserializeOwned;
use serde::{Deserialize, Serialize};
use serde_json::{Map, Value, json};
use std::collections::HashSet;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::Duration;

use super::record::{self, State};
use super::runner::{
    Attempt, Called, Exec, Halt, ItemCtx, Pipelines, add_totals, error_result, expand_expect, gate,
    strip_banner, structured,
};
use super::spec::Step;
use crate::events::now_millis;
use crate::files;

/// The orchestrator tool.
pub const TOOL: &str = "mcmcp_regions";
/// The game tool that writes one region file's chunks into the world.
pub const IMPORT_TOOL: &str = "server_import_regions";
/// The game tool that writes chunks out as region files on the game's machine.
pub const EXPORT_TOOL: &str = "server_export_regions";
/// The game tool that names the caller's exports still on the game's machine (#264).
pub const LIST_EXPORTS_TOOL: &str = "server_list_exports";
/// The game tool that deletes one of the caller's exports there.
pub const REMOVE_EXPORT_TOOL: &str = "server_remove_export";
/// What `dir` is searched for when no `glob` is given.
pub const DEFAULT_GLOB: &str = "r.*.mca";
/// The most region files (or export regions) in one job. A 112-region job is a large one.
pub const MAX_REGIONS: usize = 2000;
/// The most chunks `server_export_regions` takes in one call; one region is 1024.
pub const EXPORT_CALL_CHUNKS: i64 = 4096;

const DEFAULT_GIVE_UP_MINUTES: f64 = 30.0;
const DEFAULT_RETRY_SECONDS: u64 = 30;
/// Pending chunks named in the totals line; the rest are counted.
const PENDING_SHOWN: usize = 5;
/// Pending chunks kept per region in the cursor.
const PENDING_KEPT: usize = 20;
/// Mods named in a dry run's line; the rest are counted.
const MODS_SHOWN: usize = 8;
/// How long a game that says it is busy is waited out, per call.
const BUSY_PATIENCE: Duration = Duration::from_secs(30 * 60);
/// How long a busy game is waited out for a removal, which only tidies up: the export is already here.
const REMOVE_PATIENCE: Duration = Duration::from_secs(2 * 60);
/// Tells apart the prefixes of two exports begun in one millisecond.
static NEXT_PREFIX: AtomicU64 = AtomicU64::new(1);
/// The furthest chunk from 0 a world has: 30,000,000 blocks.
const MAX_CHUNK: i64 = 1_875_000;

/// Arguments handed to `server_import_regions` as they are.
const IMPORT_PASSTHROUGH: &[&str] = &[
    "dimension",
    "chunks",
    "only",
    "keep",
    "natural",
    "nearPlayers",
    "waitSeconds",
    "light",
    "onChanged",
    "backup",
    "verify",
];
/// What an import step takes besides those: the files, and how the job runs.
const IMPORT_OWN: &[&str] = &[
    "op",
    "files",
    "dir",
    "glob",
    "registry",
    "registryExtra",
    "expect",
    "dryRun",
    "giveUpMinutes",
    "retrySeconds",
    "keepUploaded",
];
const EXPORT_FIELDS: &[&str] = &[
    "op",
    "dimension",
    "chunks",
    "regions",
    "saveTo",
    "load",
    "keepExported",
];

// ----------------------------------------------------------------------
// Choosing the files
// ----------------------------------------------------------------------

/// The region a file holds, from its name: `r.-21.-34.mca` is region (-21, -34). Anything else is
/// not a region file.
pub fn region_of(name: &str) -> Option<(i32, i32)> {
    let rest = name.strip_prefix("r.")?.strip_suffix(".mca")?;
    let (x, z) = rest.split_once('.')?;
    let number = |text: &str| -> Option<i32> {
        let digits = text.strip_prefix('-').unwrap_or(text);
        if digits.is_empty() || !digits.chars().all(|c| c.is_ascii_digit()) {
            return None;
        }
        text.parse().ok()
    };
    Some((number(x)?, number(z)?))
}

/// Whether `name` matches a file pattern with `*` (any run of characters) and `?` (one character).
/// Written by hand: it is all `dir` + `glob` needs, and a crate for it would be the only reason to
/// add one.
pub fn glob_matches(pattern: &str, name: &str) -> bool {
    let pattern: Vec<char> = pattern.chars().collect();
    let name: Vec<char> = name.chars().collect();
    let (mut p, mut n) = (0, 0);
    // Where the last '*' was, and how much of the name it has swallowed so far.
    let mut star: Option<(usize, usize)> = None;
    while n < name.len() {
        if p < pattern.len() && (pattern[p] == '?' || pattern[p] == name[n]) {
            p += 1;
            n += 1;
        } else if p < pattern.len() && pattern[p] == '*' {
            star = Some((p, n));
            p += 1;
        } else if let Some((star_p, star_n)) = star {
            // Let the star take one more character and try again from there.
            p = star_p + 1;
            n = star_n + 1;
            star = Some((star_p, star_n + 1));
        } else {
            return false;
        }
    }
    pattern[p..].iter().all(|c| *c == '*')
}

/// One region file to send.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RegionFile {
    pub path: PathBuf,
    pub region: (i32, i32),
    pub bytes: u64,
}

impl RegionFile {
    fn name(&self) -> String {
        files::file_name(&files::shown(&self.path))
    }
}

/// The region files in `dir` whose names match `glob`, sorted by region (x, then z, as numbers:
/// `r.-2.0` before `r.-10.0` would be wrong). Only `r.X.Z.mca` names are taken, whatever the glob
/// lets through.
pub fn select_dir(dir: &Path, glob: &str) -> Result<Vec<RegionFile>, String> {
    let entries =
        std::fs::read_dir(dir).map_err(|error| format!("reading {}: {error}", files::shown(dir)))?;
    let mut found = Vec::new();
    for entry in entries.flatten() {
        let name = entry.file_name().to_string_lossy().to_string();
        if !glob_matches(glob, &name) {
            continue;
        }
        let Some(region) = region_of(&name) else {
            continue;
        };
        let Ok(meta) = entry.metadata() else {
            continue;
        };
        if meta.is_file() {
            found.push(RegionFile {
                path: entry.path(),
                region,
                bytes: meta.len(),
            });
        }
    }
    found.sort_by_key(|file| file.region);
    Ok(found)
}

/// The source's registry, when none was named: `registry.json`, else `blocks.json` (with a
/// `biomes.json` beside it), else `level.dat`, in the files' folder or the one above it (a world's
/// `region/` folder has its `level.dat` one up).
pub fn find_registry(folder: &Path) -> Option<(PathBuf, Vec<PathBuf>)> {
    for place in [Some(folder), folder.parent()].into_iter().flatten() {
        for name in ["registry.json", "blocks.json", "level.dat"] {
            let candidate = place.join(name);
            if candidate.is_file() {
                return Some((candidate.clone(), registry_extras(&candidate)));
            }
        }
    }
    None
}

/// What goes with a registry file: a `blocks.json` brings the `biomes.json` beside it, if any.
fn registry_extras(registry: &Path) -> Vec<PathBuf> {
    if files::file_name(&files::shown(registry)) != "blocks.json" {
        return Vec::new();
    }
    registry
        .parent()
        .map(|folder| folder.join("biomes.json"))
        .filter(|biomes| biomes.is_file())
        .into_iter()
        .collect()
}

// ----------------------------------------------------------------------
// The plans, checked before anything runs
// ----------------------------------------------------------------------

/// An import as it will run: every file checked, the registry found.
#[derive(Debug, Clone)]
pub struct ImportPlan {
    pub regions: Vec<RegionFile>,
    /// Empty region files, left out: there is nothing in them to import.
    pub empty: Vec<String>,
    pub registry: PathBuf,
    pub registry_extra: Vec<PathBuf>,
    pub expect: Option<PathBuf>,
    pub dry_run: bool,
    pub give_up: Duration,
    pub retry_wait: Duration,
    pub keep_uploaded: bool,
    /// Arguments for `server_import_regions`, as given.
    pub game: Map<String, Value>,
}

impl ImportPlan {
    /// Reads an import's arguments: `files` (absolute) or `dir` + `glob`, the registry (given, or
    /// found beside the files), and how the job runs. Every refusal says what to give instead.
    pub fn parse(args: &Map<String, Value>, state: Option<&Path>) -> Result<Self, String> {
        for key in args.keys() {
            if !IMPORT_OWN.contains(&key.as_str()) && !IMPORT_PASSTHROUGH.contains(&key.as_str()) {
                return Err(format!(
                    "import does not take '{key}'. It takes: {}, {}.",
                    IMPORT_OWN.join(", "),
                    IMPORT_PASSTHROUGH.join(", ")
                ));
            }
        }
        let text = |key: &str| -> Result<Option<String>, String> {
            match args.get(key) {
                None | Some(Value::Null) => Ok(None),
                Some(Value::String(text)) if !text.trim().is_empty() => Ok(Some(text.trim().to_string())),
                Some(_) => Err(format!("'{key}' is a path or a pattern, as text.")),
            }
        };
        let listed = match args.get("files") {
            None | Some(Value::Null) => None,
            Some(Value::Array(items)) => Some(
                items
                    .iter()
                    .map(|item| {
                        item.as_str()
                            .map(str::to_string)
                            .ok_or_else(|| "'files' is a list of absolute paths.".to_string())
                    })
                    .collect::<Result<Vec<_>, _>>()?,
            ),
            Some(_) => return Err("'files' is a list of absolute paths.".into()),
        };
        let dir = text("dir")?;
        let (mut found, folder) = match (listed, dir) {
            (Some(_), Some(_)) => return Err("Give 'files' or 'dir', not both.".into()),
            (None, None) => {
                return Err(
                    "Give 'files' (absolute paths to r.X.Z.mca files) or 'dir' (a folder of them, with 'glob', \
                     default r.*.mca)."
                        .into(),
                );
            }
            (Some(paths), None) => {
                if paths.is_empty() {
                    return Err("'files' is empty: there is nothing to import.".into());
                }
                let mut found = Vec::new();
                for path in &paths {
                    let source = files::upload_source(path, state)?;
                    let name = files::file_name(path);
                    let region = region_of(&name).ok_or_else(|| {
                        format!(
                            "{name} is not a region file's name (r.X.Z.mca, as Minecraft writes it): the region \
                             it holds is read from the name."
                        )
                    })?;
                    let bytes = std::fs::metadata(&source).map(|meta| meta.len()).unwrap_or(0);
                    found.push(RegionFile {
                        path: source,
                        region,
                        bytes,
                    });
                }
                let folder = found[0].path.parent().map(Path::to_path_buf);
                (found, folder)
            }
            (None, Some(dir)) => {
                let folder = PathBuf::from(&dir);
                if !folder.is_absolute() {
                    return Err(format!(
                        "'dir' must be an absolute path on this machine: the orchestrator does not share your \
                         working directory. '{dir}' is relative."
                    ));
                }
                if !folder.is_dir() {
                    return Err(format!("{dir} is not a folder."));
                }
                let glob = text("glob")?.unwrap_or_else(|| DEFAULT_GLOB.to_string());
                let found = select_dir(&folder, &glob)?;
                for file in &found {
                    files::upload_source(&files::shown(&file.path), state)?;
                }
                if found.is_empty() {
                    return Err(format!("No region file (r.X.Z.mca) in {dir} matches '{glob}'."));
                }
                (found, Some(folder))
            }
        };
        // One file per region: two would race each other's chunks.
        let mut seen = HashSet::new();
        for file in &found {
            if !seen.insert(file.region) {
                return Err(format!(
                    "Two files hold region ({}, {}); give each region once.",
                    file.region.0, file.region.1
                ));
            }
        }
        let empty: Vec<String> = found
            .iter()
            .filter(|file| file.bytes == 0)
            .map(RegionFile::name)
            .collect();
        found.retain(|file| file.bytes > 0);
        if found.is_empty() {
            return Err("Every region file given is empty: there is nothing to import.".into());
        }
        if found.len() > MAX_REGIONS {
            return Err(format!(
                "That is {} region files; one job takes at most {MAX_REGIONS}. Split it.",
                found.len()
            ));
        }
        let (registry, registry_extra) = match text("registry")? {
            Some(path) => {
                let registry = files::upload_source(&path, state)?;
                let name = files::file_name(&path);
                if !matches!(name.as_str(), "registry.json" | "blocks.json" | "level.dat") {
                    return Err(format!(
                        "'registry' is the source's registry.json, blocks.json or level.dat, not {name}: the game \
                         tells them apart by name."
                    ));
                }
                let extras = match args.get("registryExtra").and_then(Value::as_array) {
                    Some(extras) => extras
                        .iter()
                        .filter_map(Value::as_str)
                        .map(|extra| files::upload_source(extra, state))
                        .collect::<Result<Vec<_>, _>>()?,
                    None => registry_extras(&registry),
                };
                (registry, extras)
            }
            None => folder.as_deref().and_then(find_registry).ok_or_else(|| {
                format!(
                    "No registry: the game needs the source's block ids to remap them. Give 'registry' (its \
                     registry.json, blocks.json or level.dat); none was found in {} or the folder above it.",
                    folder
                        .as_deref()
                        .map(files::shown)
                        .unwrap_or_else(|| "the files' folder".into())
                )
            })?,
        };
        let expect = match text("expect")? {
            Some(path) => {
                let manifest = files::upload_source(&path, state)?;
                let name = files::file_name(&path);
                if !name.ends_with(".json") {
                    return Err(format!("'expect' is an export's manifest.json, not {name}."));
                }
                Some(manifest)
            }
            None => None,
        };
        let mut names: Vec<String> = std::iter::once(&registry)
            .chain(registry_extra.iter())
            .chain(expect.iter())
            .map(|path| files::file_name(&files::shown(path)))
            .collect();
        for name in &names {
            if !files::valid_inbox_name(name) {
                return Err(format!(
                    "{name} is not a name the game's inbox takes ([A-Za-z0-9._-])."
                ));
            }
        }
        names.sort();
        names.dedup();
        if names.len() != 1 + registry_extra.len() + expect.iter().count() {
            return Err("The registry and the manifest have the same file name; rename one.".into());
        }
        let give_up_minutes = match args.get("giveUpMinutes") {
            None | Some(Value::Null) => DEFAULT_GIVE_UP_MINUTES,
            Some(value) => value
                .as_f64()
                .filter(|minutes| minutes.is_finite() && *minutes >= 0.0)
                .ok_or("'giveUpMinutes' is a number of minutes, 0 or more.")?
                .min(7.0 * 24.0 * 60.0),
        };
        let retry_seconds = match args.get("retrySeconds") {
            None | Some(Value::Null) => DEFAULT_RETRY_SECONDS,
            Some(value) => value
                .as_u64()
                .ok_or("'retrySeconds' is a whole number of seconds.")?
                .min(3600),
        };
        let flag = |key: &str, default: bool| -> Result<bool, String> {
            match args.get(key) {
                None | Some(Value::Null) => Ok(default),
                Some(Value::Bool(on)) => Ok(*on),
                Some(_) => Err(format!("'{key}' is true or false.")),
            }
        };
        let game: Map<String, Value> = args
            .iter()
            .filter(|(key, _)| IMPORT_PASSTHROUGH.contains(&key.as_str()))
            .map(|(key, value)| (key.clone(), value.clone()))
            .collect();
        if let Some(chunks) = game.get("chunks") {
            chunk_box(chunks)?;
        }
        Ok(Self {
            regions: found,
            empty,
            registry,
            registry_extra,
            expect,
            dry_run: flag("dryRun", true)?,
            give_up: Duration::from_secs_f64(give_up_minutes * 60.0),
            retry_wait: Duration::from_secs(retry_seconds),
            keep_uploaded: flag("keepUploaded", false)?,
            game,
        })
    }

    /// The import as stored in the pipeline: every file by its absolute path, so a resume works on
    /// the same files whatever has been added to the folder since.
    pub fn to_args(&self) -> Value {
        let mut args = self.game.clone();
        args.insert("op".into(), json!("import"));
        args.insert(
            "files".into(),
            json!(
                self.regions
                    .iter()
                    .map(|file| files::shown(&file.path))
                    .collect::<Vec<_>>()
            ),
        );
        args.insert("registry".into(), json!(files::shown(&self.registry)));
        args.insert(
            "registryExtra".into(),
            json!(
                self.registry_extra
                    .iter()
                    .map(|path| files::shown(path))
                    .collect::<Vec<_>>()
            ),
        );
        if let Some(expect) = &self.expect {
            args.insert("expect".into(), json!(files::shown(expect)));
        }
        args.insert("dryRun".into(), json!(self.dry_run));
        args.insert("giveUpMinutes".into(), json!(self.give_up.as_secs_f64() / 60.0));
        args.insert("retrySeconds".into(), json!(self.retry_wait.as_secs()));
        args.insert("keepUploaded".into(), json!(self.keep_uploaded));
        Value::Object(args)
    }

    /// What the agent is told at submit: what was found, before anything is sent.
    pub fn describe(&self) -> Value {
        let mut plan = json!({
            "regions": self.regions.len(),
            "bytes": self.regions.iter().map(|file| file.bytes).sum::<u64>(),
            "first": self.regions.first().map(RegionFile::name),
            "last": self.regions.last().map(RegionFile::name),
            "registry": files::shown(&self.registry),
            "mode": if self.dry_run { "dryRun" } else { "apply" },
        });
        if !self.empty.is_empty() {
            plan["skippedEmpty"] = json!(self.empty.len());
        }
        plan
    }

    /// The files sent once per job, before any region: the registry, what goes with it, the manifest.
    fn shared(&self) -> Vec<PathBuf> {
        std::iter::once(self.registry.clone())
            .chain(self.registry_extra.iter().cloned())
            .chain(self.expect.clone())
            .collect()
    }
}

/// A chunk box `{x, z, toX, toZ}`, in order (low, high), checked to be inside the world.
fn chunk_box(value: &Value) -> Result<[i64; 4], String> {
    let message = "'chunks' is {x, z, toX, toZ} in chunk coordinates.";
    let get = |key: &str| value.get(key).and_then(Value::as_i64).ok_or(message);
    let (x, z, to_x, to_z) = (get("x")?, get("z")?, get("toX")?, get("toZ")?);
    if [x, z, to_x, to_z].iter().any(|n| n.abs() > MAX_CHUNK) {
        return Err(format!(
            "'chunks' reaches past the world's edge (±{MAX_CHUNK} chunks)."
        ));
    }
    Ok([x.min(to_x), z.min(to_z), x.max(to_x), z.max(to_z)])
}

/// One call's worth of an export: a whole region, or the part of a chunk box inside it.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ExportUnit {
    pub region: [i32; 2],
    /// `[x, z, toX, toZ]`, or none for the whole region.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub chunks: Option<[i64; 4]>,
}

/// An export as it will run.
#[derive(Debug, Clone)]
pub struct ExportPlan {
    pub units: Vec<ExportUnit>,
    pub save_to: PathBuf,
    /// Leave the exports on the game's machine once they are here.
    pub keep_exported: bool,
    /// `dimension`, `load`: handed to `server_export_regions` as they are.
    pub game: Map<String, Value>,
}

impl ExportPlan {
    pub fn parse(args: &Map<String, Value>, state: Option<&Path>) -> Result<Self, String> {
        for key in args.keys() {
            if !EXPORT_FIELDS.contains(&key.as_str()) {
                return Err(format!(
                    "export does not take '{key}'. It takes: {}.",
                    EXPORT_FIELDS.join(", ")
                ));
            }
        }
        let save_to = match args.get("saveTo").and_then(Value::as_str).map(str::trim) {
            Some(path) if !path.is_empty() => PathBuf::from(path),
            _ => {
                return Err("Give 'saveTo': an absolute folder on this machine for the region files.".into());
            }
        };
        if !save_to.is_absolute() {
            return Err(format!(
                "'saveTo' must be an absolute path: the orchestrator does not share your working directory. \
                 '{}' is relative.",
                files::shown(&save_to)
            ));
        }
        if save_to.exists() && !save_to.is_dir() {
            return Err(format!("{} exists and is not a folder.", files::shown(&save_to)));
        }
        if let Some(state) = state
            && files::check_target(&save_to.join("registry.json"), "registry.json", Some(state)).is_err()
        {
            return Err(format!(
                "{} is inside the orchestrator's own state folder; save it somewhere else.",
                files::shown(&save_to)
            ));
        }
        let units = match (args.get("chunks"), args.get("regions")) {
            (Some(_), Some(_)) => return Err("Give 'chunks' or 'regions', not both.".into()),
            (None, None) => {
                return Err("Give 'chunks' {x, z, toX, toZ} or 'regions' [[rx, rz], ...] to export.".into());
            }
            (Some(chunks), None) => {
                let [x, z, to_x, to_z] = chunk_box(chunks)?;
                let regions_x = (x.div_euclid(32), to_x.div_euclid(32));
                let regions_z = (z.div_euclid(32), to_z.div_euclid(32));
                let count = (regions_x.1 - regions_x.0 + 1) * (regions_z.1 - regions_z.0 + 1);
                if count > MAX_REGIONS as i64 {
                    return Err(format!(
                        "That box spans {count} regions; one job exports at most {MAX_REGIONS}. Split it."
                    ));
                }
                let mut units = Vec::new();
                for rx in regions_x.0..=regions_x.1 {
                    for rz in regions_z.0..=regions_z.1 {
                        let clipped = [
                            x.max(rx * 32),
                            z.max(rz * 32),
                            to_x.min(rx * 32 + 31),
                            to_z.min(rz * 32 + 31),
                        ];
                        let whole = clipped == [rx * 32, rz * 32, rx * 32 + 31, rz * 32 + 31];
                        units.push(ExportUnit {
                            region: [rx as i32, rz as i32],
                            chunks: (!whole).then_some(clipped),
                        });
                    }
                }
                units
            }
            (None, Some(regions)) => {
                let message = "'regions' is a list of [rx, rz] pairs.";
                let list = regions.as_array().ok_or(message)?;
                if list.is_empty() {
                    return Err("'regions' is empty: there is nothing to export.".into());
                }
                if list.len() > MAX_REGIONS {
                    return Err(format!(
                        "One job exports at most {MAX_REGIONS} regions. Split it."
                    ));
                }
                let mut units: Vec<ExportUnit> = Vec::new();
                for pair in list {
                    let pair = pair.as_array().filter(|pair| pair.len() == 2).ok_or(message)?;
                    let coordinate = |value: &Value| {
                        value
                            .as_i64()
                            .filter(|n| n.abs() <= MAX_CHUNK / 32)
                            .map(|n| n as i32)
                            .ok_or(message)
                    };
                    let unit = ExportUnit {
                        region: [coordinate(&pair[0])?, coordinate(&pair[1])?],
                        chunks: None,
                    };
                    if !units.contains(&unit) {
                        units.push(unit);
                    }
                }
                units
            }
        };
        let game = args
            .iter()
            .filter(|(key, _)| matches!(key.as_str(), "dimension" | "load"))
            .map(|(key, value)| (key.clone(), value.clone()))
            .collect();
        let keep_exported = match args.get("keepExported") {
            None | Some(Value::Null) => false,
            Some(Value::Bool(keep)) => *keep,
            Some(_) => return Err("'keepExported' is true or false.".into()),
        };
        Ok(Self {
            units,
            save_to,
            keep_exported,
            game,
        })
    }

    pub fn to_args(&self) -> Value {
        let mut args = self.game.clone();
        args.insert("op".into(), json!("export"));
        args.insert("saveTo".into(), json!(files::shown(&self.save_to)));
        if self.keep_exported {
            args.insert("keepExported".into(), json!(true));
        }
        // Each region as its own unit, so a resume finds them by region.
        if self.units.iter().all(|unit| unit.chunks.is_none()) {
            args.insert(
                "regions".into(),
                json!(self.units.iter().map(|unit| unit.region).collect::<Vec<_>>()),
            );
        } else {
            // The box again, from its pieces: parsed, it gives the same pieces back.
            let all: Vec<[i64; 4]> = self
                .units
                .iter()
                .map(|unit| {
                    unit.chunks.unwrap_or([
                        i64::from(unit.region[0]) * 32,
                        i64::from(unit.region[1]) * 32,
                        i64::from(unit.region[0]) * 32 + 31,
                        i64::from(unit.region[1]) * 32 + 31,
                    ])
                })
                .collect();
            let fold = |pick: fn(&[i64; 4]) -> i64, low: bool| {
                let values = all.iter().map(pick);
                if low { values.min() } else { values.max() }.unwrap_or(0)
            };
            args.insert(
                "chunks".into(),
                json!({
                    "x": fold(|c| c[0], true),
                    "z": fold(|c| c[1], true),
                    "toX": fold(|c| c[2], false),
                    "toZ": fold(|c| c[3], false),
                }),
            );
        }
        Value::Object(args)
    }

    pub fn describe(&self) -> Value {
        json!({
            "regions": self.units.len(),
            "saveTo": files::shown(&self.save_to),
        })
    }
}

/// Checks a regions step's arguments without running anything: what a pipeline's submit and dry
/// run do for a `regions` step.
pub fn check_args(args: &Value) -> Result<(), String> {
    let Some(map) = args.as_object() else {
        return Err("'regions' is an object.".into());
    };
    let state = crate::paths::state_directory().ok();
    match map.get("op").and_then(Value::as_str) {
        Some("import") => ImportPlan::parse(map, state.as_deref()).map(|_| ()),
        Some("export") => ExportPlan::parse(map, state.as_deref()).map(|_| ()),
        _ => Err("'regions.op' is import or export.".into()),
    }
}

// ----------------------------------------------------------------------
// Where a job is: the cursor, and the counting
// ----------------------------------------------------------------------

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum RegionStatus {
    /// Not sent yet, or to be sent again (after a restart the game's inbox may be gone).
    Waiting,
    /// In the game's inbox, not imported yet.
    Uploaded,
    /// Imported but for chunks a player was near: tried again after the others.
    Pending,
    Done,
    /// The game refused it; the job stopped there.
    Failed,
}

/// One region file's part of an import, folded over every call made for it.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RegionState {
    pub file: String,
    pub region: [i32; 2],
    pub bytes: u64,
    pub state: RegionStatus,
    /// Calls made for it.
    #[serde(default)]
    pub rounds: u32,
    /// Its chunk counts, folded across calls by [`fold_apply`].
    #[serde(default, skip_serializing_if = "Map::is_empty")]
    pub chunks: Map<String, Value>,
    /// The chunks still pending after its last call, with who is near.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub pending_chunks: Vec<Value>,
    #[serde(default, skip_serializing_if = "Map::is_empty")]
    pub tile_entities: Map<String, Value>,
    #[serde(default, skip_serializing_if = "Map::is_empty")]
    pub verify: Map<String, Value>,
    #[serde(default, skip_serializing_if = "Map::is_empty")]
    pub backup: Map<String, Value>,
    #[serde(default)]
    pub ms: u64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

impl RegionState {
    fn new(file: &RegionFile) -> Self {
        Self {
            file: files::shown(&file.path),
            region: [file.region.0, file.region.1],
            bytes: file.bytes,
            state: RegionStatus::Waiting,
            rounds: 0,
            chunks: Map::new(),
            pending_chunks: Vec::new(),
            tile_entities: Map::new(),
            verify: Map::new(),
            backup: Map::new(),
            ms: 0,
            error: None,
        }
    }

    fn name(&self) -> String {
        files::file_name(&self.file)
    }

    fn count(&self, key: &str) -> i64 {
        self.chunks.get(key).and_then(Value::as_i64).unwrap_or(0)
    }
}

/// An import's place, kept in its step's record.
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ImportCursor {
    #[serde(default)]
    pub regions: Vec<RegionState>,
    /// The game's backup for this job: taken from the first apply, passed on every later call, so
    /// one `server_undo` puts the whole job back.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub backup_id: Option<String>,
    /// A dry run's report beyond chunk counts: blocksByMod, tileEntities, remap, summed or merged.
    #[serde(default, skip_serializing_if = "Map::is_empty")]
    pub dry: Map<String, Value>,
    /// The totals, one line: what the summary's first line shows.
    #[serde(default)]
    pub line: String,
}

impl ImportCursor {
    /// Lines the cursor up with the plan: a region done stays done, one pending stays pending, and
    /// anything else is sent again (after a restart the game's inbox may have been emptied).
    pub fn reconcile(&mut self, plan: &ImportPlan) {
        let regions = plan
            .regions
            .iter()
            .map(|file| {
                let key = files::shown(&file.path);
                match self.regions.iter().find(|region| region.file == key) {
                    Some(known) => {
                        let mut region = known.clone();
                        region.state = match region.state {
                            RegionStatus::Done => RegionStatus::Done,
                            RegionStatus::Pending => RegionStatus::Pending,
                            RegionStatus::Failed if region.rounds > 0 => RegionStatus::Pending,
                            _ => RegionStatus::Waiting,
                        };
                        region.error = None;
                        region
                    }
                    None => RegionState::new(file),
                }
            })
            .collect();
        self.regions = regions;
    }
}

fn numbers(value: Option<&Value>) -> Map<String, Value> {
    value
        .and_then(Value::as_object)
        .map(|map| {
            map.iter()
                .filter(|(_, value)| value.is_number())
                .map(|(key, value)| (key.clone(), value.clone()))
                .collect()
        })
        .unwrap_or_default()
}

/// Folds one `server_import_regions` apply result into its region's counts.
///
/// The first call's counts are taken as they are. A later call (for chunks left pending) reports
/// what it replaced or created now, and counts every chunk done in an earlier call as `unchanged`.
/// So: `replaced` and `created` add up; `unchanged` keeps only what was truly unchanged (this call's
/// count less what earlier calls wrote, never below the first call's); `selected` is the first
/// call's; and what describes the region now (`pending`, `failed`, `keptNonNatural`, anything else)
/// is the latest call's.
pub fn fold_apply(region: &mut RegionState, result: &Value) {
    let now = numbers(result.get("chunks"));
    if region.rounds == 0 {
        region.chunks = now;
    } else {
        let done_before = region.count("replaced") + region.count("created");
        for (key, value) in now {
            let n = value.as_i64().unwrap_or(0);
            let folded = match key.as_str() {
                "replaced" | "created" => region.count(&key) + n,
                "unchanged" => region.count("unchanged").max(n - done_before),
                "selected" if region.chunks.contains_key("selected") => region.count("selected"),
                _ => n,
            };
            region.chunks.insert(key, json!(folded));
        }
    }
    region.rounds += 1;
    region.pending_chunks = result
        .get("pendingChunks")
        .and_then(Value::as_array)
        .map(|chunks| chunks.iter().take(PENDING_KEPT).cloned().collect())
        .unwrap_or_default();
    if region.count("pending") == 0 {
        region.pending_chunks.clear();
    }
    add_totals(&mut region.tile_entities, &numbers(result.get("tileEntities")));
    add_totals(&mut region.verify, &numbers(result.get("verify")));
    add_totals(&mut region.backup, &numbers(result.get("backup")));
    region.ms += result.get("ms").and_then(Value::as_u64).unwrap_or(0);
}

/// Folds one dry-run result: its region's chunk counts, and the job's blocks by mod, tile
/// entities and remap.
pub fn fold_dry(region: &mut RegionState, dry: &mut Map<String, Value>, result: &Value) {
    region.chunks = numbers(result.get("chunks"));
    region.rounds += 1;
    region.ms += result.get("ms").and_then(Value::as_u64).unwrap_or(0);
    for key in ["blocksByMod", "tileEntities"] {
        let entry = dry.entry(key.to_string()).or_insert_with(|| json!({}));
        if let Some(map) = entry.as_object_mut() {
            add_totals(map, &numbers(result.get(key)));
        }
    }
    if let Some(remap) = result.get("remap") {
        let entry = dry.entry("remap".to_string()).or_insert_with(|| json!({}));
        let mut ignored = 0;
        merge_json(entry, remap, &mut ignored);
    }
}

/// The job's totals, summed over its regions: the step's result, and (compacted) its one line.
pub fn totals(cursor: &ImportCursor, dry_run: bool) -> Value {
    let mut chunks = Map::new();
    let mut tile_entities = Map::new();
    let mut verify = Map::new();
    let mut backup = Map::new();
    let mut ms = 0u64;
    for region in &cursor.regions {
        add_totals(&mut chunks, &region.chunks);
        add_totals(&mut tile_entities, &region.tile_entities);
        add_totals(&mut verify, &region.verify);
        add_totals(&mut backup, &region.backup);
        ms += region.ms;
    }
    let count = |status: RegionStatus| {
        cursor
            .regions
            .iter()
            .filter(|region| region.state == status)
            .count()
    };
    let mut regions = json!({"done": count(RegionStatus::Done), "total": cursor.regions.len()});
    if count(RegionStatus::Pending) > 0 {
        regions["pending"] = json!(count(RegionStatus::Pending));
    }
    if count(RegionStatus::Failed) > 0 {
        regions["failed"] = json!(count(RegionStatus::Failed));
    }
    let mut totals = json!({"regions": regions, "chunks": chunks});
    if dry_run {
        totals["dryRun"] = json!(true);
        for key in ["tileEntities", "blocksByMod", "remap"] {
            if let Some(value) = cursor.dry.get(key) {
                totals[key] = value.clone();
            }
        }
    } else {
        if !tile_entities.is_empty() {
            totals["tileEntities"] = Value::Object(tile_entities);
        }
        if !verify.is_empty() {
            totals["verify"] = Value::Object(verify);
        }
        if cursor.backup_id.is_some() || !backup.is_empty() {
            let mut entry = Value::Object(backup);
            if let Some(id) = &cursor.backup_id {
                entry["id"] = json!(id);
            }
            totals["backup"] = entry;
        }
        let pending: Vec<&Value> = cursor
            .regions
            .iter()
            .filter(|region| region.state == RegionStatus::Pending)
            .flat_map(|region| region.pending_chunks.iter())
            .collect();
        let pending_count: i64 = cursor
            .regions
            .iter()
            .filter(|region| region.state == RegionStatus::Pending)
            .map(|region| region.count("pending"))
            .sum();
        if !pending.is_empty() {
            totals["pendingChunks"] = json!(pending.iter().take(PENDING_SHOWN).collect::<Vec<_>>());
        }
        if pending_count > PENDING_SHOWN as i64 {
            totals["pendingMore"] = json!(pending_count - pending.len().min(PENDING_SHOWN) as i64);
        }
    }
    totals["ms"] = json!(ms);
    totals
}

/// The totals as one compact line: the large maps (a dry run's every mod, its remap) cut to what a
/// person reads at a glance; the step's result keeps them whole.
pub fn line_of(totals: &Value) -> String {
    let mut line = totals.clone();
    if let Some(object) = line.as_object_mut() {
        object.remove("remap");
        if let Some(Value::Object(mods)) = object.get("blocksByMod").cloned() {
            let mut ranked: Vec<(String, f64)> = mods
                .iter()
                .map(|(name, count)| (name.clone(), count.as_f64().unwrap_or(0.0)))
                .collect();
            ranked.sort_by(|a, b| b.1.total_cmp(&a.1));
            let mut kept = Map::new();
            for (name, _) in ranked.iter().take(MODS_SHOWN) {
                kept.insert(name.clone(), mods[name].clone());
            }
            if ranked.len() > MODS_SHOWN {
                kept.insert("otherMods".into(), json!(ranked.len() - MODS_SHOWN));
            }
            object.insert("blocksByMod".into(), Value::Object(kept));
        }
    }
    serde_json::to_string(&line).unwrap_or_default()
}

/// What a give-up says: how many chunks are still pending, where, and who is near.
fn pending_text(cursor: &ImportCursor) -> String {
    let pending: Vec<&RegionState> = cursor
        .regions
        .iter()
        .filter(|region| region.state == RegionStatus::Pending)
        .collect();
    let chunks: i64 = pending.iter().map(|region| region.count("pending")).sum();
    let named: Vec<String> = pending
        .iter()
        .flat_map(|region| region.pending_chunks.iter())
        .take(PENDING_SHOWN)
        .map(|entry| {
            let at = entry
                .get("chunk")
                .map(|chunk| chunk.to_string())
                .unwrap_or_else(|| "?".into());
            let near: Vec<&str> = entry
                .get("near")
                .and_then(Value::as_array)
                .map(|near| near.iter().filter_map(Value::as_str).collect())
                .unwrap_or_default();
            if near.is_empty() {
                at
            } else {
                format!("{at} near {}", near.join(", "))
            }
        })
        .collect();
    format!(
        "{chunks} chunk(s) still pending in {} region(s){}",
        pending.len(),
        if named.is_empty() {
            String::new()
        } else {
            format!(": {}", named.join("; "))
        }
    )
}

/// Merges `from` into `into`: objects key by key, arrays by appending what they lack, and a value
/// both give differently keeps the first and is counted as a conflict. The rule for an export's
/// several `registry.json` and `manifest.json` files (one per region call) becoming one.
pub fn merge_json(into: &mut Value, from: &Value, conflicts: &mut usize) {
    match (into, from) {
        (Value::Object(into), Value::Object(from)) => {
            for (key, value) in from {
                match into.get_mut(key) {
                    Some(existing) => merge_json(existing, value, conflicts),
                    None => {
                        into.insert(key.clone(), value.clone());
                    }
                }
            }
        }
        (Value::Array(into), Value::Array(from)) => {
            // By their text, once: a manifest lists a hundred thousand chunks.
            let mut seen: HashSet<String> = into.iter().map(Value::to_string).collect();
            for item in from {
                if seen.insert(item.to_string()) {
                    into.push(item.clone());
                }
            }
        }
        (into, from) => {
            if into != from {
                *conflicts += 1;
            }
        }
    }
}

/// An export's place, kept in its step's record.
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ExportCursor {
    #[serde(default)]
    pub units: Vec<ExportState>,
    /// What this job's export folders are named from. None in a job begun before it was kept.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub prefix: Option<String>,
    /// The game had no export under the prefix before the job's first: what is there is the job's.
    #[serde(default)]
    pub ours: bool,
    #[serde(default)]
    pub line: String,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ExportState {
    #[serde(flatten)]
    pub unit: ExportUnit,
    pub done: bool,
    /// Its folder on the game's machine, written down before the call that makes it.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub name: Option<String>,
    /// Every file the game listed was fetched and matched its SHA-256.
    #[serde(default)]
    pub verified: bool,
    /// Its folder on the game's machine is gone.
    #[serde(default)]
    pub removed: bool,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub files: Vec<String>,
    #[serde(default)]
    pub bytes: u64,
    #[serde(default, skip_serializing_if = "Map::is_empty")]
    pub counts: Map<String, Value>,
}

fn export_totals(cursor: &ExportCursor, save_to: &Path, conflicts: usize) -> Value {
    let mut counts = Map::new();
    for unit in &cursor.units {
        add_totals(&mut counts, &unit.counts);
    }
    let mut totals = json!({
        "regions": {
            "done": cursor.units.iter().filter(|unit| unit.done).count(),
            "total": cursor.units.len(),
        },
        "files": cursor.units.iter().map(|unit| unit.files.len()).sum::<usize>(),
        "bytes": cursor.units.iter().map(|unit| unit.bytes).sum::<u64>(),
        "saveTo": files::shown(save_to),
    });
    if !counts.is_empty() {
        totals["counts"] = Value::Object(counts);
    }
    if conflicts > 0 {
        totals["registryConflicts"] = json!(conflicts);
    }
    totals
}

// ----------------------------------------------------------------------
// Running the step
// ----------------------------------------------------------------------

/// How a run attempt of an import ended before its last region, other than by finishing.
fn attempt_with(line: String, result: Value, passed: bool) -> Attempt {
    let mut attempt = Attempt::failed(line);
    attempt.passed = passed;
    attempt.result = result;
    attempt
}

impl Exec {
    /// A `regions` step: an import or an export, carried on from where its cursor says.
    pub(super) async fn run_regions(
        &self,
        step: &Step,
        ctx: &ItemCtx,
        args: &Value,
        instance: Option<&str>,
    ) -> Result<Attempt, Halt> {
        let state = crate::paths::state_directory().ok();
        let Some(map) = args.as_object() else {
            return Ok(Attempt::failed("'regions' is an object."));
        };
        match map.get("op").and_then(Value::as_str) {
            Some("import") => match ImportPlan::parse(map, state.as_deref()) {
                Ok(plan) => self.run_import(step, ctx, plan, instance).await,
                Err(problem) => Ok(Attempt::failed(problem)),
            },
            Some("export") => match ExportPlan::parse(map, state.as_deref()) {
                Ok(plan) => self.run_export(step, ctx, plan, instance, state.as_deref()).await,
                Err(problem) => Ok(Attempt::failed(problem)),
            },
            _ => Ok(Attempt::failed("'regions.op' is import or export.")),
        }
    }

    /// The endpoint the job acts on: the one it named, resolved now. A game that is not connected
    /// is waited for, as a tool step waits; one connected without the tool is a failure at once.
    async fn region_endpoint(
        &self,
        step_id: &str,
        instance: Option<&str>,
        tool: &str,
    ) -> Result<Result<String, String>, Halt> {
        let since = tokio::time::Instant::now();
        loop {
            match self.router.resolve_endpoint(instance, tool) {
                Ok(endpoint) => return Ok(Ok(endpoint)),
                // Nothing there to ask yet: wait. Anything else (no such tool, two games and no
                // focus) will not change by waiting.
                Err(problem)
                    if problem.starts_with("No Minecraft instance")
                        || problem.starts_with("There is no connected") =>
                {
                    let limit = Duration::from_secs(self.spec.instance_wait_seconds);
                    if since.elapsed() >= limit {
                        return Err(Halt::Pause {
                            step: step_id.to_string(),
                            kind: "instance",
                            message: format!(
                                "{problem} (waited {} s). Start it, then resume.",
                                limit.as_secs()
                            ),
                        });
                    }
                    self.activity(format!("{step_id}: waiting for the game to connect"));
                    self.sleep(Duration::from_secs(5)).await?;
                }
                Err(problem) => return Ok(Err(problem)),
            }
        }
    }

    fn load_cursor<T: DeserializeOwned + Default>(&self, ctx: &ItemCtx, step_id: &str) -> T {
        self.record_of(ctx, step_id)
            .map(|record| record.cursor)
            .filter(|cursor| !cursor.is_null())
            .and_then(|cursor| serde_json::from_value(cursor).ok())
            .unwrap_or_default()
    }

    fn keep_cursor(&self, ctx: &ItemCtx, step_id: &str, cursor: &impl Serialize) {
        let value = serde_json::to_value(cursor).unwrap_or(Value::Null);
        self.record(ctx, step_id, |record| record.cursor = value);
    }

    /// Sends one local file to the game's inbox. A game that went away pauses the job (resume
    /// carries on once it is back); any other failure is the job's.
    async fn send_file(
        &self,
        step_id: &str,
        endpoint: &str,
        group: &str,
        path: &Path,
    ) -> Result<Result<(), String>, Halt> {
        let name = files::file_name(&files::shown(path));
        let reading = path.to_path_buf();
        let bytes = match tokio::task::spawn_blocking(move || std::fs::read(&reading)).await {
            Ok(Ok(bytes)) => bytes,
            Ok(Err(error)) => return Ok(Err(format!("reading {}: {error}", files::shown(path)))),
            Err(error) => return Ok(Err(format!("reading {}: {error}", files::shown(path)))),
        };
        match self
            .router
            .put_file_to(endpoint, Some(&self.caller), group, &name, &bytes)
            .await
        {
            Ok(_) => Ok(Ok(())),
            Err(_) if self.router.registry().get(endpoint).is_none() => Err(Halt::Pause {
                step: step_id.to_string(),
                kind: "instance",
                message: format!(
                    "{endpoint} went away while {name} was being sent. Once it is back, resume: the job carries \
                     on from that file."
                ),
            }),
            Err(error) => Ok(Err(format!("sending {name} to {endpoint}: {error:#}"))),
        }
    }

    /// One call of a game tool for a region: never cut off by a cancel, and a busy game waited out
    /// even when it says the effect of the try is unknown, since a region done twice is harmless.
    async fn region_call(
        &self,
        step_id: &str,
        tool: &str,
        arguments: Map<String, Value>,
        endpoint: &str,
    ) -> Result<Called, Halt> {
        let started = tokio::time::Instant::now();
        loop {
            let called = self
                .call_for(step_id, tool, arguments.clone(), Some(endpoint), true, false)
                .await?;
            let busy = called
                .structured
                .as_ref()
                .and_then(|structured| structured.get("busy"))
                .cloned();
            if called.is_error
                && let Some(busy) = busy
                && started.elapsed() < BUSY_PATIENCE
            {
                let wait = busy
                    .get("retryAfterMs")
                    .and_then(Value::as_u64)
                    .unwrap_or(5000)
                    .clamp(1000, 60_000);
                self.activity(format!(
                    "{step_id}: server busy; trying again in {} s",
                    wait / 1000
                ));
                self.sleep(Duration::from_millis(wait)).await?;
                continue;
            }
            return Ok(called);
        }
    }

    /// Between regions: a cancel ends the job here, an owner's pause stops it to be resumed.
    fn between_regions(&self, step_id: &str) -> Result<(), Halt> {
        if self.cancelled() {
            return Err(Halt::Cancelled);
        }
        if self.pause.swap(false, Ordering::SeqCst) {
            return Err(Halt::Pause {
                step: step_id.to_string(),
                kind: "owner",
                message: "Stopped by request between two regions. Resume to go on from the next.".into(),
            });
        }
        Ok(())
    }

    async fn run_import(
        &self,
        step: &Step,
        ctx: &ItemCtx,
        plan: ImportPlan,
        instance: Option<&str>,
    ) -> Result<Attempt, Halt> {
        let endpoint = match self.region_endpoint(&step.id, instance, IMPORT_TOOL).await? {
            Ok(endpoint) => endpoint,
            Err(problem) => return Ok(Attempt::failed(problem)),
        };
        // The pipeline's id is letters and digits: a valid inbox group, one per job.
        let group = format!("regions-{}", self.id);
        let keep_uploaded = plan.keep_uploaded;
        let ended = self.import_regions(step, ctx, plan, &endpoint, &group).await;
        // However it ended (done, given up, refused, cancelled, paused), the files sent for it come
        // back out of the inbox: a resume sends again whatever it still needs, so a file left behind
        // would only take room. Failing to delete does not change how the job ended.
        if !keep_uploaded {
            let _ = self
                .router
                .delete_uploaded(&endpoint, Some(&self.caller), &group, None)
                .await;
        }
        ended
    }

    async fn import_regions(
        &self,
        step: &Step,
        ctx: &ItemCtx,
        plan: ImportPlan,
        endpoint: &str,
        group: &str,
    ) -> Result<Attempt, Halt> {
        let endpoint = endpoint.to_string();
        let group = group.to_string();
        let mut cursor: ImportCursor = self.load_cursor(ctx, &step.id);
        cursor.reconcile(&plan);
        cursor.line = line_of(&totals(&cursor, plan.dry_run));
        self.keep_cursor(ctx, &step.id, &cursor);
        let total = cursor.regions.len();

        // Once per run of the step: after a restart the inbox may have been emptied.
        for path in plan.shared() {
            self.activity(format!(
                "{}: sending {}",
                step.id,
                files::file_name(&files::shown(&path))
            ));
            if let Err(problem) = self.send_file(&step.id, &endpoint, &group, &path).await? {
                return Ok(attempt_with(problem, totals(&cursor, plan.dry_run), false));
            }
        }

        // The give-up clock starts again on every run: a job resumed the next morning has its full
        // patience.
        let mut last_progress = tokio::time::Instant::now();
        let mut sent: HashSet<usize> = HashSet::new();
        let mut first_pass = true;
        loop {
            let open = |status: RegionStatus| -> Vec<usize> {
                cursor
                    .regions
                    .iter()
                    .enumerate()
                    .filter(|(_, region)| region.state == status)
                    .map(|(index, _)| index)
                    .collect()
            };
            // The regions not tried yet first, then those left pending: those come back after the
            // others.
            let mut order = open(RegionStatus::Waiting);
            order.extend(open(RegionStatus::Uploaded));
            order.extend(open(RegionStatus::Pending));
            if order.is_empty() {
                break;
            }
            if !first_pass {
                if last_progress.elapsed() >= plan.give_up {
                    return Ok(self.give_up(step, ctx, &plan, &mut cursor));
                }
                self.activity(format!(
                    "{}: {}; trying again in {} s",
                    step.id,
                    pending_text(&cursor),
                    plan.retry_wait.as_secs()
                ));
                self.sleep(plan.retry_wait).await?;
            }
            first_pass = false;
            for index in order {
                self.between_regions(&step.id)?;
                let name = cursor.regions[index].name();
                let [rx, rz] = cursor.regions[index].region;
                let done = cursor
                    .regions
                    .iter()
                    .filter(|region| region.state == RegionStatus::Done)
                    .count();
                if !sent.contains(&index) {
                    self.activity(format!("{}: sending {name} ({} of {total} done)", step.id, done));
                    let path = PathBuf::from(&cursor.regions[index].file);
                    if let Err(problem) = self.send_file(&step.id, &endpoint, &group, &path).await? {
                        cursor.regions[index].state = RegionStatus::Failed;
                        cursor.regions[index].error = Some(problem.clone());
                        self.keep_cursor(ctx, &step.id, &cursor);
                        return Ok(attempt_with(problem, totals(&cursor, plan.dry_run), false));
                    }
                    sent.insert(index);
                    if cursor.regions[index].state == RegionStatus::Waiting {
                        cursor.regions[index].state = RegionStatus::Uploaded;
                    }
                    self.keep_cursor(ctx, &step.id, &cursor);
                }
                let mut arguments = plan.game.clone();
                arguments.insert("source".into(), json!({"inbox": group}));
                arguments.insert("region".into(), json!([rx, rz]));
                arguments.insert(
                    "registry".into(),
                    json!({"file": files::file_name(&files::shown(&plan.registry))}),
                );
                if let Some(expect) = &plan.expect {
                    arguments.insert(
                        "expect".into(),
                        json!({"manifest": files::file_name(&files::shown(expect))}),
                    );
                }
                arguments.insert(
                    "mode".into(),
                    json!(if plan.dry_run { "dryRun" } else { "apply" }),
                );
                if !plan.dry_run
                    && let Some(id) = &cursor.backup_id
                {
                    arguments.insert("backupId".into(), json!(id));
                }
                self.activity(format!("{}: importing {name} ({done} of {total} done)", step.id));
                let called = self
                    .region_call(&step.id, IMPORT_TOOL, arguments, &endpoint)
                    .await?;
                if called.is_error {
                    // The game's own words, whole: they say what to change (an unknown block, a keep
                    // refusal), and a paraphrase would lose it.
                    let message = format!("{name}: {}", strip_banner(&called.text).trim());
                    cursor.regions[index].state = RegionStatus::Failed;
                    cursor.regions[index].error = Some(record::first_chars(&message, 600));
                    cursor.line = line_of(&totals(&cursor, plan.dry_run));
                    self.keep_cursor(ctx, &step.id, &cursor);
                    return Ok(attempt_with(message, totals(&cursor, plan.dry_run), false));
                }
                let value = called.value();
                let region = &mut cursor.regions[index];
                if plan.dry_run {
                    fold_dry(region, &mut cursor.dry, &value);
                    region.state = RegionStatus::Done;
                    last_progress = tokio::time::Instant::now();
                } else {
                    let pending_before = (region.rounds > 0).then(|| region.count("pending"));
                    let wrote_before = region.count("replaced") + region.count("created");
                    fold_apply(region, &value);
                    let pending = region.count("pending");
                    let wrote = region.count("replaced") + region.count("created") > wrote_before;
                    if pending_before.is_none_or(|before| pending < before) || wrote {
                        last_progress = tokio::time::Instant::now();
                    }
                    region.state = if pending > 0 {
                        RegionStatus::Pending
                    } else {
                        RegionStatus::Done
                    };
                    if cursor.backup_id.is_none()
                        && let Some(id) = value.pointer("/backup/id").and_then(Value::as_str)
                    {
                        cursor.backup_id = Some(id.to_string());
                    }
                }
                if cursor.regions[index].state == RegionStatus::Done && !plan.keep_uploaded {
                    // A file left behind only takes room in the inbox; it does not fail the job.
                    let _ = self
                        .router
                        .delete_uploaded(&endpoint, Some(&self.caller), &group, Some(&name))
                        .await;
                    sent.remove(&index);
                }
                cursor.line = line_of(&totals(&cursor, plan.dry_run));
                self.keep_cursor(ctx, &step.id, &cursor);
            }
        }
        let result = totals(&cursor, plan.dry_run);
        let failures = match expand_expect(&step.expect, &ctx.scope) {
            Ok(gates) => gate(&gates, &result, "", false),
            Err(message) => vec![message],
        };
        let passed = failures.is_empty();
        let line = if passed {
            format!(
                "{} region(s) {}",
                total,
                if plan.dry_run {
                    "checked (dry run)"
                } else {
                    "imported"
                }
            )
        } else {
            failures.join("; ")
        };
        Ok(attempt_with(line, result, passed))
    }

    /// Stops retrying: the job fails with what is still pending and who is near. `resume` tries
    /// them again.
    fn give_up(&self, step: &Step, ctx: &ItemCtx, plan: &ImportPlan, cursor: &mut ImportCursor) -> Attempt {
        cursor.line = line_of(&totals(cursor, plan.dry_run));
        self.keep_cursor(ctx, &step.id, cursor);
        let minutes = plan.give_up.as_secs_f64() / 60.0;
        attempt_with(
            format!(
                "gave up after {} with no progress: {}. Resume once they are clear to try those again.",
                if minutes >= 1.0 {
                    format!("{minutes:.0} min")
                } else {
                    format!("{:.0} s", plan.give_up.as_secs_f64())
                },
                pending_text(cursor)
            ),
            totals(cursor, plan.dry_run),
            false,
        )
    }

    async fn run_export(
        &self,
        step: &Step,
        ctx: &ItemCtx,
        plan: ExportPlan,
        instance: Option<&str>,
        state: Option<&Path>,
    ) -> Result<Attempt, Halt> {
        let endpoint = match self.region_endpoint(&step.id, instance, EXPORT_TOOL).await? {
            Ok(endpoint) => endpoint,
            Err(problem) => return Ok(Attempt::failed(problem)),
        };
        let mut cursor: ExportCursor = self.load_cursor(ctx, &step.id);
        if cursor.prefix.is_none() && cursor.units.is_empty() {
            // The id alone comes round again every few days, and two orchestrators can share one.
            cursor.prefix = Some(format!(
                "{}-{:x}-{}",
                self.id,
                now_millis(),
                NEXT_PREFIX.fetch_add(1, Ordering::Relaxed)
            ));
        }
        let prefix = cursor.prefix.clone().unwrap_or_else(|| self.id.clone());
        cursor.units = plan
            .units
            .iter()
            .map(|unit| {
                cursor
                    .units
                    .iter()
                    .find(|known| known.unit == *unit)
                    .cloned()
                    .unwrap_or_else(|| ExportState {
                        unit: unit.clone(),
                        done: false,
                        name: None,
                        verified: false,
                        removed: false,
                        files: Vec::new(),
                        bytes: 0,
                        counts: Map::new(),
                    })
            })
            .collect();
        // Each call's registry and manifest wait here, beside the run's logs, until all are in: they
        // become one of each at the end, and a restart must not lose the ones already fetched.
        let parts = self.directory.join("export");
        let total = cursor.units.len();
        if !plan.keep_exported
            && !cursor.ours
            && cursor.prefix.is_some()
            && cursor.units.iter().all(|unit| unit.name.is_none() && !unit.done)
        {
            cursor.ours = self.nothing_exported_as(&step.id, &endpoint, &prefix).await?;
        }
        for index in 0..total {
            if cursor.units[index].done {
                continue;
            }
            self.between_regions(&step.id)?;
            let unit = cursor.units[index].unit.clone();
            let [rx, rz] = unit.region;
            let mut arguments = plan.game.clone();
            match unit.chunks {
                Some([x, z, to_x, to_z]) => {
                    arguments.insert("chunks".into(), json!({"x": x, "z": z, "toX": to_x, "toZ": to_z}));
                }
                None => {
                    arguments.insert("regions".into(), json!([[rx, rz]]));
                }
            }
            let folder = format!("{prefix}-{rx}.{rz}");
            arguments.insert("name".into(), json!(folder));
            cursor.units[index].name = Some(folder);
            self.keep_cursor(ctx, &step.id, &cursor);
            self.activity(format!(
                "{}: exporting region {rx}, {rz} ({index} of {total} done)",
                step.id
            ));
            let called = self
                .region_call(&step.id, EXPORT_TOOL, arguments, &endpoint)
                .await?;
            if called.is_error {
                let message = format!("region {rx}, {rz}: {}", strip_banner(&called.text).trim());
                return Ok(attempt_with(
                    message,
                    export_totals(&cursor, &plan.save_to, 0),
                    false,
                ));
            }
            let value = called.value();
            let mut written = Vec::new();
            let mut bytes_total = 0u64;
            let descriptors = files::descriptors(&value);
            // A file the game could not describe is listed without its hash, and is not fetched.
            let listed = value.get("files").and_then(Value::as_array).map_or(0, Vec::len);
            let mut verified = listed > 0 && listed == descriptors.len();
            for descriptor in descriptors {
                let name = descriptor.file_name();
                let bytes = if files::is_local(&descriptor) {
                    std::fs::read(&descriptor.path).map_err(anyhow::Error::from)
                } else {
                    self.router.fetch_file_from(&endpoint, &descriptor).await
                };
                let bytes = match bytes {
                    Ok(bytes) => bytes,
                    Err(error) => {
                        return Ok(attempt_with(
                            format!("fetching {name} from {endpoint}: {error:#}"),
                            export_totals(&cursor, &plan.save_to, 0),
                            false,
                        ));
                    }
                };
                verified &= files::sha256_hex(&bytes) == descriptor.sha256;
                // A part goes to the run's own folder, a place this code chose, so the check that keeps
                // a caller's saveTo out of the state folder does not apply to it.
                let is_part = name == "registry.json" || name == "manifest.json";
                let target = if is_part {
                    parts.join(format!("{rx}.{rz}.{name}"))
                } else if name.ends_with(".mca") {
                    plan.save_to.join("region").join(&name)
                } else {
                    plan.save_to.join(&name)
                };
                let checked = if is_part {
                    Ok(())
                } else {
                    files::check_target(&target, &name, state)
                };
                if let Err(problem) = checked.and_then(|()| {
                    files::write_atomically(&target, &bytes).map_err(|error| error.to_string())
                }) {
                    return Ok(attempt_with(
                        format!("writing {}: {problem}", files::shown(&target)),
                        export_totals(&cursor, &plan.save_to, 0),
                        false,
                    ));
                }
                bytes_total += bytes.len() as u64;
                written.push(files::shown(&target));
            }
            let entry = &mut cursor.units[index];
            entry.done = true;
            entry.verified = verified;
            entry.files = written;
            entry.bytes = bytes_total;
            entry.counts = numbers(value.get("counts").or_else(|| value.get("chunks")));
            cursor.line = line_of(&export_totals(&cursor, &plan.save_to, 0));
            self.keep_cursor(ctx, &step.id, &cursor);
        }
        // One registry and one manifest out of every call's.
        let mut conflicts = 0usize;
        for name in ["registry.json", "manifest.json"] {
            let mut merged: Option<Value> = None;
            let mut ignored = 0usize;
            for unit in &cursor.units {
                let [rx, rz] = unit.unit.region;
                let part = parts.join(format!("{rx}.{rz}.{name}"));
                let Ok(text) = std::fs::read_to_string(&part) else {
                    continue;
                };
                let Ok(value) = serde_json::from_str::<Value>(&text) else {
                    return Ok(attempt_with(
                        format!("{} is not JSON", files::shown(&part)),
                        export_totals(&cursor, &plan.save_to, 0),
                        false,
                    ));
                };
                match &mut merged {
                    None => merged = Some(value),
                    Some(merged) => merge_json(
                        merged,
                        &value,
                        if name == "registry.json" {
                            &mut conflicts
                        } else {
                            &mut ignored
                        },
                    ),
                }
            }
            if let Some(merged) = merged {
                let target = plan.save_to.join(name);
                let bytes = serde_json::to_vec(&merged).unwrap_or_default();
                if let Err(problem) = files::check_target(&target, name, state).and_then(|()| {
                    files::write_atomically(&target, &bytes).map_err(|error| error.to_string())
                }) {
                    return Ok(attempt_with(
                        format!("writing {}: {problem}", files::shown(&target)),
                        export_totals(&cursor, &plan.save_to, conflicts),
                        false,
                    ));
                }
            }
        }
        let mut result = export_totals(&cursor, &plan.save_to, conflicts);
        cursor.line = line_of(&result);
        self.keep_cursor(ctx, &step.id, &cursor);
        let failures = match expand_expect(&step.expect, &ctx.scope) {
            Ok(gates) => gate(&gates, &result, "", false),
            Err(message) => vec![message],
        };
        let passed = failures.is_empty();
        let mut left = String::new();
        if passed && !plan.keep_exported {
            // Only now, with nothing left that can fail the job.
            let why = self.remove_exports(step, ctx, &mut cursor, &endpoint).await?;
            let removed = cursor.units.iter().filter(|unit| unit.removed).count();
            result["serverCopies"] = json!({"removed": removed, "left": total - removed});
            if let Some(why) = why {
                left = format!("; {} copies left on the server: {why}", total - removed);
                result["serverCopies"]["why"] = json!(why);
            }
            cursor.line = line_of(&result);
            self.keep_cursor(ctx, &step.id, &cursor);
        }
        Ok(attempt_with(
            if passed {
                format!(
                    "{total} region(s) exported to {}{left}",
                    files::shown(&plan.save_to)
                )
            } else {
                failures.join("; ")
            },
            result,
            passed,
        ))
    }

    /// Whether the game holds no export under this job's prefix, asked before the job makes any. False
    /// when it cannot say: then nothing is deleted at the end.
    async fn nothing_exported_as(&self, step_id: &str, endpoint: &str, prefix: &str) -> Result<bool, Halt> {
        if self
            .router
            .resolve_endpoint(Some(endpoint), LIST_EXPORTS_TOOL)
            .is_err()
        {
            return Ok(false);
        }
        let mut arguments = Map::new();
        arguments.insert("prefix".into(), json!(prefix));
        match self
            .call_for(step_id, LIST_EXPORTS_TOOL, arguments, Some(endpoint), true, false)
            .await
        {
            Ok(called) if !called.is_error => Ok(called
                .value()
                .get("exports")
                .and_then(Value::as_array)
                .is_some_and(Vec::is_empty)),
            Err(Halt::Cancelled) => Err(Halt::Cancelled),
            _ => Ok(false),
        }
    }

    /// Deletes this job's exports from the game's machine, each one only if it is certain to be the
    /// job's and to be here whole. Returns why any was left. Only a cancel ends the job here.
    async fn remove_exports(
        &self,
        step: &Step,
        ctx: &ItemCtx,
        cursor: &mut ExportCursor,
        endpoint: &str,
    ) -> Result<Option<String>, Halt> {
        if self.router.registry().get(endpoint).is_none() {
            return Ok(Some(format!("{endpoint} went away")));
        }
        if self
            .router
            .resolve_endpoint(Some(endpoint), REMOVE_EXPORT_TOOL)
            .is_err()
        {
            return Ok(Some(format!("its MCMCP has no {REMOVE_EXPORT_TOOL}")));
        }
        if !cursor.ours {
            return Ok(Some("it is not certain that this job made them".into()));
        }
        if let Some(problem) = self.router.would_gate(REMOVE_EXPORT_TOOL, Some(endpoint)) {
            return Ok(Some(problem));
        }
        let started = tokio::time::Instant::now();
        let mut why: Option<String> = None;
        for index in 0..cursor.units.len() {
            if cursor.units[index].removed {
                continue;
            }
            if self.cancelled() {
                return Err(Halt::Cancelled);
            }
            let unit = &cursor.units[index];
            let Some(name) = unit.name.clone().filter(|_| unit.verified && is_here(unit)) else {
                why.get_or_insert_with(|| "not every file could be checked against its SHA-256 here".into());
                continue;
            };
            self.activity(format!("{}: removing {name} from the server", step.id));
            let mut arguments = Map::new();
            arguments.insert("name".into(), json!(name));
            let called = loop {
                let called = match self
                    .call_for(
                        &step.id,
                        REMOVE_EXPORT_TOOL,
                        arguments.clone(),
                        Some(endpoint),
                        false,
                        false,
                    )
                    .await
                {
                    Ok(called) => called,
                    Err(Halt::Cancelled) => return Err(Halt::Cancelled),
                    // Stopped, or gone: the next would be too.
                    Err(Halt::Pause { message, .. } | Halt::Failed { message, .. }) => {
                        return Ok(Some(message));
                    }
                };
                let busy = called
                    .structured
                    .as_ref()
                    .and_then(|structured| structured.get("busy"));
                let Some(busy) = busy.filter(|_| called.is_error) else {
                    break called;
                };
                if started.elapsed() >= REMOVE_PATIENCE {
                    return Ok(Some("the server stayed busy".into()));
                }
                let wait = busy
                    .get("retryAfterMs")
                    .and_then(Value::as_u64)
                    .unwrap_or(5000)
                    .clamp(1000, 30_000);
                self.sleep(Duration::from_millis(wait)).await?;
            };
            // Not there: removed by a call whose answer was lost, or by a person.
            let gone = called
                .structured
                .as_ref()
                .is_some_and(|structured| structured.get("notFound") == Some(&json!(true)));
            if called.is_error && !gone {
                let said = record::first_chars(strip_banner(&called.text).trim(), 200);
                why.get_or_insert(said);
                continue;
            }
            cursor.units[index].removed = true;
            self.keep_cursor(ctx, &step.id, cursor);
        }
        Ok(why)
    }
}

/// Whether every file fetched for a unit is still where it was written, at the size it had.
fn is_here(unit: &ExportState) -> bool {
    let sizes: Option<u64> = unit
        .files
        .iter()
        .map(|file| {
            std::fs::metadata(file)
                .ok()
                .filter(std::fs::Metadata::is_file)
                .map(|meta| meta.len())
        })
        .sum();
    !unit.files.is_empty() && sizes == Some(unit.bytes)
}

// ----------------------------------------------------------------------
// The tool
// ----------------------------------------------------------------------

/// Whether a run is a region job: a pipeline whose steps include a `regions` step.
fn is_region_job(run: &record::Run) -> bool {
    run.spec
        .get("steps")
        .and_then(Value::as_array)
        .is_some_and(|steps| steps.iter().any(|step| step.get("regions").is_some()))
}

impl Pipelines {
    /// `mcmcp_regions`. import and export check everything they can and submit a one-step pipeline;
    /// the rest read and steer it. Every refusal is a tool error naming what to do instead.
    pub async fn regions_tool(self: Arc<Self>, arguments: &Map<String, Value>, submitted_by: &str) -> Value {
        let op = arguments.get("op").and_then(Value::as_str).unwrap_or("list");
        let id = arguments
            .get("id")
            .and_then(Value::as_str)
            .map(str::trim)
            .unwrap_or("");
        let result = match op {
            "import" | "export" => return self.submit_regions(op, arguments, submitted_by).await,
            "status" => self.region_status(id, arguments).await,
            "list" => Ok(self.region_list()),
            "cancel" | "resume" => {
                // A cancel is seen between two regions: the import in flight finishes and is
                // counted, and no region starts after it.
                if let Err(problem) = self.region_job(id) {
                    return error_result(&problem);
                }
                let mut forwarded = Map::new();
                forwarded.insert("op".into(), json!(op));
                forwarded.insert("id".into(), json!(id));
                let answer = Arc::clone(&self).tool(&forwarded, submitted_by).await;
                if answer.get("isError").is_some() {
                    return answer;
                }
                self.region_status(id, &Map::new()).await
            }
            other => Err(format!(
                "'op' is import, export, status, list, cancel or resume, not '{other}'."
            )),
        };
        match result {
            Ok(value) => structured(value),
            Err(message) => error_result(&message),
        }
    }

    fn region_job(&self, id: &str) -> Result<record::Run, String> {
        if id.is_empty() {
            return Err(
                "Give 'id': the job's id, as import or export returned it. op 'list' lists them.".into(),
            );
        }
        match self.get(id) {
            Some(run) if is_region_job(&run) => Ok(run),
            Some(_) => Err(format!(
                "{id} is a pipeline, not a region job: use mcmcp_pipeline for it."
            )),
            None => Err(format!("There is no region job '{id}'. op 'list' lists them.")),
        }
    }

    async fn submit_regions(
        self: Arc<Self>,
        op: &str,
        arguments: &Map<String, Value>,
        submitted_by: &str,
    ) -> Value {
        let Some(router) = self.router() else {
            return error_result("The orchestrator is not ready to run region jobs yet.");
        };
        let tool = if op == "import" { IMPORT_TOOL } else { EXPORT_TOOL };
        let instance = arguments.get("instance").and_then(Value::as_str);
        let endpoint = match router.resolve_endpoint(instance, tool) {
            Ok(endpoint) => endpoint,
            Err(problem) => return error_result(&format!("Nothing was started. {problem}")),
        };
        let mut args: Map<String, Value> = arguments
            .iter()
            .filter(|(key, _)| !matches!(key.as_str(), "instance" | "id" | "wait"))
            .map(|(key, value)| (key.clone(), value.clone()))
            .collect();
        args.insert("op".into(), json!(op));
        let state = crate::paths::state_directory().ok();
        let planned = if op == "import" {
            ImportPlan::parse(&args, state.as_deref()).map(|plan| {
                let from = plan
                    .regions
                    .first()
                    .and_then(|file| file.path.parent())
                    .map(files::shown)
                    .unwrap_or_default();
                (
                    plan.to_args(),
                    plan.describe(),
                    format!(
                        "{} {} region file(s) from {from}",
                        if plan.dry_run { "dry run:" } else { "import" },
                        plan.regions.len()
                    ),
                )
            })
        } else {
            ExportPlan::parse(&args, state.as_deref()).map(|plan| {
                (
                    plan.to_args(),
                    plan.describe(),
                    format!(
                        "export {} region(s) to {}",
                        plan.units.len(),
                        files::shown(&plan.save_to)
                    ),
                )
            })
        };
        let (step_args, plan, label) = match planned {
            Ok(planned) => planned,
            Err(problem) => return error_result(&format!("Nothing was started. {problem}")),
        };
        let spec = json!({
            "label": record::first_chars(&label, 120),
            "instance": endpoint,
            "steps": [{"id": op, "regions": step_args}],
        });
        let mut submit = Map::new();
        submit.insert("op".into(), json!("submit"));
        submit.insert("spec".into(), spec);
        let answer = Arc::clone(&self).tool(&submit, submitted_by).await;
        if answer.get("isError").is_some() {
            return answer;
        }
        let run = &answer["structuredContent"];
        let id = run["id"].as_str().unwrap_or("").to_string();
        let mut reply = json!({
            "id": id,
            "state": run["state"],
            "instance": endpoint,
            "plan": plan,
            "note": format!(
                "Runs in the background and wakes you when it ends. mcmcp_regions {{op: \"status\", id: \"{id}\", \
                 wait: 120}} waits for it; from a shell, `mcmcp-orchestrator pipeline wait {id}`."
            ),
        });
        if let Some(position) = run.get("queuePosition") {
            reply["queuePosition"] = position.clone();
        }
        reply["summary"] = json!(format!(
            "{op} job {id} {}: {}",
            run["state"].as_str().unwrap_or("queued"),
            serde_json::to_string(&reply["plan"]).unwrap_or_default()
        ));
        structured(reply)
    }

    async fn region_status(&self, id: &str, arguments: &Map<String, Value>) -> Result<Value, String> {
        let run = self.region_job(id)?;
        let wait = arguments
            .get("wait")
            .and_then(Value::as_u64)
            .unwrap_or(0)
            .min(super::runner::MAX_WAIT_SECONDS);
        let run = if wait > 0 && !run.state.is_stopped() {
            self.wait_until_stopped(id, Duration::from_secs(wait))
                .await
                .unwrap_or(run)
        } else {
            run
        };
        let now = now_millis();
        let first = run.summary(now).lines().next().unwrap_or("").to_string();
        let mut text = vec![first.clone()];
        let mut answer = json!({"id": run.id, "state": run.state.name(), "line": first});
        let record = run
            .items
            .iter()
            .flat_map(|item| item.steps.iter())
            .find(|step| !step.cursor.is_null());
        if let Some(totals) = record
            .and_then(|record| record.totals_line())
            .and_then(|line| serde_json::from_str::<Value>(line).ok())
        {
            answer["totals"] = totals;
        }
        if let Some(stop) = &run.stop
            && run.state != State::Done
        {
            text.push(format!(
                "  {}: {}",
                stop.kind,
                record::first_chars(&stop.message, 600)
            ));
            answer["stop"] = json!({"kind": stop.kind, "message": stop.message});
        }
        if let Some(activity) = &run.activity
            && !run.state.is_stopped()
        {
            text.push(format!("  now: {activity}"));
            answer["activity"] = json!(activity);
        }
        if let Some(position) = self.queue_position(id) {
            answer["queuePosition"] = json!(position);
        }
        if matches!(run.state, State::Failed | State::Paused | State::Interrupted) {
            text.push(format!(
                "  resume: mcmcp_regions {{op: \"resume\", id: \"{}\"}} carries on from the first region not done",
                run.id
            ));
        }
        answer["summary"] = json!(text.join("\n"));
        Ok(answer)
    }

    fn region_list(&self) -> Value {
        let now = now_millis();
        let jobs: Vec<Value> = self
            .all()
            .into_iter()
            .filter(|run| is_region_job(run) && !run.archived)
            .take(20)
            .map(|run| {
                json!({
                    "id": run.id,
                    "state": run.state.name(),
                    "line": run.summary(now).lines().next().unwrap_or("").to_string(),
                })
            })
            .collect();
        let summary = if jobs.is_empty() {
            "No region jobs.".to_string()
        } else {
            jobs.iter()
                .filter_map(|job| job["line"].as_str())
                .collect::<Vec<_>>()
                .join("\n")
        };
        json!({"jobs": jobs, "summary": summary})
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn temp(name: &str) -> PathBuf {
        let folder = std::env::temp_dir().join(format!("mcmcp-regions-{}-{name}", std::process::id()));
        let _ = std::fs::remove_dir_all(&folder);
        std::fs::create_dir_all(&folder).unwrap();
        folder
    }

    #[test]
    fn a_region_files_name_gives_its_region_and_nothing_else_is_one() {
        assert_eq!(region_of("r.-21.-34.mca"), Some((-21, -34)));
        assert_eq!(region_of("r.0.5.mca"), Some((0, 5)));
        for not in [
            "r.1.mca",
            "r.a.1.mca",
            "r.1.2.mcr",
            "x.1.2.mca",
            "r.1.2.3.mca",
            "r.+1.2.mca",
            "r.-.2.mca",
        ] {
            assert_eq!(region_of(not), None, "{not}");
        }
    }

    #[test]
    fn a_glob_matches_with_stars_and_question_marks() {
        assert!(glob_matches("r.*.mca", "r.-21.-34.mca"));
        assert!(glob_matches("r.-2?.*.mca", "r.-21.-34.mca"));
        assert!(!glob_matches("r.-1?.*.mca", "r.-21.-34.mca"));
        assert!(glob_matches("*", "anything"));
        assert!(!glob_matches("r.*.mca", "r.1.2.mca.bak"));
        assert!(glob_matches("*a*b*c", "xxaxxbxxc"));
        assert!(!glob_matches("*a*b*c", "xxaxxcxxb"));
    }

    #[test]
    fn a_folder_and_a_glob_pick_only_region_files_sorted_by_region_as_numbers() {
        let folder = temp("select");
        for name in [
            "r.-2.0.mca",
            "r.-10.0.mca",
            "r.-2.-1.mca",
            "r.3.1.mca",
            "level.dat",
            "r.1.1.mca.bak",
            "notes.txt",
        ] {
            std::fs::write(folder.join(name), b"x").unwrap();
        }
        let picked: Vec<(i32, i32)> = select_dir(&folder, "*")
            .unwrap()
            .iter()
            .map(|file| file.region)
            .collect();
        assert_eq!(picked, vec![(-10, 0), (-2, -1), (-2, 0), (3, 1)]);
        let negative: Vec<(i32, i32)> = select_dir(&folder, "r.-*.mca")
            .unwrap()
            .iter()
            .map(|file| file.region)
            .collect();
        assert_eq!(negative, vec![(-10, 0), (-2, -1), (-2, 0)]);
        let _ = std::fs::remove_dir_all(&folder);
    }

    #[test]
    fn an_import_finds_its_registry_beside_the_files_or_one_folder_up_and_refuses_relative_paths() {
        let world = temp("registry");
        let region = world.join("region");
        std::fs::create_dir_all(&region).unwrap();
        std::fs::write(region.join("r.0.0.mca"), b"region").unwrap();
        std::fs::write(region.join("r.1.0.mca"), b"").unwrap();
        let args = |value: Value| value.as_object().unwrap().clone();
        let dir = files::shown(&region);
        let missing = ImportPlan::parse(&args(json!({"op": "import", "dir": dir})), None).unwrap_err();
        assert!(missing.contains("No registry"), "{missing}");
        std::fs::write(world.join("level.dat"), b"nbt").unwrap();
        let plan = ImportPlan::parse(&args(json!({"op": "import", "dir": dir})), None).unwrap();
        assert_eq!(plan.registry, world.join("level.dat"));
        assert_eq!(plan.regions.len(), 1, "the empty file is left out");
        assert_eq!(plan.empty, vec!["r.1.0.mca".to_string()]);
        assert!(plan.dry_run, "a dry run unless asked otherwise");
        std::fs::write(region.join("blocks.json"), b"{}").unwrap();
        std::fs::write(region.join("biomes.json"), b"{}").unwrap();
        let plan = ImportPlan::parse(&args(json!({"op": "import", "dir": dir})), None).unwrap();
        assert_eq!(plan.registry, region.join("blocks.json"));
        assert_eq!(plan.registry_extra, vec![region.join("biomes.json")]);
        // What is stored runs the same files again on resume.
        let again = ImportPlan::parse(plan.to_args().as_object().unwrap(), None).unwrap();
        assert_eq!(again.regions, plan.regions);
        assert_eq!(again.registry_extra, plan.registry_extra);
        let relative = ImportPlan::parse(
            &args(json!({"op": "import", "files": ["region/r.0.0.mca"]})),
            None,
        )
        .unwrap_err();
        assert!(relative.contains("absolute"), "{relative}");
        let relative_dir =
            ImportPlan::parse(&args(json!({"op": "import", "dir": "region"})), None).unwrap_err();
        assert!(relative_dir.contains("absolute"), "{relative_dir}");
        let not_region = ImportPlan::parse(
            &args(json!({"op": "import", "files": [files::shown(&world.join("level.dat"))]})),
            None,
        )
        .unwrap_err();
        assert!(not_region.contains("not a region file"), "{not_region}");
        let _ = std::fs::remove_dir_all(&world);
    }

    fn region() -> RegionState {
        RegionState::new(&RegionFile {
            path: PathBuf::from("/maps/r.0.0.mca"),
            region: (0, 0),
            bytes: 9,
        })
    }

    #[test]
    fn a_region_retried_for_pending_chunks_is_not_counted_twice() {
        let mut region = region();
        fold_apply(
            &mut region,
            &json!({"chunks": {"selected": 1024, "replaced": 900, "created": 0, "unchanged": 0, "pending": 124,
                               "failed": 0, "keptNonNatural": 0},
                    "pendingChunks": [{"chunk": [3, 4], "near": ["Bob"]}],
                    "tileEntities": {"removed": 5, "added": 7}, "verify": {"checked": 900, "mismatched": 0},
                    "backup": {"id": "b1", "chunks": 900, "bytes": 1000}, "ms": 10}),
        );
        assert_eq!(region.count("pending"), 124);
        assert_eq!(region.pending_chunks.len(), 1);
        // The second call writes the 124 and reports the 900 done before as unchanged.
        fold_apply(
            &mut region,
            &json!({"chunks": {"selected": 1024, "replaced": 124, "created": 0, "unchanged": 900, "pending": 0,
                               "failed": 0, "keptNonNatural": 0},
                    "tileEntities": {"removed": 1, "added": 1}, "verify": {"checked": 124, "mismatched": 0},
                    "backup": {"id": "b1", "chunks": 124, "bytes": 100}, "ms": 5}),
        );
        assert_eq!(region.count("replaced"), 1024);
        assert_eq!(
            region.count("unchanged"),
            0,
            "chunks written in round one are not unchanged"
        );
        assert_eq!(region.count("pending"), 0);
        assert_eq!(region.count("selected"), 1024);
        assert!(region.pending_chunks.is_empty());
        assert_eq!(region.tile_entities["removed"], 6);
        assert_eq!(region.backup["chunks"], 1024);
        assert_eq!(region.rounds, 2);
        // Truly unchanged chunks from the first call stay counted once.
        let mut other = self::region();
        fold_apply(
            &mut other,
            &json!({"chunks": {"replaced": 10, "unchanged": 30, "pending": 2}}),
        );
        fold_apply(
            &mut other,
            &json!({"chunks": {"replaced": 2, "unchanged": 40, "pending": 0}}),
        );
        assert_eq!((other.count("replaced"), other.count("unchanged")), (12, 30));
    }

    #[test]
    fn the_totals_are_the_sum_over_regions_with_one_backup_id_and_a_short_pending_list() {
        let mut cursor = ImportCursor::default();
        for n in 0..3 {
            let mut region = region();
            region.file = format!("/maps/r.{n}.0.mca");
            fold_apply(
                &mut region,
                &json!({"chunks": {"replaced": 100, "pending": if n == 2 { 7 } else { 0 }},
                        "pendingChunks": (0..7).map(|z| json!({"chunk": [64, z], "near": ["Ann"]})).collect::<Vec<_>>(),
                        "verify": {"checked": 100, "mismatched": n}}),
            );
            region.state = if n == 2 {
                RegionStatus::Pending
            } else {
                RegionStatus::Done
            };
            cursor.regions.push(region);
        }
        cursor.backup_id = Some("bk-7".into());
        let totals = totals(&cursor, false);
        assert_eq!(totals["regions"], json!({"done": 2, "total": 3, "pending": 1}));
        assert_eq!(totals["chunks"]["replaced"], 300);
        assert_eq!(totals["verify"]["mismatched"], 3);
        assert_eq!(totals["backup"]["id"], "bk-7");
        assert_eq!(totals["pendingChunks"].as_array().unwrap().len(), PENDING_SHOWN);
        assert_eq!(totals["pendingMore"], 2);
        let line = line_of(&totals);
        assert!(!line.contains('\n') && line.len() < 600, "{line}");
        assert!(
            pending_text(&cursor).starts_with("7 chunk(s) still pending in 1 region(s): [64,0] near Ann")
        );
    }

    #[test]
    fn a_resumed_import_keeps_what_was_done_and_sends_the_rest_again() {
        let folder = temp("reconcile");
        let mut files_here = Vec::new();
        for x in 0..3 {
            let path = folder.join(format!("r.{x}.0.mca"));
            std::fs::write(&path, b"x").unwrap();
            files_here.push(files::shown(&path));
        }
        std::fs::write(folder.join("registry.json"), b"{}").unwrap();
        let plan = ImportPlan::parse(
            json!({"op": "import", "files": files_here}).as_object().unwrap(),
            None,
        )
        .unwrap();
        let mut cursor = ImportCursor::default();
        cursor.reconcile(&plan);
        cursor.regions[0].state = RegionStatus::Done;
        cursor.regions[1].state = RegionStatus::Uploaded;
        cursor.regions[2].state = RegionStatus::Failed;
        cursor.reconcile(&plan);
        let states: Vec<RegionStatus> = cursor.regions.iter().map(|region| region.state).collect();
        assert_eq!(
            states,
            vec![RegionStatus::Done, RegionStatus::Waiting, RegionStatus::Waiting]
        );
        let _ = std::fs::remove_dir_all(&folder);
    }

    #[test]
    fn an_export_box_is_cut_at_region_edges_including_negative_ones() {
        let folder = temp("export-plan");
        let args = json!({"op": "export", "chunks": {"x": -40, "z": 0, "toX": 5, "toZ": 10},
                          "saveTo": files::shown(&folder)});
        let plan = ExportPlan::parse(args.as_object().unwrap(), None).unwrap();
        let regions: Vec<[i32; 2]> = plan.units.iter().map(|unit| unit.region).collect();
        assert_eq!(regions, vec![[-2, 0], [-1, 0], [0, 0]]);
        assert_eq!(plan.units[0].chunks, Some([-40, 0, -33, 10]));
        assert_eq!(plan.units[1].chunks, Some([-32, 0, -1, 10]));
        assert_eq!(plan.units[2].chunks, Some([0, 0, 5, 10]));
        let again = ExportPlan::parse(plan.to_args().as_object().unwrap(), None).unwrap();
        assert_eq!(again.units, plan.units);
        let relative = json!({"op": "export", "regions": [[0, 0]], "saveTo": "out"});
        assert!(
            ExportPlan::parse(relative.as_object().unwrap(), None)
                .unwrap_err()
                .contains("absolute")
        );
        let _ = std::fs::remove_dir_all(&folder);
    }

    #[test]
    fn exports_registries_and_manifests_merge_into_one_and_a_registry_disagreement_is_counted() {
        let mut registry = json!({"blocks": {"minecraft:stone": 1}, "mods": ["minecraft"]});
        let mut conflicts = 0;
        merge_json(
            &mut registry,
            &json!({"blocks": {"minecraft:stone": 1, "mod:x": 4000}, "mods": ["minecraft", "mod"]}),
            &mut conflicts,
        );
        assert_eq!(
            registry,
            json!({"blocks": {"minecraft:stone": 1, "mod:x": 4000}, "mods": ["minecraft", "mod"]})
        );
        assert_eq!(conflicts, 0);
        merge_json(&mut registry, &json!({"blocks": {"mod:x": 4001}}), &mut conflicts);
        assert_eq!(conflicts, 1);
        assert_eq!(registry["blocks"]["mod:x"], 4000, "the first value stays");
    }
}
