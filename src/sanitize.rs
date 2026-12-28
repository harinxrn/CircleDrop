use std::ffi::OsStr;
use std::fs::{self, OpenOptions};
use std::io;
use std::os::windows::ffi::OsStrExt;
use std::path::{Component, Path, PathBuf};

use windows_sys::Win32::Foundation::{ERROR_ALREADY_EXISTS, ERROR_FILE_EXISTS};
use windows_sys::Win32::Storage::FileSystem::MoveFileExW;

const MAX_FILENAME_BYTES: usize = 200;
const PART_SUFFIX: &str = ".dropit-part";

/// Returns true for Unicode bidi override, embedding, isolate, and directional mark
/// characters that can visually reorder text to spoof file extensions or device names.
pub fn is_bidi_format_char(ch: char) -> bool {
    matches!(ch, '\u{202A}'..='\u{202E}' | '\u{2066}'..='\u{2069}' | '\u{200E}' | '\u{200F}' | '\u{061C}')
}

/// Strips bidi format characters and control characters from untrusted display text
/// (such as device aliases) while preserving normal Unicode including Malayalam.
pub fn sanitize_display_text(raw: &str, fallback: &str) -> String {
    let cleaned: String = raw
        .chars()
        .filter(|c| !is_bidi_format_char(*c) && !c.is_control())
        .collect();
    let trimmed = cleaned.trim();
    if trimmed.is_empty() {
        fallback.to_string()
    } else {
        trimmed.to_string()
    }
}

/// Sanitises an untrusted sender-provided filename for safe storage inside a
/// single flat receive directory.
///
/// - Keeps only the last path segment (handles both `/` and `\`).
/// - Rejects `.`, `..`, and empty names.
/// - Strips null bytes, bidi override/isolate characters, drive prefixes (`C:`), colons,
///   control chars, and Windows illegal chars.
/// - Trims trailing dots and spaces.
/// - Prefixes reserved Windows device names (`CON`, `PRN`, `AUX`, `NUL`, `COM0..9`, `LPT0..9`, etc.).
/// - Caps length while preserving a reasonable extension.
pub fn sanitize_filename(raw: &str) -> Option<String> {
    // Strip any null bytes and bidi format characters first so spoofed extensions are exposed.
    let without_nul: String = raw
        .chars()
        .filter(|c| *c != '\0' && !is_bidi_format_char(*c))
        .collect();

    // Keep only the last path segment across both POSIX and Windows separators.
    let last_segment = without_nul
        .rsplit(['/', '\\'])
        .find(|s| !s.is_empty())?;

    // Reject explicit traversal segments immediately.
    if last_segment == "." || last_segment == ".." {
        return None;
    }

    // If a Windows drive prefix like "C:foo.txt" survived, keep only after the last ':'.
    // Any remaining colons (e.g. alternate data streams "foo.txt:stream") are replaced.
    let stripped = if last_segment.len() >= 2
        && last_segment.as_bytes()[0].is_ascii_alphabetic()
        && last_segment.as_bytes()[1] == b':'
    {
        &last_segment[2..]
    } else {
        last_segment
    };

    if stripped.is_empty()
        || stripped == "."
        || stripped == ".."
        || !stripped.chars().any(|c| !c.is_control() && c != ' ' && c != '.')
    {
        return None;
    }

    let mut cleaned = String::with_capacity(stripped.len());
    for ch in stripped.chars() {
        if ch.is_control()
            || matches!(
                ch,
                '<' | '>' | ':' | '"' | '/' | '\\' | '|' | '?' | '*'
            )
        {
            cleaned.push('_');
        } else {
            cleaned.push(ch);
        }
    }

    // Trim leading spaces and trailing dots/spaces (Windows silently strips trailing dots/spaces).
    let trimmed = cleaned.trim_start_matches(' ').trim_end_matches(['.', ' ']);
    if trimmed.is_empty() || trimmed == "." || trimmed == ".." {
        return None;
    }

    let mut name = trimmed.to_string();

    // Prefix Windows reserved device names (with or without extension, e.g. CON.txt).
    if is_reserved_windows_name(&name) {
        name.insert(0, '_');
    }

    // Cap length cleanly in UTF-8 bytes while preserving extension when possible.
    if name.len() > MAX_FILENAME_BYTES {
        name = truncate_preserving_ext(&name, MAX_FILENAME_BYTES);
        name = name.trim_end_matches(['.', ' ']).to_string();
        if name.is_empty() {
            return None;
        }
    }

    // Final safety check: must not end with .dropit-part so cleanup never deletes real files.
    if name.to_ascii_lowercase().ends_with(PART_SUFFIX) {
        name.push_str(".file");
    }

    Some(name)
}

fn is_reserved_windows_name(name: &str) -> bool {
    let stem = name.split('.').next().unwrap_or(name).trim_end_matches(' ');
    let upper = stem.to_ascii_uppercase();
    matches!(
        upper.as_str(),
        "CON"
            | "PRN"
            | "AUX"
            | "NUL"
            | "CONIN$"
            | "CONOUT$"
            | "CLOCK$"
            | "COM0"
            | "COM1"
            | "COM2"
            | "COM3"
            | "COM4"
            | "COM5"
            | "COM6"
            | "COM7"
            | "COM8"
            | "COM9"
            | "LPT0"
            | "LPT1"
            | "LPT2"
            | "LPT3"
            | "LPT4"
            | "LPT5"
            | "LPT6"
            | "LPT7"
            | "LPT8"
            | "LPT9"
    )
}

fn truncate_preserving_ext(name: &str, max_bytes: usize) -> String {
    let (stem, ext) = split_stem_ext(name);
    if ext.is_empty() || ext.len() >= max_bytes / 2 {
        return truncate_utf8(name, max_bytes).to_string();
    }
    let keep = max_bytes.saturating_sub(ext.len());
    let mut out = truncate_utf8(stem, keep).trim_end_matches(['.', ' ']).to_string();
    out.push_str(ext);
    out
}

fn truncate_utf8(s: &str, max_bytes: usize) -> &str {
    if s.len() <= max_bytes {
        return s;
    }
    let mut end = max_bytes;
    while !s.is_char_boundary(end) {
        end -= 1;
    }
    &s[..end]
}

/// Splits `"archive.tar.gz"` -> `("archive.tar", ".gz")`; `"README"` -> `("README", "")`.
/// Dotfiles like `".env"` keep the whole name as stem so suffixes become `".env (1)"`.
pub fn split_stem_ext(name: &str) -> (&str, &str) {
    match name.rfind('.') {
        Some(idx) if idx > 0 => (&name[..idx], &name[idx..]),
        _ => (name, ""),
    }
}

/// Verifies `candidate` is strictly a direct child of `dir` with a single normal filename component.
pub fn is_direct_child(dir: &Path, candidate: &Path) -> bool {
    if candidate.parent() != Some(dir) {
        return false;
    }
    let mut components = candidate.strip_prefix(dir).ok().into_iter().flat_map(|p| p.components());
    matches!(
        (components.next(), components.next()),
        (Some(Component::Normal(_)), None)
    )
}

/// Creates a unique `.dropit-part` temp file atomically inside `dir`.
pub fn create_part_file(dir: &Path, id_hex: &str) -> io::Result<(PathBuf, fs::File)> {
    let filename = format!(".{id_hex}{PART_SUFFIX}");
    let path = dir.join(&filename);
    if !is_direct_child(dir, &path) {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "invalid part file path",
        ));
    }
    let file = OpenOptions::new().write(true).create_new(true).open(&path)?;
    Ok((path, file))
}

/// Atomically moves `part_path` to a non-existing final filename inside `dir`
/// using `name.ext`, `name (1).ext`, `name (2).ext`, ...
/// Uses Windows `MoveFileExW` without `MOVEFILE_REPLACE_EXISTING` so concurrent
/// uploads can NEVER overwrite an existing file or each other.
pub fn commit_no_overwrite(dir: &Path, part_path: &Path, safe_name: &str) -> io::Result<PathBuf> {
    let (stem, ext) = split_stem_ext(safe_name);

    for attempt in 0u32..10_000 {
        let candidate_name = if attempt == 0 {
            safe_name.to_string()
        } else {
            let suffix = format!(" ({attempt})");
            let max_stem = MAX_FILENAME_BYTES.saturating_sub(suffix.len() + ext.len());
            let trimmed_stem = truncate_utf8(stem, max_stem).trim_end_matches(['.', ' ']);
            format!("{trimmed_stem}{suffix}{ext}")
        };

        let candidate = dir.join(&candidate_name);
        if !is_direct_child(dir, &candidate) {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "final path escaped receive folder",
            ));
        }

        match move_no_replace(part_path, &candidate) {
            Ok(()) => return Ok(candidate),
            Err(e)
                if matches!(
                    e.raw_os_error(),
                    Some(x) if x == ERROR_ALREADY_EXISTS as i32 || x == ERROR_FILE_EXISTS as i32
                ) =>
            {
                continue;
            }
            Err(e) => return Err(e),
        }
    }

    Err(io::Error::new(
        io::ErrorKind::AlreadyExists,
        "could not allocate unique filename after 10000 attempts",
    ))
}

fn move_no_replace(src: &Path, dst: &Path) -> io::Result<()> {
    let src_w = wide_path(src);
    let dst_w = wide_path(dst);
    // flags = 0 => never replaces existing destination.
    let ok = unsafe { MoveFileExW(src_w.as_ptr(), dst_w.as_ptr(), 0) };
    if ok == 0 {
        Err(io::Error::last_os_error())
    } else {
        Ok(())
    }
}

fn wide_path(p: &Path) -> Vec<u16> {
    OsStr::new(p)
        .encode_wide()
        .chain(std::iter::once(0))
        .collect()
}

/// Removes leftover `*.dropit-part` files from `dir` on startup.
pub fn cleanup_stale_part_files(dir: &Path) -> usize {
    let Ok(entries) = fs::read_dir(dir) else {
        return 0;
    };
    let mut removed = 0usize;
    for entry in entries.flatten() {
        let path = entry.path();
        if path.is_file()
            && let Some(name) = path.file_name().and_then(|n| n.to_str())
            && name.to_ascii_lowercase().ends_with(PART_SUFFIX)
            && fs::remove_file(&path).is_ok()
        {
            removed += 1;
        }
    }
    removed
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::{SystemTime, UNIX_EPOCH};

    fn temp_dir(tag: &str) -> PathBuf {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let dir = std::env::temp_dir().join(format!("dropit_test_{tag}_{nanos}"));
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn sanitizes_dangerous_filenames() {
        assert_eq!(sanitize_filename("../../etc/passwd").as_deref(), Some("passwd"));
        assert_eq!(sanitize_filename("..\\..\\Windows\\win.ini").as_deref(), Some("win.ini"));
        assert_eq!(sanitize_filename("C:\\Users\\foo\\photo.jpg").as_deref(), Some("photo.jpg"));
        assert_eq!(sanitize_filename("C:secret.txt").as_deref(), Some("secret.txt"));
        assert_eq!(sanitize_filename("file:stream.txt").as_deref(), Some("file_stream.txt"));
        assert_eq!(sanitize_filename("bad<>\"|?*\x01name.txt").as_deref(), Some("bad_______name.txt"));
        assert_eq!(sanitize_filename("CON").as_deref(), Some("_CON"));
        assert_eq!(sanitize_filename("con.txt").as_deref(), Some("_con.txt"));
        assert_eq!(sanitize_filename("NUL.tar.gz").as_deref(), Some("_NUL.tar.gz"));
        assert_eq!(sanitize_filename("COM1").as_deref(), Some("_COM1"));
        assert_eq!(sanitize_filename("lpt9.log").as_deref(), Some("_lpt9.log"));
        assert_eq!(sanitize_filename("trailing.txt...   ").as_deref(), Some("trailing.txt"));
        assert_eq!(sanitize_filename(".."), None);
        assert_eq!(sanitize_filename("."), None);
        assert_eq!(sanitize_filename("   "), None);
        assert_eq!(sanitize_filename("..."), None);
        assert_eq!(sanitize_filename("x.dropit-part").as_deref(), Some("x.dropit-part.file"));
        assert_eq!(sanitize_filename("dir/sub/..\\foo.png").as_deref(), Some("foo.png"));

        let long_name = format!("{}.mp4", "a".repeat(300));
        let sanitized = sanitize_filename(&long_name).unwrap();
        assert!(sanitized.len() <= MAX_FILENAME_BYTES);
        assert!(sanitized.ends_with(".mp4"));
    }

    #[test]
    fn strips_bidi_overrides_and_isolates_while_preserving_malayalam() {
        // Spoofed "report<RLO>fdp.exe" must expose real .exe extension.
        let spoofed = "report\u{202E}fdp.exe";
        let out = sanitize_filename(spoofed).unwrap();
        assert!(!out.contains('\u{202E}'));
        assert_eq!(out, "reportfdp.exe");
        assert!(out.ends_with(".exe"));

        // Isolates U+2066..U+2069 and overrides U+202A..U+202E must be stripped.
        let isolated = "\u{2066}my \u{202B}file.name\u{202C}\u{2069}.txt";
        assert_eq!(sanitize_filename(isolated).as_deref(), Some("my file.name.txt"));

        // Malayalam filename preserved verbatim.
        let ml = "മലയാളം രേഖ.pdf";
        assert_eq!(sanitize_filename(ml).as_deref(), Some(ml));

        // Only bidi/control chars -> None (caller falls back).
        assert_eq!(sanitize_filename("\u{202E}\u{2066}\u{2069}\u{0007}"), None);

        // Display text strips bidi/control, preserves Malayalam, falls back if empty.
        assert_eq!(sanitize_display_text("My\u{202E} Phone\u{2069}\u{0007}", "Device"), "My Phone");
        assert_eq!(sanitize_display_text("ഫോൺ", "Device"), "ഫോൺ");
        assert_eq!(sanitize_display_text("\u{202E}\u{2066}\t\n", "Device"), "Device");
    }

    #[test]
    fn commit_never_overwrites_existing_files() {
        let dir = temp_dir("no_overwrite");

        let (p1, mut f1) = create_part_file(&dir, "1").unwrap();
        std::io::Write::write_all(&mut f1, b"first").unwrap();
        drop(f1);
        let out1 = commit_no_overwrite(&dir, &p1, "report.txt").unwrap();
        assert_eq!(out1.file_name().unwrap(), "report.txt");

        let (p2, mut f2) = create_part_file(&dir, "2").unwrap();
        std::io::Write::write_all(&mut f2, b"second").unwrap();
        drop(f2);
        let out2 = commit_no_overwrite(&dir, &p2, "report.txt").unwrap();
        assert_eq!(out2.file_name().unwrap(), "report (1).txt");

        let (p3, mut f3) = create_part_file(&dir, "3").unwrap();
        std::io::Write::write_all(&mut f3, b"third").unwrap();
        drop(f3);
        let out3 = commit_no_overwrite(&dir, &p3, "report.txt").unwrap();
        assert_eq!(out3.file_name().unwrap(), "report (2).txt");

        assert_eq!(fs::read(&out1).unwrap(), b"first");
        assert_eq!(fs::read(&out2).unwrap(), b"second");
        assert_eq!(fs::read(&out3).unwrap(), b"third");

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn rejects_path_traversal_direct_child_check() {
        let dir = temp_dir("child");
        assert!(is_direct_child(&dir, &dir.join("ok.txt")));
        assert!(!is_direct_child(&dir, &dir.join("sub").join("bad.txt")));
        assert!(!is_direct_child(&dir, &dir.join("..").join("escape.txt")));
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn cleans_stale_part_files() {
        let dir = temp_dir("stale");
        fs::write(dir.join(".abc.dropit-part"), b"partial").unwrap();
        fs::write(dir.join("real.txt"), b"keep").unwrap();
        assert_eq!(cleanup_stale_part_files(&dir), 1);
        assert!(!dir.join(".abc.dropit-part").exists());
        assert!(dir.join("real.txt").exists());
        let _ = fs::remove_dir_all(&dir);
    }
}
