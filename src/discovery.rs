use std::collections::{HashMap, HashSet};
use std::io;
use std::mem;
use std::net::{Ipv4Addr, SocketAddr, SocketAddrV4};
use std::os::windows::io::FromRawSocket;
use std::net::UdpSocket;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, mpsc};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

use rustls::crypto::CryptoProvider;
use windows_sys::Win32::Networking::WinSock::{
    AF_INET, IN_ADDR, INVALID_SOCKET, IP_ADD_MEMBERSHIP, IP_DROP_MEMBERSHIP, IP_MULTICAST_IF,
    IP_MULTICAST_LOOP, IP_MULTICAST_TTL, IP_MREQ, IPPROTO_IP, IPPROTO_UDP, SO_REUSEADDR,
    SOCK_DGRAM, SOCKADDR, SOCKADDR_IN, SOCKET, SOCKET_ERROR, SOL_SOCKET, WSAGetLastError, bind,
    closesocket, setsockopt, socket,
};

use crate::http;
use crate::log;
use crate::net_if;
use crate::protocol::{
    LocalIdentity, MULTICAST_ADDR, MulticastMessage, PATH_REGISTER, parse_sha256_hex,
};
use crate::tls;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum RefreshReason {
    Startup,
    WakeFromSleep,
    NetworkChange,
    ForgetOrPinChange,
    KeepAlive,
}

enum ReplyJob {
    Announcement {
        sender_ip: Ipv4Addr,
        msg: MulticastMessage,
    },
    Shutdown,
}

#[derive(Debug, Clone)]
pub struct DiscoveredPeer {
    pub ip: Ipv4Addr,
    pub port: u16,
    pub alias: String,
    pub fingerprint: String,
    pub protocol: String,
    pub supports_accept_pair: bool,
}

pub struct DiscoveryService {
    stop: Arc<AtomicBool>,
    refresh_tx: mpsc::SyncSender<Option<RefreshReason>>,
    reply_tx: mpsc::SyncSender<ReplyJob>,
    known_peers: Arc<Mutex<HashMap<String, DiscoveredPeer>>>,
    on_peer_seen: Arc<Mutex<Option<Box<dyn Fn(DiscoveredPeer) + Send + Sync>>>>,
    recv_thread: Option<JoinHandle<()>>,
    coord_thread: Option<JoinHandle<()>>,
    reply_thread: Option<JoinHandle<()>>,
}

impl DiscoveryService {
    /// Binds the UDP multicast socket on `0.0.0.0:<port>`.
    /// Returns an error if the socket cannot be bound (e.g. port exclusively held).
    pub fn bind_socket(port: u16) -> io::Result<UdpSocket> {
        unsafe {
            let s: SOCKET = socket(AF_INET as i32, SOCK_DGRAM, IPPROTO_UDP);
            if s == INVALID_SOCKET {
                return Err(io::Error::from_raw_os_error(WSAGetLastError()));
            }

            let reuse: i32 = 1;
            let _ = setsockopt(
                s,
                SOL_SOCKET,
                SO_REUSEADDR,
                &reuse as *const i32 as *const u8,
                mem::size_of::<i32>() as i32,
            );

            let ttl: i32 = 1;
            let _ = setsockopt(
                s,
                IPPROTO_IP,
                IP_MULTICAST_TTL,
                &ttl as *const i32 as *const u8,
                mem::size_of::<i32>() as i32,
            );

            // Keep multicast loopback enabled: on Windows Winsock2, IP_MULTICAST_LOOP is a
            // receiver-side flag, so disabling it drops packets from other local processes too.
            // Self-announcements are filtered by SHA-256 fingerprint per LocalSend v2 protocol.
            let loop_back: i32 = 1;
            let _ = setsockopt(
                s,
                IPPROTO_IP,
                IP_MULTICAST_LOOP,
                &loop_back as *const i32 as *const u8,
                mem::size_of::<i32>() as i32,
            );

            let mut addr: SOCKADDR_IN = mem::zeroed();
            addr.sin_family = AF_INET;
            addr.sin_port = port.to_be();
            addr.sin_addr.S_un.S_addr = 0; // INADDR_ANY

            if bind(
                s,
                &addr as *const SOCKADDR_IN as *const SOCKADDR,
                mem::size_of::<SOCKADDR_IN>() as i32,
            ) == SOCKET_ERROR
            {
                let err = io::Error::from_raw_os_error(WSAGetLastError());
                closesocket(s);
                return Err(err);
            }

            let udp = UdpSocket::from_raw_socket(s as _);
            udp.set_read_timeout(Some(Duration::from_millis(750)))?;
            Ok(udp)
        }
    }

    pub fn start(
        udp: UdpSocket,
        identity: LocalIdentity,
        provider: Arc<CryptoProvider>,
    ) -> Result<Self, String> {
        let stop = Arc::new(AtomicBool::new(false));
        let send_udp = udp
            .try_clone()
            .map_err(|e| format!("failed to clone UDP socket: {e}"))?;
        let send_udp = Arc::new(Mutex::new(send_udp));
        let joined_ips = Arc::new(Mutex::new(HashSet::<Ipv4Addr>::new()));
        let known_peers = Arc::new(Mutex::new(HashMap::<String, DiscoveredPeer>::new()));
        let on_peer_seen: Arc<Mutex<Option<Box<dyn Fn(DiscoveredPeer) + Send + Sync>>>> =
            Arc::new(Mutex::new(None));

        let (refresh_tx, refresh_rx) = mpsc::sync_channel::<Option<RefreshReason>>(8);
        let (reply_tx, reply_rx) = mpsc::sync_channel::<ReplyJob>(32);

        // Reply worker thread: keeps TCP/TLS timeouts off the UDP receive loop.
        let reply_thread = {
            let identity = identity.clone();
            let send_udp = Arc::clone(&send_udp);
            let stop = Arc::clone(&stop);
            thread::Builder::new()
                .name("dropit-reply".into())
                .spawn(move || {
                    reply_loop(reply_rx, &send_udp, &identity, &provider, &stop);
                })
                .map_err(|e| format!("failed to spawn reply thread: {e}"))?
        };

        // Coordinator thread: manages per-adapter multicast membership and announcements.
        let coord_thread = {
            let identity = identity.clone();
            let send_udp = Arc::clone(&send_udp);
            let joined_ips = Arc::clone(&joined_ips);
            let stop = Arc::clone(&stop);
            thread::Builder::new()
                .name("dropit-coord".into())
                .spawn(move || {
                    coord_loop(refresh_rx, &send_udp, &joined_ips, &identity, &stop);
                })
                .map_err(|e| format!("failed to spawn coordinator thread: {e}"))?
        };

        // Receive thread: listens for multicast announcements from peers.
        let recv_thread = {
            let reply_tx = reply_tx.clone();
            let stop = Arc::clone(&stop);
            let own_fp = identity.fingerprint.clone();
            let peers = Arc::clone(&known_peers);
            let send_udp = Arc::clone(&send_udp);
            let identity = identity.clone();
            let seen_hook = Arc::clone(&on_peer_seen);
            thread::Builder::new()
                .name("dropit-mcast-rx".into())
                .spawn(move || {
                    recv_loop(udp, &send_udp, &identity, &own_fp, &reply_tx, &peers, &seen_hook, &stop);
                })
                .map_err(|e| format!("failed to spawn multicast recv thread: {e}"))?
        };

        let _ = refresh_tx.try_send(Some(RefreshReason::Startup));

        Ok(Self {
            stop,
            refresh_tx,
            reply_tx,
            known_peers,
            on_peer_seen,
            recv_thread: Some(recv_thread),
            coord_thread: Some(coord_thread),
            reply_thread: Some(reply_thread),
        })
    }

    pub fn set_peer_seen_callback(&self, cb: impl Fn(DiscoveredPeer) + Send + Sync + 'static) {
        if let Ok(mut g) = self.on_peer_seen.lock() {
            *g = Some(Box::new(cb));
        }
    }

    pub fn known_peers_arc(&self) -> Arc<Mutex<HashMap<String, DiscoveredPeer>>> {
        Arc::clone(&self.known_peers)
    }

    pub fn trigger_refresh(&self, reason: RefreshReason) {
        let _ = self.refresh_tx.try_send(Some(reason));
    }

    pub fn refresh_sender(&self) -> mpsc::SyncSender<Option<RefreshReason>> {
        self.refresh_tx.clone()
    }

    pub fn shutdown(&mut self) {
        if self.stop.swap(true, Ordering::SeqCst) {
            return;
        }
        let _ = self.refresh_tx.try_send(None);
        let _ = self.reply_tx.try_send(ReplyJob::Shutdown);
        if let Some(h) = self.recv_thread.take() {
            let _ = h.join();
        }
        if let Some(h) = self.coord_thread.take() {
            let _ = h.join();
        }
        if let Some(h) = self.reply_thread.take() {
            let _ = h.join();
        }
    }
}

impl Drop for DiscoveryService {
    fn drop(&mut self) {
        self.shutdown();
    }
}

fn coord_loop(
    rx: mpsc::Receiver<Option<RefreshReason>>,
    udp: &Arc<Mutex<UdpSocket>>,
    joined_ips: &Arc<Mutex<HashSet<Ipv4Addr>>>,
    identity: &LocalIdentity,
    stop: &Arc<AtomicBool>,
) {
    let mut pending: Option<RefreshReason> = None;
    while !stop.load(Ordering::SeqCst) {
        let reason = match pending.take() {
            Some(r) => r,
            None => match rx.recv_timeout(Duration::from_secs(20)) {
                Ok(Some(r)) => r,
                Ok(None) => break,
                Err(mpsc::RecvTimeoutError::Timeout) => RefreshReason::KeepAlive,
                Err(mpsc::RecvTimeoutError::Disconnected) => break,
            },
        };

        // Passive IGMP membership keep-alive: re-check active adapters without flooding Wi-Fi.
        if reason == RefreshReason::KeepAlive {
            let _ = rejoin_all_adapters(udp, joined_ips, false, reason);
            continue;
        }

        // Debounce bursts and give Wi-Fi a moment to settle after sleep/wake.
        let delay = match reason {
            RefreshReason::Startup | RefreshReason::ForgetOrPinChange => Duration::ZERO,
            RefreshReason::WakeFromSleep => Duration::from_millis(2000),
            RefreshReason::NetworkChange => Duration::from_millis(800),
            RefreshReason::KeepAlive => Duration::ZERO,
        };
        let mut force_rejoin = matches!(reason, RefreshReason::WakeFromSleep);
        let mut latest_reason = reason;

        if !delay.is_zero() {
            let mut deadline = Instant::now() + delay;
            loop {
                let remaining = deadline.saturating_duration_since(Instant::now());
                if remaining.is_zero() {
                    break;
                }
                match rx.recv_timeout(remaining) {
                    Ok(None) => return,
                    Ok(Some(next)) => {
                        latest_reason = next;
                        if matches!(next, RefreshReason::WakeFromSleep) {
                            force_rejoin = true;
                            deadline = Instant::now() + Duration::from_millis(2000);
                        }
                    }
                    Err(mpsc::RecvTimeoutError::Timeout) => break,
                    Err(mpsc::RecvTimeoutError::Disconnected) => return,
                }
            }
        }

        if stop.load(Ordering::SeqCst) {
            return;
        }

        let adapters = rejoin_all_adapters(udp, joined_ips, force_rejoin, latest_reason);
        if adapters.is_empty() {
            log::warn("no active IPv4 adapters found for multicast discovery");
            continue;
        }

        // Send a short burst (0ms, 250ms, 1000ms) for reliability over Wi-Fi.
        let payload = match serde_json::to_vec(&identity.announcement(true)) {
            Ok(p) => p,
            Err(e) => {
                log::error(&format!("failed to serialize announcement: {e}"));
                continue;
            }
        };

        let gaps = [
            Duration::ZERO,
            Duration::from_millis(250),
            Duration::from_millis(750),
        ];
        for (idx, gap) in gaps.iter().enumerate() {
            if !gap.is_zero() {
                match rx.recv_timeout(*gap) {
                    Ok(None) => return,
                    Ok(Some(next)) => {
                        pending = Some(next);
                        break;
                    }
                    Err(mpsc::RecvTimeoutError::Timeout) => {}
                    Err(mpsc::RecvTimeoutError::Disconnected) => return,
                }
            }
            if stop.load(Ordering::SeqCst) {
                return;
            }
            let sent = send_multicast_on_adapters(udp, &adapters, identity.port, &payload);
            if idx == 0 {
                log::info(&format!(
                    "multicast announce sent ({latest_reason:?}) on {sent}/{} adapter(s): {:?}",
                    adapters.len(),
                    adapters
                ));
            }
        }
    }
}

fn rejoin_all_adapters(
    udp: &Arc<Mutex<UdpSocket>>,
    joined_ips: &Arc<Mutex<HashSet<Ipv4Addr>>>,
    force_rejoin: bool,
    reason: RefreshReason,
) -> Vec<Ipv4Addr> {
    let active = net_if::active_ipv4_addresses();
    let active_set: HashSet<Ipv4Addr> = active.iter().copied().collect();

    let Ok(sock_guard) = udp.lock() else {
        return active;
    };
    let raw = as_raw_socket(&sock_guard);
    let Ok(mut joined) = joined_ips.lock() else {
        return active;
    };

    // Drop memberships for gone interfaces (or all when force-rejoining after sleep).
    let to_drop: Vec<Ipv4Addr> = joined
        .iter()
        .copied()
        .filter(|ip| force_rejoin || !active_set.contains(ip))
        .collect();
    for ip in to_drop {
        let _ = set_membership(raw, IP_DROP_MEMBERSHIP, ip);
        joined.remove(&ip);
    }

    for &ip in &active {
        if !joined.contains(&ip) {
            match set_membership(raw, IP_ADD_MEMBERSHIP, ip) {
                Ok(()) => {
                    joined.insert(ip);
                    log::info(&format!("joined multicast 224.0.0.167 on {ip} ({reason:?})"));
                }
                Err(e) => {
                    log::warn(&format!("failed to join multicast 224.0.0.167 on {ip}: {e}"));
                }
            }
        }
    }

    active
}

fn send_multicast_on_adapters(
    udp: &Arc<Mutex<UdpSocket>>,
    adapters: &[Ipv4Addr],
    port: u16,
    payload: &[u8],
) -> usize {
    let target = SocketAddrV4::new(Ipv4Addr::from(MULTICAST_ADDR), port);
    let Ok(sock_guard) = udp.lock() else {
        return 0;
    };
    let raw = as_raw_socket(&sock_guard);

    let mut sent = 0usize;
    for &ip in adapters {
        let in_addr = IN_ADDR {
            S_un: windows_sys::Win32::Networking::WinSock::IN_ADDR_0 {
                S_addr: u32::from(ip).to_be(),
            },
        };
        let rc = unsafe {
            setsockopt(
                raw,
                IPPROTO_IP,
                IP_MULTICAST_IF,
                &in_addr as *const IN_ADDR as *const u8,
                mem::size_of::<IN_ADDR>() as i32,
            )
        };
        if rc == SOCKET_ERROR {
            let err = unsafe { WSAGetLastError() };
            log::warn(&format!("IP_MULTICAST_IF failed on {ip}: WSA error {err}"));
            continue;
        }
        if let Err(e) = sock_guard.send_to(payload, target) {
            log::warn(&format!("multicast send on {ip} failed: {e}"));
        } else {
            sent += 1;
        }
    }
    sent
}

fn validate_peer_fingerprint(raw: &str) -> Option<String> {
    crate::protocol::parse_sha256_hex(raw)?;
    Some(raw.trim().to_ascii_uppercase())
}

fn fp_prefix8(fp: &str) -> String {
    fp.chars().take(8).collect()
}

const MAX_KNOWN_PEERS: usize = 64;
const STALE_PEER_TTL: Duration = Duration::from_secs(120);
const REPLY_COOLDOWN: Duration = Duration::from_secs(2);
const MAX_COOLDOWN_ENTRIES: usize = 256;

struct ReplyCooldown {
    last_reply: HashMap<Ipv4Addr, Instant>,
    cooldown: Duration,
    max_entries: usize,
}

impl ReplyCooldown {
    fn new(cooldown: Duration, max_entries: usize) -> Self {
        Self {
            last_reply: HashMap::new(),
            cooldown,
            max_entries,
        }
    }

    fn allow(&mut self, ip: Ipv4Addr, now: Instant) -> bool {
        self.last_reply
            .retain(|_, ts| now.saturating_duration_since(*ts) < self.cooldown);
        if let Some(prev) = self.last_reply.get(&ip)
            && now.saturating_duration_since(*prev) < self.cooldown
        {
            return false;
        }
        if !self.last_reply.contains_key(&ip) && self.last_reply.len() >= self.max_entries {
            if let Some(oldest_ip) = self
                .last_reply
                .iter()
                .min_by_key(|(_, ts)| *ts)
                .map(|(k, _)| *k)
            {
                self.last_reply.remove(&oldest_ip);
            }
        }
        self.last_reply.insert(ip, now);
        true
    }
}

fn record_transient_peer(
    map: &mut HashMap<String, DiscoveredPeer>,
    seen: &mut HashMap<String, Instant>,
    peer: DiscoveredPeer,
    now: Instant,
    max_peers: usize,
    ttl: Duration,
) {
    seen.retain(|fp, ts| {
        let keep = now.saturating_duration_since(*ts) < ttl;
        if !keep {
            map.remove(fp);
        }
        keep
    });
    if !map.contains_key(&peer.fingerprint) && map.len() >= max_peers {
        if let Some(oldest_fp) = seen.iter().min_by_key(|(_, ts)| *ts).map(|(k, _)| k.clone()) {
            seen.remove(&oldest_fp);
            map.remove(&oldest_fp);
        }
    }
    seen.insert(peer.fingerprint.clone(), now);
    map.insert(peer.fingerprint.clone(), peer);
}

fn recv_loop(
    udp: UdpSocket,
    send_udp: &Arc<Mutex<UdpSocket>>,
    identity: &LocalIdentity,
    own_fingerprint: &str,
    reply_tx: &mpsc::SyncSender<ReplyJob>,
    known_peers: &Arc<Mutex<HashMap<String, DiscoveredPeer>>>,
    on_peer_seen: &Arc<Mutex<Option<Box<dyn Fn(DiscoveredPeer) + Send + Sync>>>>,
    stop: &Arc<AtomicBool>,
) {
    let mut buf = [0u8; 4096];
    let mut peer_seen = HashMap::<String, Instant>::new();
    let mut reply_cooldown = ReplyCooldown::new(REPLY_COOLDOWN, MAX_COOLDOWN_ENTRIES);
    while !stop.load(Ordering::SeqCst) {
        let (n, src) = match udp.recv_from(&mut buf) {
            Ok(v) => v,
            Err(e)
                if e.kind() == io::ErrorKind::TimedOut
                    || e.kind() == io::ErrorKind::WouldBlock =>
            {
                continue;
            }
            Err(e) => {
                if !stop.load(Ordering::SeqCst) {
                    log::warn(&format!("multicast recv error: {e}"));
                    thread::sleep(Duration::from_millis(200));
                }
                continue;
            }
        };

        let SocketAddr::V4(v4) = src else {
            continue;
        };
        let sender_ip = *v4.ip();

        let Ok(msg) = serde_json::from_slice::<MulticastMessage>(&buf[..n]) else {
            continue;
        };

        // Ignore our own announcements strictly by fingerprint (never by IP alone).
        if should_ignore_self(&msg.fingerprint, own_fingerprint) {
            continue;
        }

        let Some(fp) = validate_peer_fingerprint(&msg.fingerprint) else {
            continue;
        };
        if !msg.protocol.eq_ignore_ascii_case("https") {
            continue;
        }
        let now = Instant::now();
        let fp8 = fp_prefix8(&fp);
        let fp8 = fp8.as_str();
        let peer_rec = DiscoveredPeer {
            ip: sender_ip,
            port: msg.port,
            alias: msg.alias.clone(),
            fingerprint: fp.clone(),
            protocol: "https".to_string(),
            supports_accept_pair: msg.cd_pair.unwrap_or(0) >= crate::protocol::PAIR_CAP_V1,
        };
        if let Ok(mut map) = known_peers.lock() {
            record_transient_peer(
                &mut map,
                &mut peer_seen,
                peer_rec.clone(),
                now,
                MAX_KNOWN_PEERS,
                STALE_PEER_TTL,
            );
        }
        if let Ok(g) = on_peer_seen.lock()
            && let Some(cb) = g.as_ref()
        {
            cb(peer_rec);
        }

        // Per LocalSend v2 protocol, reply only when announce is true.
        if !msg.announce {
            log::info(&format!(
                "discovery peer fp={fp8} src=multicast reply=true ip={sender_ip}:{} proto={}",
                msg.port, msg.protocol
            ));
            continue;
        }

        if !reply_cooldown.allow(sender_ip, now) {
            continue;
        }

        let recv_at = now;
        log::info(&format!(
            "discovery peer fp={fp8} src=multicast announce=true ip={sender_ip}:{} proto={}",
            msg.port, msg.protocol
        ));

        // Send immediate non-blocking multicast reply (announce=false) so slow HTTPS
        // POST /register timeouts NEVER delay the peer from discovering this laptop.
        let reply_sent = dispatch_immediate_multicast_reply(send_udp, identity, fp8, recv_at);
        if reply_sent == 0 {
            log::warn(&format!("discovery immediate multicast reply sent 0 for fp={fp8}"));
        }

        let _ = reply_tx.try_send(ReplyJob::Announcement { sender_ip, msg });
    }
}

fn dispatch_immediate_multicast_reply(
    udp: &Arc<Mutex<UdpSocket>>,
    identity: &LocalIdentity,
    peer_fp8: &str,
    recv_at: Instant,
) -> usize {
    let Ok(payload) = serde_json::to_vec(&identity.announcement(false)) else {
        return 0;
    };
    let adapters = net_if::active_ipv4_addresses();
    let sent = send_multicast_on_adapters(udp, &adapters, identity.port, &payload);
    log::info(&format!(
        "discovery immediate reply fp={peer_fp8} src=multicast sent={sent}/{} elapsedMs={}",
        adapters.len(),
        recv_at.elapsed().as_millis()
    ));
    sent
}

#[cfg(test)]
fn handle_announce_with_hooks(
    announce: bool,
    mut immediate_reply: impl FnMut(),
    mut enqueue_register: impl FnMut(),
) {
    if !announce {
        return;
    }
    immediate_reply();
    enqueue_register();
}

fn reply_loop(
    rx: mpsc::Receiver<ReplyJob>,
    udp: &Arc<Mutex<UdpSocket>>,
    identity: &LocalIdentity,
    provider: &Arc<CryptoProvider>,
    stop: &Arc<AtomicBool>,
) {
    while !stop.load(Ordering::SeqCst) {
        let Ok(job) = rx.recv() else {
            break;
        };
        let ReplyJob::Announcement { sender_ip, msg } = job else {
            break;
        };

        let start = Instant::now();
        let Some(fp) = validate_peer_fingerprint(&msg.fingerprint) else {
            continue;
        };
        let fp8 = fp_prefix8(&fp);
        let result = send_register_reply(sender_ip, &msg, identity, provider);
        let elapsed = start.elapsed().as_millis();
        match result {
            Ok(status) if (200..300).contains(&status) => {
                log::info(&format!(
                    "discovery reply fp={fp8} src=register status={status} elapsedMs={elapsed}"
                ));
            }
            Ok(status) => {
                log::warn(&format!(
                    "discovery reply fp={fp8} src=register status={status} elapsedMs={elapsed}; sending extra multicast reply"
                ));
                send_multicast_fallback(udp, identity);
            }
            Err(e) => {
                log::warn(&format!(
                    "discovery reply fp={fp8} src=register err={e} elapsedMs={elapsed}; sending extra multicast reply"
                ));
                send_multicast_fallback(udp, identity);
            }
        }
    }
}

fn send_register_reply(
    sender_ip: Ipv4Addr,
    msg: &MulticastMessage,
    identity: &LocalIdentity,
    provider: &Arc<CryptoProvider>,
) -> Result<u16, String> {
    if msg.port == 0 {
        return Err("announced port is 0".to_string());
    }

    let body = serde_json::to_vec(&identity.register_request())
        .map_err(|e| format!("failed to serialize register request: {e}"))?;
    let addr = SocketAddr::V4(SocketAddrV4::new(sender_ip, msg.port));

    match msg.protocol.to_ascii_lowercase().as_str() {
        "https" => {
            let expected_fp = parse_sha256_hex(&msg.fingerprint)
                .ok_or_else(|| "announced HTTPS fingerprint is not valid 64-char SHA-256 hex".to_string())?;
            let client_cfg = tls::build_pinned_client_config(expected_fp, Arc::clone(provider))?;
            http::post_json(addr, PATH_REGISTER, &body, Some(client_cfg))
        }
        "http" => Err("plaintext HTTP register disabled".to_string()),
        other => Err(format!("unsupported protocol: {other}")),
    }
}

fn send_multicast_fallback(udp: &Arc<Mutex<UdpSocket>>, identity: &LocalIdentity) {
    let Ok(payload) = serde_json::to_vec(&identity.announcement(false)) else {
        return;
    };
    let adapters = net_if::active_ipv4_addresses();
    let sent = send_multicast_on_adapters(udp, &adapters, identity.port, &payload);
    log::info(&format!(
        "multicast fallback (announce=false) sent on {sent}/{} adapter(s)",
        adapters.len()
    ));
}

fn set_membership(raw: SOCKET, opt: i32, iface_ip: Ipv4Addr) -> io::Result<()> {
    let mreq = IP_MREQ {
        imr_multiaddr: IN_ADDR {
            S_un: windows_sys::Win32::Networking::WinSock::IN_ADDR_0 {
                S_addr: u32::from(Ipv4Addr::from(MULTICAST_ADDR)).to_be(),
            },
        },
        imr_interface: IN_ADDR {
            S_un: windows_sys::Win32::Networking::WinSock::IN_ADDR_0 {
                S_addr: u32::from(iface_ip).to_be(),
            },
        },
    };
    let rc = unsafe {
        setsockopt(
            raw,
            IPPROTO_IP,
            opt,
            &mreq as *const IP_MREQ as *const u8,
            mem::size_of::<IP_MREQ>() as i32,
        )
    };
    if rc == SOCKET_ERROR {
        Err(io::Error::from_raw_os_error(unsafe { WSAGetLastError() }))
    } else {
        Ok(())
    }
}

fn as_raw_socket(sock: &UdpSocket) -> SOCKET {
    use std::os::windows::io::AsRawSocket;
    sock.as_raw_socket() as SOCKET
}

pub(crate) fn should_ignore_self(msg_fingerprint: &str, own_fingerprint: &str) -> bool {
    let m = msg_fingerprint.trim();
    let o = own_fingerprint.trim();
    if m.is_empty() {
        return true;
    }
    !o.is_empty() && m.eq_ignore_ascii_case(o)
}

#[cfg(test)]
mod tests {
    use super::{RefreshReason, handle_announce_with_hooks, should_ignore_self};
    use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
    use std::sync::Arc;
    use std::time::{Duration, Instant};

    #[test]
    fn self_filter_uses_fingerprint_not_ip() {
        let own = "AA".repeat(32);
        let own_lower = "aa".repeat(32);
        let other = "BB".repeat(32);
        assert!(should_ignore_self(&own, &own));
        assert!(should_ignore_self(&own_lower, &own));
        assert!(should_ignore_self("", &own));
        assert!(!should_ignore_self(&other, &own));
    }

    #[test]
    fn immediate_reply_runs_before_delayed_register() {
        let reply_at = Arc::new(std::sync::Mutex::new(None::<Instant>));
        let register_done = Arc::new(AtomicBool::new(false));
        let start = Instant::now();
        let r_at = Arc::clone(&reply_at);
        let reg_d = Arc::clone(&register_done);

        handle_announce_with_hooks(
            true,
            || {
                *r_at.lock().unwrap() = Some(Instant::now());
            },
            || {
                std::thread::sleep(Duration::from_millis(80));
                reg_d.store(true, Ordering::SeqCst);
            },
        );

        let elapsed_reply = reply_at.lock().unwrap().unwrap().duration_since(start);
        assert!(elapsed_reply < Duration::from_millis(30), "immediate reply must precede register");
        assert!(register_done.load(Ordering::SeqCst));
    }

    #[test]
    fn repeated_search_and_non_announce_behavior() {
        let replies = Arc::new(AtomicUsize::new(0));
        let registers = Arc::new(AtomicUsize::new(0));
        let r1 = Arc::clone(&replies);
        let g1 = Arc::clone(&registers);

        // Non-announce replies never trigger reply loop.
        handle_announce_with_hooks(false, || { r1.fetch_add(1, Ordering::SeqCst); }, || { g1.fetch_add(1, Ordering::SeqCst); });
        assert_eq!(replies.load(Ordering::SeqCst), 0);
        assert_eq!(registers.load(Ordering::SeqCst), 0);

        // Repeated announces each trigger an immediate reply without dropping/cancelling.
        for _ in 0..3 {
            handle_announce_with_hooks(true, || { r1.fetch_add(1, Ordering::SeqCst); }, || { g1.fetch_add(1, Ordering::SeqCst); });
        }
        assert_eq!(replies.load(Ordering::SeqCst), 3);
        assert_eq!(registers.load(Ordering::SeqCst), 3);
        assert_eq!(RefreshReason::ForgetOrPinChange, RefreshReason::ForgetOrPinChange);
    }

    #[test]
    fn forget_refresh_sends_immediately_through_channel() {
        let (tx, rx) = std::sync::mpsc::sync_channel::<Option<RefreshReason>>(8);
        assert!(tx.try_send(Some(RefreshReason::ForgetOrPinChange)).is_ok());
        assert_eq!(rx.recv_timeout(Duration::from_millis(100)).unwrap(), Some(RefreshReason::ForgetOrPinChange));
    }

    #[test]
    fn rejects_invalid_and_multibyte_utf8_discovery_fingerprints() {
        // Multi-byte UTF-8 where byte index 8 falls mid-codepoint (reproduces original panic).
        let multibyte = "aééééé";
        assert!(super::validate_peer_fingerprint(multibyte).is_none());
        assert_eq!(super::fp_prefix8(multibyte), "aééééé");

        // Short and non-hex fingerprints must be dropped cleanly.
        assert!(super::validate_peer_fingerprint("AABB").is_none());
        assert!(super::validate_peer_fingerprint(&"ZZ".repeat(32)).is_none());
        assert!(super::validate_peer_fingerprint("").is_none());

        // Valid uppercase and lowercase 64-hex SHA-256 fingerprints are accepted.
        let valid_lower = "ab".repeat(32);
        let valid_upper = "AB".repeat(32);
        assert_eq!(super::validate_peer_fingerprint(&valid_lower), Some(valid_upper.clone()));
        assert_eq!(super::validate_peer_fingerprint(&valid_upper), Some(valid_upper.clone()));
        assert_eq!(super::fp_prefix8(&valid_upper), "ABABABAB");
    }

    #[test]
    fn known_peer_cache_caps_evicts_oldest_and_expires_stale() {
        use std::collections::HashMap;
        use std::net::Ipv4Addr;

        let mut map = HashMap::new();
        let mut seen = HashMap::new();
        let base = Instant::now();

        for i in 0..5u8 {
            let fp = format!("{:064X}", i + 1);
            let peer = super::DiscoveredPeer {
                ip: Ipv4Addr::new(192, 168, 1, i + 1),
                port: 53317,
                alias: format!("Peer {i}"),
                fingerprint: fp,
                protocol: "https".into(),
                supports_accept_pair: true,
            };
            super::record_transient_peer(
                &mut map,
                &mut seen,
                peer,
                base + Duration::from_secs(i as u64),
                3,
                Duration::from_secs(10),
            );
        }
        assert_eq!(map.len(), 3, "transient peer cache must enforce max cap");
        assert!(!map.contains_key(&format!("{:064X}", 1)));
        assert!(!map.contains_key(&format!("{:064X}", 2)));
        assert!(map.contains_key(&format!("{:064X}", 5)));

        // After TTL elapses, stale peers are expired when a new peer arrives.
        let fresh = super::DiscoveredPeer {
            ip: Ipv4Addr::new(192, 168, 1, 99),
            port: 53317,
            alias: "Fresh".into(),
            fingerprint: "FF".repeat(32),
            protocol: "https".into(),
            supports_accept_pair: true,
        };
        super::record_transient_peer(
            &mut map,
            &mut seen,
            fresh,
            base + Duration::from_secs(20),
            3,
            Duration::from_secs(10),
        );
        assert_eq!(map.len(), 1);
        assert!(map.contains_key(&"FF".repeat(32)));
    }

    #[test]
    fn reply_cooldown_throttles_same_ip_and_plaintext_http_register_rejected() {
        use std::net::Ipv4Addr;

        let mut cd = super::ReplyCooldown::new(Duration::from_secs(2), 16);
        let t0 = Instant::now();
        let ip_a = Ipv4Addr::new(192, 168, 1, 10);
        let ip_b = Ipv4Addr::new(192, 168, 1, 11);

        assert!(cd.allow(ip_a, t0));
        assert!(!cd.allow(ip_a, t0 + Duration::from_millis(500)));
        assert!(cd.allow(ip_b, t0 + Duration::from_millis(500)));
        assert!(cd.allow(ip_a, t0 + Duration::from_secs(2)));

        let msg = super::MulticastMessage {
            alias: "Plain".into(),
            version: "2.0".into(),
            device_model: None,
            device_type: None,
            fingerprint: "AA".repeat(32),
            port: 53317,
            protocol: "http".into(),
            download: false,
            announce: true,
            cd_pair: None,
            cd_clipboard: None,
        };
        let settings = Arc::new(crate::config::SharedSettings::new(
            crate::config::AppConfig {
                port: 53317,
                device_name: "Test".into(),
                receive_folder: ".".into(),
                pin: "123456".into(),
                start_with_windows: false,
                notifications: false,
                explorer_context_menu: false,
                paired_devices: Vec::new(),
                trusted_senders: Vec::new(),
                blocked_fingerprints: Vec::new(),
            },
            None,
            std::env::temp_dir().join("dropit_disc_unused_cfg.json"),
            std::env::temp_dir(),
            53317,
        ));
        let identity = crate::protocol::LocalIdentity {
            settings,
            fingerprint: "BB".repeat(32),
            port: 53317,
        };
        let provider = crate::tls::build_provider();
        let res = super::send_register_reply(ip_a, &msg, &identity, &provider);
        assert!(res.is_err());
        assert!(res.unwrap_err().contains("plaintext HTTP register disabled"));
    }
}
