//! Modern Windows `IFileOpenDialog` COM wrapper (zero new dependencies).
//! Replaces legacy `GetOpenFileNameW` and `SHBrowseForFolderW`.
//! Vtable slot indices verified against Windows SDK 10.0.28000.0 `ShObjIdl_core.h`.

use std::ffi::c_void;
use std::path::PathBuf;
use std::ptr;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};

use windows_sys::Win32::Foundation::HWND;
use windows_sys::Win32::System::Com::{
    CLSCTX_INPROC_SERVER, COINIT_APARTMENTTHREADED, CoCreateInstance, CoInitializeEx,
    CoTaskMemFree, CoUninitialize,
};
use windows_sys::Win32::UI::WindowsAndMessaging::{BringWindowToTop, SetForegroundWindow};

use crate::d2d::ComPtr;

// DC1C5A9C-E88A-4DDE-A5A1-60F82A20AEF7
const CLSID_FILE_OPEN_DIALOG: windows_sys::core::GUID = windows_sys::core::GUID {
    data1: 0xDC1C_5A9C,
    data2: 0xE88A,
    data3: 0x4DDE,
    data4: [0xA5, 0xA1, 0x60, 0xF8, 0x2A, 0x20, 0xAE, 0xF7],
};
// D57C7288-D4AD-4768-BE02-9D969532D960
const IID_IFILE_OPEN_DIALOG: windows_sys::core::GUID = windows_sys::core::GUID {
    data1: 0xD57C_7288,
    data2: 0xD4AD,
    data3: 0x4768,
    data4: [0xBE, 0x02, 0x9D, 0x96, 0x95, 0x32, 0xD9, 0x60],
};

const FOS_PICKFOLDERS: u32 = 0x0000_0020;
const FOS_FORCEFILESYSTEM: u32 = 0x0000_0040;
const FOS_ALLOWMULTISELECT: u32 = 0x0000_0200;
const FOS_PATHMUSTEXIST: u32 = 0x0000_0800;
const FOS_FILEMUSTEXIST: u32 = 0x0000_1000;
const SIGDN_FILESYSPATH: u32 = 0x8005_8000;

static PICKER_OPEN: AtomicBool = AtomicBool::new(false);
static PICKER_OWNER: AtomicUsize = AtomicUsize::new(0);

/// Returns `true` if a picker is already active and brings its owner/dialog forward.
pub fn bring_active_picker_to_front() -> bool {
    if !PICKER_OPEN.load(Ordering::Acquire) {
        return false;
    }
    let owner = PICKER_OWNER.load(Ordering::Acquire) as HWND;
    if !owner.is_null() {
        unsafe {
            BringWindowToTop(owner);
            SetForegroundWindow(owner);
        }
    }
    true
}

pub fn try_enter_picker(owner: HWND) -> bool {
    if PICKER_OPEN
        .compare_exchange(false, true, Ordering::AcqRel, Ordering::Acquire)
        .is_ok()
    {
        PICKER_OWNER.store(owner as usize, Ordering::Release);
        true
    } else {
        false
    }
}

pub fn exit_picker() {
    PICKER_OWNER.store(0, Ordering::Release);
    PICKER_OPEN.store(false, Ordering::Release);
}

struct ComGuard {
    should_uninit: bool,
}

impl ComGuard {
    fn enter_sta() -> Self {
        let hr = unsafe { CoInitializeEx(ptr::null(), COINIT_APARTMENTTHREADED as u32) };
        // S_OK (0) or S_FALSE (1) both require a matching CoUninitialize.
        Self {
            should_uninit: hr == 0 || hr == 1,
        }
    }
}

impl Drop for ComGuard {
    fn drop(&mut self) {
        if self.should_uninit {
            unsafe { CoUninitialize() };
        }
    }
}

unsafe fn vtbl_slot(obj: *mut c_void, slot: usize) -> *mut c_void {
    unsafe {
        let vt = *(obj as *const *const *mut c_void);
        *vt.add(slot)
    }
}

unsafe fn item_to_path(item: &ComPtr) -> Option<PathBuf> {
    let mut psz: *mut u16 = ptr::null_mut();
    let hr = unsafe {
        let get_name: unsafe extern "system" fn(*mut c_void, u32, *mut *mut u16) -> i32 =
            std::mem::transmute(vtbl_slot(item.as_ptr(), 5)); // IShellItem::GetDisplayName
        get_name(item.as_ptr(), SIGDN_FILESYSPATH, &mut psz)
    };
    if hr < 0 || psz.is_null() {
        return None;
    }
    let mut len = 0usize;
    unsafe {
        while *psz.add(len) != 0 {
            len += 1;
        }
        let s = String::from_utf16_lossy(std::slice::from_raw_parts(psz, len));
        CoTaskMemFree(psz as *const _);
        if s.is_empty() { None } else { Some(PathBuf::from(s)) }
    }
}

/// Opens the modern Windows multi-select file picker owned by `owner`.
pub fn pick_files(owner: HWND) -> Vec<PathBuf> {
    if !try_enter_picker(owner) {
        bring_active_picker_to_front();
        return Vec::new();
    }
    let _com = ComGuard::enter_sta();
    let result = unsafe { show_dialog(owner, "Choose files to send with CircleDrop", FOS_ALLOWMULTISELECT | FOS_FORCEFILESYSTEM | FOS_PATHMUSTEXIST | FOS_FILEMUSTEXIST, true) };
    exit_picker();
    restore_focus(owner);
    result
}

/// Opens the modern Windows folder picker owned by `owner`.
pub fn pick_folder(owner: HWND) -> Option<PathBuf> {
    if !try_enter_picker(owner) {
        bring_active_picker_to_front();
        return None;
    }
    let _com = ComGuard::enter_sta();
    let result = unsafe { show_dialog(owner, "Choose receive folder for CircleDrop", FOS_PICKFOLDERS | FOS_FORCEFILESYSTEM | FOS_PATHMUSTEXIST, false) };
    exit_picker();
    restore_focus(owner);
    result.into_iter().next()
}

fn restore_focus(owner: HWND) {
    if !owner.is_null() {
        unsafe {
            BringWindowToTop(owner);
            SetForegroundWindow(owner);
        }
    }
}

unsafe fn show_dialog(owner: HWND, title: &str, flags: u32, multi: bool) -> Vec<PathBuf> {
    let mut raw_dlg: *mut c_void = ptr::null_mut();
    let hr = unsafe {
        CoCreateInstance(
            &CLSID_FILE_OPEN_DIALOG,
            ptr::null_mut(),
            CLSCTX_INPROC_SERVER,
            &IID_IFILE_OPEN_DIALOG,
            &mut raw_dlg,
        )
    };
    if hr < 0 {
        return Vec::new();
    }
    let Some(dlg) = ComPtr::from_raw(raw_dlg) else {
        return Vec::new();
    };

    unsafe {
        // IFileDialog::GetOptions (slot 10) / SetOptions (slot 9)
        let mut opts: u32 = 0;
        let get_opts: unsafe extern "system" fn(*mut c_void, *mut u32) -> i32 =
            std::mem::transmute(vtbl_slot(dlg.as_ptr(), 10));
        let _ = get_opts(dlg.as_ptr(), &mut opts);

        let set_opts: unsafe extern "system" fn(*mut c_void, u32) -> i32 =
            std::mem::transmute(vtbl_slot(dlg.as_ptr(), 9));
        let _ = set_opts(dlg.as_ptr(), opts | flags);

        // IFileDialog::SetTitle (slot 17)
        let title_w: Vec<u16> = title.encode_utf16().chain(std::iter::once(0)).collect();
        let set_title: unsafe extern "system" fn(*mut c_void, *const u16) -> i32 =
            std::mem::transmute(vtbl_slot(dlg.as_ptr(), 17));
        let _ = set_title(dlg.as_ptr(), title_w.as_ptr());

        // IModalWindow::Show (slot 3)
        let show: unsafe extern "system" fn(*mut c_void, HWND) -> i32 =
            std::mem::transmute(vtbl_slot(dlg.as_ptr(), 3));
        if show(dlg.as_ptr(), owner) < 0 {
            return Vec::new();
        }

        if multi {
            // IFileOpenDialog::GetResults (slot 27) -> IShellItemArray
            let mut arr_raw: *mut c_void = ptr::null_mut();
            let get_results: unsafe extern "system" fn(*mut c_void, *mut *mut c_void) -> i32 =
                std::mem::transmute(vtbl_slot(dlg.as_ptr(), 27));
            if get_results(dlg.as_ptr(), &mut arr_raw) < 0 {
                return Vec::new();
            }
            let Some(arr) = ComPtr::from_raw(arr_raw) else {
                return Vec::new();
            };
            let mut count: u32 = 0;
            let get_count: unsafe extern "system" fn(*mut c_void, *mut u32) -> i32 =
                std::mem::transmute(vtbl_slot(arr.as_ptr(), 7)); // IShellItemArray::GetCount
            if get_count(arr.as_ptr(), &mut count) < 0 {
                return Vec::new();
            }
            let get_item: unsafe extern "system" fn(*mut c_void, u32, *mut *mut c_void) -> i32 =
                std::mem::transmute(vtbl_slot(arr.as_ptr(), 8)); // IShellItemArray::GetItemAt
            let mut out = Vec::with_capacity(count as usize);
            for i in 0..count {
                let mut item_raw: *mut c_void = ptr::null_mut();
                if get_item(arr.as_ptr(), i, &mut item_raw) >= 0
                    && let Some(item) = ComPtr::from_raw(item_raw)
                    && let Some(p) = item_to_path(&item)
                {
                    out.push(p);
                }
            }
            out
        } else {
            // IFileDialog::GetResult (slot 20) -> IShellItem
            let mut item_raw: *mut c_void = ptr::null_mut();
            let get_res: unsafe extern "system" fn(*mut c_void, *mut *mut c_void) -> i32 =
                std::mem::transmute(vtbl_slot(dlg.as_ptr(), 20));
            if get_res(dlg.as_ptr(), &mut item_raw) < 0 {
                return Vec::new();
            }
            ComPtr::from_raw(item_raw)
                .and_then(|item| item_to_path(&item))
                .into_iter()
                .collect()
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn picker_single_instance_blocks_reentry() {
        exit_picker();
        assert!(try_enter_picker(ptr::null_mut()));
        assert!(!try_enter_picker(ptr::null_mut()));
        exit_picker();
        assert!(try_enter_picker(ptr::null_mut()));
        exit_picker();
    }
}
