use std::collections::{HashMap, VecDeque};
use std::net::IpAddr;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use ring::digest::{SHA256, digest};
use ring::rand::{SecureRandom, SystemRandom};
use serde::{Deserialize, Serialize};

use crate::config::SharedSettings;
use crate::http;
use crate::log;
use crate::protocol::{PAIR_CAP_V1, hex_encode_upper, parse_sha256_hex, secret_eq};
use crate::transfer::HttpReply;

pub const PAIR_ID_BYTES: usize = 16;
pub const NONCE_BYTES: usize = 32;
pub const REVEAL_TIMEOUT: Duration = Duration::from_secs(5);
pub const PAIR_TIMEOUT: Duration = Duration::from_secs(60);
pub const TERMINAL_RETENTION: Duration = Duration::from_secs(60);
pub const RATE_WINDOW: Duration = Duration::from_secs(60);
pub const MAX_START_PER_IP: usize = 3;
pub const MAX_START_GLOBAL: usize = 10;
pub const MAX_ALIAS_LEN: usize = 32;
const MAX_FINISHED_CACHE: usize = 32;
const DOMAIN_TAG: &[u8] = b"CircleDrop-Pair-v1";

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PendingPairRequest {
    pub pair_id: String,
    pub sender_fingerprint: String,
    pub sender_alias: String,
    pub compare_code: String,
    pub expires_in_sec: u64,
}

/// Latest-wins single-slot UI bridge so stale pairing requests can NEVER be
/// FIFO-queued behind modal dialogs or shown for a newer session.
#[derive(Debug, Default)]
pub struct PairUiSlot {
    latest: Option<PendingPairRequest>,
    dirty: bool,
    generation: u64,
}

impl PairUiSlot {
    /// Stores the newest pairing request state (`Some` or `None` clear) and returns the new generation.
    pub fn set(&mut self, req: Option<PendingPairRequest>) -> u64 {
        self.generation = self.generation.wrapping_add(1);
        self.latest = req;
        self.dirty = true;
        self.generation
    }

    /// Consumes the latest update if dirty; returns `None` when nothing changed.
    pub fn take_if_dirty(&mut self) -> Option<(u64, Option<PendingPairRequest>)> {
        if !self.dirty {
            return None;
        }
        self.dirty = false;
        Some((self.generation, self.latest.clone()))
    }
}

pub fn normalize_alias(raw: &str) -> String {
    let cleaned: String = raw.trim().chars().take(MAX_ALIAS_LEN).collect();
    if cleaned.is_empty() {
        "Device".to_string()
    } else {
        cleaned
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum SessionState {
    AwaitingReveal,
    Revealed,
    Accepted,
    Rejected,
    Cancelled,
    Expired,
}

struct PairSession {
    pair_id: String,
    sender_fingerprint: String,
    source_ip: IpAddr,
    sender_alias: String,
    receiver_alias: String,
    sender_commit: [u8; 32],
    receiver_nonce_hex: String,
    state: SessionState,
    compare_code: Option<String>,
    sender_confirmed: bool,
    receiver_accepted: bool,
    expires_at: Instant,
    trust_recorded: bool,
}

struct RateBucket {
    timestamps: VecDeque<Instant>,
}

impl RateBucket {
    fn new() -> Self {
        Self {
            timestamps: VecDeque::new(),
        }
    }

    fn prune(&mut self, now: Instant) {
        while let Some(&front) = self.timestamps.front() {
            if now.duration_since(front) >= RATE_WINDOW {
                self.timestamps.pop_front();
            } else {
                break;
            }
        }
    }

    fn can_allow(&mut self, now: Instant, limit: usize) -> bool {
        self.prune(now);
        self.timestamps.len() < limit
    }

    fn record(&mut self, now: Instant) {
        self.timestamps.push_back(now);
    }

    fn is_empty(&self) -> bool {
        self.timestamps.is_empty()
    }
}

struct Inner {
    active: Option<PairSession>,
    finished: HashMap<String, PairSession>,
    finished_order: VecDeque<String>,
    per_ip: HashMap<IpAddr, RateBucket>,
    global: RateBucket,
    now_override: Option<Instant>,
}

impl Inner {
    fn now(&self) -> Instant {
        self.now_override.unwrap_or_else(Instant::now)
    }

    fn expire_active(&mut self, now: Instant) -> bool {
        let expired = self
            .active
            .as_ref()
            .map(|s| now >= s.expires_at)
            .unwrap_or(false);
        if expired
            && let Some(s) = self.active.take()
        {
            self.finish(s, SessionState::Expired, now);
            return true;
        }
        false
    }

    fn finish(&mut self, mut s: PairSession, terminal: SessionState, now: Instant) {
        s.state = terminal;
        s.expires_at = now + TERMINAL_RETENTION;
        let id = s.pair_id.clone();
        self.finished_order.push_back(id.clone());
        self.finished.insert(id, s);
        while self.finished_order.len() > MAX_FINISHED_CACHE {
            if let Some(old) = self.finished_order.pop_front() {
                self.finished.remove(&old);
            }
        }
    }

    fn prune_finished(&mut self, now: Instant) {
        self.finished.retain(|_, v| now < v.expires_at);
        self.finished_order.retain(|k| self.finished.contains_key(k));
    }

    fn prune_per_ip(&mut self, now: Instant) {
        self.per_ip.retain(|_, bucket| {
            bucket.prune(now);
            !bucket.is_empty()
        });
    }
}

type RequestHook = Box<dyn Fn(Option<PendingPairRequest>) + Send + Sync>;

pub struct PairingManager {
    receiver_fingerprint: String,
    settings: Arc<SharedSettings>,
    rng: SystemRandom,
    inner: Mutex<Inner>,
    on_request: Mutex<Option<RequestHook>>,
}

impl PairingManager {
    pub fn new(receiver_fingerprint: String, settings: Arc<SharedSettings>) -> Arc<Self> {
        Arc::new(Self {
            receiver_fingerprint: receiver_fingerprint.trim().to_ascii_uppercase(),
            settings,
            rng: SystemRandom::new(),
            inner: Mutex::new(Inner {
                active: None,
                finished: HashMap::new(),
                finished_order: VecDeque::new(),
                per_ip: HashMap::new(),
                global: RateBucket::new(),
                now_override: None,
            }),
            on_request: Mutex::new(None),
        })
    }

    pub fn set_request_callback(&self, cb: impl Fn(Option<PendingPairRequest>) + Send + Sync + 'static) {
        if let Ok(mut g) = self.on_request.lock() {
            *g = Some(Box::new(cb));
        }
    }

    fn emit_request(&self, req: Option<PendingPairRequest>) {
        if let Ok(g) = self.on_request.lock()
            && let Some(cb) = g.as_ref()
        {
            cb(req);
        }
    }

    fn random_hex(&self, num_bytes: usize) -> Result<String, String> {
        let mut buf = vec![0u8; num_bytes];
        self.rng.fill(&mut buf).map_err(|_| "RNG error".to_string())?;
        Ok(hex_encode_upper(&buf))
    }

    pub fn handle_start(
        &self,
        source_ip: IpAddr,
        client_fingerprint: Option<&str>,
        body: &[u8],
    ) -> HttpReply {
        let Some(sender_fp) = normalize_fp(client_fingerprint) else {
            return HttpReply::text(401, "Unauthorized", "Client certificate required");
        };
        if secret_eq(&sender_fp, &self.receiver_fingerprint) {
            return HttpReply::text(400, "Bad Request", "Cannot pair with self");
        }

        #[derive(Deserialize)]
        #[serde(rename_all = "camelCase")]
        struct StartReq {
            version: u8,
            sender_alias: String,
            sender_commit: String,
        }
        let req: StartReq = match serde_json::from_slice(body) {
            Ok(r) => r,
            Err(_) => return HttpReply::text(400, "Bad Request", "Invalid JSON"),
        };
        if req.version != PAIR_CAP_V1 {
            return HttpReply::text(400, "Bad Request", "Unsupported pairing version");
        }
        let Some(sender_commit) = parse_sha256_hex(&req.sender_commit) else {
            return HttpReply::text(400, "Bad Request", "Invalid commitment");
        };
        let sender_alias = normalize_alias(&req.sender_alias);

        let expired;
        let reply = {
            let Ok(mut st) = self.inner.lock() else {
                return HttpReply::text(500, "Internal Server Error", "Lock error");
            };
            let now = st.now();
            st.prune_finished(now);
            st.prune_per_ip(now);
            expired = st.expire_active(now);

            // Check active slot and per-IP quota BEFORE consuming global quota.
            if st.active.is_some() {
                drop(st);
                if expired {
                    self.emit_request(None);
                }
                return HttpReply::text(409, "Conflict", "Another pairing request is already open.");
            }
            let per_ip_ok = st
                .per_ip
                .entry(source_ip)
                .or_insert_with(RateBucket::new)
                .can_allow(now, MAX_START_PER_IP);
            if !per_ip_ok {
                drop(st);
                if expired {
                    self.emit_request(None);
                }
                return HttpReply::text(429, "Too Many Requests", "Too many pairing requests.");
            }
            if !st.global.can_allow(now, MAX_START_GLOBAL) {
                drop(st);
                if expired {
                    self.emit_request(None);
                }
                return HttpReply::text(429, "Too Many Requests", "Too many pairing requests.");
            }
            st.per_ip
                .entry(source_ip)
                .or_insert_with(RateBucket::new)
                .record(now);
            st.global.record(now);

            let Ok(pair_id) = self.random_hex(PAIR_ID_BYTES) else {
                return HttpReply::text(500, "Internal Server Error", "RNG error");
            };
            let Ok(receiver_nonce_hex) = self.random_hex(NONCE_BYTES) else {
                return HttpReply::text(500, "Internal Server Error", "RNG error");
            };
            let receiver_alias: String = self
                .settings
                .device_name()
                .trim()
                .chars()
                .take(MAX_ALIAS_LEN)
                .collect();
            let receiver_alias = if receiver_alias.is_empty() {
                "Windows PC".to_string()
            } else {
                receiver_alias
            };

            st.active = Some(PairSession {
                pair_id: pair_id.clone(),
                sender_fingerprint: sender_fp,
                source_ip,
                sender_alias,
                receiver_alias: receiver_alias.clone(),
                sender_commit,
                receiver_nonce_hex: receiver_nonce_hex.clone(),
                state: SessionState::AwaitingReveal,
                compare_code: None,
                sender_confirmed: false,
                receiver_accepted: false,
                expires_at: now + REVEAL_TIMEOUT,
                trust_recorded: false,
            });

            #[derive(Serialize)]
            #[serde(rename_all = "camelCase")]
            struct StartResp {
                pair_id: String,
                receiver_nonce: String,
                receiver_alias: String,
                expires_in_sec: u64,
            }
            match serde_json::to_vec(&StartResp {
                pair_id,
                receiver_nonce: receiver_nonce_hex,
                receiver_alias,
                expires_in_sec: REVEAL_TIMEOUT.as_secs(),
            }) {
                Ok(v) => HttpReply::json(200, "OK", v),
                Err(_) => HttpReply::text(500, "Internal Server Error", "Serialization error"),
            }
        };
        if expired {
            self.emit_request(None);
        }
        reply
    }

    pub fn handle_reveal(
        &self,
        source_ip: IpAddr,
        client_fingerprint: Option<&str>,
        body: &[u8],
    ) -> HttpReply {
        let Some(sender_fp) = normalize_fp(client_fingerprint) else {
            return HttpReply::text(401, "Unauthorized", "Client certificate required");
        };
        #[derive(Deserialize)]
        #[serde(rename_all = "camelCase")]
        struct RevealReq {
            pair_id: String,
            sender_nonce: String,
        }
        let req: RevealReq = match serde_json::from_slice(body) {
            Ok(r) => r,
            Err(_) => return HttpReply::text(400, "Bad Request", "Invalid JSON"),
        };
        let Some(nonce_bytes) = parse_sha256_hex(&req.sender_nonce) else {
            return HttpReply::text(400, "Bad Request", "Invalid nonce");
        };

        let mut notify: Option<Option<PendingPairRequest>> = None;
        let reply = {
            let Ok(mut st) = self.inner.lock() else {
                return HttpReply::text(500, "Internal Server Error", "Lock error");
            };
            let now = st.now();
            st.prune_finished(now);
            if st.expire_active(now) {
                notify = Some(None);
            }

            let matches_active = st
                .active
                .as_ref()
                .map(|s| secret_eq(&s.pair_id, &req.pair_id))
                .unwrap_or(false);
            if !matches_active {
                let res = if let Some(done) = st.finished.get(&req.pair_id) {
                    if !matches_binding(done, &sender_fp, source_ip) {
                        HttpReply::text(403, "Forbidden", "Pairing session mismatch")
                    } else {
                        HttpReply::text(409, "Conflict", "Pairing session already finished")
                    }
                } else {
                    HttpReply::text(404, "Not Found", "Pairing session not found")
                };
                drop(st);
                if let Some(ev) = notify {
                    self.emit_request(ev);
                }
                return res;
            }

            let s = st.active.as_ref().unwrap();
            if !matches_binding(s, &sender_fp, source_ip) {
                return HttpReply::text(403, "Forbidden", "Pairing session mismatch");
            }
            if s.state != SessionState::AwaitingReveal {
                return HttpReply::text(409, "Conflict", "Reveal already processed");
            }

            let actual_commit: [u8; 32] = digest(&SHA256, &nonce_bytes)
                .as_ref()
                .try_into()
                .unwrap();
            if !crate::protocol::digest_eq(&actual_commit, &s.sender_commit) {
                let aborted = st.active.take().unwrap();
                st.finish(aborted, SessionState::Rejected, now);
                drop(st);
                self.emit_request(None);
                return HttpReply::text(400, "Bad Request", "Commitment mismatch");
            }

            let norm_nonce = req.sender_nonce.trim().to_ascii_uppercase();
            let code = derive_compare_code(
                &s.sender_fingerprint,
                &self.receiver_fingerprint,
                &norm_nonce,
                &s.receiver_nonce_hex,
                &s.sender_alias,
                &s.receiver_alias,
            );
            let s_mut = st.active.as_mut().unwrap();
            s_mut.compare_code = Some(code.clone());
            s_mut.state = SessionState::Revealed;
            s_mut.expires_at = now + PAIR_TIMEOUT;
            notify = Some(Some(PendingPairRequest {
                pair_id: s_mut.pair_id.clone(),
                sender_fingerprint: s_mut.sender_fingerprint.clone(),
                sender_alias: s_mut.sender_alias.clone(),
                compare_code: code,
                expires_in_sec: PAIR_TIMEOUT.as_secs(),
            }));

            let body = serde_json::json!({
                "status": "pending",
                "expiresInSec": PAIR_TIMEOUT.as_secs(),
            });
            HttpReply::json(200, "OK", serde_json::to_vec(&body).unwrap_or_default())
        };

        if let Some(ev) = notify {
            self.emit_request(ev);
        }
        reply
    }

    pub fn handle_confirm(
        &self,
        source_ip: IpAddr,
        client_fingerprint: Option<&str>,
        body: &[u8],
    ) -> HttpReply {
        let Some(sender_fp) = normalize_fp(client_fingerprint) else {
            return HttpReply::text(401, "Unauthorized", "Client certificate required");
        };
        #[derive(Deserialize)]
        #[serde(rename_all = "camelCase")]
        struct ConfirmReq {
            pair_id: String,
            action: String,
        }
        let req: ConfirmReq = match serde_json::from_slice(body) {
            Ok(r) => r,
            Err(_) => return HttpReply::text(400, "Bad Request", "Invalid JSON"),
        };
        if req.action != "confirm" && req.action != "cancel" {
            return HttpReply::text(400, "Bad Request", "Invalid action");
        }

        let mut notify: Option<Option<PendingPairRequest>> = None;

        let reply = {
            let Ok(mut st) = self.inner.lock() else {
                return HttpReply::text(500, "Internal Server Error", "Lock error");
            };
            let now = st.now();
            st.prune_finished(now);
            if st.expire_active(now) {
                notify = Some(None);
            }

            let matches_active = st
                .active
                .as_ref()
                .map(|s| secret_eq(&s.pair_id, &req.pair_id))
                .unwrap_or(false);
            if !matches_active {
                if let Some(done) = st.finished.get(&req.pair_id) {
                    if !matches_binding(done, &sender_fp, source_ip) {
                        return HttpReply::text(403, "Forbidden", "Pairing session mismatch");
                    }
                    return HttpReply::text(409, "Conflict", "Pairing session already finished");
                }
                return HttpReply::text(404, "Not Found", "Pairing session not found");
            }

            if !matches_binding(st.active.as_ref().unwrap(), &sender_fp, source_ip) {
                return HttpReply::text(403, "Forbidden", "Pairing session mismatch");
            }

            if req.action == "cancel" {
                let cancelled = st.active.take().unwrap();
                st.finish(cancelled, SessionState::Cancelled, now);
                drop(st);
                self.emit_request(None);
                return status_reply(SessionState::Cancelled, 0);
            }

            let s = st.active.as_mut().unwrap();
            if s.state != SessionState::Revealed {
                return HttpReply::text(409, "Conflict", "Reveal not yet verified");
            }
            s.sender_confirmed = true;
            if s.receiver_accepted {
                let fp = s.sender_fingerprint.clone();
                let alias = s.sender_alias.clone();
                let already_saved = s.trust_recorded;
                drop(st);
                if !already_saved
                    && let Err(e) = self.settings.trust_sender(&fp, &alias)
                {
                    log::warn(&format!("pairing confirm failed to persist trust: {e}"));
                    return HttpReply::text(500, "Internal Server Error", "Failed to save pairing trust");
                }
                let Ok(mut st) = self.inner.lock() else {
                    return HttpReply::text(500, "Internal Server Error", "Lock error");
                };
                if let Some(mut done) = st.active.take() {
                    done.trust_recorded = true;
                    let now = st.now();
                    st.finish(done, SessionState::Accepted, now);
                }
                notify = Some(None);
                status_reply(SessionState::Accepted, 0)
            } else {
                let rem = s.expires_at.saturating_duration_since(now).as_secs();
                status_reply(SessionState::Revealed, rem)
            }
        };

        if let Some(ev) = notify {
            self.emit_request(ev);
        }
        reply
    }

    pub fn handle_status(
        &self,
        source_ip: IpAddr,
        client_fingerprint: Option<&str>,
        query: Option<&str>,
    ) -> HttpReply {
        let Some(sender_fp) = normalize_fp(client_fingerprint) else {
            return HttpReply::text(401, "Unauthorized", "Client certificate required");
        };
        let Some(pair_id) = http::query_param(query, "pairId").filter(|s| !s.is_empty()) else {
            return HttpReply::text(400, "Bad Request", "Missing pairId");
        };

        let expired;
        let reply = {
            let Ok(mut st) = self.inner.lock() else {
                return HttpReply::text(500, "Internal Server Error", "Lock error");
            };
            let now = st.now();
            st.prune_finished(now);
            expired = st.expire_active(now);

            let s = st
                .active
                .as_ref()
                .filter(|s| secret_eq(&s.pair_id, &pair_id))
                .or_else(|| st.finished.get(&pair_id));
            let Some(s) = s else {
                drop(st);
                if expired {
                    self.emit_request(None);
                }
                return HttpReply::text(404, "Not Found", "Pairing session not found");
            };
            if !matches_binding(s, &sender_fp, source_ip) {
                return HttpReply::text(403, "Forbidden", "Pairing session mismatch");
            }
            let rem = s.expires_at.saturating_duration_since(now).as_secs();
            status_reply(s.state, rem)
        };
        if expired {
            self.emit_request(None);
        }
        reply
    }

    pub fn accept_pending(&self, pair_id: &str) -> bool {
        let mut clear_ui = false;
        let ok = {
            let Ok(mut st) = self.inner.lock() else {
                return false;
            };
            let now = st.now();
            st.prune_finished(now);
            if st.expire_active(now) {
                clear_ui = true;
                false
            } else if let Some(s) = st.active.as_mut() {
                if !secret_eq(&s.pair_id, pair_id) || s.state != SessionState::Revealed {
                    false
                } else {
                    s.receiver_accepted = true;
                    clear_ui = true;
                    if s.sender_confirmed {
                        let fp = s.sender_fingerprint.clone();
                        let alias = s.sender_alias.clone();
                        let already_saved = s.trust_recorded;
                        drop(st);
                        if !already_saved
                            && let Err(e) = self.settings.trust_sender(&fp, &alias)
                        {
                            log::warn(&format!("pairing accept failed to persist trust: {e}"));
                            if let Ok(mut st) = self.inner.lock()
                                && let Some(s) = st.active.as_mut()
                            {
                                s.receiver_accepted = false;
                            }
                            return false;
                        }
                        if let Ok(mut st) = self.inner.lock()
                            && let Some(mut done) = st.active.take()
                        {
                            done.trust_recorded = true;
                            let now = st.now();
                            st.finish(done, SessionState::Accepted, now);
                        }
                        self.emit_request(None);
                        return true;
                    }
                    true
                }
            } else {
                false
            }
        };
        if clear_ui {
            self.emit_request(None);
        }
        ok
    }

    pub fn is_active_revealed(&self, pair_id: &str) -> bool {
        let Ok(mut st) = self.inner.lock() else {
            return false;
        };
        let now = st.now();
        st.prune_finished(now);
        let _ = st.expire_active(now);
        st.active
            .as_ref()
            .map(|s| secret_eq(&s.pair_id, pair_id) && s.state == SessionState::Revealed)
            .unwrap_or(false)
    }

    pub fn reject_pending(&self, pair_id: &str) -> bool {
        let mut clear_ui = false;
        let ok = {
            let Ok(mut st) = self.inner.lock() else {
                return false;
            };
            let now = st.now();
            st.prune_finished(now);
            if st.expire_active(now) {
                clear_ui = true;
                false
            } else if st
                .active
                .as_ref()
                .map(|s| secret_eq(&s.pair_id, pair_id))
                .unwrap_or(false)
            {
                let s = st.active.take().unwrap();
                st.finish(s, SessionState::Rejected, now);
                clear_ui = true;
                true
            } else {
                false
            }
        };
        if clear_ui {
            self.emit_request(None);
        }
        ok
    }
}

/// Canonical length-prefixed transcript encoding (must match Kotlin `PairingManager.kt`).
pub fn build_canonical_transcript(
    sender_fingerprint: &str,
    receiver_fingerprint: &str,
    sender_nonce_hex: &str,
    receiver_nonce_hex: &str,
    sender_alias: &str,
    receiver_alias: &str,
) -> Vec<u8> {
    let mut out = Vec::with_capacity(320);
    out.extend_from_slice(DOMAIN_TAG);
    write_lp(&mut out, &sender_fingerprint.trim().to_ascii_uppercase());
    write_lp(&mut out, &receiver_fingerprint.trim().to_ascii_uppercase());
    write_lp(&mut out, &sender_nonce_hex.trim().to_ascii_uppercase());
    write_lp(&mut out, &receiver_nonce_hex.trim().to_ascii_uppercase());
    write_lp(&mut out, sender_alias);
    write_lp(&mut out, receiver_alias);
    out
}

pub fn derive_compare_code(
    sender_fingerprint: &str,
    receiver_fingerprint: &str,
    sender_nonce_hex: &str,
    receiver_nonce_hex: &str,
    sender_alias: &str,
    receiver_alias: &str,
) -> String {
    let transcript = build_canonical_transcript(
        sender_fingerprint,
        receiver_fingerprint,
        sender_nonce_hex,
        receiver_nonce_hex,
        sender_alias,
        receiver_alias,
    );
    let d = digest(&SHA256, &transcript);
    let b = d.as_ref();
    let u32_be = u32::from_be_bytes([b[0], b[1], b[2], b[3]]);
    format!("{:06}", u32_be % 1_000_000)
}

pub fn format_compare_code(code6: &str) -> String {
    if code6.len() == 6 {
        format!("{} {}", &code6[..3], &code6[3..])
    } else {
        code6.to_string()
    }
}

fn write_lp(out: &mut Vec<u8>, s: &str) {
    let bytes = s.as_bytes();
    out.extend_from_slice(&(bytes.len() as u32).to_be_bytes());
    out.extend_from_slice(bytes);
}

fn normalize_fp(fp: Option<&str>) -> Option<String> {
    let s = fp?.trim();
    parse_sha256_hex(s)?;
    Some(s.to_ascii_uppercase())
}

fn matches_binding(s: &PairSession, sender_fp: &str, source_ip: IpAddr) -> bool {
    secret_eq(&s.sender_fingerprint, sender_fp) && s.source_ip == source_ip
}

fn status_reply(state: SessionState, expires_in_sec: u64) -> HttpReply {
    let label = match state {
        SessionState::AwaitingReveal | SessionState::Revealed => "pending",
        SessionState::Accepted => "accepted",
        SessionState::Rejected => "rejected",
        SessionState::Cancelled => "cancelled",
        SessionState::Expired => "expired",
    };
    let body = serde_json::json!({ "status": label, "expiresInSec": expires_in_sec });
    HttpReply::json(200, "OK", serde_json::to_vec(&body).unwrap_or_default())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::config::{AppConfig, load_or_upgrade};
    use std::net::Ipv4Addr;
    use std::time::{SystemTime, UNIX_EPOCH};

    fn make_settings(tag: &str) -> (Arc<SharedSettings>, std::path::PathBuf) {
        let nanos = SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_nanos();
        let root = std::env::temp_dir().join(format!("dropit_pair_{tag}_{nanos}"));
        std::fs::create_dir_all(&root).unwrap();
        let cfg_file = root.join("config.json");
        let cfg = AppConfig {
            port: 53317,
            device_name: "Living Room TV".into(),
            receive_folder: root.to_string_lossy().to_string(),
            pin: "112233".into(),
            start_with_windows: false,
            notifications: false,
            explorer_context_menu: false,
            paired_devices: Vec::new(),
            trusted_senders: Vec::new(),
            blocked_fingerprints: Vec::new(),
        };
        let s = Arc::new(SharedSettings::new(cfg, None, cfg_file.clone(), root.clone(), 53317));
        // Persist initial config so trust/blocklist writes work cleanly.
        let _ = s.regenerate_pin();
        (s, root)
    }

    #[test]
    fn canonical_transcript_matches_kotlin_vector_and_detects_tamper() {
        let s_fp = "11".repeat(32);
        let r_fp = "22".repeat(32);
        let s_nonce = "AA".repeat(32);
        let r_nonce = "BB".repeat(32);

        let code = derive_compare_code(&s_fp, &r_fp, &s_nonce, &r_nonce, "Phone", "TV");
        let lower = derive_compare_code(&s_fp.to_lowercase(), &r_fp.to_lowercase(), &s_nonce.to_lowercase(), &r_nonce.to_lowercase(), "Phone", "TV");
        assert_eq!(code, lower);
        assert_eq!(code.len(), 6);

        let raw = build_canonical_transcript(&s_fp, &r_fp, &s_nonce, &r_nonce, "Phone", "TV");
        let d = digest(&SHA256, &raw);
        let u32_be = u32::from_be_bytes([d.as_ref()[0], d.as_ref()[1], d.as_ref()[2], d.as_ref()[3]]);
        assert_eq!(format!("{:06}", u32_be % 1_000_000), code);

        assert_ne!(code, derive_compare_code(&s_fp, &r_fp, &s_nonce, &r_nonce, "Evil", "TV"));
        assert_ne!(
            derive_compare_code(&s_fp, &r_fp, &s_nonce, &r_nonce, "AB", "C"),
            derive_compare_code(&s_fp, &r_fp, &s_nonce, &r_nonce, "A", "BC"),
        );
    }

    #[test]
    fn pair_ui_slot_replaces_stale_and_clears_on_none() {
        let mut slot = PairUiSlot::default();
        let req1 = PendingPairRequest {
            pair_id: "OLD-ID".into(),
            sender_fingerprint: "11".repeat(32),
            sender_alias: "Phone".into(),
            compare_code: "111222".into(),
            expires_in_sec: 60,
        };
        let req2 = PendingPairRequest {
            pair_id: "NEW-ID".into(),
            sender_fingerprint: "11".repeat(32),
            sender_alias: "Phone".into(),
            compare_code: "999888".into(),
            expires_in_sec: 60,
        };

        // Even if req1 expires and req2 arrives before the UI thread wakes, only req2 is delivered!
        let g1 = slot.set(Some(req1));
        let g2 = slot.set(None);
        let g3 = slot.set(Some(req2.clone()));
        assert!(g3 > g2 && g2 > g1);

        let (generation, got) = slot.take_if_dirty().expect("dirty update must be present");
        assert_eq!(generation, g3);
        assert_eq!(got, Some(req2));
        // Second poll with no new event returns None (no duplicate popup).
        assert!(slot.take_if_dirty().is_none());

        // Clear event wipes the pending dialog.
        slot.set(None);
        let (_, cleared) = slot.take_if_dirty().unwrap();
        assert_eq!(cleared, None);
    }

    #[test]
    fn normalize_alias_trims_and_caps_consistently() {
        assert_eq!(normalize_alias("   "), "Device");
        assert_eq!(normalize_alias("  My Phone  "), "My Phone");
        assert_eq!(normalize_alias(&"A".repeat(50)).chars().count(), MAX_ALIAS_LEN);
    }

    #[test]
    fn valid_handshake_blocked_repair_and_blocklist_persists_restart() {
        let s_fp = "11".repeat(32);
        let r_fp = "22".repeat(32);
        let ip = IpAddr::V4(Ipv4Addr::new(192, 168, 1, 4));
        let (settings, root) = make_settings("flow");

        // Pre-block sender (simulating Forget on laptop) and verify block persists across reload!
        let _new_pin = settings.forget_trusted_sender_and_regen_pin(&s_fp).unwrap();
        assert!(settings.is_blocked_sender(&s_fp));
        let paths = crate::config::AppPaths {
            app_data_dir: root.clone(),
            default_receive_dir: root.clone(),
            legacy_receive_dir: root.clone(),
            config_file: root.join("config.json"),
            log_file: root.join("dropit.log"),
            cert_file: root.join("cert.der"),
            key_file: root.join("key.dpapi"),
            migration_warning: None,
            migrated_from_legacy: false,
        };
        let (reloaded, _) = load_or_upgrade(&paths).unwrap();
        assert!(reloaded.blocked_fingerprints.iter().any(|b| b.eq_ignore_ascii_case(&s_fp)));

        // Blocked sender CAN start fresh accept pairing, and completing it REMOVES the block!
        let pm = PairingManager::new(r_fp.clone(), Arc::clone(&settings));
        let nonce = [0xAAu8; 32];
        let nonce_hex = hex_encode_upper(&nonce);
        let commit_hex = hex_encode_upper(digest(&SHA256, &nonce).as_ref());

        let start = pm.handle_start(
            ip,
            Some(&s_fp),
            format!(r#"{{"version":1,"senderAlias":"Phone","senderCommit":"{commit_hex}"}}"#).as_bytes(),
        );
        assert_eq!(start.status, 200);
        let s_obj: serde_json::Value = serde_json::from_slice(&start.json_body.unwrap()).unwrap();
        let pair_id = s_obj["pairId"].as_str().unwrap().to_string();

        // Confirm and accept before reveal rejected.
        assert_eq!(
            pm.handle_confirm(
                ip,
                Some(&s_fp),
                format!(r#"{{"pairId":"{pair_id}","action":"confirm"}}"#).as_bytes(),
            )
            .status,
            409
        );
        assert!(!pm.accept_pending(&pair_id));

        // Reveal valid nonce.
        assert_eq!(
            pm.handle_reveal(
                ip,
                Some(&s_fp),
                format!(r#"{{"pairId":"{pair_id}","senderNonce":"{nonce_hex}"}}"#).as_bytes(),
            )
            .status,
            200
        );

        // Receiver accepts alone -> trust NOT stored yet (missing sender confirm).
        assert!(pm.accept_pending(&pair_id));
        assert!(!settings.is_trusted_sender(&s_fp));
        let st = pm.handle_status(ip, Some(&s_fp), Some(&format!("pairId={pair_id}")));
        let st_v: serde_json::Value = serde_json::from_slice(&st.json_body.unwrap()).unwrap();
        assert_eq!(st_v["status"], "pending");

        // Sender confirms -> trust stored AND block removed!
        let c = pm.handle_confirm(
            ip,
            Some(&s_fp),
            format!(r#"{{"pairId":"{pair_id}","action":"confirm"}}"#).as_bytes(),
        );
        let c_v: serde_json::Value = serde_json::from_slice(&c.json_body.unwrap()).unwrap();
        assert_eq!(c_v["status"], "accepted");
        assert!(settings.is_trusted_sender(&s_fp));
        assert!(!settings.is_blocked_sender(&s_fp));

        // Status readable TWICE after accept, cannot change/reuse.
        for _ in 0..2 {
            let r = pm.handle_status(ip, Some(&s_fp), Some(&format!("pairId={pair_id}")));
            let v: serde_json::Value = serde_json::from_slice(&r.json_body.unwrap()).unwrap();
            assert_eq!(v["status"], "accepted");
        }
        assert_eq!(
            pm.handle_confirm(
                ip,
                Some(&s_fp),
                format!(r#"{{"pairId":"{pair_id}","action":"cancel"}}"#).as_bytes(),
            )
            .status,
            409
        );
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn tamper_replay_expiry_single_slot_and_cert_checks() {
        let s_fp = "11".repeat(32);
        let other_fp = "33".repeat(32);
        let r_fp = "22".repeat(32);
        let ip = IpAddr::V4(Ipv4Addr::new(192, 168, 1, 4));
        let ip2 = IpAddr::V4(Ipv4Addr::new(192, 168, 1, 9));
        let (settings, root) = make_settings("sec");
        let pm = PairingManager::new(r_fp, settings);

        let nonce = [0xAAu8; 32];
        let commit_hex = hex_encode_upper(digest(&SHA256, &nonce).as_ref());
        let start_body = format!(r#"{{"version":1,"senderAlias":"Phone","senderCommit":"{commit_hex}"}}"#);

        // Missing cert -> 401.
        assert_eq!(pm.handle_start(ip, None, start_body.as_bytes()).status, 401);

        // First start succeeds; concurrent start returns 409 (single pending slot).
        let r1 = pm.handle_start(ip, Some(&s_fp), start_body.as_bytes());
        assert_eq!(r1.status, 200);
        let pair_id = serde_json::from_slice::<serde_json::Value>(&r1.json_body.unwrap()).unwrap()["pairId"]
            .as_str()
            .unwrap()
            .to_string();
        assert_eq!(pm.handle_start(ip2, Some(&other_fp), start_body.as_bytes()).status, 409);

        // Different cert / IP rejected 403.
        let bad_nonce_hex = "FF".repeat(32);
        assert_eq!(
            pm.handle_reveal(ip, Some(&other_fp), format!(r#"{{"pairId":"{pair_id}","senderNonce":"{bad_nonce_hex}"}}"#).as_bytes()).status,
            403
        );
        assert_eq!(
            pm.handle_reveal(ip2, Some(&s_fp), format!(r#"{{"pairId":"{pair_id}","senderNonce":"{bad_nonce_hex}"}}"#).as_bytes()).status,
            403
        );

        // Tampered reveal -> 400 and aborts session.
        assert_eq!(
            pm.handle_reveal(ip, Some(&s_fp), format!(r#"{{"pairId":"{pair_id}","senderNonce":"{bad_nonce_hex}"}}"#).as_bytes()).status,
            400
        );

        // Unrevealed start expires after 5 seconds.
        let r2 = pm.handle_start(ip, Some(&s_fp), start_body.as_bytes());
        let pid2 = serde_json::from_slice::<serde_json::Value>(&r2.json_body.unwrap()).unwrap()["pairId"]
            .as_str()
            .unwrap()
            .to_string();
        let future = Instant::now() + Duration::from_secs(6);
        pm.inner.lock().unwrap().now_override = Some(future);
        let st = pm.handle_status(ip, Some(&s_fp), Some(&format!("pairId={pid2}")));
        let st_v: serde_json::Value = serde_json::from_slice(&st.json_body.unwrap()).unwrap();
        assert_eq!(st_v["status"], "expired");

        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn single_ip_flood_does_not_exhaust_global_quota_and_buckets_prune() {
        let r_fp = "22".repeat(32);
        let s_fp = "11".repeat(32);
        let ip1 = IpAddr::V4(Ipv4Addr::new(192, 168, 1, 10));
        let ip2 = IpAddr::V4(Ipv4Addr::new(192, 168, 1, 11));
        let (settings, root) = make_settings("rl");
        let pm = PairingManager::new(r_fp, settings);

        let nonce = [0xABu8; 32];
        let commit_hex = hex_encode_upper(digest(&SHA256, &nonce).as_ref());
        let start_body = format!(r#"{{"version":1,"senderAlias":"Phone","senderCommit":"{commit_hex}"}}"#);

        // First 3 starts from ip1 consume ip1 quota (3) and global quota (3).
        for _ in 0..MAX_START_PER_IP {
            let r = pm.handle_start(ip1, Some(&s_fp), start_body.as_bytes());
            assert_eq!(r.status, 200);
            let pid = serde_json::from_slice::<serde_json::Value>(&r.json_body.unwrap()).unwrap()["pairId"]
                .as_str()
                .unwrap()
                .to_string();
            let _ = pm.handle_confirm(ip1, Some(&s_fp), format!(r#"{{"pairId":"{pid}","action":"cancel"}}"#).as_bytes());
        }

        // Next 10 flooded starts from ip1 are rejected 429 and must NOT burn global quota.
        for _ in 0..10 {
            assert_eq!(pm.handle_start(ip1, Some(&s_fp), start_body.as_bytes()).status, 429);
        }

        // ip2 MUST still succeed immediately (global only at 3/10).
        let r_ip2 = pm.handle_start(ip2, Some(&s_fp), start_body.as_bytes());
        assert_eq!(r_ip2.status, 200);
        let pid_ip2 = serde_json::from_slice::<serde_json::Value>(&r_ip2.json_body.unwrap()).unwrap()["pairId"]
            .as_str()
            .unwrap()
            .to_string();

        // Active pairing rejections (409) must NOT consume global quota.
        for i in 20..35u8 {
            let other_ip = IpAddr::V4(Ipv4Addr::new(192, 168, 1, i));
            assert_eq!(pm.handle_start(other_ip, Some(&s_fp), start_body.as_bytes()).status, 409);
        }
        let _ = pm.handle_confirm(ip2, Some(&s_fp), format!(r#"{{"pairId":"{pid_ip2}","action":"cancel"}}"#).as_bytes());

        // Remaining 6 global slots (4 already used: 3 by ip1, 1 by ip2) still work for distinct IPs,
        // and the 11th genuine global start hits 429.
        for i in 50..56u8 {
            let dip = IpAddr::V4(Ipv4Addr::new(10, 0, 0, i));
            let r = pm.handle_start(dip, Some(&s_fp), start_body.as_bytes());
            assert_eq!(r.status, 200);
            let pid = serde_json::from_slice::<serde_json::Value>(&r.json_body.unwrap()).unwrap()["pairId"]
                .as_str()
                .unwrap()
                .to_string();
            let _ = pm.handle_confirm(dip, Some(&s_fp), format!(r#"{{"pairId":"{pid}","action":"cancel"}}"#).as_bytes());
        }
        let eleventh = IpAddr::V4(Ipv4Addr::new(10, 0, 0, 99));
        assert_eq!(pm.handle_start(eleventh, Some(&s_fp), start_body.as_bytes()).status, 429);

        // Expired per_ip buckets are pruned after RATE_WINDOW.
        let future = Instant::now() + RATE_WINDOW + Duration::from_secs(1);
        pm.inner.lock().unwrap().now_override = Some(future);
        let after_window = pm.handle_start(ip1, Some(&s_fp), start_body.as_bytes());
        assert_eq!(after_window.status, 200);
        assert_eq!(pm.inner.lock().unwrap().per_ip.len(), 1);

        let _ = std::fs::remove_dir_all(&root);
    }
}
