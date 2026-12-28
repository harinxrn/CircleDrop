use std::fs::{self, OpenOptions};
use std::io::Write;
use std::os::windows::ffi::OsStrExt;
use std::os::windows::ffi::OsStringExt;
use std::path::{Path, PathBuf};
use std::ptr;
use std::sync::RwLock;
use std::time::SystemTime;

use ring::rand::{SecureRandom, SystemRandom};
use serde::{Deserialize, Serialize};
use windows_sys::Win32::Foundation::ERROR_SUCCESS;
use windows_sys::Win32::Storage::FileSystem::GetDiskFreeSpaceExW;
use windows_sys::Win32::System::Com::CoTaskMemFree;
use windows_sys::Win32::System::Registry::{
    HKEY, HKEY_CURRENT_USER, KEY_QUERY_VALUE, KEY_SET_VALUE, REG_SZ, RegCloseKey,
    RegDeleteValueW, RegOpenKeyExW, RegQueryValueExW, RegSetValueExW,
};
use windows_sys::Win32::UI::Shell::{
    FOLDERID_Downloads, FOLDERID_RoamingAppData, SHGetKnownFolderPath,
};
use windows_sys::core::GUID;

use crate::log;

pub const DEFAULT_PORT: u16 = 53317;
pub const APP_NAME: &str = "CircleDrop";
pub const APP_VERSION: &str = "1.0.0";
pub const APP_FOLDER_NAME: &str = "CircleDrop";
pub const LEGACY_APP_FOLDER_NAME: &str = "DropIT";
pub const RECEIVE_SUBFOLDER_NAME: &str = "CircleDrop";
pub const LEGACY_RECEIVE_SUBFOLDER_NAME: &str = "DropIT";
const CONFIG_FILE_NAME: &str = "config.json";
const LOG_FILE_NAME: &str = "circledrop.log";
const RUN_KEY_PATH: &str = "Software\\Microsoft\\Windows\\CurrentVersion\\Run";
const RUN_VALUE_NAME: &str = "CircleDrop";
const LEGACY_RUN_VALUE_NAME: &str = "DropIT";

fn default_port() -> u16 {
    DEFAULT_PORT
}

pub const MAX_DEVICE_NAME_CHARS: usize = 48;

pub fn default_device_name() -> String {
    std::env::var("COMPUTERNAME")
        .ok()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| "CircleDrop PC".to_string())
}

/// Validates and cleans a user-supplied Windows device name.
/// Strips Unicode bidi format and control characters, trims whitespace,
/// rejects empty names and names longer than 48 characters, and allows
/// normal Unicode letters, numbers, spaces, hyphen, underscore, and apostrophe.
pub fn validate_device_name(raw: &str) -> Result<String, String> {
    let cleaned: String = raw
        .chars()
        .filter(|c| !crate::sanitize::is_bidi_format_char(*c) && !c.is_control())
        .collect();
    let trimmed = cleaned.trim();
    if trimmed.is_empty() {
        return Err("Device name cannot be empty.".to_string());
    }
    if trimmed.chars().count() > MAX_DEVICE_NAME_CHARS {
        return Err(format!("Device name must be {MAX_DEVICE_NAME_CHARS} characters or fewer."));
    }
    Ok(trimmed.to_string())
}

fn default_notifications() -> bool {
    true
}

fn default_trust_mode() -> String {
    TRUST_LEGACY_PIN.to_string()
}

pub const TRUST_LEGACY_PIN: &str = "legacy_pin";
pub const TRUST_MUTUAL_TLS: &str = "mutual_tls";

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PairedDevice {
    pub id: String,
    pub alias: String,
    pub ip: String,
    pub port: u16,
    pub fingerprint: String,
    /// DPAPI-protected 6-digit PIN encoded as hex (never plaintext, never logged).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub pin_dpapi_hex: Option<String>,
    /// "legacy_pin" (default for migrated entries) or "mutual_tls".
    #[serde(default = "default_trust_mode")]
    pub trust_mode: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TrustedSender {
    pub fingerprint: String,
    pub alias: String,
    pub paired_at_ms: u64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_seen_ms: Option<u64>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AppConfig {
    #[serde(default = "default_port")]
    pub port: u16,
    #[serde(default = "default_device_name")]
    pub device_name: String,
    #[serde(default)]
    pub receive_folder: String,
    #[serde(default)]
    pub pin: String,
    #[serde(default)]
    pub start_with_windows: bool,
    #[serde(default = "default_notifications")]
    pub notifications: bool,
    #[serde(default)]
    pub explorer_context_menu: bool,
    #[serde(default)]
    pub paired_devices: Vec<PairedDevice>,
    #[serde(default)]
    pub trusted_senders: Vec<TrustedSender>,
    #[serde(default)]
    pub blocked_fingerprints: Vec<String>,
}

impl AppConfig {
    pub fn default_with_folder(default_folder: &Path) -> Self {
        Self {
            port: DEFAULT_PORT,
            device_name: default_device_name(),
            receive_folder: default_folder.to_string_lossy().to_string(),
            pin: generate_pin(),
            start_with_windows: false,
            notifications: true,
            explorer_context_menu: false,
            paired_devices: Vec::new(),
            trusted_senders: Vec::new(),
            blocked_fingerprints: Vec::new(),
        }
    }
}

#[derive(Debug, Clone)]
pub struct AppPaths {
    pub app_data_dir: PathBuf,
    pub default_receive_dir: PathBuf,
    pub legacy_receive_dir: PathBuf,
    pub config_file: PathBuf,
    pub log_file: PathBuf,
    pub cert_file: PathBuf,
    pub key_file: PathBuf,
    pub migration_warning: Option<String>,
    pub migrated_from_legacy: bool,
}

#[derive(Debug, PartialEq, Eq)]
pub enum MigrationOutcome {
    /// New config already existed; nothing copied or overwritten.
    AlreadyExists,
    /// Fresh install (no legacy config present); use new folder.
    FreshInstall,
    /// Copied legacy config and identity files into new folder (legacy untouched).
    Migrated,
}

fn should_copy_legacy_file(file_name: &str) -> bool {
    let lower = file_name.to_ascii_lowercase();
    !lower.ends_with(".log")
        && !lower.ends_with(".log.1")
        && !lower.ends_with(".tmp")
        && lower != "pending-send.txt"
}

/// Safely copies legacy `%APPDATA%\DropIT` identity/config files into
/// `%APPDATA%\CircleDrop` when the new `config.json` is absent.
/// - Never overwrites an existing new `config.json`.
/// - Never moves or deletes anything in `legacy_dir`.
/// - On copy error, cleans up only files created by this attempt in `new_dir` and returns `Err`.
pub fn migrate_legacy_app_data(legacy_dir: &Path, new_dir: &Path) -> Result<MigrationOutcome, String> {
    let new_cfg = new_dir.join(CONFIG_FILE_NAME);
    if new_cfg.exists() {
        return Ok(MigrationOutcome::AlreadyExists);
    }
    let legacy_cfg = legacy_dir.join(CONFIG_FILE_NAME);
    if !legacy_cfg.is_file() {
        return Ok(MigrationOutcome::FreshInstall);
    }

    fs::create_dir_all(new_dir)
        .map_err(|e| format!("failed to create new config directory: {}", e.kind()))?;

    let entries = fs::read_dir(legacy_dir)
        .map_err(|e| format!("failed to read legacy config directory: {}", e.kind()))?;

    let mut copied: Vec<PathBuf> = Vec::new();
    for entry_res in entries {
        let entry = match entry_res {
            Ok(e) => e,
            Err(e) => {
                for p in &copied {
                    let _ = fs::remove_file(p);
                }
                return Err(format!("failed to enumerate legacy config files: {}", e.kind()));
            }
        };
        let src = entry.path();
        if !src.is_file() {
            continue;
        }
        let name = entry.file_name().to_string_lossy().to_string();
        if !should_copy_legacy_file(&name) {
            continue;
        }
        let dst = new_dir.join(&name);
        if dst.exists() {
            continue;
        }
        let src_len = fs::metadata(&src).map(|m| m.len()).unwrap_or(0);
        match fs::copy(&src, &dst) {
            Ok(written) if written == src_len => {
                copied.push(dst);
            }
            Ok(_) => {
                let _ = fs::remove_file(&dst);
                for p in &copied {
                    let _ = fs::remove_file(p);
                }
                return Err("copied legacy config file size mismatch".to_string());
            }
            Err(e) => {
                let _ = fs::remove_file(&dst);
                for p in &copied {
                    let _ = fs::remove_file(p);
                }
                return Err(format!("failed to copy legacy config file: {}", e.kind()));
            }
        }
    }

    if !new_cfg.is_file() {
        for p in &copied {
            let _ = fs::remove_file(p);
        }
        return Err("legacy config.json was not copied".to_string());
    }
    Ok(MigrationOutcome::Migrated)
}

impl AppPaths {
    pub fn resolve() -> Result<Self, String> {
        let roaming = known_folder_path(&FOLDERID_RoamingAppData)
            .or_else(|| std::env::var_os("APPDATA").map(PathBuf::from))
            .ok_or_else(|| "could not resolve %APPDATA% directory".to_string())?;

        let downloads = known_folder_path(&FOLDERID_Downloads)
            .or_else(|| {
                std::env::var_os("USERPROFILE").map(|p| PathBuf::from(p).join("Downloads"))
            })
            .ok_or_else(|| "could not resolve Downloads directory".to_string())?;

        let new_dir = roaming.join(APP_FOLDER_NAME);
        let legacy_dir = roaming.join(LEGACY_APP_FOLDER_NAME);
        let default_receive_dir = downloads.join(RECEIVE_SUBFOLDER_NAME);
        let legacy_receive_dir = downloads.join(LEGACY_RECEIVE_SUBFOLDER_NAME);

        let (app_data_dir, migrated_from_legacy, migration_warning) =
            match migrate_legacy_app_data(&legacy_dir, &new_dir) {
                Ok(MigrationOutcome::Migrated) => (new_dir, true, None),
                Ok(MigrationOutcome::AlreadyExists | MigrationOutcome::FreshInstall) => {
                    (new_dir, false, None)
                }
                Err(e) => (
                    legacy_dir,
                    false,
                    Some(format!(
                        "Could not migrate legacy DropIT data ({e}); falling back to legacy config folder for this run"
                    )),
                ),
            };

        Ok(Self {
            config_file: app_data_dir.join(CONFIG_FILE_NAME),
            log_file: app_data_dir.join(LOG_FILE_NAME),
            cert_file: app_data_dir.join("cert.der"),
            key_file: app_data_dir.join("key.dpapi"),
            app_data_dir,
            default_receive_dir,
            legacy_receive_dir,
            migration_warning,
            migrated_from_legacy,
        })
    }

    pub fn ensure_app_dir(&self) -> Result<(), String> {
        fs::create_dir_all(&self.app_data_dir)
            .map_err(|e| format!("failed to create {}: {e}", self.app_data_dir.display()))
    }
}

/// Generates a uniformly distributed random 6-digit PIN using `ring::rand::SystemRandom`.
pub fn generate_pin() -> String {
    let rng = SystemRandom::new();
    // Rejection sampling avoids modulo bias across 0..1_000_000.
    let mut buf = [0u8; 4];
    let limit = (u32::MAX / 1_000_000) * 1_000_000;
    loop {
        if rng.fill(&mut buf).is_err() {
            panic!("CSPRNG unavailable");
        }
        let v = u32::from_le_bytes(buf);
        if v < limit {
            return format!("{:06}", v % 1_000_000);
        }
    }
}

pub fn is_valid_pin(pin: &str) -> bool {
    pin.len() == 6 && pin.bytes().all(|b| b.is_ascii_digit())
}

pub fn load_or_upgrade(paths: &AppPaths) -> Result<(AppConfig, Option<SystemTime>), String> {
    if paths.legacy_receive_dir.exists() && !paths.default_receive_dir.exists() {
        log::info(&format!(
            "Phase 2 default receive folder changed from {} to {}; existing legacy folder was left untouched",
            log::folder_label(&paths.legacy_receive_dir.to_string_lossy()),
            log::folder_label(&paths.default_receive_dir.to_string_lossy())
        ));
    }

    if !paths.config_file.exists() {
        let cfg = AppConfig::default_with_folder(&paths.default_receive_dir);
        save_config(&paths.config_file, &cfg)?;
        log::info("generated new config.json with random 6-digit PIN");
        return Ok((cfg, file_mtime(&paths.config_file)));
    }

    let raw = fs::read_to_string(&paths.config_file)
        .map_err(|e| format!("failed to read config {}: {e}", paths.config_file.display()))?;
    let mut cfg: AppConfig = serde_json::from_str(&raw)
        .map_err(|e| format!("invalid config {}: {e}", paths.config_file.display()))?;
    if cfg.port == 0 {
        return Err(format!("invalid port 0 in {}", paths.config_file.display()));
    }

    let mut dirty = false;
    if cfg.device_name.trim().is_empty() {
        cfg.device_name = default_device_name();
        dirty = true;
    }
    if cfg.receive_folder.trim().is_empty() {
        cfg.receive_folder = paths.default_receive_dir.to_string_lossy().to_string();
        dirty = true;
    }
    if !is_valid_pin(&cfg.pin) {
        cfg.pin = generate_pin();
        dirty = true;
        log::info("generated random 6-digit PIN and persisted to config.json");
    }

    if dirty {
        save_config(&paths.config_file, &cfg)?;
    }
    Ok((cfg, file_mtime(&paths.config_file)))
}

pub fn save_config(path: &Path, cfg: &AppConfig) -> Result<(), String> {
    let json = serde_json::to_string_pretty(cfg)
        .map_err(|e| format!("failed to serialize config: {e}"))?;
    write_atomic(path, json.as_bytes())
}

pub fn write_atomic(path: &Path, data: &[u8]) -> Result<(), String> {
    use std::io::Write;
    let tmp = path.with_extension(format!(
        "{}.tmp",
        path.extension().and_then(|s| s.to_str()).unwrap_or("dat")
    ));
    let mut f = fs::File::create(&tmp)
        .map_err(|e| format!("failed to create {}: {e}", tmp.display()))?;
    if let Err(e) = f.write_all(data).and_then(|()| f.sync_all()) {
        drop(f);
        let _ = fs::remove_file(&tmp);
        return Err(format!("failed to write {}: {e}", tmp.display()));
    }
    drop(f);
    fs::rename(&tmp, path).map_err(|e| {
        let _ = fs::remove_file(&tmp);
        format!("failed to replace {}: {e}", path.display())
    })
}

fn file_mtime(path: &Path) -> Option<SystemTime> {
    fs::metadata(path).ok().and_then(|m| m.modified().ok())
}

/// Shared hot-reloadable runtime settings. Changes to `device_name`, `receive_folder`,
/// `pin`, and `notifications` in `config.json` apply immediately without restart.
pub struct SharedSettings {
    inner: RwLock<SettingsInner>,
    pub config_file: PathBuf,
    pub default_receive_dir: PathBuf,
    pub bound_port: u16,
}

struct SettingsInner {
    cfg: AppConfig,
    last_mtime: Option<SystemTime>,
    paused: bool,
    warning_hook: Option<Box<dyn Fn(String) + Send + Sync>>,
}

impl SharedSettings {
    pub fn new(
        cfg: AppConfig,
        last_mtime: Option<SystemTime>,
        config_file: PathBuf,
        default_receive_dir: PathBuf,
        bound_port: u16,
    ) -> Self {
        Self {
            inner: RwLock::new(SettingsInner {
                cfg,
                last_mtime,
                paused: false,
                warning_hook: None,
            }),
            config_file,
            default_receive_dir,
            bound_port,
        }
    }

    pub fn set_warning_hook(&self, hook: impl Fn(String) + Send + Sync + 'static) {
        if let Ok(mut g) = self.inner.write() {
            g.warning_hook = Some(Box::new(hook));
        }
    }

    fn emit_warning(&self, msg: String) {
        log::warn(&msg);
        if let Ok(g) = self.inner.read()
            && let Some(hook) = &g.warning_hook
        {
            hook(msg);
        }
    }

    /// Re-reads `config.json` if its modification time changed.
    /// Keeps previous valid settings on parse error.
    pub fn reload_if_changed(&self) {
        let mtime = file_mtime(&self.config_file);
        {
            let Ok(g) = self.inner.read() else {
                return;
            };
            if mtime == g.last_mtime {
                return;
            }
        }

        let Ok(raw) = fs::read_to_string(&self.config_file) else {
            return;
        };
        let Ok(mut next) = serde_json::from_str::<AppConfig>(&raw) else {
            log::warn("config.json modified with invalid JSON; keeping previous settings");
            if let Ok(mut g) = self.inner.write() {
                g.last_mtime = mtime;
            }
            return;
        };

        if next.port == 0 {
            log::warn("config.json has port 0; keeping previous port setting");
            if let Ok(g) = self.inner.read() {
                next.port = g.cfg.port;
            }
        }
        if next.device_name.trim().is_empty() {
            next.device_name = default_device_name();
        }
        if next.receive_folder.trim().is_empty() {
            next.receive_folder = self.default_receive_dir.to_string_lossy().to_string();
        }
        let mut need_save = false;
        if !is_valid_pin(&next.pin) {
            next.pin = generate_pin();
            need_save = true;
            log::info("config.json had invalid PIN; generated a new random 6-digit PIN");
        }

        if let Ok(mut g) = self.inner.write() {
            if g.cfg.device_name != next.device_name {
                log::info("device name updated from config.json");
            }
            if g.cfg.receive_folder != next.receive_folder {
                log::info(&format!("receive folder updated to {}", log::folder_label(&next.receive_folder)));
            }
            if g.cfg.pin != next.pin {
                log::info("PIN updated from config.json");
            }
            if g.cfg.port != next.port && next.port != self.bound_port {
                log::info(&format!(
                    "port changed in config.json to {} (restart required; still listening on {})",
                    next.port, self.bound_port
                ));
            }
            g.cfg = next.clone();
            g.last_mtime = mtime;
        }

        if need_save {
            if let Err(e) = save_config(&self.config_file, &next) {
                log::warn(&format!("failed to persist regenerated PIN: {e}"));
            } else if let Ok(mut g) = self.inner.write() {
                g.last_mtime = file_mtime(&self.config_file);
            }
        }
    }

    pub fn snapshot(&self) -> AppConfig {
        self.reload_if_changed();
        self.inner
            .read()
            .map(|g| g.cfg.clone())
            .unwrap_or_else(|_| AppConfig::default_with_folder(&self.default_receive_dir))
    }

    pub fn device_name(&self) -> String {
        self.reload_if_changed();
        self.inner
            .read()
            .map(|g| g.cfg.device_name.clone())
            .unwrap_or_else(|_| default_device_name())
    }

    pub fn pin(&self) -> String {
        self.reload_if_changed();
        self.inner
            .read()
            .map(|g| g.cfg.pin.clone())
            .unwrap_or_default()
    }

    pub fn notifications_enabled(&self) -> bool {
        self.reload_if_changed();
        self.inner
            .read()
            .map(|g| g.cfg.notifications)
            .unwrap_or(true)
    }

    pub fn configured_port(&self) -> u16 {
        self.reload_if_changed();
        self.inner
            .read()
            .map(|g| g.cfg.port)
            .unwrap_or(self.bound_port)
    }

    pub fn restart_needed_for_port(&self) -> Option<u16> {
        let p = self.configured_port();
        if p != self.bound_port { Some(p) } else { None }
    }

    pub fn is_paused(&self) -> bool {
        self.inner.read().map(|g| g.paused).unwrap_or(false)
    }

    pub fn toggle_paused(&self) -> bool {
        if let Ok(mut g) = self.inner.write() {
            g.paused = !g.paused;
            log::info(if g.paused {
                "receiving paused from tray menu"
            } else {
                "receiving resumed from tray menu"
            });
            g.paused
        } else {
            false
        }
    }

    pub fn update_receive_folder(&self, folder: &Path) -> Result<(), String> {
        ensure_writable_dir(folder)?;
        let folder_str = folder.to_string_lossy().to_string();
        let next = {
            let g = self.inner.read().map_err(|_| "settings lock poisoned")?;
            let mut cfg = g.cfg.clone();
            cfg.receive_folder = folder_str.clone();
            cfg
        };
        save_config(&self.config_file, &next)?;
        if let Ok(mut g) = self.inner.write() {
            g.cfg = next;
            g.last_mtime = file_mtime(&self.config_file);
        }
        log::info(&format!("receive folder changed to {}", log::folder_label(&folder_str)));
        Ok(())
    }

    pub fn set_device_name(&self, raw: &str) -> Result<String, String> {
        let cleaned = validate_device_name(raw)?;
        let next = {
            let g = self.inner.read().map_err(|_| "settings lock poisoned")?;
            let mut cfg = g.cfg.clone();
            cfg.device_name = cleaned.clone();
            cfg
        };
        save_config(&self.config_file, &next)?;
        if let Ok(mut g) = self.inner.write() {
            g.cfg = next;
            g.last_mtime = file_mtime(&self.config_file);
        }
        log::info("device name updated from Settings");
        Ok(cleaned)
    }

    pub fn regenerate_pin(&self) -> Result<String, String> {
        let new_pin = generate_pin();
        let next = {
            let g = self.inner.read().map_err(|_| "settings lock poisoned")?;
            let mut cfg = g.cfg.clone();
            cfg.pin = new_pin.clone();
            cfg
        };
        save_config(&self.config_file, &next)?;
        if let Ok(mut g) = self.inner.write() {
            g.cfg = next;
            g.last_mtime = file_mtime(&self.config_file);
        }
        log::info("PIN regenerated from tray menu");
        Ok(new_pin)
    }

    pub fn set_start_with_windows(&self, enabled: bool) -> Result<(), String> {
        apply_start_with_windows_registry(enabled)?;
        let next = {
            let g = self.inner.read().map_err(|_| "settings lock poisoned")?;
            let mut cfg = g.cfg.clone();
            cfg.start_with_windows = enabled;
            cfg
        };
        save_config(&self.config_file, &next)?;
        if let Ok(mut g) = self.inner.write() {
            g.cfg = next;
            g.last_mtime = file_mtime(&self.config_file);
        }
        log::info(&format!("Start with Windows set to {enabled} from tray menu"));
        Ok(())
    }

    pub fn set_explorer_context_menu(&self, enabled: bool) -> Result<(), String> {
        crate::explorer::set_context_menu(enabled)?;
        let next = {
            let g = self.inner.read().map_err(|_| "settings lock poisoned")?;
            let mut cfg = g.cfg.clone();
            cfg.explorer_context_menu = enabled;
            cfg
        };
        save_config(&self.config_file, &next)?;
        if let Ok(mut g) = self.inner.write() {
            g.cfg = next;
            g.last_mtime = file_mtime(&self.config_file);
        }
        log::info(&format!("Explorer context menu set to {enabled}"));
        Ok(())
    }

    pub fn paired_devices(&self) -> Vec<PairedDevice> {
        self.reload_if_changed();
        self.inner
            .read()
            .map(|g| g.cfg.paired_devices.clone())
            .unwrap_or_default()
    }

    pub fn save_paired_device(
        &self,
        ip: &str,
        port: u16,
        alias: &str,
        fingerprint: &str,
        pin: Option<&str>,
    ) -> Result<PairedDevice, String> {
        self.save_paired_device_with_mode(ip, port, alias, fingerprint, pin, TRUST_LEGACY_PIN)
    }

    pub fn save_paired_device_with_mode(
        &self,
        ip: &str,
        port: u16,
        alias: &str,
        fingerprint: &str,
        pin: Option<&str>,
        trust_mode: &str,
    ) -> Result<PairedDevice, String> {
        let norm_fp = fingerprint.trim().to_ascii_uppercase();
        let protected_hex = match pin {
            Some(p) if !p.is_empty() => {
                let mut bytes = p.as_bytes().to_vec();
                let enc = crate::certs::dpapi_protect(&bytes);
                crate::certs::zeroize_bytes(&mut bytes);
                Some(crate::protocol::hex_encode_lower(&enc?))
            }
            _ => None,
        };
        let (next, entry) = {
            let g = self.inner.read().map_err(|_| "settings lock poisoned")?;
            let mut cfg = g.cfg.clone();
            let existing_pin = cfg
                .paired_devices
                .iter()
                .find(|d| d.fingerprint.eq_ignore_ascii_case(&norm_fp))
                .and_then(|d| d.pin_dpapi_hex.clone());
            let entry = PairedDevice {
                id: norm_fp.clone(),
                alias: alias.trim().to_string(),
                ip: ip.trim().to_string(),
                port,
                fingerprint: norm_fp.clone(),
                pin_dpapi_hex: if trust_mode == TRUST_MUTUAL_TLS && pin.is_none() {
                    None
                } else {
                    protected_hex.or(existing_pin)
                },
                trust_mode: trust_mode.to_string(),
            };
            if let Some(pos) = cfg
                .paired_devices
                .iter()
                .position(|d| d.fingerprint.eq_ignore_ascii_case(&norm_fp))
            {
                cfg.paired_devices[pos] = entry.clone();
            } else {
                cfg.paired_devices.push(entry.clone());
            }
            (cfg, entry)
        };
        save_config(&self.config_file, &next)?;
        if let Ok(mut g) = self.inner.write() {
            g.cfg = next;
            g.last_mtime = file_mtime(&self.config_file);
        }
        Ok(entry)
    }

    pub fn trusted_senders(&self) -> Vec<TrustedSender> {
        self.reload_if_changed();
        self.inner
            .read()
            .map(|g| g.cfg.trusted_senders.clone())
            .unwrap_or_default()
    }

    pub fn is_trusted_sender(&self, fingerprint: &str) -> bool {
        let norm = fingerprint.trim().to_ascii_uppercase();
        self.inner
            .read()
            .map(|g| {
                g.cfg
                    .trusted_senders
                    .iter()
                    .any(|s| crate::protocol::secret_eq(&s.fingerprint.to_ascii_uppercase(), &norm))
            })
            .unwrap_or(false)
    }

    pub fn is_blocked_sender(&self, fingerprint: &str) -> bool {
        let norm = fingerprint.trim().to_ascii_uppercase();
        self.inner
            .read()
            .map(|g| {
                g.cfg
                    .blocked_fingerprints
                    .iter()
                    .any(|b| crate::protocol::secret_eq(&b.to_ascii_uppercase(), &norm))
            })
            .unwrap_or(false)
    }

    /// Saves a mutually confirmed sender fingerprint as trusted AND removes any prior block.
    pub fn trust_sender(&self, fingerprint: &str, alias: &str) -> Result<(), String> {
        let norm = fingerprint.trim().to_ascii_uppercase();
        if crate::protocol::parse_sha256_hex(&norm).is_none() {
            return Err("invalid fingerprint".to_string());
        }
        let now_ms = SystemTime::now()
            .duration_since(SystemTime::UNIX_EPOCH)
            .map(|d| d.as_millis() as u64)
            .unwrap_or(0);
        let next = {
            let g = self.inner.read().map_err(|_| "settings lock poisoned")?;
            let mut cfg = g.cfg.clone();
            cfg.trusted_senders
                .retain(|s| !s.fingerprint.eq_ignore_ascii_case(&norm));
            cfg.trusted_senders.push(TrustedSender {
                fingerprint: norm.clone(),
                alias: alias.trim().to_string(),
                paired_at_ms: now_ms,
                last_seen_ms: Some(now_ms),
            });
            cfg.blocked_fingerprints
                .retain(|b| !b.eq_ignore_ascii_case(&norm));
            cfg
        };
        save_config(&self.config_file, &next)?;
        if let Ok(mut g) = self.inner.write() {
            g.cfg = next;
            g.last_mtime = file_mtime(&self.config_file);
        }
        Ok(())
    }

    pub fn touch_trusted_sender(&self, fingerprint: &str, alias: &str) {
        let norm = fingerprint.trim().to_ascii_uppercase();
        let now_ms = SystemTime::now()
            .duration_since(SystemTime::UNIX_EPOCH)
            .map(|d| d.as_millis() as u64)
            .unwrap_or(0);
        let next = {
            let Ok(mut g) = self.inner.write() else {
                return;
            };
            let Some(s) = g
                .cfg
                .trusted_senders
                .iter_mut()
                .find(|s| s.fingerprint.eq_ignore_ascii_case(&norm))
            else {
                return;
            };
            if !alias.trim().is_empty() {
                s.alias = alias.trim().to_string();
            }
            s.last_seen_ms = Some(now_ms);
            g.cfg.clone()
        };
        let _ = save_config(&self.config_file, &next);
        if let Ok(mut g) = self.inner.write() {
            g.last_mtime = file_mtime(&self.config_file);
        }
    }

    /// Removes trust, adds fingerprint to persistent blocked list, AND regenerates global PIN.
    pub fn forget_trusted_sender_and_regen_pin(&self, fingerprint: &str) -> Result<String, String> {
        let norm = fingerprint.trim().to_ascii_uppercase();
        let new_pin = generate_pin();
        let next = {
            let g = self.inner.read().map_err(|_| "settings lock poisoned")?;
            let mut cfg = g.cfg.clone();
            cfg.trusted_senders
                .retain(|s| !s.fingerprint.eq_ignore_ascii_case(&norm));
            if crate::protocol::parse_sha256_hex(&norm).is_some()
                && !cfg
                    .blocked_fingerprints
                    .iter()
                    .any(|b| b.eq_ignore_ascii_case(&norm))
            {
                cfg.blocked_fingerprints.push(norm);
            }
            cfg.pin = new_pin.clone();
            cfg
        };
        save_config(&self.config_file, &next)?;
        if let Ok(mut g) = self.inner.write() {
            g.cfg = next;
            g.last_mtime = file_mtime(&self.config_file);
        }
        Ok(new_pin)
    }

    pub fn load_paired_pin(&self, device_id: &str) -> Option<String> {
        let dev = self
            .paired_devices()
            .into_iter()
            .find(|d| d.id.eq_ignore_ascii_case(device_id))?;
        let hex = dev.pin_dpapi_hex?;
        let enc = decode_hex(&hex)?;
        let mut plain = crate::certs::dpapi_unprotect(&enc).ok()?;
        let pin = String::from_utf8(plain.clone()).ok();
        crate::certs::zeroize_bytes(&mut plain);
        pin
    }

    pub fn clear_paired_pin(&self, device_id: &str) {
        let next = {
            let Ok(g) = self.inner.read() else {
                return;
            };
            let mut cfg = g.cfg.clone();
            if let Some(d) = cfg
                .paired_devices
                .iter_mut()
                .find(|d| d.id.eq_ignore_ascii_case(device_id))
            {
                d.pin_dpapi_hex = None;
            }
            cfg
        };
        if save_config(&self.config_file, &next).is_ok()
            && let Ok(mut g) = self.inner.write()
        {
            g.cfg = next;
            g.last_mtime = file_mtime(&self.config_file);
        }
    }

    pub fn forget_paired_device(&self, device_id: &str) {
        let next = {
            let Ok(g) = self.inner.read() else {
                return;
            };
            let mut cfg = g.cfg.clone();
            cfg.paired_devices
                .retain(|d| !d.id.eq_ignore_ascii_case(device_id));
            cfg
        };
        if save_config(&self.config_file, &next).is_ok()
            && let Ok(mut g) = self.inner.write()
        {
            g.cfg = next;
            g.last_mtime = file_mtime(&self.config_file);
        }
    }

    /// Returns a verified, writable receive folder.
    /// If the configured folder is missing or unwritable, attempts to recreate it;
    /// if that fails, falls back to the default `Downloads\DropIT` and emits a balloon warning.
    pub fn ensure_receive_dir(&self) -> Result<PathBuf, String> {
        self.reload_if_changed();
        let configured = PathBuf::from(self.snapshot().receive_folder);
        if ensure_writable_dir(&configured).is_ok() {
            return Ok(configured);
        }

        let fallback = self.default_receive_dir.clone();
        if configured != fallback && ensure_writable_dir(&fallback).is_ok() {
            let msg = format!(
                "Receive folder unavailable or unwritable ({}). Falling back to {}.",
                configured.display(),
                fallback.display()
            );
            self.emit_warning(msg);
            return Ok(fallback);
        }

        let err = format!(
            "Receive folder is unavailable and default {} could not be created/written",
            fallback.display()
        );
        self.emit_warning(err.clone());
        Err(err)
    }
}

pub fn ensure_writable_dir(dir: &Path) -> Result<(), String> {
    fs::create_dir_all(dir)
        .map_err(|e| format!("failed to create {}: {e}", dir.display()))?;
    // Quick atomic probe ensures we fail before accepting a transfer on read-only paths.
    let probe = dir.join(format!(".dropit-write-test-{}", std::process::id()));
    let res = OpenOptions::new().write(true).create_new(true).open(&probe);
    match res {
        Ok(mut f) => {
            let _ = f.flush();
            drop(f);
            let _ = fs::remove_file(&probe);
            Ok(())
        }
        Err(e) => Err(format!("folder {} is not writable: {e}", dir.display())),
    }
}

/// Returns free bytes available to the current user on the volume hosting `dir`.
pub fn available_disk_bytes(dir: &Path) -> Result<u64, String> {
    let wide: Vec<u16> = dir
        .as_os_str()
        .encode_wide()
        .chain(std::iter::once(0))
        .collect();
    let mut free_avail: u64 = 0;
    let ok = unsafe {
        GetDiskFreeSpaceExW(
            wide.as_ptr(),
            &mut free_avail,
            ptr::null_mut(),
            ptr::null_mut(),
        )
    };
    if ok == 0 {
        Err(format!(
            "GetDiskFreeSpaceExW failed for {}: {}",
            dir.display(),
            std::io::Error::last_os_error()
        ))
    } else {
        Ok(free_avail)
    }
}

/// Updates `HKCU\Software\Microsoft\Windows\CurrentVersion\Run\CircleDrop`
/// and always removes any legacy `DropIT` entry so duplicates never remain.
/// Called ONLY when the user explicitly clicks the "Start with Windows" tray toggle.
fn apply_start_with_windows_registry(enabled: bool) -> Result<(), String> {
    let subkey: Vec<u16> = RUN_KEY_PATH.encode_utf16().chain(std::iter::once(0)).collect();
    let val_name: Vec<u16> = RUN_VALUE_NAME.encode_utf16().chain(std::iter::once(0)).collect();
    let legacy_name: Vec<u16> = LEGACY_RUN_VALUE_NAME.encode_utf16().chain(std::iter::once(0)).collect();
    let mut hkey: HKEY = ptr::null_mut();

    let status = unsafe {
        RegOpenKeyExW(
            HKEY_CURRENT_USER,
            subkey.as_ptr(),
            0,
            KEY_SET_VALUE | KEY_QUERY_VALUE,
            &mut hkey,
        )
    };
    if status != ERROR_SUCCESS {
        return Err(format!("RegOpenKeyExW failed with code {status}"));
    }

    let result = if enabled {
        let exe = std::env::current_exe()
            .map_err(|e| format!("failed to locate current exe: {e}"))?;
        let quoted = format!("\"{}\"", exe.display());
        let data: Vec<u16> = quoted.encode_utf16().chain(std::iter::once(0)).collect();
        let rc = unsafe {
            RegSetValueExW(
                hkey,
                val_name.as_ptr(),
                0,
                REG_SZ,
                data.as_ptr() as *const u8,
                (data.len() * 2) as u32,
            )
        };
        let _ = unsafe { RegDeleteValueW(hkey, legacy_name.as_ptr()) };
        if rc == ERROR_SUCCESS {
            Ok(())
        } else {
            Err(format!("RegSetValueExW failed with code {rc}"))
        }
    } else {
        let _ = unsafe { RegDeleteValueW(hkey, legacy_name.as_ptr()) };
        let rc = unsafe { RegDeleteValueW(hkey, val_name.as_ptr()) };
        // ERROR_FILE_NOT_FOUND (2) is fine when disabling an already-absent entry.
        if rc == ERROR_SUCCESS || rc == 2 {
            Ok(())
        } else {
            Err(format!("RegDeleteValueW failed with code {rc}"))
        }
    };

    unsafe {
        RegCloseKey(hkey);
    }
    result
}

/// Returns true only when a Run registry string clearly points to our old `dropit.exe` binary.
fn is_legacy_dropit_exe_value(val: &str) -> bool {
    let trimmed = val.trim().trim_matches('"').to_ascii_lowercase();
    trimmed.ends_with("\\dropit.exe") || trimmed == "dropit.exe"
}

/// Migrates legacy `Run\DropIT` to `Run\CircleDrop` (preserving enabled/disabled state,
/// leaving no duplicate, updating only entries that point to our old `dropit.exe`)
/// and removes legacy `DropITSend` Explorer shell key.
pub fn migrate_legacy_registry_entries(explorer_enabled: bool) {
    let subkey: Vec<u16> = RUN_KEY_PATH.encode_utf16().chain(std::iter::once(0)).collect();
    let legacy_name: Vec<u16> = LEGACY_RUN_VALUE_NAME.encode_utf16().chain(std::iter::once(0)).collect();
    let val_name: Vec<u16> = RUN_VALUE_NAME.encode_utf16().chain(std::iter::once(0)).collect();
    let mut hkey: HKEY = ptr::null_mut();

    let status = unsafe {
        RegOpenKeyExW(
            HKEY_CURRENT_USER,
            subkey.as_ptr(),
            0,
            KEY_QUERY_VALUE | KEY_SET_VALUE,
            &mut hkey,
        )
    };
    if status == ERROR_SUCCESS {
        let mut data_len: u32 = 0;
        let query_rc = unsafe {
            RegQueryValueExW(
                hkey,
                legacy_name.as_ptr(),
                ptr::null_mut(),
                ptr::null_mut(),
                ptr::null_mut(),
                &mut data_len,
            )
        };
        if query_rc == ERROR_SUCCESS && data_len > 0 {
            let mut buf = vec![0u8; data_len as usize];
            let read_rc = unsafe {
                RegQueryValueExW(
                    hkey,
                    legacy_name.as_ptr(),
                    ptr::null_mut(),
                    ptr::null_mut(),
                    buf.as_mut_ptr(),
                    &mut data_len,
                )
            };
            if read_rc == ERROR_SUCCESS {
                let words: Vec<u16> = buf
                    .chunks_exact(2)
                    .map(|c| u16::from_le_bytes([c[0], c[1]]))
                    .take_while(|&w| w != 0)
                    .collect();
                let old_str = String::from_utf16_lossy(&words);
                if is_legacy_dropit_exe_value(&old_str) {
                    if let Ok(exe) = std::env::current_exe() {
                        let quoted = format!("\"{}\"", exe.display());
                        let data: Vec<u16> = quoted.encode_utf16().chain(std::iter::once(0)).collect();
                        let set_rc = unsafe {
                            RegSetValueExW(
                                hkey,
                                val_name.as_ptr(),
                                0,
                                REG_SZ,
                                data.as_ptr() as *const u8,
                                (data.len() * 2) as u32,
                            )
                        };
                        if set_rc == ERROR_SUCCESS {
                            let _ = unsafe { RegDeleteValueW(hkey, legacy_name.as_ptr()) };
                            log::info("migrated Start with Windows entry from DropIT to CircleDrop");
                        }
                    }
                }
            }
        }
        unsafe { RegCloseKey(hkey) };
    }

    if let Err(e) = crate::explorer::migrate_legacy_entry(explorer_enabled) {
        log::warn(&format!("Explorer context menu migration warning: {e}"));
    }
}

fn known_folder_path(id: *const GUID) -> Option<PathBuf> {
    unsafe {
        let mut raw_ptr = ptr::null_mut();
        let hr = SHGetKnownFolderPath(id, 0, ptr::null_mut(), &mut raw_ptr);
        if hr != 0 || raw_ptr.is_null() {
            return None;
        }
        let mut len = 0usize;
        while *raw_ptr.add(len) != 0 {
            len += 1;
        }
        let slice = std::slice::from_raw_parts(raw_ptr, len);
        let os = std::ffi::OsString::from_wide(slice);
        CoTaskMemFree(raw_ptr as *const _);
        Some(PathBuf::from(os))
    }
}

fn decode_hex(s: &str) -> Option<Vec<u8>> {
    let b = s.as_bytes();
    if b.len() % 2 != 0 {
        return None;
    }
    let mut out = Vec::with_capacity(b.len() / 2);
    for i in (0..b.len()).step_by(2) {
        let hi = match b[i] {
            b'0'..=b'9' => b[i] - b'0',
            b'a'..=b'f' => b[i] - b'a' + 10,
            b'A'..=b'F' => b[i] - b'A' + 10,
            _ => return None,
        };
        let lo = match b[i + 1] {
            b'0'..=b'9' => b[i + 1] - b'0',
            b'a'..=b'f' => b[i + 1] - b'a' + 10,
            b'A'..=b'F' => b[i + 1] - b'A' + 10,
            _ => return None,
        };
        out.push((hi << 4) | lo);
    }
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn write_atomic_replaces_existing_file_cleanly() {
        let dir = std::env::temp_dir().join(format!(
            "dropit_atomic_test_{}",
            SystemTime::now().duration_since(SystemTime::UNIX_EPOCH).unwrap().as_nanos()
        ));
        let _ = fs::create_dir_all(&dir);
        let path = dir.join("config.json");
        write_atomic(&path, br#"{"v":1}"#).unwrap();
        assert_eq!(fs::read_to_string(&path).unwrap(), r#"{"v":1}"#);
        write_atomic(&path, br#"{"v":2}"#).unwrap();
        assert_eq!(fs::read_to_string(&path).unwrap(), r#"{"v":2}"#);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn save_failure_preserves_previous_trust_blocklist_and_pin() {
        let dir = std::env::temp_dir().join(format!(
            "dropit_save_fail_test_{}",
            SystemTime::now().duration_since(SystemTime::UNIX_EPOCH).unwrap().as_nanos()
        ));
        let _ = fs::create_dir_all(&dir);
        let cfg_file = dir.join("config.json");
        let fp = "AA".repeat(32);
        let mut initial = AppConfig::default_with_folder(&dir);
        initial.pin = "111222".to_string();
        initial.blocked_fingerprints.push(fp.clone());
        save_config(&cfg_file, &initial).unwrap();

        let settings = SharedSettings::new(initial, None, cfg_file.clone(), dir.clone(), 53317);

        // Replace config_file with a directory so rename fails cleanly.
        fs::remove_file(&cfg_file).unwrap();
        fs::create_dir_all(&cfg_file).unwrap();

        assert!(settings.regenerate_pin().is_err());
        assert_eq!(settings.snapshot().pin, "111222");

        let new_fp = "BB".repeat(32);
        assert!(settings.trust_sender(&new_fp, "Phone").is_err());
        assert!(!settings.is_trusted_sender(&new_fp));
        assert!(settings.is_blocked_sender(&fp));

        assert!(settings.forget_trusted_sender_and_regen_pin(&new_fp).is_err());
        assert!(!settings.is_blocked_sender(&new_fp));
        assert_eq!(settings.snapshot().pin, "111222");

        assert!(settings.save_paired_device_with_mode("192.168.1.2", 53317, "Phone", &new_fp, None, TRUST_MUTUAL_TLS).is_err());
        assert!(settings.paired_devices().is_empty());

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn corrupt_config_reload_keeps_previous_blocklist_and_trust() {
        let dir = std::env::temp_dir().join(format!(
            "dropit_corrupt_cfg_test_{}",
            SystemTime::now().duration_since(SystemTime::UNIX_EPOCH).unwrap().as_nanos()
        ));
        let _ = fs::create_dir_all(&dir);
        let cfg_file = dir.join("config.json");
        let fp_trusted = "CC".repeat(32);
        let fp_blocked = "DD".repeat(32);
        let mut initial = AppConfig::default_with_folder(&dir);
        initial.trusted_senders.push(TrustedSender {
            fingerprint: fp_trusted.clone(),
            alias: "Phone".into(),
            paired_at_ms: 1,
            last_seen_ms: Some(1),
        });
        initial.blocked_fingerprints.push(fp_blocked.clone());
        save_config(&cfg_file, &initial).unwrap();
        let mtime = file_mtime(&cfg_file);
        let settings = SharedSettings::new(initial, mtime, cfg_file.clone(), dir.clone(), 53317);

        // Overwrite with corrupt JSON and bump mtime by waiting briefly if needed.
        std::thread::sleep(std::time::Duration::from_millis(20));
        fs::write(&cfg_file, b"{corrupt json").unwrap();
        settings.reload_if_changed();
        assert!(settings.is_trusted_sender(&fp_trusted));
        assert!(settings.is_blocked_sender(&fp_blocked));

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn migration_copies_identity_without_deleting_legacy() {
        let root = std::env::temp_dir().join(format!(
            "circledrop_mig_test_{}",
            SystemTime::now().duration_since(SystemTime::UNIX_EPOCH).unwrap().as_nanos()
        ));
        let legacy = root.join("DropIT");
        let new_dir = root.join("CircleDrop");
        fs::create_dir_all(&legacy).unwrap();
        let cfg_bytes = br#"{"receive_folder":"C:\\Users\\x\\Downloads\\DropIT","pin":"123456"}"#;
        fs::write(legacy.join("config.json"), cfg_bytes).unwrap();
        fs::write(legacy.join("cert.der"), b"CERTDATA").unwrap();
        fs::write(legacy.join("key.dpapi"), b"KEYDATA").unwrap();
        fs::write(legacy.join("dropit.log"), b"OLDLOG").unwrap();

        let outcome = migrate_legacy_app_data(&legacy, &new_dir).unwrap();
        assert_eq!(outcome, MigrationOutcome::Migrated);
        assert_eq!(fs::read(new_dir.join("config.json")).unwrap(), cfg_bytes);
        assert_eq!(fs::read(new_dir.join("cert.der")).unwrap(), b"CERTDATA");
        assert_eq!(fs::read(new_dir.join("key.dpapi")).unwrap(), b"KEYDATA");
        assert!(!new_dir.join("dropit.log").exists(), "logs must not be copied");
        // Legacy folder and files must remain completely untouched.
        assert!(legacy.join("config.json").is_file());
        assert!(legacy.join("cert.der").is_file());
        assert!(legacy.join("key.dpapi").is_file());

        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn migration_never_overwrites_existing_new_config() {
        let root = std::env::temp_dir().join(format!(
            "circledrop_mig_no_overwrite_{}",
            SystemTime::now().duration_since(SystemTime::UNIX_EPOCH).unwrap().as_nanos()
        ));
        let legacy = root.join("DropIT");
        let new_dir = root.join("CircleDrop");
        fs::create_dir_all(&legacy).unwrap();
        fs::create_dir_all(&new_dir).unwrap();
        fs::write(legacy.join("config.json"), b"OLD").unwrap();
        fs::write(new_dir.join("config.json"), b"NEW").unwrap();

        assert_eq!(migrate_legacy_app_data(&legacy, &new_dir).unwrap(), MigrationOutcome::AlreadyExists);
        assert_eq!(fs::read(new_dir.join("config.json")).unwrap(), b"NEW");

        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn migration_fresh_install_and_copy_failure_behave_safely() {
        let root = std::env::temp_dir().join(format!(
            "circledrop_mig_fail_{}",
            SystemTime::now().duration_since(SystemTime::UNIX_EPOCH).unwrap().as_nanos()
        ));
        let legacy = root.join("DropIT");
        let new_dir = root.join("CircleDrop");
        assert_eq!(migrate_legacy_app_data(&legacy, &new_dir).unwrap(), MigrationOutcome::FreshInstall);

        // Place a regular file where new_dir should be so create_dir_all fails.
        fs::create_dir_all(&legacy).unwrap();
        fs::write(legacy.join("config.json"), b"LEGACY").unwrap();
        fs::write(&new_dir, b"blocker").unwrap();
        assert!(migrate_legacy_app_data(&legacy, &new_dir).is_err());
        assert!(legacy.join("config.json").is_file());

        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn release_identity_constants_and_legacy_registry_guard() {
        assert_eq!(APP_NAME, "CircleDrop");
        assert_eq!(APP_VERSION, "1.0.0");
        assert_eq!(APP_FOLDER_NAME, "CircleDrop");
        assert_eq!(RECEIVE_SUBFOLDER_NAME, "CircleDrop");
        assert_eq!(RUN_VALUE_NAME, "CircleDrop");
        assert!(is_legacy_dropit_exe_value(r#""C:\projects\DropIT\target\release\dropit.exe""#));
        assert!(is_legacy_dropit_exe_value(r"C:\Tools\DropIT.exe"));
        assert!(!is_legacy_dropit_exe_value(r#""C:\OtherApp\other.exe""#));
        assert!(!is_legacy_dropit_exe_value(r#""C:\Apps\mydropit.exe""#));
    }

    #[test]
    fn existing_custom_receive_folder_preserved_on_load() {
        let dir = std::env::temp_dir().join(format!(
            "circledrop_custom_folder_{}",
            SystemTime::now().duration_since(SystemTime::UNIX_EPOCH).unwrap().as_nanos()
        ));
        fs::create_dir_all(&dir).unwrap();
        let custom = dir.join("MyCustomDrops");
        let cfg_file = dir.join("config.json");
        let mut initial = AppConfig::default_with_folder(&custom);
        initial.pin = "654321".to_string();
        save_config(&cfg_file, &initial).unwrap();
        let paths = AppPaths {
            app_data_dir: dir.clone(),
            default_receive_dir: dir.join("CircleDrop"),
            legacy_receive_dir: dir.join("DropIT"),
            config_file: cfg_file,
            log_file: dir.join("circledrop.log"),
            cert_file: dir.join("cert.der"),
            key_file: dir.join("key.dpapi"),
            migration_warning: None,
            migrated_from_legacy: false,
        };
        let (loaded, _) = load_or_upgrade(&paths).unwrap();
        assert_eq!(loaded.receive_folder, custom.to_string_lossy().to_string());

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn device_name_validation_and_persistence_preserve_identity() {
        assert_eq!(validate_device_name("  Laptop-1's PC_2  ").unwrap(), "Laptop-1's PC_2");
        assert_eq!(validate_device_name("ലാപ്‌ടോപ്പ്").unwrap(), "ലാപ്‌ടോപ്പ്");
        assert_eq!(validate_device_name("My\u{202E} PC\u{2069}\u{0007}").unwrap(), "My PC");
        assert!(validate_device_name("").is_err());
        assert!(validate_device_name("   \t\u{202E}").is_err());
        assert!(validate_device_name(&"a".repeat(MAX_DEVICE_NAME_CHARS)).is_ok());
        assert!(validate_device_name(&"a".repeat(MAX_DEVICE_NAME_CHARS + 1)).is_err());

        let dir = std::env::temp_dir().join(format!(
            "circledrop_rename_test_{}",
            SystemTime::now().duration_since(SystemTime::UNIX_EPOCH).unwrap().as_nanos()
        ));
        fs::create_dir_all(&dir).unwrap();
        let cfg_file = dir.join("config.json");
        let fp = "AA".repeat(32);
        let mut initial = AppConfig::default_with_folder(&dir);
        initial.pin = "112233".to_string();
        initial.trusted_senders.push(TrustedSender {
            fingerprint: fp.clone(),
            alias: "Phone".into(),
            paired_at_ms: 1,
            last_seen_ms: Some(1),
        });
        save_config(&cfg_file, &initial).unwrap();
        let settings = SharedSettings::new(initial, None, cfg_file.clone(), dir.clone(), 53317);

        let saved = settings.set_device_name("  Laptop  ").unwrap();
        assert_eq!(saved, "Laptop");
        assert_eq!(settings.device_name(), "Laptop");
        assert_eq!(settings.snapshot().pin, "112233");
        assert!(settings.is_trusted_sender(&fp));
        assert!(settings.set_device_name("   ").is_err());
        assert_eq!(settings.device_name(), "Laptop");

        let paths = AppPaths {
            app_data_dir: dir.clone(),
            default_receive_dir: dir.clone(),
            legacy_receive_dir: dir.clone(),
            config_file: cfg_file,
            log_file: dir.join("circledrop.log"),
            cert_file: dir.join("cert.der"),
            key_file: dir.join("key.dpapi"),
            migration_warning: None,
            migrated_from_legacy: false,
        };
        let (reloaded, _) = load_or_upgrade(&paths).unwrap();
        assert_eq!(reloaded.device_name, "Laptop");
        assert_eq!(reloaded.pin, "112233");

        let _ = fs::remove_dir_all(&dir);
    }
}
