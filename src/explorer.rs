use std::fs::{self, OpenOptions};
use std::io::Write;
use std::path::{Path, PathBuf};
use std::ptr;

use windows_sys::Win32::Foundation::{
    CloseHandle, ERROR_ALREADY_EXISTS, ERROR_SUCCESS, GetLastError, HANDLE,
};
use windows_sys::Win32::System::Registry::{
    HKEY, HKEY_CURRENT_USER, KEY_SET_VALUE, KEY_WRITE, REG_SZ, RegCloseKey, RegCreateKeyExW,
    RegDeleteTreeW, RegSetValueExW,
};
use windows_sys::Win32::System::Threading::CreateMutexW;
use windows_sys::Win32::UI::WindowsAndMessaging::{
    AllowSetForegroundWindow, FindWindowW, GetWindowThreadProcessId, PostMessageW, WM_APP,
};

#[link(name = "shell32")]
unsafe extern "system" {
    fn SHChangeNotify(w_event_id: i32, u_flags: u32, dw_item1: *const std::ffi::c_void, dw_item2: *const std::ffi::c_void);
}

const SHCNE_ASSOCCHANGED: i32 = 0x0800_0000;
const SHCNF_IDLIST: u32 = 0x0000;

pub const WM_SEND_QUEUE: u32 = WM_APP + 10;
pub const WM_SHOW_MAIN: u32 = WM_APP + 11;
/// Per-user single-instance mutex (`Local\` session namespace).
pub const SINGLE_INSTANCE_MUTEX: &str = "Local\\CircleDrop_SingleInstance_v1";
const SHELL_KEY_PATH: &str = "Software\\Classes\\*\\shell\\CircleDropSend";
const CMD_KEY_PATH: &str = "Software\\Classes\\*\\shell\\CircleDropSend\\command";
const LEGACY_SHELL_KEY_PATH: &str = "Software\\Classes\\*\\shell\\DropITSend";
const QUEUE_FILE_NAME: &str = "pending-send.txt";

/// Formats the Explorer `Icon` registry value as `<exe_path>,0` (unquoted path per shell verb docs).
pub fn format_icon_value(exe_path: &Path) -> String {
    format!("{},0", exe_path.display())
}

/// Formats the Explorer `command` registry value quoting both executable and `%1`.
pub fn format_command_value(exe_path: &Path) -> String {
    format!("\"{}\" --send \"%1\"", exe_path.display())
}

/// Registers or cleanly removes the Windows Explorer right-click menu entry
/// `HKCU\Software\Classes\*\shell\CircleDropSend` (per-user, no admin required),
/// and always removes any legacy `DropITSend` entry.
pub fn set_context_menu(enabled: bool) -> Result<(), String> {
    let _ = delete_tree(LEGACY_SHELL_KEY_PATH);
    if enabled {
        let exe = std::env::current_exe()
            .map_err(|e| format!("failed to locate exe path: {e}"))?;
        let label = wide("Send with CircleDrop");
        let cmd = wide(&format_command_value(&exe));
        let icon = wide(&format_icon_value(&exe));

        set_reg_default_value(SHELL_KEY_PATH, &label)?;
        set_reg_named_value(SHELL_KEY_PATH, "Icon", &icon)?;
        set_reg_default_value(CMD_KEY_PATH, &cmd)?;
        unsafe { SHChangeNotify(SHCNE_ASSOCCHANGED, SHCNF_IDLIST, ptr::null(), ptr::null()) };
        Ok(())
    } else {
        let res = delete_tree(SHELL_KEY_PATH);
        unsafe { SHChangeNotify(SHCNE_ASSOCCHANGED, SHCNF_IDLIST, ptr::null(), ptr::null()) };
        res
    }
}

/// Migrates legacy `DropITSend` Explorer shell entry to `CircleDropSend` when enabled,
/// or cleanly removes `DropITSend` when disabled.
pub fn migrate_legacy_entry(enabled: bool) -> Result<(), String> {
    if enabled {
        set_context_menu(true)
    } else {
        delete_tree(LEGACY_SHELL_KEY_PATH)
    }
}

fn delete_tree(path: &str) -> Result<(), String> {
    let key_w = wide(path);
    let rc = unsafe { RegDeleteTreeW(HKEY_CURRENT_USER, key_w.as_ptr()) };
    // ERROR_FILE_NOT_FOUND (2) means already removed.
    if rc == ERROR_SUCCESS || rc == 2 {
        Ok(())
    } else {
        Err(format!("Failed to remove Explorer context menu (code {rc})"))
    }
}

/// Holds the per-user single-instance mutex until dropped cleanly on quit.
pub struct SingleInstanceGuard {
    handle: HANDLE,
}

impl Drop for SingleInstanceGuard {
    fn drop(&mut self) {
        if !self.handle.is_null() {
            unsafe { CloseHandle(self.handle) };
        }
    }
}

/// Attempts to acquire the named per-user mutex. Returns `(Some(guard), already_exists)`.
pub fn try_acquire_single_instance(name: &str) -> (Option<SingleInstanceGuard>, bool) {
    let name_w = wide(name);
    let handle = unsafe { CreateMutexW(ptr::null(), 0, name_w.as_ptr()) };
    if handle.is_null() {
        return (None, false);
    }
    let already_exists = unsafe { GetLastError() } == ERROR_ALREADY_EXISTS;
    if already_exists {
        unsafe { CloseHandle(handle) };
        (None, true)
    } else {
        (Some(SingleInstanceGuard { handle }), false)
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum LaunchDecision {
    StartNormal,
    HandedOffSend,
    FocusedExisting,
    ExistingStarting,
}

/// Pure decision helper for single-instance startup vs `--send` handoff vs foreign port conflict.
pub fn decide_single_instance(
    has_send_arg: bool,
    send_handed_off: bool,
    mutex_already_exists: bool,
    existing_window_notified: bool,
) -> LaunchDecision {
    if has_send_arg && send_handed_off {
        return LaunchDecision::HandedOffSend;
    }
    if mutex_already_exists {
        return if existing_window_notified {
            LaunchDecision::FocusedExisting
        } else {
            LaunchDecision::ExistingStarting
        };
    }
    if !has_send_arg && existing_window_notified {
        return LaunchDecision::FocusedExisting;
    }
    LaunchDecision::StartNormal
}

/// Finds the existing CircleDrop tray window, grants it foreground permission,
/// and asks it to restore/focus its main window (or active picker).
pub fn notify_existing_instance() -> bool {
    let class_w = wide("DropIT_TrayWindowClass");
    let hwnd = unsafe { FindWindowW(class_w.as_ptr(), ptr::null()) };
    if !hwnd.is_null() {
        unsafe {
            let mut pid: u32 = 0;
            GetWindowThreadProcessId(hwnd, &mut pid);
            if pid != 0 {
                AllowSetForegroundWindow(pid);
            }
            PostMessageW(hwnd, WM_SHOW_MAIN, 0, 0);
        }
        true
    } else {
        false
    }
}

/// Appends a file path to the app data queue and notifies the running tray instance.
/// Returns `true` if handed off to a running instance.
pub fn enqueue_and_notify(app_data_dir: &Path, file_path: &Path) -> bool {
    let qpath = app_data_dir.join(QUEUE_FILE_NAME);
    if let Ok(mut f) = OpenOptions::new().create(true).append(true).open(&qpath) {
        let _ = writeln!(f, "{}", file_path.display());
    }
    let class_w = wide("DropIT_TrayWindowClass");
    let hwnd = unsafe { FindWindowW(class_w.as_ptr(), ptr::null()) };
    if !hwnd.is_null() {
        unsafe {
            let mut pid: u32 = 0;
            GetWindowThreadProcessId(hwnd, &mut pid);
            if pid != 0 {
                AllowSetForegroundWindow(pid);
            }
            PostMessageW(hwnd, WM_SEND_QUEUE, 0, 0);
        }
        true
    } else {
        false
    }
}

pub fn drain_queue(app_data_dir: &Path) -> Vec<PathBuf> {
    let qpath = app_data_dir.join(QUEUE_FILE_NAME);
    let Ok(raw) = fs::read_to_string(&qpath) else {
        return Vec::new();
    };
    let _ = fs::remove_file(&qpath);
    raw.lines()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(PathBuf::from)
        .filter(|p| p.is_file())
        .collect()
}

fn set_reg_default_value(subkey: &str, value_w: &[u16]) -> Result<(), String> {
    set_reg_value(subkey, ptr::null(), value_w)
}

fn set_reg_named_value(subkey: &str, name: &str, value_w: &[u16]) -> Result<(), String> {
    let name_w = wide(name);
    set_reg_value(subkey, name_w.as_ptr(), value_w)
}

fn set_reg_value(subkey: &str, name_ptr: *const u16, value_w: &[u16]) -> Result<(), String> {
    let subkey_w = wide(subkey);
    let mut hkey: HKEY = ptr::null_mut();
    let rc = unsafe {
        RegCreateKeyExW(
            HKEY_CURRENT_USER,
            subkey_w.as_ptr(),
            0,
            ptr::null(),
            0,
            KEY_WRITE | KEY_SET_VALUE,
            ptr::null(),
            &mut hkey,
            ptr::null_mut(),
        )
    };
    if rc != ERROR_SUCCESS {
        return Err(format!("RegCreateKeyExW failed (code {rc})"));
    }
    let set_rc = unsafe {
        RegSetValueExW(
            hkey,
            name_ptr,
            0,
            REG_SZ,
            value_w.as_ptr() as *const u8,
            (value_w.len() * 2) as u32,
        )
    };
    unsafe {
        RegCloseKey(hkey);
    }
    if set_rc != ERROR_SUCCESS {
        Err(format!("RegSetValueExW failed (code {set_rc})"))
    } else {
        Ok(())
    }
}

fn wide(s: &str) -> Vec<u16> {
    s.encode_utf16().chain(std::iter::once(0)).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn icon_value_is_unquoted_with_index_zero_and_command_is_quoted() {
        let exe = Path::new(r"C:\Program Files\CircleDrop\dropit.exe");
        assert_eq!(
            format_icon_value(exe),
            r"C:\Program Files\CircleDrop\dropit.exe,0"
        );
        assert_eq!(
            format_command_value(exe),
            r#""C:\Program Files\CircleDrop\dropit.exe" --send "%1""#
        );
    }

    #[test]
    fn single_instance_decision_handles_focus_send_and_foreign_conflict() {
        // Second normal launch with running instance -> foreground existing and exit.
        assert_eq!(
            decide_single_instance(false, false, true, true),
            LaunchDecision::FocusedExisting
        );
        // Explorer --send while instance running -> forward files and exit.
        assert_eq!(
            decide_single_instance(true, true, true, false),
            LaunchDecision::HandedOffSend
        );
        // Second launch while first is still initializing tray window -> exit silently.
        assert_eq!(
            decide_single_instance(false, false, true, false),
            LaunchDecision::ExistingStarting
        );
        // Transition case: older running tray window without mutex -> still foregrounds it.
        assert_eq!(
            decide_single_instance(false, false, false, true),
            LaunchDecision::FocusedExisting
        );
        // Foreign app holding port 53317 (no mutex, no CircleDrop window) -> starts normally so port error fires.
        assert_eq!(
            decide_single_instance(false, false, false, false),
            LaunchDecision::StartNormal
        );
    }

    #[test]
    fn single_instance_mutex_releases_cleanly_on_drop() {
        let name = format!("Local\\CircleDrop_TestMutex_{}", std::process::id());
        let (first, existed1) = try_acquire_single_instance(&name);
        assert!(first.is_some());
        assert!(!existed1);

        let (second, existed2) = try_acquire_single_instance(&name);
        assert!(second.is_none());
        assert!(existed2);

        drop(first);

        let (third, existed3) = try_acquire_single_instance(&name);
        assert!(third.is_some());
        assert!(!existed3);
    }
}
