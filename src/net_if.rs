use std::collections::BTreeSet;
use std::ffi::c_void;
use std::net::Ipv4Addr;
use std::ptr;

use windows_sys::Win32::Foundation::{ERROR_BUFFER_OVERFLOW, HANDLE, NO_ERROR};
use windows_sys::Win32::NetworkManagement::IpHelper::{
    CancelMibChangeNotify2, GAA_FLAG_SKIP_ANYCAST, GAA_FLAG_SKIP_DNS_SERVER,
    GAA_FLAG_SKIP_MULTICAST, GetAdaptersAddresses, IP_ADAPTER_ADDRESSES_LH, MIB_IPINTERFACE_ROW,
    MIB_NOTIFICATION_TYPE, NotifyIpInterfaceChange,
};
use windows_sys::Win32::NetworkManagement::Ndis::IfOperStatusUp;
use windows_sys::Win32::Networking::WinSock::{AF_INET, SOCKADDR_IN};

const IF_TYPE_SOFTWARE_LOOPBACK: u32 = 24;

/// Enumerates all active, non-loopback, non-APIPA IPv4 unicast addresses across
/// every up network adapter (Wi-Fi, Ethernet, hotspot, VPN, etc.).
pub fn active_ipv4_addresses() -> Vec<Ipv4Addr> {
    let flags = GAA_FLAG_SKIP_ANYCAST | GAA_FLAG_SKIP_MULTICAST | GAA_FLAG_SKIP_DNS_SERVER;
    let mut buf_len: u32 = 16 * 1024;
    let mut buf: Vec<u8> = vec![0u8; buf_len as usize];

    for _ in 0..4 {
        let ret = unsafe {
            GetAdaptersAddresses(
                AF_INET as u32,
                flags,
                ptr::null(),
                buf.as_mut_ptr() as *mut IP_ADAPTER_ADDRESSES_LH,
                &mut buf_len,
            )
        };
        if ret == NO_ERROR {
            return parse_adapters(buf.as_ptr() as *const IP_ADAPTER_ADDRESSES_LH);
        }
        if ret == ERROR_BUFFER_OVERFLOW {
            buf.resize(buf_len as usize, 0);
            continue;
        }
        return Vec::new();
    }
    Vec::new()
}

fn parse_adapters(first: *const IP_ADAPTER_ADDRESSES_LH) -> Vec<Ipv4Addr> {
    let mut addrs = BTreeSet::new();
    let mut adapter = first;

    unsafe {
        while !adapter.is_null() {
            let a = &*adapter;
            if a.OperStatus == IfOperStatusUp && a.IfType != IF_TYPE_SOFTWARE_LOOPBACK {
                let mut unicast = a.FirstUnicastAddress;
                while !unicast.is_null() {
                    let u = &*unicast;
                    let sa = u.Address.lpSockaddr;
                    if !sa.is_null() && (*sa).sa_family == AF_INET {
                        let sin = &*(sa as *const SOCKADDR_IN);
                        let raw = sin.sin_addr.S_un.S_addr;
                        let ip = Ipv4Addr::from(u32::from_be(raw));
                        if !ip.is_unspecified() && !ip.is_loopback() && !ip.is_link_local() {
                            addrs.insert(ip);
                        }
                    }
                    unicast = u.Next;
                }
            }
            adapter = a.Next;
        }
    }

    addrs.into_iter().collect()
}

/// RAII handle for Windows `NotifyIpInterfaceChange`.
/// Automatically unregisters on drop so shutdown is clean.
pub struct NetworkWatcher {
    handle: HANDLE,
    ctx: *mut Box<dyn Fn() + Send + Sync>,
}

unsafe impl Send for NetworkWatcher {}

impl NetworkWatcher {
    pub fn start(on_change: impl Fn() + Send + Sync + 'static) -> Result<Self, String> {
        let boxed: Box<dyn Fn() + Send + Sync> = Box::new(on_change);
        let ctx = Box::into_raw(Box::new(boxed));
        let mut handle: HANDLE = ptr::null_mut();

        let status = unsafe {
            NotifyIpInterfaceChange(
                AF_INET,
                Some(ip_interface_changed),
                ctx as *const c_void,
                0,
                &mut handle,
            )
        };
        if status != NO_ERROR {
            unsafe {
                drop(Box::from_raw(ctx));
            }
            return Err(format!("NotifyIpInterfaceChange failed with status {status}"));
        }

        Ok(Self { handle, ctx })
    }
}

impl Drop for NetworkWatcher {
    fn drop(&mut self) {
        unsafe {
            if !self.handle.is_null() {
                CancelMibChangeNotify2(self.handle);
                self.handle = ptr::null_mut();
            }
            if !self.ctx.is_null() {
                drop(Box::from_raw(self.ctx));
                self.ctx = ptr::null_mut();
            }
        }
    }
}

unsafe extern "system" fn ip_interface_changed(
    caller_context: *const c_void,
    _row: *const MIB_IPINTERFACE_ROW,
    _notification_type: MIB_NOTIFICATION_TYPE,
) {
    if caller_context.is_null() {
        return;
    }
    let cb = unsafe { &*(caller_context as *const Box<dyn Fn() + Send + Sync>) };
    cb();
}
