use std::collections::HashMap;
use std::fs::File;
use std::io::{Read, Write};
use std::net::{IpAddr, Shutdown, SocketAddr, TcpStream};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use rustls::crypto::CryptoProvider;
use rustls::pki_types::ServerName;
use rustls::{ClientConnection, StreamOwned};
use serde::{Deserialize, Serialize};

use crate::certs;
use crate::log;
use crate::pairing;
use crate::protocol::{
    DEVICE_MODEL, DEVICE_TYPE, PATH_CANCEL, PATH_CLIPBOARD, PATH_PAIR_CONFIRM, PATH_PAIR_REVEAL,
    PATH_PAIR_START, PATH_PAIR_STATUS, PATH_PREPARE_UPLOAD, PATH_UPLOAD, PROTOCOL_NAME,
    PROTOCOL_VERSION, hex_encode_upper, parse_sha256_hex,
};
use crate::tls;

const STREAM_BUF_BYTES: usize = 64 * 1024;
const IO_TIMEOUT: Duration = Duration::from_secs(15);

#[derive(Debug, Clone)]
pub struct SendTarget {
    pub ip: IpAddr,
    pub port: u16,
    pub alias: String,
    pub fingerprint: String,
}

#[derive(Debug, Clone)]
pub struct SendProgress {
    pub files_done: usize,
    pub files_total: usize,
    pub bytes_sent: u64,
    pub bytes_total: u64,
    pub bytes_per_sec: f64,
    pub current_file: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SendOutcome {
    pub files_sent: usize,
    pub bytes_sent: u64,
    pub skipped_count: usize,
}

#[derive(Debug)]
pub enum SendError {
    FingerprintMismatch,
    BlockedByReceiver,
    InvalidPin,
    Rejected(String),
    Busy,
    RateLimited,
    InsufficientSpace,
    Cancelled,
    Unreachable,
    Failed(String),
}

impl SendError {
    pub fn plain_message(&self) -> String {
        match self {
            SendError::FingerprintMismatch => {
                "Security warning: this device's certificate fingerprint changed. Nothing was sent. Please forget and re-pair it.".to_string()
            }
            SendError::BlockedByReceiver => {
                "That device removed this laptop. Pair again to send.".to_string()
            }
            SendError::InvalidPin => {
                "The saved PIN was rejected by the device. Please re-enter the PIN to pair again.".to_string()
            }
            SendError::Rejected(m) => m.clone(),
            SendError::Busy => "The device is busy with another transfer. Try again in a moment.".to_string(),
            SendError::RateLimited => "Too many tries. Wait 5 minutes and try again.".to_string(),
            SendError::InsufficientSpace => "Not enough free storage on the receiving device.".to_string(),
            SendError::Cancelled => "Transfer cancelled.".to_string(),
            SendError::Unreachable => "Could not reach that device on Wi-Fi. Make sure CircleDrop is open on both devices.".to_string(),
            SendError::Failed(m) => m.clone(),
        }
    }
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct PrepareReq<'a> {
    info: SenderInfo<'a>,
    files: HashMap<String, OutgoingMeta>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct SenderInfo<'a> {
    alias: &'a str,
    version: &'a str,
    device_model: &'a str,
    device_type: &'a str,
    fingerprint: &'a str,
    port: u16,
    protocol: &'a str,
    download: bool,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct OutgoingMeta {
    id: String,
    file_name: String,
    size: u64,
    file_type: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct PrepareResp {
    session_id: String,
    files: HashMap<String, String>,
}

/// Lightweight pinned TLS reachability probe (1200ms default timeout).
/// Proves the peer is actively listening and still presents its pinned certificate.
pub fn probe_device_online(
    ip: IpAddr,
    port: u16,
    expected_fingerprint: &str,
    provider: Arc<CryptoProvider>,
    timeout: Duration,
) -> bool {
    let Some(expected_fp) = parse_sha256_hex(expected_fingerprint) else {
        return false;
    };
    let Ok(cfg) = tls::build_pinned_client_config(expected_fp, provider) else {
        return false;
    };
    let addr = SocketAddr::new(ip, port);
    let Ok(tcp) = TcpStream::connect_timeout(&addr, timeout) else {
        return false;
    };
    let _ = tcp.set_read_timeout(Some(timeout));
    let _ = tcp.set_write_timeout(Some(timeout));
    let Ok(conn) = ClientConnection::new(cfg, ServerName::from(ip)) else {
        return false;
    };
    let mut tls = StreamOwned::new(conn, tcp);
    // Complete TLS handshake (fails immediately on fingerprint mismatch or closed listener).
    tls.conn.complete_io(&mut tls.sock).is_ok()
}

/// First-use pairing probe: captures the peer TLS cert SHA-256 and aborts immediately
/// so zero HTTP bytes are sent before the user verifies the fingerprint.
pub fn probe_peer_fingerprint(
    ip: IpAddr,
    port: u16,
    provider: Arc<CryptoProvider>,
) -> Result<String, String> {
    let captured = Arc::new(Mutex::new(None));
    let cfg = tls::build_probe_client_config(Arc::clone(&captured), provider)?;
    let addr = SocketAddr::new(ip, port);
    let tcp = TcpStream::connect_timeout(&addr, Duration::from_secs(4))
        .map_err(|_| "Could not reach that device on Wi-Fi.".to_string())?;
    let _ = tcp.set_read_timeout(Some(Duration::from_secs(4)));
    let _ = tcp.set_write_timeout(Some(Duration::from_secs(4)));

    let conn = ClientConnection::new(cfg, ServerName::from(ip))
        .map_err(|e| format!("TLS init error: {e}"))?;
    let mut tls = StreamOwned::new(conn, tcp);
    let _ = tls.flush(); // triggers TLS handshake and immediately aborts after cert capture

    let guard = captured.lock().map_err(|_| "Lock error".to_string())?;
    guard
        .clone()
        .ok_or_else(|| "Could not read certificate from that device.".to_string())
}

#[derive(Debug, Clone)]
pub struct OutgoingPair {
    pub ip: IpAddr,
    pub port: u16,
    pub receiver_fingerprint: String,
    pub receiver_alias: String,
    pub pair_id: String,
    pub compare_code: String,
}

/// Starts commit-then-reveal two-way accept pairing over mTLS against a CircleDrop receiver.
pub fn pair_start_and_reveal(
    ip: IpAddr,
    port: u16,
    receiver_fingerprint: &str,
    sender_alias: &str,
    cert_path: &std::path::Path,
    key_path: &std::path::Path,
    provider: Arc<CryptoProvider>,
) -> Result<OutgoingPair, String> {
    use ring::digest::{SHA256, digest};
    use ring::rand::{SecureRandom, SystemRandom};

    let expected_fp = parse_sha256_hex(receiver_fingerprint)
        .ok_or_else(|| "Invalid receiver fingerprint.".to_string())?;
    let own_id = certs::load_or_generate(cert_path, key_path)?;
    let sender_fp = own_id.fingerprint.clone();
    let client_cfg = tls::build_pinned_mtls_client_config(
        expected_fp,
        own_id.cert_der,
        own_id.key_der,
        provider,
    )?;

    let mut nonce = [0u8; 32];
    SystemRandom::new()
        .fill(&mut nonce)
        .map_err(|_| "RNG error".to_string())?;
    let sender_nonce_hex = hex_encode_upper(&nonce);
    let sender_commit_hex = hex_encode_upper(digest(&SHA256, &nonce).as_ref());

    let norm_sender_alias = pairing::normalize_alias(sender_alias);
    let addr = SocketAddr::new(ip, port);
    let start_body = serde_json::json!({
        "version": 1,
        "senderAlias": norm_sender_alias,
        "senderCommit": sender_commit_hex,
    });
    let (sc, sr) = post_small_https(
        addr,
        PATH_PAIR_START,
        &serde_json::to_vec(&start_body).unwrap_or_default(),
        Arc::clone(&client_cfg),
    )
    .map_err(|e| e.plain_message())?;
    if !(200..300).contains(&sc) {
        return Err(if sc == 409 {
            "Another pairing request is open on that device.".to_string()
        } else if sc == 429 {
            "Too many pairing requests. Wait a minute and try again.".to_string()
        } else {
            format!("Pairing start failed (HTTP {sc}).")
        });
    }
    let sv: serde_json::Value =
        serde_json::from_str(&sr).map_err(|_| "Invalid pairing response.".to_string())?;
    let pair_id = sv["pairId"].as_str().ok_or("Missing pairId")?.to_string();
    let r_nonce = sv["receiverNonce"].as_str().ok_or("Missing receiverNonce")?.to_string();
    let r_alias = pairing::normalize_alias(sv["receiverAlias"].as_str().unwrap_or("Device"));

    let rev_body = serde_json::json!({
        "pairId": pair_id,
        "senderNonce": sender_nonce_hex,
    });
    let (rc, _rr) = post_small_https(
        addr,
        PATH_PAIR_REVEAL,
        &serde_json::to_vec(&rev_body).unwrap_or_default(),
        client_cfg,
    )
    .map_err(|e| e.plain_message())?;
    if !(200..300).contains(&rc) {
        return Err(format!("Pairing reveal failed (HTTP {rc})."));
    }

    let compare_code = pairing::derive_compare_code(
        &sender_fp,
        receiver_fingerprint,
        &sender_nonce_hex,
        &r_nonce,
        &norm_sender_alias,
        &r_alias,
    );
    Ok(OutgoingPair {
        ip,
        port,
        receiver_fingerprint: receiver_fingerprint.trim().to_ascii_uppercase(),
        receiver_alias: r_alias,
        pair_id,
        compare_code,
    })
}

pub fn pair_confirm(
    pair: &OutgoingPair,
    accept: bool,
    cert_path: &std::path::Path,
    key_path: &std::path::Path,
    provider: Arc<CryptoProvider>,
) -> Result<String, String> {
    let expected_fp = parse_sha256_hex(&pair.receiver_fingerprint)
        .ok_or_else(|| "Invalid receiver fingerprint.".to_string())?;
    let own_id = certs::load_or_generate(cert_path, key_path)?;
    let client_cfg = tls::build_pinned_mtls_client_config(
        expected_fp,
        own_id.cert_der,
        own_id.key_der,
        provider,
    )?;
    let body = serde_json::json!({
        "pairId": pair.pair_id,
        "action": if accept { "confirm" } else { "cancel" },
    });
    let addr = SocketAddr::new(pair.ip, pair.port);
    let (sc, sr) = post_small_https(
        addr,
        PATH_PAIR_CONFIRM,
        &serde_json::to_vec(&body).unwrap_or_default(),
        client_cfg,
    )
    .map_err(|e| e.plain_message())?;
    if !(200..300).contains(&sc) {
        return Err(format!("Pairing confirm failed (HTTP {sc})."));
    }
    let v: serde_json::Value = serde_json::from_str(&sr).unwrap_or_default();
    Ok(v["status"].as_str().unwrap_or("pending").to_string())
}

pub fn pair_poll_status(
    pair: &OutgoingPair,
    cert_path: &std::path::Path,
    key_path: &std::path::Path,
    provider: Arc<CryptoProvider>,
) -> Result<String, String> {
    let expected_fp = parse_sha256_hex(&pair.receiver_fingerprint)
        .ok_or_else(|| "Invalid receiver fingerprint.".to_string())?;
    let own_id = certs::load_or_generate(cert_path, key_path)?;
    let client_cfg = tls::build_pinned_mtls_client_config(
        expected_fp,
        own_id.cert_der,
        own_id.key_der,
        provider,
    )?;
    let addr = SocketAddr::new(pair.ip, pair.port);
    let path = format!("{PATH_PAIR_STATUS}?pairId={}", urlencode(&pair.pair_id));
    let (sc, sr) = get_small_https(addr, &path, client_cfg).map_err(|e| e.plain_message())?;
    if !(200..300).contains(&sc) {
        return Err(format!("Pairing status failed (HTTP {sc})."));
    }
    let v: serde_json::Value = serde_json::from_str(&sr).unwrap_or_default();
    Ok(v["status"].as_str().unwrap_or("pending").to_string())
}

/// Sends plain UTF-8 clipboard text over pinned mTLS (never logs content, max 64 KB).
pub fn send_clipboard_mtls(
    target: &SendTarget,
    cert_path: &std::path::Path,
    key_path: &std::path::Path,
    text: &str,
    provider: Arc<CryptoProvider>,
) -> Result<(), SendError> {
    let bytes = text.as_bytes();
    if bytes.is_empty() || text.trim().is_empty() {
        return Err(SendError::Failed("Nothing copied.".to_string()));
    }
    if bytes.len() > crate::clipboard::MAX_CLIPBOARD_BYTES {
        return Err(SendError::Failed("Clipboard text is too large (max 64 KB).".to_string()));
    }
    let expected_fp = parse_sha256_hex(&target.fingerprint).ok_or(SendError::FingerprintMismatch)?;
    let own_id = certs::load_or_generate(cert_path, key_path).map_err(SendError::Failed)?;
    let client_cfg = tls::build_pinned_mtls_client_config(expected_fp, own_id.cert_der, own_id.key_der, provider)
        .map_err(SendError::Failed)?;
    let addr = SocketAddr::new(target.ip, target.port);
    let (status, resp) = post_small_https(addr, PATH_CLIPBOARD, bytes, client_cfg)?;
    match status {
        200..=299 => Ok(()),
        401 => Err(SendError::Rejected("Pair securely to send clipboard.".to_string())),
        403 if resp.to_ascii_lowercase().contains("device is blocked") => Err(SendError::BlockedByReceiver),
        403 => Err(SendError::Rejected("Pair securely to send clipboard.".to_string())),
        404 | 405 | 501 => Err(SendError::Rejected("Clipboard isn't supported on that device.".to_string())),
        413 => Err(SendError::Failed("Clipboard text is too large (max 64 KB).".to_string())),
        429 => Err(SendError::RateLimited),
        _ => Err(SendError::Failed("Could not send clipboard.".to_string())),
    }
}

/// Streams files to a paired peer over strictly pinned HTTPS (presenting mTLS client cert
/// when identity paths are provided) using a fixed 64 KiB buffer.
/// Never logs PINs, tokens, or query strings.
#[cfg(test)]
pub fn send_files_streaming(
    target: &SendTarget,
    sender_alias: &str,
    listen_port: u16,
    pin: &str,
    files: &[PathBuf],
    provider: Arc<CryptoProvider>,
    cancel: Arc<AtomicBool>,
    mut on_progress: impl FnMut(SendProgress),
) -> Result<SendOutcome, SendError> {
    send_files_streaming_mtls(target, sender_alias, listen_port, pin, None, files, provider, cancel, &mut on_progress)
}

pub fn send_files_streaming_mtls(
    target: &SendTarget,
    sender_alias: &str,
    listen_port: u16,
    pin: &str,
    mtls_identity: Option<(&std::path::Path, &std::path::Path)>,
    files: &[PathBuf],
    provider: Arc<CryptoProvider>,
    cancel: Arc<AtomicBool>,
    mut on_progress: impl FnMut(SendProgress),
) -> Result<SendOutcome, SendError> {
    if files.is_empty() {
        return Ok(SendOutcome {
            files_sent: 0,
            bytes_sent: 0,
            skipped_count: 0,
        });
    }
    let expected_fp = parse_sha256_hex(&target.fingerprint).ok_or(SendError::FingerprintMismatch)?;
    let client_cfg = if let Some((cert_path, key_path)) = mtls_identity {
        let own_id = certs::load_or_generate(cert_path, key_path).map_err(SendError::Failed)?;
        tls::build_pinned_mtls_client_config(expected_fp, own_id.cert_der, own_id.key_der, provider)
            .map_err(SendError::Failed)?
    } else {
        tls::build_pinned_client_config(expected_fp, provider).map_err(SendError::Failed)?
    };

    let (outgoing, file_map, total_bytes, skipped_count) = collect_readable_files(files);
    if file_map.is_empty() {
        let word = if skipped_count == 1 { "file" } else { "files" };
        return Err(SendError::Failed(format!(
            "{skipped_count} {word} could not be read. Nothing was sent."
        )));
    }
    if skipped_count > 0 {
        log::warn(&format!("sender skipped {skipped_count} unreadable file(s) from batch"));
    }

    let prep_body = serde_json::to_vec(&PrepareReq {
        info: SenderInfo {
            alias: sender_alias,
            version: PROTOCOL_VERSION,
            device_model: DEVICE_MODEL,
            device_type: DEVICE_TYPE,
            fingerprint: "",
            port: listen_port,
            protocol: PROTOCOL_NAME,
            download: false,
        },
        files: outgoing,
    })
    .map_err(|e| SendError::Failed(format!("Failed to prepare metadata: {e}")))?;

    let addr = SocketAddr::new(target.ip, target.port);
    let prep_path = if pin.is_empty() {
        PATH_PREPARE_UPLOAD.to_string()
    } else {
        format!("{PATH_PREPARE_UPLOAD}?pin={}", urlencode(pin))
    };
    let (status, resp_body) = post_small_https(addr, &prep_path, &prep_body, Arc::clone(&client_cfg))?;

    match status {
        204 => {
            return Ok(SendOutcome {
                files_sent: 0,
                bytes_sent: 0,
                skipped_count,
            });
        }
        401 => return Err(SendError::InvalidPin),
        403 if resp_body.to_ascii_lowercase().contains("device is blocked") => {
            return Err(SendError::BlockedByReceiver);
        }
        403 => return Err(SendError::Rejected("The device rejected the transfer (it may be paused).".to_string())),
        409 => return Err(SendError::Busy),
        429 => return Err(SendError::RateLimited),
        500 if resp_body.to_ascii_lowercase().contains("space") => return Err(SendError::InsufficientSpace),
        200..=299 => {}
        code => return Err(SendError::Failed(format!("Device returned HTTP {code}."))),
    }

    let session: PrepareResp = serde_json::from_str(&resp_body)
        .map_err(|_| SendError::Failed("Invalid response from receiver.".to_string()))?;

    let start = Instant::now();
    let mut bytes_sent: u64 = 0;
    let mut last_emit = Instant::now();
    let total_files = file_map.len();
    let mut buf = vec![0u8; STREAM_BUF_BYTES];

    let initial_label = file_map
        .first()
        .and_then(|(_, p, _)| p.file_name())
        .map(|n| n.to_string_lossy().to_string())
        .unwrap_or_default();
    on_progress(SendProgress {
        files_done: 0,
        files_total: total_files,
        bytes_sent: 0,
        bytes_total: total_bytes,
        bytes_per_sec: 0.0,
        current_file: initial_label,
    });

    for (done_idx, (file_id, path, size)) in file_map.iter().enumerate() {
        if cancel.load(Ordering::Acquire) {
            send_cancel_https(addr, &session.session_id, Arc::clone(&client_cfg));
            return Err(SendError::Cancelled);
        }

        let Some(token) = session.files.get(file_id) else {
            send_cancel_https(addr, &session.session_id, Arc::clone(&client_cfg));
            return Err(SendError::Failed("Receiver did not provide an upload token.".to_string()));
        };

        let label = path
            .file_name()
            .map(|n| n.to_string_lossy().to_string())
            .unwrap_or_default();

        let mut f = File::open(path)
            .map_err(|e| {
                send_cancel_https(addr, &session.session_id, Arc::clone(&client_cfg));
                SendError::Failed(format!("Failed to open {label}: {e}"))
            })?;

        let tcp = match TcpStream::connect_timeout(&addr, Duration::from_secs(5)) {
            Ok(s) => s,
            Err(e) => {
                log::warn(&format!("upload connect failed: {e}"));
                send_cancel_https(addr, &session.session_id, Arc::clone(&client_cfg));
                return Err(SendError::Unreachable);
            }
        };
        let _ = tcp.set_read_timeout(Some(IO_TIMEOUT));
        let _ = tcp.set_write_timeout(Some(IO_TIMEOUT));
        let _ = tcp.set_nodelay(true);
        let tcp_for_cancel = tcp.try_clone().ok();

        let conn = ClientConnection::new(Arc::clone(&client_cfg), ServerName::from(target.ip))
            .map_err(|e| SendError::Failed(format!("TLS init failed: {e}")))?;
        let mut tls = StreamOwned::new(conn, tcp);

        let upload_path = format!(
            "{PATH_UPLOAD}?sessionId={}&fileId={}&token={}",
            urlencode(&session.session_id),
            urlencode(file_id),
            urlencode(token)
        );
        let hdr = format!(
            "POST {upload_path} HTTP/1.1\r\nHost: {addr}\r\nContent-Type: application/octet-stream\r\nContent-Length: {size}\r\nConnection: close\r\n\r\n"
        );
        if let Err(e) = tls.write_all(hdr.as_bytes()) {
            let mapped = map_io_tls_error(&e);
            if matches!(mapped, SendError::FingerprintMismatch) {
                return Err(mapped);
            }
            send_cancel_https(addr, &session.session_id, Arc::clone(&client_cfg));
            return Err(mapped);
        }

        let mut remaining = *size;
        while remaining > 0 {
            if cancel.load(Ordering::Acquire) {
                if let Some(s) = tcp_for_cancel.as_ref() {
                    let _ = s.shutdown(Shutdown::Both);
                }
                drop(tls);
                send_cancel_https(addr, &session.session_id, Arc::clone(&client_cfg));
                return Err(SendError::Cancelled);
            }
            let want = (remaining as usize).min(buf.len());
            let n = match f.read(&mut buf[..want]) {
                Ok(0) => {
                    send_cancel_https(addr, &session.session_id, Arc::clone(&client_cfg));
                    return Err(SendError::Failed(format!("File {label} changed size during send.")));
                }
                Ok(n) => n,
                Err(e) => {
                    send_cancel_https(addr, &session.session_id, Arc::clone(&client_cfg));
                    return Err(SendError::Failed(format!("Read error on {label}: {e}")));
                }
            };
            if let Err(e) = tls.write_all(&buf[..n]) {
                if cancel.load(Ordering::Acquire) {
                    send_cancel_https(addr, &session.session_id, Arc::clone(&client_cfg));
                    return Err(SendError::Cancelled);
                }
                send_cancel_https(addr, &session.session_id, Arc::clone(&client_cfg));
                return Err(SendError::Failed(format!("Send interrupted: {e}")));
            }
            remaining -= n as u64;
            bytes_sent += n as u64;
            if last_emit.elapsed() >= Duration::from_millis(120) {
                last_emit = Instant::now();
                let secs = start.elapsed().as_secs_f64().max(0.05);
                on_progress(SendProgress {
                    files_done: done_idx,
                    files_total: total_files,
                    bytes_sent,
                    bytes_total: total_bytes,
                    bytes_per_sec: bytes_sent as f64 / secs,
                    current_file: label.clone(),
                });
            }
        }
        if let Err(e) = tls.flush() {
            if cancel.load(Ordering::Acquire) {
                send_cancel_https(addr, &session.session_id, Arc::clone(&client_cfg));
                return Err(SendError::Cancelled);
            }
            send_cancel_https(addr, &session.session_id, Arc::clone(&client_cfg));
            return Err(SendError::Failed(format!("Send interrupted: {e}")));
        }

        let code = match read_status_only(&mut tls) {
            Ok(c) => c,
            Err(e) => {
                if cancel.load(Ordering::Acquire) {
                    send_cancel_https(addr, &session.session_id, Arc::clone(&client_cfg));
                    return Err(SendError::Cancelled);
                }
                send_cancel_https(addr, &session.session_id, Arc::clone(&client_cfg));
                return Err(SendError::Failed(e));
            }
        };
        tls.conn.send_close_notify();
        let _ = tls.flush();

        if !(200..300).contains(&code) {
            send_cancel_https(addr, &session.session_id, Arc::clone(&client_cfg));
            return Err(match code {
                422 => SendError::Failed("Receiver reported a checksum mismatch.".to_string()),
                403 => SendError::Rejected("Receiver rejected the upload.".to_string()),
                _ => SendError::Failed(format!("Receiver returned HTTP {code}.")),
            });
        }

        let secs = start.elapsed().as_secs_f64().max(0.05);
        on_progress(SendProgress {
            files_done: done_idx + 1,
            files_total: total_files,
            bytes_sent,
            bytes_total: total_bytes,
            bytes_per_sec: bytes_sent as f64 / secs,
            current_file: label,
        });
    }

    log::info(&format!(
        "sent {total_files} file(s) to {:?} ({} B)",
        target.alias, total_bytes
    ));
    Ok(SendOutcome {
        files_sent: total_files,
        bytes_sent,
        skipped_count,
    })
}

fn get_small_https(
    addr: SocketAddr,
    path_and_query: &str,
    client_cfg: Arc<rustls::ClientConfig>,
) -> Result<(u16, String), SendError> {
    let tcp = TcpStream::connect_timeout(&addr, Duration::from_secs(5)).map_err(|e| {
        log::warn(&format!("sender connect failed: {e}"));
        SendError::Unreachable
    })?;
    let _ = tcp.set_read_timeout(Some(IO_TIMEOUT));
    let _ = tcp.set_write_timeout(Some(IO_TIMEOUT));
    let _ = tcp.set_nodelay(true);

    let conn = ClientConnection::new(client_cfg, ServerName::from(addr.ip()))
        .map_err(|e| SendError::Failed(format!("TLS init failed: {e}")))?;
    let mut tls = StreamOwned::new(conn, tcp);
    let req = format!("GET {path_and_query} HTTP/1.1\r\nHost: {addr}\r\nConnection: close\r\n\r\n");
    tls.write_all(req.as_bytes())
        .and_then(|()| tls.flush())
        .map_err(|e| map_io_tls_error(&e))?;
    read_http_status_and_body(&mut tls)
}

fn post_small_https(
    addr: SocketAddr,
    path_and_query: &str,
    body: &[u8],
    client_cfg: Arc<rustls::ClientConfig>,
) -> Result<(u16, String), SendError> {
    let tcp = TcpStream::connect_timeout(&addr, Duration::from_secs(5)).map_err(|e| {
        log::warn(&format!("sender connect failed: {e}"));
        SendError::Unreachable
    })?;
    let _ = tcp.set_read_timeout(Some(IO_TIMEOUT));
    let _ = tcp.set_write_timeout(Some(IO_TIMEOUT));
    let _ = tcp.set_nodelay(true);

    let conn = ClientConnection::new(client_cfg, ServerName::from(addr.ip()))
        .map_err(|e| SendError::Failed(format!("TLS init failed: {e}")))?;
    let mut tls = StreamOwned::new(conn, tcp);

    let req = format!(
        "POST {path_and_query} HTTP/1.1\r\nHost: {addr}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
        body.len()
    );
    tls.write_all(req.as_bytes())
        .and_then(|()| tls.write_all(body))
        .and_then(|()| tls.flush())
        .map_err(|e| map_io_tls_error(&e))?;

    read_http_status_and_body(&mut tls)
}

fn read_http_status_and_body(stream: &mut (impl Read + Write)) -> Result<(u16, String), SendError> {
    crate::http::read_small_http_response(stream).map_err(|e| match e {
        crate::http::ResponseReadError::Io(io_err) => map_io_tls_error(&io_err),
        crate::http::ResponseReadError::TooLarge(m)
        | crate::http::ResponseReadError::Malformed(m) => SendError::Failed(m),
    })
}

fn read_status_only(stream: &mut impl Read) -> Result<u16, String> {
    crate::http::read_status_line_code(stream).map_err(|e| e.to_string())
}

fn send_cancel_https(addr: SocketAddr, session_id: &str, client_cfg: Arc<rustls::ClientConfig>) {
    let path = format!("{PATH_CANCEL}?sessionId={}", urlencode(session_id));
    let _ = post_small_https(addr, &path, &[], client_cfg);
}

fn map_io_tls_error(e: &std::io::Error) -> SendError {
    let msg = e.to_string().to_ascii_lowercase();
    if msg.contains("fingerprint") {
        SendError::FingerprintMismatch
    } else if msg.contains("timed out") || msg.contains("refused") || msg.contains("unreachable") {
        log::warn(&format!("sender unreachable: {e}"));
        SendError::Unreachable
    } else {
        SendError::Failed("Connection failed while sending.".to_string())
    }
}

fn urlencode(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for b in s.bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b'~') {
            out.push(b as char);
        } else {
            out.push('%');
            const HEX: &[u8; 16] = b"0123456789ABCDEF";
            out.push(HEX[(b >> 4) as usize] as char);
            out.push(HEX[(b & 0x0f) as usize] as char);
        }
    }
    out
}

fn collect_readable_files(
    files: &[PathBuf],
) -> (HashMap<String, OutgoingMeta>, Vec<(String, PathBuf, u64)>, u64, usize) {
    let mut outgoing = HashMap::with_capacity(files.len());
    let mut file_map: Vec<(String, PathBuf, u64)> = Vec::with_capacity(files.len());
    let mut total_bytes: u64 = 0;
    let mut skipped: usize = 0;

    for (idx, path) in files.iter().enumerate() {
        let Ok(meta) = std::fs::metadata(path) else {
            skipped += 1;
            continue;
        };
        if !meta.is_file() || File::open(path).is_err() {
            skipped += 1;
            continue;
        }
        let size = meta.len();
        let name = path
            .file_name()
            .map(|n| n.to_string_lossy().to_string())
            .unwrap_or_else(|| format!("file_{idx}"));
        let id = format!("f{}", file_map.len());
        total_bytes = total_bytes.saturating_add(size);
        outgoing.insert(
            id.clone(),
            OutgoingMeta {
                id: id.clone(),
                file_name: name,
                size,
                file_type: guess_mime(path).to_string(),
            },
        );
        file_map.push((id, path.clone(), size));
    }

    (outgoing, file_map, total_bytes, skipped)
}

fn guess_mime(path: &PathBuf) -> &'static str {
    match path
        .extension()
        .and_then(|e| e.to_str())
        .map(|s| s.to_ascii_lowercase())
        .as_deref()
    {
        Some("jpg" | "jpeg") => "image/jpeg",
        Some("png") => "image/png",
        Some("webp") => "image/webp",
        Some("mp4" | "mkv" | "mov") => "video/mp4",
        Some("pdf") => "application/pdf",
        Some("txt") => "text/plain",
        Some("apk") => "application/vnd.android.package-archive",
        _ => "application/octet-stream",
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::certs::cert_sha256_hex;
    use rcgen::{CertificateParams, KeyPair, PKCS_ECDSA_P256_SHA256};
    use rustls::ServerConfig;
    use rustls::pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer};
    use std::net::TcpListener;
    use std::thread;

    #[test]
    fn mismatch_blocks_send_without_sending_pin() {
        let kp = KeyPair::generate_for(&PKCS_ECDSA_P256_SHA256).unwrap();
        let cert = CertificateParams::new(vec!["localhost".into()])
            .unwrap()
            .self_signed(&kp)
            .unwrap();
        let der = cert.der().to_vec();
        let _real_fp = cert_sha256_hex(&der);
        let provider = tls::build_provider();
        let server_cfg = Arc::new(
            ServerConfig::builder_with_provider(Arc::clone(&provider))
                .with_safe_default_protocol_versions()
                .unwrap()
                .with_no_client_auth()
                .with_single_cert(
                    vec![CertificateDer::from(der)],
                    PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(kp.serialize_der())),
                )
                .unwrap(),
        );

        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let saw_app_bytes = Arc::new(AtomicBool::new(false));
        let flag = Arc::clone(&saw_app_bytes);

        let st = thread::spawn(move || {
            if let Ok((sock, _)) = listener.accept() {
                let conn = rustls::ServerConnection::new(server_cfg).unwrap();
                let mut stream = rustls::StreamOwned::new(conn, sock);
                let mut buf = [0u8; 64];
                if let Ok(n) = stream.read(&mut buf)
                    && n > 0
                {
                    flag.store(true, Ordering::SeqCst);
                }
            }
        });

        let tmp = std::env::temp_dir().join("dropit_mismatch_test.txt");
        std::fs::write(&tmp, b"secret-data").unwrap();
        let target = SendTarget {
            ip: addr.ip(),
            port: addr.port(),
            alias: "Peer".into(),
            fingerprint: "00".repeat(32), // wrong fingerprint
        };
        let res = send_files_streaming(
            &target,
            "Sender",
            53317,
            "654321",
            &[tmp.clone()],
            provider,
            Arc::new(AtomicBool::new(false)),
            |_| {},
        );
        let _ = std::fs::remove_file(&tmp);
        let _ = st.join();

        assert!(matches!(res, Err(SendError::FingerprintMismatch)));
        assert!(!saw_app_bytes.load(Ordering::SeqCst), "PIN/data must NOT be sent on mismatch!");
    }

    fn make_test_server(
        provider: &Arc<CryptoProvider>,
    ) -> (TcpListener, String, Arc<ServerConfig>) {
        let kp = KeyPair::generate_for(&PKCS_ECDSA_P256_SHA256).unwrap();
        let cert = CertificateParams::new(vec!["localhost".into()])
            .unwrap()
            .self_signed(&kp)
            .unwrap();
        let der = cert.der().to_vec();
        let fp = cert_sha256_hex(&der);
        let server_cfg = Arc::new(
            ServerConfig::builder_with_provider(Arc::clone(provider))
                .with_safe_default_protocol_versions()
                .unwrap()
                .with_no_client_auth()
                .with_single_cert(
                    vec![CertificateDer::from(der)],
                    PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(kp.serialize_der())),
                )
                .unwrap(),
        );
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        (listener, fp, server_cfg)
    }

    fn read_http_head(stream: &mut (impl Read + Write)) -> (String, usize) {
        let mut raw = Vec::new();
        let mut b = [0u8; 1];
        while raw.len() < 8192 {
            if stream.read(&mut b).unwrap_or(0) == 0 {
                break;
            }
            raw.push(b[0]);
            if raw.ends_with(b"\r\n\r\n") {
                break;
            }
        }
        let head = String::from_utf8_lossy(&raw).to_string();
        let cl = head
            .lines()
            .find_map(|l| {
                let (k, v) = l.split_once(':')?;
                if k.trim().eq_ignore_ascii_case("content-length") {
                    v.trim().parse::<usize>().ok()
                } else {
                    None
                }
            })
            .unwrap_or(0);
        (head, cl)
    }

    #[test]
    fn wrong_pin_returns_invalid_pin() {
        let provider = tls::build_provider();
        let (listener, fp, server_cfg) = make_test_server(&provider);
        let addr = listener.local_addr().unwrap();

        let st = thread::spawn(move || {
            let (sock, _) = listener.accept().unwrap();
            let conn = rustls::ServerConnection::new(server_cfg).unwrap();
            let mut stream = rustls::StreamOwned::new(conn, sock);
            let (_head, cl) = read_http_head(&mut stream);
            let mut body = vec![0u8; cl];
            let _ = stream.read_exact(&mut body);
            let resp = "HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
            let _ = stream.write_all(resp.as_bytes());
            let _ = stream.flush();
        });

        let tmp = std::env::temp_dir().join("dropit_wrong_pin_test.txt");
        std::fs::write(&tmp, b"hello").unwrap();
        let target = SendTarget {
            ip: addr.ip(),
            port: addr.port(),
            alias: "Peer".into(),
            fingerprint: fp,
        };
        let res = send_files_streaming(
            &target,
            "Sender",
            53317,
            "000000",
            &[tmp.clone()],
            provider,
            Arc::new(AtomicBool::new(false)),
            |_| {},
        );
        let _ = std::fs::remove_file(&tmp);
        let _ = st.join();
        assert!(matches!(res, Err(SendError::InvalidPin)));
    }

    #[test]
    fn cancel_sends_protocol_cancel_and_returns_cancelled() {
        let provider = tls::build_provider();
        let (listener, fp, server_cfg) = make_test_server(&provider);
        let addr = listener.local_addr().unwrap();
        let cancel_flag = Arc::new(AtomicBool::new(false));
        let cancel_for_server = Arc::clone(&cancel_flag);
        let saw_cancel = Arc::new(AtomicBool::new(false));
        let saw_cancel_srv = Arc::clone(&saw_cancel);

        let st = thread::spawn(move || {
            // 1. /prepare-upload
            {
                let (sock, _) = listener.accept().unwrap();
                let conn = rustls::ServerConnection::new(Arc::clone(&server_cfg)).unwrap();
                let mut stream = rustls::StreamOwned::new(conn, sock);
                let (_head, cl) = read_http_head(&mut stream);
                let mut body = vec![0u8; cl];
                let _ = stream.read_exact(&mut body);
                let resp_body = r#"{"sessionId":"sess-1","files":{"f0":"tok-0"}}"#;
                let resp = format!(
                    "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{resp_body}",
                    resp_body.len()
                );
                let _ = stream.write_all(resp.as_bytes());
                let _ = stream.flush();
            }
            // 2. /upload - trigger cancel after first chunk
            {
                let (sock, _) = listener.accept().unwrap();
                let conn = rustls::ServerConnection::new(Arc::clone(&server_cfg)).unwrap();
                let mut stream = rustls::StreamOwned::new(conn, sock);
                let (_head, _cl) = read_http_head(&mut stream);
                let mut chunk = [0u8; 1024];
                let _ = stream.read(&mut chunk);
                cancel_for_server.store(true, Ordering::Release);
            }
            // 3. /cancel
            {
                let (sock, _) = listener.accept().unwrap();
                let conn = rustls::ServerConnection::new(server_cfg).unwrap();
                let mut stream = rustls::StreamOwned::new(conn, sock);
                let (head, _cl) = read_http_head(&mut stream);
                if head.starts_with("POST /api/localsend/v2/cancel?sessionId=sess-1") {
                    saw_cancel_srv.store(true, Ordering::SeqCst);
                }
                let resp = "HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
                let _ = stream.write_all(resp.as_bytes());
                let _ = stream.flush();
            }
        });

        let tmp = std::env::temp_dir().join("dropit_cancel_test.bin");
        // Write 512 KiB so the streaming loop runs multiple 64 KiB chunks.
        std::fs::write(&tmp, vec![7u8; 512 * 1024]).unwrap();
        let target = SendTarget {
            ip: addr.ip(),
            port: addr.port(),
            alias: "Peer".into(),
            fingerprint: fp,
        };
        let res = send_files_streaming(
            &target,
            "Sender",
            53317,
            "123456",
            &[tmp.clone()],
            provider,
            cancel_flag,
            |_| {},
        );
        let _ = std::fs::remove_file(&tmp);
        let _ = st.join();
        assert!(matches!(res, Err(SendError::Cancelled)));
        assert!(saw_cancel.load(Ordering::SeqCst), "POST /cancel must be sent on cancel");
    }

    #[test]
    fn blocked_by_receiver_maps_correctly() {
        let provider = tls::build_provider();
        let (listener, fp, server_cfg) = make_test_server(&provider);
        let addr = listener.local_addr().unwrap();

        let st = thread::spawn(move || {
            let (sock, _) = listener.accept().unwrap();
            let conn = rustls::ServerConnection::new(server_cfg).unwrap();
            let mut stream = rustls::StreamOwned::new(conn, sock);
            let (_head, cl) = read_http_head(&mut stream);
            let mut body = vec![0u8; cl];
            let _ = stream.read_exact(&mut body);
            let resp_body = "Device is blocked. Pair again to send.";
            let resp = format!(
                "HTTP/1.1 403 Forbidden\r\nContent-Type: text/plain\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{resp_body}",
                resp_body.len()
            );
            let _ = stream.write_all(resp.as_bytes());
            let _ = stream.flush();
        });

        let tmp = std::env::temp_dir().join("dropit_blocked_test.bin");
        std::fs::write(&tmp, b"hello").unwrap();
        let target = SendTarget {
            ip: addr.ip(),
            port: addr.port(),
            alias: "Phone".into(),
            fingerprint: fp,
        };
        let res = send_files_streaming(
            &target,
            "Laptop",
            53317,
            "",
            &[tmp.clone()],
            provider,
            Arc::new(AtomicBool::new(false)),
            |_| {},
        );
        let _ = std::fs::remove_file(&tmp);
        let _ = st.join();
        assert!(matches!(res, Err(SendError::BlockedByReceiver)));
    }

    #[test]
    fn small_response_readers_enforce_header_line_count_total_and_body_limits() {
        use std::io::Cursor;

        // 1. 1 MB status line without newline must fail.
        let huge_status = vec![b'A'; 1024 * 1024];
        assert!(read_status_only(&mut Cursor::new(huge_status.clone())).is_err(), "read_status_only must reject 1 MB status line");
        assert!(read_http_status_and_body(&mut Cursor::new(huge_status)).is_err(), "read_http_status_and_body must reject 1 MB status line");

        // 2. 1 MB header line without newline must fail.
        let mut huge_hdr = b"HTTP/1.1 200 OK\r\nX-Big: ".to_vec();
        huge_hdr.extend(std::iter::repeat_n(b'A', 1024 * 1024));
        assert!(read_http_status_and_body(&mut Cursor::new(huge_hdr)).is_err(), "must reject 1 MB header line");

        // 3. More than 64 headers must fail.
        let mut many_hdrs = String::from("HTTP/1.1 200 OK\r\n");
        for i in 0..65 {
            many_hdrs.push_str(&format!("X-H{i}: v\r\n"));
        }
        many_hdrs.push_str("\r\n");
        assert!(read_http_status_and_body(&mut Cursor::new(many_hdrs.into_bytes())).is_err(), "must reject >64 headers");

        // 4. Total headers over 16 KB must fail.
        let mut total_hdrs = String::from("HTTP/1.1 200 OK\r\n");
        let val_2k = "B".repeat(2048);
        for i in 0..9 {
            total_hdrs.push_str(&format!("X-Big{i}: {val_2k}\r\n"));
        }
        total_hdrs.push_str("\r\n");
        assert!(read_http_status_and_body(&mut Cursor::new(total_hdrs.into_bytes())).is_err(), "must reject >16 KB total headers");

        // 5. Oversize small body (>1 MB) must fail instead of truncating.
        let mut big_body = format!("HTTP/1.1 200 OK\r\nContent-Length: {}\r\n\r\n", 1024 * 1024 + 1).into_bytes();
        big_body.extend(std::iter::repeat_n(b'x', 1024 * 1024 + 1));
        assert!(read_http_status_and_body(&mut Cursor::new(big_body)).is_err(), "must reject >1 MB small body");

        // 6. Normal prepare-upload response with 2000 files (~152 KB) must parse without truncation.
        let mut files = serde_json::Map::new();
        for i in 0..2000 {
            files.insert(format!("f{i}"), serde_json::Value::String("a".repeat(64)));
        }
        let prep_json = serde_json::json!({ "sessionId": "sess1", "files": files }).to_string();
        assert!(prep_json.len() > 64 * 1024 && prep_json.len() < 1024 * 1024);
        let prep_resp = format!("HTTP/1.1 200 OK\r\nContent-Length: {}\r\n\r\n{prep_json}", prep_json.len());
        let (st, body) = read_http_status_and_body(&mut Cursor::new(prep_resp.into_bytes())).unwrap();
        assert_eq!(st, 200);
        assert_eq!(body, prep_json);

        // 7. Normal pairing/info/clipboard/error response still parses.
        let err_resp = b"HTTP/1.1 403 Forbidden\r\nContent-Length: 14\r\n\r\nDevice blocked";
        let (st, body) = read_http_status_and_body(&mut Cursor::new(err_resp.to_vec())).unwrap();
        assert_eq!(st, 403);
        assert_eq!(body, "Device blocked");

        // 8. Truncated Content-Length body must fail instead of returning partial zero-filled bytes.
        let trunc_resp = b"HTTP/1.1 200 OK\r\nContent-Length: 20\r\n\r\nshort";
        assert!(read_http_status_and_body(&mut Cursor::new(trunc_resp.to_vec())).is_err());

        // 9. File streaming remains uncapped by the 1 MB small-response limit.
        let provider = tls::build_provider();
        let (listener, fp, server_cfg) = make_test_server(&provider);
        let addr = listener.local_addr().unwrap();
        let file_size = 1024 * 1024 + 128 * 1024;
        let received_len = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let received_clone = Arc::clone(&received_len);

        let st = thread::spawn(move || {
            for i in 0..2 {
                let (sock, _) = listener.accept().unwrap();
                let conn = rustls::ServerConnection::new(Arc::clone(&server_cfg)).unwrap();
                let mut stream = rustls::StreamOwned::new(conn, sock);
                let (_head, cl) = read_http_head(&mut stream);
                let mut buf = vec![0u8; cl];
                stream.read_exact(&mut buf).unwrap();
                if i == 0 {
                    let body = r#"{"sessionId":"s1","files":{"f0":"tok0"}}"#;
                    let resp = format!(
                        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                        body.len()
                    );
                    let _ = stream.write_all(resp.as_bytes());
                } else {
                    received_clone.store(buf.len(), Ordering::SeqCst);
                    let _ = stream.write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
                }
                let _ = stream.flush();
            }
        });

        let tmp = std::env::temp_dir().join("dropit_stream_gt1mb_test.bin");
        std::fs::write(&tmp, vec![0x5Au8; file_size]).unwrap();
        let target = SendTarget {
            ip: addr.ip(),
            port: addr.port(),
            alias: "Peer".into(),
            fingerprint: fp,
        };
        let send_res = send_files_streaming(
            &target,
            "Laptop",
            53317,
            "123456",
            &[tmp.clone()],
            provider,
            Arc::new(AtomicBool::new(false)),
            |_| {},
        );
        let _ = std::fs::remove_file(&tmp);
        let _ = st.join();
        assert!(send_res.is_ok(), "streaming >1 MB file must stay uncapped: {send_res:?}");
        assert_eq!(received_len.load(Ordering::SeqCst), file_size);
    }

    #[test]
    fn collect_readable_files_skips_unreadable_and_keeps_valid_batch() {
        let tmp_dir = std::env::temp_dir().join("dropit_batch_skip_test");
        let _ = std::fs::create_dir_all(&tmp_dir);
        let ok1 = tmp_dir.join("ok1.txt");
        let ok2 = tmp_dir.join("ok2.txt");
        let missing = tmp_dir.join("does_not_exist.bin");
        std::fs::write(&ok1, b"hello").unwrap();
        std::fs::write(&ok2, b"world!").unwrap();

        let (outgoing, file_map, total, skipped) =
            collect_readable_files(&[ok1.clone(), missing.clone(), ok2.clone()]);
        assert_eq!(skipped, 1);
        assert_eq!(file_map.len(), 2);
        assert_eq!(outgoing.len(), 2);
        assert_eq!(total, 11);

        let (_, empty_map, _, all_skipped) = collect_readable_files(&[missing]);
        assert!(empty_map.is_empty());
        assert_eq!(all_skipped, 1);

        let _ = std::fs::remove_dir_all(&tmp_dir);
    }

    #[test]
    fn send_all_unreadable_files_errors_without_connecting() {
        let missing = std::env::temp_dir().join("dropit_definitely_missing_928374.bin");
        let target = SendTarget {
            ip: std::net::IpAddr::V4(std::net::Ipv4Addr::LOCALHOST),
            port: 1, // unreachable; must fail before connect
            alias: "Peer".into(),
            fingerprint: "AA".repeat(32),
        };
        let provider = tls::build_provider();
        let mut progress_calls = 0usize;
        let res = send_files_streaming(
            &target,
            "Laptop",
            53317,
            "123456",
            &[missing],
            provider,
            Arc::new(AtomicBool::new(false)),
            |_| progress_calls += 1,
        );
        match res {
            Err(SendError::Failed(msg)) => {
                assert!(msg.contains("1 file could not be read"), "unexpected message: {msg}");
                assert!(msg.contains("Nothing was sent."), "unexpected message: {msg}");
            }
            other => panic!("expected Failed for all-unreadable batch, got {other:?}"),
        }
        assert_eq!(progress_calls, 0);
    }

    #[test]
    fn send_mixed_batch_reports_skipped_count_and_excludes_from_progress_totals() {
        let provider = tls::build_provider();
        let (listener, fp, server_cfg) = make_test_server(&provider);
        let addr = listener.local_addr().unwrap();
        let st = thread::spawn(move || {
            for i in 0..2 {
                let (sock, _) = listener.accept().unwrap();
                let conn = rustls::ServerConnection::new(Arc::clone(&server_cfg)).unwrap();
                let mut stream = rustls::StreamOwned::new(conn, sock);
                let (_head, cl) = read_http_head(&mut stream);
                let mut buf = vec![0u8; cl];
                stream.read_exact(&mut buf).unwrap();
                if i == 0 {
                    let body = r#"{"sessionId":"s1","files":{"f0":"tok0"}}"#;
                    let resp = format!(
                        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                        body.len()
                    );
                    let _ = stream.write_all(resp.as_bytes());
                } else {
                    let _ = stream.write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
                }
                let _ = stream.flush();
            }
        });

        let tmp = std::env::temp_dir().join("dropit_mixed_skip_valid.bin");
        let missing = std::env::temp_dir().join("dropit_mixed_skip_missing.bin");
        std::fs::write(&tmp, b"1234567").unwrap();
        let target = SendTarget {
            ip: addr.ip(),
            port: addr.port(),
            alias: "Peer".into(),
            fingerprint: fp,
        };
        let mut progress = Vec::new();
        let res = send_files_streaming(
            &target,
            "Laptop",
            53317,
            "123456",
            &[tmp.clone(), missing],
            provider,
            Arc::new(AtomicBool::new(false)),
            |p| progress.push(p),
        );
        let _ = std::fs::remove_file(&tmp);
        let _ = st.join();
        let outcome = res.expect("mixed batch should succeed");
        assert_eq!(outcome, SendOutcome { files_sent: 1, bytes_sent: 7, skipped_count: 1 });
        assert!(!progress.is_empty());
        assert!(progress.iter().all(|p| p.files_total == 1 && p.bytes_total == 7));
    }
}
