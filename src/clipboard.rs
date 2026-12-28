//! Secure plain-text clipboard send/receive (v1, zero new dependencies).
//! Security invariants:
//! - Mutual TLS trusted fingerprint REQUIRED (PIN fallback strictly disallowed).
//! - Blocked fingerprints rejected with 403.
//! - Rate limited to 10 requests per 60s per source IP.
//! - Strict 64 KB UTF-8 limit checked before allocating or writing.
//! - Clipboard text is NEVER logged, persisted to disk, stored in history, or shown in notifications.

use std::collections::{HashMap, VecDeque};
use std::net::IpAddr;
use std::ptr;
use std::sync::Mutex;
use std::time::{Duration, Instant};

use windows_sys::Win32::Foundation::HWND;

use crate::config::SharedSettings;
use crate::transfer::HttpReply;

pub const MAX_CLIPBOARD_BYTES: usize = 64 * 1024;
pub const RATE_LIMIT_MAX: usize = 10;
pub const RATE_LIMIT_WINDOW: Duration = Duration::from_secs(60);

const CF_UNICODETEXT: u32 = 13;
const GMEM_MOVEABLE: u32 = 0x0002;

#[link(name = "user32")]
unsafe extern "system" {
    fn OpenClipboard(hwnd_new_owner: HWND) -> i32;
    fn CloseClipboard() -> i32;
    fn EmptyClipboard() -> i32;
    fn GetClipboardData(u_format: u32) -> *mut std::ffi::c_void;
    fn SetClipboardData(u_format: u32, h_mem: *mut std::ffi::c_void) -> *mut std::ffi::c_void;
}

#[link(name = "kernel32")]
unsafe extern "system" {
    fn GlobalAlloc(u_flags: u32, dw_bytes: usize) -> *mut std::ffi::c_void;
    fn GlobalLock(h_mem: *mut std::ffi::c_void) -> *mut std::ffi::c_void;
    fn GlobalUnlock(h_mem: *mut std::ffi::c_void) -> i32;
    fn GlobalFree(h_mem: *mut std::ffi::c_void) -> *mut std::ffi::c_void;
}

pub struct ClipboardLimiter {
    inner: Mutex<HashMap<IpAddr, VecDeque<Instant>>>,
}

impl ClipboardLimiter {
    pub fn new() -> Self {
        Self {
            inner: Mutex::new(HashMap::new()),
        }
    }

    pub fn allow(&self, ip: IpAddr, now: Instant) -> bool {
        let Ok(mut map) = self.inner.lock() else {
            return false;
        };
        let q = map.entry(ip).or_default();
        while let Some(&front) = q.front() {
            if now.duration_since(front) >= RATE_LIMIT_WINDOW {
                q.pop_front();
            } else {
                break;
            }
        }
        if q.len() >= RATE_LIMIT_MAX {
            return false;
        }
        q.push_back(now);
        true
    }
}

pub fn validate_clipboard_bytes(body: &[u8]) -> Result<String, (u16, &'static str)> {
    if body.len() > MAX_CLIPBOARD_BYTES {
        return Err((413, "Clipboard text is too large (max 64 KB)."));
    }
    let text = std::str::from_utf8(body).map_err(|_| (400, "Clipboard must be valid UTF-8 text."))?;
    if text.trim().is_empty() {
        return Err((400, "Nothing copied."));
    }
    Ok(text.to_string())
}

/// Validates auth, blocklist, rate limit, size, and UTF-8.
/// On success, returns `(200 OK, Some(sender_alias))` and the validated text for clipboard write.
pub fn authorize_and_parse(
    source_ip: IpAddr,
    client_fp: Option<&str>,
    body: &[u8],
    settings: &SharedSettings,
    limiter: &ClipboardLimiter,
    now: Instant,
) -> Result<(String, String), HttpReply> {
    let Some(fp) = client_fp.map(str::trim).filter(|s| !s.is_empty()) else {
        return Err(HttpReply::text(
            401,
            "Unauthorized",
            "Pair securely to send clipboard.",
        ));
    };
    if settings.is_blocked_sender(fp) {
        return Err(HttpReply::text(
            403,
            "Forbidden",
            "Device is blocked. Pair again to send.",
        ));
    }
    if !settings.is_trusted_sender(fp) {
        return Err(HttpReply::text(
            403,
            "Forbidden",
            "Pair securely to send clipboard.",
        ));
    }
    if !limiter.allow(source_ip, now) {
        return Err(HttpReply::text(
            429,
            "Too Many Requests",
            "Too many clipboard sends. Wait a minute and try again.",
        ));
    }
    let text = validate_clipboard_bytes(body)
        .map_err(|(code, msg)| HttpReply::text(code, msg, msg))?;
    let alias = settings
        .trusted_senders()
        .into_iter()
        .find(|s| s.fingerprint.eq_ignore_ascii_case(fp))
        .map(|s| s.alias)
        .filter(|a| !a.trim().is_empty())
        .unwrap_or_else(|| "Device".to_string());
    Ok((alias, text))
}

/// Writes UTF-8 text to the Windows clipboard as `CF_UNICODETEXT`. Never logs text.
pub fn write_windows_clipboard_text(text: &str) -> Result<(), String> {
    let utf16: Vec<u16> = text.encode_utf16().chain(std::iter::once(0)).collect();
    let byte_len = utf16.len() * std::mem::size_of::<u16>();
    unsafe {
        if OpenClipboard(ptr::null_mut()) == 0 {
            return Err("Could not open clipboard.".to_string());
        }
        let hmem = GlobalAlloc(GMEM_MOVEABLE, byte_len);
        if hmem.is_null() {
            CloseClipboard();
            return Err("Out of memory.".to_string());
        }
        let dst = GlobalLock(hmem) as *mut u16;
        if dst.is_null() {
            GlobalFree(hmem);
            CloseClipboard();
            return Err("Could not lock clipboard buffer.".to_string());
        }
        ptr::copy_nonoverlapping(utf16.as_ptr(), dst, utf16.len());
        GlobalUnlock(hmem);

        EmptyClipboard();
        let res = SetClipboardData(CF_UNICODETEXT, hmem);
        CloseClipboard();
        if res.is_null() {
            GlobalFree(hmem);
            return Err("Could not set clipboard text.".to_string());
        }
    }
    Ok(())
}

/// Reads plain Unicode text from the Windows clipboard (explicit user click only).
pub fn read_windows_clipboard_text() -> Result<String, String> {
    unsafe {
        if OpenClipboard(ptr::null_mut()) == 0 {
            return Err("Could not open clipboard.".to_string());
        }
        let handle = GetClipboardData(CF_UNICODETEXT);
        if handle.is_null() {
            CloseClipboard();
            return Err("Nothing copied.".to_string());
        }
        let ptr_u16 = GlobalLock(handle) as *const u16;
        if ptr_u16.is_null() {
            CloseClipboard();
            return Err("Nothing copied.".to_string());
        }
        // Scan safely up to MAX_CLIPBOARD_BYTES + 2 UTF-16 code units so huge data never OOMs.
        let max_units = MAX_CLIPBOARD_BYTES + 2;
        let mut len = 0usize;
        while len < max_units && *ptr_u16.add(len) != 0 {
            len += 1;
        }
        let text = String::from_utf16_lossy(std::slice::from_raw_parts(ptr_u16, len));
        GlobalUnlock(handle);
        CloseClipboard();

        if len >= max_units || text.len() > MAX_CLIPBOARD_BYTES {
            return Err("Clipboard text is too large (max 64 KB).".to_string());
        }
        if text.trim().is_empty() {
            return Err("Nothing copied.".to_string());
        }
        Ok(text)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::config::AppConfig;
    use std::net::Ipv4Addr;
    use std::time::{SystemTime, UNIX_EPOCH};

    fn make_settings(tag: &str) -> SharedSettings {
        let nanos = SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_nanos();
        let root = std::env::temp_dir().join(format!("dropit_clip_{tag}_{nanos}"));
        std::fs::create_dir_all(&root).unwrap();
        let cfg = AppConfig {
            port: 53317,
            device_name: "Laptop".into(),
            receive_folder: root.to_string_lossy().to_string(),
            pin: "123456".into(),
            start_with_windows: false,
            notifications: false,
            explorer_context_menu: false,
            paired_devices: Vec::new(),
            trusted_senders: Vec::new(),
            blocked_fingerprints: Vec::new(),
        };
        SharedSettings::new(cfg, None, root.join("config.json"), root, 53317)
    }

    #[test]
    fn trusted_success_and_security_rejections() {
        let s = make_settings("sec");
        let trusted_fp = "11".repeat(32);
        let unknown_fp = "22".repeat(32);
        let blocked_fp = "33".repeat(32);
        s.trust_sender(&trusted_fp, "Realme").unwrap();
        let _ = s.forget_trusted_sender_and_regen_pin(&blocked_fp).unwrap();
        let lim = ClipboardLimiter::new();
        let ip = IpAddr::V4(Ipv4Addr::new(192, 168, 1, 10));
        let now = Instant::now();

        // Trusted succeeds
        let (alias, text) = authorize_and_parse(ip, Some(&trusted_fp), b"hello world", &s, &lim, now).unwrap();
        assert_eq!(alias, "Realme");
        assert_eq!(text, "hello world");

        // No cert rejected (401)
        assert_eq!(authorize_and_parse(ip, None, b"hi", &s, &lim, now).unwrap_err().status, 401);
        // Unknown cert rejected (403)
        assert_eq!(authorize_and_parse(ip, Some(&unknown_fp), b"hi", &s, &lim, now).unwrap_err().status, 403);
        // Blocked cert rejected (403)
        assert_eq!(authorize_and_parse(ip, Some(&blocked_fp), b"hi", &s, &lim, now).unwrap_err().status, 403);
        // Empty rejected (400)
        assert_eq!(authorize_and_parse(ip, Some(&trusted_fp), b"   \n", &s, &lim, now).unwrap_err().status, 400);
        // Invalid UTF-8 rejected (400)
        assert_eq!(authorize_and_parse(ip, Some(&trusted_fp), &[0xFF, 0xFE], &s, &lim, now).unwrap_err().status, 400);
        // Oversize rejected (413)
        let big = vec![b'a'; MAX_CLIPBOARD_BYTES + 1];
        assert_eq!(authorize_and_parse(ip, Some(&trusted_fp), &big, &s, &lim, now).unwrap_err().status, 413);
    }

    #[test]
    fn rate_limit_blocks_after_10_per_minute() {
        let lim = ClipboardLimiter::new();
        let ip = IpAddr::V4(Ipv4Addr::new(192, 168, 1, 20));
        let now = Instant::now();
        for _ in 0..RATE_LIMIT_MAX {
            assert!(lim.allow(ip, now));
        }
        assert!(!lim.allow(ip, now));
        assert!(lim.allow(ip, now + RATE_LIMIT_WINDOW));
    }
}
