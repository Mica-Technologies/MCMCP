//! Copying a step's screenshots out of the game's folder, as PNG or as JPEG.
//!
//! A knowledge base keeps its shots as JPEG, with the long edge capped, and must never point into a
//! game's own folder (#243): the game prunes its screenshots, and a path into it is a link that
//! breaks. So a pipeline copies what a step produced to where the recipe says, converting as it goes.

use anyhow::{Context, Result, bail};
use serde_json::Value;
use std::path::{Path, PathBuf};

use super::spec::CopyTo;

/// Most files one step copies: a burst or a sheet is a handful, and a result naming hundreds is a
/// mistake worth stopping at.
const MAX_FILES: usize = 64;

/// The image files a tool's structured result names: `path`, `paths`, `sheet`, `file`, `files`,
/// at the top or one level down (a `views` sheet keeps its own).
pub fn files_in(result: &Value) -> Vec<String> {
    let mut found = Vec::new();
    collect(result, 0, &mut found);
    found.retain(|path| {
        let lower = path.to_ascii_lowercase();
        lower.ends_with(".png") || lower.ends_with(".jpg") || lower.ends_with(".jpeg")
    });
    found.dedup();
    found.truncate(MAX_FILES);
    found
}

fn collect(value: &Value, depth: usize, found: &mut Vec<String>) {
    let Value::Object(map) = value else {
        return;
    };
    for (key, item) in map {
        match (key.as_str(), item) {
            ("path" | "sheet" | "file" | "sheetPath", Value::String(path)) => found.push(path.clone()),
            ("paths" | "files", Value::Array(items)) => {
                for item in items {
                    match item {
                        Value::String(path) => found.push(path.clone()),
                        Value::Object(_) => collect(item, depth + 1, found),
                        _ => {}
                    }
                }
            }
            (_, Value::Object(_)) if depth < 2 => collect(item, depth + 1, found),
            _ => {}
        }
    }
}

/// Copies each file into `copy.directory`, converted as asked. Returns the paths written.
pub fn copy_all(files: &[String], copy: &CopyTo, directory: &Path) -> Result<Vec<String>> {
    if files.is_empty() {
        bail!(
            "the step's result names no image file to copy. copyTo works with tools that save images \
             and return their paths (client_screenshot, server_plan_view with inline false)."
        );
    }
    std::fs::create_dir_all(directory).with_context(|| format!("creating {}", directory.display()))?;
    let mut written = Vec::new();
    for file in files {
        let source = Path::new(file);
        if !source.is_file() {
            bail!(
                "{file} is not a file on this machine, and the result gave no size and hash to fetch it \
                 by. A remote game's files are copied when its MCMCP describes them (bytes and sha256 \
                 beside the path); screenshots of a remote client are not."
            );
        }
        let stem = source
            .file_stem()
            .and_then(|stem| stem.to_str())
            .unwrap_or("shot")
            .to_string();
        let target: PathBuf = if copy.format == "jpg" {
            directory.join(format!("{stem}.jpg"))
        } else {
            directory.join(source.file_name().unwrap_or_default())
        };
        let source_is_png = file.to_ascii_lowercase().ends_with(".png");
        if copy.format == "jpg" && source_is_png {
            let bytes = std::fs::read(source).with_context(|| format!("reading {file}"))?;
            let jpeg = png_to_jpeg(&bytes, copy.max_edge, copy.quality)
                .with_context(|| format!("converting {file}"))?;
            std::fs::write(&target, jpeg).with_context(|| format!("writing {}", target.display()))?;
        } else {
            std::fs::copy(source, &target)
                .with_context(|| format!("copying {file} to {}", target.display()))?;
        }
        written.push(target.display().to_string().replace('\\', "/"));
    }
    Ok(written)
}

/// A PNG as a JPEG, its long edge at most `max_edge` (0 keeps it), at `quality` (1-100).
pub fn png_to_jpeg(bytes: &[u8], max_edge: u32, quality: u8) -> Result<Vec<u8>> {
    let mut decoder = png::Decoder::new(bytes);
    decoder.set_transformations(png::Transformations::normalize_to_color8());
    let mut reader = decoder.read_info().context("not a PNG")?;
    let mut buffer = vec![0; reader.output_buffer_size()];
    let frame = reader
        .next_frame(&mut buffer)
        .context("could not decode the PNG")?;
    let channels = match frame.color_type {
        png::ColorType::Rgba => 4,
        png::ColorType::Rgb => 3,
        png::ColorType::GrayscaleAlpha => 2,
        png::ColorType::Grayscale => 1,
        other => bail!("unsupported colour type {other:?}"),
    };
    let (width, height) = (frame.width, frame.height);
    let pixels = &buffer[..frame.buffer_size()];
    let (out_width, out_height, scaled) = if max_edge > 0 && width.max(height) > max_edge {
        let scale = max_edge as f64 / width.max(height) as f64;
        let out_width = ((width as f64 * scale).round() as u32).max(1);
        let out_height = ((height as f64 * scale).round() as u32).max(1);
        let shrunk = crate::thumbnail::box_filter(pixels, width, height, channels, out_width, out_height);
        (out_width, out_height, shrunk)
    } else {
        (width, height, pixels.to_vec())
    };
    // JPEG has no alpha: drop it, and spread grey to three channels.
    let mut rgb = Vec::with_capacity(out_width as usize * out_height as usize * 3);
    for pixel in scaled.chunks_exact(channels) {
        match channels {
            4 | 3 => rgb.extend_from_slice(&pixel[..3]),
            _ => rgb.extend_from_slice(&[pixel[0], pixel[0], pixel[0]]),
        }
    }
    if out_width > u16::MAX as u32 || out_height > u16::MAX as u32 {
        bail!("{out_width}x{out_height} is too large for a JPEG");
    }
    let mut out = Vec::new();
    let encoder = jpeg_encoder::Encoder::new(&mut out, quality.clamp(1, 100));
    encoder
        .encode(
            &rgb,
            out_width as u16,
            out_height as u16,
            jpeg_encoder::ColorType::Rgb,
        )
        .context("could not encode the JPEG")?;
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn png(width: u32, height: u32) -> Vec<u8> {
        let mut out = Vec::new();
        {
            let mut encoder = png::Encoder::new(&mut out, width, height);
            encoder.set_color(png::ColorType::Rgba);
            encoder.set_depth(png::BitDepth::Eight);
            let mut writer = encoder.write_header().unwrap();
            let data: Vec<u8> = (0..width * height)
                .flat_map(|i| [(i % 256) as u8, 40, 200, 255])
                .collect();
            writer.write_image_data(&data).unwrap();
        }
        out
    }

    #[test]
    fn a_screenshot_result_names_its_files_wherever_they_sit() {
        let result = json!({"path": "C:/g/screenshots/a.png", "paths": [{"path": "C:/g/b.png"}, "C:/g/c.png"],
                            "view": {"sheet": "C:/g/sheet.png"}, "note": "x.png is mentioned in text"});
        assert_eq!(
            files_in(&result),
            vec![
                "C:/g/screenshots/a.png",
                "C:/g/b.png",
                "C:/g/c.png",
                "C:/g/sheet.png"
            ]
        );
    }

    #[test]
    fn a_png_becomes_a_jpeg_with_its_long_edge_capped() {
        let jpeg = png_to_jpeg(&png(400, 100), 200, 85).unwrap();
        assert_eq!(&jpeg[..2], &[0xFF, 0xD8]);
        // The SOF0 marker carries height then width.
        let sof = jpeg.windows(2).position(|pair| pair == [0xFF, 0xC0]).unwrap();
        let height = u16::from_be_bytes([jpeg[sof + 5], jpeg[sof + 6]]);
        let width = u16::from_be_bytes([jpeg[sof + 7], jpeg[sof + 8]]);
        assert_eq!((width, height), (200, 50));
    }

    #[test]
    fn copying_converts_and_refuses_what_is_not_here() {
        let directory = std::env::temp_dir().join(format!("mcmcp-images-test-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&directory);
        std::fs::create_dir_all(&directory).unwrap();
        let source = directory.join("shot_1.png");
        std::fs::write(&source, png(64, 32)).unwrap();
        let copy = CopyTo {
            directory: String::new(),
            format: "jpg".into(),
            quality: 85,
            max_edge: 1600,
        };
        let out = directory.join("kb");
        let written = copy_all(&[source.display().to_string()], &copy, &out).unwrap();
        assert!(written[0].ends_with("kb/shot_1.jpg"), "{written:?}");
        assert!(out.join("shot_1.jpg").is_file());
        let error = copy_all(&["Z:/nowhere/x.png".into()], &copy, &out).unwrap_err();
        assert!(format!("{error:#}").contains("not a file on this machine"));
        let _ = std::fs::remove_dir_all(&directory);
    }
}
