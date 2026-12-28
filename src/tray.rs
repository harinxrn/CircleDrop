use std::collections::HashMap;
use std::mem;
use std::net::IpAddr;
use std::path::PathBuf;
use std::ptr;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

use rustls::crypto::CryptoProvider;
use windows_sys::Win32::Foundation::{HWND, LPARAM, LRESULT, POINT, WPARAM};
use windows_sys::Win32::Graphics::Gdi::{
    BI_RGB, BITMAPINFO, BITMAPINFOHEADER, CreateBitmap, CreateDIBSection, DIB_RGB_COLORS,
    DeleteObject,
};
use windows_sys::Win32::System::Com::{COINIT_APARTMENTTHREADED, CoInitializeEx, CoUninitialize};
use windows_sys::Win32::System::LibraryLoader::GetModuleHandleW;
use windows_sys::Win32::System::Power::{
    ES_CONTINUOUS, ES_SYSTEM_REQUIRED, SetThreadExecutionState,
};
use windows_sys::Win32::UI::Shell::{
    NIF_ICON, NIF_INFO, NIF_MESSAGE, NIF_TIP, NIIF_ERROR, NIIF_INFO, NIM_ADD, NIM_DELETE,
    NIM_MODIFY, NIN_BALLOONUSERCLICK, NOTIFYICONDATAW, Shell_NotifyIconW, ShellExecuteW,
};
use windows_sys::Win32::UI::WindowsAndMessaging::{
    AppendMenuW, CreateIconIndirect, CreatePopupMenu, CreateWindowExW, DefWindowProcW,
    DestroyIcon, DestroyMenu, DestroyWindow, DispatchMessageW, ES_PASSWORD, GetCursorPos,
    GetMessageW, GetWindowTextLengthW, GetWindowTextW, HICON, ICONINFO, IDYES, KillTimer,
    MB_ICONERROR, MB_ICONINFORMATION, MB_ICONWARNING, MB_OK, MB_YESNO, MF_CHECKED, MF_GRAYED,
    MF_POPUP, MF_SEPARATOR, MF_STRING, MF_UNCHECKED, MSG, MessageBoxW, PBT_APMRESUMEAUTOMATIC,
    PBT_APMRESUMESUSPEND, PostMessageW, PostQuitMessage, RegisterClassW, SW_SHOW, SW_SHOWNORMAL,
    SetForegroundWindow, SetTimer, TPM_BOTTOMALIGN, TPM_LEFTALIGN, TPM_RETURNCMD,
    TPM_RIGHTBUTTON, TrackPopupMenu, TranslateMessage, WM_APP, WM_CLOSE, WM_COMMAND,
    WM_CONTEXTMENU, WM_DESTROY, WM_LBUTTONUP, WM_NULL, WM_POWERBROADCAST, WM_RBUTTONUP, WM_TIMER,
    WNDCLASSW, WS_BORDER, WS_CAPTION, WS_CHILD, WS_OVERLAPPED, WS_SYSMENU, WS_TABSTOP, WS_VISIBLE,
};

use crate::clipboard;
use crate::config::{DEFAULT_PORT, SharedSettings, TRUST_MUTUAL_TLS};
use crate::discovery::DiscoveredPeer;
use crate::explorer::{self, WM_SEND_QUEUE, WM_SHOW_MAIN};
use crate::log;
use crate::pairing::{self, PairUiSlot, PairingManager, PendingPairRequest};
use crate::picker;
use crate::sender::{self, OutgoingPair, SendError, SendOutcome, SendProgress, SendTarget};
use crate::transfer::format_bytes;
use crate::ui_win::{
    self, DevicePickerView, DeviceRowModel, MainAction, MainViewModel, PairAction, PairMode,
    PickerRowModel, SendProgressView,
};

const WM_TRAY_CALLBACK: u32 = WM_APP + 1;
const WM_TRAY_UPDATE: u32 = WM_APP + 2;
const WM_KEEP_AWAKE: u32 = WM_APP + 3;
const WM_PAIR_REQUEST: u32 = WM_APP + 4;
const TIMER_SEND_QUEUE: usize = 42;

const ID_STATUS: usize = 1001;
const ID_OPEN_WINDOW: usize = 1000;
const ID_SEND_FILE: usize = 1002;
const ID_SEND_CLIPBOARD: usize = 1014;
const ID_CANCEL_SEND: usize = 1003;
const ID_OPEN_FOLDER: usize = 1004;
const ID_TOGGLE_PAUSE: usize = 1006;
const ID_TOGGLE_STARTUP: usize = 1007;
const ID_TOGGLE_EXPLORER: usize = 1008;
const ID_SHOW_PIN: usize = 1009;
const ID_REGEN_PIN: usize = 1010;
const ID_QUIT: usize = 1013;

const ID_FORGET_BASE: usize = 4000;
const TRAY_ICON_ID: u32 = 1;

#[derive(Clone)]
pub struct TrayHandle {
    hwnd: usize,
    queue: Arc<Mutex<Vec<TrayMessage>>>,
    pair_slot: Arc<Mutex<PairUiSlot>>,
}

pub enum TrayMessage {
    Status(String),
    SendProgress(SendProgressView),
    Notice(String),
    Balloon { title: String, body: String, is_error: bool },
    OutgoingPairReady { pair: OutgoingPair, files: Vec<PathBuf> },
    OutgoingPairError(String),
    PeerSeenOnline(String),
    LiveOnlineSnapshot(HashMap<String, bool>),
    DeviceReachability { fingerprint: String, online: bool },
}

fn push_coalesced_progress(queue: &mut Vec<TrayMessage>, view: SendProgressView) {
    if let Some(existing) = queue.iter_mut().find(|m| matches!(m, TrayMessage::SendProgress(_))) {
        *existing = TrayMessage::SendProgress(view);
    } else {
        queue.push(TrayMessage::SendProgress(view));
    }
}

impl TrayHandle {
    pub fn set_status(&self, status: String) {
        if let Ok(mut q) = self.queue.lock() {
            q.push(TrayMessage::Status(status));
        }
        unsafe { PostMessageW(self.hwnd as HWND, WM_TRAY_UPDATE, 0, 0) };
    }

    /// Coalesces progress frames so at most one pending SendProgress waits in the queue.
    pub fn set_send_progress(&self, view: SendProgressView) {
        if let Ok(mut q) = self.queue.lock() {
            push_coalesced_progress(&mut q, view);
        }
        unsafe { PostMessageW(self.hwnd as HWND, WM_TRAY_UPDATE, 0, 0) };
    }

    pub fn set_notice(&self, notice: String) {
        if let Ok(mut q) = self.queue.lock() {
            q.push(TrayMessage::Notice(notice));
        }
        unsafe { PostMessageW(self.hwnd as HWND, WM_TRAY_UPDATE, 0, 0) };
    }

    pub fn show_balloon(&self, title: impl Into<String>, body: impl Into<String>, is_error: bool) {
        if let Ok(mut q) = self.queue.lock() {
            q.push(TrayMessage::Balloon {
                title: title.into(),
                body: body.into(),
                is_error,
            });
        }
        unsafe { PostMessageW(self.hwnd as HWND, WM_TRAY_UPDATE, 0, 0) };
    }

    /// Latest-wins pairing notification: never FIFO-queues stale compare codes,
    /// wakes the tray UI thread immediately via PostMessageW without right-click.
    pub fn post_pair_request(&self, req: Option<PendingPairRequest>) {
        if let Ok(mut slot) = self.pair_slot.lock() {
            slot.set(req);
        }
        unsafe { PostMessageW(self.hwnd as HWND, WM_PAIR_REQUEST, 0, 0) };
    }

    pub fn post_outgoing_pair_ready(&self, pair: OutgoingPair, files: Vec<PathBuf>) {
        if let Ok(mut q) = self.queue.lock() {
            q.push(TrayMessage::OutgoingPairReady { pair, files });
        }
        unsafe { PostMessageW(self.hwnd as HWND, WM_TRAY_UPDATE, 0, 0) };
    }

    pub fn post_outgoing_pair_error(&self, message: String) {
        if let Ok(mut q) = self.queue.lock() {
            q.push(TrayMessage::OutgoingPairError(message));
        }
        unsafe { PostMessageW(self.hwnd as HWND, WM_TRAY_UPDATE, 0, 0) };
    }

    pub fn post_peer_seen(&self, fingerprint: String) {
        if let Ok(mut q) = self.queue.lock() {
            q.push(TrayMessage::PeerSeenOnline(fingerprint.to_ascii_uppercase()));
        }
        unsafe { PostMessageW(self.hwnd as HWND, WM_TRAY_UPDATE, 0, 0) };
    }

    pub fn post_live_online(&self, snapshot: HashMap<String, bool>) {
        if let Ok(mut q) = self.queue.lock() {
            q.push(TrayMessage::LiveOnlineSnapshot(snapshot));
        }
        unsafe { PostMessageW(self.hwnd as HWND, WM_TRAY_UPDATE, 0, 0) };
    }

    pub fn post_device_reachability(&self, fingerprint: String, online: bool) {
        if let Ok(mut q) = self.queue.lock() {
            q.push(TrayMessage::DeviceReachability {
                fingerprint: fingerprint.to_ascii_uppercase(),
                online,
            });
        }
        unsafe { PostMessageW(self.hwnd as HWND, WM_TRAY_UPDATE, 0, 0) };
    }

    pub fn set_keep_awake(&self, active: bool) {
        unsafe { PostMessageW(self.hwnd as HWND, WM_KEEP_AWAKE, if active { 1 } else { 0 }, 0) };
    }
}

struct TrayState {
    hwnd: HWND,
    settings: Arc<SharedSettings>,
    app_data_dir: PathBuf,
    cert_file: PathBuf,
    key_file: PathBuf,
    fingerprint: String,
    status_text: String,
    queue: Arc<Mutex<Vec<TrayMessage>>>,
    pair_slot: Arc<Mutex<PairUiSlot>>,
    provider: Arc<CryptoProvider>,
    known_peers: Arc<Mutex<HashMap<String, DiscoveredPeer>>>,
    pairing: Option<Arc<PairingManager>>,
    pending_outgoing: Option<(OutgoingPair, Vec<PathBuf>)>,
    active_picker: Option<(Vec<PathBuf>, Vec<PickerEntry>)>,
    pending_clipboard_text: Option<String>,
    showing_pair_id: Option<String>,
    showing_incoming: bool,
    pin_revealed: bool,
    main_notice: Option<String>,
    detail_device_fp: Option<String>,
    confirm_forget: Option<(String, String)>,
    confirm_regen_pin: bool,
    active_send_cancel: Option<Arc<AtomicBool>>,
    active_send_fp: Option<String>,
    active_send_progress: Option<SendProgressView>,
    live_probe_stop: Option<Arc<AtomicBool>>,
    live_online: HashMap<String, bool>,
    online_misses: HashMap<String, u32>,
    checking_first_probe: bool,
    pending_explorer_files: Vec<PathBuf>,
    on_resume: Rc<dyn Fn()>,
    on_announce_now: Rc<dyn Fn()>,
}

thread_local! {
    static TRAY_STATE: RefCell<Option<TrayState>> = const { RefCell::new(None) };
    static TRAY_BORROW_SKIPS: std::cell::Cell<u64> = const { std::cell::Cell::new(0) };
}

fn note_tray_borrow_busy(context: &str) {
    let n = TRAY_BORROW_SKIPS.with(|c| {
        let next = c.get().saturating_add(1);
        c.set(next);
        next
    });
    if n == 1 || n == 10 || n == 100 || n.is_multiple_of(1000) {
        log::warn(&format!("tray state busy during {context} (count={n})"));
    }
}

fn with_tray_ref<R>(context: &str, f: impl FnOnce(&TrayState) -> R) -> Option<R> {
    TRAY_STATE.with(|cell| match cell.try_borrow() {
        Ok(guard) => guard.as_ref().map(f),
        Err(_) => {
            note_tray_borrow_busy(context);
            None
        }
    })
}

fn with_tray_mut<R>(context: &str, f: impl FnOnce(&mut TrayState) -> R) -> Option<R> {
    TRAY_STATE.with(|cell| match cell.try_borrow_mut() {
        Ok(mut guard) => guard.as_mut().map(f),
        Err(_) => {
            note_tray_borrow_busy(context);
            None
        }
    })
}

fn is_tray_busy() -> bool {
    TRAY_STATE.with(|cell| cell.try_borrow_mut().is_err())
}

pub struct TrayConfig {
    pub settings: Arc<SharedSettings>,
    pub app_data_dir: PathBuf,
    pub cert_file: PathBuf,
    pub key_file: PathBuf,
    pub fingerprint: String,
    pub status_text: String,
    pub error_balloon: Option<String>,
    pub provider: Arc<CryptoProvider>,
    pub known_peers: Arc<Mutex<HashMap<String, DiscoveredPeer>>>,
    pub pairing: Option<Arc<PairingManager>>,
    pub on_resume: Box<dyn Fn()>,
    pub on_announce_now: Box<dyn Fn()>,
    pub on_ready: Box<dyn FnOnce(TrayHandle)>,
}

#[derive(Default)]
struct CleanupOnce {
    done: bool,
}

impl CleanupOnce {
    fn begin(&mut self) -> bool {
        if self.done {
            false
        } else {
            self.done = true;
            true
        }
    }
}

/// Decides whether a modal dialog loop should repost WM_QUIT after exiting.
fn repost_quit_code(get_message_result: i32, wparam: WPARAM) -> Option<i32> {
    if get_message_result == 0 {
        Some(wparam as i32)
    } else {
        None
    }
}

pub fn run_event_loop(cfg: TrayConfig) -> Result<(), String> {
    unsafe {
        let com_hr = CoInitializeEx(ptr::null(), COINIT_APARTMENTTHREADED as u32);
        let com_needs_uninit = com_hr == 0 || com_hr == 1;
        let hinstance = GetModuleHandleW(ptr::null());
        let class_name = wide("DropIT_TrayWindowClass");

        let wc = WNDCLASSW {
            style: 0,
            lpfnWndProc: Some(wnd_proc),
            cbClsExtra: 0,
            cbWndExtra: 0,
            hInstance: hinstance,
            hIcon: ptr::null_mut(),
            hCursor: ptr::null_mut(),
            hbrBackground: ptr::null_mut(),
            lpszMenuName: ptr::null(),
            lpszClassName: class_name.as_ptr(),
        };
        if RegisterClassW(&wc) == 0 {
            return Err("RegisterClassW failed".to_string());
        }

        let input_cls = wide("DropIT_InputDialogClass");
        let input_wc = WNDCLASSW {
            style: 0,
            lpfnWndProc: Some(input_dlg_proc),
            cbClsExtra: 0,
            cbWndExtra: 0,
            hInstance: hinstance,
            hIcon: ptr::null_mut(),
            hCursor: ptr::null_mut(),
            hbrBackground: 6 as _, // COLOR_BTNFACE + 1
            lpszMenuName: ptr::null(),
            lpszClassName: input_cls.as_ptr(),
        };
        RegisterClassW(&input_wc);

        let window_title = wide("CircleDrop");
        let hwnd = CreateWindowExW(
            0,
            class_name.as_ptr(),
            window_title.as_ptr(),
            0,
            0,
            0,
            0,
            0,
            ptr::null_mut(),
            ptr::null_mut(),
            hinstance,
            ptr::null(),
        );
        if hwnd.is_null() {
            return Err("CreateWindowExW failed".to_string());
        }

        let hicon = create_drop_icon(cfg.error_balloon.is_some());
        let queue = Arc::new(Mutex::new(Vec::new()));
        let pair_slot = Arc::new(Mutex::new(PairUiSlot::default()));

        let state = Box::new(TrayState {
            hwnd,
            settings: cfg.settings.clone(),
            app_data_dir: cfg.app_data_dir,
            cert_file: cfg.cert_file,
            key_file: cfg.key_file,
            fingerprint: cfg.fingerprint,
            status_text: cfg.status_text.clone(),
            queue: Arc::clone(&queue),
            pair_slot: Arc::clone(&pair_slot),
            provider: cfg.provider,
            known_peers: cfg.known_peers,
            pairing: cfg.pairing,
            pending_outgoing: None,
            active_picker: None,
            pending_clipboard_text: None,
            showing_pair_id: None,
            showing_incoming: false,
            pin_revealed: false,
            main_notice: None,
            detail_device_fp: None,
            confirm_forget: None,
            confirm_regen_pin: false,
            active_send_cancel: None,
            active_send_fp: None,
            active_send_progress: None,
            live_probe_stop: None,
            live_online: HashMap::new(),
            online_misses: HashMap::new(),
            checking_first_probe: false,
            pending_explorer_files: Vec::new(),
            on_resume: Rc::from(cfg.on_resume),
            on_announce_now: Rc::from(cfg.on_announce_now),
        });
        TRAY_STATE.with(|cell| {
            if let Ok(mut guard) = cell.try_borrow_mut() {
                *guard = Some(*state);
            }
        });

        if let Err(e) = ui_win::init(handle_main_ui_action, handle_pair_ui_action) {
            log::warn(&format!("native UI window init failed: {e}"));
        }

        let alias = cfg.settings.device_name();
        add_tray_icon(hwnd, hicon, &tooltip_text(&alias, &cfg.status_text));
        if let Some(err) = &cfg.error_balloon {
            show_balloon(hwnd, "CircleDrop", err, true);
        }

        (cfg.on_ready)(TrayHandle {
            hwnd: hwnd as usize,
            queue,
            pair_slot,
        });

        let mut msg: MSG = mem::zeroed();
        while GetMessageW(&mut msg, ptr::null_mut(), 0, 0) > 0 {
            TranslateMessage(&msg);
            DispatchMessageW(&msg);
        }

        let mut cleanup = CleanupOnce::default();
        if cleanup.begin() {
            with_tray_mut("tray_exit_cleanup", |s| {
                stop_live_probe(s);
                if let Some(c) = s.active_send_cancel.as_ref() {
                    c.store(true, Ordering::Release);
                }
            });
            SetThreadExecutionState(ES_CONTINUOUS);
            ui_win::shutdown();
            remove_tray_icon(hwnd);
            if !hicon.is_null() {
                DestroyIcon(hicon);
            }
            TRAY_STATE.with(|cell| {
                if let Ok(mut guard) = cell.try_borrow_mut() {
                    drop(guard.take());
                }
            });
            if com_needs_uninit {
                CoUninitialize();
            }
        }
    }
    Ok(())
}

unsafe extern "system" fn wnd_proc(
    hwnd: HWND,
    msg: u32,
    wparam: WPARAM,
    lparam: LPARAM,
) -> LRESULT {
    match msg {
        WM_TRAY_CALLBACK => {
            let event = (lparam & 0xFFFF) as u32;
            if event == WM_LBUTTONUP {
                if picker::bring_active_picker_to_front() {
                    return 0;
                }
                with_tray_mut("tray_left_click", |s| {
                    s.confirm_forget = None;
                    s.confirm_regen_pin = false;
                    s.detail_device_fp = None;
                    // Intentionally keeps `s.active_picker` so closing during picker resumes it!
                });
                open_main_and_start_live_probe_global();
            } else if event == WM_RBUTTONUP || event == WM_CONTEXTMENU {
                unsafe { show_context_menu(hwnd) };
            } else if event == NIN_BALLOONUSERCLICK {
                let dir = with_tray_ref("balloon_click", |s| s.settings.ensure_receive_dir().ok()).flatten();
                if let Some(d) = dir {
                    open_path(&d);
                }
            }
            0
        }
        WM_TRAY_UPDATE => {
            if is_tray_busy() {
                unsafe { PostMessageW(hwnd, msg, wparam, lparam) };
            } else {
                unsafe { drain_updates(hwnd) };
            }
            0
        }
        WM_PAIR_REQUEST => {
            if is_tray_busy() {
                unsafe { PostMessageW(hwnd, msg, wparam, lparam) };
            } else {
                unsafe { process_pair_slot(hwnd) };
            }
            0
        }
        WM_SHOW_MAIN => {
            if is_tray_busy() {
                unsafe { PostMessageW(hwnd, msg, wparam, lparam) };
            } else if !picker::bring_active_picker_to_front() {
                with_tray_mut("wm_show_main", |s| {
                    s.confirm_forget = None;
                    s.confirm_regen_pin = false;
                    s.detail_device_fp = None;
                });
                open_main_and_start_live_probe_global();
            }
            0
        }
        WM_SEND_QUEUE => {
            if is_tray_busy() {
                unsafe { PostMessageW(hwnd, msg, wparam, lparam) };
            } else if with_tray_mut("send_queue", |s| {
                let files = explorer::drain_queue(&s.app_data_dir);
                s.pending_explorer_files.extend(files);
            })
            .is_some()
            {
                unsafe { SetTimer(hwnd, TIMER_SEND_QUEUE, 250, None) };
            }
            0
        }
        WM_TIMER if wparam == TIMER_SEND_QUEUE => {
            unsafe { KillTimer(hwnd, TIMER_SEND_QUEUE) };
            if is_tray_busy() {
                unsafe { SetTimer(hwnd, TIMER_SEND_QUEUE, 50, None) };
                return 0;
            }
            let files: Vec<PathBuf> = with_tray_mut("send_queue_timer", |s| {
                std::mem::take(&mut s.pending_explorer_files)
            })
            .unwrap_or_default();
            if !files.is_empty() {
                unsafe { choose_target_and_send(hwnd, files) };
            }
            0
        }
        WM_KEEP_AWAKE => {
            unsafe {
                if wparam != 0 {
                    SetThreadExecutionState(ES_CONTINUOUS | ES_SYSTEM_REQUIRED);
                } else {
                    SetThreadExecutionState(ES_CONTINUOUS);
                }
            }
            0
        }
        WM_POWERBROADCAST => {
            let event = wparam as u32;
            if event == PBT_APMRESUMEAUTOMATIC || event == PBT_APMRESUMESUSPEND {
                log::info(&format!("power resume event received (code={event})"));
                if let Some(on_resume) = with_tray_ref("power_resume", |s| Rc::clone(&s.on_resume)) {
                    on_resume();
                }
            }
            1
        }
        WM_DESTROY => {
            with_tray_mut("tray_destroy", |s| {
                stop_live_probe(s);
                if let Some(c) = s.active_send_cancel.as_ref() {
                    c.store(true, Ordering::Release);
                }
            });
            unsafe { PostQuitMessage(0) };
            0
        }
        _ => unsafe { DefWindowProcW(hwnd, msg, wparam, lparam) },
    }
}

unsafe fn process_pair_slot(_hwnd: HWND) {
    enum PairSlotAction {
        Hide,
        Show(PairMode),
    }
    let slot_action = with_tray_mut("process_pair_slot", |state| {
        let update = state
            .pair_slot
            .lock()
            .ok()
            .and_then(|mut slot| slot.take_if_dirty())?;
        let (_gen, maybe_req) = update;
        match maybe_req {
            None => {
                if state.showing_incoming {
                    state.showing_incoming = false;
                    state.showing_pair_id = None;
                    Some(PairSlotAction::Hide)
                } else {
                    None
                }
            }
            Some(req) => {
                // Verify session is still active & revealed so a stale compare code can never show.
                if let Some(pm) = state.pairing.as_ref()
                    && !pm.is_active_revealed(&req.pair_id)
                {
                    return None;
                }
                // Never replace an already-open active pairing dialog for a different session.
                if state.showing_incoming
                    && let Some(open_id) = state.showing_pair_id.as_deref()
                    && open_id != req.pair_id
                    && let Some(pm) = state.pairing.as_ref()
                    && pm.is_active_revealed(open_id)
                {
                    return None;
                }
                state.showing_incoming = true;
                state.showing_pair_id = Some(req.pair_id.clone());
                let fp8 = req.sender_fingerprint[..8.min(req.sender_fingerprint.len())].to_string();
                Some(PairSlotAction::Show(PairMode::Incoming {
                    pair_id: req.pair_id,
                    sender_alias: req.sender_alias,
                    sender_fp8: fp8,
                    compare_code_fmt: pairing::format_compare_code(&req.compare_code),
                    remaining_sec: req.expires_in_sec.max(1),
                }))
            }
        }
    })
    .flatten();

    match slot_action {
        Some(PairSlotAction::Hide) => ui_win::hide_pair_window(),
        Some(PairSlotAction::Show(mode)) => ui_win::show_pair_window(mode),
        None => {}
    }
}

unsafe fn drain_updates(hwnd: HWND) {
    let mut tooltips: Vec<String> = Vec::new();
    let mut balloons: Vec<(String, String, bool)> = Vec::new();
    let mut pair_to_show: Option<PairMode> = None;
    let mut main_model: Option<MainViewModel> = None;

    let ran = with_tray_mut("drain_updates", |state| {
        let msgs: Vec<TrayMessage> = match state.queue.lock() {
            Ok(mut q) => q.drain(..).collect(),
            Err(_) => return,
        };
        let mut dirty_main = false;
        for m in msgs {
            match m {
                TrayMessage::Status(status) => {
                    if status.starts_with("Listening") || status == "Paused" {
                        state.active_send_cancel = None;
                        state.active_send_fp = None;
                        state.active_send_progress = None;
                    }
                    state.status_text = status;
                    dirty_main = true;
                    let alias = state.settings.device_name();
                    tooltips.push(tooltip_text(&alias, &state.status_text));
                }
                TrayMessage::SendProgress(view) => {
                    if state.active_send_cancel.is_some() {
                        state.active_send_progress = Some(view);
                        dirty_main = true;
                    }
                }
                TrayMessage::Notice(msg) => {
                    state.main_notice = Some(msg);
                    dirty_main = true;
                }
                TrayMessage::Balloon { title, body, is_error } => {
                    balloons.push((title, body, is_error));
                }
                TrayMessage::OutgoingPairReady { pair, files } => {
                    let id = pair.pair_id.clone();
                    let alias = pair.receiver_alias.clone();
                    let code_fmt = pairing::format_compare_code(&pair.compare_code);
                    state.pending_outgoing = Some((pair, files));
                    state.showing_incoming = false;
                    state.showing_pair_id = Some(id.clone());
                    pair_to_show = Some(PairMode::Outgoing {
                        pair_id: id,
                        receiver_alias: alias,
                        compare_code_fmt: code_fmt,
                        remaining_sec: 60,
                    });
                }
                TrayMessage::OutgoingPairError(err) => {
                    state.main_notice = Some(err.clone());
                    dirty_main = true;
                    balloons.push(("CircleDrop Pair".to_string(), err, true));
                }
                TrayMessage::PeerSeenOnline(fp) => {
                    let up = fp.to_ascii_uppercase();
                    state.online_misses.insert(up.clone(), 0);
                    if state.live_online.insert(up, true) != Some(true) {
                        dirty_main = true;
                    }
                }
                TrayMessage::LiveOnlineSnapshot(snap) => {
                    let was_checking = state.checking_first_probe;
                    let mut any_changed = false;
                    let active_fp = state.active_send_fp.as_deref();
                    for (fp, ok) in snap {
                        let up = fp.to_ascii_uppercase();
                        let pinned = active_fp.map(|a| a.eq_ignore_ascii_case(&up)).unwrap_or(false);
                        if apply_online_probe_result(
                            &mut state.live_online,
                            &mut state.online_misses,
                            &up,
                            ok,
                            pinned,
                        ) {
                            any_changed = true;
                        }
                    }
                    let still_checking = state.settings.paired_devices().iter().any(|d| {
                        let up = d.fingerprint.to_ascii_uppercase();
                        !state.live_online.contains_key(&up)
                    });
                    state.checking_first_probe = still_checking;
                    if was_checking != still_checking || any_changed {
                        dirty_main = true;
                    }
                }
                TrayMessage::DeviceReachability { fingerprint, online } => {
                    let up = fingerprint.to_ascii_uppercase();
                    let pinned = state
                        .active_send_fp
                        .as_deref()
                        .map(|a| a.eq_ignore_ascii_case(&up))
                        .unwrap_or(false);
                    if apply_online_probe_result(
                        &mut state.live_online,
                        &mut state.online_misses,
                        &up,
                        online,
                        pinned,
                    ) {
                        dirty_main = true;
                    }
                }
            }
        }
        if dirty_main {
            main_model = Some(build_main_model(state));
        }
    });
    if ran.is_none() {
        return;
    }

    for tip in tooltips {
        unsafe { update_tooltip(hwnd, &tip) };
    }
    for (title, body, is_error) in balloons {
        unsafe { show_balloon(hwnd, &title, &body, is_error) };
    }
    if let Some(mode) = pair_to_show {
        ui_win::show_pair_window(mode);
    }
    if let Some(model) = main_model {
        ui_win::refresh_main_if_visible(model);
    }
}

fn open_main_and_start_live_probe_global() {
    let prep = with_tray_mut("open_main_and_probe", |state| {
        let on_announce = Rc::clone(&state.on_announce_now);
        let start_probe = if state.live_probe_stop.is_none() {
            let stop = Arc::new(AtomicBool::new(false));
            state.live_probe_stop = Some(Arc::clone(&stop));
            state.checking_first_probe = state.live_online.is_empty();
            Some((
                stop,
                Arc::clone(&state.settings),
                Arc::clone(&state.known_peers),
                Arc::clone(&state.provider),
                TrayHandle {
                    hwnd: state.hwnd as usize,
                    queue: Arc::clone(&state.queue),
                    pair_slot: Arc::clone(&state.pair_slot),
                },
            ))
        } else {
            None
        };
        let model = build_main_model(state);
        (on_announce, start_probe, model)
    });
    let Some((on_announce, start_probe, model)) = prep else {
        return;
    };
    on_announce();
    if let Some((stop, settings, known_peers, provider, handle)) = start_probe {
        spawn_live_probe_thread(stop, settings, known_peers, provider, handle);
    }
    ui_win::show_main_window(model);
}

fn spawn_live_probe_thread(
    stop: Arc<AtomicBool>,
    settings: Arc<SharedSettings>,
    known_peers: Arc<Mutex<HashMap<String, DiscoveredPeer>>>,
    provider: Arc<CryptoProvider>,
    handle: TrayHandle,
) {
    thread::Builder::new()
        .name("dropit-live-probe".into())
        .spawn(move || {
            let timeout = std::time::Duration::from_millis(1200);
            while !stop.load(Ordering::Acquire) {
                let paired = settings.paired_devices();
                let online_cache: Vec<DiscoveredPeer> = known_peers
                    .lock()
                    .map(|m| m.values().cloned().collect())
                    .unwrap_or_default();
                let mut handles = Vec::with_capacity(paired.len());
                for dev in paired {
                    let matched = online_cache
                        .iter()
                        .find(|d| d.fingerprint.eq_ignore_ascii_case(&dev.fingerprint));
                    let (ip_opt, port) = if let Some(d) = matched {
                        (Some(IpAddr::V4(d.ip)), d.port)
                    } else {
                        (dev.ip.parse::<IpAddr>().ok(), dev.port)
                    };
                    let fp = dev.fingerprint.to_ascii_uppercase();
                    let prov = Arc::clone(&provider);
                    handles.push(thread::spawn(move || {
                        let ok = ip_opt
                            .map(|ip| sender::probe_device_online(ip, port, &fp, prov, timeout))
                            .unwrap_or(false);
                        (fp, ok)
                    }));
                }
                let mut snap = HashMap::new();
                for h in handles {
                    if let Ok((fp, ok)) = h.join() {
                        snap.insert(fp, ok);
                    }
                }
                if stop.load(Ordering::Acquire) {
                    break;
                }
                handle.post_live_online(snap);
                // Sleep 2s in small chunks so window close stops polling within 100ms.
                for _ in 0..20 {
                    if stop.load(Ordering::Acquire) {
                        break;
                    }
                    thread::sleep(std::time::Duration::from_millis(100));
                }
            }
        })
        .ok();
}

fn stop_live_probe(state: &mut TrayState) {
    if let Some(stop) = state.live_probe_stop.take() {
        stop.store(true, Ordering::Release);
    }
    state.checking_first_probe = false;
}

fn build_main_model(state: &TrayState) -> MainViewModel {
    let cfg = state.settings.snapshot();
    let paused = state.settings.is_paused();
    let online_fps: Vec<String> = state
        .known_peers
        .lock()
        .map(|m| m.keys().map(|k| k.to_ascii_uppercase()).collect())
        .unwrap_or_default();

    let mut devices: Vec<DeviceRowModel> = Vec::new();
    for s in state.settings.trusted_senders() {
        let up = s.fingerprint.to_ascii_uppercase();
        let is_online = state
            .live_online
            .get(&up)
            .copied()
            .unwrap_or_else(|| online_fps.iter().any(|fp| fp == &up));
        devices.push(DeviceRowModel {
            fingerprint: s.fingerprint,
            alias: s.alias,
            is_trusted_mtls: true,
            is_online,
            is_checking: state.checking_first_probe && !state.live_online.contains_key(&up),
        });
    }
    for p in state.settings.paired_devices() {
        if !devices.iter().any(|d| d.fingerprint.eq_ignore_ascii_case(&p.fingerprint)) {
            let up = p.fingerprint.to_ascii_uppercase();
            let is_online = state
                .live_online
                .get(&up)
                .copied()
                .unwrap_or_else(|| online_fps.iter().any(|fp| fp == &up));
            devices.push(DeviceRowModel {
                fingerprint: p.fingerprint,
                alias: p.alias,
                is_trusted_mtls: p.trust_mode == TRUST_MUTUAL_TLS,
                is_online,
                is_checking: state.checking_first_probe && !state.live_online.contains_key(&up),
            });
        }
    }

    let status = if state.status_text.starts_with("Sending")
        || state.status_text.starts_with("Receiving")
        || state.status_text.starts_with("Waiting")
        || state.status_text.starts_with("Port ")
        || state.status_text.starts_with("Error:")
    {
        state.status_text.clone()
    } else if paused {
        "Paused".to_string()
    } else {
        "Ready".to_string()
    };

    let fp8 = state.fingerprint[..8.min(state.fingerprint.len())].to_string();
    let device_picker = state.active_picker.as_ref().map(|(files, entries)| {
        let rows = entries
            .iter()
            .enumerate()
            .map(|(idx, e)| match e {
                PickerEntry::Paired(dev, snapshot_online) => {
                    let up = dev.fingerprint.to_ascii_uppercase();
                    let is_online = state.live_online.get(&up).copied().unwrap_or(*snapshot_online);
                    let is_checking = state.checking_first_probe && !state.live_online.contains_key(&up);
                    let kind = if dev.trust_mode == TRUST_MUTUAL_TLS {
                        "Paired securely"
                    } else {
                        "PIN paired"
                    };
                    let subtitle = picker_row_subtitle(is_online, is_checking, kind);
                    PickerRowModel {
                        index: idx,
                        alias: dev.alias.clone(),
                        subtitle,
                        is_online,
                    }
                }
                PickerEntry::Discovered(d) => PickerRowModel {
                    index: idx,
                    alias: d.alias.clone(),
                    subtitle: "Online · Available to pair".to_string(),
                    is_online: true,
                },
            })
            .collect();
        let title = if state.pending_clipboard_text.is_some() {
            "Send clipboard".to_string()
        } else {
            let word = if files.len() == 1 { "file" } else { "files" };
            format!("Send {} {word}", files.len())
        };
        DevicePickerView { title, rows }
    });
    let detail_device = state.detail_device_fp.as_deref().and_then(|fp| {
        devices.iter().find(|d| d.fingerprint.eq_ignore_ascii_case(fp)).cloned()
    });
    MainViewModel {
        alias: cfg.device_name,
        status,
        is_paused: paused,
        is_sending: state.active_send_cancel.is_some(),
        send_progress: state.active_send_progress.clone(),
        receive_folder: cfg.receive_folder,
        start_with_windows: cfg.start_with_windows,
        explorer_menu: cfg.explorer_context_menu,
        pin: cfg.pin,
        pin_revealed: state.pin_revealed,
        own_fp8: fp8,
        devices,
        notice: state.main_notice.clone(),
        detail_device,
        confirm_forget: state.confirm_forget.clone(),
        confirm_regen_pin: state.confirm_regen_pin,
        device_picker,
    }
}

fn handle_main_ui_action(action: MainAction) {
    enum DeferredMain {
        None,
        PickFiles(HWND),
        PickFolder(HWND),
        EditDeviceName(HWND, String),
        ChooseTarget(HWND, Vec<PathBuf>),
        ClipboardFlow,
        OpenDir(PathBuf),
        DispatchPicker(HWND, PickerEntry, Vec<PathBuf>),
        PairByIp(HWND, Vec<PathBuf>),
        Announce,
        SendClipboard {
            target: SendTarget,
            device_id: String,
            text: String,
            cert_file: PathBuf,
            key_file: PathBuf,
            provider: Arc<CryptoProvider>,
            settings: Arc<SharedSettings>,
            handle: TrayHandle,
        },
        StopProbeOnly,
    }

    let outcome = with_tray_mut("handle_main_ui_action", |state| {
        let hwnd = state.hwnd;
        let mut deferred = DeferredMain::None;
        match action {
            MainAction::SendOrCancel => {
                if let Some(cancel) = state.active_send_cancel.as_ref() {
                    cancel.store(true, Ordering::Release);
                    state.active_send_progress = None;
                    state.status_text = format!("Listening (port {})", state.settings.bound_port);
                    state.main_notice = Some("Send cancelled.".to_string());
                } else {
                    state.pending_clipboard_text = None;
                    deferred = DeferredMain::PickFiles(hwnd);
                }
            }
            MainAction::SendClipboard => {
                return (DeferredMain::ClipboardFlow, None, None, hwnd);
            }
            MainAction::OpenFolder => {
                if let Ok(dir) = state.settings.ensure_receive_dir() {
                    deferred = DeferredMain::OpenDir(dir);
                }
            }
            MainAction::ChangeFolder => {
                deferred = DeferredMain::PickFolder(hwnd);
            }
            MainAction::TogglePause => {
                let now_paused = state.settings.toggle_paused();
                state.status_text = if now_paused {
                    "Paused".to_string()
                } else {
                    format!("Listening (port {})", state.settings.bound_port)
                };
            }
            MainAction::ToggleStartup => {
                let cur = state.settings.snapshot().start_with_windows;
                if let Err(e) = state.settings.set_start_with_windows(!cur) {
                    state.main_notice = Some(e);
                }
            }
            MainAction::ToggleExplorer => {
                let cur = state.settings.snapshot().explorer_context_menu;
                if let Err(e) = state.settings.set_explorer_context_menu(!cur) {
                    state.main_notice = Some(e);
                }
            }
            MainAction::EditDeviceName => {
                let current = state.settings.device_name();
                deferred = DeferredMain::EditDeviceName(hwnd, current);
            }
            MainAction::TogglePin => {
                state.pin_revealed = !state.pin_revealed;
            }
            MainAction::RegeneratePin => {
                state.confirm_regen_pin = true;
                state.confirm_forget = None;
                state.detail_device_fp = None;
            }
            MainAction::CancelRegeneratePin => {
                state.confirm_regen_pin = false;
            }
            MainAction::ConfirmRegeneratePin => {
                state.confirm_regen_pin = false;
                if let Some(res) = apply_regen_pin_decision(true, || state.settings.regenerate_pin().map(|_| ())) {
                    match res {
                        Ok(()) => {
                            state.main_notice = Some("New global PIN generated. Devices paired securely will keep working; others need the new PIN.".to_string());
                            deferred = DeferredMain::Announce;
                        }
                        Err(e) => state.main_notice = Some(e),
                    }
                }
            }
            MainAction::OpenDeviceDetails(fp) => {
                state.detail_device_fp = Some(fp);
            }
            MainAction::CloseDeviceDetails => {
                state.detail_device_fp = None;
            }
            MainAction::RequestForget(fp, alias) => {
                state.detail_device_fp = None;
                state.confirm_forget = Some((fp, alias));
            }
            MainAction::CancelForget => {
                state.confirm_forget = None;
            }
            MainAction::ConfirmForget(fp, alias) => {
                state.confirm_forget = None;
                state.detail_device_fp = None;
                state.settings.forget_paired_device(&fp);
                match state.settings.forget_trusted_sender_and_regen_pin(&fp) {
                    Ok(_) => {
                        state.pin_revealed = true;
                        state.main_notice = Some(format!("{alias} forgotten and blocked. Global PIN regenerated."));
                        deferred = DeferredMain::Announce;
                    }
                    Err(e) => state.main_notice = Some(e),
                }
            }
            MainAction::DismissNotice => {
                state.main_notice = None;
            }
            MainAction::DropFiles(files) => {
                return (DeferredMain::ChooseTarget(hwnd, files), None, None, hwnd);
            }
            MainAction::DropOnDevice(fp, files) => {
                if let Some(entry) = build_picker_entries(state).into_iter().find(|e| match e {
                    PickerEntry::Paired(d, _) => d.fingerprint.eq_ignore_ascii_case(&fp),
                    PickerEntry::Discovered(d) => d.fingerprint.eq_ignore_ascii_case(&fp),
                }) {
                    state.active_picker = None;
                    deferred = DeferredMain::DispatchPicker(hwnd, entry, files);
                } else {
                    return (DeferredMain::ChooseTarget(hwnd, files), None, None, hwnd);
                }
            }
            MainAction::DropFolderRejected => {
                state.main_notice = Some("Folders aren't supported yet. Drop files instead.".to_string());
            }
            MainAction::WindowClosed => {
                state.confirm_regen_pin = false;
                stop_live_probe(state);
                return (DeferredMain::StopProbeOnly, None, None, hwnd);
            }
            MainAction::PickerSelect(idx) => {
                if let Some(clip_text) = state.pending_clipboard_text.take() {
                    if let Some((_, entries)) = state.active_picker.take()
                        && let Some(PickerEntry::Paired(dev, _)) = entries.get(idx)
                    {
                        if dev.trust_mode != TRUST_MUTUAL_TLS {
                            state.main_notice = Some("Pair securely to send clipboard.".to_string());
                        } else if let Ok(ip) = dev.ip.parse::<IpAddr>() {
                            let target = SendTarget {
                                ip,
                                port: dev.port,
                                alias: dev.alias.clone(),
                                fingerprint: dev.fingerprint.clone(),
                            };
                            state.main_notice = Some(format!("Sending clipboard to {}...", target.alias));
                            deferred = DeferredMain::SendClipboard {
                                target,
                                device_id: dev.id.clone(),
                                text: clip_text,
                                cert_file: state.cert_file.clone(),
                                key_file: state.key_file.clone(),
                                provider: Arc::clone(&state.provider),
                                settings: Arc::clone(&state.settings),
                                handle: TrayHandle {
                                    hwnd: state.hwnd as usize,
                                    queue: Arc::clone(&state.queue),
                                    pair_slot: Arc::clone(&state.pair_slot),
                                },
                            };
                        }
                    }
                } else if let Some((files, entries)) = state.active_picker.take()
                    && let Some(entry) = entries.into_iter().nth(idx)
                {
                    deferred = DeferredMain::DispatchPicker(hwnd, entry, files);
                }
            }
            MainAction::PickerPairByIp => {
                state.pending_clipboard_text = None;
                let Some((files, _)) = state.active_picker.take() else {
                    return (DeferredMain::None, None, None, hwnd);
                };
                return (DeferredMain::PairByIp(hwnd, files), None, None, hwnd);
            }
            MainAction::PickerCancel => {
                state.pending_clipboard_text = None;
                state.active_picker = None;
            }
        }
        let alias = state.settings.device_name();
        let tip = tooltip_text(&alias, &state.status_text);
        let model = build_main_model(state);
        (deferred, Some(tip), Some(model), hwnd)
    });

    let Some((deferred, tip_opt, model_opt, hwnd)) = outcome else {
        return;
    };

    // Execute all Win32/modal/picker/UI/network operations with NO TRAY_STATE borrow held.
    if let Some(tip) = tip_opt {
        unsafe { update_tooltip(hwnd, &tip) };
    }
    if let Some(model) = model_opt {
        ui_win::refresh_main_if_visible(model);
    }

    match deferred {
        DeferredMain::None | DeferredMain::StopProbeOnly => {}
        DeferredMain::ClipboardFlow => start_clipboard_send_flow_global(),
        DeferredMain::ChooseTarget(h, files) => unsafe { choose_target_and_send(h, files) },
        DeferredMain::OpenDir(dir) => open_path(&dir),
        DeferredMain::PickFiles(h) => {
            let owner = ui_win::main_window_hwnd().unwrap_or(h);
            let files = picker::pick_files(owner);
            ui_win::trim_working_set();
            if !files.is_empty() {
                unsafe { choose_target_and_send(h, files) };
            }
        }
        DeferredMain::EditDeviceName(h, current) => {
            let owner = ui_win::main_window_hwnd().unwrap_or(h);
            if let Some(input) = prompt_input_box(
                owner,
                "CircleDrop Device Name",
                "Enter a name for this PC (max 48 characters):",
                &current,
                false,
            ) {
                let res = with_tray_mut("edit_device_name", |state| match state.settings.set_device_name(&input) {
                    Ok(_) => {
                        state.main_notice = Some("Device name updated.".to_string());
                        let alias = state.settings.device_name();
                        let tip = tooltip_text(&alias, &state.status_text);
                        (Some(tip), Some(Rc::clone(&state.on_announce_now)), build_main_model(state))
                    }
                    Err(e) => {
                        state.main_notice = Some(e);
                        (None, None, build_main_model(state))
                    }
                });
                if let Some((tip_opt, announce_opt, model)) = res {
                    if let Some(tip) = tip_opt {
                        unsafe { update_tooltip(h, &tip) };
                    }
                    if let Some(on_announce) = announce_opt {
                        on_announce();
                    }
                    ui_win::refresh_main_if_visible(model);
                }
            }
        }
        DeferredMain::PickFolder(h) => {
            let owner = ui_win::main_window_hwnd().unwrap_or(h);
            if let Some(folder) = picker::pick_folder(owner) {
                let updated = with_tray_mut("update_receive_folder", |state| {
                    if let Err(e) = state.settings.update_receive_folder(&folder) {
                        state.main_notice = Some(e);
                    }
                    build_main_model(state)
                });
                if let Some(m) = updated {
                    ui_win::refresh_main_if_visible(m);
                }
            }
            ui_win::trim_working_set();
        }
        DeferredMain::DispatchPicker(h, entry, files) => {
            unsafe { dispatch_picker_entry(h, &entry, files) };
        }
        DeferredMain::PairByIp(h, files) => {
            let owner = ui_win::main_window_hwnd().unwrap_or(h);
            if let Some(input) = prompt_input_box(owner, "CircleDrop Pair Device", "Enter IP (e.g. 192.168.1.25):", "", false) {
                let (ip_str, port) = match input.trim().split_once(':') {
                    Some((host, p)) => (host.trim(), p.trim().parse::<u16>().unwrap_or(DEFAULT_PORT)),
                    None => (input.trim(), DEFAULT_PORT),
                };
                if let Ok(ip) = ip_str.parse::<IpAddr>() {
                    unsafe { pair_and_start_send(owner, ip, port, "CircleDrop Device", files) };
                } else if let Some(m) = with_tray_mut("pair_bad_ip", |state| {
                    state.main_notice = Some("Please enter a valid IPv4 address.".to_string());
                    build_main_model(state)
                }) {
                    ui_win::refresh_main_if_visible(m);
                }
            }
        }
        DeferredMain::Announce => {
            if let Some(cb) = with_tray_ref("announce_after_action", |s| Rc::clone(&s.on_announce_now)) {
                cb();
            }
        }
        DeferredMain::SendClipboard {
            target,
            device_id,
            text,
            cert_file,
            key_file,
            provider,
            settings,
            handle,
        } => {
            spawn_clipboard_send_worker(handle, settings, target, device_id, text, cert_file, key_file, provider);
        }
    }
}

fn handle_pair_ui_action(action: PairAction) {
    enum PairDeferred {
        None,
        AcceptedBalloon(HWND, Option<MainViewModel>),
        SpawnCancel {
            pair: OutgoingPair,
            cert_file: PathBuf,
            key_file: PathBuf,
            provider: Arc<CryptoProvider>,
        },
        StartOutgoing {
            pair: OutgoingPair,
            files: Vec<PathBuf>,
            cancel: Arc<AtomicBool>,
            settings: Arc<SharedSettings>,
            cert_file: PathBuf,
            key_file: PathBuf,
            provider: Arc<CryptoProvider>,
            handle: TrayHandle,
        },
    }

    let deferred = with_tray_mut("handle_pair_ui_action", |state| {
        let hwnd = state.hwnd;
        match action {
            PairAction::IncomingAccept(pair_id) => {
                if state.showing_pair_id.as_deref() != Some(pair_id.as_str()) {
                    return PairDeferred::None;
                }
                state.showing_pair_id = None;
                state.showing_incoming = false;
                let mut accepted = false;
                if let Some(pm) = state.pairing.as_ref()
                    && pm.accept_pending(&pair_id)
                {
                    state.main_notice = Some("Accepted pairing. Waiting for sender confirmation.".to_string());
                    accepted = true;
                }
                let model = build_main_model(state);
                if accepted {
                    PairDeferred::AcceptedBalloon(hwnd, Some(model))
                } else {
                    PairDeferred::None
                }
            }
            PairAction::IncomingReject(pair_id) => {
                if state.showing_pair_id.as_deref() == Some(pair_id.as_str()) {
                    state.showing_pair_id = None;
                    state.showing_incoming = false;
                }
                if let Some(pm) = state.pairing.as_ref() {
                    pm.reject_pending(&pair_id);
                }
                PairDeferred::None
            }
            PairAction::OutgoingMatch(pair_id) => {
                let Some((pair, files)) = state.pending_outgoing.take() else {
                    return PairDeferred::None;
                };
                if pair.pair_id != pair_id {
                    return PairDeferred::None;
                }
                state.showing_pair_id = None;
                let cancel = Arc::new(AtomicBool::new(false));
                state.active_send_cancel = Some(Arc::clone(&cancel));
                let target_fp = pair.receiver_fingerprint.to_ascii_uppercase();
                state.active_send_fp = Some(target_fp.clone());
                state.online_misses.insert(target_fp.clone(), 0);
                state.live_online.insert(target_fp, true);
                PairDeferred::StartOutgoing {
                    pair,
                    files,
                    cancel,
                    settings: Arc::clone(&state.settings),
                    cert_file: state.cert_file.clone(),
                    key_file: state.key_file.clone(),
                    provider: Arc::clone(&state.provider),
                    handle: TrayHandle {
                        hwnd: state.hwnd as usize,
                        queue: Arc::clone(&state.queue),
                        pair_slot: Arc::clone(&state.pair_slot),
                    },
                }
            }
            PairAction::OutgoingCancel(pair_id) => {
                let Some((pair, _)) = state.pending_outgoing.take() else {
                    return PairDeferred::None;
                };
                if pair.pair_id != pair_id {
                    return PairDeferred::None;
                }
                state.showing_pair_id = None;
                PairDeferred::SpawnCancel {
                    pair,
                    cert_file: state.cert_file.clone(),
                    key_file: state.key_file.clone(),
                    provider: Arc::clone(&state.provider),
                }
            }
        }
    })
    .unwrap_or(PairDeferred::None);

    match deferred {
        PairDeferred::None => {}
        PairDeferred::AcceptedBalloon(hwnd, model) => {
            unsafe {
                show_balloon(hwnd, "CircleDrop Pairing", "Accepted. Waiting for sender confirmation.", false);
            }
            if let Some(m) = model {
                ui_win::refresh_main_if_visible(m);
            }
        }
        PairDeferred::SpawnCancel { pair, cert_file, key_file, provider } => {
            thread::Builder::new()
                .name("dropit-pair-cancel".into())
                .spawn(move || {
                    let _ = sender::pair_confirm(&pair, false, &cert_file, &key_file, provider);
                })
                .ok();
        }
        PairDeferred::StartOutgoing { pair, files, cancel, settings, cert_file, key_file, provider, handle } => {
            spawn_outgoing_confirm_and_send(pair, files, cancel, settings, cert_file, key_file, provider, handle);
        }
    }
}

unsafe fn show_context_menu(hwnd: HWND) {
    // Snapshot all menu state under a short borrow, then drop borrow BEFORE TrackPopupMenu!
    let snapshot = with_tray_ref("show_context_menu_snapshot", |state| {
        let cfg = state.settings.snapshot();
        let alias = cfg.device_name.clone();
        let paused = state.settings.is_paused();
        let sending = state.active_send_cancel.is_some();
        let status = if state.status_text.starts_with("Receiving")
            || state.status_text.starts_with("Sending")
            || state.status_text.starts_with("Waiting")
            || state.status_text.starts_with("Port ")
            || state.status_text.starts_with("Error:")
        {
            state.status_text.clone()
        } else if paused {
            "Paused".to_string()
        } else {
            "Ready".to_string()
        };
        let mut forget_entries: Vec<(String, String)> = Vec::new();
        for s in state.settings.trusted_senders() {
            forget_entries.push((s.fingerprint.clone(), s.alias.clone()));
        }
        for p in state.settings.paired_devices() {
            if !forget_entries.iter().any(|(fp, _)| fp.eq_ignore_ascii_case(&p.fingerprint)) {
                forget_entries.push((p.fingerprint.clone(), p.alias.clone()));
            }
        }
        (cfg, alias, paused, sending, status, forget_entries)
    });
    let Some((cfg, alias, paused, sending, status, forget_entries)) = snapshot else {
        return;
    };

    unsafe { update_tooltip(hwnd, &tooltip_text(&alias, &status)) };

    let menu = unsafe { CreatePopupMenu() };
    if menu.is_null() {
        return;
    }

    let header = wide(&format!("{alias} - {status}"));
    let open_win_label = wide("Open CircleDrop");
    let send_label = wide("Send file...");
    let send_clip_label = wide("Send clipboard");
    let cancel_label = wide("Cancel send");
    let open_label = wide("Open receive folder");
    let pause_label = wide(if paused { "Resume receiving" } else { "Pause receiving" });
    let startup_label = wide("Start with Windows");
    let explorer_label = wide("Explorer right-click menu");
    let show_pin_label = wide("Show PIN");
    let regen_pin_label = wide("Regenerate PIN");
    let forget_label = wide("Forget device");
    let quit_label = wide("Quit");

    let forget_sub = unsafe { CreatePopupMenu() };
    if !forget_sub.is_null() {
        if forget_entries.is_empty() {
            let empty_w = wide("(No paired devices)");
            unsafe { AppendMenuW(forget_sub, MF_STRING | MF_GRAYED, 0, empty_w.as_ptr()) };
        } else {
            for (idx, (fp, dev_alias)) in forget_entries.iter().enumerate() {
                let fp8 = &fp[..8.min(fp.len())];
                let lbl = wide(&format!("{dev_alias} ({fp8})"));
                unsafe { AppendMenuW(forget_sub, MF_STRING, ID_FORGET_BASE + idx, lbl.as_ptr()) };
            }
        }
    }

    let startup_flags = MF_STRING | if cfg.start_with_windows { MF_CHECKED } else { MF_UNCHECKED };
    let explorer_flags = MF_STRING | if cfg.explorer_context_menu { MF_CHECKED } else { MF_UNCHECKED };

    let cmd = unsafe {
        AppendMenuW(menu, MF_STRING | MF_GRAYED, ID_STATUS, header.as_ptr());
        AppendMenuW(menu, MF_SEPARATOR, 0, ptr::null());
        AppendMenuW(menu, MF_STRING, ID_OPEN_WINDOW, open_win_label.as_ptr());
        if sending {
            AppendMenuW(menu, MF_STRING, ID_CANCEL_SEND, cancel_label.as_ptr());
        } else {
            AppendMenuW(menu, MF_STRING, ID_SEND_FILE, send_label.as_ptr());
            AppendMenuW(menu, MF_STRING, ID_SEND_CLIPBOARD, send_clip_label.as_ptr());
        }
        AppendMenuW(menu, MF_STRING, ID_OPEN_FOLDER, open_label.as_ptr());
        AppendMenuW(menu, MF_STRING, ID_TOGGLE_PAUSE, pause_label.as_ptr());
        AppendMenuW(menu, startup_flags, ID_TOGGLE_STARTUP, startup_label.as_ptr());
        AppendMenuW(menu, explorer_flags, ID_TOGGLE_EXPLORER, explorer_label.as_ptr());
        AppendMenuW(menu, MF_SEPARATOR, 0, ptr::null());
        AppendMenuW(menu, MF_STRING, ID_SHOW_PIN, show_pin_label.as_ptr());
        AppendMenuW(menu, MF_STRING, ID_REGEN_PIN, regen_pin_label.as_ptr());
        if !forget_sub.is_null() {
            AppendMenuW(menu, MF_POPUP, forget_sub as usize, forget_label.as_ptr());
        }
        AppendMenuW(menu, MF_SEPARATOR, 0, ptr::null());
        AppendMenuW(menu, MF_STRING, ID_QUIT, quit_label.as_ptr());

        let mut pt = POINT { x: 0, y: 0 };
        GetCursorPos(&mut pt);
        SetForegroundWindow(hwnd);
        let c = TrackPopupMenu(
            menu,
            TPM_BOTTOMALIGN | TPM_LEFTALIGN | TPM_RIGHTBUTTON | TPM_RETURNCMD,
            pt.x,
            pt.y,
            0,
            hwnd,
            ptr::null(),
        );
        PostMessageW(hwnd, WM_NULL, 0, 0);
        DestroyMenu(menu);
        c
    };

    match cmd as usize {
        ID_OPEN_WINDOW => {
            if !picker::bring_active_picker_to_front() {
                with_tray_mut("menu_open", |state| {
                    state.confirm_forget = None;
                    state.confirm_regen_pin = false;
                    state.detail_device_fp = None;
                });
                open_main_and_start_live_probe_global();
            }
        }
        ID_SEND_FILE => {
            with_tray_mut("menu_send_clear_clip", |state| {
                state.pending_clipboard_text = None;
            });
            let owner = ui_win::main_window_hwnd().unwrap_or(hwnd);
            let files = picker::pick_files(owner);
            ui_win::trim_working_set();
            if !files.is_empty() {
                unsafe { choose_target_and_send(hwnd, files) };
            }
        }
        ID_SEND_CLIPBOARD => {
            start_clipboard_send_flow_global();
        }
        ID_CANCEL_SEND => {
            let cancelled = with_tray_mut("menu_cancel_send", |state| {
                if let Some(cancel) = state.active_send_cancel.as_ref() {
                    cancel.store(true, Ordering::Release);
                    state.active_send_progress = None;
                    state.status_text = format!("Listening (port {})", state.settings.bound_port);
                    true
                } else {
                    false
                }
            })
            .unwrap_or(false);
            if cancelled {
                unsafe { update_tooltip(hwnd, &tooltip_text(&alias, "Ready")) };
            }
        }
        ID_OPEN_FOLDER => {
            let dir = with_tray_ref("menu_open_folder", |state| state.settings.ensure_receive_dir().ok()).flatten();
            if let Some(d) = dir {
                open_path(&d);
            }
        }
        ID_TOGGLE_PAUSE => {
            let res = with_tray_mut("menu_toggle_pause", |state| {
                let now_paused = state.settings.toggle_paused();
                state.status_text = if now_paused {
                    "Paused".to_string()
                } else {
                    format!("Listening (port {})", state.settings.bound_port)
                };
                (now_paused, build_main_model(state))
            });
            if let Some((now_paused, model)) = res {
                unsafe { update_tooltip(hwnd, &tooltip_text(&alias, if now_paused { "Paused" } else { "Ready" })) };
                ui_win::refresh_main_if_visible(model);
            }
        }
        ID_TOGGLE_STARTUP => {
            let res = with_tray_mut("menu_toggle_startup", |state| {
                let err = state.settings.set_start_with_windows(!cfg.start_with_windows).err();
                (err, build_main_model(state))
            });
            if let Some((err, model)) = res {
                if let Some(e) = err {
                    show_message_box(hwnd, "CircleDrop Error", &e, true);
                }
                ui_win::refresh_main_if_visible(model);
            }
        }
        ID_TOGGLE_EXPLORER => {
            let res = with_tray_mut("menu_toggle_explorer", |state| {
                let err = state.settings.set_explorer_context_menu(!cfg.explorer_context_menu).err();
                (err, build_main_model(state))
            });
            if let Some((err, model)) = res {
                if let Some(e) = err {
                    show_message_box(hwnd, "CircleDrop Error", &e, true);
                }
                ui_win::refresh_main_if_visible(model);
            }
        }
        ID_SHOW_PIN => {
            if let Some(model) = with_tray_mut("menu_show_pin", |state| {
                state.pin_revealed = true;
                state.confirm_forget = None;
                state.confirm_regen_pin = false;
                build_main_model(state)
            }) {
                ui_win::show_main_window(model);
            }
        }
        ID_REGEN_PIN => {
            if let Some(model) = with_tray_mut("menu_regen_pin_confirm", |state| {
                state.confirm_regen_pin = true;
                state.confirm_forget = None;
                state.detail_device_fp = None;
                build_main_model(state)
            }) {
                ui_win::show_main_window(model);
            }
        }
        x if x >= ID_FORGET_BASE && x < ID_FORGET_BASE + forget_entries.len() => {
            let (fp, dev_alias) = forget_entries[x - ID_FORGET_BASE].clone();
            if let Some(model) = with_tray_mut("menu_forget", |state| {
                state.confirm_forget = Some((fp, dev_alias));
                build_main_model(state)
            }) {
                ui_win::show_main_window(model);
            }
        }
        ID_QUIT => {
            log::info("quit requested from tray menu");
            unsafe { PostQuitMessage(0) };
        }
        _ => {}
    }
}

enum PickerEntry {
    Paired(crate::config::PairedDevice, bool /* online */),
    Discovered(DiscoveredPeer),
}

fn build_picker_entries(state: &TrayState) -> Vec<PickerEntry> {
    let paired = state.settings.paired_devices();
    let online: Vec<DiscoveredPeer> = state
        .known_peers
        .lock()
        .map(|m| m.values().cloned().collect())
        .unwrap_or_default();

    let mut entries: Vec<PickerEntry> = Vec::new();
    for p in paired {
        let matched = online
            .iter()
            .find(|d| d.fingerprint.eq_ignore_ascii_case(&p.fingerprint));
        let mut dev = p;
        let is_online = if let Some(d) = matched {
            dev.ip = d.ip.to_string();
            dev.port = d.port;
            dev.alias = d.alias.clone();
            true
        } else {
            false
        };
        entries.push(PickerEntry::Paired(dev, is_online));
    }
    for d in online {
        if d.protocol == "https"
            && !entries.iter().any(|e| match e {
                PickerEntry::Paired(p, _) => p.fingerprint.eq_ignore_ascii_case(&d.fingerprint),
                PickerEntry::Discovered(x) => x.fingerprint.eq_ignore_ascii_case(&d.fingerprint),
            })
        {
            entries.push(PickerEntry::Discovered(d));
        }
    }
    entries
}

fn start_clipboard_send_flow_global() {
    let text = match clipboard::read_windows_clipboard_text() {
        Ok(t) => t,
        Err(msg) => {
            let hwnd = with_tray_mut("clip_err", |state| {
                state.main_notice = Some(msg.clone());
                state.hwnd
            });
            if let Some(h) = hwnd {
                unsafe { show_balloon(h, "CircleDrop Clipboard", &msg, true) };
            }
            open_main_and_start_live_probe_global();
            return;
        }
    };
    let no_devices_hwnd = with_tray_mut("clip_prep", |state| {
        let entries: Vec<PickerEntry> = build_picker_entries(state)
            .into_iter()
            .filter(|e| matches!(e, PickerEntry::Paired(_, _)))
            .collect();
        if entries.is_empty() {
            state.main_notice = Some("No paired devices yet. Pair securely first.".to_string());
            Some(state.hwnd)
        } else {
            state.confirm_forget = None;
            state.detail_device_fp = None;
            state.pending_clipboard_text = Some(text);
            state.active_picker = Some((Vec::new(), entries));
            None
        }
    })
    .flatten();
    if let Some(h) = no_devices_hwnd {
        unsafe { show_balloon(h, "CircleDrop Clipboard", "No paired devices yet. Pair securely first.", true) };
    }
    open_main_and_start_live_probe_global();
}

fn spawn_clipboard_send_worker(
    handle: TrayHandle,
    settings: Arc<SharedSettings>,
    target: SendTarget,
    device_id: String,
    text: String,
    cert_file: PathBuf,
    key_file: PathBuf,
    provider: Arc<CryptoProvider>,
) {
    thread::Builder::new()
        .name("dropit-clip-tx".into())
        .spawn(move || {
            match sender::send_clipboard_mtls(&target, &cert_file, &key_file, &text, provider) {
                Ok(()) => {
                    handle.post_device_reachability(target.fingerprint.clone(), true);
                    handle.show_balloon("CircleDrop", format!("Clipboard sent to {}.", target.alias), false);
                }
                Err(SendError::BlockedByReceiver) => {
                    settings.forget_paired_device(&device_id);
                    handle.show_balloon("CircleDrop", format!("{} removed this laptop. Pair again to send.", target.alias), true);
                }
                Err(SendError::Unreachable) => {
                    handle.post_device_reachability(target.fingerprint.clone(), false);
                    handle.show_balloon("CircleDrop", SendError::Unreachable.plain_message(), true);
                }
                Err(e) => {
                    handle.show_balloon("CircleDrop", e.plain_message(), true);
                }
            }
        })
        .ok();
}

/// Opens the dark CircleDrop device picker inside the native window (used by
/// both main window Send file and Explorer right-click Send with CircleDrop).
unsafe fn choose_target_and_send(_hwnd: HWND, files: Vec<PathBuf>) {
    let busy_model = with_tray_mut("choose_target_and_send", |state| {
        if state.active_send_cancel.is_some() {
            state.main_notice = Some("A send is already in progress. Cancel it first.".to_string());
            return Some(build_main_model(state));
        }
        let entries = build_picker_entries(state);
        state.confirm_forget = None;
        state.detail_device_fp = None;
        state.active_picker = Some((files, entries));
        None
    })
    .flatten();
    if let Some(model) = busy_model {
        ui_win::show_main_window(model);
        return;
    }
    open_main_and_start_live_probe_global();
}

fn picker_row_subtitle(is_online: bool, is_checking: bool, trust_label: &str) -> String {
    if is_online {
        format!("Online · {trust_label}")
    } else if is_checking {
        format!("Checking... · {trust_label}")
    } else {
        format!("Offline · {trust_label}")
    }
}

unsafe fn dispatch_picker_entry(hwnd: HWND, entry: &PickerEntry, files: Vec<PathBuf>) {
    let Some(settings) = with_tray_ref("dispatch_picker_entry", |state| Arc::clone(&state.settings)) else {
        return;
    };
    match entry {
        PickerEntry::Paired(dev, _) => {
            let Ok(ip) = dev.ip.parse::<IpAddr>() else {
                show_message_box(hwnd, "CircleDrop", "Saved IP address is invalid.", true);
                return;
            };
            let pin = if dev.trust_mode == TRUST_MUTUAL_TLS {
                String::new()
            } else {
                match settings.load_paired_pin(&dev.id) {
                    Some(p) => p,
                    None => {
                        let owner = ui_win::main_window_hwnd().unwrap_or(hwnd);
                        let Some(entered) = prompt_input_box(
                            owner,
                            "CircleDrop Enter PIN",
                            &format!("Enter 6-digit PIN for {}:", dev.alias),
                            "",
                            true,
                        ) else {
                            return;
                        };
                        if entered.len() != 6 || !entered.bytes().all(|b| b.is_ascii_digit()) {
                            show_message_box(owner, "CircleDrop", "PIN must be 6 digits.", true);
                            return;
                        }
                        let _ = settings.save_paired_device(&dev.ip, dev.port, &dev.alias, &dev.fingerprint, Some(&entered));
                        entered
                    }
                }
            };
            launch_send_thread(
                hwnd,
                SendTarget {
                    ip,
                    port: dev.port,
                    alias: dev.alias.clone(),
                    fingerprint: dev.fingerprint.clone(),
                },
                dev.id.clone(),
                pin,
                files,
            );
        }
        PickerEntry::Discovered(d) => {
            if d.supports_accept_pair {
                unsafe { pair_accept_and_start_send(hwnd, IpAddr::V4(d.ip), d.port, &d.alias, files) };
            } else {
                unsafe { pair_and_start_send(hwnd, IpAddr::V4(d.ip), d.port, &d.alias, files) };
            }
        }
    }
}

unsafe fn pair_accept_and_start_send(
    hwnd: HWND,
    ip: IpAddr,
    port: u16,
    _alias: &str,
    files: Vec<PathBuf>,
) {
    let Some((sender_alias, cert_file, key_file, provider, handle)) = with_tray_ref("pair_accept_prep", |state| {
        (
            state.settings.device_name(),
            state.cert_file.clone(),
            state.key_file.clone(),
            Arc::clone(&state.provider),
            TrayHandle {
                hwnd: hwnd as usize,
                queue: Arc::clone(&state.queue),
                pair_slot: Arc::clone(&state.pair_slot),
            },
        )
    }) else {
        return;
    };
    // Perform TLS probe + commit/reveal off the UI thread so the tray loop never stalls.
    thread::Builder::new()
        .name("dropit-pair-start".into())
        .spawn(move || {
            let fp = match sender::probe_peer_fingerprint(ip, port, Arc::clone(&provider)) {
                Ok(f) => f,
                Err(e) => {
                    handle.post_outgoing_pair_error(e);
                    return;
                }
            };
            match sender::pair_start_and_reveal(
                ip,
                port,
                &fp,
                &sender_alias,
                &cert_file,
                &key_file,
                provider,
            ) {
                Ok(pair) => handle.post_outgoing_pair_ready(pair, files),
                Err(e) => handle.post_outgoing_pair_error(e),
            }
        })
        .ok();
}

fn spawn_outgoing_confirm_and_send(
    pair: OutgoingPair,
    files: Vec<PathBuf>,
    cancel: Arc<AtomicBool>,
    settings: Arc<SharedSettings>,
    cert_file: PathBuf,
    key_file: PathBuf,
    provider: Arc<CryptoProvider>,
    handle: TrayHandle,
) {
    let listen_port = settings.bound_port;
    handle.set_status(format!("Waiting for {} to accept…", pair.receiver_alias));

    thread::Builder::new()
        .name("dropit-pair-send".into())
        .spawn(move || {
            let mut status = match sender::pair_confirm(&pair, true, &cert_file, &key_file, Arc::clone(&provider)) {
                Ok(s) => s,
                Err(e) => {
                    handle.set_status(format!("Listening (port {listen_port})"));
                    handle.show_balloon("CircleDrop Pair", e, true);
                    return;
                }
            };
            let deadline = std::time::Instant::now() + std::time::Duration::from_secs(62);
            while status == "pending" && std::time::Instant::now() < deadline && !cancel.load(Ordering::Acquire) {
                thread::sleep(std::time::Duration::from_millis(1000));
                match sender::pair_poll_status(&pair, &cert_file, &key_file, Arc::clone(&provider)) {
                    Ok(s) => status = s,
                    Err(e) => {
                        handle.set_status(format!("Listening (port {listen_port})"));
                        handle.show_balloon("CircleDrop Pair", e, true);
                        return;
                    }
                }
            }
            if cancel.load(Ordering::Acquire) {
                let _ = sender::pair_confirm(&pair, false, &cert_file, &key_file, Arc::clone(&provider));
                handle.set_status(format!("Listening (port {listen_port})"));
                handle.show_balloon("CircleDrop", "Pairing cancelled.", false);
                return;
            }
            if status != "accepted" {
                handle.set_status(format!("Listening (port {listen_port})"));
                let msg = match status.as_str() {
                    "rejected" => format!("{} rejected the pairing request.", pair.receiver_alias),
                    "expired" => "Pairing request expired. Try again.".to_string(),
                    "cancelled" => "Pairing cancelled.".to_string(),
                    _ => "Pairing timed out. Try again.".to_string(),
                };
                handle.show_balloon("CircleDrop Pair", msg, true);
                return;
            }
            let saved = match settings.save_paired_device_with_mode(
                &pair.ip.to_string(),
                pair.port,
                &pair.receiver_alias,
                &pair.receiver_fingerprint,
                None,
                TRUST_MUTUAL_TLS,
            ) {
                Ok(d) => d,
                Err(e) => {
                    handle.set_status(format!("Listening (port {listen_port})"));
                    handle.show_balloon("CircleDrop Pair", e, true);
                    return;
                }
            };
            run_send_worker(
                handle,
                settings,
                SendTarget {
                    ip: pair.ip,
                    port: pair.port,
                    alias: saved.alias.clone(),
                    fingerprint: saved.fingerprint,
                },
                saved.id,
                String::new(),
                cert_file,
                key_file,
                files,
                provider,
                cancel,
            );
        })
        .ok();
}

unsafe fn pair_and_start_send(
    hwnd: HWND,
    ip: IpAddr,
    port: u16,
    alias: &str,
    files: Vec<PathBuf>,
) {
    let Some((settings, provider)) = with_tray_ref("pair_and_start_send", |state| {
        (Arc::clone(&state.settings), Arc::clone(&state.provider))
    }) else {
        return;
    };
    let fp = match sender::probe_peer_fingerprint(ip, port, provider) {
        Ok(f) => f,
        Err(e) => {
            show_message_box(hwnd, "CircleDrop Pair", &e, true);
            return;
        }
    };
    let first8 = &fp[..8.min(fp.len())];
    let confirm_text = format!(
        "Compare the first 8 characters with {alias}:\n\n    {first8}\n\nDo they match?"
    );
    let title_w = wide("CircleDrop Verify Fingerprint");
    let body_w = wide(&confirm_text);
    let ans = unsafe {
        SetForegroundWindow(hwnd);
        MessageBoxW(hwnd, body_w.as_ptr(), title_w.as_ptr(), MB_YESNO | MB_ICONWARNING)
    };
    if ans != IDYES {
        return;
    }

    let Some(pin) = prompt_input_box(
        hwnd,
        "CircleDrop Enter PIN",
        &format!("Enter the 6-digit PIN shown on {alias}:"),
        "",
        true,
    ) else {
        return;
    };
    if pin.len() != 6 || !pin.bytes().all(|b| b.is_ascii_digit()) {
        show_message_box(hwnd, "CircleDrop", "PIN must be 6 digits.", true);
        return;
    }

    let saved = match settings
        .save_paired_device(&ip.to_string(), port, alias, &fp, Some(&pin))
    {
        Ok(d) => d,
        Err(e) => {
            show_message_box(hwnd, "CircleDrop", &e, true);
            return;
        }
    };

    launch_send_thread(
        hwnd,
        SendTarget {
            ip,
            port,
            alias: saved.alias.clone(),
            fingerprint: saved.fingerprint,
        },
        saved.id,
        pin,
        files,
    );
}

fn launch_send_thread(
    hwnd: HWND,
    target: SendTarget,
    device_id: String,
    pin: String,
    files: Vec<PathBuf>,
) {
    let cancel = Arc::new(AtomicBool::new(false));
    let target_fp = device_id.to_ascii_uppercase();
    let Some((settings, cert_file, key_file, provider, handle)) = with_tray_mut("launch_send_thread", |state| {
        state.active_send_cancel = Some(Arc::clone(&cancel));
        state.active_send_fp = Some(target_fp.clone());
        state.online_misses.insert(target_fp.clone(), 0);
        state.live_online.insert(target_fp, true);
        (
            Arc::clone(&state.settings),
            state.cert_file.clone(),
            state.key_file.clone(),
            Arc::clone(&state.provider),
            TrayHandle {
                hwnd: hwnd as usize,
                queue: Arc::clone(&state.queue),
                pair_slot: Arc::clone(&state.pair_slot),
            },
        )
    }) else {
        return;
    };
    thread::Builder::new()
        .name("dropit-send".into())
        .spawn(move || {
            run_send_worker(handle, settings, target, device_id, pin, cert_file, key_file, files, provider, cancel);
        })
        .ok();
}

const PROGRESS_MIN_INTERVAL: Duration = Duration::from_millis(300);

/// Small fixed-size progress state used on the send thread to throttle UI updates
/// to ~3.3 Hz, smooth speed, and keep percentage monotonic within a transfer.
struct SendProgressTracker {
    target_alias: String,
    files_done: usize,
    files_total: usize,
    bytes_sent: u64,
    bytes_total: u64,
    max_percent: u8,
    smoothed_bps: f64,
    current_file: String,
    last_emit: Option<Instant>,
}

impl SendProgressTracker {
    fn new(target_alias: String) -> Self {
        Self {
            target_alias,
            files_done: 0,
            files_total: 0,
            bytes_sent: 0,
            bytes_total: 0,
            max_percent: 0,
            smoothed_bps: 0.0,
            current_file: String::new(),
            last_emit: None,
        }
    }

    /// Updates state and returns `true` when the UI should receive a coalesced snapshot.
    fn update(&mut self, p: &SendProgress, now: Instant) -> bool {
        let prev_done = self.files_done;
        self.files_done = p.files_done;
        self.files_total = p.files_total;
        self.bytes_sent = p.bytes_sent.min(p.bytes_total.max(p.bytes_sent));
        self.bytes_total = p.bytes_total;
        self.current_file = p.current_file.clone();

        let raw_pct = if let Some(pct) = p.bytes_sent.saturating_mul(100).checked_div(p.bytes_total) {
            pct.min(100) as u8
        } else if p.files_total > 0 && p.files_done >= p.files_total {
            100
        } else {
            0
        };
        if raw_pct > self.max_percent {
            self.max_percent = raw_pct;
        }

        if p.bytes_per_sec.is_finite() && p.bytes_per_sec > 0.0 {
            if self.smoothed_bps <= 0.0 {
                self.smoothed_bps = p.bytes_per_sec;
            } else {
                self.smoothed_bps = self.smoothed_bps * 0.65 + p.bytes_per_sec * 0.35;
            }
        }

        let is_first = self.last_emit.is_none();
        let file_advanced = p.files_done > prev_done;
        let is_complete = (p.bytes_total > 0 && p.bytes_sent >= p.bytes_total)
            || (p.files_total > 0 && p.files_done >= p.files_total);
        let interval_elapsed = self
            .last_emit
            .map(|t| now.saturating_duration_since(t) >= PROGRESS_MIN_INTERVAL)
            .unwrap_or(true);

        if is_first || file_advanced || is_complete || interval_elapsed {
            self.last_emit = Some(now);
            true
        } else {
            false
        }
    }

    fn to_view(&self) -> SendProgressView {
        let name = truncate_chars(&self.current_file, 34);
        let file_label = if self.files_total > 1 {
            let current_num = (self.files_done + 1).min(self.files_total);
            if name.is_empty() {
                format!("{current_num} of {}", self.files_total)
            } else {
                format!("{current_num} of {} · {name}", self.files_total)
            }
        } else if !name.is_empty() {
            name
        } else {
            "Preparing...".to_string()
        };
        let transferred_label = if self.bytes_total > 0 {
            format!("{} / {}", format_bytes(self.bytes_sent), format_bytes(self.bytes_total))
        } else {
            format_bytes(self.bytes_sent)
        };
        SendProgressView {
            target_alias: self.target_alias.clone(),
            file_label,
            percent: self.max_percent,
            transferred_label,
            speed_label: format_speed(self.smoothed_bps),
        }
    }
}

fn truncate_chars(s: &str, max_chars: usize) -> String {
    if s.chars().count() > max_chars {
        let head: String = s.chars().take(max_chars.saturating_sub(1)).collect();
        format!("{head}…")
    } else {
        s.to_string()
    }
}

fn format_speed(bytes_per_sec: f64) -> String {
    if !bytes_per_sec.is_finite() || bytes_per_sec <= 0.0 {
        return String::new();
    }
    const MB: f64 = 1024.0 * 1024.0;
    const KB: f64 = 1024.0;
    if bytes_per_sec >= MB {
        format!("{:.1} MB/s", bytes_per_sec / MB)
    } else if bytes_per_sec >= KB {
        format!("{:.0} KB/s", bytes_per_sec / KB)
    } else {
        format!("{:.0} B/s", bytes_per_sec)
    }
}

#[allow(clippy::too_many_arguments)]
fn run_send_worker(
    handle: TrayHandle,
    settings: Arc<SharedSettings>,
    target: SendTarget,
    device_id: String,
    pin: String,
    cert_file: PathBuf,
    key_file: PathBuf,
    files: Vec<PathBuf>,
    provider: Arc<CryptoProvider>,
    cancel: Arc<AtomicBool>,
) {
    let sender_alias = settings.device_name();
    let listen_port = settings.bound_port;

    handle.set_status(format!("Sending to {}…", target.alias));
    handle.set_keep_awake(true);

    let progress_handle = handle.clone();
    let mut tracker = SendProgressTracker::new(target.alias.clone());
    let res = sender::send_files_streaming_mtls(
        &target,
        &sender_alias,
        listen_port,
        &pin,
        Some((&cert_file, &key_file)),
        &files,
        provider,
        cancel,
        |p| {
            if tracker.update(&p, Instant::now()) {
                progress_handle.set_send_progress(tracker.to_view());
            }
        },
    );

    handle.set_keep_awake(false);
    handle.set_status(format!("Listening (port {listen_port})"));

    match res {
        Ok(outcome) => {
            handle.post_device_reachability(target.fingerprint.clone(), true);
            let (balloon, notice) = format_send_outcome_feedback(&outcome, &target.alias);
            if let Some(msg) = notice {
                handle.set_notice(msg);
            }
            handle.show_balloon("CircleDrop Sent", balloon, outcome.skipped_count > 0);
        }
        Err(SendError::Cancelled) => {
            handle.show_balloon("CircleDrop", "Send cancelled.", false);
        }
        Err(SendError::BlockedByReceiver) => {
            settings.forget_paired_device(&device_id);
            handle.show_balloon(
                "CircleDrop Removed",
                format!("{} removed this laptop. Pair again to send.", target.alias),
                true,
            );
        }
        Err(SendError::InvalidPin) => {
            settings.clear_paired_pin(&device_id);
            handle.show_balloon("CircleDrop PIN required", SendError::InvalidPin.plain_message(), true);
        }
        Err(SendError::Unreachable) => {
            handle.post_device_reachability(target.fingerprint.clone(), false);
            handle.show_balloon("CircleDrop", SendError::Unreachable.plain_message(), true);
        }
        Err(e) => {
            let msg = e.plain_message();
            handle.set_notice(msg.clone());
            handle.show_balloon("CircleDrop", msg, true);
        }
    }
}

/// Formats completion feedback. Zero-skipped batches keep the exact existing wording
/// and emit no extra in-window notice; skipped batches surface the count in both
/// the notification and the tray window notice banner.
fn format_send_outcome_feedback(outcome: &SendOutcome, target_alias: &str) -> (String, Option<String>) {
    if outcome.skipped_count == 0 {
        (
            format!(
                "Sent {} file(s) ({}) to {}.",
                outcome.files_sent,
                format_bytes(outcome.bytes_sent),
                target_alias
            ),
            None,
        )
    } else {
        let sent_word = if outcome.files_sent == 1 { "file" } else { "files" };
        let skip_word = if outcome.skipped_count == 1 { "file" } else { "files" };
        let msg = format!(
            "Sent {} {sent_word}. {} {skip_word} could not be sent.",
            outcome.files_sent, outcome.skipped_count
        );
        (msg.clone(), Some(msg))
    }
}

use std::cell::RefCell;
use std::rc::Rc;

struct InputDlgState {
    edit: HWND,
    done: bool,
    accepted: bool,
    value: String,
}

const GWLP_USERDATA_IDX: i32 = -21;
const ID_INPUT_EDIT: isize = 5001;
const ID_INPUT_OK: isize = 5002;
const ID_INPUT_CANCEL: isize = 5003;

#[link(name = "user32")]
unsafe extern "system" {
    fn GetWindowLongPtrW(hwnd: HWND, n_index: i32) -> isize;
    fn SetWindowLongPtrW(hwnd: HWND, n_index: i32, dw_new_long: isize) -> isize;
    fn IsWindow(hwnd: HWND) -> i32;
}

impl InputDlgState {
    fn accept_value(&mut self, text: String) {
        self.value = text;
        self.accepted = true;
        self.done = true;
    }

    fn cancel(&mut self) {
        self.accepted = false;
        self.done = true;
    }

    fn take_result(&self) -> Option<String> {
        if self.accepted && !self.value.trim().is_empty() {
            Some(self.value.trim().to_string())
        } else {
            None
        }
    }
}

/// Executes a closure against the per-window `InputDlgState` stored in `GWLP_USERDATA`,
/// using `try_borrow_mut` so re-entrant Win32 callbacks never panic or double-borrow.
unsafe fn with_input_dlg_mut(hwnd: HWND, f: impl FnOnce(&mut InputDlgState)) {
    unsafe {
        let raw = GetWindowLongPtrW(hwnd, GWLP_USERDATA_IDX) as *const RefCell<InputDlgState>;
        if raw.is_null() {
            return;
        }
        if let Ok(mut st) = (*raw).try_borrow_mut() {
            f(&mut st);
        }
    }
}

fn prompt_input_box(parent: HWND, title: &str, prompt: &str, prefill: &str, is_password: bool) -> Option<String> {
    unsafe {
        let hinst = GetModuleHandleW(ptr::null());
        let cls = wide("DropIT_InputDialogClass");
        let title_w = wide(title);

        let dlg = CreateWindowExW(
            0,
            cls.as_ptr(),
            title_w.as_ptr(),
            WS_OVERLAPPED | WS_CAPTION | WS_SYSMENU,
            400,
            300,
            360,
            175,
            parent,
            ptr::null_mut(),
            hinst,
            ptr::null(),
        );
        if dlg.is_null() {
            return None;
        }

        let static_cls = wide("STATIC");
        let prompt_w = wide(prompt);
        CreateWindowExW(0, static_cls.as_ptr(), prompt_w.as_ptr(), WS_CHILD | WS_VISIBLE, 16, 14, 315, 36, dlg, ptr::null_mut(), hinst, ptr::null());

        let edit_cls = wide("EDIT");
        let edit_style = WS_CHILD | WS_VISIBLE | WS_BORDER | WS_TABSTOP | if is_password { ES_PASSWORD as u32 } else { 0 };
        let edit_w = wide(prefill);
        let edit = CreateWindowExW(0, edit_cls.as_ptr(), edit_w.as_ptr(), edit_style, 16, 56, 310, 26, dlg, ID_INPUT_EDIT as _, hinst, ptr::null());

        let btn_cls = wide("BUTTON");
        CreateWindowExW(0, btn_cls.as_ptr(), wide("OK").as_ptr(), WS_CHILD | WS_VISIBLE | WS_TABSTOP, 146, 96, 86, 28, dlg, ID_INPUT_OK as _, hinst, ptr::null());
        CreateWindowExW(0, btn_cls.as_ptr(), wide("Cancel").as_ptr(), WS_CHILD | WS_VISIBLE | WS_TABSTOP, 240, 96, 86, 28, dlg, ID_INPUT_CANCEL as _, hinst, ptr::null());

        // Per-window ownership via GWLP_USERDATA; WM_NCDESTROY frees the window's Rc clone once.
        let state = Rc::new(RefCell::new(InputDlgState {
            edit,
            done: false,
            accepted: false,
            value: String::new(),
        }));
        let win_ref = Rc::into_raw(Rc::clone(&state));
        SetWindowLongPtrW(dlg, GWLP_USERDATA_IDX, win_ref as isize);

        windows_sys::Win32::UI::WindowsAndMessaging::ShowWindow(dlg, SW_SHOW);
        SetForegroundWindow(dlg);

        let mut msg: MSG = mem::zeroed();
        let mut quit_code: Option<i32> = None;
        while IsWindow(dlg) != 0 && !state.try_borrow().map(|s| s.done).unwrap_or(false) {
            let gm = GetMessageW(&mut msg, ptr::null_mut(), 0, 0);
            if let Some(code) = repost_quit_code(gm, msg.wParam) {
                quit_code = Some(code);
                break;
            }
            if gm < 0 {
                break;
            }
            TranslateMessage(&msg);
            DispatchMessageW(&msg);
        }

        if IsWindow(dlg) != 0 {
            DestroyWindow(dlg);
        }
        // Defensive cleanup in case WM_NCDESTROY was never dispatched.
        let leftover = SetWindowLongPtrW(dlg, GWLP_USERDATA_IDX, 0) as *const RefCell<InputDlgState>;
        if !leftover.is_null() {
            drop(Rc::from_raw(leftover));
        }

        if let Some(code) = quit_code {
            PostQuitMessage(code);
            return None;
        }

        state.try_borrow().ok().and_then(|s| s.take_result())
    }
}

unsafe extern "system" fn input_dlg_proc(
    hwnd: HWND,
    msg: u32,
    wparam: WPARAM,
    lparam: LPARAM,
) -> LRESULT {
    const WM_NCDESTROY_MSG: u32 = 0x0082;
    match msg {
        WM_COMMAND => {
            let id = (wparam & 0xFFFF) as isize;
            if id == ID_INPUT_OK {
                let edit_hwnd = unsafe {
                    let raw = GetWindowLongPtrW(hwnd, GWLP_USERDATA_IDX) as *const RefCell<InputDlgState>;
                    if raw.is_null() {
                        ptr::null_mut()
                    } else {
                        (*raw).try_borrow().map(|s| s.edit).unwrap_or(ptr::null_mut())
                    }
                };
                if !edit_hwnd.is_null() {
                    // Read edit text with NO borrow held (GetWindowTextW sends WM_GETTEXT).
                    let len = unsafe { GetWindowTextLengthW(edit_hwnd) };
                    let mut buf = vec![0u16; (len as usize) + 1];
                    let got = unsafe { GetWindowTextW(edit_hwnd, buf.as_mut_ptr(), buf.len() as i32) };
                    let text = String::from_utf16_lossy(&buf[..got as usize]);
                    unsafe { with_input_dlg_mut(hwnd, |st| st.accept_value(text)) };
                }
                return 0;
            } else if id == ID_INPUT_CANCEL {
                unsafe { with_input_dlg_mut(hwnd, |st| st.cancel()) };
                return 0;
            }
            0
        }
        WM_CLOSE => {
            unsafe { with_input_dlg_mut(hwnd, |st| st.cancel()) };
            0
        }
        WM_NCDESTROY_MSG => {
            let raw = unsafe {
                SetWindowLongPtrW(hwnd, GWLP_USERDATA_IDX, 0) as *const RefCell<InputDlgState>
            };
            if !raw.is_null() {
                unsafe { drop(Rc::from_raw(raw)) };
            }
            unsafe { DefWindowProcW(hwnd, msg, wparam, lparam) }
        }
        _ => unsafe { DefWindowProcW(hwnd, msg, wparam, lparam) },
    }
}

fn show_message_box(hwnd: HWND, title: &str, body: &str, is_error: bool) {
    let t = wide(title);
    let b = wide(body);
    let flags = MB_OK | if is_error { MB_ICONERROR } else { MB_ICONINFORMATION };
    unsafe {
        SetForegroundWindow(hwnd);
        MessageBoxW(hwnd, b.as_ptr(), t.as_ptr(), flags);
    }
}

fn open_path(path: &std::path::Path) {
    let verb = wide("open");
    let target = wide(&path.to_string_lossy());
    unsafe { ShellExecuteW(ptr::null_mut(), verb.as_ptr(), target.as_ptr(), ptr::null(), ptr::null(), SW_SHOWNORMAL) };
}

fn tooltip_text(alias: &str, status: &str) -> String {
    format!("CircleDrop - {alias} ({status})")
}

unsafe fn add_tray_icon(hwnd: HWND, hicon: HICON, tip: &str) {
    let mut nid: NOTIFYICONDATAW = unsafe { mem::zeroed() };
    nid.cbSize = mem::size_of::<NOTIFYICONDATAW>() as u32;
    nid.hWnd = hwnd;
    nid.uID = TRAY_ICON_ID;
    nid.uFlags = NIF_MESSAGE | NIF_ICON | NIF_TIP;
    nid.uCallbackMessage = WM_TRAY_CALLBACK;
    nid.hIcon = hicon;
    copy_wide_fixed(&mut nid.szTip, tip);
    unsafe { Shell_NotifyIconW(NIM_ADD, &nid) };
}

unsafe fn update_tooltip(hwnd: HWND, tip: &str) {
    let mut nid: NOTIFYICONDATAW = unsafe { mem::zeroed() };
    nid.cbSize = mem::size_of::<NOTIFYICONDATAW>() as u32;
    nid.hWnd = hwnd;
    nid.uID = TRAY_ICON_ID;
    nid.uFlags = NIF_TIP;
    copy_wide_fixed(&mut nid.szTip, tip);
    unsafe { Shell_NotifyIconW(NIM_MODIFY, &nid) };
}

unsafe fn show_balloon(hwnd: HWND, title: &str, message: &str, is_error: bool) {
    let mut nid: NOTIFYICONDATAW = unsafe { mem::zeroed() };
    nid.cbSize = mem::size_of::<NOTIFYICONDATAW>() as u32;
    nid.hWnd = hwnd;
    nid.uID = TRAY_ICON_ID;
    nid.uFlags = NIF_INFO;
    nid.dwInfoFlags = if is_error { NIIF_ERROR } else { NIIF_INFO };
    copy_wide_fixed(&mut nid.szInfoTitle, title);
    copy_wide_fixed(&mut nid.szInfo, message);
    unsafe { Shell_NotifyIconW(NIM_MODIFY, &nid) };
}

unsafe fn remove_tray_icon(hwnd: HWND) {
    let mut nid: NOTIFYICONDATAW = unsafe { mem::zeroed() };
    nid.cbSize = mem::size_of::<NOTIFYICONDATAW>() as u32;
    nid.hWnd = hwnd;
    nid.uID = TRAY_ICON_ID;
    unsafe { Shell_NotifyIconW(NIM_DELETE, &nid) };
}

unsafe fn create_drop_icon(is_error: bool) -> HICON {
    const SIZE: i32 = 32;
    let bmi = BITMAPINFO {
        bmiHeader: BITMAPINFOHEADER {
            biSize: mem::size_of::<BITMAPINFOHEADER>() as u32,
            biWidth: SIZE,
            biHeight: -SIZE,
            biPlanes: 1,
            biBitCount: 32,
            biCompression: BI_RGB,
            biSizeImage: 0,
            biXPelsPerMeter: 0,
            biYPelsPerMeter: 0,
            biClrUsed: 0,
            biClrImportant: 0,
        },
        bmiColors: [unsafe { mem::zeroed() }],
    };
    let mut bits: *mut std::ffi::c_void = ptr::null_mut();
    let hbm_color = unsafe { CreateDIBSection(ptr::null_mut(), &bmi, DIB_RGB_COLORS, &mut bits, ptr::null_mut(), 0) };
    if hbm_color.is_null() || bits.is_null() {
        return ptr::null_mut();
    }
    let rim: (u8, u8, u8) = if is_error { (0xE5, 0x53, 0x4B) } else { (0x30, 0x35, 0x3C) };
    let bg: (u8, u8, u8) = (0x0B, 0x0D, 0x0F);
    let fg: (u8, u8, u8) = (0xF4, 0xF5, 0xF5);
    let pixels = unsafe { std::slice::from_raw_parts_mut(bits as *mut u32, (SIZE * SIZE) as usize) };
    let seg_dist = |px: f32, py: f32, x1: f32, y1: f32, x2: f32, y2: f32| -> f32 {
        let (dx, dy) = (x2 - x1, y2 - y1);
        let l2 = dx * dx + dy * dy;
        let t = (((px - x1) * dx + (py - y1) * dy) / l2).clamp(0.0, 1.0);
        ((px - (x1 + t * dx)).powi(2) + (py - (y1 + t * dy)).powi(2)).sqrt()
    };
    let round_box_dist = |px: f32, py: f32, half: f32, r: f32| -> f32 {
        let qx = (px - 0.5).abs() - (half - r);
        let qy = (py - 0.5).abs() - (half - r);
        qx.max(0.0).hypot(qy.max(0.0)) + qx.max(qy).min(0.0) - r
    };
    // 4x4 supersampled single-ring CircleDrop rounded tile + downward drop arrow.
    for y in 0..SIZE {
        for x in 0..SIZE {
            let (mut ar, mut ag, mut ab, mut aa) = (0.0f32, 0.0f32, 0.0f32, 0.0f32);
            for sy in 0..4 {
                for sx in 0..4 {
                    let u = (x as f32 + (sx as f32 + 0.5) / 4.0) / SIZE as f32;
                    let v = (y as f32 + (sy as f32 + 0.5) / 4.0) / SIZE as f32;
                    let sd = round_box_dist(u, v, 0.465, 0.11);
                    if sd > 0.0 {
                        continue;
                    }
                    let mut c = bg;
                    if sd > -0.032 {
                        c = rim;
                    }
                    let dc = ((u - 0.5).powi(2) + (v - 0.5).powi(2)).sqrt();
                    let d_ring = (dc - 0.265).abs();
                    let d_shaft = seg_dist(u, v, 0.5, 0.365, 0.5, 0.605);
                    let d_l = seg_dist(u, v, 0.385, 0.515, 0.5, 0.625);
                    let d_r = seg_dist(u, v, 0.615, 0.515, 0.5, 0.625);
                    if d_ring.min(d_shaft).min(d_l).min(d_r) <= 0.036 {
                        c = fg;
                    }
                    ar += c.0 as f32;
                    ag += c.1 as f32;
                    ab += c.2 as f32;
                    aa += 1.0;
                }
            }
            if aa > 0.0 {
                let r = (ar / aa).round() as u32;
                let g = (ag / aa).round() as u32;
                let b = (ab / aa).round() as u32;
                let a = ((aa / 16.0) * 255.0).round() as u32;
                pixels[(y * SIZE + x) as usize] =
                    (a << 24) | (((r * a) / 255) << 16) | (((g * a) / 255) << 8) | ((b * a) / 255);
            } else {
                pixels[(y * SIZE + x) as usize] = 0;
            }
        }
    }
    let mask_bytes = vec![0u8; ((SIZE * SIZE) / 8) as usize];
    let hbm_mask = unsafe { CreateBitmap(SIZE, SIZE, 1, 1, mask_bytes.as_ptr() as *const _) };
    let icon_info = ICONINFO { fIcon: 1, xHotspot: 0, yHotspot: 0, hbmMask: hbm_mask, hbmColor: hbm_color };
    let hicon = unsafe { CreateIconIndirect(&icon_info) };
    unsafe {
        if !hbm_mask.is_null() { DeleteObject(hbm_mask as _); }
        DeleteObject(hbm_color as _);
    }
    hicon
}

fn wide(s: &str) -> Vec<u16> {
    s.encode_utf16().chain(std::iter::once(0)).collect()
}

fn copy_wide_fixed(dst: &mut [u16], s: &str) {
    let max = dst.len().saturating_sub(1);
    let mut i = 0;
    for u in s.encode_utf16() {
        if i >= max { break; }
        dst[i] = u;
        i += 1;
    }
    if i < dst.len() { dst[i] = 0; }
}

const ONLINE_FAILURE_THRESHOLD: u32 = 3;

/// Only explicit confirmation triggers PIN regeneration. Default/cancel does nothing.
fn apply_regen_pin_decision(
    confirmed: bool,
    regen: impl FnOnce() -> Result<(), String>,
) -> Option<Result<(), String>> {
    if confirmed {
        Some(regen())
    } else {
        None
    }
}

/// Hysteresis rule matching Android `OnlineStatusTracker`:
/// - Any positive signal or active transfer pins Online and resets misses to 0.
/// - Otherwise `ONLINE_FAILURE_THRESHOLD` (3) consecutive misses (~6 s at 2 s interval)
///   are required before marking Offline.
///
/// Returns `true` when the visible status changed.
fn apply_online_probe_result(
    live_online: &mut HashMap<String, bool>,
    misses: &mut HashMap<String, u32>,
    fp_upper: &str,
    ok: bool,
    active_transfer: bool,
) -> bool {
    if ok || active_transfer {
        misses.insert(fp_upper.to_string(), 0);
        return live_online.insert(fp_upper.to_string(), true) != Some(true);
    }
    let count = misses.entry(fp_upper.to_string()).or_insert(0);
    *count = count.saturating_add(1);
    if *count >= ONLINE_FAILURE_THRESHOLD {
        return live_online.insert(fp_upper.to_string(), false) != Some(false);
    }
    false
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn online_hysteresis_requires_three_misses_and_pins_active_transfer() {
        let mut live = HashMap::new();
        let mut misses = HashMap::new();
        let fp = "AA".repeat(32);

        // Initial unseen -> not online until evidence or 3 misses.
        assert!(!apply_online_probe_result(&mut live, &mut misses, &fp, false, false));
        assert_eq!(live.get(&fp), None);
        assert!(!apply_online_probe_result(&mut live, &mut misses, &fp, false, false));
        assert_eq!(live.get(&fp), None);
        assert!(apply_online_probe_result(&mut live, &mut misses, &fp, false, false));
        assert_eq!(live.get(&fp), Some(&false));

        // Positive probe marks Online immediately and resets misses.
        assert!(apply_online_probe_result(&mut live, &mut misses, &fp, true, false));
        assert_eq!(live.get(&fp), Some(&true));

        // One or two missed probes keep Online (no blink).
        assert!(!apply_online_probe_result(&mut live, &mut misses, &fp, false, false));
        assert!(!apply_online_probe_result(&mut live, &mut misses, &fp, false, false));
        assert_eq!(live.get(&fp), Some(&true));

        // Success resets counter.
        assert!(!apply_online_probe_result(&mut live, &mut misses, &fp, true, false));
        assert!(!apply_online_probe_result(&mut live, &mut misses, &fp, false, false));
        assert!(!apply_online_probe_result(&mut live, &mut misses, &fp, false, false));
        assert_eq!(live.get(&fp), Some(&true));

        // Active transfer pins Online through repeated misses.
        for _ in 0..5 {
            assert!(!apply_online_probe_result(&mut live, &mut misses, &fp, false, true));
            assert_eq!(live.get(&fp), Some(&true));
        }

        // After transfer ends, 3 consecutive misses mark Offline cleanly.
        assert!(!apply_online_probe_result(&mut live, &mut misses, &fp, false, false));
        assert!(!apply_online_probe_result(&mut live, &mut misses, &fp, false, false));
        assert!(apply_online_probe_result(&mut live, &mut misses, &fp, false, false));
        assert_eq!(live.get(&fp), Some(&false));
    }

    #[test]
    fn picker_subtitle_reflects_live_online_and_checking_states() {
        assert_eq!(picker_row_subtitle(true, false, "Paired securely"), "Online · Paired securely");
        assert_eq!(picker_row_subtitle(false, true, "Paired securely"), "Checking... · Paired securely");
        assert_eq!(picker_row_subtitle(false, false, "Paired securely"), "Offline · Paired securely");
    }

    #[test]
    fn pairing_request_posts_without_tray_menu_interaction() {
        let pair_slot = Arc::new(Mutex::new(PairUiSlot::default()));
        let handle = TrayHandle {
            hwnd: 0,
            queue: Arc::new(Mutex::new(Vec::new())),
            pair_slot: Arc::clone(&pair_slot),
        };
        let req = PendingPairRequest {
            pair_id: "PAIR-1".into(),
            sender_fingerprint: "AA".repeat(32),
            sender_alias: "Phone".into(),
            compare_code: "123456".into(),
            expires_in_sec: 60,
        };
        handle.post_pair_request(Some(req.clone()));

        let (_, got) = pair_slot.lock().unwrap().take_if_dirty().expect("must wake UI slot immediately");
        assert_eq!(got, Some(req));
    }

    #[test]
    fn input_dialog_state_handles_accept_cancel_and_reentrant_borrow() {
        let state = Rc::new(RefCell::new(InputDlgState {
            edit: ptr::null_mut(),
            done: false,
            accepted: false,
            value: String::new(),
        }));

        // Overlapping RefCell borrow must fail cleanly via try_borrow_mut without panicking.
        {
            let _active = state.try_borrow_mut().unwrap();
            assert!(state.try_borrow_mut().is_err());
        }

        // Accept trims whitespace and marks done.
        state.try_borrow_mut().unwrap().accept_value("  192.168.1.5  ".into());
        assert_eq!(state.try_borrow().unwrap().take_result(), Some("192.168.1.5".into()));
        assert!(state.try_borrow().unwrap().done);

        // Cancel clears accepted result.
        state.try_borrow_mut().unwrap().cancel();
        assert_eq!(state.try_borrow().unwrap().take_result(), None);

        // Blank accept returns None.
        state.try_borrow_mut().unwrap().accept_value("   ".into());
        assert_eq!(state.try_borrow().unwrap().take_result(), None);

        // Dropping Rc frees state exactly once (no overwrite leak between two dialogs).
        let second = Rc::new(RefCell::new(InputDlgState {
            edit: ptr::null_mut(),
            done: false,
            accepted: false,
            value: String::new(),
        }));
        second.try_borrow_mut().unwrap().accept_value("second".into());
        assert_eq!(second.try_borrow().unwrap().take_result(), Some("second".into()));
        assert_eq!(state.try_borrow().unwrap().take_result(), None);
    }

    #[test]
    fn tray_refcell_try_borrow_and_busy_check_never_panic() {
        let cell: RefCell<Option<u32>> = RefCell::new(Some(42));
        {
            let _g = cell.try_borrow_mut().unwrap();
            assert!(cell.try_borrow_mut().is_err());
            assert!(cell.try_borrow().is_err());
        }
        assert_eq!(cell.try_borrow_mut().unwrap().take(), Some(42));
        assert!(cell.try_borrow().unwrap().is_none());
    }

    #[test]
    fn send_progress_tracker_coalesces_and_keeps_percent_monotonic() {
        let t0 = Instant::now();
        let mut tr = SendProgressTracker::new("Phone".into());
        let p0 = SendProgress {
            files_done: 0,
            files_total: 1,
            bytes_sent: 0,
            bytes_total: 1000,
            bytes_per_sec: 0.0,
            current_file: "video.mp4".into(),
        };
        assert!(tr.update(&p0, t0), "first update must emit");
        assert_eq!(tr.to_view().percent, 0);
        assert_eq!(tr.to_view().speed_label, "");

        let p1 = SendProgress { bytes_sent: 300, bytes_per_sec: 2_000_000.0, ..p0.clone() };
        assert!(!tr.update(&p1, t0 + Duration::from_millis(100)), "must coalesce within 300ms");

        // Monotonic percent even if a regression value were passed.
        let p2 = SendProgress { bytes_sent: 200, bytes_per_sec: 3_000_000.0, ..p0.clone() };
        assert!(tr.update(&p2, t0 + Duration::from_millis(320)));
        assert_eq!(tr.to_view().percent, 30);

        let p_done = SendProgress { files_done: 1, bytes_sent: 1000, bytes_per_sec: 4_000_000.0, ..p0 };
        assert!(tr.update(&p_done, t0 + Duration::from_millis(350)), "completion must emit immediately");
        assert_eq!(tr.to_view().percent, 100);
    }

    #[test]
    fn send_progress_tracker_formats_multi_file_and_speed_honestly() {
        let t0 = Instant::now();
        let mut tr = SendProgressTracker::new("TCL TV".into());
        let p = SendProgress {
            files_done: 2,
            files_total: 5,
            bytes_sent: 5 * 1024 * 1024,
            bytes_total: 20 * 1024 * 1024,
            bytes_per_sec: 4.0 * 1024.0 * 1024.0,
            current_file: "clip.mp4".into(),
        };
        assert!(tr.update(&p, t0));
        let v = tr.to_view();
        assert_eq!(v.target_alias, "TCL TV");
        assert_eq!(v.file_label, "3 of 5 · clip.mp4");
        assert_eq!(v.percent, 25);
        assert_eq!(v.speed_label, "4.0 MB/s");
        assert_eq!(format_speed(0.0), "");
        assert_eq!(format_speed(f64::NAN), "");
        assert_eq!(format_speed(512.0 * 1024.0), "512 KB/s");

        // File advance emits immediately even inside 300ms.
        let p_next = SendProgress { files_done: 3, current_file: "next.jpg".into(), ..p };
        assert!(tr.update(&p_next, t0 + Duration::from_millis(50)));
        assert_eq!(tr.to_view().file_label, "4 of 5 · next.jpg");
    }

    #[test]
    fn send_progress_queue_coalesces_duplicate_frames() {
        let mut q: Vec<TrayMessage> = Vec::new();
        push_coalesced_progress(
            &mut q,
            SendProgressView {
                target_alias: "Phone".into(),
                file_label: "a.bin".into(),
                percent: 10,
                transferred_label: "1 MB / 10 MB".into(),
                speed_label: "1.0 MB/s".into(),
            },
        );
        push_coalesced_progress(
            &mut q,
            SendProgressView {
                target_alias: "Phone".into(),
                file_label: "a.bin".into(),
                percent: 50,
                transferred_label: "5 MB / 10 MB".into(),
                speed_label: "4.0 MB/s".into(),
            },
        );
        assert_eq!(q.len(), 1);
        match &q[0] {
            TrayMessage::SendProgress(v) => assert_eq!(v.percent, 50),
            _ => panic!("expected SendProgress"),
        }
    }

    #[test]
    fn regen_pin_decision_requires_explicit_confirm() {
        let mut calls = 0usize;
        let cancelled = apply_regen_pin_decision(false, || {
            calls += 1;
            Ok(())
        });
        assert!(cancelled.is_none());
        assert_eq!(calls, 0);

        let confirmed = apply_regen_pin_decision(true, || {
            calls += 1;
            Ok(())
        });
        assert!(matches!(confirmed, Some(Ok(()))));
        assert_eq!(calls, 1);
    }

    #[test]
    fn send_outcome_zero_skipped_matches_existing_message() {
        let out = SendOutcome {
            files_sent: 3,
            bytes_sent: 2048,
            skipped_count: 0,
        };
        let (balloon, notice) = format_send_outcome_feedback(&out, "Phone");
        assert_eq!(balloon, format!("Sent 3 file(s) ({}) to Phone.", format_bytes(2048)));
        assert!(notice.is_none());
    }

    #[test]
    fn send_outcome_with_skipped_files_surfaces_count() {
        let one = SendOutcome {
            files_sent: 12,
            bytes_sent: 4096,
            skipped_count: 1,
        };
        let (balloon, notice) = format_send_outcome_feedback(&one, "Phone");
        assert_eq!(balloon, "Sent 12 files. 1 file could not be sent.");
        assert_eq!(notice.as_deref(), Some("Sent 12 files. 1 file could not be sent."));

        let many = SendOutcome {
            files_sent: 1,
            bytes_sent: 100,
            skipped_count: 2,
        };
        let (balloon2, notice2) = format_send_outcome_feedback(&many, "TV");
        assert_eq!(balloon2, "Sent 1 file. 2 files could not be sent.");
        assert_eq!(notice2.as_deref(), Some("Sent 1 file. 2 files could not be sent."));
    }

    #[test]
    fn cleanup_once_runs_exactly_once() {
        let mut c = CleanupOnce::default();
        assert!(c.begin());
        assert!(!c.begin());
        assert!(!c.begin());
    }

    #[test]
    fn modal_quit_decision_reposts_wm_quit_only() {
        assert_eq!(repost_quit_code(0, 7), Some(7));
        assert_eq!(repost_quit_code(1, 7), None);
        assert_eq!(repost_quit_code(-1, 7), None);
    }
}
