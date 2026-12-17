//! Files a game wrote, brought to this machine (#240).
//!
//! A tool that saves a picture or a dump returns the file's path, and that path is on the game's
//! machine. Through the companion it is on the server, which is usually somewhere else entirely, so an
//! agent asked for `inline: false` to keep a plan view out of its context got a path it could not
//! open. Every such result now describes the file the same way beside its `path` (or `file`): `bytes`
//! and `sha256`. A call that passes `saveTo` has the orchestrator fetch the bytes through the game's
//! `game_fetch_file` in pieces small enough for any link frame, check the hash, and write the copy
//! here. A call that does not, and whose file is not on this machine, is told so in its result.
//!
//! This file holds the parts that need no game: finding the descriptors, deciding where a copy goes,
//! and writing it so a reader never sees half a file.

use serde_json::Value;
use sha2::{Digest, Sha256};
use std::path::{Path, PathBuf};

/// The game tool that reads a file back in pieces.
pub const FETCH_TOOL: &str = "game_fetch_file";

/// The argument the orchestrator takes off a call and carries out itself.
pub const SAVE_TO_ARGUMENT: &str = "saveTo";

/// Bytes asked for per piece: the game's own limit, and a third of a link frame once in base64.
pub const PIECE_BYTES: u64 = 1024 * 1024;

/// Largest file fetched, so a mistaken saveTo on a huge dump does not move it piece by piece for
/// minutes through a player's game connection.
pub const MAX_FETCH_BYTES: u64 = 256 * 1024 * 1024;

/// The game tool that takes a file in pieces (#260): the mirror of [`FETCH_TOOL`].
pub const PUT_TOOL: &str = "game_put_file";

/// Largest file sent to a game. A region file is a few MB and never near this; the cap is for a
/// path given by mistake (a world backup, a disk image).
pub const MAX_PUT_BYTES: u64 = 512 * 1024 * 1024;

/// One file a result describes.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Descriptor {
    /// The path on the game's machine.
    pub path: String,
    pub bytes: u64,
    pub sha256: String,
}

impl Descriptor {
    /// The file's own name, from a path written with either separator.
    pub fn file_name(&self) -> String {
        file_name(&self.path)
    }
}

/// The last part of a path written with `/` or `\`, whichever machine wrote it.
pub fn file_name(path: &str) -> String {
    path.rsplit(['/', '\\'])
        .find(|part| !part.is_empty())
        .unwrap_or("file")
        .to_string()
}

/// The files a structured result describes: every object, to a few levels down, that has a `path` or
/// `file` string beside a `bytes` number and a `sha256` string.
pub fn descriptors(structured: &Value) -> Vec<Descriptor> {
    let mut found = Vec::new();
    collect(structured, 0, &mut found);
    found.dedup();
    found
}

fn collect(value: &Value, depth: usize, found: &mut Vec<Descriptor>) {
    if depth > 3 {
        return;
    }
    match value {
        Value::Object(map) => {
            let path = map
                .get("path")
                .or_else(|| map.get("file"))
                .and_then(Value::as_str);
            let bytes = map.get("bytes").and_then(Value::as_u64);
            let sha256 = map.get("sha256").and_then(Value::as_str);
            if let (Some(path), Some(bytes), Some(sha256)) = (path, bytes, sha256) {
                found.push(Descriptor {
                    path: path.to_string(),
                    bytes,
                    sha256: sha256.to_ascii_lowercase(),
                });
            }
            for item in map.values() {
                if item.is_object() || item.is_array() {
                    collect(item, depth + 1, found);
                }
            }
        }
        Value::Array(items) => {
            for item in items {
                collect(item, depth + 1, found);
            }
        }
        _ => {}
    }
}

/// Whether the file a descriptor names is on this machine: there, the same size, the same hash.
pub fn is_local(descriptor: &Descriptor) -> bool {
    let path = Path::new(&descriptor.path);
    match std::fs::metadata(path) {
        Ok(meta) if meta.is_file() && meta.len() == descriptor.bytes => std::fs::read(path)
            .map(|bytes| sha256_hex(&bytes) == descriptor.sha256)
            .unwrap_or(false),
        _ => false,
    }
}

/// Lowercase hex SHA-256, as the game writes it.
pub fn sha256_hex(bytes: &[u8]) -> String {
    Sha256::digest(bytes)
        .iter()
        .map(|byte| format!("{byte:02x}"))
        .collect()
}

/// Where a copy goes. `save_to` must be absolute: the orchestrator's working directory is not the
/// agent's. A directory (one that exists, or one written with a trailing separator), or any target
/// when the result names several files, keeps each file's own name.
pub fn save_target(save_to: &str, file_name: &str, several: bool) -> Result<PathBuf, String> {
    let trimmed = save_to.trim();
    if trimmed.is_empty() {
        return Err("saveTo is empty".to_string());
    }
    let target = PathBuf::from(trimmed);
    if !target.is_absolute() {
        return Err(format!(
            "saveTo must be an absolute path, such as E:/repo/shots/ or /home/me/repo/plan.png: the \
             orchestrator does not share your working directory. '{trimmed}' is relative."
        ));
    }
    let directory = several || trimmed.ends_with(['/', '\\']) || target.is_dir();
    Ok(if directory { target.join(file_name) } else { target })
}

/// Whether a copy may be written at `target`. The tools that take `saveTo` are read-only, and a
/// client approves those without asking, so a copy never replaces a different kind of file (a source
/// file, a config) and never goes into the orchestrator's own state (approvals, trusted roots). An
/// earlier copy of the same kind of file may be replaced: saving a survey picture again is the point.
pub fn check_target(target: &Path, file_name: &str, state_directory: Option<&Path>) -> Result<(), String> {
    if let Some(state) = state_directory
        && lexically_inside(target, state)
    {
        return Err(format!(
            "{} is inside the orchestrator's own state folder; save it somewhere else",
            shown(target)
        ));
    }
    if target.is_dir() {
        return Err(format!("{} is a folder", shown(target)));
    }
    if target.exists() {
        let extension = |name: &str| {
            Path::new(name)
                .extension()
                .map(|extension| extension.to_string_lossy().to_ascii_lowercase())
        };
        let existing = target.file_name().and_then(|name| name.to_str()).unwrap_or("");
        if extension(existing) != extension(file_name) {
            return Err(format!(
                "{} exists and is not a .{} file, so it is not replaced",
                shown(target),
                extension(file_name).unwrap_or_default()
            ));
        }
    }
    Ok(())
}

/// Whether `path` is `folder` or below it, compared on text without following links.
fn lexically_inside(path: &Path, folder: &Path) -> bool {
    let normal = |path: &Path| {
        let text = shown(path).trim_end_matches('/').to_string();
        if cfg!(windows) {
            text.to_ascii_lowercase()
        } else {
            text
        }
    };
    let (path, folder) = (normal(path), normal(folder));
    path == folder || path.starts_with(&format!("{folder}/"))
}

/// Writes `bytes` to `target`, making its folder, through a temporary file renamed into place, so
/// nothing ever reads half a copy.
pub fn write_atomically(target: &Path, bytes: &[u8]) -> std::io::Result<()> {
    if let Some(parent) = target.parent()
        && !parent.as_os_str().is_empty()
    {
        std::fs::create_dir_all(parent)?;
    }
    let mut temporary = target.as_os_str().to_owned();
    temporary.push(".mcmcp-part");
    let temporary = PathBuf::from(temporary);
    std::fs::write(&temporary, bytes)?;
    if let Err(error) = std::fs::rename(&temporary, target) {
        // Windows will not rename over an existing file on every file system; replace it.
        if target.exists() {
            std::fs::remove_file(target)?;
            std::fs::rename(&temporary, target)?;
        } else {
            let _ = std::fs::remove_file(&temporary);
            return Err(error);
        }
    }
    Ok(())
}

/// A path for showing and for JSON, with forward slashes on every platform.
pub fn shown(path: &Path) -> String {
    path.display().to_string().replace('\\', "/")
}

/// Whether a tool result is data that saveTo may write out as JSON: text content only, and no file
/// named at its top (`path`, `file`, `files`). A screenshot (an image block, a `path`) is not: writing
/// it as JSON would put text in a `.png` and drop the picture from the reply.
pub fn is_data_result(result: &Value) -> bool {
    let only_text = result
        .get("content")
        .and_then(Value::as_array)
        .is_none_or(|blocks| {
            blocks
                .iter()
                .all(|block| block.get("type").and_then(Value::as_str) == Some("text"))
        });
    let names_a_file = result
        .get("structuredContent")
        .and_then(Value::as_object)
        .is_some_and(|map| {
            ["path", "file", "files", "paths"]
                .iter()
                .any(|key| map.contains_key(*key))
        });
    only_text && !names_a_file && result.get("structuredContent").is_some()
}

/// What a model is handed in place of a result saveTo wrote to a file (#246): the file, and the
/// result's own top-level scalars (counts, flags), with each list or object said by its size.
pub fn result_digest(structured: &Value, path: &str, bytes: u64, sha256: &str) -> Value {
    let mut digest = serde_json::Map::new();
    let mut sizes = serde_json::Map::new();
    if let Some(map) = structured.as_object() {
        for (key, value) in map {
            match value {
                Value::Array(items) => {
                    sizes.insert(key.clone(), Value::from(items.len()));
                }
                Value::Object(entries) => {
                    sizes.insert(key.clone(), Value::from(entries.len()));
                }
                // Long text is data too; a short one (a note, an id) stays.
                Value::String(text) if text.chars().count() > 200 => {
                    sizes.insert(key.clone(), Value::from(text.chars().count()));
                }
                scalar => {
                    digest.insert(key.clone(), scalar.clone());
                }
            }
        }
    }
    digest.insert(
        "savedTo".into(),
        serde_json::json!({"path": path, "bytes": bytes, "sha256": sha256}),
    );
    if !sizes.is_empty() {
        digest.insert("sizes".into(), Value::Object(sizes));
    }
    Value::Object(digest)
}

/// Whether a name is one a game inbox takes for a group or a file: `[A-Za-z0-9._-]{1,80}`, so it
/// can never climb out of the inbox folder or name something else on the game's disk.
pub fn valid_inbox_name(name: &str) -> bool {
    !name.is_empty()
        && name.len() <= 80
        && name != "."
        && name != ".."
        && name
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '_' | '-'))
}

/// The arguments of one `game_put_file` piece: the bytes from `offset`, at most [`PIECE_BYTES`] of
/// them, in base64, and the whole file's SHA-256 on the piece that completes it (the game checks the
/// file against it before keeping it). Returns the arguments and how many bytes the piece carries.
///
/// A piece is 1 MiB, which base64 makes about 1.4 MB: well under the link's 4 MiB frame
/// (`link::framing::MAX_FRAME_BYTES`), with room for the JSON around it, as a fetched piece is.
pub fn put_piece(group: &str, name: &str, bytes: &[u8], offset: usize, sha256: &str) -> (Value, usize) {
    use base64::Engine;
    let offset = offset.min(bytes.len());
    let end = (offset + PIECE_BYTES as usize).min(bytes.len());
    let mut arguments = serde_json::json!({
        "group": group,
        "name": name,
        "offset": offset,
        "total": bytes.len(),
        "data": base64::engine::general_purpose::STANDARD.encode(&bytes[offset..end]),
    });
    if end == bytes.len() {
        arguments["sha256"] = Value::from(sha256);
    }
    (arguments, end - offset)
}

/// A local file the caller asked to send to a game: an absolute path to an existing file, outside
/// the orchestrator's own state (approvals, trusted roots), and no larger than [`MAX_PUT_BYTES`].
///
/// Uploads only ever start from the calling agent's own arguments, never from a path a game names:
/// a game asking for a file on this machine must not be able to read one.
pub fn upload_source(path: &str, state_directory: Option<&Path>) -> Result<PathBuf, String> {
    let trimmed = path.trim();
    let source = PathBuf::from(trimmed);
    if trimmed.is_empty() || !source.is_absolute() {
        return Err(format!(
            "'{trimmed}' is not an absolute path. Give files as absolute paths on this machine, such as \
             E:/maps/west/region/r.-21.-34.mca: the orchestrator does not share your working directory."
        ));
    }
    if let Some(state) = state_directory
        && lexically_inside(&source, state)
    {
        return Err(format!(
            "{} is inside the orchestrator's own state folder, which is never sent anywhere",
            shown(&source)
        ));
    }
    match std::fs::metadata(&source) {
        Ok(meta) if meta.is_file() => {
            if meta.len() > MAX_PUT_BYTES {
                return Err(format!(
                    "{} is {} bytes, over the {MAX_PUT_BYTES} bytes the orchestrator sends",
                    shown(&source),
                    meta.len()
                ));
            }
            Ok(source)
        }
        Ok(_) => Err(format!("{} is not a file", shown(&source))),
        Err(error) => Err(format!("{}: {error}", shown(&source))),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn a_file_goes_in_pieces_of_a_mebibyte_and_only_the_last_carries_the_hash() {
        use base64::Engine;
        let bytes: Vec<u8> = (0..(PIECE_BYTES as usize * 2 + 300))
            .map(|n| (n % 251) as u8)
            .collect();
        let sha = sha256_hex(&bytes);
        let mut offset = 0;
        let mut pieces = Vec::new();
        while offset < bytes.len() {
            let (arguments, length) = put_piece("regions-p1", "r.-1.2.mca", &bytes, offset, &sha);
            pieces.push(arguments);
            offset += length;
        }
        assert_eq!(pieces.len(), 3);
        let offsets: Vec<u64> = pieces
            .iter()
            .map(|piece| piece["offset"].as_u64().unwrap())
            .collect();
        assert_eq!(offsets, vec![0, PIECE_BYTES, 2 * PIECE_BYTES]);
        assert!(pieces[..2].iter().all(|piece| piece.get("sha256").is_none()));
        assert_eq!(pieces[2]["sha256"], sha);
        assert!(pieces.iter().all(|piece| piece["total"] == bytes.len()));
        let joined: Vec<u8> = pieces
            .iter()
            .flat_map(|piece| {
                base64::engine::general_purpose::STANDARD
                    .decode(piece["data"].as_str().unwrap())
                    .unwrap()
            })
            .collect();
        assert_eq!(joined, bytes);
        // Under one link frame once in JSON.
        assert!(pieces[0].to_string().len() < crate::link::framing::MAX_FRAME_BYTES / 2);
        // An empty file is one piece that completes it at once.
        let (empty, length) = put_piece("g", "e.json", &[], 0, &sha256_hex(&[]));
        assert_eq!((length, empty["total"].as_u64()), (0, Some(0)));
        assert!(empty.get("sha256").is_some());
    }

    #[test]
    fn an_upload_takes_only_an_absolute_path_to_a_file_outside_the_orchestrators_state() {
        assert!(
            upload_source("maps/r.0.0.mca", None)
                .unwrap_err()
                .contains("absolute")
        );
        let folder = std::env::temp_dir().join(format!("mcmcp-upload-source-{}", std::process::id()));
        let file = folder.join("r.0.0.mca");
        write_atomically(&file, b"region").unwrap();
        assert_eq!(
            upload_source(&shown(&file), None).unwrap(),
            PathBuf::from(shown(&file))
        );
        assert!(
            upload_source(&shown(&folder), None)
                .unwrap_err()
                .contains("not a file")
        );
        assert!(upload_source(&shown(&folder.join("missing.mca")), None).is_err());
        assert!(
            upload_source(&shown(&file), Some(&folder))
                .unwrap_err()
                .contains("state folder")
        );
        let _ = std::fs::remove_dir_all(&folder);
    }

    #[test]
    fn an_inbox_name_cannot_climb_out_of_the_inbox() {
        assert!(valid_inbox_name("r.-21.-34.mca"));
        assert!(valid_inbox_name("regions-p1a2b"));
        for bad in ["", "..", ".", "a/b", "a\\b", "C:", &"x".repeat(81)] {
            assert!(!valid_inbox_name(bad), "{bad}");
        }
    }

    #[test]
    fn a_picture_or_a_named_file_is_not_data_to_write_out_as_json() {
        let data = json!({"content": [{"type": "text", "text": "{}"}], "structuredContent": {"count": 1}});
        assert!(is_data_result(&data));
        let screenshot = json!({"content": [{"type": "text", "text": "shot"}, {"type": "image", "data": "..", "mimeType": "image/png"}],
            "structuredContent": {"width": 4}});
        assert!(!is_data_result(&screenshot));
        let named = json!({"content": [{"type": "text", "text": "x"}], "structuredContent": {"path": "C:/shots/a.png"}});
        assert!(!is_data_result(&named));
        assert!(!is_data_result(
            &json!({"content": [{"type": "text", "text": "plain"}]})
        ));
    }

    #[test]
    fn a_saved_result_leaves_its_counts_and_the_sizes_of_its_lists_and_nothing_else() {
        let result = json!({
            "count": 10, "truncated": false, "note": "ok",
            "tileEntities": [{"x": 1}, {"x": 2}], "palette": {"a": 1, "b": 2, "c": 3},
            "text": "x".repeat(300),
        });
        let digest = result_digest(&result, "E:/kb/snap.json", 1234, "ab12");
        assert_eq!(
            digest,
            json!({
                "count": 10, "truncated": false, "note": "ok",
                "savedTo": {"path": "E:/kb/snap.json", "bytes": 1234, "sha256": "ab12"},
                "sizes": {"tileEntities": 2, "palette": 3, "text": 300},
            })
        );
    }

    #[test]
    fn a_described_file_is_found_at_the_top_or_inside_a_job_result() {
        let top = json!({"path": "/srv/a/plan-1.png", "bytes": 3, "sha256": "ABC", "width": 4});
        assert_eq!(
            descriptors(&top),
            vec![Descriptor {
                path: "/srv/a/plan-1.png".into(),
                bytes: 3,
                sha256: "abc".into()
            }]
        );
        let job = json!({"job": {"result": {"file": "C:\\g\\surface-1.json", "bytes": 9, "sha256": "d"}}});
        assert_eq!(descriptors(&job)[0].file_name(), "surface-1.json");
    }

    #[test]
    fn a_path_with_no_hash_beside_it_is_not_taken_for_a_file_to_fetch() {
        let screenshot = json!({"path": "/g/screenshots/a.png", "resourceUri": "minecraft://x"});
        assert!(descriptors(&screenshot).is_empty());
    }

    #[test]
    fn a_relative_save_to_is_refused_because_the_orchestrator_has_another_working_directory() {
        let refused = save_target("shots/plan.png", "plan-1.png", false).unwrap_err();
        assert!(refused.contains("absolute"));
    }

    #[test]
    fn a_folder_keeps_the_files_own_name_and_a_file_path_is_used_as_it_is() {
        let root = std::env::temp_dir();
        let root_text = shown(&root);
        assert_eq!(
            save_target(&format!("{root_text}/"), "plan-1.png", false).unwrap(),
            PathBuf::from(format!("{root_text}/")).join("plan-1.png")
        );
        assert_eq!(
            save_target(&root_text, "plan-1.png", false).unwrap(),
            root.join("plan-1.png")
        );
        let file = format!("{root_text}/survey/plan.png");
        assert_eq!(
            save_target(&file, "plan-1.png", false).unwrap(),
            PathBuf::from(&file)
        );
        assert_eq!(
            save_target(&file, "plan-1.png", true).unwrap(),
            PathBuf::from(&file).join("plan-1.png")
        );
    }

    #[test]
    fn a_file_is_local_only_when_its_size_and_hash_match_here() {
        let folder = std::env::temp_dir().join(format!("mcmcp-files-test-{}", std::process::id()));
        let file = folder.join("plan.png");
        write_atomically(&file, b"hello").unwrap();
        let described = Descriptor {
            path: file.display().to_string(),
            bytes: 5,
            sha256: sha256_hex(b"hello"),
        };
        assert!(is_local(&described));
        let elsewhere = Descriptor {
            sha256: sha256_hex(b"other"),
            ..described.clone()
        };
        assert!(!is_local(&elsewhere));
        write_atomically(&file, b"again").unwrap();
        assert_eq!(std::fs::read(&file).unwrap(), b"again");
        let _ = std::fs::remove_dir_all(&folder);
    }

    #[test]
    fn a_copy_never_replaces_another_kind_of_file_or_lands_in_the_orchestrators_state() {
        let folder = std::env::temp_dir().join(format!("mcmcp-check-target-{}", std::process::id()));
        let source = folder.join("main.rs");
        write_atomically(&source, b"fn main() {}").unwrap();
        assert!(check_target(&source, "plan-1.png", None).is_err());
        let earlier = folder.join("survey.png");
        write_atomically(&earlier, b"old").unwrap();
        assert!(check_target(&earlier, "plan-1.png", None).is_ok());
        assert!(check_target(&folder.join("new.png"), "plan-1.png", None).is_ok());
        assert!(
            check_target(
                &folder.join("state/approvals.json"),
                "a.json",
                Some(&folder.join("state"))
            )
            .is_err()
        );
        assert!(
            check_target(
                &folder.join("stateful/a.png"),
                "a.png",
                Some(&folder.join("state"))
            )
            .is_ok()
        );
        let _ = std::fs::remove_dir_all(&folder);
    }

    #[test]
    fn a_file_name_is_taken_from_either_kind_of_separator() {
        assert_eq!(file_name("C:\\a\\b\\plan-2.png"), "plan-2.png");
        assert_eq!(file_name("/a/b/plan-3.png"), "plan-3.png");
    }
}
