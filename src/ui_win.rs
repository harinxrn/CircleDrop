//! Native CircleDrop tray UI rendered with Direct2D + DirectWrite (zero new deps).
//! Per-Monitor DPI Awareness V2, lazy resource creation, full destroy + working-set trim on close,
//! OLE `IDropTarget` Explorer drag-and-drop with hover highlight & direct-to-device drop.

use std::mem;
use std::path::PathBuf;
use std::ptr;

use windows_sys::Win32::Foundation::{HWND, LPARAM, LRESULT, POINT, RECT, WPARAM};
use windows_sys::Win32::Graphics::Gdi::{
    BeginPaint, EndPaint, InvalidateRect, PAINTSTRUCT, ScreenToClient,
};
use windows_sys::Win32::System::LibraryLoader::GetModuleHandleW;
use windows_sys::Win32::UI::WindowsAndMessaging::{
    BringWindowToTop, CreateWindowExW, DefWindowProcW, DestroyIcon, DestroyWindow, GetClientRect,
    GetSystemMetrics, HICON, HWND_TOPMOST, ICON_BIG, ICON_SMALL, IMAGE_ICON, KillTimer,
    LR_DEFAULTCOLOR, LoadImageW, RegisterClassW, SM_CXICON, SM_CXSMICON, SM_CYICON, SM_CYSMICON,
    SM_CXSCREEN, SM_CYSCREEN, SW_SHOWNORMAL, SWP_NOMOVE, SWP_NOSIZE, SWP_SHOWWINDOW, SendMessageW,
    SetForegroundWindow, SetTimer, SetWindowPos, ShowWindow, WM_CLOSE, WM_DESTROY, WM_ERASEBKGND,
    WM_KEYDOWN, WM_LBUTTONDOWN, WM_LBUTTONUP, WM_MOUSEMOVE, WM_NCHITTEST, WM_PAINT, WM_SETICON,
    WM_SIZE, WM_TIMER, WNDCLASSW, WS_BORDER, WS_EX_TOPMOST, WS_POPUP,
};

use crate::d2d::{
    self, D2DERR_RECREATE_TARGET, D2dColorF, D2dEllipse, D2dFactory, D2dRectF, D2dRoundedRect,
    DWRITE_FONT_WEIGHT_MEDIUM, DWRITE_FONT_WEIGHT_REGULAR, DWRITE_FONT_WEIGHT_SEMI_BOLD,
    DWRITE_PARAGRAPH_ALIGNMENT_CENTER, DWRITE_PARAGRAPH_ALIGNMENT_NEAR,
    DWRITE_TEXT_ALIGNMENT_CENTER, DWRITE_TEXT_ALIGNMENT_LEADING, DWRITE_TEXT_ALIGNMENT_TRAILING,
    DWriteFactory, DeviceIconKind, HwndRenderTarget, SolidBrush, StrokeStyle, TextFormat,
};
use crate::drag_drop::{self, DropCallbacks, DropOutcome};

const WM_DPICHANGED: u32 = 0x02E0;
const VK_TAB: usize = 0x09;
const VK_RETURN: usize = 0x0D;
const VK_ESCAPE: usize = 0x1B;
const VK_SPACE: usize = 0x20;
const VK_UP: usize = 0x26;
const VK_DOWN: usize = 0x28;
const HTCAPTION: LRESULT = 2;
const HTCLIENT: LRESULT = 1;

// Exact DESIGN.md colour tokens.
const C_CANVAS: D2dColorF = D2dColorF::hex(0x08090A, 1.0);
const C_SURFACE_1: D2dColorF = D2dColorF::hex(0x101112, 1.0);
const C_SURFACE_2: D2dColorF = D2dColorF::hex(0x16181A, 1.0);
const C_SURFACE_3: D2dColorF = D2dColorF::hex(0x1E2023, 1.0);
const C_BORDER: D2dColorF = D2dColorF::hex(0x23262B, 1.0);
const C_BORDER_STRONG: D2dColorF = D2dColorF::hex(0x34383F, 1.0);
const C_TEXT_PRIMARY: D2dColorF = D2dColorF::hex(0xF4F5F5, 1.0);
const C_TEXT_SECONDARY: D2dColorF = D2dColorF::hex(0x9BA1A6, 1.0);
const C_TEXT_TERTIARY: D2dColorF = D2dColorF::hex(0x80868D, 1.0);
const C_ONLINE: D2dColorF = D2dColorF::hex(0x3ECF8E, 1.0);
const C_ONLINE_SUBTLE: D2dColorF = D2dColorF::hex(0x12261D, 1.0);
const C_ONLINE_TRACK: D2dColorF = D2dColorF::hex(0x183A2C, 1.0);
const C_ONLINE_BORDER_MUTED: D2dColorF = D2dColorF::hex(0x2D7A56, 1.0);
const C_OFFLINE_DOT: D2dColorF = D2dColorF::hex(0x5C6068, 1.0);
const C_WARNING: D2dColorF = D2dColorF::hex(0xE8B34B, 1.0);
const C_WARNING_SUBTLE: D2dColorF = D2dColorF::hex(0x261F12, 1.0);
const C_DESTRUCTIVE: D2dColorF = D2dColorF::hex(0xE5534B, 1.0);
const C_PRIMARY_HOVER: D2dColorF = D2dColorF::hex(0xE4E6E8, 1.0);
const C_PRIMARY_PRESS: D2dColorF = D2dColorF::hex(0xCECFD2, 1.0);

const TIMER_PAIR_TICK: usize = 9001;
const MAIN_W: f32 = 432.0;
const PAIR_W: f32 = 412.0;
const PAIR_H: f32 = 304.0;
const WIN_PAD: f32 = 20.0;
const CARD_PAD: f32 = 16.0;
const CARD_R: f32 = 12.0;
const BTN_R: f32 = 8.0;
const PRI_R: f32 = 12.0;
const CONTENT_TOP: f32 = 78.0;
const SEC_GAP_ABOVE: f32 = 24.0;
const SEC_LABEL_H: f32 = 14.0;
const SEC_GAP_BELOW: f32 = 8.0;
const DEV_ROW_H: f32 = 56.0;
const SET_ROW_H: f32 = 48.0;
const PROG_CARD_H: f32 = 86.0;

const CLS_MAIN: &str = "CircleDrop_D2D_Main";
const CLS_PAIR: &str = "CircleDrop_D2D_Pair";

unsafe extern "system" {
    fn GetCurrentProcess() -> *mut std::ffi::c_void;
    fn SetProcessWorkingSetSize(
        hprocess: *mut std::ffi::c_void,
        dwminimumworkingsetsize: usize,
        dwmaximumworkingsetsize: usize,
    ) -> i32;
}

/// Hints Windows to trim idle pages after closing UI windows or file pickers.
pub fn trim_working_set() {
    unsafe {
        let _ = SetProcessWorkingSetSize(GetCurrentProcess(), usize::MAX, usize::MAX);
    }
}

#[derive(Clone, Debug)]
pub struct DeviceRowModel {
    pub fingerprint: String,
    pub alias: String,
    pub is_trusted_mtls: bool,
    pub is_online: bool,
    pub is_checking: bool,
}

#[derive(Clone, Debug)]
pub struct PickerRowModel {
    pub index: usize,
    pub alias: String,
    pub subtitle: String,
    pub is_online: bool,
}

#[derive(Clone, Debug)]
pub struct DevicePickerView {
    pub title: String,
    pub rows: Vec<PickerRowModel>,
}

#[derive(Clone, Debug, PartialEq)]
pub struct SendProgressView {
    pub target_alias: String,
    pub file_label: String,
    pub percent: u8,
    pub transferred_label: String,
    pub speed_label: String,
}

#[derive(Clone, Debug)]
pub struct MainViewModel {
    pub alias: String,
    pub status: String,
    pub is_paused: bool,
    pub is_sending: bool,
    pub send_progress: Option<SendProgressView>,
    pub receive_folder: String,
    pub start_with_windows: bool,
    pub explorer_menu: bool,
    pub pin: String,
    pub pin_revealed: bool,
    pub own_fp8: String,
    pub devices: Vec<DeviceRowModel>,
    pub notice: Option<String>,
    pub detail_device: Option<DeviceRowModel>,
    pub confirm_forget: Option<(String, String)>,
    pub confirm_regen_pin: bool,
    pub device_picker: Option<DevicePickerView>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum MainAction {
    SendOrCancel,
    SendClipboard,
    OpenFolder,
    ChangeFolder,
    TogglePause,
    ToggleStartup,
    ToggleExplorer,
    EditDeviceName,
    TogglePin,
    RegeneratePin,
    CancelRegeneratePin,
    ConfirmRegeneratePin,
    OpenDeviceDetails(String),
    CloseDeviceDetails,
    RequestForget(String, String),
    CancelForget,
    ConfirmForget(String, String),
    DismissNotice,
    PickerSelect(usize),
    PickerPairByIp,
    PickerCancel,
    DropFiles(Vec<PathBuf>),
    DropOnDevice(String, Vec<PathBuf>),
    DropFolderRejected,
    WindowClosed,
}

#[derive(Clone, Debug)]
pub enum PairMode {
    Incoming {
        pair_id: String,
        sender_alias: String,
        sender_fp8: String,
        compare_code_fmt: String,
        remaining_sec: u64,
    },
    Outgoing {
        pair_id: String,
        receiver_alias: String,
        compare_code_fmt: String,
        remaining_sec: u64,
    },
}

#[derive(Clone, Debug)]
pub enum PairAction {
    IncomingAccept(String),
    IncomingReject(String),
    OutgoingMatch(String),
    OutgoingCancel(String),
}

#[derive(Clone)]
struct HitButton {
    rect: D2dRectF, // in DIPs
    id: ButtonId,
    label: String,
    style: BtnStyle,
    focusable: bool,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum BtnStyle {
    Primary,
    Secondary,
    QuietPill,
    QuietDestructive,
    DeviceRow { index: usize },
    PickerRow { index: usize },
    Toggle { on: bool },
    CloseX,
}

#[derive(Clone, Debug, PartialEq, Eq)]
enum ButtonId {
    Close,
    PrimarySend,
    SendClipboard,
    OpenFolder,
    ChangeFolder,
    TogglePause,
    ToggleStartup,
    ToggleExplorer,
    EditDeviceName,
    TogglePin,
    RegenPin,
    RegenPinCancel,
    RegenPinConfirm,
    DeviceDetails(String),
    DetailsBack,
    ForgetAsk(String, String),
    ForgetConfirm(String, String),
    ForgetCancel,
    DismissNotice,
    PickerRow(usize),
    PickerPairByIp,
    PickerCancel,
    PairPrimary,
    PairSecondary,
}

#[derive(Debug, Default)]
pub struct UiLifecycle {
    pub main_open: bool,
    pub pair_open: bool,
    pub resources_live: bool,
}

impl UiLifecycle {
    pub fn on_open_main(&mut self) {
        self.main_open = true;
        self.resources_live = true;
    }
    pub fn on_open_pair(&mut self) {
        self.pair_open = true;
        self.resources_live = true;
    }
    pub fn on_close_main(&mut self) -> bool {
        self.main_open = false;
        self.release_if_idle()
    }
    pub fn on_close_pair(&mut self) -> bool {
        self.pair_open = false;
        self.release_if_idle()
    }
    fn release_if_idle(&mut self) -> bool {
        if !self.main_open && !self.pair_open && self.resources_live {
            self.resources_live = false;
            true
        } else {
            false
        }
    }
}

/// Shared Direct2D + DirectWrite factories & text formats (created lazily, destroyed on close).
struct SharedD2d {
    d2d: D2dFactory,
    dashed: Option<StrokeStyle>,
    f_title: TextFormat,
    f_section: TextFormat,
    f_body: TextFormat,
    f_body_med: TextFormat,
    f_body_center: TextFormat,
    f_small: TextFormat,
    f_small_center: TextFormat,
    f_small_right: TextFormat,
    f_mono: TextFormat,
    f_code: TextFormat,
    f_wrap: TextFormat,
}

impl SharedD2d {
    fn create() -> Result<Self, String> {
        let d2d = D2dFactory::create()?;
        let dashed = d2d.create_dashed_stroke();
        let dw = DWriteFactory::create()?;
        let ui_font = dw.preferred_ui_font();
        Ok(Self {
            d2d,
            dashed,
            f_title: dw.create_format(ui_font, 19.0, DWRITE_FONT_WEIGHT_SEMI_BOLD, DWRITE_TEXT_ALIGNMENT_LEADING, DWRITE_PARAGRAPH_ALIGNMENT_CENTER, false)?,
            f_section: dw.create_format(ui_font, 10.5, DWRITE_FONT_WEIGHT_SEMI_BOLD, DWRITE_TEXT_ALIGNMENT_LEADING, DWRITE_PARAGRAPH_ALIGNMENT_CENTER, false)?,
            f_body: dw.create_format(ui_font, 13.5, DWRITE_FONT_WEIGHT_REGULAR, DWRITE_TEXT_ALIGNMENT_LEADING, DWRITE_PARAGRAPH_ALIGNMENT_CENTER, false)?,
            f_body_med: dw.create_format(ui_font, 13.5, DWRITE_FONT_WEIGHT_MEDIUM, DWRITE_TEXT_ALIGNMENT_LEADING, DWRITE_PARAGRAPH_ALIGNMENT_CENTER, false)?,
            f_body_center: dw.create_format(ui_font, 13.5, DWRITE_FONT_WEIGHT_SEMI_BOLD, DWRITE_TEXT_ALIGNMENT_CENTER, DWRITE_PARAGRAPH_ALIGNMENT_CENTER, false)?,
            f_small: dw.create_format(ui_font, 12.0, DWRITE_FONT_WEIGHT_REGULAR, DWRITE_TEXT_ALIGNMENT_LEADING, DWRITE_PARAGRAPH_ALIGNMENT_CENTER, false)?,
            f_small_center: dw.create_format(ui_font, 11.0, DWRITE_FONT_WEIGHT_REGULAR, DWRITE_TEXT_ALIGNMENT_CENTER, DWRITE_PARAGRAPH_ALIGNMENT_CENTER, false)?,
            f_small_right: dw.create_format(ui_font, 12.0, DWRITE_FONT_WEIGHT_REGULAR, DWRITE_TEXT_ALIGNMENT_TRAILING, DWRITE_PARAGRAPH_ALIGNMENT_CENTER, false)?,
            f_mono: dw.create_format("Consolas", 12.0, DWRITE_FONT_WEIGHT_REGULAR, DWRITE_TEXT_ALIGNMENT_LEADING, DWRITE_PARAGRAPH_ALIGNMENT_CENTER, false)?,
            f_code: dw.create_format("Consolas", 33.0, DWRITE_FONT_WEIGHT_SEMI_BOLD, DWRITE_TEXT_ALIGNMENT_CENTER, DWRITE_PARAGRAPH_ALIGNMENT_CENTER, false)?,
            f_wrap: dw.create_format(ui_font, 13.0, DWRITE_FONT_WEIGHT_REGULAR, DWRITE_TEXT_ALIGNMENT_LEADING, DWRITE_PARAGRAPH_ALIGNMENT_NEAR, true)?,
        })
    }
}

struct RtBrushes {
    canvas: SolidBrush,
    surface1: SolidBrush,
    surface2: SolidBrush,
    surface3: SolidBrush,
    border: SolidBrush,
    strong: SolidBrush,
    text_pri: SolidBrush,
    text_sec: SolidBrush,
    text_ter: SolidBrush,
    online: SolidBrush,
    online_subtle: SolidBrush,
    online_track: SolidBrush,
    online_border_muted: SolidBrush,
    offline_dot: SolidBrush,
    warning: SolidBrush,
    warning_subtle: SolidBrush,
    destructive: SolidBrush,
    pri_hover: SolidBrush,
    pri_press: SolidBrush,
}

impl RtBrushes {
    fn create(rt: &HwndRenderTarget) -> Result<Self, String> {
        Ok(Self {
            canvas: rt.create_brush(C_CANVAS)?,
            surface1: rt.create_brush(C_SURFACE_1)?,
            surface2: rt.create_brush(C_SURFACE_2)?,
            surface3: rt.create_brush(C_SURFACE_3)?,
            border: rt.create_brush(C_BORDER)?,
            strong: rt.create_brush(C_BORDER_STRONG)?,
            text_pri: rt.create_brush(C_TEXT_PRIMARY)?,
            text_sec: rt.create_brush(C_TEXT_SECONDARY)?,
            text_ter: rt.create_brush(C_TEXT_TERTIARY)?,
            online: rt.create_brush(C_ONLINE)?,
            online_subtle: rt.create_brush(C_ONLINE_SUBTLE)?,
            online_track: rt.create_brush(C_ONLINE_TRACK)?,
            online_border_muted: rt.create_brush(C_ONLINE_BORDER_MUTED)?,
            offline_dot: rt.create_brush(C_OFFLINE_DOT)?,
            warning: rt.create_brush(C_WARNING)?,
            warning_subtle: rt.create_brush(C_WARNING_SUBTLE)?,
            destructive: rt.create_brush(C_DESTRUCTIVE)?,
            pri_hover: rt.create_brush(C_PRIMARY_HOVER)?,
            pri_press: rt.create_brush(C_PRIMARY_PRESS)?,
        })
    }
}

struct WindowRt {
    rt: HwndRenderTarget,
    b: RtBrushes,
}

impl WindowRt {
    fn create(shared: &SharedD2d, hwnd: HWND) -> Result<Self, String> {
        let mut rc: RECT = unsafe { mem::zeroed() };
        unsafe { GetClientRect(hwnd, &mut rc) };
        let w = (rc.right - rc.left).max(1) as u32;
        let h = (rc.bottom - rc.top).max(1) as u32;
        let dpi = d2d::dpi_for_window(hwnd);
        let rt = shared.d2d.create_hwnd_target(hwnd, w, h, dpi)?;
        let b = RtBrushes::create(&rt)?;
        Ok(Self { rt, b })
    }
}

struct MainWinState {
    hwnd: HWND,
    dpi: u32,
    rt: Option<WindowRt>,
    recreate_retries: u8,
    model: Option<MainViewModel>,
    buttons: Vec<HitButton>,
    hovered: Option<usize>,
    pressed: Option<usize>,
    focused: usize,
    kb_focus: bool,
    win_h: f32,
    drag_active: bool,
    drag_device_fp: Option<String>,
    folder_rect: Option<D2dRectF>,
    hover_folder: bool,
}

struct PairWinState {
    hwnd: HWND,
    dpi: u32,
    rt: Option<WindowRt>,
    recreate_retries: u8,
    mode: Option<PairMode>,
    buttons: Vec<HitButton>,
    hovered: Option<usize>,
    pressed: Option<usize>,
    focused: usize,
    kb_focus: bool,
}

const MAX_D2D_RECREATE_RETRIES: u8 = 3;

/// Guards WM_DPICHANGED values against zero or corrupted DPI numbers.
fn is_valid_dpi(dpi: u32) -> bool {
    (48..=960).contains(&dpi)
}

/// Caps consecutive Direct2D target-recreate invalidations to prevent repaint loops.
fn should_retry_d2d_recreate(retries: &mut u8) -> bool {
    if *retries < MAX_D2D_RECREATE_RETRIES {
        *retries = retries.saturating_add(1);
        true
    } else {
        false
    }
}

use std::cell::{Cell, RefCell};
use std::rc::Rc;

struct UiCallbacks {
    on_main_action: Rc<dyn Fn(MainAction)>,
    on_pair_action: Rc<dyn Fn(PairAction)>,
}

struct UiState {
    callbacks: UiCallbacks,
    classes_registered: bool,
    lifecycle: UiLifecycle,
    shared: Option<SharedD2d>,
    main: Option<MainWinState>,
    pair: Option<PairWinState>,
    icon_big: HICON,
    icon_small: HICON,
}

thread_local! {
    static UI: RefCell<Option<UiState>> = const { RefCell::new(None) };
    static UI_BORROW_SKIPS: Cell<u64> = const { Cell::new(0) };
}

fn note_ui_borrow_busy(context: &str) {
    let n = UI_BORROW_SKIPS.with(|c| {
        let next = c.get().saturating_add(1);
        c.set(next);
        next
    });
    if n == 1 || n == 10 || n == 100 || n.is_multiple_of(1000) {
        crate::log::warn(&format!("UI state busy during {context} (count={n})"));
    }
}

fn with_ui_ref<R>(context: &str, f: impl FnOnce(&UiState) -> R) -> Option<R> {
    UI.with(|cell| match cell.try_borrow() {
        Ok(guard) => guard.as_ref().map(f),
        Err(_) => {
            note_ui_borrow_busy(context);
            None
        }
    })
}

fn with_ui_mut<R>(context: &str, f: impl FnOnce(&mut UiState) -> R) -> Option<R> {
    UI.with(|cell| match cell.try_borrow_mut() {
        Ok(mut guard) => guard.as_mut().map(f),
        Err(_) => {
            note_ui_borrow_busy(context);
            None
        }
    })
}

struct MainDropTarget;

impl DropCallbacks for MainDropTarget {
    fn on_drag_over(&mut self, client_x: i32, client_y: i32) {
        let invalidate_hwnd = with_ui_mut("drag_over", |st| {
            let m = st.main.as_mut()?;
            let scale = m.dpi as f32 / 96.0;
            let hit_fp = hit_test_device_row(&m.buttons, client_x as f32 / scale, client_y as f32 / scale);
            let changed = !m.drag_active || m.drag_device_fp != hit_fp;
            m.drag_active = true;
            m.drag_device_fp = hit_fp;
            if changed { Some(m.hwnd) } else { None }
        })
        .flatten();
        if let Some(hwnd) = invalidate_hwnd {
            unsafe { InvalidateRect(hwnd, ptr::null(), 0) };
        }
    }

    fn on_drag_leave(&mut self) {
        let invalidate_hwnd = with_ui_mut("drag_leave", |st| {
            let m = st.main.as_mut()?;
            if m.drag_active {
                m.drag_active = false;
                m.drag_device_fp = None;
                Some(m.hwnd)
            } else {
                None
            }
        })
        .flatten();
        if let Some(hwnd) = invalidate_hwnd {
            unsafe { InvalidateRect(hwnd, ptr::null(), 0) };
        }
    }

    fn on_drop(&mut self, client_x: i32, client_y: i32, outcome: DropOutcome) {
        let taken = with_ui_mut("drop", |st| {
            let (hwnd, target_fp) = if let Some(m) = st.main.as_mut() {
                let scale = m.dpi as f32 / 96.0;
                let fp = hit_test_device_row(&m.buttons, client_x as f32 / scale, client_y as f32 / scale);
                m.drag_active = false;
                m.drag_device_fp = None;
                (Some(m.hwnd), fp)
            } else {
                (None, None)
            };
            (hwnd, target_fp, Rc::clone(&st.callbacks.on_main_action))
        });
        let Some((hwnd, target_fp, on_main)) = taken else {
            return;
        };
        if let Some(h) = hwnd {
            unsafe { InvalidateRect(h, ptr::null(), 0) };
        }
        // Invoke user callback with NO UI borrow held.
        match outcome {
            DropOutcome::Files(files) => {
                if let Some(fp) = target_fp {
                    on_main(MainAction::DropOnDevice(fp, files));
                } else {
                    on_main(MainAction::DropFiles(files));
                }
            }
            DropOutcome::FoldersRejected => {
                on_main(MainAction::DropFolderRejected);
            }
            DropOutcome::Empty => {}
        }
    }
}

pub fn init(
    on_main_action: impl Fn(MainAction) + 'static,
    on_pair_action: impl Fn(PairAction) + 'static,
) -> Result<(), String> {
    let already_init = UI.with(|cell| cell.try_borrow().map(|g| g.is_some()).unwrap_or(true));
    if already_init {
        return Ok(());
    }
    unsafe {
        d2d::enable_per_monitor_dpi_v2();
        let _ = drag_drop::OleInitialize(ptr::null());
    }
    let state = UiState {
        callbacks: UiCallbacks {
            on_main_action: Rc::new(on_main_action),
            on_pair_action: Rc::new(on_pair_action),
        },
        classes_registered: false,
        lifecycle: UiLifecycle::default(),
        shared: None,
        main: None,
        pair: None,
        icon_big: ptr::null_mut(),
        icon_small: ptr::null_mut(),
    };
    UI.with(|cell| {
        if let Ok(mut g) = cell.try_borrow_mut() {
            *g = Some(state);
        }
    });
    Ok(())
}

pub fn shutdown() {
    let taken = UI.with(|cell| cell.try_borrow_mut().ok().and_then(|mut g| g.take()));
    let Some(mut st) = taken else {
        return;
    };
    unsafe {
        if let Some(m) = st.main.take() {
            drag_drop::revoke(m.hwnd);
            drop(m.rt);
            DestroyWindow(m.hwnd);
        }
        if let Some(p) = st.pair.take() {
            KillTimer(p.hwnd, TIMER_PAIR_TICK);
            drop(p.rt);
            DestroyWindow(p.hwnd);
        }
        if !st.icon_big.is_null() {
            DestroyIcon(st.icon_big);
        }
        if !st.icon_small.is_null() {
            DestroyIcon(st.icon_small);
        }
        drop(st.shared.take());
        drag_drop::OleUninitialize();
    }
}

unsafe fn load_embedded_icon(cx: i32, cy: i32) -> HICON {
    unsafe {
        let hinst = GetModuleHandleW(ptr::null());
        LoadImageW(hinst, 1usize as *const u16, IMAGE_ICON, cx, cy, LR_DEFAULTCOLOR) as HICON
    }
}

unsafe fn apply_window_icons(hwnd: HWND, big: HICON, small: HICON) {
    unsafe {
        if !big.is_null() {
            SendMessageW(hwnd, WM_SETICON, ICON_BIG as usize, big as LPARAM);
        }
        if !small.is_null() {
            SendMessageW(hwnd, WM_SETICON, ICON_SMALL as usize, small as LPARAM);
        }
    }
}

unsafe fn ensure_classes_and_d2d(st: &mut UiState) -> Result<(), String> {
    unsafe {
        if st.icon_big.is_null() {
            st.icon_big = load_embedded_icon(GetSystemMetrics(SM_CXICON), GetSystemMetrics(SM_CYICON));
        }
        if st.icon_small.is_null() {
            st.icon_small = load_embedded_icon(GetSystemMetrics(SM_CXSMICON), GetSystemMetrics(SM_CYSMICON));
        }
        if !st.classes_registered {
            let hinst = GetModuleHandleW(ptr::null());
            let cls_m = wide(CLS_MAIN);
            let wc_m = WNDCLASSW {
                style: 0,
                lpfnWndProc: Some(main_wnd_proc),
                cbClsExtra: 0,
                cbWndExtra: 0,
                hInstance: hinst,
                hIcon: st.icon_big,
                hCursor: ptr::null_mut(),
                hbrBackground: ptr::null_mut(),
                lpszMenuName: ptr::null(),
                lpszClassName: cls_m.as_ptr(),
            };
            RegisterClassW(&wc_m);

            let cls_p = wide(CLS_PAIR);
            let wc_p = WNDCLASSW {
                style: 0,
                lpfnWndProc: Some(pair_wnd_proc),
                cbClsExtra: 0,
                cbWndExtra: 0,
                hInstance: hinst,
                hIcon: st.icon_big,
                hCursor: ptr::null_mut(),
                hbrBackground: ptr::null_mut(),
                lpszMenuName: ptr::null(),
                lpszClassName: cls_p.as_ptr(),
            };
            RegisterClassW(&wc_p);
            st.classes_registered = true;
        }
        if st.shared.is_none() {
            st.shared = Some(SharedD2d::create()?);
        }
        Ok(())
    }
}

fn release_shared_if_idle_global() {
    let dropped_shared = with_ui_mut("release_shared", |st| {
        if st.lifecycle.resources_live {
            None
        } else {
            st.shared.take()
        }
    })
    .flatten();
    if let Some(shared) = dropped_shared {
        drop(shared);
        trim_working_set();
    }
}

pub fn show_main_window(model: MainViewModel) {
    let prep = with_ui_mut("show_main_prep", |st| {
        if unsafe { ensure_classes_and_d2d(st) }.is_err() {
            return None;
        }
        Some((st.main.is_none(), st.icon_big, st.icon_small))
    })
    .flatten();
    let Some((need_create, icon_big, icon_small)) = prep else {
        return;
    };

    let created = if need_create {
        unsafe {
            let dpi = d2d::dpi_for_window(ptr::null_mut());
            let scale = dpi as f32 / 96.0;
            let dip_h = compute_main_height(&model);
            let w = (MAIN_W * scale).round() as i32;
            let h = (dip_h * scale).round() as i32;
            let (mx, my) = centered_origin(w, h);
            let cls = wide(CLS_MAIN);
            let title = wide("CircleDrop");
            // Create window and register drop target with NO UI borrow held.
            let hwnd = CreateWindowExW(
                0,
                cls.as_ptr(),
                title.as_ptr(),
                WS_POPUP | WS_BORDER,
                mx,
                my,
                w,
                h,
                ptr::null_mut(),
                ptr::null_mut(),
                GetModuleHandleW(ptr::null()),
                ptr::null(),
            );
            if hwnd.is_null() {
                release_shared_if_idle_global();
                return;
            }
            apply_window_icons(hwnd, icon_big, icon_small);
            let win_dpi = d2d::dpi_for_window(hwnd);
            if win_dpi != dpi {
                let ws = win_dpi as f32 / 96.0;
                let nw = (MAIN_W * ws).round() as i32;
                let nh = (dip_h * ws).round() as i32;
                let (nx, ny) = centered_origin(nw, nh);
                SetWindowPos(hwnd, ptr::null_mut(), nx, ny, nw, nh, 0);
            }
            let _ = drag_drop::register(hwnd, MainDropTarget);
            Some((hwnd, win_dpi, dip_h))
        }
    } else {
        None
    };

    let buttons = layout_main_buttons(&model);
    let folder_rect = folder_card_rect(&model);
    let target_h = compute_main_height(&model);

    let mut duplicate_hwnd: Option<HWND> = None;
    let action = with_ui_mut("show_main_commit", |st| {
        if let Some((hwnd, win_dpi, dip_h)) = created {
            if st.main.is_none() {
                st.lifecycle.on_open_main();
                st.main = Some(MainWinState {
                    hwnd,
                    dpi: win_dpi,
                    rt: None,
                    recreate_retries: 0,
                    model: None,
                    buttons: Vec::new(),
                    hovered: None,
                    pressed: None,
                    focused: 0,
                    kb_focus: false,
                    win_h: dip_h,
                    drag_active: false,
                    drag_device_fp: None,
                    folder_rect: None,
                    hover_folder: false,
                });
            } else {
                duplicate_hwnd = Some(hwnd);
            }
        }
        let m = st.main.as_mut()?;
        let mode_changed = m.model.as_ref().map(|o| {
            (o.device_picker.is_some(), o.detail_device.is_some(), o.confirm_forget.is_some(), o.confirm_regen_pin)
        }) != Some((
            model.device_picker.is_some(),
            model.detail_device.is_some(),
            model.confirm_forget.is_some(),
            model.confirm_regen_pin,
        ));
        m.model = Some(model);
        m.buttons = buttons;
        m.folder_rect = folder_rect;
        m.hovered = None;
        m.pressed = None;
        m.kb_focus = false;
        if mode_changed || m.focused >= m.buttons.len() {
            m.focused = m.buttons.iter().position(|b| b.focusable).unwrap_or(0);
        }
        let resize_to = if (m.win_h - target_h).abs() > 0.5 {
            m.win_h = target_h;
            let s = m.dpi as f32 / 96.0;
            Some(((MAIN_W * s).round() as i32, (target_h * s).round() as i32))
        } else {
            None
        };
        Some((m.hwnd, resize_to))
    })
    .flatten();

    if let Some(dup) = duplicate_hwnd {
        unsafe {
            drag_drop::revoke(dup);
            DestroyWindow(dup);
        }
    }
    if let Some((hwnd, resize_to)) = action {
        unsafe {
            if let Some((nw, nh)) = resize_to {
                SetWindowPos(hwnd, ptr::null_mut(), 0, 0, nw, nh, SWP_NOMOVE | 0x0004 /* SWP_NOZORDER */);
            }
            ShowWindow(hwnd, SW_SHOWNORMAL);
            bring_window_to_front(hwnd);
            InvalidateRect(hwnd, ptr::null(), 0);
        }
    }
}

/// Restores (if minimized) and reliably brings an existing main window to the
/// foreground without leaving it pinned topmost.
unsafe fn bring_window_to_front(hwnd: HWND) {
    use windows_sys::Win32::UI::WindowsAndMessaging::{
        HWND_NOTOPMOST, HWND_TOPMOST, IsIconic, SW_RESTORE, SWP_NOMOVE, SWP_NOSIZE,
    };
    #[link(name = "user32")]
    unsafe extern "system" {
        fn SetFocus(hwnd: HWND) -> HWND;
    }
    unsafe {
        if IsIconic(hwnd) != 0 {
            ShowWindow(hwnd, SW_RESTORE);
        }
        // Brief topmost bounce lets Windows foreground an already-open window
        // launched via Explorer handoff without altering global UI state.
        SetWindowPos(hwnd, HWND_TOPMOST, 0, 0, 0, 0, SWP_NOMOVE | SWP_NOSIZE);
        SetWindowPos(hwnd, HWND_NOTOPMOST, 0, 0, 0, 0, SWP_NOMOVE | SWP_NOSIZE);
        BringWindowToTop(hwnd);
        SetForegroundWindow(hwnd);
        SetFocus(hwnd);
    }
}

pub fn refresh_main_if_visible(model: MainViewModel) {
    let target_h = compute_main_height(&model);
    let buttons = layout_main_buttons(&model);
    let folder_rect = folder_card_rect(&model);
    let action = with_ui_mut("refresh_main", |st| {
        let m = st.main.as_mut()?;
        let mode_changed = m.model.as_ref().map(|o| {
            (o.device_picker.is_some(), o.detail_device.is_some(), o.confirm_forget.is_some(), o.confirm_regen_pin)
        }) != Some((
            model.device_picker.is_some(),
            model.detail_device.is_some(),
            model.confirm_forget.is_some(),
            model.confirm_regen_pin,
        ));
        m.buttons = buttons;
        m.folder_rect = folder_rect;
        m.model = Some(model);
        if mode_changed || m.focused >= m.buttons.len() {
            m.focused = m.buttons.iter().position(|b| b.focusable).unwrap_or(0);
        }
        let resize_to = if (m.win_h - target_h).abs() > 0.5 {
            m.win_h = target_h;
            let s = m.dpi as f32 / 96.0;
            Some(((MAIN_W * s).round() as i32, (target_h * s).round() as i32))
        } else {
            None
        };
        Some((m.hwnd, resize_to))
    })
    .flatten();
    if let Some((hwnd, resize_to)) = action {
        unsafe {
            if let Some((nw, nh)) = resize_to {
                SetWindowPos(hwnd, ptr::null_mut(), 0, 0, nw, nh, SWP_NOMOVE | 0x0004 /* SWP_NOZORDER */);
            }
            InvalidateRect(hwnd, ptr::null(), 0);
        }
    }
}

pub fn close_main_window() {
    let taken = with_ui_mut("close_main", |st| {
        let m = st.main.take()?;
        let release = st.lifecycle.on_close_main();
        let cb = Rc::clone(&st.callbacks.on_main_action);
        Some((m, release, cb))
    })
    .flatten();
    let Some((mut m, should_release, on_main)) = taken else {
        return;
    };
    unsafe {
        drag_drop::revoke(m.hwnd);
        drop(m.rt.take());
        DestroyWindow(m.hwnd);
    }
    if should_release {
        release_shared_if_idle_global();
    }
    on_main(MainAction::WindowClosed);
}

pub fn main_window_hwnd() -> Option<HWND> {
    with_ui_ref("main_window_hwnd", |st| st.main.as_ref().map(|m| m.hwnd)).flatten()
}

pub fn show_pair_window(mode: PairMode) {
    let prep = with_ui_mut("show_pair_prep", |st| {
        if unsafe { ensure_classes_and_d2d(st) }.is_err() {
            return None;
        }
        Some((st.pair.is_none(), st.icon_big, st.icon_small))
    })
    .flatten();
    let Some((need_create, icon_big, icon_small)) = prep else {
        return;
    };

    let created = if need_create {
        unsafe {
            let dpi = d2d::dpi_for_window(ptr::null_mut());
            let scale = dpi as f32 / 96.0;
            let w = (PAIR_W * scale).round() as i32;
            let h = (PAIR_H * scale).round() as i32;
            let (px, py) = centered_origin(w, h);
            let cls = wide(CLS_PAIR);
            let title = wide("CircleDrop Pairing");
            let hwnd = CreateWindowExW(
                WS_EX_TOPMOST,
                cls.as_ptr(),
                title.as_ptr(),
                WS_POPUP | WS_BORDER,
                px,
                py,
                w,
                h,
                ptr::null_mut(),
                ptr::null_mut(),
                GetModuleHandleW(ptr::null()),
                ptr::null(),
            );
            if hwnd.is_null() {
                release_shared_if_idle_global();
                return;
            }
            apply_window_icons(hwnd, icon_big, icon_small);
            let win_dpi = d2d::dpi_for_window(hwnd);
            Some((hwnd, win_dpi))
        }
    } else {
        None
    };

    let buttons = layout_pair_buttons(&mode);
    let mut duplicate_hwnd: Option<HWND> = None;
    let action = with_ui_mut("show_pair_commit", |st| {
        if let Some((hwnd, win_dpi)) = created {
            if st.pair.is_none() {
                st.lifecycle.on_open_pair();
                st.pair = Some(PairWinState {
                    hwnd,
                    dpi: win_dpi,
                    rt: None,
                    recreate_retries: 0,
                    mode: None,
                    buttons: Vec::new(),
                    hovered: None,
                    pressed: None,
                    focused: 0,
                    kb_focus: true,
                });
            } else {
                duplicate_hwnd = Some(hwnd);
            }
        }
        let p = st.pair.as_mut()?;
        let is_new_id = match (&p.mode, &mode) {
            (Some(PairMode::Incoming { pair_id: a, .. }), PairMode::Incoming { pair_id: b, .. })
            | (Some(PairMode::Outgoing { pair_id: a, .. }), PairMode::Outgoing { pair_id: b, .. }) => a != b,
            _ => true,
        };
        p.mode = Some(mode);
        p.buttons = buttons;
        if is_new_id {
            p.focused = p
                .buttons
                .iter()
                .position(|b| matches!(b.id, ButtonId::PairSecondary))
                .unwrap_or(0);
            p.hovered = None;
            p.pressed = None;
            p.kb_focus = true;
        }
        let scale = p.dpi as f32 / 96.0;
        let w = (PAIR_W * scale).round() as i32;
        let h = (PAIR_H * scale).round() as i32;
        let (px, py) = centered_origin(w, h);
        Some((p.hwnd, px, py, w, h))
    })
    .flatten();

    if let Some(dup) = duplicate_hwnd {
        unsafe { DestroyWindow(dup) };
    }
    if let Some((hwnd, px, py, w, h)) = action {
        unsafe {
            SetWindowPos(hwnd, HWND_TOPMOST, px, py, w, h, SWP_SHOWWINDOW);
            ShowWindow(hwnd, SW_SHOWNORMAL);
            SetWindowPos(hwnd, HWND_TOPMOST, 0, 0, 0, 0, SWP_NOMOVE | SWP_NOSIZE | SWP_SHOWWINDOW);
            BringWindowToTop(hwnd);
            SetForegroundWindow(hwnd);
            SetTimer(hwnd, TIMER_PAIR_TICK, 1000, None);
            InvalidateRect(hwnd, ptr::null(), 0);
        }
    }
}

pub fn hide_pair_window() {
    let taken = with_ui_mut("hide_pair", |st| {
        let p = st.pair.take()?;
        let release = st.lifecycle.on_close_pair();
        Some((p, release))
    })
    .flatten();
    let Some((mut p, should_release)) = taken else {
        return;
    };
    unsafe {
        KillTimer(p.hwnd, TIMER_PAIR_TICK);
        drop(p.rt.take());
        DestroyWindow(p.hwnd);
    }
    if should_release {
        release_shared_if_idle_global();
    }
}

fn centered_origin(w: i32, h: i32) -> (i32, i32) {
    unsafe {
        let sw = GetSystemMetrics(SM_CXSCREEN);
        let sh = GetSystemMetrics(SM_CYSCREEN);
        (((sw - w) / 2).max(24), ((sh - h) / 2).max(24))
    }
}

fn pt_in_rect(rc: &D2dRectF, x: f32, y: f32) -> bool {
    x >= rc.left && x < rc.right && y >= rc.top && y < rc.bottom
}

fn hit_test_device_row(buttons: &[HitButton], dip_x: f32, dip_y: f32) -> Option<String> {
    buttons.iter().find_map(|b| match &b.id {
        ButtonId::DeviceDetails(fp) if pt_in_rect(&b.rect, dip_x, dip_y) => Some(fp.clone()),
        _ => None,
    })
}

/// Formats receive folder concisely (e.g. `C:\Users\me\Downloads\DropIT` -> `Downloads\DropIT`).
pub fn short_folder_label(path: &str) -> String {
    let trimmed = path.trim_end_matches(['\\', '/']);
    let parts: Vec<&str> = trimmed.split(['\\', '/']).filter(|s| !s.is_empty()).collect();
    if parts.len() >= 2 {
        format!("{}\\{}", parts[parts.len() - 2], parts[parts.len() - 1])
    } else if parts.len() == 1 {
        parts[0].to_string()
    } else {
        path.to_string()
    }
}

pub fn header_pill_label_and_width(status: &str) -> (&'static str, f32) {
    if status.starts_with("Sending") {
        ("Sending", 92.0)
    } else if status.starts_with("Receiving") {
        ("Receiving", 100.0)
    } else if status.starts_with("Waiting") {
        ("Waiting", 88.0)
    } else if status == "Paused" {
        ("Paused", 82.0)
    } else if status.starts_with("Port ") || status.starts_with("Error:") {
        ("Error", 74.0)
    } else {
        ("Ready", 78.0)
    }
}

pub fn compute_main_height(m: &MainViewModel) -> f32 {
    if let Some(picker) = &m.device_picker {
        let rows = picker.rows.len().min(6);
        let list_h = if rows == 0 { DEV_ROW_H } else { rows as f32 * 62.0 - 6.0 };
        return CONTENT_TOP + 42.0 + list_h + 16.0 + 38.0 + 8.0 + 40.0 + WIN_PAD;
    }
    if m.confirm_forget.is_some() {
        return CONTENT_TOP + 204.0 + 16.0 + 40.0 + WIN_PAD;
    }
    if m.confirm_regen_pin {
        return CONTENT_TOP + 148.0 + 16.0 + 40.0 + WIN_PAD;
    }
    if m.detail_device.is_some() {
        return CONTENT_TOP + 168.0 + 16.0 + 40.0 + WIN_PAD;
    }
    let mut y = CONTENT_TOP;
    if m.notice.is_some() {
        y += 36.0 + 12.0;
    }
    if m.send_progress.is_some() {
        y += PROG_CARD_H + 12.0;
    }
    y += 40.0 + 8.0 + 36.0 + 6.0 + 16.0; // primary send + secondary clipboard + hint
    y += SEC_GAP_ABOVE + SEC_LABEL_H + SEC_GAP_BELOW;
    let dev_rows = m.devices.len().clamp(1, 3);
    y += dev_rows as f32 * DEV_ROW_H;
    y += SEC_GAP_ABOVE + SEC_LABEL_H + SEC_GAP_BELOW + SET_ROW_H; // receive folder
    y += SEC_GAP_ABOVE + SEC_LABEL_H + SEC_GAP_BELOW;
    y += 5.0 * SET_ROW_H + if m.pin_revealed { 40.0 } else { 0.0 }; // Device name + 3 toggles + Pairing PIN
    y + WIN_PAD
}

fn folder_card_rect(m: &MainViewModel) -> Option<D2dRectF> {
    if m.device_picker.is_some() || m.detail_device.is_some() || m.confirm_forget.is_some() || m.confirm_regen_pin {
        return None;
    }
    let mut y = CONTENT_TOP;
    if m.notice.is_some() {
        y += 48.0;
    }
    if m.send_progress.is_some() {
        y += PROG_CARD_H + 12.0;
    }
    y += 40.0 + 6.0 + 16.0 + SEC_GAP_ABOVE + SEC_LABEL_H + SEC_GAP_BELOW;
    let rows = m.devices.len().clamp(1, 3);
    y += rows as f32 * DEV_ROW_H;
    y += SEC_GAP_ABOVE + SEC_LABEL_H + SEC_GAP_BELOW;
    Some(D2dRectF::new(WIN_PAD, y, MAIN_W - WIN_PAD * 2.0, SET_ROW_H))
}

fn layout_pair_buttons(mode: &PairMode) -> Vec<HitButton> {
    let sec_lbl = match mode {
        PairMode::Incoming { .. } => "Reject",
        PairMode::Outgoing { .. } => "Cancel",
    };
    let pri_lbl = match mode {
        PairMode::Incoming { .. } => "Accept",
        PairMode::Outgoing { .. } => "Codes match",
    };
    vec![
        HitButton {
            rect: D2dRectF::new(PAIR_W - 44.0, 14.0, 28.0, 28.0),
            id: ButtonId::Close,
            label: String::new(),
            style: BtnStyle::CloseX,
            focusable: false,
        },
        HitButton {
            rect: D2dRectF::new(24.0, PAIR_H - 60.0, 174.0, 40.0),
            id: ButtonId::PairSecondary,
            label: sec_lbl.into(),
            style: BtnStyle::Secondary,
            focusable: true,
        },
        HitButton {
            rect: D2dRectF::new(PAIR_W - 24.0 - 174.0, PAIR_H - 60.0, 174.0, 40.0),
            id: ButtonId::PairPrimary,
            label: pri_lbl.into(),
            style: BtnStyle::Primary,
            focusable: true,
        },
    ]
}

fn layout_main_buttons(m: &MainViewModel) -> Vec<HitButton> {
    let card_w = MAIN_W - WIN_PAD * 2.0;
    let mut btns = vec![HitButton {
        rect: D2dRectF::new(MAIN_W - 44.0, 16.0, 28.0, 28.0),
        id: ButtonId::Close,
        label: String::new(),
        style: BtnStyle::CloseX,
        focusable: false,
    }];

    if let Some(picker) = &m.device_picker {
        let mut y = CONTENT_TOP + 42.0;
        let rows = picker.rows.len().min(6);
        for row in picker.rows.iter().take(6) {
            btns.push(HitButton {
                rect: D2dRectF::new(WIN_PAD, y, card_w, DEV_ROW_H),
                id: ButtonId::PickerRow(row.index),
                label: row.alias.clone(),
                style: BtnStyle::PickerRow { index: row.index },
                focusable: true,
            });
            y += 62.0;
        }
        let list_bottom = if rows == 0 {
            CONTENT_TOP + 42.0 + DEV_ROW_H
        } else {
            CONTENT_TOP + 42.0 + rows as f32 * 62.0 - 6.0
        };
        btns.push(HitButton {
            rect: D2dRectF::new(WIN_PAD, list_bottom + 16.0, card_w, 38.0),
            id: ButtonId::PickerPairByIp,
            label: "Pair by IP".into(),
            style: BtnStyle::QuietPill,
            focusable: true,
        });
        btns.push(HitButton {
            rect: D2dRectF::new(WIN_PAD, list_bottom + 16.0 + 46.0, card_w, 40.0),
            id: ButtonId::PickerCancel,
            label: "Cancel".into(),
            style: BtnStyle::Secondary,
            focusable: true,
        });
        return btns;
    }

    if let Some((fp, alias)) = &m.confirm_forget {
        let by = CONTENT_TOP + 204.0 + 16.0;
        let bw = (card_w - 12.0) * 0.5;
        btns.push(HitButton {
            rect: D2dRectF::new(WIN_PAD, by, bw, 40.0),
            id: ButtonId::ForgetCancel,
            label: "Cancel".into(),
            style: BtnStyle::Secondary,
            focusable: true,
        });
        btns.push(HitButton {
            rect: D2dRectF::new(WIN_PAD + bw + 12.0, by, bw, 40.0),
            id: ButtonId::ForgetConfirm(fp.clone(), alias.clone()),
            label: "Forget device".into(),
            style: BtnStyle::QuietDestructive,
            focusable: true,
        });
        return btns;
    }

    if m.confirm_regen_pin {
        let by = CONTENT_TOP + 148.0 + 16.0;
        let bw = (card_w - 12.0) * 0.5;
        // Cancel is intentionally the first focusable button so Enter/default never regenerates.
        btns.push(HitButton {
            rect: D2dRectF::new(WIN_PAD, by, bw, 40.0),
            id: ButtonId::RegenPinCancel,
            label: "Cancel".into(),
            style: BtnStyle::Secondary,
            focusable: true,
        });
        btns.push(HitButton {
            rect: D2dRectF::new(WIN_PAD + bw + 12.0, by, bw, 40.0),
            id: ButtonId::RegenPinConfirm,
            label: "Regenerate PIN".into(),
            style: BtnStyle::QuietDestructive,
            focusable: true,
        });
        return btns;
    }

    if let Some(dev) = &m.detail_device {
        let by = CONTENT_TOP + 168.0 + 16.0;
        let bw = (card_w - 12.0) * 0.5;
        btns.push(HitButton {
            rect: D2dRectF::new(WIN_PAD, by, bw, 40.0),
            id: ButtonId::DetailsBack,
            label: "Back".into(),
            style: BtnStyle::Secondary,
            focusable: true,
        });
        btns.push(HitButton {
            rect: D2dRectF::new(WIN_PAD + bw + 12.0, by, bw, 40.0),
            id: ButtonId::ForgetAsk(dev.fingerprint.clone(), dev.alias.clone()),
            label: "Forget device".into(),
            style: BtnStyle::QuietDestructive,
            focusable: true,
        });
        return btns;
    }

    let mut y = CONTENT_TOP;
    if m.notice.is_some() {
        btns.push(HitButton {
            rect: D2dRectF::new(MAIN_W - WIN_PAD - 56.0, y + 6.0, 46.0, 24.0),
            id: ButtonId::DismissNotice,
            label: "OK".into(),
            style: BtnStyle::QuietPill,
            focusable: true,
        });
        y += 48.0;
    }
    if m.send_progress.is_some() {
        y += PROG_CARD_H + 12.0;
    }

    btns.push(HitButton {
        rect: D2dRectF::new(WIN_PAD, y, card_w, 40.0),
        id: ButtonId::PrimarySend,
        label: if m.is_sending {
            "Cancel send".into()
        } else {
            "Send file".into()
        },
        style: if m.is_sending {
            BtnStyle::QuietDestructive
        } else {
            BtnStyle::Primary
        },
        focusable: true,
    });
    btns.push(HitButton {
        rect: D2dRectF::new(WIN_PAD, y + 48.0, card_w, 36.0),
        id: ButtonId::SendClipboard,
        label: "Send clipboard".into(),
        style: BtnStyle::Secondary,
        focusable: true,
    });
    y += 40.0 + 8.0 + 36.0 + 6.0 + 16.0 + SEC_GAP_ABOVE + SEC_LABEL_H + SEC_GAP_BELOW;

    let dev_rows = m.devices.len().min(3);
    if dev_rows == 0 {
        y += DEV_ROW_H;
    } else {
        for (idx, d) in m.devices.iter().take(3).enumerate() {
            btns.push(HitButton {
                rect: D2dRectF::new(WIN_PAD, y, card_w, DEV_ROW_H),
                id: ButtonId::DeviceDetails(d.fingerprint.clone()),
                label: d.alias.clone(),
                style: BtnStyle::DeviceRow { index: idx },
                focusable: true,
            });
            y += DEV_ROW_H;
        }
    }
    y += SEC_GAP_ABOVE + SEC_LABEL_H + SEC_GAP_BELOW;

    btns.push(HitButton {
        rect: D2dRectF::new(MAIN_W - WIN_PAD - CARD_PAD - 118.0, y + 10.0, 52.0, 28.0),
        id: ButtonId::OpenFolder,
        label: "Open".into(),
        style: BtnStyle::QuietPill,
        focusable: true,
    });
    btns.push(HitButton {
        rect: D2dRectF::new(MAIN_W - WIN_PAD - CARD_PAD - 58.0, y + 10.0, 58.0, 28.0),
        id: ButtonId::ChangeFolder,
        label: "Change".into(),
        style: BtnStyle::QuietPill,
        focusable: true,
    });
    y += SET_ROW_H + SEC_GAP_ABOVE + SEC_LABEL_H + SEC_GAP_BELOW;

    // Settings card: Device name, Receive files, Start with Windows, Explorer menu, Pairing PIN.
    btns.push(HitButton {
        rect: D2dRectF::new(MAIN_W - WIN_PAD - CARD_PAD - 52.0, y + 10.0, 52.0, 28.0),
        id: ButtonId::EditDeviceName,
        label: "Edit".into(),
        style: BtnStyle::QuietPill,
        focusable: true,
    });
    y += SET_ROW_H;
    btns.push(HitButton {
        rect: D2dRectF::new(MAIN_W - WIN_PAD - CARD_PAD - 42.0, y + 13.0, 42.0, 22.0),
        id: ButtonId::TogglePause,
        label: String::new(),
        style: BtnStyle::Toggle { on: !m.is_paused },
        focusable: true,
    });
    y += SET_ROW_H;
    btns.push(HitButton {
        rect: D2dRectF::new(MAIN_W - WIN_PAD - CARD_PAD - 42.0, y + 13.0, 42.0, 22.0),
        id: ButtonId::ToggleStartup,
        label: String::new(),
        style: BtnStyle::Toggle { on: m.start_with_windows },
        focusable: true,
    });
    y += SET_ROW_H;
    btns.push(HitButton {
        rect: D2dRectF::new(MAIN_W - WIN_PAD - CARD_PAD - 42.0, y + 13.0, 42.0, 22.0),
        id: ButtonId::ToggleExplorer,
        label: String::new(),
        style: BtnStyle::Toggle { on: m.explorer_menu },
        focusable: true,
    });
    y += SET_ROW_H;
    btns.push(HitButton {
        rect: D2dRectF::new(MAIN_W - WIN_PAD - CARD_PAD - 58.0, y + 10.0, 58.0, 28.0),
        id: ButtonId::TogglePin,
        label: if m.pin_revealed { "Hide" } else { "Show" }.into(),
        style: BtnStyle::QuietPill,
        focusable: true,
    });
    if m.pin_revealed {
        btns.push(HitButton {
            rect: D2dRectF::new(MAIN_W - WIN_PAD - CARD_PAD - 80.0, y + SET_ROW_H + 4.0, 80.0, 26.0),
            id: ButtonId::RegenPin,
            label: "Regenerate".into(),
            style: BtnStyle::QuietPill,
            focusable: true,
        });
    }
    btns
}

unsafe extern "system" fn main_wnd_proc(
    hwnd: HWND,
    msg: u32,
    wparam: WPARAM,
    lparam: LPARAM,
) -> LRESULT {
    match msg {
        WM_ERASEBKGND => 1,
        WM_DPICHANGED => unsafe {
            let new_dpi = (wparam & 0xFFFF) as u32;
            if !is_valid_dpi(new_dpi) {
                return 0;
            }
            let suggested = lparam as *const RECT;
            let did_update = with_ui_mut("main_dpichanged", |st| {
                let Some(m) = st.main.as_mut() else { return false };
                m.dpi = new_dpi;
                if let Some(win_rt) = m.rt.as_ref() {
                    win_rt.rt.set_dpi(new_dpi as f32);
                }
                true
            })
            .unwrap_or(false);
            if did_update {
                if !suggested.is_null() {
                    let rc = &*suggested;
                    let w = (rc.right - rc.left).max(1);
                    let h = (rc.bottom - rc.top).max(1);
                    SetWindowPos(
                        hwnd,
                        ptr::null_mut(),
                        rc.left,
                        rc.top,
                        w,
                        h,
                        0x0004 /* SWP_NOZORDER */ | 0x0010 /* SWP_NOACTIVATE */,
                    );
                }
                InvalidateRect(hwnd, ptr::null(), 0);
            }
            0
        },
        WM_SIZE => {
            let w = (lparam & 0xFFFF) as u32;
            let h = ((lparam >> 16) & 0xFFFF) as u32;
            if w > 0 && h > 0 {
                with_ui_mut("main_size", |st| {
                    if let Some(m) = st.main.as_mut()
                        && let Some(win_rt) = m.rt.as_ref()
                    {
                        let _ = win_rt.rt.resize(w, h);
                    }
                });
            }
            0
        }
        WM_NCHITTEST => unsafe {
            let scale = with_ui_ref("main_nchittest", |s| {
                s.main.as_ref().map(|m| m.dpi as f32 / 96.0)
            })
            .flatten()
            .unwrap_or(1.0);
            let mut pt = POINT {
                x: (lparam & 0xFFFF) as i16 as i32,
                y: ((lparam >> 16) & 0xFFFF) as i16 as i32,
            };
            ScreenToClient(hwnd, &mut pt);
            let dip_x = pt.x as f32 / scale;
            let dip_y = pt.y as f32 / scale;
            if dip_y < 52.0 && dip_x < MAIN_W - 50.0 {
                HTCAPTION
            } else {
                HTCLIENT
            }
        },
        WM_MOUSEMOVE => {
            let need_paint = with_ui_mut("main_mousemove", |st| {
                let Some(m) = st.main.as_mut() else { return false };
                let scale = m.dpi as f32 / 96.0;
                let dx = ((lparam & 0xFFFF) as i16 as f32) / scale;
                let dy = (((lparam >> 16) & 0xFFFF) as i16 as f32) / scale;
                let hit = m.buttons.iter().position(|b| pt_in_rect(&b.rect, dx, dy));
                let h_folder = m.folder_rect.as_ref().map(|r| pt_in_rect(r, dx, dy)).unwrap_or(false) && hit.is_none();
                if hit != m.hovered || h_folder != m.hover_folder {
                    m.hovered = hit;
                    m.hover_folder = h_folder;
                    true
                } else {
                    false
                }
            })
            .unwrap_or(false);
            if need_paint {
                unsafe { InvalidateRect(hwnd, ptr::null(), 0) };
            }
            0
        }
        WM_LBUTTONDOWN => {
            let need_paint = with_ui_mut("main_lbuttondown", |st| {
                let Some(m) = st.main.as_mut() else { return false };
                let scale = m.dpi as f32 / 96.0;
                let dx = ((lparam & 0xFFFF) as i16 as f32) / scale;
                let dy = (((lparam >> 16) & 0xFFFF) as i16 as f32) / scale;
                m.pressed = m.buttons.iter().position(|b| pt_in_rect(&b.rect, dx, dy));
                m.kb_focus = false;
                true
            })
            .unwrap_or(false);
            if need_paint {
                unsafe { InvalidateRect(hwnd, ptr::null(), 0) };
            }
            0
        }
        WM_LBUTTONUP => {
            let action = with_ui_mut("main_lbuttonup", |st| {
                let clicked = if let Some(m) = st.main.as_mut() {
                    m.pressed = None;
                    let scale = m.dpi as f32 / 96.0;
                    let dx = ((lparam & 0xFFFF) as i16 as f32) / scale;
                    let dy = (((lparam >> 16) & 0xFFFF) as i16 as f32) / scale;
                    m.buttons.iter().find(|b| pt_in_rect(&b.rect, dx, dy)).map(|b| b.id.clone())
                } else {
                    None
                };
                (clicked, st.main.as_ref().map(|m| m.hwnd), Rc::clone(&st.callbacks.on_main_action))
            });
            if let Some((clicked, paint_hwnd, on_main)) = action {
                if let Some(id) = clicked {
                    dispatch_main_button(on_main, id);
                } else if let Some(h) = paint_hwnd {
                    unsafe { InvalidateRect(h, ptr::null(), 0) };
                }
            }
            0
        }
        WM_KEYDOWN => {
            let key_action = with_ui_mut("main_keydown", |st| {
                let (is_picker, is_detail, is_forget, is_regen_pin) = st
                    .main
                    .as_ref()
                    .and_then(|m| m.model.as_ref())
                    .map(|md| (md.device_picker.is_some(), md.detail_device.is_some(), md.confirm_forget.is_some(), md.confirm_regen_pin))
                    .unwrap_or((false, false, false, false));
                let cb = Rc::clone(&st.callbacks.on_main_action);
                match wparam {
                    VK_ESCAPE => {
                        if is_picker {
                            Some((cb, Some(MainAction::PickerCancel), None, false))
                        } else if is_forget {
                            Some((cb, Some(MainAction::CancelForget), None, false))
                        } else if is_regen_pin {
                            Some((cb, Some(MainAction::CancelRegeneratePin), None, false))
                        } else if is_detail {
                            Some((cb, Some(MainAction::CloseDeviceDetails), None, false))
                        } else {
                            Some((cb, None, Some(ButtonId::Close), false))
                        }
                    }
                    VK_TAB | VK_DOWN => {
                        if let Some(m) = st.main.as_mut() {
                            m.kb_focus = true;
                            cycle_focus(&m.buttons, &mut m.focused, 1);
                            Some((cb, None, None, true))
                        } else {
                            None
                        }
                    }
                    VK_UP => {
                        if let Some(m) = st.main.as_mut() {
                            m.kb_focus = true;
                            cycle_focus(&m.buttons, &mut m.focused, -1);
                            Some((cb, None, None, true))
                        } else {
                            None
                        }
                    }
                    VK_RETURN | VK_SPACE => {
                        let id = st
                            .main
                            .as_ref()
                            .and_then(|m| m.buttons.get(m.focused))
                            .map(|b| b.id.clone());
                        Some((cb, None, id, false))
                    }
                    _ => None,
                }
            })
            .flatten();
            if let Some((cb, direct_action, btn_id, need_paint)) = key_action {
                if let Some(act) = direct_action {
                    cb(act);
                } else if let Some(id) = btn_id {
                    dispatch_main_button(cb, id);
                } else if need_paint {
                    unsafe { InvalidateRect(hwnd, ptr::null(), 0) };
                }
            }
            0
        }
        WM_PAINT => unsafe {
            paint_main(hwnd);
            0
        },
        WM_CLOSE => {
            close_main_window();
            0
        }
        WM_DESTROY => {
            // Clear dangling HWND if destroyed externally outside close_main_window().
            let should_release = with_ui_mut("main_destroy", |st| {
                if st.main.as_ref().map(|m| m.hwnd) == Some(hwnd) {
                    if let Some(mut m) = st.main.take() {
                        drop(m.rt.take());
                    }
                    st.lifecycle.on_close_main()
                } else {
                    false
                }
            })
            .unwrap_or(false);
            if should_release {
                release_shared_if_idle_global();
            }
            0
        }
        _ => unsafe { DefWindowProcW(hwnd, msg, wparam, lparam) },
    }
}

fn dispatch_main_button(on_main: Rc<dyn Fn(MainAction)>, id: ButtonId) {
    match id {
        ButtonId::Close => close_main_window(),
        ButtonId::PrimarySend => on_main(MainAction::SendOrCancel),
        ButtonId::SendClipboard => on_main(MainAction::SendClipboard),
        ButtonId::OpenFolder => on_main(MainAction::OpenFolder),
        ButtonId::ChangeFolder => on_main(MainAction::ChangeFolder),
        ButtonId::TogglePause => on_main(MainAction::TogglePause),
        ButtonId::ToggleStartup => on_main(MainAction::ToggleStartup),
        ButtonId::ToggleExplorer => on_main(MainAction::ToggleExplorer),
        ButtonId::EditDeviceName => on_main(MainAction::EditDeviceName),
        ButtonId::TogglePin => on_main(MainAction::TogglePin),
        ButtonId::RegenPin => on_main(MainAction::RegeneratePin),
        ButtonId::RegenPinCancel => on_main(MainAction::CancelRegeneratePin),
        ButtonId::RegenPinConfirm => on_main(MainAction::ConfirmRegeneratePin),
        ButtonId::DeviceDetails(fp) => on_main(MainAction::OpenDeviceDetails(fp)),
        ButtonId::DetailsBack => on_main(MainAction::CloseDeviceDetails),
        ButtonId::ForgetAsk(fp, al) => on_main(MainAction::RequestForget(fp, al)),
        ButtonId::ForgetCancel => on_main(MainAction::CancelForget),
        ButtonId::ForgetConfirm(fp, al) => on_main(MainAction::ConfirmForget(fp, al)),
        ButtonId::DismissNotice => on_main(MainAction::DismissNotice),
        ButtonId::PickerRow(idx) => on_main(MainAction::PickerSelect(idx)),
        ButtonId::PickerPairByIp => on_main(MainAction::PickerPairByIp),
        ButtonId::PickerCancel => on_main(MainAction::PickerCancel),
        _ => {}
    }
}

unsafe extern "system" fn pair_wnd_proc(
    hwnd: HWND,
    msg: u32,
    wparam: WPARAM,
    lparam: LPARAM,
) -> LRESULT {
    match msg {
        WM_ERASEBKGND => 1,
        WM_DPICHANGED => unsafe {
            let new_dpi = (wparam & 0xFFFF) as u32;
            if !is_valid_dpi(new_dpi) {
                return 0;
            }
            let suggested = lparam as *const RECT;
            let did_update = with_ui_mut("pair_dpichanged", |st| {
                let Some(p) = st.pair.as_mut() else { return false };
                p.dpi = new_dpi;
                if let Some(win_rt) = p.rt.as_ref() {
                    win_rt.rt.set_dpi(new_dpi as f32);
                }
                true
            })
            .unwrap_or(false);
            if did_update {
                if !suggested.is_null() {
                    let rc = &*suggested;
                    let w = (rc.right - rc.left).max(1);
                    let h = (rc.bottom - rc.top).max(1);
                    // Preserve HWND_TOPMOST on the pairing popup while resizing.
                    SetWindowPos(
                        hwnd,
                        ptr::null_mut(),
                        rc.left,
                        rc.top,
                        w,
                        h,
                        0x0004 /* SWP_NOZORDER */ | 0x0010 /* SWP_NOACTIVATE */,
                    );
                }
                InvalidateRect(hwnd, ptr::null(), 0);
            }
            0
        },
        WM_SIZE => {
            let w = (lparam & 0xFFFF) as u32;
            let h = ((lparam >> 16) & 0xFFFF) as u32;
            if w > 0 && h > 0 {
                with_ui_mut("pair_size", |st| {
                    if let Some(p) = st.pair.as_mut()
                        && let Some(win_rt) = p.rt.as_ref()
                    {
                        let _ = win_rt.rt.resize(w, h);
                    }
                });
            }
            0
        }
        WM_NCHITTEST => unsafe {
            let scale = with_ui_ref("pair_nchittest", |s| {
                s.pair.as_ref().map(|p| p.dpi as f32 / 96.0)
            })
            .flatten()
            .unwrap_or(1.0);
            let mut pt = POINT {
                x: (lparam & 0xFFFF) as i16 as i32,
                y: ((lparam >> 16) & 0xFFFF) as i16 as i32,
            };
            ScreenToClient(hwnd, &mut pt);
            let dip_x = pt.x as f32 / scale;
            let dip_y = pt.y as f32 / scale;
            if dip_y < 48.0 && dip_x < PAIR_W - 48.0 {
                HTCAPTION
            } else {
                HTCLIENT
            }
        },
        WM_TIMER if wparam == TIMER_PAIR_TICK => {
            let expired = with_ui_mut("pair_tick", |st| {
                st.pair
                    .as_mut()
                    .and_then(|p| p.mode.as_mut())
                    .map(|mode| {
                        let rem = match mode {
                            PairMode::Incoming { remaining_sec, .. }
                            | PairMode::Outgoing { remaining_sec, .. } => remaining_sec,
                        };
                        if *rem > 0 {
                            *rem -= 1;
                        }
                        *rem == 0
                    })
                    .unwrap_or(false)
            })
            .unwrap_or(false);
            if expired {
                trigger_pair_safe_cancel_global();
            } else {
                unsafe { InvalidateRect(hwnd, ptr::null(), 0) };
            }
            0
        }
        WM_MOUSEMOVE => {
            let need_paint = with_ui_mut("pair_mousemove", |st| {
                let Some(p) = st.pair.as_mut() else { return false };
                let scale = p.dpi as f32 / 96.0;
                let dx = ((lparam & 0xFFFF) as i16 as f32) / scale;
                let dy = (((lparam >> 16) & 0xFFFF) as i16 as f32) / scale;
                let hit = p.buttons.iter().position(|b| pt_in_rect(&b.rect, dx, dy));
                if hit != p.hovered {
                    p.hovered = hit;
                    true
                } else {
                    false
                }
            })
            .unwrap_or(false);
            if need_paint {
                unsafe { InvalidateRect(hwnd, ptr::null(), 0) };
            }
            0
        }
        WM_LBUTTONDOWN => {
            let need_paint = with_ui_mut("pair_lbuttondown", |st| {
                let Some(p) = st.pair.as_mut() else { return false };
                let scale = p.dpi as f32 / 96.0;
                let dx = ((lparam & 0xFFFF) as i16 as f32) / scale;
                let dy = (((lparam >> 16) & 0xFFFF) as i16 as f32) / scale;
                p.pressed = p.buttons.iter().position(|b| pt_in_rect(&b.rect, dx, dy));
                p.kb_focus = false;
                true
            })
            .unwrap_or(false);
            if need_paint {
                unsafe { InvalidateRect(hwnd, ptr::null(), 0) };
            }
            0
        }
        WM_LBUTTONUP => {
            let action = with_ui_mut("pair_lbuttonup", |st| {
                let clicked = if let Some(p) = st.pair.as_mut() {
                    p.pressed = None;
                    let scale = p.dpi as f32 / 96.0;
                    let dx = ((lparam & 0xFFFF) as i16 as f32) / scale;
                    let dy = (((lparam >> 16) & 0xFFFF) as i16 as f32) / scale;
                    p.buttons.iter().find(|b| pt_in_rect(&b.rect, dx, dy)).map(|b| b.id.clone())
                } else {
                    None
                };
                (clicked, st.pair.as_ref().map(|p| p.hwnd))
            });
            if let Some((clicked, paint_hwnd)) = action {
                if let Some(id) = clicked {
                    trigger_pair_button_global(id);
                } else if let Some(h) = paint_hwnd {
                    unsafe { InvalidateRect(h, ptr::null(), 0) };
                }
            }
            0
        }
        WM_KEYDOWN => {
            enum PairKey {
                Cancel,
                Button(ButtonId),
                Paint,
            }
            let key_op = with_ui_mut("pair_keydown", |st| match wparam {
                VK_ESCAPE => Some(PairKey::Cancel),
                VK_TAB | VK_DOWN => {
                    if let Some(p) = st.pair.as_mut() {
                        p.kb_focus = true;
                        cycle_focus(&p.buttons, &mut p.focused, 1);
                        Some(PairKey::Paint)
                    } else {
                        None
                    }
                }
                VK_UP => {
                    if let Some(p) = st.pair.as_mut() {
                        p.kb_focus = true;
                        cycle_focus(&p.buttons, &mut p.focused, -1);
                        Some(PairKey::Paint)
                    } else {
                        None
                    }
                }
                VK_RETURN | VK_SPACE => {
                    let id = st
                        .pair
                        .as_ref()
                        .and_then(|p| p.buttons.get(p.focused))
                        .map(|b| b.id.clone());
                    Some(match id {
                        Some(b) => PairKey::Button(b),
                        None => PairKey::Cancel,
                    })
                }
                _ => None,
            })
            .flatten();
            match key_op {
                Some(PairKey::Cancel) => trigger_pair_safe_cancel_global(),
                Some(PairKey::Button(id)) => trigger_pair_button_global(id),
                Some(PairKey::Paint) => {
                    unsafe { InvalidateRect(hwnd, ptr::null(), 0) };
                }
                None => {}
            }
            0
        }
        WM_PAINT => unsafe {
            paint_pair(hwnd);
            0
        },
        WM_CLOSE => {
            trigger_pair_safe_cancel_global();
            0
        }
        WM_DESTROY => {
            let should_release = with_ui_mut("pair_destroy", |st| {
                if st.pair.as_ref().map(|p| p.hwnd) == Some(hwnd) {
                    if let Some(mut p) = st.pair.take() {
                        drop(p.rt.take());
                    }
                    st.lifecycle.on_close_pair()
                } else {
                    false
                }
            })
            .unwrap_or(false);
            if should_release {
                release_shared_if_idle_global();
            }
            0
        }
        _ => unsafe { DefWindowProcW(hwnd, msg, wparam, lparam) },
    }
}

fn trigger_pair_button_global(id: ButtonId) {
    let taken = with_ui_ref("trigger_pair_button", |st| {
        (
            st.pair.as_ref().and_then(|p| p.mode.clone()),
            Rc::clone(&st.callbacks.on_pair_action),
        )
    });
    let Some((mode_opt, on_pair)) = taken else {
        hide_pair_window();
        return;
    };
    let Some(mode) = mode_opt else {
        hide_pair_window();
        return;
    };
    let action = match (mode, id) {
        (PairMode::Incoming { pair_id, .. }, ButtonId::PairPrimary) => PairAction::IncomingAccept(pair_id),
        (PairMode::Incoming { pair_id, .. }, ButtonId::PairSecondary | ButtonId::Close) => PairAction::IncomingReject(pair_id),
        (PairMode::Outgoing { pair_id, .. }, ButtonId::PairPrimary) => PairAction::OutgoingMatch(pair_id),
        (PairMode::Outgoing { pair_id, .. }, ButtonId::PairSecondary | ButtonId::Close) => PairAction::OutgoingCancel(pair_id),
        _ => return,
    };
    hide_pair_window();
    on_pair(action);
}

fn trigger_pair_safe_cancel_global() {
    let taken = with_ui_ref("trigger_pair_cancel", |st| {
        (
            st.pair.as_ref().and_then(|p| p.mode.clone()),
            Rc::clone(&st.callbacks.on_pair_action),
        )
    });
    let Some((mode_opt, on_pair)) = taken else {
        hide_pair_window();
        return;
    };
    let Some(mode) = mode_opt else {
        hide_pair_window();
        return;
    };
    let action = match mode {
        PairMode::Incoming { pair_id, .. } => PairAction::IncomingReject(pair_id),
        PairMode::Outgoing { pair_id, .. } => PairAction::OutgoingCancel(pair_id),
    };
    hide_pair_window();
    on_pair(action);
}

fn cycle_focus(buttons: &[HitButton], focused: &mut usize, dir: isize) {
    if buttons.is_empty() {
        return;
    }
    let len = buttons.len() as isize;
    for step in 1..=len {
        let idx = ((*focused as isize) + dir * step).rem_euclid(len) as usize;
        if buttons[idx].focusable {
            *focused = idx;
            return;
        }
    }
}

unsafe fn paint_main(hwnd: HWND) {
    unsafe {
        let mut ps: PAINTSTRUCT = mem::zeroed();
        let _hdc = BeginPaint(hwnd, &mut ps);
        let mut retry_after_paint = false;
        UI.with(|cell| {
            let Ok(mut guard) = cell.try_borrow_mut() else {
                note_ui_borrow_busy("paint_main");
                return;
            };
            let Some(st) = guard.as_mut() else { return };
            let (Some(shared), Some(m)) = (st.shared.as_ref(), st.main.as_mut()) else { return };
            if m.rt.is_none() {
                m.rt = WindowRt::create(shared, hwnd).ok();
            }
            if m.rt.is_some() {
                if paint_main_body(shared, m) {
                    m.rt = None;
                    retry_after_paint = should_retry_d2d_recreate(&mut m.recreate_retries);
                } else {
                    m.recreate_retries = 0;
                }
            }
        });
        EndPaint(hwnd, &ps);
        if retry_after_paint {
            InvalidateRect(hwnd, ptr::null(), 0);
        }
    }
}

unsafe fn paint_main_body(shared: &SharedD2d, m: &mut MainWinState) -> bool {
    let Some(win_rt) = m.rt.as_ref() else { return false };
    let rt = &win_rt.rt;
        let b = &win_rt.b;

        rt.begin_draw();
        rt.clear(C_CANVAS);

        if let Some(model) = m.model.as_ref() {
            let card_w = MAIN_W - WIN_PAD * 2.0;

            // Header: logo mark + CircleDrop + alias subtitle below + Ready/Paused pill right. NO divider!
            d2d::draw_logo_mark(rt, 31.0, 31.0, 10.0, &b.text_pri);
            rt.draw_text("CircleDrop", &shared.f_title, &D2dRectF::new(49.0, 16.0, 200.0, 26.0), &b.text_pri);
            rt.draw_text(&model.alias, &shared.f_small, &D2dRectF::new(49.0, 42.0, 220.0, 18.0), &b.text_ter);

            let (pill_label, pill_w) = header_pill_label_and_width(&model.status);
            let pill_left = MAIN_W - 56.0 - pill_w;
            let (pill_bg, dot_br, text_br) = if model.is_paused {
                (&b.warning_subtle, &b.warning, &b.warning)
            } else {
                (&b.online_subtle, &b.online, &b.online)
            };
            let pill_rc = D2dRoundedRect {
                rect: D2dRectF::new(pill_left, 18.0, pill_w, 26.0),
                radius_x: 13.0,
                radius_y: 13.0,
            };
            rt.fill_rounded_rect(&pill_rc, pill_bg);
            rt.draw_rounded_rect(&pill_rc, &b.border, 1.0, None);
            rt.fill_ellipse(
                &D2dEllipse { center_x: pill_left + 14.0, center_y: 31.0, radius_x: 3.5, radius_y: 3.5 },
                dot_br,
            );
            rt.draw_text(
                pill_label,
                &shared.f_small,
                &D2dRectF::new(pill_left + 23.0, 18.0, pill_w - 28.0, 26.0),
                text_br,
            );

            if let Some(picker) = &model.device_picker {
                rt.draw_text(
                    &picker.title,
                    &shared.f_title,
                    &D2dRectF::new(WIN_PAD, CONTENT_TOP, card_w, 30.0),
                    &b.text_pri,
                );
                if picker.rows.is_empty() {
                    let card = D2dRoundedRect { rect: D2dRectF::new(WIN_PAD, CONTENT_TOP + 42.0, card_w, DEV_ROW_H), radius_x: CARD_R, radius_y: CARD_R };
                    rt.fill_rounded_rect(&card, &b.surface1);
                    rt.draw_rounded_rect(&card, &b.border, 1.0, None);
                    rt.draw_text("No devices found. Try Pair by IP.", &shared.f_body, &card.rect, &b.text_sec);
                } else {
                    for (i, btn) in m.buttons.iter().enumerate() {
                        if let BtnStyle::PickerRow { index } = btn.style
                            && let Some(row) = picker.rows.iter().find(|rr| rr.index == index)
                        {
                            draw_picker_row_d2d(rt, shared, b, &btn.rect, row, m.hovered == Some(i), m.kb_focus && m.focused == i);
                        }
                    }
                }
            } else if let Some((_, alias)) = &model.confirm_forget {
                let card = D2dRoundedRect { rect: D2dRectF::new(WIN_PAD, CONTENT_TOP, card_w, 204.0), radius_x: CARD_R, radius_y: CARD_R };
                rt.fill_rounded_rect(&card, &b.surface1);
                rt.draw_rounded_rect(&card, &b.border, 1.0, None);
                rt.draw_text(&format!("Forget {alias}?"), &shared.f_title, &D2dRectF::new(WIN_PAD + CARD_PAD, CONTENT_TOP + 18.0, card_w - CARD_PAD * 2.0, 30.0), &b.text_pri);
                let msg = format!(
                    "This removes trust and blocks {alias}'s certificate even if it knows a PIN. This laptop's global PIN will also regenerate immediately.\n\nOther mutual TLS trusted devices stay connected. PIN-fallback devices (such as official LocalSend) must enter the new PIN once."
                );
                rt.draw_text(&msg, &shared.f_wrap, &D2dRectF::new(WIN_PAD + CARD_PAD, CONTENT_TOP + 56.0, card_w - CARD_PAD * 2.0, 134.0), &b.text_sec);
            } else if model.confirm_regen_pin {
                let card = D2dRoundedRect { rect: D2dRectF::new(WIN_PAD, CONTENT_TOP, card_w, 148.0), radius_x: CARD_R, radius_y: CARD_R };
                rt.fill_rounded_rect(&card, &b.surface1);
                rt.draw_rounded_rect(&card, &b.border, 1.0, None);
                rt.draw_text("Regenerate PIN?", &shared.f_title, &D2dRectF::new(WIN_PAD + CARD_PAD, CONTENT_TOP + 18.0, card_w - CARD_PAD * 2.0, 30.0), &b.text_pri);
                let msg = "Devices paired securely will keep working. Other devices will need the new PIN.";
                rt.draw_text(msg, &shared.f_wrap, &D2dRectF::new(WIN_PAD + CARD_PAD, CONTENT_TOP + 58.0, card_w - CARD_PAD * 2.0, 74.0), &b.text_sec);
            } else if let Some(dev) = &model.detail_device {
                let card = D2dRoundedRect { rect: D2dRectF::new(WIN_PAD, CONTENT_TOP, card_w, 168.0), radius_x: CARD_R, radius_y: CARD_R };
                rt.fill_rounded_rect(&card, &b.surface1);
                rt.draw_rounded_rect(&card, &b.border, 1.0, None);
                draw_device_icon_badge(rt, b, WIN_PAD + CARD_PAD, CONTENT_TOP + 18.0, &dev.alias);
                rt.draw_text(&dev.alias, &shared.f_title, &D2dRectF::new(WIN_PAD + CARD_PAD + 48.0, CONTENT_TOP + 18.0, card_w - 96.0, 36.0), &b.text_pri);
                rt.draw_line(WIN_PAD + CARD_PAD, CONTENT_TOP + 70.0, MAIN_W - WIN_PAD - CARD_PAD, CONTENT_TOP + 70.0, &b.border, 1.0, None);
                let trust_lbl = if dev.is_trusted_mtls { "Paired securely" } else { "PIN paired" };
                let fp8 = &dev.fingerprint[..8.min(dev.fingerprint.len())];
                rt.draw_text("Security", &shared.f_small, &D2dRectF::new(WIN_PAD + CARD_PAD, CONTENT_TOP + 84.0, 100.0, 28.0), &b.text_ter);
                rt.draw_text(trust_lbl, &shared.f_small_right, &D2dRectF::new(150.0, CONTENT_TOP + 84.0, MAIN_W - 150.0 - WIN_PAD - CARD_PAD, 28.0), &b.text_pri);
                rt.draw_text("Device ID", &shared.f_small, &D2dRectF::new(WIN_PAD + CARD_PAD, CONTENT_TOP + 120.0, 100.0, 28.0), &b.text_ter);
                rt.draw_text(fp8, &shared.f_mono, &D2dRectF::new(MAIN_W - WIN_PAD - CARD_PAD - 72.0, CONTENT_TOP + 120.0, 72.0, 28.0), &b.text_sec);
            } else {
                let mut y = CONTENT_TOP;
                if let Some(note) = &model.notice {
                    let banner = D2dRoundedRect { rect: D2dRectF::new(WIN_PAD, y, card_w, 36.0), radius_x: BTN_R, radius_y: BTN_R };
                    rt.fill_rounded_rect(&banner, &b.surface1);
                    rt.draw_rounded_rect(&banner, &b.border, 1.0, None);
                    rt.draw_text(note, &shared.f_small, &D2dRectF::new(WIN_PAD + CARD_PAD, y, card_w - 80.0, 36.0), &b.text_pri);
                    y += 48.0;
                }
                if let Some(prog) = &model.send_progress {
                    let pc = D2dRoundedRect {
                        rect: D2dRectF::new(WIN_PAD, y, card_w, PROG_CARD_H),
                        radius_x: CARD_R,
                        radius_y: CARD_R,
                    };
                    rt.fill_rounded_rect(&pc, &b.surface1);
                    rt.draw_rounded_rect(&pc, &b.border, 1.0, None);
                    let inner_x = WIN_PAD + CARD_PAD;
                    let inner_w = card_w - CARD_PAD * 2.0;
                    rt.draw_text(
                        &format!("Sending to {}", prog.target_alias),
                        &shared.f_body_med,
                        &D2dRectF::new(inner_x, y + 10.0, inner_w - 52.0, 20.0),
                        &b.text_pri,
                    );
                    rt.draw_text(
                        &format!("{}%", prog.percent),
                        &shared.f_small_right,
                        &D2dRectF::new(inner_x + inner_w - 48.0, y + 11.0, 48.0, 18.0),
                        &b.text_pri,
                    );
                    rt.draw_text(
                        &prog.file_label,
                        &shared.f_small,
                        &D2dRectF::new(inner_x, y + 31.0, inner_w, 18.0),
                        &b.text_sec,
                    );
                    let bar_y = y + 55.0;
                    let track = D2dRoundedRect {
                        rect: D2dRectF::new(inner_x, bar_y, inner_w, 4.0),
                        radius_x: 2.0,
                        radius_y: 2.0,
                    };
                    rt.fill_rounded_rect(&track, &b.surface2);
                    if prog.percent > 0 {
                        let frac = (prog.percent.min(100) as f32) / 100.0;
                        let fill_w = (inner_w * frac).max(4.0).min(inner_w);
                        let fill = D2dRoundedRect {
                            rect: D2dRectF::new(inner_x, bar_y, fill_w, 4.0),
                            radius_x: 2.0,
                            radius_y: 2.0,
                        };
                        rt.fill_rounded_rect(&fill, &b.online);
                    }
                    rt.draw_text(
                        &prog.transferred_label,
                        &shared.f_small,
                        &D2dRectF::new(inner_x, y + 63.0, inner_w * 0.65, 16.0),
                        &b.text_ter,
                    );
                    if !prog.speed_label.is_empty() {
                        rt.draw_text(
                            &prog.speed_label,
                            &shared.f_small_right,
                            &D2dRectF::new(inner_x + inner_w * 0.6, y + 63.0, inner_w * 0.4, 16.0),
                            &b.text_ter,
                        );
                    }
                    y += PROG_CARD_H + 12.0;
                }
                // Quiet hint directly beneath Send clipboard button.
                rt.draw_text(
                    "Drop files here or click to choose",
                    &shared.f_small_center,
                    &D2dRectF::new(WIN_PAD, y + 90.0, card_w, 16.0),
                    &b.text_ter,
                );
                y += 40.0 + 8.0 + 36.0 + 6.0 + 16.0 + SEC_GAP_ABOVE;

                rt.draw_text("MY DEVICES", &shared.f_section, &D2dRectF::new(WIN_PAD, y, 220.0, SEC_LABEL_H), &b.text_ter);
                y += SEC_LABEL_H + SEC_GAP_BELOW;
                let dev_rows = model.devices.len().min(3);
                let dev_h = dev_rows.max(1) as f32 * DEV_ROW_H;
                let dev_card = D2dRoundedRect { rect: D2dRectF::new(WIN_PAD, y, card_w, dev_h), radius_x: CARD_R, radius_y: CARD_R };
                rt.fill_rounded_rect(&dev_card, &b.surface1);
                rt.draw_rounded_rect(&dev_card, &b.border, 1.0, None);
                if dev_rows == 0 {
                    rt.draw_text("No paired devices yet", &shared.f_body, &D2dRectF::new(WIN_PAD + CARD_PAD, y, card_w - CARD_PAD * 2.0, DEV_ROW_H), &b.text_sec);
                } else {
                    for (i, d) in model.devices.iter().take(3).enumerate() {
                        let ry = y + i as f32 * DEV_ROW_H;
                        let btn_idx = m.buttons.iter().position(|bt| matches!(bt.style, BtnStyle::DeviceRow { index } if index == i));
                        let is_hov = btn_idx.is_some() && m.hovered == btn_idx;
                        let is_foc = m.kb_focus && btn_idx == Some(m.focused);
                        let is_drop = m.drag_device_fp.as_deref() == Some(d.fingerprint.as_str());
                        if is_hov || is_drop {
                            let hl = D2dRoundedRect { rect: D2dRectF::new(WIN_PAD + 1.0, ry + 1.0, card_w - 2.0, DEV_ROW_H - 2.0), radius_x: CARD_R - 1.0, radius_y: CARD_R - 1.0 };
                            rt.fill_rounded_rect(&hl, if is_drop { &b.online_subtle } else { &b.surface2 });
                        }
                        if is_drop || is_foc {
                            let hl = D2dRoundedRect { rect: D2dRectF::new(WIN_PAD + 1.0, ry + 1.0, card_w - 2.0, DEV_ROW_H - 2.0), radius_x: CARD_R - 1.0, radius_y: CARD_R - 1.0 };
                            rt.draw_rounded_rect(&hl, if is_drop { &b.online } else { &b.text_pri }, 1.25, None);
                        }
                        if i > 0 && !is_drop && !is_hov {
                            rt.draw_line(WIN_PAD + CARD_PAD, ry, MAIN_W - WIN_PAD - CARD_PAD, ry, &b.border, 1.0, None);
                        }
                        draw_device_icon_badge(rt, b, WIN_PAD + CARD_PAD, ry + 10.0, &d.alias);
                        rt.draw_text(&d.alias, &shared.f_body_med, &D2dRectF::new(WIN_PAD + CARD_PAD + 48.0, ry + 9.0, 240.0, 20.0), &b.text_pri);
                        let (dot_br, status_str) = if d.is_online {
                            (&b.online, "Online")
                        } else if d.is_checking {
                            (&b.offline_dot, "Checking...")
                        } else {
                            (&b.offline_dot, "Offline")
                        };
                        rt.fill_ellipse(&D2dEllipse { center_x: WIN_PAD + CARD_PAD + 52.0, center_y: ry + 39.0, radius_x: 3.3, radius_y: 3.3 }, dot_br);
                        rt.draw_text(status_str, &shared.f_small, &D2dRectF::new(WIN_PAD + CARD_PAD + 62.0, ry + 30.0, 200.0, 18.0), if d.is_online { &b.text_sec } else { &b.text_ter });
                        d2d::draw_chevron_right(rt, MAIN_W - WIN_PAD - CARD_PAD - 4.0, ry + 28.0, &b.text_ter);
                    }
                }
                y += dev_h + SEC_GAP_ABOVE;

                rt.draw_text("RECEIVE FOLDER", &shared.f_section, &D2dRectF::new(WIN_PAD, y, 220.0, SEC_LABEL_H), &b.text_ter);
                y += SEC_LABEL_H + SEC_GAP_BELOW;
                let fc = D2dRoundedRect { rect: D2dRectF::new(WIN_PAD, y, card_w, SET_ROW_H), radius_x: CARD_R, radius_y: CARD_R };
                rt.fill_rounded_rect(&fc, &b.surface1);
                rt.draw_rounded_rect(&fc, &b.border, 1.0, None);
                let short_dir = short_folder_label(&model.receive_folder);
                rt.draw_text(&short_dir, &shared.f_body, &D2dRectF::new(WIN_PAD + CARD_PAD, y, card_w - 156.0, SET_ROW_H), &b.text_sec);
                let folder_y = y;
                y += SET_ROW_H + SEC_GAP_ABOVE;

                rt.draw_text("SETTINGS", &shared.f_section, &D2dRectF::new(WIN_PAD, y, 220.0, SEC_LABEL_H), &b.text_ter);
                y += SEC_LABEL_H + SEC_GAP_BELOW;
                let set_h = 5.0 * SET_ROW_H + if model.pin_revealed { 40.0 } else { 0.0 };
                let sc = D2dRoundedRect { rect: D2dRectF::new(WIN_PAD, y, card_w, set_h), radius_x: CARD_R, radius_y: CARD_R };
                rt.fill_rounded_rect(&sc, &b.surface1);
                rt.draw_rounded_rect(&sc, &b.border, 1.0, None);
                rt.draw_text("Device name", &shared.f_body, &D2dRectF::new(WIN_PAD + CARD_PAD, y, 120.0, SET_ROW_H), &b.text_pri);
                rt.draw_text(
                    &model.alias,
                    &shared.f_small_right,
                    &D2dRectF::new(WIN_PAD + CARD_PAD + 110.0, y, card_w - CARD_PAD * 2.0 - 170.0, SET_ROW_H),
                    &b.text_sec,
                );
                y += SET_ROW_H;
                rt.draw_line(WIN_PAD + CARD_PAD, y, MAIN_W - WIN_PAD - CARD_PAD, y, &b.border, 1.0, None);
                rt.draw_text("Receive files", &shared.f_body, &D2dRectF::new(WIN_PAD + CARD_PAD, y, 240.0, SET_ROW_H), &b.text_pri);
                rt.draw_line(WIN_PAD + CARD_PAD, y + SET_ROW_H, MAIN_W - WIN_PAD - CARD_PAD, y + SET_ROW_H, &b.border, 1.0, None);
                rt.draw_text("Start with Windows", &shared.f_body, &D2dRectF::new(WIN_PAD + CARD_PAD, y + SET_ROW_H, 240.0, SET_ROW_H), &b.text_pri);
                rt.draw_line(WIN_PAD + CARD_PAD, y + SET_ROW_H * 2.0, MAIN_W - WIN_PAD - CARD_PAD, y + SET_ROW_H * 2.0, &b.border, 1.0, None);
                rt.draw_text("Explorer right-click menu", &shared.f_body, &D2dRectF::new(WIN_PAD + CARD_PAD, y + SET_ROW_H * 2.0, 240.0, SET_ROW_H), &b.text_pri);
                rt.draw_line(WIN_PAD + CARD_PAD, y + SET_ROW_H * 3.0, MAIN_W - WIN_PAD - CARD_PAD, y + SET_ROW_H * 3.0, &b.border, 1.0, None);
                let pin_y = y + SET_ROW_H * 3.0;
                if model.pin_revealed {
                    rt.draw_text(&format!("Pairing PIN   {}", model.pin), &shared.f_mono, &D2dRectF::new(WIN_PAD + CARD_PAD, pin_y, 240.0, SET_ROW_H), &b.text_pri);
                    rt.draw_text(&format!("Device ID  {}", model.own_fp8), &shared.f_mono, &D2dRectF::new(WIN_PAD + CARD_PAD, pin_y + SET_ROW_H + 2.0, 220.0, 28.0), &b.text_ter);
                } else {
                    rt.draw_text("Pairing PIN", &shared.f_body, &D2dRectF::new(WIN_PAD + CARD_PAD, pin_y, 220.0, SET_ROW_H), &b.text_pri);
                }

                // Subtle full-path tooltip when hovering receive folder card.
                if m.hover_folder {
                    let tip = D2dRoundedRect {
                        rect: D2dRectF::new(24.0, folder_y - 30.0, MAIN_W - 48.0, 26.0),
                        radius_x: BTN_R,
                        radius_y: BTN_R,
                    };
                    rt.fill_rounded_rect(&tip, &b.surface3);
                    rt.draw_rounded_rect(&tip, &b.strong, 1.0, None);
                    rt.draw_text(&model.receive_folder, &shared.f_small, &D2dRectF::new(34.0, folder_y - 30.0, MAIN_W - 68.0, 26.0), &b.text_pri);
                }
            }

            // Draw interactive buttons on top (focus ring keyboard only!).
            let drag_over_window = m.drag_active && m.drag_device_fp.is_none();
            for (i, btn) in m.buttons.iter().enumerate() {
                if matches!(btn.style, BtnStyle::DeviceRow { .. } | BtnStyle::PickerRow { .. }) {
                    continue;
                }
                let mut tmp_btn;
                let draw_ref = if drag_over_window && matches!(btn.id, ButtonId::PrimarySend) && !model.is_sending {
                    tmp_btn = btn.clone();
                    tmp_btn.label = "Drop to send".to_string();
                    &tmp_btn
                } else {
                    btn
                };
                draw_button_d2d(rt, shared, b, draw_ref, m.hovered == Some(i), m.pressed == Some(i), m.kb_focus && m.focused == i);
            }

            // Dashed border when dragging files over window (not over specific device row).
            if drag_over_window {
                let border = D2dRoundedRect {
                    rect: D2dRectF::new(8.0, 8.0, MAIN_W - 16.0, m.win_h - 16.0),
                    radius_x: 14.0,
                    radius_y: 14.0,
                };
                rt.draw_rounded_rect(&border, &b.online, 1.8, shared.dashed.as_ref());
            }
        }

        let hr = rt.end_draw();
        hr == D2DERR_RECREATE_TARGET
}

unsafe fn paint_pair(hwnd: HWND) {
    unsafe {
        let mut ps: PAINTSTRUCT = mem::zeroed();
        let _hdc = BeginPaint(hwnd, &mut ps);
        let mut retry_after_paint = false;
        UI.with(|cell| {
            let Ok(mut guard) = cell.try_borrow_mut() else {
                note_ui_borrow_busy("paint_pair");
                return;
            };
            let Some(st) = guard.as_mut() else { return };
            let (Some(shared), Some(p)) = (st.shared.as_ref(), st.pair.as_mut()) else { return };
            if p.rt.is_none() {
                p.rt = WindowRt::create(shared, hwnd).ok();
            }
            if p.rt.is_some() {
                if paint_pair_body(shared, p) {
                    p.rt = None;
                    retry_after_paint = should_retry_d2d_recreate(&mut p.recreate_retries);
                } else {
                    p.recreate_retries = 0;
                }
            }
        });
        EndPaint(hwnd, &ps);
        if retry_after_paint {
            InvalidateRect(hwnd, ptr::null(), 0);
        }
    }
}

unsafe fn paint_pair_body(shared: &SharedD2d, p: &mut PairWinState) -> bool {
    let Some(win_rt) = p.rt.as_ref() else { return false };
    let rt = &win_rt.rt;
        let b = &win_rt.b;

        rt.begin_draw();
        rt.clear(C_CANVAS);

        if let Some(mode) = p.mode.as_ref() {
            let (title, sub, code, footer, rem) = match mode {
                PairMode::Incoming { sender_alias, sender_fp8, compare_code_fmt, remaining_sec, .. } => (
                    "Pairing request",
                    format!("{sender_alias} wants to pair  ·  ID {sender_fp8}"),
                    compare_code_fmt.clone(),
                    format!("Only accept if the exact same code appears on {sender_alias}."),
                    *remaining_sec,
                ),
                PairMode::Outgoing { receiver_alias, compare_code_fmt, remaining_sec, .. } => (
                    "Codes match?",
                    format!("Confirm this code matches on {receiver_alias}"),
                    compare_code_fmt.clone(),
                    format!("Click Codes match, then tap Accept on {receiver_alias}."),
                    *remaining_sec,
                ),
            };
            d2d::draw_logo_mark(rt, 34.0, 30.0, 9.0, &b.text_pri);
            rt.draw_text(title, &shared.f_title, &D2dRectF::new(50.0, 15.0, 290.0, 30.0), &b.text_pri);
            rt.draw_text(&sub, &shared.f_small, &D2dRectF::new(24.0, 50.0, PAIR_W - 48.0, 20.0), &b.text_sec);

            let card = D2dRoundedRect { rect: D2dRectF::new(24.0, 82.0, PAIR_W - 48.0, 88.0), radius_x: 14.0, radius_y: 14.0 };
            rt.fill_rounded_rect(&card, &b.surface1);
            rt.draw_rounded_rect(&card, &b.border, 1.0, None);
            rt.draw_text(&code, &shared.f_code, &card.rect, &b.text_pri);

            rt.draw_text(&footer, &shared.f_small, &D2dRectF::new(24.0, 182.0, PAIR_W - 48.0, 20.0), &b.text_sec);
            rt.draw_text(&format!("Expires in {rem}s"), &shared.f_mono, &D2dRectF::new(24.0, 206.0, PAIR_W - 48.0, 20.0), &b.text_ter);
        }

        for (i, btn) in p.buttons.iter().enumerate() {
            draw_button_d2d(rt, shared, b, btn, p.hovered == Some(i), p.pressed == Some(i), p.kb_focus && p.focused == i);
        }

        let hr = rt.end_draw();
        hr == D2DERR_RECREATE_TARGET
}

fn draw_device_icon_badge(rt: &HwndRenderTarget, b: &RtBrushes, x: f32, y: f32, alias: &str) {
    let badge = D2dRoundedRect { rect: D2dRectF::new(x, y, 36.0, 36.0), radius_x: 10.0, radius_y: 10.0 };
    rt.fill_rounded_rect(&badge, &b.surface2);
    rt.draw_rounded_rect(&badge, &b.border, 1.0, None);
    let (cx, cy) = (x + 18.0, y + 18.0);
    match d2d::guess_device_kind(alias) {
        DeviceIconKind::Phone => d2d::draw_phone_icon(rt, cx, cy, &b.text_pri),
        DeviceIconKind::Tv => d2d::draw_tv_icon(rt, cx, cy, &b.text_pri),
        DeviceIconKind::Laptop => d2d::draw_laptop_icon(rt, cx, cy, &b.text_pri),
    }
}

fn draw_picker_row_d2d(
    rt: &HwndRenderTarget,
    shared: &SharedD2d,
    b: &RtBrushes,
    rc: &D2dRectF,
    row: &PickerRowModel,
    hovered: bool,
    focused: bool,
) {
    let card = D2dRoundedRect { rect: *rc, radius_x: CARD_R, radius_y: CARD_R };
    rt.fill_rounded_rect(&card, if hovered { &b.surface2 } else { &b.surface1 });
    rt.draw_rounded_rect(
        &card,
        if focused { &b.text_pri } else if hovered { &b.strong } else { &b.border },
        if focused { 1.5 } else { 1.0 },
        None,
    );
    draw_device_icon_badge(rt, b, rc.left + 12.0, rc.top + 10.0, &row.alias);
    rt.draw_text(&row.alias, &shared.f_body_med, &D2dRectF::new(rc.left + 60.0, rc.top + 8.0, rc.right - rc.left - 92.0, 22.0), &b.text_pri);
    rt.fill_ellipse(
        &D2dEllipse { center_x: rc.left + 64.0, center_y: rc.top + 38.0, radius_x: 3.3, radius_y: 3.3 },
        if row.is_online { &b.online } else { &b.offline_dot },
    );
    rt.draw_text(&row.subtitle, &shared.f_small, &D2dRectF::new(rc.left + 74.0, rc.top + 29.0, rc.right - rc.left - 104.0, 18.0), if row.is_online { &b.text_sec } else { &b.text_ter });
    d2d::draw_chevron_right(rt, rc.right - 18.0, rc.top + 28.0, &b.text_ter);
}

fn draw_button_d2d(
    rt: &HwndRenderTarget,
    shared: &SharedD2d,
    b: &RtBrushes,
    btn: &HitButton,
    hovered: bool,
    pressed: bool,
    focused: bool,
) {
    if let BtnStyle::Toggle { on } = btn.style {
        let rc = &btn.rect;
        let rr = D2dRoundedRect { rect: *rc, radius_x: 11.0, radius_y: 11.0 };
        rt.fill_rounded_rect(&rr, if on { &b.online_track } else { &b.surface3 });
        rt.draw_rounded_rect(
            &rr,
            if focused { &b.text_pri } else if on { &b.online_border_muted } else if hovered { &b.strong } else { &b.border },
            if focused { 1.4 } else { 1.0 },
            None,
        );
        let cx = if on { rc.right - 11.0 } else { rc.left + 11.0 };
        let cy = (rc.top + rc.bottom) * 0.5;
        rt.fill_ellipse(&D2dEllipse { center_x: cx, center_y: cy, radius_x: 7.5, radius_y: 7.5 }, &b.text_pri);
        return;
    }

    if matches!(btn.style, BtnStyle::CloseX) {
        if hovered {
            let bg = D2dRoundedRect { rect: btn.rect, radius_x: BTN_R, radius_y: BTN_R };
            rt.fill_rounded_rect(&bg, &b.surface3);
        }
        let cx = (btn.rect.left + btn.rect.right) * 0.5;
        let cy = (btn.rect.top + btn.rect.bottom) * 0.5;
        d2d::draw_close_x(rt, cx, cy, if hovered { &b.text_pri } else { &b.text_sec });
        return;
    }

    let (bg, border, text_br, radius, fmt) = match btn.style {
        BtnStyle::Primary => (
            if pressed { &b.pri_press } else if hovered { &b.pri_hover } else { &b.text_pri },
            if focused { Some(&b.strong) } else { None },
            &b.canvas,
            PRI_R,
            &shared.f_body_center,
        ),
        BtnStyle::Secondary => (
            if hovered || pressed { &b.surface3 } else { &b.surface2 },
            Some(if focused { &b.text_pri } else { &b.strong }),
            &b.text_pri,
            BTN_R,
            &shared.f_body_center,
        ),
        BtnStyle::QuietPill => (
            if hovered || pressed { &b.surface3 } else { &b.surface2 },
            Some(if focused { &b.text_pri } else { &b.border }),
            &b.text_pri,
            BTN_R,
            &shared.f_small_center,
        ),
        BtnStyle::QuietDestructive => (
            if hovered || pressed { &b.surface3 } else { &b.surface2 },
            Some(if focused { &b.text_pri } else { &b.border }),
            &b.destructive,
            BTN_R,
            &shared.f_body_center,
        ),
        BtnStyle::DeviceRow { .. } | BtnStyle::PickerRow { .. } | BtnStyle::Toggle { .. } | BtnStyle::CloseX => unreachable!(),
    };
    let rr = D2dRoundedRect { rect: btn.rect, radius_x: radius, radius_y: radius };
    rt.fill_rounded_rect(&rr, bg);
    if let Some(br) = border {
        rt.draw_rounded_rect(&rr, br, if focused { 1.4 } else { 1.0 }, None);
    }
    rt.draw_text(&btn.label, fmt, &btn.rect, text_br);
}

fn wide(s: &str) -> Vec<u16> {
    s.encode_utf16().chain(std::iter::once(0)).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn short_folder_label_formats_cleanly() {
        assert_eq!(short_folder_label(r"C:\Users\me\Downloads\DropIT"), r"Downloads\DropIT");
        assert_eq!(short_folder_label(r"C:\Users\me\Downloads\DropIT\"), r"Downloads\DropIT");
        assert_eq!(short_folder_label(r"D:\"), "D:");
    }

    #[test]
    fn drop_target_row_hit_test_matches_device_rows() {
        let m = MainViewModel {
            alias: "PC".into(),
            status: "Ready".into(),
            is_paused: false,
            is_sending: false,
            send_progress: None,
            receive_folder: r"C:\Downloads\DropIT".into(),
            start_with_windows: true,
            explorer_menu: true,
            pin: "123456".into(),
            pin_revealed: false,
            own_fp8: "12345678".into(),
            devices: vec![
                DeviceRowModel { fingerprint: "AA".repeat(32), alias: "Phone".into(), is_trusted_mtls: true, is_online: true, is_checking: false },
                DeviceRowModel { fingerprint: "BB".repeat(32), alias: "TCL TV".into(), is_trusted_mtls: true, is_online: false, is_checking: false },
            ],
            notice: None,
            detail_device: None,
            confirm_forget: None,
            confirm_regen_pin: false,
            device_picker: None,
        };
        let btns = layout_main_buttons(&m);
        let first = btns.iter().find(|b| matches!(b.id, ButtonId::DeviceDetails(_))).unwrap();
        assert_eq!(
            hit_test_device_row(&btns, first.rect.left + 20.0, first.rect.top + 20.0),
            Some("AA".repeat(32))
        );
        assert_eq!(hit_test_device_row(&btns, 10.0, 10.0), None);
    }

    #[test]
    fn ui_lifecycle_destroys_resources_when_both_windows_closed() {
        let mut lc = UiLifecycle::default();
        assert!(!lc.resources_live);
        lc.on_open_main();
        assert!(lc.resources_live);
        lc.on_open_pair();
        assert!(!lc.on_close_main());
        assert!(lc.resources_live);
        assert!(lc.on_close_pair());
        assert!(!lc.resources_live);
    }

    #[test]
    fn device_picker_layout_has_no_ips_and_supports_cancel() {
        let m = MainViewModel {
            alias: "Laptop".into(),
            status: "Ready".into(),
            is_paused: false,
            is_sending: false,
            send_progress: None,
            receive_folder: r"C:\Downloads\DropIT".into(),
            start_with_windows: true,
            explorer_menu: true,
            pin: "123456".into(),
            pin_revealed: false,
            own_fp8: "12345678".into(),
            devices: Vec::new(),
            notice: None,
            detail_device: None,
            confirm_forget: None,
            confirm_regen_pin: false,
            device_picker: Some(DevicePickerView {
                title: "Send 1 file".into(),
                rows: vec![PickerRowModel { index: 0, alias: "Phone".into(), subtitle: "Online · Paired securely".into(), is_online: true }],
            }),
        };
        let btns = layout_main_buttons(&m);
        assert!(btns.iter().any(|b| matches!(b.id, ButtonId::PickerRow(0))));
        assert!(btns.iter().any(|b| matches!(b.id, ButtonId::PickerCancel)));
        assert!(!btns.iter().any(|b| b.label.contains("192.168")));
    }

    #[test]
    fn main_layout_fits_inside_window_bounds() {
        let m = MainViewModel {
            alias: "Laptop".into(),
            status: "Ready".into(),
            is_paused: false,
            is_sending: false,
            send_progress: None,
            receive_folder: r"C:\Downloads\DropIT".into(),
            start_with_windows: true,
            explorer_menu: true,
            pin: "123456".into(),
            pin_revealed: true,
            own_fp8: "12345678".into(),
            devices: vec![
                DeviceRowModel { fingerprint: "AA".repeat(32), alias: "Phone".into(), is_trusted_mtls: true, is_online: true, is_checking: false },
                DeviceRowModel { fingerprint: "BB".repeat(32), alias: "TV".into(), is_trusted_mtls: true, is_online: true, is_checking: false },
                DeviceRowModel { fingerprint: "CC".repeat(32), alias: "Tablet".into(), is_trusted_mtls: false, is_online: false, is_checking: false },
            ],
            notice: Some("Short status notice.".into()),
            detail_device: None,
            confirm_forget: None,
            confirm_regen_pin: false,
            device_picker: None,
        };
        let btns = layout_main_buttons(&m);
        let h = compute_main_height(&m);
        for b in btns {
            assert!(b.rect.left >= 0.0 && b.rect.right <= MAIN_W, "button {} exceeds width", b.label);
            assert!(b.rect.top >= 0.0 && b.rect.bottom <= h, "button {} exceeds height ({} > {})", b.label, b.rect.bottom, h);
        }
    }

    #[test]
    fn ui_refcell_try_borrow_never_panics_on_reentrancy() {
        let cell: RefCell<Option<u32>> = RefCell::new(Some(1));
        {
            let _outer = cell.try_borrow_mut().unwrap();
            assert!(cell.try_borrow_mut().is_err());
            assert!(cell.try_borrow().is_err());
        }
        assert_eq!(*cell.try_borrow().unwrap(), Some(1));
        assert_eq!(cell.try_borrow_mut().unwrap().take(), Some(1));
        assert!(cell.try_borrow().unwrap().is_none());
    }

    #[test]
    fn header_pill_never_clips_sending_or_receiving() {
        let (lbl, w) = header_pill_label_and_width("Sending 1/5 video.mp4 (42%) · 4.1 MB/s");
        assert_eq!(lbl, "Sending");
        assert!(w >= 90.0);
        let (lbl2, w2) = header_pill_label_and_width("Receiving...");
        assert_eq!(lbl2, "Receiving");
        assert!(w2 >= 96.0);
        // Right edge stays clear of close X, left edge stays clear of alias subtitle (ends at 269).
        assert!(MAIN_W - 56.0 - w2 >= 270.0);
        assert_eq!(header_pill_label_and_width("Ready"), ("Ready", 78.0));
        assert_eq!(header_pill_label_and_width("Paused"), ("Paused", 82.0));
    }

    #[test]
    fn sending_progress_card_layout_fits_inside_window_bounds() {
        let base = MainViewModel {
            alias: "Laptop".into(),
            status: "Sending to Phone".into(),
            is_paused: false,
            is_sending: true,
            send_progress: None,
            receive_folder: r"C:\Downloads\DropIT".into(),
            start_with_windows: true,
            explorer_menu: true,
            pin: "123456".into(),
            pin_revealed: false,
            own_fp8: "12345678".into(),
            devices: vec![
                DeviceRowModel { fingerprint: "AA".repeat(32), alias: "Phone".into(), is_trusted_mtls: true, is_online: true, is_checking: false },
            ],
            notice: None,
            detail_device: None,
            confirm_forget: None,
            confirm_regen_pin: false,
            device_picker: None,
        };
        let mut with_prog = base.clone();
        with_prog.send_progress = Some(SendProgressView {
            target_alias: "Phone".into(),
            file_label: "1 of 3 · movie.mp4".into(),
            percent: 42,
            transferred_label: "42.0 MB / 100.0 MB".into(),
            speed_label: "4.1 MB/s".into(),
        });
        let h_base = compute_main_height(&base);
        let h_prog = compute_main_height(&with_prog);
        assert!((h_prog - h_base - (PROG_CARD_H + 12.0)).abs() < 0.01);
        let btns = layout_main_buttons(&with_prog);
        let cancel_btn = btns.iter().find(|b| matches!(b.id, ButtonId::PrimarySend)).unwrap();
        assert_eq!(cancel_btn.label, "Cancel send");
        assert!(cancel_btn.rect.top >= CONTENT_TOP + PROG_CARD_H);
        for b in btns {
            assert!(b.rect.left >= 0.0 && b.rect.right <= MAIN_W);
            assert!(b.rect.top >= 0.0 && b.rect.bottom <= h_prog);
        }
    }

    #[test]
    fn regen_pin_confirm_defaults_focus_to_cancel_and_fits_bounds() {
        let m = MainViewModel {
            alias: "Laptop".into(),
            status: "Ready".into(),
            is_paused: false,
            is_sending: false,
            send_progress: None,
            receive_folder: r"C:\Downloads\DropIT".into(),
            start_with_windows: true,
            explorer_menu: true,
            pin: "123456".into(),
            pin_revealed: false,
            own_fp8: "12345678".into(),
            devices: Vec::new(),
            notice: None,
            detail_device: None,
            confirm_forget: None,
            confirm_regen_pin: true,
            device_picker: None,
        };
        let btns = layout_main_buttons(&m);
        let h = compute_main_height(&m);
        let first_focusable = btns.iter().find(|b| b.focusable).unwrap();
        assert_eq!(first_focusable.id, ButtonId::RegenPinCancel);
        assert_eq!(first_focusable.label, "Cancel");
        let confirm = btns.iter().find(|b| b.id == ButtonId::RegenPinConfirm).unwrap();
        assert_eq!(confirm.label, "Regenerate PIN");
        assert!(folder_card_rect(&m).is_none());
        for b in btns {
            assert!(b.rect.left >= 0.0 && b.rect.right <= MAIN_W);
            assert!(b.rect.top >= 0.0 && b.rect.bottom <= h);
        }
    }

    #[test]
    fn dpi_guard_rejects_zero_and_out_of_range() {
        assert!(!is_valid_dpi(0));
        assert!(!is_valid_dpi(12));
        assert!(!is_valid_dpi(2000));
        assert!(is_valid_dpi(96));
        assert!(is_valid_dpi(144));
        assert!(is_valid_dpi(192));
    }

    #[test]
    fn d2d_recreate_retry_is_capped() {
        let mut retries = 0u8;
        assert!(should_retry_d2d_recreate(&mut retries));
        assert!(should_retry_d2d_recreate(&mut retries));
        assert!(should_retry_d2d_recreate(&mut retries));
        assert!(!should_retry_d2d_recreate(&mut retries));
        assert!(!should_retry_d2d_recreate(&mut retries));
    }
}
