//! Zero-dependency Direct2D + DirectWrite + Per-Monitor DPI V2 bindings.
//! Every COM interface is wrapped in `ComPtr<T>` so `Release()` always runs on drop.
//! Vtable slot indices verified against Windows SDK 10.0.28000.0 `d2d1.h` / `dwrite.h`.

use std::ffi::c_void;
use std::ptr;

use windows_sys::Win32::Foundation::HWND;
use windows_sys::Win32::Graphics::Gdi::{GetDC, GetDeviceCaps, LOGPIXELSY, ReleaseDC};
use windows_sys::Win32::System::LibraryLoader::{GetModuleHandleW, GetProcAddress};

pub const D2DERR_RECREATE_TARGET: i32 = 0x8899_000Cu32 as i32;
pub const D2D1_ANTIALIAS_MODE_PER_PRIMITIVE: u32 = 0;
pub const D2D1_TEXT_ANTIALIAS_MODE_CLEARTYPE: u32 = 1;
pub const D2D1_DRAW_TEXT_OPTIONS_CLIP: u32 = 2;

pub const DWRITE_TEXT_ALIGNMENT_LEADING: u32 = 0;
pub const DWRITE_TEXT_ALIGNMENT_TRAILING: u32 = 1;
pub const DWRITE_TEXT_ALIGNMENT_CENTER: u32 = 2;
pub const DWRITE_PARAGRAPH_ALIGNMENT_NEAR: u32 = 0;
pub const DWRITE_PARAGRAPH_ALIGNMENT_CENTER: u32 = 2;
pub const DWRITE_WORD_WRAPPING_WRAP: u32 = 0;
pub const DWRITE_WORD_WRAPPING_NO_WRAP: u32 = 1;
pub const DWRITE_TRIMMING_GRANULARITY_CHARACTER: u32 = 1;

pub const DWRITE_FONT_WEIGHT_REGULAR: u32 = 400;
pub const DWRITE_FONT_WEIGHT_MEDIUM: u32 = 500;
pub const DWRITE_FONT_WEIGHT_SEMI_BOLD: u32 = 600;
pub const DWRITE_FONT_STYLE_NORMAL: u32 = 0;
pub const DWRITE_FONT_STRETCH_NORMAL: u32 = 5;

#[repr(C)]
#[derive(Clone, Copy)]
pub struct Guid {
    pub data1: u32,
    pub data2: u16,
    pub data3: u16,
    pub data4: [u8; 8],
}

// 06152247-6f50-465a-9245-118bfd3b6007
const IID_ID2D1_FACTORY: Guid = Guid {
    data1: 0x0615_2247,
    data2: 0x6f50,
    data3: 0x465a,
    data4: [0x92, 0x45, 0x11, 0x8b, 0xfd, 0x3b, 0x60, 0x07],
};
// b859ee5a-d838-4b5b-a2e8-1adc7d93db48
const IID_IDWRITE_FACTORY: Guid = Guid {
    data1: 0xb859_ee5a,
    data2: 0xd838,
    data3: 0x4b5b,
    data4: [0xa2, 0xe8, 0x1a, 0xdc, 0x7d, 0x93, 0xdb, 0x48],
};

#[link(name = "d2d1")]
unsafe extern "system" {
    fn D2D1CreateFactory(
        factory_type: u32,
        riid: *const Guid,
        p_factory_options: *const c_void,
        pp_ifactory: *mut *mut c_void,
    ) -> i32;
}

#[link(name = "dwrite")]
unsafe extern "system" {
    fn DWriteCreateFactory(
        factory_type: u32,
        iid: *const Guid,
        factory: *mut *mut c_void,
    ) -> i32;
}

/// Safe owning COM pointer: releases automatically on `Drop`.
pub struct ComPtr(*mut c_void);

impl ComPtr {
    pub fn from_raw(ptr: *mut c_void) -> Option<Self> {
        if ptr.is_null() {
            None
        } else {
            Some(Self(ptr))
        }
    }

    pub fn as_ptr(&self) -> *mut c_void {
        self.0
    }

    unsafe fn vtbl(&self, slot: usize) -> *mut c_void {
        unsafe {
            let vtbl_ptr = *(self.0 as *const *const *mut c_void);
            *vtbl_ptr.add(slot)
        }
    }
}

impl Drop for ComPtr {
    fn drop(&mut self) {
        if !self.0.is_null() {
            unsafe {
                let release: unsafe extern "system" fn(*mut c_void) -> u32 =
                    std::mem::transmute(self.vtbl(2));
                release(self.0);
            }
            self.0 = ptr::null_mut();
        }
    }
}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct D2dColorF {
    pub r: f32,
    pub g: f32,
    pub b: f32,
    pub a: f32,
}

impl D2dColorF {
    pub const fn hex(rgb: u32, a: f32) -> Self {
        Self {
            r: ((rgb >> 16) & 0xFF) as f32 / 255.0,
            g: ((rgb >> 8) & 0xFF) as f32 / 255.0,
            b: (rgb & 0xFF) as f32 / 255.0,
            a,
        }
    }
}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct D2dRectF {
    pub left: f32,
    pub top: f32,
    pub right: f32,
    pub bottom: f32,
}

impl D2dRectF {
    pub const fn new(x: f32, y: f32, w: f32, h: f32) -> Self {
        Self {
            left: x,
            top: y,
            right: x + w,
            bottom: y + h,
        }
    }
}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct D2dRoundedRect {
    pub rect: D2dRectF,
    pub radius_x: f32,
    pub radius_y: f32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct D2dEllipse {
    pub center_x: f32,
    pub center_y: f32,
    pub radius_x: f32,
    pub radius_y: f32,
}

#[repr(C)]
struct D2dPixelFormat {
    format: u32,
    alpha_mode: u32,
}

#[repr(C)]
struct D2dRenderTargetProps {
    rt_type: u32,
    pixel_format: D2dPixelFormat,
    dpi_x: f32,
    dpi_y: f32,
    usage: u32,
    min_level: u32,
}

#[repr(C)]
struct D2dHwndRenderTargetProps {
    hwnd: HWND,
    pixel_width: u32,
    pixel_height: u32,
    present_options: u32,
}

#[repr(C)]
struct D2dStrokeStyleProps {
    start_cap: u32,
    end_cap: u32,
    dash_cap: u32,
    line_join: u32,
    miter_limit: f32,
    dash_style: u32,
    dash_offset: f32,
}

#[repr(C)]
struct DWriteTrimming {
    granularity: u32,
    delimiter: u32,
    delimiter_count: u32,
}

/// Packs two `f32` values into one 64-bit integer register matching MSVC x64 `D2D1_POINT_2F` ABI.
#[inline]
fn pack_pt(x: f32, y: f32) -> u64 {
    (x.to_bits() as u64) | ((y.to_bits() as u64) << 32)
}

/// Enables Per-Monitor DPI Awareness V2 at process startup (safe fallback on older Windows).
pub fn enable_per_monitor_dpi_v2() {
    unsafe {
        let user32 = GetModuleHandleW(wide("user32.dll").as_ptr());
        if user32.is_null() {
            return;
        }
        if let Some(proc_fn) =
            GetProcAddress(user32, c"SetProcessDpiAwarenessContext".as_ptr() as *const u8)
        {
            let set_ctx: unsafe extern "system" fn(isize) -> i32 = std::mem::transmute(proc_fn);
            // DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2 = -4
            let _ = set_ctx(-4isize);
        }
    }
}

/// Returns DPI for `hwnd` using `GetDpiForWindow` (Per-Monitor V2) or system fallback.
pub fn dpi_for_window(hwnd: HWND) -> u32 {
    unsafe {
        if !hwnd.is_null() {
            let user32 = GetModuleHandleW(wide("user32.dll").as_ptr());
            if !user32.is_null()
                && let Some(proc_fn) =
                    GetProcAddress(user32, c"GetDpiForWindow".as_ptr() as *const u8)
            {
                let get_dpi: unsafe extern "system" fn(HWND) -> u32 = std::mem::transmute(proc_fn);
                let d = get_dpi(hwnd);
                if d >= 72 {
                    return d;
                }
            }
        }
        let hdc = GetDC(ptr::null_mut());
        if hdc.is_null() {
            return 96;
        }
        let d = GetDeviceCaps(hdc, LOGPIXELSY as i32);
        ReleaseDC(ptr::null_mut(), hdc);
        if d >= 72 { d as u32 } else { 96 }
    }
}

pub struct D2dFactory(ComPtr);
pub struct DWriteFactory(ComPtr);
pub struct HwndRenderTarget(ComPtr);
pub struct SolidBrush(ComPtr);
pub struct StrokeStyle(ComPtr);
pub struct TextFormat(ComPtr);

impl D2dFactory {
    pub fn create() -> Result<Self, String> {
        let mut raw: *mut c_void = ptr::null_mut();
        // D2D1_FACTORY_TYPE_SINGLE_THREADED = 0
        let hr = unsafe { D2D1CreateFactory(0, &IID_ID2D1_FACTORY, ptr::null(), &mut raw) };
        if hr < 0 {
            return Err(format!("D2D1CreateFactory failed: 0x{hr:08X}"));
        }
        ComPtr::from_raw(raw)
            .map(Self)
            .ok_or_else(|| "D2D1CreateFactory returned null".to_string())
    }

    pub fn create_dashed_stroke(&self) -> Option<StrokeStyle> {
        let props = D2dStrokeStyleProps {
            start_cap: 2, // ROUND
            end_cap: 2,
            dash_cap: 2,
            line_join: 2, // ROUND
            miter_limit: 10.0,
            dash_style: 5, // CUSTOM
            dash_offset: 0.0,
        };
        let dashes: [f32; 2] = [5.0, 4.0];
        let mut raw: *mut c_void = ptr::null_mut();
        let hr = unsafe {
            let fn_ptr: unsafe extern "system" fn(
                *mut c_void,
                *const D2dStrokeStyleProps,
                *const f32,
                u32,
                *mut *mut c_void,
            ) -> i32 = std::mem::transmute(self.0.vtbl(11));
            fn_ptr(self.0.as_ptr(), &props, dashes.as_ptr(), dashes.len() as u32, &mut raw)
        };
        if hr >= 0 {
            ComPtr::from_raw(raw).map(StrokeStyle)
        } else {
            None
        }
    }

    pub fn create_hwnd_target(
        &self,
        hwnd: HWND,
        pixel_w: u32,
        pixel_h: u32,
        dpi: u32,
    ) -> Result<HwndRenderTarget, String> {
        let rt_props = D2dRenderTargetProps {
            rt_type: 0, // DEFAULT (hardware with WARP fallback)
            pixel_format: D2dPixelFormat {
                format: 0,     // DXGI_FORMAT_UNKNOWN
                alpha_mode: 0, // UNKNOWN
            },
            dpi_x: dpi as f32,
            dpi_y: dpi as f32,
            usage: 0,
            min_level: 0,
        };
        let hwnd_props = D2dHwndRenderTargetProps {
            hwnd,
            pixel_width: pixel_w.max(1),
            pixel_height: pixel_h.max(1),
            present_options: 0,
        };
        let mut raw: *mut c_void = ptr::null_mut();
        let hr = unsafe {
            let fn_ptr: unsafe extern "system" fn(
                *mut c_void,
                *const D2dRenderTargetProps,
                *const D2dHwndRenderTargetProps,
                *mut *mut c_void,
            ) -> i32 = std::mem::transmute(self.0.vtbl(14));
            fn_ptr(self.0.as_ptr(), &rt_props, &hwnd_props, &mut raw)
        };
        if hr < 0 {
            return Err(format!("CreateHwndRenderTarget failed: 0x{hr:08X}"));
        }
        let target = ComPtr::from_raw(raw)
            .map(HwndRenderTarget)
            .ok_or_else(|| "CreateHwndRenderTarget returned null".to_string())?;
        target.set_antialias(D2D1_ANTIALIAS_MODE_PER_PRIMITIVE);
        target.set_text_antialias(D2D1_TEXT_ANTIALIAS_MODE_CLEARTYPE);
        Ok(target)
    }
}

impl HwndRenderTarget {
    pub fn create_brush(&self, color: D2dColorF) -> Result<SolidBrush, String> {
        let mut raw: *mut c_void = ptr::null_mut();
        let hr = unsafe {
            let fn_ptr: unsafe extern "system" fn(
                *mut c_void,
                *const D2dColorF,
                *const c_void,
                *mut *mut c_void,
            ) -> i32 = std::mem::transmute(self.0.vtbl(8));
            fn_ptr(self.0.as_ptr(), &color, ptr::null(), &mut raw)
        };
        if hr < 0 {
            return Err(format!("CreateSolidColorBrush failed: 0x{hr:08X}"));
        }
        ComPtr::from_raw(raw)
            .map(SolidBrush)
            .ok_or_else(|| "CreateSolidColorBrush returned null".to_string())
    }

    pub fn set_antialias(&self, mode: u32) {
        unsafe {
            let fn_ptr: unsafe extern "system" fn(*mut c_void, u32) =
                std::mem::transmute(self.0.vtbl(32));
            fn_ptr(self.0.as_ptr(), mode);
        }
    }

    pub fn set_text_antialias(&self, mode: u32) {
        unsafe {
            let fn_ptr: unsafe extern "system" fn(*mut c_void, u32) =
                std::mem::transmute(self.0.vtbl(34));
            fn_ptr(self.0.as_ptr(), mode);
        }
    }

    pub fn set_dpi(&self, dpi: f32) {
        unsafe {
            let fn_ptr: unsafe extern "system" fn(*mut c_void, f32, f32) =
                std::mem::transmute(self.0.vtbl(51));
            fn_ptr(self.0.as_ptr(), dpi, dpi);
        }
    }

    pub fn resize(&self, pixel_w: u32, pixel_h: u32) -> i32 {
        let packed_size = (pixel_w.max(1) as u64) | ((pixel_h.max(1) as u64) << 32);
        unsafe {
            let fn_ptr: unsafe extern "system" fn(*mut c_void, *const u64) -> i32 =
                std::mem::transmute(self.0.vtbl(58));
            fn_ptr(self.0.as_ptr(), &packed_size)
        }
    }

    pub fn begin_draw(&self) {
        unsafe {
            let fn_ptr: unsafe extern "system" fn(*mut c_void) =
                std::mem::transmute(self.0.vtbl(48));
            fn_ptr(self.0.as_ptr());
        }
    }

    pub fn end_draw(&self) -> i32 {
        let mut tag1: u64 = 0;
        let mut tag2: u64 = 0;
        unsafe {
            let fn_ptr: unsafe extern "system" fn(*mut c_void, *mut u64, *mut u64) -> i32 =
                std::mem::transmute(self.0.vtbl(49));
            fn_ptr(self.0.as_ptr(), &mut tag1, &mut tag2)
        }
    }

    pub fn clear(&self, color: D2dColorF) {
        unsafe {
            let fn_ptr: unsafe extern "system" fn(*mut c_void, *const D2dColorF) =
                std::mem::transmute(self.0.vtbl(47));
            fn_ptr(self.0.as_ptr(), &color);
        }
    }

    pub fn draw_line(
        &self,
        x0: f32,
        y0: f32,
        x1: f32,
        y1: f32,
        brush: &SolidBrush,
        width: f32,
        style: Option<&StrokeStyle>,
    ) {
        let s_ptr = style.map(|s| s.0.as_ptr()).unwrap_or(ptr::null_mut());
        unsafe {
            let fn_ptr: unsafe extern "system" fn(
                *mut c_void,
                u64,
                u64,
                *mut c_void,
                f32,
                *mut c_void,
            ) = std::mem::transmute(self.0.vtbl(15));
            fn_ptr(
                self.0.as_ptr(),
                pack_pt(x0, y0),
                pack_pt(x1, y1),
                brush.0.as_ptr(),
                width,
                s_ptr,
            );
        }
    }

    pub fn fill_rounded_rect(&self, rect: &D2dRoundedRect, brush: &SolidBrush) {
        unsafe {
            let fn_ptr: unsafe extern "system" fn(
                *mut c_void,
                *const D2dRoundedRect,
                *mut c_void,
            ) = std::mem::transmute(self.0.vtbl(19));
            fn_ptr(self.0.as_ptr(), rect, brush.0.as_ptr());
        }
    }

    pub fn draw_rounded_rect(
        &self,
        rect: &D2dRoundedRect,
        brush: &SolidBrush,
        width: f32,
        style: Option<&StrokeStyle>,
    ) {
        let s_ptr = style.map(|s| s.0.as_ptr()).unwrap_or(ptr::null_mut());
        unsafe {
            let fn_ptr: unsafe extern "system" fn(
                *mut c_void,
                *const D2dRoundedRect,
                *mut c_void,
                f32,
                *mut c_void,
            ) = std::mem::transmute(self.0.vtbl(18));
            fn_ptr(self.0.as_ptr(), rect, brush.0.as_ptr(), width, s_ptr);
        }
    }

    pub fn fill_ellipse(&self, ellipse: &D2dEllipse, brush: &SolidBrush) {
        unsafe {
            let fn_ptr: unsafe extern "system" fn(*mut c_void, *const D2dEllipse, *mut c_void) =
                std::mem::transmute(self.0.vtbl(21));
            fn_ptr(self.0.as_ptr(), ellipse, brush.0.as_ptr());
        }
    }

    pub fn draw_ellipse(&self, ellipse: &D2dEllipse, brush: &SolidBrush, width: f32) {
        unsafe {
            let fn_ptr: unsafe extern "system" fn(
                *mut c_void,
                *const D2dEllipse,
                *mut c_void,
                f32,
                *mut c_void,
            ) = std::mem::transmute(self.0.vtbl(20));
            fn_ptr(self.0.as_ptr(), ellipse, brush.0.as_ptr(), width, ptr::null_mut());
        }
    }

    pub fn draw_text(&self, text: &str, format: &TextFormat, rect: &D2dRectF, brush: &SolidBrush) {
        let utf16: Vec<u16> = text.encode_utf16().collect();
        unsafe {
            let fn_ptr: unsafe extern "system" fn(
                *mut c_void,
                *const u16,
                u32,
                *mut c_void,
                *const D2dRectF,
                *mut c_void,
                u32,
                u32,
            ) = std::mem::transmute(self.0.vtbl(27));
            fn_ptr(
                self.0.as_ptr(),
                utf16.as_ptr(),
                utf16.len() as u32,
                format.0.as_ptr(),
                rect,
                brush.0.as_ptr(),
                D2D1_DRAW_TEXT_OPTIONS_CLIP,
                0, // DWRITE_MEASURING_MODE_NATURAL
            );
        }
    }
}

impl DWriteFactory {
    pub fn create() -> Result<Self, String> {
        let mut raw: *mut c_void = ptr::null_mut();
        // DWRITE_FACTORY_TYPE_SHARED = 0
        let hr = unsafe { DWriteCreateFactory(0, &IID_IDWRITE_FACTORY, &mut raw) };
        if hr < 0 {
            return Err(format!("DWriteCreateFactory failed: 0x{hr:08X}"));
        }
        ComPtr::from_raw(raw)
            .map(Self)
            .ok_or_else(|| "DWriteCreateFactory returned null".to_string())
    }

    /// Prefers `"Segoe UI Variable Text"` (Windows 11) and falls back cleanly to `"Segoe UI"`.
    pub fn preferred_ui_font(&self) -> &'static str {
        let mut coll_raw: *mut c_void = ptr::null_mut();
        let hr = unsafe {
            let fn_ptr: unsafe extern "system" fn(
                *mut c_void,
                *mut *mut c_void,
                i32,
            ) -> i32 = std::mem::transmute(self.0.vtbl(3));
            fn_ptr(self.0.as_ptr(), &mut coll_raw, 0)
        };
        if hr >= 0
            && let Some(coll) = ComPtr::from_raw(coll_raw)
        {
            let name = wide("Segoe UI Variable Text");
            let mut idx: u32 = 0;
            let mut exists: i32 = 0;
            let ok = unsafe {
                let find_fn: unsafe extern "system" fn(
                    *mut c_void,
                    *const u16,
                    *mut u32,
                    *mut i32,
                ) -> i32 = std::mem::transmute(coll.vtbl(5));
                find_fn(coll.as_ptr(), name.as_ptr(), &mut idx, &mut exists)
            };
            if ok >= 0 && exists != 0 {
                return "Segoe UI Variable Text";
            }
        }
        "Segoe UI"
    }

    pub fn create_format(
        &self,
        family: &str,
        size_dip: f32,
        weight: u32,
        h_align: u32,
        v_align: u32,
        wrap: bool,
    ) -> Result<TextFormat, String> {
        let fam_w = wide(family);
        let locale_w = wide("en-US");
        let mut raw: *mut c_void = ptr::null_mut();
        let hr = unsafe {
            let fn_ptr: unsafe extern "system" fn(
                *mut c_void,
                *const u16,
                *mut c_void,
                u32,
                u32,
                u32,
                f32,
                *const u16,
                *mut *mut c_void,
            ) -> i32 = std::mem::transmute(self.0.vtbl(15));
            fn_ptr(
                self.0.as_ptr(),
                fam_w.as_ptr(),
                ptr::null_mut(),
                weight,
                DWRITE_FONT_STYLE_NORMAL,
                DWRITE_FONT_STRETCH_NORMAL,
                size_dip,
                locale_w.as_ptr(),
                &mut raw,
            )
        };
        if hr < 0 {
            return Err(format!("CreateTextFormat({family}) failed: 0x{hr:08X}"));
        }
        let fmt = ComPtr::from_raw(raw)
            .map(TextFormat)
            .ok_or_else(|| "CreateTextFormat returned null".to_string())?;
        fmt.set_alignment(h_align, v_align);
        fmt.set_wrapping(if wrap {
            DWRITE_WORD_WRAPPING_WRAP
        } else {
            DWRITE_WORD_WRAPPING_NO_WRAP
        });
        if !wrap && let Some(sign) = self.create_ellipsis_sign(&fmt) {
            fmt.set_trimming(&sign);
        }
        Ok(fmt)
    }

    fn create_ellipsis_sign(&self, fmt: &TextFormat) -> Option<ComPtr> {
        let mut raw: *mut c_void = ptr::null_mut();
        let hr = unsafe {
            let fn_ptr: unsafe extern "system" fn(
                *mut c_void,
                *mut c_void,
                *mut *mut c_void,
            ) -> i32 = std::mem::transmute(self.0.vtbl(20));
            fn_ptr(self.0.as_ptr(), fmt.0.as_ptr(), &mut raw)
        };
        if hr >= 0 { ComPtr::from_raw(raw) } else { None }
    }
}

impl TextFormat {
    pub fn set_alignment(&self, h_align: u32, v_align: u32) {
        unsafe {
            let h_fn: unsafe extern "system" fn(*mut c_void, u32) -> i32 =
                std::mem::transmute(self.0.vtbl(3));
            let _ = h_fn(self.0.as_ptr(), h_align);
            let v_fn: unsafe extern "system" fn(*mut c_void, u32) -> i32 =
                std::mem::transmute(self.0.vtbl(4));
            let _ = v_fn(self.0.as_ptr(), v_align);
        }
    }

    pub fn set_wrapping(&self, wrap: u32) {
        unsafe {
            let w_fn: unsafe extern "system" fn(*mut c_void, u32) -> i32 =
                std::mem::transmute(self.0.vtbl(5));
            let _ = w_fn(self.0.as_ptr(), wrap);
        }
    }

    pub fn set_trimming(&self, sign: &ComPtr) {
        let opts = DWriteTrimming {
            granularity: DWRITE_TRIMMING_GRANULARITY_CHARACTER,
            delimiter: 0,
            delimiter_count: 0,
        };
        unsafe {
            let t_fn: unsafe extern "system" fn(
                *mut c_void,
                *const DWriteTrimming,
                *mut c_void,
            ) -> i32 = std::mem::transmute(self.0.vtbl(9));
            let _ = t_fn(self.0.as_ptr(), &opts, sign.as_ptr());
        }
    }
}

// --- Crisp vector icon helpers (Direct2D primitives, sharp at every DPI) ---

/// Draws the CircleDrop logo mark: circle ring with downward drop arrow.
pub fn draw_logo_mark(rt: &HwndRenderTarget, cx: f32, cy: f32, r: f32, brush: &SolidBrush) {
    rt.draw_ellipse(
        &D2dEllipse {
            center_x: cx,
            center_y: cy,
            radius_x: r,
            radius_y: r,
        },
        brush,
        1.6,
    );
    // Arrow shaft
    rt.draw_line(cx, cy - r * 0.45, cx, cy + r * 0.36, brush, 1.6, None);
    // Arrow head
    rt.draw_line(cx - r * 0.34, cy + r * 0.04, cx, cy + r * 0.38, brush, 1.6, None);
    rt.draw_line(cx + r * 0.34, cy + r * 0.04, cx, cy + r * 0.38, brush, 1.6, None);
}

/// Draws a crisp phone vector icon centered at `(cx, cy)`.
pub fn draw_phone_icon(rt: &HwndRenderTarget, cx: f32, cy: f32, brush: &SolidBrush) {
    let body = D2dRoundedRect {
        rect: D2dRectF::new(cx - 5.5, cy - 8.5, 11.0, 17.0),
        radius_x: 2.2,
        radius_y: 2.2,
    };
    rt.draw_rounded_rect(&body, brush, 1.35, None);
    rt.draw_line(cx - 2.0, cy + 5.8, cx + 2.0, cy + 5.8, brush, 1.35, None);
}

/// Draws a crisp TV vector icon centered at `(cx, cy)`.
pub fn draw_tv_icon(rt: &HwndRenderTarget, cx: f32, cy: f32, brush: &SolidBrush) {
    let screen = D2dRoundedRect {
        rect: D2dRectF::new(cx - 9.0, cy - 6.5, 18.0, 11.5),
        radius_x: 2.0,
        radius_y: 2.0,
    };
    rt.draw_rounded_rect(&screen, brush, 1.35, None);
    rt.draw_line(cx - 4.0, cy + 7.5, cx + 4.0, cy + 7.5, brush, 1.35, None);
    rt.draw_line(cx, cy + 5.0, cx, cy + 7.5, brush, 1.35, None);
}

/// Draws a crisp laptop vector icon centered at `(cx, cy)`.
pub fn draw_laptop_icon(rt: &HwndRenderTarget, cx: f32, cy: f32, brush: &SolidBrush) {
    let screen = D2dRoundedRect {
        rect: D2dRectF::new(cx - 7.5, cy - 6.0, 15.0, 10.0),
        radius_x: 1.6,
        radius_y: 1.6,
    };
    rt.draw_rounded_rect(&screen, brush, 1.35, None);
    rt.draw_line(cx - 9.5, cy + 6.0, cx + 9.5, cy + 6.0, brush, 1.5, None);
}

/// Draws a crisp right-pointing chevron centered at `(cx, cy)`.
pub fn draw_chevron_right(rt: &HwndRenderTarget, cx: f32, cy: f32, brush: &SolidBrush) {
    rt.draw_line(cx - 2.5, cy - 4.5, cx + 2.5, cy, brush, 1.5, None);
    rt.draw_line(cx + 2.5, cy, cx - 2.5, cy + 4.5, brush, 1.5, None);
}

/// Draws a crisp close `×` icon centered at `(cx, cy)`.
pub fn draw_close_x(rt: &HwndRenderTarget, cx: f32, cy: f32, brush: &SolidBrush) {
    rt.draw_line(cx - 4.5, cy - 4.5, cx + 4.5, cy + 4.5, brush, 1.5, None);
    rt.draw_line(cx + 4.5, cy - 4.5, cx - 4.5, cy + 4.5, brush, 1.5, None);
}

/// Picks the best device icon based on alias hint.
pub fn guess_device_kind(alias: &str) -> DeviceIconKind {
    let low = alias.to_ascii_lowercase();
    if low.contains("tv") || low.contains("tcl") || low.contains("bravia") || low.contains("shield") {
        DeviceIconKind::Tv
    } else if low.contains("pc") || low.contains("laptop") || low.contains("desktop") || low.contains("windows") || low.contains("mac") {
        DeviceIconKind::Laptop
    } else {
        DeviceIconKind::Phone
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum DeviceIconKind {
    Phone,
    Tv,
    Laptop,
}

fn wide(s: &str) -> Vec<u16> {
    s.encode_utf16().chain(std::iter::once(0)).collect()
}
