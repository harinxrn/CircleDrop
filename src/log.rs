use std::fs::{self, OpenOptions};
use std::io::Write;
use std::path::PathBuf;
use std::sync::{Mutex, OnceLock};

use windows_sys::Win32::Foundation::SYSTEMTIME;
use windows_sys::Win32::System::SystemInformation::GetLocalTime;

const MAX_LOG_BYTES: u64 = 1024 * 1024; // 1 MiB

static LOGGER: OnceLock<Mutex<FileLogger>> = OnceLock::new();

struct FileLogger {
    path: PathBuf,
}

pub fn init(path: PathBuf) {
    let _ = LOGGER.set(Mutex::new(FileLogger { path }));
}

pub fn info(msg: &str) {
    write_line("INFO", msg);
}

pub fn warn(msg: &str) {
    write_line("WARN", msg);
}

pub fn error(msg: &str) {
    write_line("ERROR", msg);
}

fn write_line(level: &str, msg: &str) {
    let Some(mutex) = LOGGER.get() else {
        return;
    };
    let Ok(logger) = mutex.lock() else {
        return;
    };

    if let Ok(meta) = fs::metadata(&logger.path)
        && meta.len() >= MAX_LOG_BYTES
    {
        let backup = logger.path.with_extension("log.1");
        let _ = fs::remove_file(&backup);
        let _ = fs::rename(&logger.path, &backup);
    }

    let Ok(mut file) = OpenOptions::new()
        .create(true)
        .append(true)
        .open(&logger.path)
    else {
        return;
    };

    let ts = local_timestamp();
    let safe_msg = redact(msg);
    let _ = writeln!(file, "{ts} [{level}] {safe_msg}");
}

/// Returns a short, username-free folder label (last 2 path segments).
pub fn folder_label(path: &str) -> String {
    let trimmed = path.trim_end_matches(['\\', '/']);
    let parts: Vec<&str> = trimmed.split(['\\', '/']).filter(|s| !s.is_empty()).collect();
    if parts.len() >= 2 {
        format!("{}/{}", parts[parts.len() - 2], parts[parts.len() - 1])
    } else if let Some(last) = parts.last() {
        (*last).to_string()
    } else {
        "receive folder".to_string()
    }
}

/// Redacts sensitive substrings before writing any log line:
/// - 64-hex-char SHA-256 fingerprints -> first 8 chars + "..."
/// - Windows/Unix user home paths -> username segment replaced with `<user>`
/// - query-style `pin=`, `token=`, `sessionId=`, `nonce=` values -> `<redacted>`
pub fn redact(msg: &str) -> String {
    let s = redact_query_secrets(msg);
    let s = redact_user_paths(&s);
    redact_long_hex(&s)
}

fn redact_query_secrets(input: &str) -> String {
    let lower = input.to_ascii_lowercase();
    let keys = ["pin=", "token=", "sessionid=", "nonce="];
    let mut out = String::with_capacity(input.len());
    let mut i = 0;
    while i < input.len() {
        let mut matched: Option<&str> = None;
        for k in keys {
            if lower[i..].starts_with(k) {
                let prev_ok = i == 0
                    || !input[..i]
                        .chars()
                        .next_back()
                        .map(|c| c.is_ascii_alphanumeric() || c == '_')
                        .unwrap_or(false);
                if prev_ok {
                    matched = Some(k);
                    break;
                }
            }
        }
        if let Some(k) = matched {
            let key_end = i + k.len();
            out.push_str(&input[i..key_end]);
            out.push_str("<redacted>");
            let mut j = key_end;
            while j < input.len() {
                let ch = input[j..].chars().next().unwrap();
                if matches!(ch, '&' | ' ' | '\t' | '\r' | '\n' | ',' | ';' | ')' | '"' | '\'') {
                    break;
                }
                j += ch.len_utf8();
            }
            i = j;
        } else {
            let ch = input[i..].chars().next().unwrap();
            out.push(ch);
            i += ch.len_utf8();
        }
    }
    out
}

fn redact_user_paths(input: &str) -> String {
    let mut s = input.to_string();
    for marker in ["\\Users\\", "/Users/", "/home/"] {
        let mut out = String::with_capacity(s.len());
        let mut rest = s.as_str();
        while let Some(pos) = rest.find(marker) {
            let after_marker = pos + marker.len();
            out.push_str(&rest[..after_marker]);
            let tail = &rest[after_marker..];
            let sep_idx = tail.find(['\\', '/', ' ', '"', '\'', ')', ']', ',']);
            match sep_idx {
                Some(idx) if idx > 0 => {
                    out.push_str("<user>");
                    rest = &tail[idx..];
                }
                Some(_) => {
                    rest = tail;
                }
                None if !tail.is_empty() => {
                    out.push_str("<user>");
                    rest = "";
                }
                None => {
                    rest = "";
                }
            }
        }
        out.push_str(rest);
        s = out;
    }
    s
}

fn redact_long_hex(input: &str) -> String {
    let bytes = input.as_bytes();
    let mut out = String::with_capacity(input.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i].is_ascii_hexdigit() {
            let start = i;
            while i < bytes.len() && bytes[i].is_ascii_hexdigit() {
                i += 1;
            }
            let len = i - start;
            if len >= 64 {
                out.push_str(&input[start..start + 8]);
                out.push_str("...");
            } else {
                out.push_str(&input[start..i]);
            }
        } else {
            let ch = input[i..].chars().next().unwrap();
            out.push(ch);
            i += ch.len_utf8();
        }
    }
    out
}

fn local_timestamp() -> String {
    let mut st = SYSTEMTIME {
        wYear: 0,
        wMonth: 0,
        wDayOfWeek: 0,
        wDay: 0,
        wHour: 0,
        wMinute: 0,
        wSecond: 0,
        wMilliseconds: 0,
    };
    unsafe {
        GetLocalTime(&mut st);
    }
    format!(
        "{:04}-{:02}-{:02} {:02}:{:02}:{:02}.{:03}",
        st.wYear, st.wMonth, st.wDay, st.wHour, st.wMinute, st.wSecond, st.wMilliseconds
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn redact_shortens_full_fingerprints_and_preserves_short_hex() {
        let fp = "A1B2C3D4E5F60718293A4B5C6D7E8F90A1B2C3D4E5F60718293A4B5C6D7E8F90";
        let out = redact(&format!("peer fp={fp} ok"));
        assert!(!out.contains(fp));
        assert!(out.contains("fp=A1B2C3D4..."));
        assert_eq!(redact("status=200 id=deadbeef"), "status=200 id=deadbeef");
    }

    #[test]
    fn redact_strips_usernames_from_windows_and_unix_paths() {
        let w = redact(r"folder C:\Users\alice\Downloads\DropIT ready");
        assert!(!w.contains("alice"));
        assert!(w.contains(r"C:\Users\<user>\Downloads\DropIT"));

        let u = redact("folder /home/bob/DropIT ready");
        assert!(!u.contains("bob"));
        assert!(u.contains("/home/<user>/DropIT"));
    }

    #[test]
    fn redact_masks_pin_token_session_and_nonce_values() {
        let out = redact("POST /upload?pin=482913&token=secretTok99&sessionId=sess123&nonce=abcDEF");
        assert!(!out.contains("482913"));
        assert!(!out.contains("secretTok99"));
        assert!(!out.contains("sess123"));
        assert!(!out.contains("abcDEF"));
        assert!(out.contains("pin=<redacted>"));
        assert!(out.contains("token=<redacted>"));
        assert!(out.contains("sessionId=<redacted>"));
        assert!(out.contains("nonce=<redacted>"));
    }

    #[test]
    fn folder_label_omits_user_prefix() {
        assert_eq!(folder_label(r"C:\Users\alice\Downloads\DropIT"), "Downloads/DropIT");
        assert!(!folder_label(r"C:\Users\alice\Downloads\DropIT").contains("alice"));
    }
}
