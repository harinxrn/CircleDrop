use std::collections::HashMap;
use std::io::{self, Read, Write};
use std::mem;
use std::net::{IpAddr, SocketAddr, TcpListener, TcpStream};
use std::os::windows::io::FromRawSocket;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

use rustls::{ServerConfig, ServerConnection, StreamOwned};
use windows_sys::Win32::Networking::WinSock::{
    AF_INET, INVALID_SOCKET, IPPROTO_TCP, SO_EXCLUSIVEADDRUSE, SOCK_STREAM, SOCKADDR,
    SOCKADDR_IN, SOCKET, SOCKET_ERROR, SOL_SOCKET, WSAGetLastError, bind, closesocket, listen,
    setsockopt, socket,
};

use crate::clipboard::{self, ClipboardLimiter, MAX_CLIPBOARD_BYTES};
use crate::http::{self, IO_TIMEOUT, MAX_REGISTER_BODY_BYTES, UPLOAD_IO_TIMEOUT};
use crate::log;
use crate::pairing::PairingManager;
use crate::protocol::{
    LocalIdentity, PATH_CANCEL, PATH_CLIPBOARD, PATH_INFO, PATH_PAIR_CONFIRM, PATH_PAIR_REVEAL,
    PATH_PAIR_START, PATH_PAIR_STATUS, PATH_PREPARE_UPLOAD, PATH_REGISTER, PATH_UPLOAD,
    RegisterRequest,
};
use crate::transfer::{HttpReply, MAX_PREPARE_BODY_BYTES, TransferManager};

const MAX_CONCURRENT_CONNS: usize = 16;
const MAX_CONCURRENT_PER_IP: usize = 6;
const HEADER_DEADLINE: Duration = Duration::from_secs(6);
const MAX_PAIR_BODY_BYTES: usize = 8 * 1024;

struct ConnectionLimiter {
    max_total: usize,
    max_per_ip: usize,
    inner: Mutex<(usize, HashMap<IpAddr, usize>)>,
}

struct ConnectionPermit {
    limiter: Arc<ConnectionLimiter>,
    ip: IpAddr,
}

impl Drop for ConnectionPermit {
    fn drop(&mut self) {
        if let Ok(mut g) = self.limiter.inner.lock() {
            g.0 = g.0.saturating_sub(1);
            if let Some(c) = g.1.get_mut(&self.ip) {
                if *c <= 1 {
                    g.1.remove(&self.ip);
                } else {
                    *c -= 1;
                }
            }
        }
    }
}

impl ConnectionLimiter {
    fn new(max_total: usize, max_per_ip: usize) -> Self {
        Self {
            max_total,
            max_per_ip,
            inner: Mutex::new((0, HashMap::new())),
        }
    }

    fn try_acquire(self: &Arc<Self>, ip: IpAddr) -> Option<ConnectionPermit> {
        let mut g = self.inner.lock().ok()?;
        if g.0 >= self.max_total {
            return None;
        }
        let per_ip = g.1.get(&ip).copied().unwrap_or(0);
        if per_ip >= self.max_per_ip {
            return None;
        }
        g.0 += 1;
        g.1.insert(ip, per_ip + 1);
        Some(ConnectionPermit {
            limiter: Arc::clone(self),
            ip,
        })
    }
}

/// Enforces a hard total wall-clock deadline across TLS handshake + HTTP headers
/// so Slowloris drips cannot hold a worker indefinitely. Once headers are parsed,
/// `clear_deadline()` restores the normal idle upload timeout.
struct DeadlineStream {
    stream: TcpStream,
    deadline: Option<Instant>,
}

impl DeadlineStream {
    fn new(stream: TcpStream, deadline: Duration) -> Self {
        let _ = stream.set_read_timeout(Some(deadline));
        Self {
            stream,
            deadline: Some(Instant::now() + deadline),
        }
    }

    fn clear_deadline(&mut self, idle_timeout: Duration) {
        self.deadline = None;
        let _ = self.stream.set_read_timeout(Some(idle_timeout));
    }
}

impl Read for DeadlineStream {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if let Some(dl) = self.deadline {
            let now = Instant::now();
            if now >= dl {
                return Err(io::Error::new(
                    io::ErrorKind::TimedOut,
                    "header deadline exceeded",
                ));
            }
            let rem = dl.duration_since(now);
            let _ = self.stream.set_read_timeout(Some(rem));
        }
        self.stream.read(buf)
    }
}

impl Write for DeadlineStream {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        self.stream.write(buf)
    }

    fn flush(&mut self) -> io::Result<()> {
        self.stream.flush()
    }
}

pub struct HttpsServer {
    port: u16,
    stop: Arc<AtomicBool>,
    on_clipboard: Arc<std::sync::Mutex<Option<Box<dyn Fn(String) + Send + Sync>>>>,
    thread: Option<JoinHandle<()>>,
}

impl HttpsServer {
    /// Binds TCP `0.0.0.0:<port>` with `SO_EXCLUSIVEADDRUSE` so an existing
    /// listener (such as official LocalSend) is detected immediately instead of
    /// silently sharing the port.
    pub fn bind_listener(port: u16) -> io::Result<TcpListener> {
        unsafe {
            let s: SOCKET = socket(AF_INET as i32, SOCK_STREAM, IPPROTO_TCP);
            if s == INVALID_SOCKET {
                return Err(io::Error::from_raw_os_error(WSAGetLastError()));
            }

            let exclusive: i32 = 1;
            let _ = setsockopt(
                s,
                SOL_SOCKET,
                SO_EXCLUSIVEADDRUSE,
                &exclusive as *const i32 as *const u8,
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

            if listen(s, 16) == SOCKET_ERROR {
                let err = io::Error::from_raw_os_error(WSAGetLastError());
                closesocket(s);
                return Err(err);
            }

            Ok(TcpListener::from_raw_socket(s as _))
        }
    }

    pub fn start(
        listener: TcpListener,
        tls_config: Arc<ServerConfig>,
        identity: LocalIdentity,
        transfers: Arc<TransferManager>,
        pairing: Arc<PairingManager>,
    ) -> Result<Self, String> {
        let port = identity.port;
        let stop = Arc::new(AtomicBool::new(false));
        let conn_limiter = Arc::new(ConnectionLimiter::new(MAX_CONCURRENT_CONNS, MAX_CONCURRENT_PER_IP));
        let limiter = Arc::new(ClipboardLimiter::new());
        let on_clipboard: Arc<std::sync::Mutex<Option<Box<dyn Fn(String) + Send + Sync>>>> =
            Arc::new(std::sync::Mutex::new(None));

        let thread = {
            let stop = Arc::clone(&stop);
            let on_clip = Arc::clone(&on_clipboard);
            thread::Builder::new()
                .name("dropit-https".into())
                .spawn(move || {
                    accept_loop(
                        listener,
                        tls_config,
                        identity,
                        transfers,
                        pairing,
                        limiter,
                        on_clip,
                        stop,
                        conn_limiter,
                    )
                })
                .map_err(|e| format!("failed to spawn HTTPS server thread: {e}"))?
        };

        Ok(Self {
            port,
            stop,
            on_clipboard,
            thread: Some(thread),
        })
    }

    pub fn set_clipboard_callback(&self, cb: impl Fn(String) + Send + Sync + 'static) {
        if let Ok(mut g) = self.on_clipboard.lock() {
            *g = Some(Box::new(cb));
        }
    }

    pub fn shutdown(&mut self) {
        if self.stop.swap(true, Ordering::SeqCst) {
            return;
        }
        // Wake blocking accept() immediately via loopback connect.
        let _ = TcpStream::connect(("127.0.0.1", self.port));
        if let Some(h) = self.thread.take() {
            let _ = h.join();
        }
    }
}

impl Drop for HttpsServer {
    fn drop(&mut self) {
        self.shutdown();
    }
}

fn accept_loop(
    listener: TcpListener,
    tls_config: Arc<ServerConfig>,
    identity: LocalIdentity,
    transfers: Arc<TransferManager>,
    pairing: Arc<PairingManager>,
    limiter: Arc<ClipboardLimiter>,
    on_clipboard: Arc<std::sync::Mutex<Option<Box<dyn Fn(String) + Send + Sync>>>>,
    stop: Arc<AtomicBool>,
    conn_limiter: Arc<ConnectionLimiter>,
) {
    loop {
        match listener.accept() {
            Ok((stream, peer_addr)) => {
                if stop.load(Ordering::SeqCst) {
                    break;
                }
                let Some(permit) = conn_limiter.try_acquire(peer_addr.ip()) else {
                    log::warn(&format!("connection limit reached; dropping {peer_addr}"));
                    continue;
                };

                let tls_config = Arc::clone(&tls_config);
                let identity = identity.clone();
                let transfers = Arc::clone(&transfers);
                let pairing = Arc::clone(&pairing);
                let lim = Arc::clone(&limiter);
                let clip_cb = Arc::clone(&on_clipboard);

                let spawn_res = thread::Builder::new()
                    .name("dropit-conn".into())
                    .spawn(move || {
                        let _permit = permit;
                        handle_connection(stream, peer_addr, tls_config, &identity, &transfers, &pairing, &lim, &clip_cb);
                    });
                if let Err(e) = spawn_res {
                    log::error(&format!("failed to spawn connection thread: {e}"));
                }
            }
            Err(e) => {
                if stop.load(Ordering::SeqCst) {
                    break;
                }
                log::warn(&format!("TCP accept error: {e}"));
            }
        }
    }
}

fn handle_connection(
    stream: TcpStream,
    peer_addr: SocketAddr,
    tls_config: Arc<ServerConfig>,
    identity: &LocalIdentity,
    transfers: &Arc<TransferManager>,
    pairing: &Arc<PairingManager>,
    limiter: &Arc<ClipboardLimiter>,
    on_clipboard: &Arc<std::sync::Mutex<Option<Box<dyn Fn(String) + Send + Sync>>>>,
) {
    let _ = stream.set_write_timeout(Some(IO_TIMEOUT));
    let _ = stream.set_nodelay(true);
    let deadline_stream = DeadlineStream::new(stream, HEADER_DEADLINE);

    let conn = match ServerConnection::new(tls_config) {
        Ok(c) => c,
        Err(e) => {
            log::warn(&format!("TLS server init failed for {peer_addr}: {e}"));
            return;
        }
    };
    let tls = StreamOwned::new(conn, deadline_stream);

    let (head, mut reader) = match http::read_request_head(tls) {
        Ok(v) => v,
        Err((status, msg)) => {
            log::warn(&format!("bad HTTP request from {peer_addr}: {status} {msg}"));
            return;
        }
    };

    // Headers completed within the deadline; switch to normal idle timeout for streaming uploads.
    reader.get_mut().sock.clear_deadline(UPLOAD_IO_TIMEOUT);

    // Extract peer certificate SHA-256 directly from the live TLS session on every request.
    let client_fp: Option<String> = reader
        .get_ref()
        .conn
        .peer_certificates()
        .and_then(|certs| certs.first())
        .map(|der| crate::certs::cert_sha256_hex(der.as_ref()));

    // NOTE: Never log `head.query` because it may contain `?pin=` or `?token=`.
    let reply = match (head.method.as_str(), head.path.as_str()) {
        ("POST", PATH_REGISTER) => {
            match http::read_body_bytes(&mut reader, &head, MAX_REGISTER_BODY_BYTES) {
                Ok(body) => handle_register(peer_addr, &body, identity),
                Err((s, m)) => HttpReply::text(s, m, m),
            }
        }
        ("GET", PATH_INFO) => handle_info(peer_addr, identity),
        ("POST", PATH_PAIR_START) => {
            match http::read_body_bytes(&mut reader, &head, MAX_PAIR_BODY_BYTES) {
                Ok(body) => pairing.handle_start(peer_addr.ip(), client_fp.as_deref(), &body),
                Err((s, m)) => HttpReply::text(s, m, m),
            }
        }
        ("POST", PATH_PAIR_REVEAL) => {
            match http::read_body_bytes(&mut reader, &head, MAX_PAIR_BODY_BYTES) {
                Ok(body) => pairing.handle_reveal(peer_addr.ip(), client_fp.as_deref(), &body),
                Err((s, m)) => HttpReply::text(s, m, m),
            }
        }
        ("POST", PATH_PAIR_CONFIRM) => {
            match http::read_body_bytes(&mut reader, &head, MAX_PAIR_BODY_BYTES) {
                Ok(body) => pairing.handle_confirm(peer_addr.ip(), client_fp.as_deref(), &body),
                Err((s, m)) => HttpReply::text(s, m, m),
            }
        }
        ("GET", PATH_PAIR_STATUS) => {
            pairing.handle_status(peer_addr.ip(), client_fp.as_deref(), head.query.as_deref())
        }
        ("POST", PATH_CLIPBOARD) => {
            match http::read_body_bytes(&mut reader, &head, MAX_CLIPBOARD_BYTES) {
                Ok(body) => match clipboard::authorize_and_parse(
                    peer_addr.ip(),
                    client_fp.as_deref(),
                    &body,
                    &identity.settings,
                    limiter,
                    std::time::Instant::now(),
                ) {
                    Ok((sender_alias, text)) => match clipboard::write_windows_clipboard_text(&text) {
                        Ok(()) => {
                            if let Ok(g) = on_clipboard.lock()
                                && let Some(cb) = g.as_ref()
                            {
                                cb(sender_alias);
                            }
                            HttpReply::text(200, "OK", "OK")
                        }
                        Err(_) => HttpReply::text(500, "Internal Server Error", "Clipboard unavailable"),
                    },
                    Err(reply) => reply,
                },
                Err((s, m)) => HttpReply::text(s, m, m),
            }
        }
        ("POST", PATH_PREPARE_UPLOAD) => {
            log::info(&format!(
                "prepare-upload from {} hasClientCert={}",
                peer_addr.ip(),
                client_fp.is_some()
            ));
            match http::read_body_bytes(&mut reader, &head, MAX_PREPARE_BODY_BYTES) {
                Ok(body) => transfers.handle_prepare_upload_with_cert(
                    peer_addr.ip(),
                    head.query.as_deref(),
                    &body,
                    client_fp.as_deref(),
                ),
                Err((s, m)) => HttpReply::text(s, m, m),
            }
        }
        ("POST", PATH_UPLOAD) => transfers.handle_upload_with_cert(
            peer_addr.ip(),
            head.query.as_deref(),
            &head,
            &mut reader,
            client_fp.as_deref(),
        ),
        ("POST", PATH_CANCEL) => transfers.handle_cancel_with_cert(
            peer_addr.ip(),
            head.query.as_deref(),
            client_fp.as_deref(),
        ),
        (_, PATH_REGISTER)
        | (_, PATH_INFO)
        | (_, PATH_PREPARE_UPLOAD)
        | (_, PATH_UPLOAD)
        | (_, PATH_CANCEL)
        | (_, PATH_PAIR_START)
        | (_, PATH_PAIR_REVEAL)
        | (_, PATH_PAIR_CONFIRM)
        | (_, PATH_PAIR_STATUS)
        | (_, PATH_CLIPBOARD) => {
            HttpReply::text(405, "Method Not Allowed", "Method Not Allowed")
        }
        _ => HttpReply::text(404, "Not Found", "Not Found"),
    };

    let mut tls = reader.into_inner();
    if let Some(json) = reply.json_body {
        let _ = http::write_json_response(&mut tls, reply.status, reply.reason, &json);
    } else if let Some(text) = reply.text_body {
        let _ = http::write_text_response(&mut tls, reply.status, reply.reason, text);
    } else {
        let _ = http::write_empty_response(&mut tls, reply.status, reply.reason);
    }

    tls.conn.send_close_notify();
    let _ = io::Write::flush(&mut tls);
}

fn handle_register(
    peer_addr: SocketAddr,
    body: &[u8],
    identity: &LocalIdentity,
) -> HttpReply {
    let peer: RegisterRequest = match serde_json::from_slice(body) {
        Ok(p) => p,
        Err(e) => {
            log::warn(&format!("invalid /register payload from {peer_addr}: {e}"));
            return HttpReply::text(400, "Bad Request", "Invalid JSON");
        }
    };

    if !peer.fingerprint.is_empty() && peer.fingerprint.eq_ignore_ascii_case(&identity.fingerprint)
    {
        return HttpReply::text(400, "Bad Request", "Self registration ignored");
    }

    log::info(&format!(
        "peer registered via HTTPS: alias={:?} type={:?} ip={}:{} proto={}",
        peer.alias,
        peer.device_type,
        peer_addr.ip(),
        peer.port,
        peer.protocol
    ));

    match serde_json::to_vec(&identity.info_response()) {
        Ok(v) => HttpReply::json(200, "OK", v),
        Err(_) => HttpReply::text(500, "Internal Server Error", "Serialization error"),
    }
}

fn handle_info(peer_addr: SocketAddr, identity: &LocalIdentity) -> HttpReply {
    log::info(&format!("GET /info from {}", peer_addr.ip()));
    match serde_json::to_vec(&identity.info_response()) {
        Ok(v) => HttpReply::json(200, "OK", v),
        Err(_) => HttpReply::text(500, "Internal Server Error", "Serialization error"),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::Ipv4Addr;

    #[test]
    fn per_ip_and_total_limits_isolate_flooding_ip() {
        let limiter = Arc::new(ConnectionLimiter::new(16, MAX_CONCURRENT_PER_IP));
        let ip_a = IpAddr::V4(Ipv4Addr::new(192, 168, 1, 10));
        let ip_b = IpAddr::V4(Ipv4Addr::new(192, 168, 1, 20));

        // Legitimate device can open MAX_CONCURRENT_PER_IP (6 > 4 parallel uploads + pairing/cancel).
        let mut permits_a = Vec::new();
        for _ in 0..MAX_CONCURRENT_PER_IP {
            permits_a.push(limiter.try_acquire(ip_a).expect("per-IP slot should be available"));
        }
        assert!(limiter.try_acquire(ip_a).is_none(), "extra conn from flooded IP must be rejected");

        // Second IP must still succeed immediately.
        let permit_b = limiter.try_acquire(ip_b).expect("second IP must not be blocked by first IP");
        drop(permit_b);

        // Dropping permits releases slots cleanly.
        permits_a.clear();
        assert!(limiter.try_acquire(ip_a).is_some());
    }

    #[test]
    fn total_connection_cap_rejects_cleanly() {
        let limiter = Arc::new(ConnectionLimiter::new(4, 3));
        let mut held = Vec::new();
        for i in 0..4 {
            let ip = IpAddr::V4(Ipv4Addr::new(10, 0, 0, i));
            held.push(limiter.try_acquire(ip).unwrap());
        }
        let extra = IpAddr::V4(Ipv4Addr::new(10, 0, 0, 99));
        assert!(limiter.try_acquire(extra).is_none(), "saturated server must reject cleanly");
        held.pop();
        assert!(limiter.try_acquire(extra).is_some());
    }

    #[test]
    fn slow_header_drip_hits_total_deadline() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();

        let attacker = thread::spawn(move || {
            let mut s = TcpStream::connect(addr).unwrap();
            let _ = s.write_all(b"GET /");
            let _ = s.flush();
            for _ in 0..10 {
                thread::sleep(Duration::from_millis(60));
                if s.write_all(b"a").is_err() || s.flush().is_err() {
                    break;
                }
            }
        });

        let (server_sock, _) = listener.accept().unwrap();
        let mut ds = DeadlineStream::new(server_sock, Duration::from_millis(200));
        let start = Instant::now();
        let mut buf = [0u8; 1];
        let mut timed_out = false;
        while start.elapsed() < Duration::from_secs(2) {
            match ds.read(&mut buf) {
                Ok(0) => break,
                Ok(_) => continue,
                Err(e) if e.kind() == io::ErrorKind::TimedOut || e.kind() == io::ErrorKind::WouldBlock => {
                    timed_out = true;
                    break;
                }
                Err(_) => break,
            }
        }
        let elapsed = start.elapsed();
        drop(ds);
        let _ = attacker.join();
        assert!(timed_out, "slow header drip must time out at total deadline");
        assert!(elapsed < Duration::from_millis(900), "deadline exceeded too late: {elapsed:?}");
    }
}
