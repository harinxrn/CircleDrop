use std::collections::{HashMap, HashSet};
use std::fs;
use std::io::{BufRead, Write};
use std::net::IpAddr;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::thread;
use std::time::{Duration, Instant};

use ring::digest::{Context, SHA256};
use ring::rand::{SecureRandom, SystemRandom};

use crate::config::{SharedSettings, available_disk_bytes};
use crate::http::{self, BodyError, RequestHead};
use crate::log;
use crate::protocol::{
    PrepareUploadRequest, PrepareUploadResponse, digest_eq, hex_encode_lower, parse_sha256_hex,
    secret_eq,
};
use crate::sanitize::{cleanup_stale_part_files, commit_no_overwrite, create_part_file, sanitize_display_text, sanitize_filename};

pub const MAX_PREPARE_BODY_BYTES: usize = 4 * 1024 * 1024; // 4 MiB
pub const MAX_FILES_PER_SESSION: usize = 2000;
pub const MAX_PARALLEL_UPLOADS: usize = 4;
pub const DISK_SAFETY_RESERVE_BYTES: u64 = 256 * 1024 * 1024; // 256 MiB
pub const SESSION_IDLE_TIMEOUT: Duration = Duration::from_secs(60);
pub const PIN_MAX_ATTEMPTS_PER_IP: u32 = 5;
pub const PIN_MAX_ATTEMPTS_GLOBAL: u32 = 15;
pub const PIN_LOCKOUT_DURATION: Duration = Duration::from_secs(300); // 5 minutes

#[derive(Debug, Clone)]
pub enum TransferEvent {
    StatusChanged(String),
    KeepAwake(bool),
    NotifySuccess {
        files: usize,
        bytes: u64,
        sender_alias: String,
    },
    NotifyFailure {
        message: String,
    },
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum FileState {
    Pending,
    Uploading,
    Completed,
    Failed,
}

struct FileSlot {
    safe_name: String,
    expected_size: u64,
    expected_sha256: Option<[u8; 32]>,
    token: String,
    state: FileState,
    part_path: Option<PathBuf>,
}

struct ActiveSession {
    id: String,
    sender_ip: IpAddr,
    bound_fingerprint: Option<String>,
    sender_alias: String,
    receive_dir: PathBuf,
    files: HashMap<String, FileSlot>,
    last_progress: Instant,
    cancelled: Arc<AtomicBool>,
    active_uploads: usize,
    completed_files: usize,
    failed_files: usize,
    bytes_completed: u64,
    total_files: usize,
    #[allow(dead_code)]
    total_bytes: u64,
    part_paths: HashSet<PathBuf>,
    finalized: bool,
}

struct RateLimiter {
    per_ip: HashMap<IpAddr, AttemptBucket>,
    global: AttemptBucket,
}

struct AttemptBucket {
    failures: u32,
    window_start: Instant,
    locked_until: Option<Instant>,
}

impl AttemptBucket {
    fn new(now: Instant) -> Self {
        Self {
            failures: 0,
            window_start: now,
            locked_until: None,
        }
    }

    fn is_locked(&mut self, now: Instant) -> bool {
        if let Some(until) = self.locked_until {
            if now < until {
                return true;
            }
            self.locked_until = None;
            self.failures = 0;
            self.window_start = now;
        }
        false
    }

    fn record_failure(&mut self, now: Instant, limit: u32, lockout: Duration) {
        if now.duration_since(self.window_start) >= lockout {
            self.failures = 0;
            self.window_start = now;
        }
        self.failures = self.failures.saturating_add(1);
        if self.failures >= limit {
            self.locked_until = Some(now + lockout);
        }
    }

    fn reset(&mut self, now: Instant) {
        self.failures = 0;
        self.window_start = now;
        self.locked_until = None;
    }
}

impl RateLimiter {
    fn new() -> Self {
        let now = Instant::now();
        Self {
            per_ip: HashMap::new(),
            global: AttemptBucket::new(now),
        }
    }

    fn is_locked(&mut self, ip: IpAddr, now: Instant) -> bool {
        // Opportunistically prune stale entries.
        self.per_ip
            .retain(|_, b| b.is_locked(now) || now.duration_since(b.window_start) < PIN_LOCKOUT_DURATION);
        let global_locked = self.global.is_locked(now);
        let ip_locked = self
            .per_ip
            .get_mut(&ip)
            .map(|b| b.is_locked(now))
            .unwrap_or(false);
        global_locked || ip_locked
    }

    fn record_failure(&mut self, ip: IpAddr, now: Instant) {
        self.global
            .record_failure(now, PIN_MAX_ATTEMPTS_GLOBAL, PIN_LOCKOUT_DURATION);
        self.per_ip
            .entry(ip)
            .or_insert_with(|| AttemptBucket::new(now))
            .record_failure(now, PIN_MAX_ATTEMPTS_PER_IP, PIN_LOCKOUT_DURATION);
    }

    fn record_success(&mut self, ip: IpAddr, now: Instant) {
        if let Some(b) = self.per_ip.get_mut(&ip) {
            b.reset(now);
        }
    }
}

struct ManagerState {
    session: Option<ActiveSession>,
    rate_limiter: RateLimiter,
    disk_reserve: u64,
    idle_timeout: Duration,
}

pub struct TransferManager {
    state: Mutex<ManagerState>,
    slot_cv: Condvar,
    settings: Arc<SharedSettings>,
    rng: SystemRandom,
    event_cb: Arc<Mutex<Option<Box<dyn Fn(TransferEvent) + Send + Sync>>>>,
}

#[derive(Debug)]
pub struct HttpReply {
    pub status: u16,
    pub reason: &'static str,
    pub json_body: Option<Vec<u8>>,
    pub text_body: Option<&'static str>,
}

impl HttpReply {
    pub fn empty(status: u16, reason: &'static str) -> Self {
        Self {
            status,
            reason,
            json_body: None,
            text_body: None,
        }
    }

    pub fn json(status: u16, reason: &'static str, body: Vec<u8>) -> Self {
        Self {
            status,
            reason,
            json_body: Some(body),
            text_body: None,
        }
    }

    pub fn text(status: u16, reason: &'static str, body: &'static str) -> Self {
        Self {
            status,
            reason,
            json_body: None,
            text_body: Some(body),
        }
    }
}

impl TransferManager {
    pub fn new(settings: Arc<SharedSettings>) -> Arc<Self> {
        Arc::new(Self {
            state: Mutex::new(ManagerState {
                session: None,
                rate_limiter: RateLimiter::new(),
                disk_reserve: DISK_SAFETY_RESERVE_BYTES,
                idle_timeout: SESSION_IDLE_TIMEOUT,
            }),
            slot_cv: Condvar::new(),
            settings,
            rng: SystemRandom::new(),
            event_cb: Arc::new(Mutex::new(None)),
        })
    }

    pub fn set_event_callback(&self, cb: impl Fn(TransferEvent) + Send + Sync + 'static) {
        if let Ok(mut g) = self.event_cb.lock() {
            *g = Some(Box::new(cb));
        }
    }

    fn emit(&self, ev: TransferEvent) {
        if let Ok(g) = self.event_cb.lock()
            && let Some(cb) = g.as_ref()
        {
            cb(ev);
        }
    }

    pub fn cleanup_startup_parts(&self) {
        if let Ok(dir) = self.settings.ensure_receive_dir() {
            let n = cleanup_stale_part_files(&dir);
            if n > 0 {
                log::info(&format!(
                    "removed {n} leftover .dropit-part file(s) from {}",
                    dir.display()
                ));
            }
        }
    }

    pub fn shutdown_cancel_and_cleanup(&self) {
        let to_remove: Vec<PathBuf>;
        let had_session: bool;
        {
            let Ok(mut st) = self.state.lock() else {
                return;
            };
            if let Some(sess) = st.session.take() {
                sess.cancelled.store(true, Ordering::Release);
                to_remove = sess.part_paths.into_iter().collect();
                had_session = true;
            } else {
                to_remove = Vec::new();
                had_session = false;
            }
            self.slot_cv.notify_all();
        }
        for p in to_remove {
            let _ = fs::remove_file(&p);
        }
        if had_session {
            self.emit(TransferEvent::KeepAwake(false));
        }
    }

    fn random_hex(&self, num_bytes: usize) -> Result<String, String> {
        let mut buf = vec![0u8; num_bytes];
        self.rng
            .fill(&mut buf)
            .map_err(|_| "CSPRNG failure".to_string())?;
        Ok(hex_encode_lower(&buf))
    }

    /// Expires the active session if idle past `idle_timeout`.
    /// Must be called with `ManagerState` unlocked (or returns events/paths to clean up outside lock).
    fn reap_if_expired(&self) {
        let expired: Option<(Vec<PathBuf>, String)> = {
            let Ok(mut st) = self.state.lock() else {
                return;
            };
            let timeout = st.idle_timeout;
            let should_expire = st
                .session
                .as_ref()
                .map(|s| s.last_progress.elapsed() >= timeout)
                .unwrap_or(false);
            if should_expire {
                if let Some(sess) = st.session.take() {
                    sess.cancelled.store(true, Ordering::Release);
                    let paths = sess.part_paths.into_iter().collect();
                    let alias = sess.sender_alias;
                    self.slot_cv.notify_all();
                    Some((paths, alias))
                } else {
                    None
                }
            } else {
                None
            }
        };

        if let Some((paths, alias)) = expired {
            for p in paths {
                let _ = fs::remove_file(&p);
            }
            log::warn(&format!("transfer session from {alias:?} expired after inactivity; partial files deleted"));
            self.emit(TransferEvent::KeepAwake(false));
            self.emit(TransferEvent::StatusChanged(self.idle_status_label()));
            self.emit(TransferEvent::NotifyFailure {
                message: "Transfer timed out and partial files were deleted.".to_string(),
            });
        }
    }

    fn idle_status_label(&self) -> String {
        if self.settings.is_paused() {
            "Paused".to_string()
        } else if let Some(new_port) = self.settings.restart_needed_for_port() {
            format!(
                "Listening (port {}, restart for {new_port})",
                self.settings.bound_port
            )
        } else {
            format!("Listening (port {})", self.settings.bound_port)
        }
    }

    #[cfg(test)]
    pub fn handle_prepare_upload(
        self: &Arc<Self>,
        sender_ip: IpAddr,
        query: Option<&str>,
        body: &[u8],
    ) -> HttpReply {
        self.handle_prepare_upload_with_cert(sender_ip, query, body, None)
    }

    /// Handles `POST /api/localsend/v2/prepare-upload` with optional mTLS client cert fingerprint.
    pub fn handle_prepare_upload_with_cert(
        self: &Arc<Self>,
        sender_ip: IpAddr,
        query: Option<&str>,
        body: &[u8],
        client_fingerprint: Option<&str>,
    ) -> HttpReply {
        self.reap_if_expired();

        if self.settings.is_paused() {
            log::info(&format!("prepare-upload rejected from {sender_ip}: receiving paused"));
            return HttpReply::text(403, "Forbidden", "Receiving is paused");
        }

        let norm_fp = client_fingerprint
            .map(str::trim)
            .filter(|s| parse_sha256_hex(s).is_some())
            .map(|s| s.to_ascii_uppercase());

        // 1. Blocked fingerprints are ALWAYS denied 403, even with the current or new PIN.
        if let Some(ref fp) = norm_fp
            && self.settings.is_blocked_sender(fp)
        {
            log::warn(&format!("prepare-upload rejected: blocked sender {} ({sender_ip})", &fp[..8]));
            return HttpReply::text(403, "Forbidden", "Device is blocked. Pair again to send.");
        }

        // 2. Trusted mutual-TLS CircleDrop senders bypass PIN completely.
        let trusted_mtls = norm_fp
            .as_deref()
            .map(|fp| self.settings.is_trusted_sender(fp))
            .unwrap_or(false);

        if !trusted_mtls {
            let now = Instant::now();
            {
                let Ok(mut st) = self.state.lock() else {
                    return HttpReply::text(500, "Internal Server Error", "State error");
                };
                if st.rate_limiter.is_locked(sender_ip, now) {
                    log::warn(&format!("prepare-upload rate limited (429) for {sender_ip}"));
                    return HttpReply::text(429, "Too Many Requests", "Too many invalid PIN attempts");
                }
            }

            // Never log the supplied or expected PIN.
            let expected_pin = self.settings.pin();
            let supplied_pin = http::query_param(query, "pin");
            match supplied_pin {
                None => {
                    log::info(&format!("prepare-upload from {sender_ip} requires PIN (401)"));
                    return HttpReply::text(401, "Unauthorized", "PIN required");
                }
                Some(ref p) if p.is_empty() => {
                    log::info(&format!("prepare-upload from {sender_ip} sent empty PIN (401)"));
                    return HttpReply::text(401, "Unauthorized", "PIN required");
                }
                Some(ref p) if !secret_eq(p, &expected_pin) => {
                    let locked_now = {
                        let Ok(mut st) = self.state.lock() else {
                            return HttpReply::text(500, "Internal Server Error", "State error");
                        };
                        st.rate_limiter.record_failure(sender_ip, now);
                        st.rate_limiter.is_locked(sender_ip, now)
                    };
                    if locked_now {
                        log::warn(&format!(
                            "invalid PIN from {sender_ip}; rate limit triggered (429 for 5 minutes)"
                        ));
                        return HttpReply::text(429, "Too Many Requests", "Too many invalid PIN attempts");
                    }
                    log::warn(&format!("invalid PIN from {sender_ip} (401)"));
                    return HttpReply::text(401, "Unauthorized", "Invalid PIN");
                }
                Some(_) => {
                    if let Ok(mut st) = self.state.lock() {
                        st.rate_limiter.record_success(sender_ip, now);
                    }
                }
            }
        }

        // Validate JSON metadata.
        let req: PrepareUploadRequest = match serde_json::from_slice(body) {
            Ok(r) => r,
            Err(e) => {
                log::warn(&format!("invalid prepare-upload JSON from {sender_ip}: {e}"));
                return HttpReply::text(400, "Bad Request", "Invalid JSON");
            }
        };

        if req.files.is_empty() {
            log::info(&format!(
                "prepare-upload from {:?} ({sender_ip}) had 0 files (204)",
                req.info.alias
            ));
            return HttpReply::empty(204, "No Content");
        }

        if req.files.len() > MAX_FILES_PER_SESSION {
            log::warn(&format!(
                "prepare-upload from {:?} ({sender_ip}) exceeded file limit ({} > {MAX_FILES_PER_SESSION})",
                req.info.alias,
                req.files.len()
            ));
            return HttpReply::text(400, "Bad Request", "Too many files in session");
        }

        // Ensure receive directory exists and is writable.
        let receive_dir = match self.settings.ensure_receive_dir() {
            Ok(d) => d,
            Err(e) => {
                log::error(&format!("cannot prepare upload: {e}"));
                return HttpReply::text(500, "Internal Server Error", "Receive folder unavailable");
            }
        };

        // Sanitise every filename and calculate total bytes + validate optional sha256.
        let mut total_bytes: u64 = 0;
        let mut slots = HashMap::with_capacity(req.files.len());
        let mut response_tokens = HashMap::with_capacity(req.files.len());

        for (map_key, meta) in req.files {
            if map_key.is_empty() || meta.id != map_key {
                return HttpReply::text(400, "Bad Request", "Invalid file id");
            }
            let Some(safe_name) = sanitize_filename(&meta.file_name) else {
                log::warn(&format!(
                    "rejected unsafe filename from {:?} ({sender_ip})",
                    req.info.alias
                ));
                return HttpReply::text(400, "Bad Request", "Invalid filename");
            };
            let expected_sha256 = match meta.sha256.as_deref() {
                None | Some("") => None,
                Some(h) => match parse_sha256_hex(h) {
                    Some(d) => Some(d),
                    None => {
                        return HttpReply::text(400, "Bad Request", "Invalid sha256 hash");
                    }
                },
            };
            total_bytes = match total_bytes.checked_add(meta.size) {
                Some(v) => v,
                None => return HttpReply::text(400, "Bad Request", "Invalid total file size"),
            };
            let token = match self.random_hex(16) {
                Ok(t) => t,
                Err(e) => {
                    log::error(&e);
                    return HttpReply::text(500, "Internal Server Error", "RNG error");
                }
            };
            response_tokens.insert(map_key.clone(), token.clone());
            slots.insert(
                map_key,
                FileSlot {
                    safe_name,
                    expected_size: meta.size,
                    expected_sha256,
                    token,
                    state: FileState::Pending,
                    part_path: None,
                },
            );
        }

        // Check free disk space with safety reserve before accepting.
        let reserve = self
            .state
            .lock()
            .map(|s| s.disk_reserve)
            .unwrap_or(DISK_SAFETY_RESERVE_BYTES);
        match available_disk_bytes(&receive_dir) {
            Ok(free) => {
                if total_bytes.saturating_add(reserve) > free {
                    log::warn(&format!(
                        "rejecting transfer from {:?} ({sender_ip}): insufficient disk space (need {} + reserve {}, free {})",
                        req.info.alias, total_bytes, reserve, free
                    ));
                    return HttpReply::text(500, "Internal Server Error", "Insufficient disk space");
                }
            }
            Err(e) => {
                log::warn(&format!("could not query free disk space: {e}"));
                return HttpReply::text(500, "Internal Server Error", "Disk space check failed");
            }
        }

        let session_id = match self.random_hex(16) {
            Ok(id) => id,
            Err(e) => {
                log::error(&e);
                return HttpReply::text(500, "Internal Server Error", "RNG error");
            }
        };

        let file_count = slots.len();
        let sender_alias = sanitize_display_text(&req.info.alias, "Device");

        {
            let Ok(mut st) = self.state.lock() else {
                return HttpReply::text(500, "Internal Server Error", "State error");
            };
            if st.session.is_some() {
                log::info(&format!(
                    "prepare-upload from {:?} ({sender_ip}) blocked by active session (409)",
                    sender_alias
                ));
                return HttpReply::text(409, "Conflict", "Blocked by another session");
            }
            st.session = Some(ActiveSession {
                id: session_id.clone(),
                sender_ip,
                bound_fingerprint: norm_fp.clone(),
                sender_alias: sender_alias.clone(),
                receive_dir,
                files: slots,
                last_progress: Instant::now(),
                cancelled: Arc::new(AtomicBool::new(false)),
                active_uploads: 0,
                completed_files: 0,
                failed_files: 0,
                bytes_completed: 0,
                total_files: file_count,
                total_bytes,
                part_paths: HashSet::new(),
                finalized: false,
            });
        }

        if trusted_mtls && let Some(ref fp) = norm_fp {
            self.settings.touch_trusted_sender(fp, &sender_alias);
        }

        log::info(&format!(
            "accepted transfer session from {:?} ({sender_ip}): {file_count} file(s), {} total",
            sender_alias,
            format_bytes(total_bytes)
        ));

        self.emit(TransferEvent::KeepAwake(true));
        self.emit(TransferEvent::StatusChanged(format!(
            "Receiving (0/{file_count})..."
        )));
        self.spawn_idle_watchdog(session_id.clone());

        let resp = PrepareUploadResponse {
            session_id,
            files: response_tokens,
        };
        match serde_json::to_vec(&resp) {
            Ok(json) => HttpReply::json(200, "OK", json),
            Err(_) => HttpReply::text(500, "Internal Server Error", "Serialization error"),
        }
    }

    fn spawn_idle_watchdog(self: &Arc<Self>, session_id: String) {
        let mgr = Arc::clone(self);
        let _ = thread::Builder::new()
            .name("dropit-sess-wd".into())
            .spawn(move || {
                loop {
                    let wait = {
                        let Ok(st) = mgr.state.lock() else {
                            return;
                        };
                        let Some(sess) = st.session.as_ref() else {
                            return;
                        };
                        if sess.id != session_id {
                            return;
                        }
                        let elapsed = sess.last_progress.elapsed();
                        if elapsed >= st.idle_timeout {
                            Duration::ZERO
                        } else {
                            st.idle_timeout - elapsed
                        }
                    };
                    if wait.is_zero() {
                        mgr.reap_if_expired();
                        return;
                    }
                    thread::sleep(wait.min(Duration::from_secs(5)));
                }
            });
    }

    #[cfg(test)]
    pub fn handle_upload(
        self: &Arc<Self>,
        sender_ip: IpAddr,
        query: Option<&str>,
        head: &RequestHead,
        reader: &mut impl BufRead,
    ) -> HttpReply {
        self.handle_upload_with_cert(sender_ip, query, head, reader, None)
    }

    /// Streams directly to a `.dropit-part` file with a fixed 64 KiB buffer.
    /// Enforces both sender IP AND bound TLS client certificate fingerprint.
    pub fn handle_upload_with_cert(
        self: &Arc<Self>,
        sender_ip: IpAddr,
        query: Option<&str>,
        head: &RequestHead,
        reader: &mut impl BufRead,
        client_fingerprint: Option<&str>,
    ) -> HttpReply {
        self.reap_if_expired();

        let norm_fp = client_fingerprint
            .map(str::trim)
            .filter(|s| parse_sha256_hex(s).is_some())
            .map(|s| s.to_ascii_uppercase());
        if let Some(ref fp) = norm_fp
            && self.settings.is_blocked_sender(fp)
        {
            return HttpReply::text(403, "Forbidden", "Device is blocked. Pair again to send.");
        }

        let (Some(session_id), Some(file_id), Some(token)) = (
            http::query_param(query, "sessionId"),
            http::query_param(query, "fileId"),
            http::query_param(query, "token"),
        ) else {
            return HttpReply::text(400, "Bad Request", "Missing parameters");
        };

        if session_id.is_empty() || file_id.is_empty() || token.is_empty() {
            return HttpReply::text(400, "Bad Request", "Missing parameters");
        }

        // Validate session, source binding, fileId, token and Pending state BEFORE
        // checking slot capacity so invalid uploads return 403 immediately and full
        // slots fail fast with 503 instead of parking a worker thread.
        let (receive_dir, safe_name, expected_size, expected_sha256, cancel_flag, sender_alias) = {
            let Ok(mut st) = self.state.lock() else {
                return HttpReply::text(500, "Internal Server Error", "State error");
            };

            let Some(sess) = st.session.as_mut() else {
                return HttpReply::text(403, "Forbidden", "No active session");
            };
            if sess.cancelled.load(Ordering::Acquire) {
                return HttpReply::text(403, "Forbidden", "Session cancelled");
            }
            if !secret_eq(&sess.id, &session_id) {
                return HttpReply::text(409, "Conflict", "Blocked by another session");
            }
            if sess.sender_ip != sender_ip {
                log::warn(&format!("upload rejected: sender IP mismatch ({sender_ip})"));
                return HttpReply::text(403, "Forbidden", "Invalid IP address");
            }
            if let Some(ref bound_fp) = sess.bound_fingerprint {
                let ok = norm_fp
                    .as_deref()
                    .map(|fp| secret_eq(bound_fp, fp))
                    .unwrap_or(false);
                if !ok {
                    log::warn(&format!("upload rejected: client certificate mismatch ({sender_ip})"));
                    return HttpReply::text(403, "Forbidden", "Client certificate mismatch");
                }
            }

            let Some(slot) = sess.files.get_mut(&file_id) else {
                return HttpReply::text(403, "Forbidden", "Unknown file id");
            };
            if !secret_eq(&slot.token, &token) {
                log::warn(&format!("upload rejected: invalid token from {sender_ip}"));
                return HttpReply::text(403, "Forbidden", "Invalid token");
            }
            if slot.state != FileState::Pending {
                return HttpReply::text(403, "Forbidden", "Token already used");
            }
            if sess.active_uploads >= MAX_PARALLEL_UPLOADS {
                return HttpReply::text(503, "Service Unavailable", "Upload slots busy. Try again shortly.");
            }

            slot.state = FileState::Uploading;
            sess.active_uploads += 1;
            sess.last_progress = Instant::now();
            (
                sess.receive_dir.clone(),
                slot.safe_name.clone(),
                slot.expected_size,
                slot.expected_sha256,
                Arc::clone(&sess.cancelled),
                sess.sender_alias.clone(),
            )
        };

        // If Content-Length is provided and doesn't match declared size, fail fast without writing.
        if let Some(cl) = head.content_length
            && cl != expected_size
        {
            log::warn(&format!(
                "upload rejected for {safe_name:?} from {sender_alias:?}: Content-Length {cl} != declared size {expected_size}"
            ));
            self.finish_file_failure(&session_id, &file_id, None, "size mismatch");
            return HttpReply::text(400, "Bad Request", "Size mismatch");
        }

        let part_id = match self.random_hex(12) {
            Ok(s) => s,
            Err(e) => {
                self.finish_file_failure(&session_id, &file_id, None, &e);
                return HttpReply::text(500, "Internal Server Error", "RNG error");
            }
        };

        let (part_path, mut part_file) = match create_part_file(&receive_dir, &part_id) {
            Ok(v) => v,
            Err(e) => {
                log::error(&format!("failed to create .dropit-part file: {e}"));
                self.finish_file_failure(&session_id, &file_id, None, "disk error");
                return HttpReply::text(500, "Internal Server Error", "Failed to create temp file");
            }
        };

        // Track part path for cleanup on cancel/timeout/Quit.
        {
            if let Ok(mut st) = self.state.lock()
                && let Some(sess) = st.session.as_mut()
                && sess.id == session_id
            {
                sess.part_paths.insert(part_path.clone());
                if let Some(slot) = sess.files.get_mut(&file_id) {
                    slot.part_path = Some(part_path.clone());
                }
            }
        }

        // Stream directly to disk while hashing incrementally.
        let mut hasher = Context::new(&SHA256);
        let mut last_touch = Instant::now();
        let stream_res = http::stream_body_to_sink(
            reader,
            head,
            expected_size,
            &cancel_flag,
            |chunk| {
                part_file.write_all(chunk)?;
                hasher.update(chunk);
                if last_touch.elapsed() >= Duration::from_secs(1) {
                    self.touch_progress(&session_id);
                    last_touch = Instant::now();
                }
                Ok(())
            },
        );

        let received_bytes = match stream_res {
            Ok(n) => n,
            Err(BodyError::TooLarge) => {
                drop(part_file);
                self.finish_file_failure(&session_id, &file_id, Some(&part_path), "exceeded declared size");
                log::warn(&format!("upload exceeded declared size ({expected_size} B)"));
                return HttpReply::text(400, "Bad Request", "Exceeded declared size");
            }
            Err(BodyError::Cancelled) => {
                drop(part_file);
                self.finish_file_failure(&session_id, &file_id, Some(&part_path), "cancelled");
                log::info("upload cancelled");
                return HttpReply::text(403, "Forbidden", "Session cancelled");
            }
            Err(BodyError::Malformed) | Err(BodyError::Io) => {
                drop(part_file);
                self.finish_file_failure(&session_id, &file_id, Some(&part_path), "interrupted upload");
                log::warn("upload interrupted or malformed");
                return HttpReply::text(400, "Bad Request", "Incomplete or malformed upload");
            }
        };

        if let Err(e) = part_file.flush().and_then(|()| part_file.sync_data()) {
            drop(part_file);
            self.finish_file_failure(&session_id, &file_id, Some(&part_path), "disk flush failed");
            log::error(&format!("failed to flush partial file: {}", e.kind()));
            return HttpReply::text(500, "Internal Server Error", "Disk write failed");
        }
        drop(part_file);

        // Verify exact byte count.
        if received_bytes != expected_size {
            self.finish_file_failure(&session_id, &file_id, Some(&part_path), "size mismatch");
            log::warn(&format!(
                "upload size mismatch: received {received_bytes} B, expected {expected_size} B"
            ));
            return HttpReply::text(400, "Bad Request", "Size mismatch");
        }

        // Verify optional SHA-256 checksum (422 on mismatch per LocalSend v2 spec).
        if let Some(expected_hash) = expected_sha256 {
            let actual_digest = hasher.finish();
            let actual_arr: [u8; 32] = match actual_digest.as_ref().try_into() {
                Ok(a) => a,
                Err(_) => {
                    self.finish_file_failure(&session_id, &file_id, Some(&part_path), "hash error");
                    return HttpReply::text(500, "Internal Server Error", "Checksum error");
                }
            };
            if !digest_eq(&actual_arr, &expected_hash) {
                self.finish_file_failure(&session_id, &file_id, Some(&part_path), "sha256 mismatch");
                log::warn("upload sha256 mismatch (422)");
                return HttpReply::text(422, "Unprocessable Entity", "Checksum mismatch");
            }
        }

        // Re-check cancel right before atomic commit.
        if cancel_flag.load(Ordering::Acquire) {
            self.finish_file_failure(&session_id, &file_id, Some(&part_path), "cancelled");
            return HttpReply::text(403, "Forbidden", "Session cancelled");
        }

        // Atomically rename without overwriting any existing file.
        let final_path = match commit_no_overwrite(&receive_dir, &part_path, &safe_name) {
            Ok(p) => p,
            Err(e) => {
                self.finish_file_failure(&session_id, &file_id, Some(&part_path), "rename failed");
                log::error(&format!("failed to finalize received file: {}", e.kind()));
                return HttpReply::text(500, "Internal Server Error", "Failed to save file");
            }
        };

        let _final_name = final_path
            .file_name()
            .map(|n| n.to_string_lossy().to_string())
            .unwrap_or_else(|| safe_name.clone());

        log::info(&format!("received file ({}) [ok]", format_bytes(received_bytes)));

        self.finish_file_success(&session_id, &file_id, &part_path, received_bytes);
        HttpReply::empty(200, "OK")
    }

    /// Handles `POST /api/localsend/v2/cancel?sessionId=...`.
    #[cfg(test)]
    pub fn handle_cancel(&self, sender_ip: IpAddr, query: Option<&str>) -> HttpReply {
        self.handle_cancel_with_cert(sender_ip, query, None)
    }

    pub fn handle_cancel_with_cert(
        &self,
        sender_ip: IpAddr,
        query: Option<&str>,
        client_fingerprint: Option<&str>,
    ) -> HttpReply {
        let Some(session_id) = http::query_param(query, "sessionId") else {
            return HttpReply::text(400, "Bad Request", "Missing sessionId");
        };

        let norm_fp = client_fingerprint
            .map(str::trim)
            .filter(|s| parse_sha256_hex(s).is_some())
            .map(|s| s.to_ascii_uppercase());
        if let Some(ref fp) = norm_fp
            && self.settings.is_blocked_sender(fp)
        {
            return HttpReply::text(403, "Forbidden", "Device is blocked. Pair again to send.");
        }

        let cancelled_info: Option<(Vec<PathBuf>, String)> = {
            let Ok(mut st) = self.state.lock() else {
                return HttpReply::text(500, "Internal Server Error", "State error");
            };
            let matches = st
                .session
                .as_ref()
                .map(|s| {
                    if !secret_eq(&s.id, &session_id) || s.sender_ip != sender_ip {
                        return false;
                    }
                    if let Some(ref bound_fp) = s.bound_fingerprint {
                        norm_fp
                            .as_deref()
                            .map(|fp| secret_eq(bound_fp, fp))
                            .unwrap_or(false)
                    } else {
                        true
                    }
                })
                .unwrap_or(false);
            if !matches {
                return HttpReply::empty(200, "OK");
            }
            if let Some(sess) = st.session.take() {
                sess.cancelled.store(true, Ordering::Release);
                let paths = sess.part_paths.into_iter().collect();
                let alias = sess.sender_alias;
                self.slot_cv.notify_all();
                Some((paths, alias))
            } else {
                None
            }
        };

        if let Some((paths, alias)) = cancelled_info {
            for p in paths {
                let _ = fs::remove_file(&p);
            }
            log::info(&format!("transfer session from {alias:?} cancelled by sender; partial files deleted"));
            self.emit(TransferEvent::KeepAwake(false));
            self.emit(TransferEvent::StatusChanged(self.idle_status_label()));
            self.emit(TransferEvent::NotifyFailure {
                message: format!("Transfer from {alias} was cancelled."),
            });
        }

        HttpReply::empty(200, "OK")
    }

    fn touch_progress(&self, session_id: &str) {
        if let Ok(mut st) = self.state.lock()
            && let Some(sess) = st.session.as_mut()
            && sess.id == session_id
        {
            sess.last_progress = Instant::now();
        }
    }

    fn finish_file_success(
        &self,
        session_id: &str,
        file_id: &str,
        part_path: &Path,
        bytes: u64,
    ) {
        let mut status_update: Option<String> = None;
        let mut finished_event: Option<TransferEvent> = None;

        {
            let Ok(mut st) = self.state.lock() else {
                return;
            };
            if let Some(sess) = st.session.as_mut()
                && sess.id == session_id
            {
                sess.active_uploads = sess.active_uploads.saturating_sub(1);
                sess.completed_files += 1;
                sess.bytes_completed += bytes;
                sess.last_progress = Instant::now();
                sess.part_paths.remove(part_path);
                if let Some(slot) = sess.files.get_mut(file_id) {
                    slot.state = FileState::Completed;
                    slot.part_path = None;
                }
                let done = sess.completed_files + sess.failed_files;
                if done >= sess.total_files && !sess.finalized {
                    sess.finalized = true;
                    let completed = sess.completed_files;
                    let failed = sess.failed_files;
                    let total_bytes = sess.bytes_completed;
                    let alias = sess.sender_alias.clone();
                    st.session = None;
                    finished_event = Some(if failed == 0 {
                        TransferEvent::NotifySuccess {
                            files: completed,
                            bytes: total_bytes,
                            sender_alias: alias,
                        }
                    } else {
                        TransferEvent::NotifyFailure {
                            message: format!(
                                "Transfer finished with errors: {completed} saved, {failed} failed ({}).",
                                format_bytes(total_bytes)
                            ),
                        }
                    });
                } else {
                    status_update = Some(format!("Receiving ({done}/{})...", sess.total_files));
                }
                self.slot_cv.notify_all();
            }
        }

        if let Some(ev) = finished_event {
            self.emit(TransferEvent::KeepAwake(false));
            self.emit(TransferEvent::StatusChanged(self.idle_status_label()));
            self.emit(ev);
        } else if let Some(s) = status_update {
            self.emit(TransferEvent::StatusChanged(s));
        }
    }

    fn finish_file_failure(
        &self,
        session_id: &str,
        file_id: &str,
        part_path: Option<&Path>,
        _reason: &str,
    ) {
        if let Some(p) = part_path {
            let _ = fs::remove_file(p);
        }

        let mut finished_event: Option<TransferEvent> = None;
        {
            let Ok(mut st) = self.state.lock() else {
                return;
            };
            if let Some(sess) = st.session.as_mut()
                && sess.id == session_id
            {
                sess.active_uploads = sess.active_uploads.saturating_sub(1);
                sess.failed_files += 1;
                sess.last_progress = Instant::now();
                if let Some(p) = part_path {
                    sess.part_paths.remove(p);
                }
                if let Some(slot) = sess.files.get_mut(file_id) {
                    slot.state = FileState::Failed;
                    slot.part_path = None;
                }
                let done = sess.completed_files + sess.failed_files;
                if done >= sess.total_files && sess.active_uploads == 0 && !sess.finalized {
                    sess.finalized = true;
                    let completed = sess.completed_files;
                    let failed = sess.failed_files;
                    let total_bytes = sess.bytes_completed;
                    st.session = None;
                    finished_event = Some(TransferEvent::NotifyFailure {
                        message: format!(
                            "Transfer failed ({completed} saved, {failed} failed, {}).",
                            format_bytes(total_bytes)
                        ),
                    });
                }
                self.slot_cv.notify_all();
            }
        }

        if let Some(ev) = finished_event {
            self.emit(TransferEvent::KeepAwake(false));
            self.emit(TransferEvent::StatusChanged(self.idle_status_label()));
            self.emit(ev);
        }
    }
}

pub fn format_bytes(bytes: u64) -> String {
    const KIB: f64 = 1024.0;
    const MIB: f64 = 1024.0 * 1024.0;
    const GIB: f64 = 1024.0 * 1024.0 * 1024.0;
    let b = bytes as f64;
    if b >= GIB {
        format!("{:.2} GiB", b / GIB)
    } else if b >= MIB {
        format!("{:.2} MiB", b / MIB)
    } else if b >= KIB {
        format!("{:.1} KiB", b / KIB)
    } else {
        format!("{bytes} B")
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::config::AppConfig;
    use crate::http::read_request_head;
    use ring::digest::digest;
    use std::io::Cursor;
    use std::net::Ipv4Addr;
    use std::time::{SystemTime, UNIX_EPOCH};

    fn setup(tag: &str) -> (PathBuf, Arc<SharedSettings>, Arc<TransferManager>) {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let root = std::env::temp_dir().join(format!("dropit_mgr_{tag}_{nanos}"));
        let recv = root.join("recv");
        fs::create_dir_all(&recv).unwrap();
        let cfg = AppConfig {
            port: 53317,
            device_name: "Test Laptop".to_string(),
            receive_folder: recv.to_string_lossy().to_string(),
            pin: "123456".to_string(),
            start_with_windows: false,
            notifications: true,
            explorer_context_menu: false,
            paired_devices: Vec::new(),
            trusted_senders: Vec::new(),
            blocked_fingerprints: Vec::new(),
        };
        let settings = Arc::new(SharedSettings::new(
            cfg,
            None,
            root.join("config.json"),
            recv.clone(),
            53317,
        ));
        let mgr = TransferManager::new(settings.clone());
        // Lower reserve in unit tests so small temp drives never fail artificially.
        mgr.state.lock().unwrap().disk_reserve = 0;
        (root, settings, mgr)
    }

    fn prepare_json(file_id: &str, name: &str, size: u64, sha256: Option<&str>) -> Vec<u8> {
        let sha = match sha256 {
            Some(s) => format!(r#","sha256":"{s}""#),
            None => String::new(),
        };
        format!(
            r#"{{"info":{{"alias":"Phone","version":"2.0"}},"files":{{"{file_id}":{{"id":"{file_id}","fileName":"{name}","size":{size},"fileType":"application/octet-stream"{sha}}}}}}}"#
        )
        .into_bytes()
    }

    fn do_upload(
        mgr: &Arc<TransferManager>,
        ip: IpAddr,
        session_id: &str,
        file_id: &str,
        token: &str,
        body: &[u8],
        declared_cl: Option<u64>,
    ) -> HttpReply {
        let cl = declared_cl.unwrap_or(body.len() as u64);
        let raw = format!(
            "POST /api/localsend/v2/upload?sessionId={session_id}&fileId={file_id}&token={token} HTTP/1.1\r\nHost: localhost\r\nContent-Length: {cl}\r\n\r\n"
        );
        let mut combined = raw.into_bytes();
        combined.extend_from_slice(body);
        let (head, mut reader) = read_request_head(Cursor::new(combined)).unwrap();
        mgr.handle_upload(ip, head.query.as_deref(), &head, &mut reader)
    }

    fn parse_prepare_resp(reply: HttpReply) -> (String, HashMap<String, String>) {
        assert_eq!(reply.status, 200);
        let v: serde_json::Value = serde_json::from_slice(&reply.json_body.unwrap()).unwrap();
        let sid = v["sessionId"].as_str().unwrap().to_string();
        let files = v["files"]
            .as_object()
            .unwrap()
            .iter()
            .map(|(k, v)| (k.clone(), v.as_str().unwrap().to_string()))
            .collect();
        (sid, files)
    }

    #[test]
    fn pin_required_wrong_pin_and_rate_limit() {
        let (root, _, mgr) = setup("ratelimit");
        let ip = IpAddr::V4(Ipv4Addr::new(192, 168, 1, 50));
        let body = prepare_json("f1", "a.txt", 3, None);

        // Missing PIN -> 401
        assert_eq!(mgr.handle_prepare_upload(ip, None, &body).status, 401);
        // 4 wrong PINs -> 401, 5th wrong PIN -> 429
        for _ in 0..4 {
            assert_eq!(mgr.handle_prepare_upload(ip, Some("pin=000000"), &body).status, 401);
        }
        assert_eq!(mgr.handle_prepare_upload(ip, Some("pin=000000"), &body).status, 429);
        // Even correct PIN is blocked while locked out.
        assert_eq!(mgr.handle_prepare_upload(ip, Some("pin=123456"), &body).status, 429);

        // Different IP is still allowed until global limit is hit.
        let ip2 = IpAddr::V4(Ipv4Addr::new(192, 168, 1, 51));
        assert_eq!(mgr.handle_prepare_upload(ip2, Some("pin=123456"), &body).status, 200);

        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn second_session_gets_409_and_cancel_cleans_up() {
        let (root, _, mgr) = setup("conflict_cancel");
        let ip = IpAddr::V4(Ipv4Addr::new(10, 0, 0, 5));
        let body = prepare_json("f1", "video.mp4", 10, None);

        let (sid, _) = parse_prepare_resp(mgr.handle_prepare_upload(ip, Some("pin=123456"), &body));
        assert_eq!(mgr.handle_prepare_upload(ip, Some("pin=123456"), &body).status, 409);

        let q = format!("sessionId={sid}");
        assert_eq!(mgr.handle_cancel(ip, Some(&q)).status, 200);
        // After cancel, a new session is allowed immediately.
        assert_eq!(mgr.handle_prepare_upload(ip, Some("pin=123456"), &body).status, 200);

        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn mtls_trusted_blocked_unknown_and_token_binding() {
        let (root, settings, mgr) = setup("mtls_trust");
        let ip = IpAddr::V4(Ipv4Addr::new(192, 168, 1, 4));
        let other_ip = IpAddr::V4(Ipv4Addr::new(192, 168, 1, 8));
        let fp_phone = "AA".repeat(32);
        let fp_other = "BB".repeat(32);
        let body = prepare_json("f1", "a.bin", 4, None);

        settings.trust_sender(&fp_phone, "Phone").unwrap();
        let (sid, files) = parse_prepare_resp(mgr.handle_prepare_upload_with_cert(ip, None, &body, Some(&fp_phone)));

        let raw_hdr = format!(
            "POST /api/localsend/v2/upload?sessionId={sid}&fileId=f1&token={} HTTP/1.1\r\nHost: localhost\r\nContent-Length: 4\r\n\r\n",
            files["f1"]
        );
        let mut pkt = raw_hdr.into_bytes();
        pkt.extend_from_slice(b"1234");
        let (head, mut r1) = read_request_head(Cursor::new(pkt.clone())).unwrap();
        assert_eq!(mgr.handle_upload_with_cert(ip, head.query.as_deref(), &head, &mut r1, Some(&fp_other)).status, 403);
        let (head2, mut r2) = read_request_head(Cursor::new(pkt.clone())).unwrap();
        assert_eq!(mgr.handle_upload_with_cert(ip, head2.query.as_deref(), &head2, &mut r2, None).status, 403);
        let (head3, mut r3) = read_request_head(Cursor::new(pkt.clone())).unwrap();
        assert_eq!(mgr.handle_upload_with_cert(other_ip, head3.query.as_deref(), &head3, &mut r3, Some(&fp_phone)).status, 403);
        let (head4, mut r4) = read_request_head(Cursor::new(pkt)).unwrap();
        assert_eq!(mgr.handle_upload_with_cert(ip, head4.query.as_deref(), &head4, &mut r4, Some(&fp_phone)).status, 200);

        let new_pin = settings.forget_trusted_sender_and_regen_pin(&fp_phone).unwrap();
        assert_eq!(mgr.handle_prepare_upload_with_cert(ip, Some(&format!("pin={new_pin}")), &body, Some(&fp_phone)).status, 403);
        assert_eq!(mgr.handle_prepare_upload_with_cert(ip, Some("pin=123456"), &body, Some(&fp_phone)).status, 403);
        assert_eq!(mgr.handle_cancel_with_cert(ip, Some(&format!("sessionId={sid}")), Some(&fp_phone)).status, 403);

        assert_eq!(mgr.handle_prepare_upload_with_cert(ip, Some("pin=123456"), &body, Some(&fp_other)).status, 401);
        let (sid2, _) = parse_prepare_resp(mgr.handle_prepare_upload_with_cert(ip, Some(&format!("pin={new_pin}")), &body, Some(&fp_other)));
        let _ = mgr.handle_cancel_with_cert(ip, Some(&format!("sessionId={sid2}")), Some(&fp_other));

        // Cert rotation (new fp claiming same alias) rejected without PIN/re-pair.
        assert_eq!(mgr.handle_prepare_upload_with_cert(ip, None, &body, Some(&fp_other)).status, 401);
        // Official LocalSend (no client cert) with NEW PIN works.
        assert_eq!(mgr.handle_prepare_upload_with_cert(ip, Some(&format!("pin={new_pin}")), &body, None).status, 200);

        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn sha256_mismatch_size_mismatch_and_interrupted_upload() {
        let (root, _, mgr) = setup("checks");
        let recv = root.join("recv");
        let ip = IpAddr::V4(Ipv4Addr::new(10, 0, 0, 6));

        // SHA-256 mismatch -> 422, no file saved, no .dropit-part left.
        let bad_hash = "00".repeat(32);
        let body = prepare_json("f1", "bad.bin", 5, Some(&bad_hash));
        let (sid, files) = parse_prepare_resp(mgr.handle_prepare_upload(ip, Some("pin=123456"), &body));
        let r = do_upload(&mgr, ip, &sid, "f1", &files["f1"], b"hello", None);
        assert_eq!(r.status, 422);
        assert_eq!(fs::read_dir(&recv).unwrap().count(), 0);

        // Interrupted upload (Content-Length 10, only 3 bytes sent) -> 400, no .dropit-part left.
        let body = prepare_json("f1", "trunc.bin", 10, None);
        let (sid, files) = parse_prepare_resp(mgr.handle_prepare_upload(ip, Some("pin=123456"), &body));
        let r = do_upload(&mgr, ip, &sid, "f1", &files["f1"], b"abc", Some(10));
        assert_eq!(r.status, 400);
        assert_eq!(fs::read_dir(&recv).unwrap().count(), 0);

        // Valid SHA-256 -> 200 and file matches byte-for-byte.
        let good_hash = hex_encode_lower(digest(&SHA256, b"hello").as_ref());
        let body = prepare_json("f1", "good.bin", 5, Some(&good_hash));
        let (sid, files) = parse_prepare_resp(mgr.handle_prepare_upload(ip, Some("pin=123456"), &body));
        let r = do_upload(&mgr, ip, &sid, "f1", &files["f1"], b"hello", None);
        assert_eq!(r.status, 200);
        assert_eq!(fs::read(recv.join("good.bin")).unwrap(), b"hello");

        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn token_expiry_and_ip_binding() {
        let (root, _, mgr) = setup("expiry");
        let ip = IpAddr::V4(Ipv4Addr::new(10, 0, 0, 7));
        let other_ip = IpAddr::V4(Ipv4Addr::new(10, 0, 0, 8));
        let body = prepare_json("f1", "secret.txt", 4, None);

        let (sid, files) = parse_prepare_resp(mgr.handle_prepare_upload(ip, Some("pin=123456"), &body));
        // Wrong IP rejected with 403.
        assert_eq!(do_upload(&mgr, other_ip, &sid, "f1", &files["f1"], b"test", None).status, 403);

        // Force idle expiry.
        mgr.state.lock().unwrap().idle_timeout = Duration::ZERO;
        assert_eq!(do_upload(&mgr, ip, &sid, "f1", &files["f1"], b"test", None).status, 403);

        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn saturated_slots_reject_invalid_403_and_extra_valid_503_immediately() {
        use std::sync::mpsc;

        let (root, _, mgr) = setup("slots_saturated");
        let ip = IpAddr::V4(Ipv4Addr::new(10, 0, 0, 9));

        // Prepare 5 files (MAX_PARALLEL_UPLOADS is 4).
        let files_json: Vec<String> = (0..5)
            .map(|i| {
                format!(
                    r#""f{i}":{{"id":"f{i}","fileName":"file{i}.bin","size":4,"fileType":"application/octet-stream"}}"#
                )
            })
            .collect();
        let body = format!(
            r#"{{"info":{{"alias":"Phone","version":"2.0"}},"files":{{{}}}}}"#,
            files_json.join(",")
        )
        .into_bytes();

        let (sid, tokens) = parse_prepare_resp(mgr.handle_prepare_upload(ip, Some("pin=123456"), &body));

        // Simulate 4 active uploads occupying all slots (without spawning slow sockets).
        {
            let mut st = mgr.state.lock().unwrap();
            let sess = st.session.as_mut().unwrap();
            for i in 0..MAX_PARALLEL_UPLOADS {
                sess.files.get_mut(&format!("f{i}")).unwrap().state = FileState::Uploading;
            }
            sess.active_uploads = MAX_PARALLEL_UPLOADS;
        }

        // 1. Invalid token must return 403 immediately even while slots are saturated.
        let (tx_bad, rx_bad) = mpsc::channel();
        let mgr_bad = Arc::clone(&mgr);
        let sid_bad = sid.clone();
        std::thread::spawn(move || {
            let r = do_upload(&mgr_bad, ip, &sid_bad, "f4", "wrong-token", b"test", None);
            let _ = tx_bad.send(r.status);
        });
        assert_eq!(
            rx_bad.recv_timeout(Duration::from_millis(500)),
            Ok(403),
            "invalid token should return 403 immediately when upload slots are saturated"
        );

        // 2. Extra valid upload must return 503 immediately instead of parking.
        let (tx_busy, rx_busy) = mpsc::channel();
        let mgr_busy = Arc::clone(&mgr);
        let sid_busy = sid.clone();
        let tok4 = tokens["f4"].clone();
        std::thread::spawn(move || {
            let r = do_upload(&mgr_busy, ip, &sid_busy, "f4", &tok4, b"test", None);
            let _ = tx_busy.send(r.status);
        });
        assert_eq!(
            rx_busy.recv_timeout(Duration::from_millis(500)),
            Ok(503),
            "extra valid upload should return 503 immediately when upload slots are saturated"
        );

        // 3. Cancel still succeeds immediately while slots are saturated.
        let cancel_q = format!("sessionId={sid}");
        assert_eq!(mgr.handle_cancel(ip, Some(&cancel_q)).status, 200);

        // 4. Slots are reusable after cancel: a new 5-file session accepts uploads normally.
        let (sid2, tokens2) = parse_prepare_resp(mgr.handle_prepare_upload(ip, Some("pin=123456"), &body));
        for i in 0..5 {
            let fid = format!("f{i}");
            let r = do_upload(&mgr, ip, &sid2, &fid, &tokens2[&fid], b"test", None);
            assert_eq!(r.status, 200);
        }

        let _ = fs::remove_dir_all(&root);
    }
}
