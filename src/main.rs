#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod certs;
mod clipboard;
mod config;
mod d2d;
mod discovery;
mod drag_drop;
mod explorer;
mod http;
mod log;
mod net_if;
mod pairing;
mod picker;
mod protocol;
mod sanitize;
mod sender;
mod server;
mod tls;
mod transfer;
mod tray;
mod ui_win;

use std::io::ErrorKind;
use std::path::PathBuf;
use std::sync::{Arc, Mutex};

use config::SharedSettings;
use discovery::{DiscoveryService, RefreshReason};
use net_if::NetworkWatcher;
use protocol::LocalIdentity;
use server::HttpsServer;
use transfer::{TransferEvent, TransferManager, format_bytes};
use windows_sys::Win32::Networking::WinSock::{WSADATA, WSACleanup, WSAStartup};

struct RuntimeServices {
    _watcher: Option<NetworkWatcher>,
    discovery: DiscoveryService,
    server: HttpsServer,
    transfers: Arc<TransferManager>,
}

fn main() {
    // Enable Per-Monitor DPI Awareness V2 before any window is created.
    d2d::enable_per_monitor_dpi_v2();
    let paths = match config::AppPaths::resolve() {
        Ok(p) => p,
        Err(_) => return,
    };
    if paths.ensure_app_dir().is_err() {
        return;
    }

    // Handle Explorer right-click "--send <file>" invocation and per-user single-instance guard.
    let args: Vec<String> = std::env::args().collect();
    let send_arg = args
        .iter()
        .position(|a| a == "--send")
        .and_then(|pos| args.get(pos + 1))
        .map(PathBuf::from)
        .filter(|p| p.is_file());
    let has_send_arg = send_arg.is_some();
    let send_handed_off = send_arg
        .as_deref()
        .map(|p| explorer::enqueue_and_notify(&paths.app_data_dir, p))
        .unwrap_or(false);

    if has_send_arg && send_handed_off {
        return; // Handed off cleanly to the running tray instance.
    }

    let (_instance_guard, mutex_exists) =
        explorer::try_acquire_single_instance(explorer::SINGLE_INSTANCE_MUTEX);
    let existing_notified = if mutex_exists || !has_send_arg {
        explorer::notify_existing_instance()
    } else {
        false
    };
    match explorer::decide_single_instance(
        has_send_arg,
        send_handed_off,
        mutex_exists,
        existing_notified,
    ) {
        explorer::LaunchDecision::HandedOffSend
        | explorer::LaunchDecision::FocusedExisting
        | explorer::LaunchDecision::ExistingStarting => {
            return; // Existing instance foregrounded or starting; exit silently.
        }
        explorer::LaunchDecision::StartNormal => {}
    }

    log::init(paths.log_file.clone());
    log::info(&format!("starting {} {}", config::APP_NAME, config::APP_VERSION));
    if paths.migrated_from_legacy {
        log::info("migrated legacy DropIT config directory to CircleDrop (legacy kept intact)");
    }
    if let Some(ref w) = paths.migration_warning {
        log::warn(w);
    }

    let (cfg, mtime) = match config::load_or_upgrade(&paths) {
        Ok(v) => v,
        Err(e) => {
            log::error(&format!("config error: {e}"));
            let dummy = Arc::new(SharedSettings::new(
                config::AppConfig::default_with_folder(&paths.default_receive_dir),
                None,
                paths.config_file,
                paths.default_receive_dir,
                config::DEFAULT_PORT,
            ));
            let _ = tray::run_event_loop(tray::TrayConfig {
                settings: dummy,
                app_data_dir: paths.app_data_dir,
                cert_file: paths.cert_file,
                key_file: paths.key_file,
                fingerprint: String::new(),
                status_text: "Error: invalid config".to_string(),
                error_balloon: Some(e),
                provider: tls::build_provider(),
                known_peers: Arc::new(Mutex::new(std::collections::HashMap::new())),
                pairing: None,
                on_resume: Box::new(|| {}),
                on_announce_now: Box::new(|| {}),
                on_ready: Box::new(|_| {}),
            });
            return;
        }
    };

    config::migrate_legacy_registry_entries(cfg.explorer_context_menu);

    let bound_port = cfg.port;
    let settings = Arc::new(SharedSettings::new(
        cfg,
        mtime,
        paths.config_file.clone(),
        paths.default_receive_dir.clone(),
        bound_port,
    ));

    let transfers = TransferManager::new(Arc::clone(&settings));
    transfers.cleanup_startup_parts();

    if let Err(e) = init_winsock() {
        log::error(&format!("Winsock init failed: {e}"));
        return;
    }

    let provider = tls::build_provider();
    let (status_text, error_balloon, fingerprint, pairing_mgr, services) = start_services(
        &paths,
        Arc::clone(&settings),
        Arc::clone(&transfers),
        Arc::clone(&provider),
        bound_port,
    );
    let known_peers = services
        .as_ref()
        .map(|s| s.discovery.known_peers_arc())
        .unwrap_or_else(|| Arc::new(Mutex::new(std::collections::HashMap::new())));

    let services_cell = Arc::new(Mutex::new(services));

    let on_resume = {
        let cell = Arc::clone(&services_cell);
        Box::new(move || {
            if let Ok(guard) = cell.lock()
                && let Some(svc) = guard.as_ref()
            {
                svc.discovery.trigger_refresh(RefreshReason::WakeFromSleep);
            }
        })
    };

    let on_announce_now = {
        let cell = Arc::clone(&services_cell);
        Box::new(move || {
            if let Ok(guard) = cell.lock()
                && let Some(svc) = guard.as_ref()
            {
                svc.discovery.trigger_refresh(RefreshReason::ForgetOrPinChange);
            }
        })
    };

    let on_ready = {
        let settings = Arc::clone(&settings);
        let transfers = Arc::clone(&transfers);
        let pairing_cb = pairing_mgr.clone();
        let disc_cb_cell = Arc::clone(&services_cell);
        Box::new(move |tray_handle: tray::TrayHandle| {
            if let Ok(guard) = disc_cb_cell.lock()
                && let Some(svc) = guard.as_ref()
            {
                let h = tray_handle.clone();
                svc.discovery.set_peer_seen_callback(move |peer| {
                    h.post_peer_seen(peer.fingerprint);
                });
                let ch = tray_handle.clone();
                svc.server.set_clipboard_callback(move |sender_alias| {
                    ch.show_balloon(
                        "CircleDrop",
                        format!("Clipboard received from {sender_alias}"),
                        false,
                    );
                });
            }
            if let Some(pm) = pairing_cb {
                let p_handle = tray_handle.clone();
                pm.set_request_callback(move |req| {
                    p_handle.post_pair_request(req);
                });
            }
            let warn_handle = tray_handle.clone();
            settings.set_warning_hook(move |msg| {
                warn_handle.show_balloon("CircleDrop Warning", msg, true);
            });

            let ev_handle = tray_handle;
            let ev_settings = Arc::clone(&settings);
            transfers.set_event_callback(move |ev| match ev {
                TransferEvent::StatusChanged(s) => ev_handle.set_status(s),
                TransferEvent::KeepAwake(active) => ev_handle.set_keep_awake(active),
                TransferEvent::NotifySuccess {
                    files,
                    bytes,
                    sender_alias,
                } => {
                    if ev_settings.notifications_enabled() {
                        let word = if files == 1 { "file" } else { "files" };
                        ev_handle.show_balloon(
                            "CircleDrop Transfer complete",
                            format!(
                                "Received {files} {word} ({}) from {sender_alias}. Click to open folder.",
                                format_bytes(bytes)
                            ),
                            false,
                        );
                    }
                }
                TransferEvent::NotifyFailure { message } => {
                    if ev_settings.notifications_enabled() {
                        ev_handle.show_balloon("CircleDrop Transfer issue", message, true);
                    }
                }
            });
        })
    };

    let _ = tray::run_event_loop(tray::TrayConfig {
        settings,
        app_data_dir: paths.app_data_dir,
        cert_file: paths.cert_file,
        key_file: paths.key_file,
        fingerprint,
        status_text,
        error_balloon,
        provider,
        known_peers,
        pairing: pairing_mgr,
        on_resume,
        on_announce_now,
        on_ready,
    });

    if let Ok(mut guard) = services_cell.lock()
        && let Some(mut svc) = guard.take()
    {
        svc.transfers.shutdown_cancel_and_cleanup();
        drop(svc._watcher.take());
        svc.discovery.shutdown();
        svc.server.shutdown();
    }

    unsafe {
        WSACleanup();
    }
    log::info("CircleDrop exited cleanly");
}

fn start_services(
    paths: &config::AppPaths,
    settings: Arc<SharedSettings>,
    transfers: Arc<TransferManager>,
    provider: Arc<rustls::crypto::CryptoProvider>,
    port: u16,
) -> (String, Option<String>, String, Option<Arc<pairing::PairingManager>>, Option<RuntimeServices>) {
    let device = match certs::load_or_generate(&paths.cert_file, &paths.key_file) {
        Ok(d) => d,
        Err(e) => {
            log::error(&format!("certificate error: {e}"));
            return ("Error: certificate".to_string(), Some(e), String::new(), None, None);
        }
    };
    let fingerprint = device.fingerprint.clone();
    if !device.generated {
        log::info(&format!(
            "loaded existing certificate (fingerprint={fingerprint})"
        ));
    }

    let server_tls = match tls::build_server_config(device, Arc::clone(&provider)) {
        Ok(cfg) => cfg,
        Err(e) => {
            log::error(&format!("TLS server config error: {e}"));
            return ("Error: TLS config".to_string(), Some(e), fingerprint, None, None);
        }
    };

    let tcp_listener = match HttpsServer::bind_listener(port) {
        Ok(l) => l,
        Err(e) => {
            let is_in_use = e.kind() == ErrorKind::AddrInUse || e.raw_os_error() == Some(10048);
            log::error(&format!("TCP bind error on port {port}: {e}"));
            let msg = if is_in_use {
                format!(
                    "Another sharing app is using port {port}. Close it and reopen CircleDrop, or change \"port\" in config.json."
                )
            } else {
                format!("Could not start CircleDrop on port {port}. Check your network settings and reopen CircleDrop.")
            };
            let status = if is_in_use {
                format!("Port {port} already in use")
            } else {
                format!("Unavailable (port {port})")
            };
            return (status, Some(msg), fingerprint, None, None);
        }
    };

    let udp_socket = match DiscoveryService::bind_socket(port) {
        Ok(u) => u,
        Err(e) => {
            drop(tcp_listener);
            let is_in_use = e.kind() == ErrorKind::AddrInUse || e.raw_os_error() == Some(10048);
            log::error(&format!("UDP bind error on port {port}: {e}"));
            let msg = if is_in_use {
                format!(
                    "Another sharing app is using port {port}. Close it and reopen CircleDrop."
                )
            } else {
                format!("Could not start discovery on port {port}.")
            };
            return (format!("Port {port} already in use"), Some(msg), fingerprint, None, None);
        }
    };

    let pairing_mgr = pairing::PairingManager::new(fingerprint.clone(), Arc::clone(&settings));
    let identity = LocalIdentity {
        fingerprint: fingerprint.clone(),
        port,
        settings,
    };

    let mut server = match HttpsServer::start(
        tcp_listener,
        server_tls,
        identity.clone(),
        Arc::clone(&transfers),
        Arc::clone(&pairing_mgr),
    ) {
        Ok(s) => s,
        Err(e) => {
            log::error(&e);
            return ("Error: server start failed".to_string(), Some(e), fingerprint, None, None);
        }
    };

    let discovery = match DiscoveryService::start(udp_socket, identity, provider) {
        Ok(d) => d,
        Err(e) => {
            server.shutdown();
            log::error(&e);
            return ("Error: discovery start failed".to_string(), Some(e), fingerprint, None, None);
        }
    };

    let tx = discovery.refresh_sender();
    let watcher = match NetworkWatcher::start(move || {
        let _ = tx.try_send(Some(RefreshReason::NetworkChange));
    }) {
        Ok(w) => {
            log::info("network interface change watcher active");
            Some(w)
        }
        Err(e) => {
            log::warn(&format!("could not start network watcher: {e}"));
            None
        }
    };

    log::info(&format!("listening on HTTPS + multicast UDP port {port}"));
    (
        format!("Listening (port {port})"),
        None,
        fingerprint,
        Some(pairing_mgr),
        Some(RuntimeServices {
            _watcher: watcher,
            discovery,
            server,
            transfers,
        }),
    )
}

fn init_winsock() -> Result<(), String> {
    let mut wsa: WSADATA = unsafe { std::mem::zeroed() };
    let rc = unsafe { WSAStartup(0x0202, &mut wsa) };
    if rc != 0 {
        Err(format!("WSAStartup failed with code {rc}"))
    } else {
        Ok(())
    }
}
