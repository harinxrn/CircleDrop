//! Zero-dependency OLE `IDropTarget` implementation for Explorer drag and drop.
//! Reads only `CF_HDROP` file paths (never loads file contents into RAM).
//! Vtable slot indices verified against Windows SDK 10.0.28000.0 `oleidl.h`.

use std::ffi::c_void;
use std::path::PathBuf;
use std::ptr;
use std::sync::atomic::{AtomicU32, Ordering};

use windows_sys::Win32::Foundation::{HWND, POINT};
use windows_sys::Win32::Graphics::Gdi::ScreenToClient;

use crate::d2d::Guid;

const S_OK: i32 = 0;
const E_NOINTERFACE: i32 = 0x8000_4002u32 as i32;
const E_POINTER: i32 = 0x8000_4003u32 as i32;
const DROPEFFECT_NONE: u32 = 0;
const DROPEFFECT_COPY: u32 = 1;
const CF_HDROP: u16 = 15;
const DVASPECT_CONTENT: u32 = 1;
const TYMED_HGLOBAL: u32 = 1;

// 00000000-0000-0000-C000-000000000046
const IID_IUNKNOWN: Guid = Guid {
    data1: 0x0000_0000,
    data2: 0x0000,
    data3: 0x0000,
    data4: [0xC0, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x46],
};
// 00000122-0000-0000-C000-000000000046
const IID_IDROP_TARGET: Guid = Guid {
    data1: 0x0000_0122,
    data2: 0x0000,
    data3: 0x0000,
    data4: [0xC0, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x46],
};

#[repr(C)]
struct FormatEtc {
    cf_format: u16,
    ptd: *mut c_void,
    dw_aspect: u32,
    lindex: i32,
    tymed: u32,
}

#[repr(C)]
struct StgMedium {
    tymed: u32,
    hglobal: *mut c_void,
    p_unk_for_release: *mut c_void,
}

#[link(name = "ole32")]
unsafe extern "system" {
    pub fn OleInitialize(pv_reserved: *const c_void) -> i32;
    pub fn OleUninitialize();
    fn RegisterDragDrop(hwnd: HWND, p_drop_target: *mut c_void) -> i32;
    fn RevokeDragDrop(hwnd: HWND) -> i32;
    fn ReleaseStgMedium(p_medium: *mut StgMedium);
}

#[link(name = "shell32")]
unsafe extern "system" {
    fn DragQueryFileW(hdrop: *mut c_void, i_file: u32, lpsz_file: *mut u16, cch: u32) -> u32;
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum DropOutcome {
    Files(Vec<PathBuf>),
    FoldersRejected,
    Empty,
}

/// Rejects folder drops cleanly with zero silent partial sends (paths only, no file reads).
pub fn classify_dropped_paths(paths: Vec<PathBuf>) -> DropOutcome {
    if paths.is_empty() {
        return DropOutcome::Empty;
    }
    if paths.iter().any(|p| p.is_dir()) {
        return DropOutcome::FoldersRejected;
    }
    let files: Vec<PathBuf> = paths.into_iter().filter(|p| p.is_file()).collect();
    if files.is_empty() {
        DropOutcome::Empty
    } else {
        DropOutcome::Files(files)
    }
}

pub trait DropCallbacks {
    fn on_drag_over(&mut self, client_x: i32, client_y: i32);
    fn on_drag_leave(&mut self);
    fn on_drop(&mut self, client_x: i32, client_y: i32, outcome: DropOutcome);
}

#[repr(C)]
struct DropTargetVtbl {
    query_interface: unsafe extern "system" fn(*mut DropTargetObj, *const Guid, *mut *mut c_void) -> i32,
    add_ref: unsafe extern "system" fn(*mut DropTargetObj) -> u32,
    release: unsafe extern "system" fn(*mut DropTargetObj) -> u32,
    drag_enter: unsafe extern "system" fn(*mut DropTargetObj, *mut c_void, u32, u64, *mut u32) -> i32,
    drag_over: unsafe extern "system" fn(*mut DropTargetObj, u32, u64, *mut u32) -> i32,
    drag_leave: unsafe extern "system" fn(*mut DropTargetObj) -> i32,
    drop: unsafe extern "system" fn(*mut DropTargetObj, *mut c_void, u32, u64, *mut u32) -> i32,
}

#[repr(C)]
struct DropTargetObj {
    vtbl: *const DropTargetVtbl,
    refs: AtomicU32,
    hwnd: HWND,
    accepting_drag: bool,
    callbacks: Box<dyn DropCallbacks>,
}

/// RAII guard guaranteeing `ReleaseStgMedium` runs exactly once after `IDataObject::GetData` succeeds.
struct StgMediumGuard<F: FnMut(&mut StgMedium)> {
    medium: StgMedium,
    release_fn: F,
}

impl<F: FnMut(&mut StgMedium)> Drop for StgMediumGuard<F> {
    fn drop(&mut self) {
        (self.release_fn)(&mut self.medium);
    }
}

fn read_hdrop_from_medium<F, R>(
    hr: i32,
    medium: StgMedium,
    release_fn: F,
    read_paths: R,
) -> Vec<PathBuf>
where
    F: FnMut(&mut StgMedium),
    R: FnOnce(*mut c_void) -> Vec<PathBuf>,
{
    if hr < 0 {
        return Vec::new();
    }
    let guard = StgMediumGuard { medium, release_fn };
    if guard.medium.tymed != TYMED_HGLOBAL || guard.medium.hglobal.is_null() {
        return Vec::new();
    }
    read_paths(guard.medium.hglobal)
}

fn drag_effect(accepted: bool) -> u32 {
    if accepted { DROPEFFECT_COPY } else { DROPEFFECT_NONE }
}

static VTBL: DropTargetVtbl = DropTargetVtbl {
    query_interface,
    add_ref,
    release,
    drag_enter,
    drag_over,
    drag_leave,
    drop: drop_files,
};

fn guid_eq(a: &Guid, b: &Guid) -> bool {
    a.data1 == b.data1 && a.data2 == b.data2 && a.data3 == b.data3 && a.data4 == b.data4
}

unsafe extern "system" fn query_interface(
    this: *mut DropTargetObj,
    riid: *const Guid,
    ppv: *mut *mut c_void,
) -> i32 {
    if ppv.is_null() {
        return E_POINTER;
    }
    unsafe { *ppv = ptr::null_mut() };
    if riid.is_null() {
        return E_POINTER;
    }
    let id = unsafe { &*riid };
    if guid_eq(id, &IID_IUNKNOWN) || guid_eq(id, &IID_IDROP_TARGET) {
        unsafe {
            add_ref(this);
            *ppv = this as *mut c_void;
        }
        S_OK
    } else {
        E_NOINTERFACE
    }
}

unsafe extern "system" fn add_ref(this: *mut DropTargetObj) -> u32 {
    unsafe { (*this).refs.fetch_add(1, Ordering::Relaxed) + 1 }
}

unsafe extern "system" fn release(this: *mut DropTargetObj) -> u32 {
    unsafe {
        let prev = (*this).refs.fetch_sub(1, Ordering::Release);
        if prev == 1 {
            std::sync::atomic::fence(Ordering::Acquire);
            drop(Box::from_raw(this));
            0
        } else {
            prev - 1
        }
    }
}

fn unpack_client_pt(hwnd: HWND, packed_pt: u64) -> (i32, i32) {
    let mut pt = POINT {
        x: (packed_pt & 0xFFFF_FFFF) as u32 as i32,
        y: ((packed_pt >> 32) & 0xFFFF_FFFF) as u32 as i32,
    };
    unsafe { ScreenToClient(hwnd, &mut pt) };
    (pt.x, pt.y)
}

unsafe extern "system" fn drag_enter(
    this: *mut DropTargetObj,
    data_obj: *mut c_void,
    _key_state: u32,
    pt: u64,
    effect: *mut u32,
) -> i32 {
    if effect.is_null() {
        return E_POINTER;
    }
    if this.is_null() {
        unsafe { *effect = DROPEFFECT_NONE };
        return E_POINTER;
    }
    unsafe {
        let accepted = has_hdrop(data_obj);
        (*this).accepting_drag = accepted;
        *effect = drag_effect(accepted);
        if accepted {
            let (cx, cy) = unpack_client_pt((*this).hwnd, pt);
            (*this).callbacks.on_drag_over(cx, cy);
        }
        S_OK
    }
}

unsafe extern "system" fn drag_over(
    this: *mut DropTargetObj,
    _key_state: u32,
    pt: u64,
    effect: *mut u32,
) -> i32 {
    if effect.is_null() {
        return E_POINTER;
    }
    if this.is_null() {
        unsafe { *effect = DROPEFFECT_NONE };
        return E_POINTER;
    }
    unsafe {
        let accepted = (*this).accepting_drag;
        *effect = drag_effect(accepted);
        if accepted {
            let (cx, cy) = unpack_client_pt((*this).hwnd, pt);
            (*this).callbacks.on_drag_over(cx, cy);
        }
        S_OK
    }
}

unsafe extern "system" fn drag_leave(this: *mut DropTargetObj) -> i32 {
    if this.is_null() {
        return E_POINTER;
    }
    unsafe {
        (*this).accepting_drag = false;
        (*this).callbacks.on_drag_leave();
    }
    S_OK
}

unsafe extern "system" fn drop_files(
    this: *mut DropTargetObj,
    data_obj: *mut c_void,
    _key_state: u32,
    pt: u64,
    effect: *mut u32,
) -> i32 {
    if effect.is_null() {
        return E_POINTER;
    }
    if this.is_null() {
        unsafe { *effect = DROPEFFECT_NONE };
        return E_POINTER;
    }
    unsafe {
        (*this).accepting_drag = false;
        let (cx, cy) = unpack_client_pt((*this).hwnd, pt);
        let paths = extract_hdrop_paths(data_obj);
        let outcome = classify_dropped_paths(paths);
        *effect = match &outcome {
            DropOutcome::Files(_) => DROPEFFECT_COPY,
            _ => DROPEFFECT_NONE,
        };
        (*this).callbacks.on_drop(cx, cy, outcome);
        S_OK
    }
}

unsafe fn vtbl_slot(obj: *mut c_void, slot: usize) -> *mut c_void {
    unsafe {
        let vt = *(obj as *const *const *mut c_void);
        *vt.add(slot)
    }
}

unsafe fn has_hdrop(data_obj: *mut c_void) -> bool {
    if data_obj.is_null() {
        return false;
    }
    let fmt = FormatEtc {
        cf_format: CF_HDROP,
        ptd: ptr::null_mut(),
        dw_aspect: DVASPECT_CONTENT,
        lindex: -1,
        tymed: TYMED_HGLOBAL,
    };
    unsafe {
        // IDataObject::QueryGetData is slot 5 (IUnknown=0..2, GetData=3, GetDataHere=4, QueryGetData=5).
        let q: unsafe extern "system" fn(*mut c_void, *const FormatEtc) -> i32 =
            std::mem::transmute(vtbl_slot(data_obj, 5));
        q(data_obj, &fmt) == S_OK
    }
}

unsafe fn extract_hdrop_paths(data_obj: *mut c_void) -> Vec<PathBuf> {
    if data_obj.is_null() {
        return Vec::new();
    }
    let fmt = FormatEtc {
        cf_format: CF_HDROP,
        ptd: ptr::null_mut(),
        dw_aspect: DVASPECT_CONTENT,
        lindex: -1,
        tymed: TYMED_HGLOBAL,
    };
    let mut medium = StgMedium {
        tymed: 0,
        hglobal: ptr::null_mut(),
        p_unk_for_release: ptr::null_mut(),
    };
    let hr = unsafe {
        let get_data: unsafe extern "system" fn(
            *mut c_void,
            *const FormatEtc,
            *mut StgMedium,
        ) -> i32 = std::mem::transmute(vtbl_slot(data_obj, 3));
        get_data(data_obj, &fmt, &mut medium)
    };
    read_hdrop_from_medium(
        hr,
        medium,
        |m| unsafe { ReleaseStgMedium(m) },
        |hglobal| {
            let mut paths = Vec::new();
            unsafe {
                let count = DragQueryFileW(hglobal, 0xFFFF_FFFF, ptr::null_mut(), 0);
                for i in 0..count {
                    let needed = DragQueryFileW(hglobal, i, ptr::null_mut(), 0);
                    if needed == 0 {
                        continue;
                    }
                    let mut buf = vec![0u16; (needed as usize) + 1];
                    let got = DragQueryFileW(hglobal, i, buf.as_mut_ptr(), buf.len() as u32);
                    if got > 0 {
                        paths.push(PathBuf::from(String::from_utf16_lossy(&buf[..got as usize])));
                    }
                }
            }
            paths
        },
    )
}

/// Registers an OLE `IDropTarget` on `hwnd`. Caller must call `revoke(hwnd)` before destroy.
pub fn register(hwnd: HWND, callbacks: impl DropCallbacks + 'static) -> bool {
    let obj = Box::new(DropTargetObj {
        vtbl: &VTBL,
        refs: AtomicU32::new(1),
        hwnd,
        accepting_drag: false,
        callbacks: Box::new(callbacks),
    });
    let raw = Box::into_raw(obj);
    let hr = unsafe { RegisterDragDrop(hwnd, raw as *mut c_void) };
    // Release our initial ref (RegisterDragDrop holds its own ref if S_OK).
    unsafe { release(raw) };
    hr >= 0
}

pub fn revoke(hwnd: HWND) {
    unsafe {
        let _ = RevokeDragDrop(hwnd);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::{SystemTime, UNIX_EPOCH};

    #[test]
    fn classify_dropped_paths_handles_files_folders_and_empty() {
        assert_eq!(classify_dropped_paths(Vec::new()), DropOutcome::Empty);

        let nanos = SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_nanos();
        let dir = std::env::temp_dir().join(format!("dropit_drop_test_{nanos}"));
        std::fs::create_dir_all(&dir).unwrap();
        let f1 = dir.join("a.txt");
        let f2 = dir.join("b.txt");
        std::fs::write(&f1, b"x").unwrap();
        std::fs::write(&f2, b"y").unwrap();

        assert_eq!(
            classify_dropped_paths(vec![f1.clone(), f2.clone()]),
            DropOutcome::Files(vec![f1.clone(), f2.clone()])
        );
        // Mixed file + folder MUST reject cleanly (no silent partial send!).
        assert_eq!(
            classify_dropped_paths(vec![f1.clone(), dir.clone()]),
            DropOutcome::FoldersRejected
        );
        assert_eq!(classify_dropped_paths(vec![dir.clone()]), DropOutcome::FoldersRejected);

        let _ = std::fs::remove_dir_all(&dir);
    }

    struct NoopCallbacks;
    impl DropCallbacks for NoopCallbacks {
        fn on_drag_over(&mut self, _cx: i32, _cy: i32) {}
        fn on_drag_leave(&mut self) {}
        fn on_drop(&mut self, _cx: i32, _cy: i32, _outcome: DropOutcome) {}
    }

    #[test]
    fn query_interface_returns_e_pointer_and_e_nointerface_properly() {
        let raw = Box::into_raw(Box::new(DropTargetObj {
            vtbl: &VTBL,
            refs: AtomicU32::new(1),
            hwnd: ptr::null_mut(),
            accepting_drag: false,
            callbacks: Box::new(NoopCallbacks),
        }));
        unsafe {
            assert_eq!(query_interface(raw, &IID_IUNKNOWN, ptr::null_mut()), E_POINTER);

            let mut out: *mut c_void = 1usize as *mut c_void;
            assert_eq!(query_interface(raw, ptr::null(), &mut out), E_POINTER);
            assert!(out.is_null());

            let bogus = Guid {
                data1: 0xDEAD_BEEF,
                data2: 0,
                data3: 0,
                data4: [0; 8],
            };
            out = 1usize as *mut c_void;
            assert_eq!(query_interface(raw, &bogus, &mut out), E_NOINTERFACE);
            assert!(out.is_null());

            assert_eq!(query_interface(raw, &IID_IDROP_TARGET, &mut out), S_OK);
            assert_eq!(out, raw as *mut c_void);
            release(raw);
            release(raw);
        }
    }

    #[test]
    fn null_effect_and_rejected_drag_over_return_safe_values() {
        let raw = Box::into_raw(Box::new(DropTargetObj {
            vtbl: &VTBL,
            refs: AtomicU32::new(1),
            hwnd: ptr::null_mut(),
            accepting_drag: false,
            callbacks: Box::new(NoopCallbacks),
        }));
        unsafe {
            assert_eq!(drag_enter(raw, ptr::null_mut(), 0, 0, ptr::null_mut()), E_POINTER);
            assert_eq!(drag_over(raw, 0, 0, ptr::null_mut()), E_POINTER);
            assert_eq!(drop_files(raw, ptr::null_mut(), 0, 0, ptr::null_mut()), E_POINTER);

            // Null/unsupported data object must reject in drag_enter and stay NONE in drag_over.
            let mut effect: u32 = DROPEFFECT_COPY;
            assert_eq!(drag_enter(raw, ptr::null_mut(), 0, 0, &mut effect), S_OK);
            assert_eq!(effect, DROPEFFECT_NONE);

            effect = DROPEFFECT_COPY;
            assert_eq!(drag_over(raw, 0, 0, &mut effect), S_OK);
            assert_eq!(effect, DROPEFFECT_NONE);

            release(raw);
        }
    }

    #[test]
    fn wrong_medium_type_and_null_hglobal_rejected_and_released_once() {
        let mut released = 0u32;
        let wrong_tymed = StgMedium {
            tymed: 4, // TYMED_ISTREAM, not TYMED_HGLOBAL
            hglobal: 1usize as *mut c_void,
            p_unk_for_release: ptr::null_mut(),
        };
        let mut read_called = false;
        let res = read_hdrop_from_medium(
            S_OK,
            wrong_tymed,
            |_| released += 1,
            |_| {
                read_called = true;
                vec![PathBuf::from("should-not-read")]
            },
        );
        assert!(res.is_empty());
        assert!(!read_called);
        assert_eq!(released, 1, "ReleaseStgMedium must run exactly once on wrong tymed");

        let mut released_null = 0u32;
        let null_hglobal = StgMedium {
            tymed: TYMED_HGLOBAL,
            hglobal: ptr::null_mut(),
            p_unk_for_release: ptr::null_mut(),
        };
        let res_null = read_hdrop_from_medium(S_OK, null_hglobal, |_| released_null += 1, |_| Vec::new());
        assert!(res_null.is_empty());
        assert_eq!(released_null, 1, "ReleaseStgMedium must run exactly once on null hglobal");

        let mut released_err = 0u32;
        let failed = StgMedium {
            tymed: TYMED_HGLOBAL,
            hglobal: ptr::null_mut(),
            p_unk_for_release: ptr::null_mut(),
        };
        let _ = read_hdrop_from_medium(-1, failed, |_| released_err += 1, |_| Vec::new());
        assert_eq!(released_err, 0, "ReleaseStgMedium must not run when GetData failed");
    }
}
