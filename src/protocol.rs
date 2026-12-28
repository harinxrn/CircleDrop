use std::collections::HashMap;
use std::sync::Arc;

use serde::{Deserialize, Serialize};

use crate::config::SharedSettings;

pub const MULTICAST_ADDR: [u8; 4] = [224, 0, 0, 167];
pub const PROTOCOL_VERSION: &str = "2.0";
pub const PAIR_CAP_V1: u8 = 1;
pub const CLIPBOARD_CAP_V1: u8 = 1;
pub const DEVICE_MODEL: &str = "Windows";
pub const DEVICE_TYPE: &str = "desktop";
pub const PROTOCOL_NAME: &str = "https";
pub const DOWNLOAD_ENABLED: bool = false;

pub const PATH_REGISTER: &str = "/api/localsend/v2/register";
pub const PATH_INFO: &str = "/api/localsend/v2/info";
pub const PATH_PREPARE_UPLOAD: &str = "/api/localsend/v2/prepare-upload";
pub const PATH_UPLOAD: &str = "/api/localsend/v2/upload";
pub const PATH_CANCEL: &str = "/api/localsend/v2/cancel";

pub const PATH_PAIR_START: &str = "/api/circledrop/v1/pair/start";
pub const PATH_PAIR_REVEAL: &str = "/api/circledrop/v1/pair/reveal";
pub const PATH_PAIR_CONFIRM: &str = "/api/circledrop/v1/pair/confirm";
pub const PATH_PAIR_STATUS: &str = "/api/circledrop/v1/pair/status";
pub const PATH_CLIPBOARD: &str = "/api/circledrop/v1/clipboard";

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MulticastMessage {
    pub alias: String,
    pub version: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub device_model: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub device_type: Option<String>,
    pub fingerprint: String,
    pub port: u16,
    pub protocol: String,
    #[serde(default)]
    pub download: bool,
    #[serde(default)]
    pub announce: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub cd_pair: Option<u8>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub cd_clipboard: Option<u8>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RegisterRequest {
    pub alias: String,
    pub version: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub device_model: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub device_type: Option<String>,
    #[serde(default)]
    pub fingerprint: String,
    pub port: u16,
    pub protocol: String,
    #[serde(default)]
    pub download: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub cd_pair: Option<u8>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub cd_clipboard: Option<u8>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct InfoResponse {
    pub alias: String,
    pub version: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub device_model: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub device_type: Option<String>,
    pub fingerprint: String,
    pub download: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub cd_pair: Option<u8>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub cd_clipboard: Option<u8>,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PrepareUploadRequest {
    pub info: SenderInfo,
    pub files: HashMap<String, FileMetadata>,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SenderInfo {
    pub alias: String,
    #[allow(dead_code)]
    pub version: String,
    #[allow(dead_code)]
    #[serde(default)]
    pub device_model: Option<String>,
    #[allow(dead_code)]
    #[serde(default)]
    pub device_type: Option<String>,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FileMetadata {
    pub id: String,
    pub file_name: String,
    pub size: u64,
    #[allow(dead_code)]
    #[serde(default)]
    pub file_type: String,
    #[serde(default)]
    pub sha256: Option<String>,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PrepareUploadResponse {
    pub session_id: String,
    pub files: HashMap<String, String>,
}

#[derive(Clone)]
pub struct LocalIdentity {
    pub fingerprint: String,
    pub port: u16,
    pub settings: Arc<SharedSettings>,
}

impl LocalIdentity {
    pub fn alias(&self) -> String {
        self.settings.device_name()
    }

    pub fn announcement(&self, announce: bool) -> MulticastMessage {
        MulticastMessage {
            alias: self.alias(),
            version: PROTOCOL_VERSION.to_string(),
            device_model: Some(DEVICE_MODEL.to_string()),
            device_type: Some(DEVICE_TYPE.to_string()),
            fingerprint: self.fingerprint.clone(),
            port: self.port,
            protocol: PROTOCOL_NAME.to_string(),
            download: DOWNLOAD_ENABLED,
            announce,
            cd_pair: Some(PAIR_CAP_V1),
            cd_clipboard: Some(CLIPBOARD_CAP_V1),
        }
    }

    pub fn register_request(&self) -> RegisterRequest {
        RegisterRequest {
            alias: self.alias(),
            version: PROTOCOL_VERSION.to_string(),
            device_model: Some(DEVICE_MODEL.to_string()),
            device_type: Some(DEVICE_TYPE.to_string()),
            fingerprint: self.fingerprint.clone(),
            port: self.port,
            protocol: PROTOCOL_NAME.to_string(),
            download: DOWNLOAD_ENABLED,
            cd_pair: Some(PAIR_CAP_V1),
            cd_clipboard: Some(CLIPBOARD_CAP_V1),
        }
    }

    pub fn info_response(&self) -> InfoResponse {
        InfoResponse {
            alias: self.alias(),
            version: PROTOCOL_VERSION.to_string(),
            device_model: Some(DEVICE_MODEL.to_string()),
            device_type: Some(DEVICE_TYPE.to_string()),
            fingerprint: self.fingerprint.clone(),
            download: DOWNLOAD_ENABLED,
            cd_pair: Some(PAIR_CAP_V1),
            cd_clipboard: Some(CLIPBOARD_CAP_V1),
        }
    }
}

/// Formats bytes as uppercase hex (matching official LocalSend certificate fingerprints).
pub fn hex_encode_upper(bytes: &[u8]) -> String {
    hex_encode(bytes, b"0123456789ABCDEF")
}

/// Formats bytes as lowercase hex (for session IDs and file tokens).
pub fn hex_encode_lower(bytes: &[u8]) -> String {
    hex_encode(bytes, b"0123456789abcdef")
}

fn hex_encode(bytes: &[u8], alphabet: &[u8; 16]) -> String {
    let mut out = String::with_capacity(bytes.len() * 2);
    for &b in bytes {
        out.push(alphabet[(b >> 4) as usize] as char);
        out.push(alphabet[(b & 0x0f) as usize] as char);
    }
    out
}

/// Parses a 64-character hex SHA-256 fingerprint (case-insensitive, no separators).
pub fn parse_sha256_hex(s: &str) -> Option<[u8; 32]> {
    let bytes = s.as_bytes();
    if bytes.len() != 64 {
        return None;
    }
    let mut out = [0u8; 32];
    for i in 0..32 {
        let hi = hex_val(bytes[i * 2])?;
        let lo = hex_val(bytes[i * 2 + 1])?;
        out[i] = (hi << 4) | lo;
    }
    Some(out)
}

fn hex_val(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

/// Constant-time comparison of two 32-byte digests.
pub fn digest_eq(a: &[u8; 32], b: &[u8; 32]) -> bool {
    let mut diff = 0u8;
    for i in 0..32 {
        diff |= a[i] ^ b[i];
    }
    diff == 0
}

/// Constant-time comparison of secret strings (PINs, file tokens, session IDs).
pub fn secret_eq(a: &str, b: &str) -> bool {
    let ab = a.as_bytes();
    let bb = b.as_bytes();
    let mut diff = ab.len() ^ bb.len();
    let max_len = ab.len().max(bb.len());
    for i in 0..max_len {
        let x = *ab.get(i).unwrap_or(&0);
        let y = *bb.get(i).unwrap_or(&0);
        diff |= (x ^ y) as usize;
    }
    diff == 0
}
