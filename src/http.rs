use std::io::{self, BufRead, BufReader, Read, Write};
use std::net::{IpAddr, SocketAddr, TcpStream};
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Duration;

use rustls::pki_types::ServerName;
use rustls::{ClientConfig, ClientConnection, StreamOwned};

pub const MAX_HEADER_BYTES: usize = 16 * 1024;
pub const MAX_HEADERS: usize = 64;
pub const MAX_RESPONSE_LINE_BYTES: usize = 8 * 1024;
pub const MAX_SMALL_RESPONSE_BODY_BYTES: usize = 1024 * 1024;
pub const MAX_REGISTER_BODY_BYTES: usize = 64 * 1024;
pub const MAX_CHUNK_LINE_BYTES: usize = 128;
pub const MAX_CHUNK_TRAILERS: usize = 32;
pub const MAX_TRAILER_LINE_BYTES: usize = 1024;
pub const MAX_TRAILER_TOTAL_BYTES: usize = 8 * 1024;
pub const IO_TIMEOUT: Duration = Duration::from_secs(10);
pub const UPLOAD_IO_TIMEOUT: Duration = Duration::from_secs(30);
const STREAM_BUF_BYTES: usize = 64 * 1024;

#[derive(Debug)]
pub struct RequestHead {
    pub method: String,
    pub path: String,
    /// Query string may carry `?pin=` or `?token=`: NEVER log it.
    pub query: Option<String>,
    pub content_length: Option<u64>,
    pub chunked: bool,
}

#[derive(Debug)]
pub enum BodyError {
    TooLarge,
    Cancelled,
    Malformed,
    Io,
}

/// Reads HTTP/1.x request headers using `httparse` without reading into the body.
/// Returns the parsed head and the `BufReader` positioned at the first body byte.
pub fn read_request_head<R: Read>(
    stream: R,
) -> Result<(RequestHead, BufReader<R>), (u16, &'static str)> {
    let mut reader = BufReader::with_capacity(8 * 1024, stream);
    let mut raw_headers = Vec::with_capacity(1024);

    loop {
        let mut line = Vec::new();
        let remaining = MAX_HEADER_BYTES.saturating_sub(raw_headers.len());
        if remaining == 0 {
            return Err((431, "Request Header Fields Too Large"));
        }
        let n = reader
            .by_ref()
            .take((remaining + 1) as u64)
            .read_until(b'\n', &mut line)
            .map_err(|_| (400, "Bad Request"))?;
        if n == 0 {
            return Err((400, "Unexpected EOF"));
        }
        if raw_headers.len() + n > MAX_HEADER_BYTES {
            return Err((431, "Request Header Fields Too Large"));
        }
        let is_blank = line == b"\r\n" || line == b"\n";
        raw_headers.extend_from_slice(&line);
        if is_blank {
            break;
        }
    }

    let mut headers_storage = [httparse::EMPTY_HEADER; MAX_HEADERS];
    let mut req = httparse::Request::new(&mut headers_storage);
    match req.parse(&raw_headers) {
        Ok(httparse::Status::Complete(_)) => {}
        Ok(httparse::Status::Partial) => return Err((400, "Incomplete Request Headers")),
        Err(httparse::Error::TooManyHeaders) => {
            return Err((431, "Too Many Headers"));
        }
        Err(_) => return Err((400, "Malformed HTTP Request")),
    }

    let method = req.method.ok_or((400, "Missing Method"))?.to_string();
    let target = req.path.ok_or((400, "Missing Path"))?;
    let (path, query) = match target.split_once('?') {
        Some((p, q)) => (p.to_string(), Some(q.to_string())),
        None => (target.to_string(), None),
    };

    let mut content_length: Option<u64> = None;
    let mut chunked = false;

    for h in req.headers.iter() {
        if h.name.eq_ignore_ascii_case("content-length") {
            let s = std::str::from_utf8(h.value)
                .map_err(|_| (400, "Invalid Content-Length"))?
                .trim();
            if s.is_empty() || !s.bytes().all(|b| b.is_ascii_digit()) {
                return Err((400, "Invalid Content-Length"));
            }
            let parsed = s
                .parse::<u64>()
                .map_err(|_| (400, "Invalid Content-Length"))?;
            if let Some(prev) = content_length
                && prev != parsed
            {
                return Err((400, "Conflicting Content-Length"));
            }
            content_length = Some(parsed);
        } else if h.name.eq_ignore_ascii_case("transfer-encoding") {
            if chunked {
                return Err((400, "Duplicate Transfer-Encoding"));
            }
            let s = std::str::from_utf8(h.value)
                .map_err(|_| (400, "Invalid Transfer-Encoding"))?
                .trim();
            if s.eq_ignore_ascii_case("chunked") {
                chunked = true;
            } else {
                return Err((501, "Unsupported Transfer-Encoding"));
            }
        }
    }

    // Disallow ambiguous request framing (request smuggling defense).
    if chunked && content_length.is_some() {
        return Err((400, "Conflicting Content-Length and Transfer-Encoding"));
    }

    Ok((
        RequestHead {
            method,
            path,
            query,
            content_length,
            chunked,
        },
        reader,
    ))
}

/// Reads a bounded in-memory body (for small JSON endpoints like `/register` and `/prepare-upload`).
pub fn read_body_bytes(
    reader: &mut impl BufRead,
    head: &RequestHead,
    max_bytes: usize,
) -> Result<Vec<u8>, (u16, &'static str)> {
    let mut out = Vec::new();
    let noop_cancel = AtomicBool::new(false);
    match stream_body_to_sink(
        reader,
        head,
        max_bytes as u64,
        &noop_cancel,
        |chunk| {
            out.extend_from_slice(chunk);
            Ok(())
        },
    ) {
        Ok(_) => Ok(out),
        Err(BodyError::TooLarge) => Err((413, "Payload Too Large")),
        Err(BodyError::Cancelled) => Err((499, "Cancelled")),
        Err(BodyError::Malformed) => Err((400, "Malformed Request Body")),
        Err(BodyError::Io) => Err((400, "Incomplete Request Body")),
    }
}

/// Streams an HTTP request body (supporting both `Content-Length` and `chunked`)
/// directly to `on_chunk` using a fixed 64 KiB buffer.
/// Never buffers the whole file in memory and never delivers more than `max_bytes`.
pub fn stream_body_to_sink(
    reader: &mut impl BufRead,
    head: &RequestHead,
    max_bytes: u64,
    cancel: &AtomicBool,
    mut on_chunk: impl FnMut(&[u8]) -> io::Result<()>,
) -> Result<u64, BodyError> {
    let mut buf = vec![0u8; STREAM_BUF_BYTES];
    let mut total: u64 = 0;

    if head.chunked {
        loop {
            if cancel.load(Ordering::Acquire) {
                return Err(BodyError::Cancelled);
            }
            let mut size_line = String::new();
            let n = reader
                .by_ref()
                .take((MAX_CHUNK_LINE_BYTES + 1) as u64)
                .read_line(&mut size_line)
                .map_err(|_| BodyError::Io)?;
            if n == 0 || size_line.len() > MAX_CHUNK_LINE_BYTES || !size_line.ends_with('\n') {
                return Err(BodyError::Malformed);
            }
            let hex = size_line
                .trim()
                .split(';')
                .next()
                .unwrap_or("")
                .trim();
            if hex.is_empty() || !hex.bytes().all(|b| b.is_ascii_hexdigit()) {
                return Err(BodyError::Malformed);
            }
            let mut chunk_rem =
                u64::from_str_radix(hex, 16).map_err(|_| BodyError::Malformed)?;
            if chunk_rem == 0 {
                // Consume bounded trailer lines up to the terminating blank line.
                let mut trailer = String::new();
                let mut trailer_count: usize = 0;
                let mut trailer_bytes: usize = 0;
                loop {
                    trailer.clear();
                    let t = reader
                        .by_ref()
                        .take((MAX_TRAILER_LINE_BYTES + 1) as u64)
                        .read_line(&mut trailer)
                        .map_err(|_| BodyError::Io)?;
                    if t == 0 || !trailer.ends_with('\n') || trailer.len() > MAX_TRAILER_LINE_BYTES {
                        return Err(BodyError::Malformed);
                    }
                    if trailer == "\r\n" || trailer == "\n" {
                        break;
                    }
                    trailer_count += 1;
                    trailer_bytes = trailer_bytes.saturating_add(trailer.len());
                    if trailer_count > MAX_CHUNK_TRAILERS || trailer_bytes > MAX_TRAILER_TOTAL_BYTES {
                        return Err(BodyError::Malformed);
                    }
                }
                break;
            }
            if total.saturating_add(chunk_rem) > max_bytes {
                return Err(BodyError::TooLarge);
            }

            while chunk_rem > 0 {
                if cancel.load(Ordering::Acquire) {
                    return Err(BodyError::Cancelled);
                }
                let to_read = chunk_rem.min(buf.len() as u64) as usize;
                let got = reader.read(&mut buf[..to_read]).map_err(|_| BodyError::Io)?;
                if got == 0 {
                    return Err(BodyError::Malformed);
                }
                on_chunk(&buf[..got]).map_err(|_| BodyError::Io)?;
                total += got as u64;
                chunk_rem -= got as u64;
            }

            let mut crlf = [0u8; 2];
            reader.read_exact(&mut crlf).map_err(|_| BodyError::Io)?;
            if crlf != *b"\r\n" {
                return Err(BodyError::Malformed);
            }
        }
        Ok(total)
    } else if let Some(len) = head.content_length {
        if len > max_bytes {
            return Err(BodyError::TooLarge);
        }
        let mut remaining = len;
        while remaining > 0 {
            if cancel.load(Ordering::Acquire) {
                return Err(BodyError::Cancelled);
            }
            let to_read = remaining.min(buf.len() as u64) as usize;
            let got = reader.read(&mut buf[..to_read]).map_err(|_| BodyError::Io)?;
            if got == 0 {
                return Err(BodyError::Malformed);
            }
            on_chunk(&buf[..got]).map_err(|_| BodyError::Io)?;
            total += got as u64;
            remaining -= got as u64;
        }
        Ok(total)
    } else {
        Ok(0)
    }
}

/// Extracts a single query parameter value (percent-decoded) without ever logging it.
pub fn query_param(query: Option<&str>, key: &str) -> Option<String> {
    let q = query?;
    for pair in q.split('&') {
        let (k, v) = pair.split_once('=').unwrap_or((pair, ""));
        if k == key {
            return Some(percent_decode(v));
        }
    }
    None
}

fn percent_decode(s: &str) -> String {
    let bytes = s.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        match bytes[i] {
            b'+' => {
                out.push(b' ');
                i += 1;
            }
            b'%' if i + 2 < bytes.len() => {
                if let (Some(h), Some(l)) = (hex_nibble(bytes[i + 1]), hex_nibble(bytes[i + 2])) {
                    out.push((h << 4) | l);
                    i += 3;
                } else {
                    out.push(bytes[i]);
                    i += 1;
                }
            }
            b => {
                out.push(b);
                i += 1;
            }
        }
    }
    String::from_utf8_lossy(&out).to_string()
}

fn hex_nibble(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

pub fn write_empty_response(stream: &mut impl Write, status: u16, reason: &str) -> io::Result<()> {
    let header = format!(
        "HTTP/1.1 {status} {reason}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
    );
    stream.write_all(header.as_bytes())?;
    stream.flush()
}

pub fn write_json_response(
    stream: &mut impl Write,
    status: u16,
    reason: &str,
    json_body: &[u8],
) -> io::Result<()> {
    let header = format!(
        "HTTP/1.1 {status} {reason}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
        json_body.len()
    );
    stream.write_all(header.as_bytes())?;
    stream.write_all(json_body)?;
    stream.flush()
}

pub fn write_text_response(
    stream: &mut impl Write,
    status: u16,
    reason: &str,
    body: &str,
) -> io::Result<()> {
    let bytes = body.as_bytes();
    let header = format!(
        "HTTP/1.1 {status} {reason}\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
        bytes.len()
    );
    stream.write_all(header.as_bytes())?;
    stream.write_all(bytes)?;
    stream.flush()
}

/// Sends an HTTP or HTTPS `POST` with a JSON body and returns the HTTP status code.
/// When `tls_config` is `Some`, callers MUST pass a fingerprint-pinned config.
pub fn post_json(
    addr: SocketAddr,
    path: &str,
    body: &[u8],
    tls_config: Option<Arc<ClientConfig>>,
) -> Result<u16, String> {
    let tcp = TcpStream::connect_timeout(&addr, Duration::from_secs(3))
        .map_err(|e| format!("TCP connect to {addr} failed: {e}"))?;
    let _ = tcp.set_read_timeout(Some(IO_TIMEOUT));
    let _ = tcp.set_write_timeout(Some(IO_TIMEOUT));
    let _ = tcp.set_nodelay(true);

    let host_header = match addr.ip() {
        IpAddr::V4(ip) => format!("{ip}:{}", addr.port()),
        IpAddr::V6(ip) => format!("[{ip}]:{}", addr.port()),
    };

    let req = format!(
        "POST {path} HTTP/1.1\r\nHost: {host_header}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
        body.len()
    );

    if let Some(cfg) = tls_config {
        let server_name = ServerName::from(addr.ip());
        let conn = ClientConnection::new(cfg, server_name)
            .map_err(|e| format!("TLS client init failed: {e}"))?;
        let mut tls = StreamOwned::new(conn, tcp);
        tls.write_all(req.as_bytes())
            .and_then(|()| tls.write_all(body))
            .and_then(|()| tls.flush())
            .map_err(|e| format!("HTTPS write to {addr} failed: {e}"))?;
        let status = read_status_code(&mut tls)?;
        tls.conn.send_close_notify();
        let _ = tls.flush();
        Ok(status)
    } else {
        let mut stream = tcp;
        stream
            .write_all(req.as_bytes())
            .and_then(|()| stream.write_all(body))
            .and_then(|()| stream.flush())
            .map_err(|e| format!("HTTP write to {addr} failed: {e}"))?;
        read_status_code(&mut stream)
    }
}

#[derive(Debug)]
pub enum ResponseReadError {
    Io(io::Error),
    Malformed(String),
    TooLarge(String),
}

impl std::fmt::Display for ResponseReadError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            ResponseReadError::Io(e) => write!(f, "{e}"),
            ResponseReadError::Malformed(m) | ResponseReadError::TooLarge(m) => write!(f, "{m}"),
        }
    }
}

fn read_bounded_line(
    reader: &mut impl BufRead,
    max_bytes: usize,
) -> Result<Vec<u8>, ResponseReadError> {
    let mut buf = Vec::new();
    let n = reader
        .by_ref()
        .take((max_bytes + 1) as u64)
        .read_until(b'\n', &mut buf)
        .map_err(ResponseReadError::Io)?;
    if n == 0 {
        return Ok(buf);
    }
    if buf.len() > max_bytes {
        return Err(ResponseReadError::TooLarge(
            "HTTP response line exceeded limit.".to_string(),
        ));
    }
    Ok(buf)
}

fn parse_status_line(line: &[u8]) -> Result<u16, ResponseReadError> {
    if line.is_empty() {
        return Err(ResponseReadError::Malformed("Empty HTTP response.".to_string()));
    }
    if !line.ends_with(b"\n") {
        return Err(ResponseReadError::Malformed(
            "Truncated HTTP status line.".to_string(),
        ));
    }
    let s = std::str::from_utf8(line)
        .map_err(|_| ResponseReadError::Malformed("Malformed HTTP status line.".to_string()))?;
    let mut parts = s.split_whitespace();
    let proto = parts
        .next()
        .ok_or_else(|| ResponseReadError::Malformed("Malformed HTTP status line.".to_string()))?;
    if !proto.starts_with("HTTP/1.") {
        return Err(ResponseReadError::Malformed("Unsupported HTTP version.".to_string()));
    }
    let code_str = parts
        .next()
        .ok_or_else(|| ResponseReadError::Malformed("Missing HTTP status code.".to_string()))?;
    let code = code_str
        .parse::<u16>()
        .map_err(|_| ResponseReadError::Malformed("Invalid HTTP status code.".to_string()))?;
    if !(100..=599).contains(&code) {
        return Err(ResponseReadError::Malformed("Invalid HTTP status code.".to_string()));
    }
    Ok(code)
}

/// Reads only an HTTP/1.x response status code with a strict status-line cap.
pub fn read_status_line_code(stream: &mut impl Read) -> Result<u16, ResponseReadError> {
    let mut reader = BufReader::new(stream);
    let line = read_bounded_line(&mut reader, MAX_RESPONSE_LINE_BYTES)?;
    parse_status_line(&line)
}

/// Reads an HTTP/1.x small API response with strict caps on status line, header line,
/// header count (`MAX_HEADERS`), total header bytes (`MAX_HEADER_BYTES`), and body bytes
/// (`MAX_SMALL_RESPONSE_BODY_BYTES`). Never used for file streaming.
pub fn read_small_http_response(
    stream: &mut impl Read,
) -> Result<(u16, String), ResponseReadError> {
    let mut reader = BufReader::with_capacity(8 * 1024, stream);
    let status_line = read_bounded_line(&mut reader, MAX_RESPONSE_LINE_BYTES)?;
    let status = parse_status_line(&status_line)?;

    let mut total_header_bytes = status_line.len();
    if total_header_bytes > MAX_HEADER_BYTES {
        return Err(ResponseReadError::TooLarge(
            "HTTP response headers exceeded limit.".to_string(),
        ));
    }
    let mut header_count: usize = 0;
    let mut content_length: Option<usize> = None;
    let mut chunked = false;

    loop {
        let line = read_bounded_line(&mut reader, MAX_RESPONSE_LINE_BYTES)?;
        if line.is_empty() || !line.ends_with(b"\n") {
            return Err(ResponseReadError::Malformed(
                "Incomplete HTTP response headers.".to_string(),
            ));
        }
        total_header_bytes = total_header_bytes.saturating_add(line.len());
        if total_header_bytes > MAX_HEADER_BYTES {
            return Err(ResponseReadError::TooLarge(
                "HTTP response headers exceeded limit.".to_string(),
            ));
        }
        if line == b"\r\n" || line == b"\n" {
            break;
        }
        header_count += 1;
        if header_count > MAX_HEADERS {
            return Err(ResponseReadError::TooLarge(
                "Too many HTTP response headers.".to_string(),
            ));
        }
        let s = std::str::from_utf8(&line)
            .map_err(|_| ResponseReadError::Malformed("Malformed HTTP header.".to_string()))?;
        let Some((k, v)) = s.split_once(':') else {
            return Err(ResponseReadError::Malformed("Malformed HTTP header.".to_string()));
        };
        let name = k.trim();
        let val = v.trim();
        if name.eq_ignore_ascii_case("content-length") {
            if val.is_empty() || !val.bytes().all(|b| b.is_ascii_digit()) {
                return Err(ResponseReadError::Malformed("Invalid Content-Length.".to_string()));
            }
            let parsed = val
                .parse::<usize>()
                .map_err(|_| ResponseReadError::Malformed("Invalid Content-Length.".to_string()))?;
            if let Some(prev) = content_length
                && prev != parsed
            {
                return Err(ResponseReadError::Malformed(
                    "Conflicting Content-Length headers.".to_string(),
                ));
            }
            if parsed > MAX_SMALL_RESPONSE_BODY_BYTES {
                return Err(ResponseReadError::TooLarge(
                    "HTTP response body exceeded limit.".to_string(),
                ));
            }
            content_length = Some(parsed);
        } else if name.eq_ignore_ascii_case("transfer-encoding") {
            if chunked {
                return Err(ResponseReadError::Malformed(
                    "Duplicate Transfer-Encoding header.".to_string(),
                ));
            }
            if val.eq_ignore_ascii_case("chunked") {
                chunked = true;
            } else {
                return Err(ResponseReadError::Malformed(
                    "Unsupported Transfer-Encoding.".to_string(),
                ));
            }
        }
    }

    if chunked && content_length.is_some() {
        return Err(ResponseReadError::Malformed(
            "Conflicting Content-Length and Transfer-Encoding.".to_string(),
        ));
    }

    let body = if chunked {
        let mut out = Vec::new();
        loop {
            let size_line = read_bounded_line(&mut reader, MAX_RESPONSE_LINE_BYTES)?;
            if size_line.is_empty() || !size_line.ends_with(b"\n") {
                return Err(ResponseReadError::Malformed("Truncated chunk size.".to_string()));
            }
            let size_str = std::str::from_utf8(&size_line)
                .map_err(|_| ResponseReadError::Malformed("Invalid chunk size.".to_string()))?;
            let hex = size_str
                .trim()
                .split(';')
                .next()
                .unwrap_or("")
                .trim();
            let chunk_len = usize::from_str_radix(hex, 16)
                .map_err(|_| ResponseReadError::Malformed("Invalid chunk size.".to_string()))?;
            if chunk_len == 0 {
                // Drain bounded trailer lines up to the terminating blank line.
                loop {
                    let tr = read_bounded_line(&mut reader, MAX_RESPONSE_LINE_BYTES)?;
                    if tr.is_empty() || tr == b"\r\n" || tr == b"\n" {
                        break;
                    }
                    total_header_bytes = total_header_bytes.saturating_add(tr.len());
                    if total_header_bytes > MAX_HEADER_BYTES {
                        return Err(ResponseReadError::TooLarge(
                            "HTTP chunk trailers exceeded limit.".to_string(),
                        ));
                    }
                }
                break;
            }
            if out.len().saturating_add(chunk_len) > MAX_SMALL_RESPONSE_BODY_BYTES {
                return Err(ResponseReadError::TooLarge(
                    "HTTP response body exceeded limit.".to_string(),
                ));
            }
            let start = out.len();
            out.resize(start + chunk_len, 0);
            reader
                .read_exact(&mut out[start..])
                .map_err(ResponseReadError::Io)?;
            let mut crlf = [0u8; 2];
            reader.read_exact(&mut crlf).map_err(ResponseReadError::Io)?;
            if crlf != *b"\r\n" {
                return Err(ResponseReadError::Malformed("Invalid chunk terminator.".to_string()));
            }
        }
        out
    } else if let Some(cl) = content_length {
        let mut out = vec![0u8; cl];
        if cl > 0 {
            reader.read_exact(&mut out).map_err(ResponseReadError::Io)?;
        }
        out
    } else {
        let mut out = Vec::new();
        let mut buf = [0u8; 8 * 1024];
        loop {
            let max_rem = MAX_SMALL_RESPONSE_BODY_BYTES - out.len() + 1;
            let to_read = buf.len().min(max_rem);
            let got = reader.read(&mut buf[..to_read]).map_err(ResponseReadError::Io)?;
            if got == 0 {
                break;
            }
            if out.len().saturating_add(got) > MAX_SMALL_RESPONSE_BODY_BYTES {
                return Err(ResponseReadError::TooLarge(
                    "HTTP response body exceeded limit.".to_string(),
                ));
            }
            out.extend_from_slice(&buf[..got]);
        }
        out
    };

    Ok((status, String::from_utf8_lossy(&body).to_string()))
}

fn read_status_code(stream: &mut impl Read) -> Result<u16, String> {
    read_status_line_code(stream).map_err(|e| format!("failed to read HTTP status line: {e}"))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Cursor;

    #[test]
    fn bounded_status_code_rejects_huge_line_and_accepts_valid() {
        let huge = vec![b'A'; 1024 * 1024];
        assert!(read_status_code(&mut Cursor::new(huge)).is_err());
        assert_eq!(read_status_code(&mut Cursor::new(b"HTTP/1.1 200 OK\r\n\r\n")).unwrap(), 200);
        assert!(read_status_code(&mut Cursor::new(b"HTTP/1.1 200 OK")).is_err());
    }

    #[test]
    fn http_parser_rejects_te_tricks_signed_cl_and_endless_trailers() {
        let parse = |raw: &str| read_request_head(Cursor::new(raw.as_bytes().to_vec()));

        // Substring Transfer-Encoding tricks and duplicate Transfer-Encoding must be rejected.
        assert!(parse("POST /x HTTP/1.1\r\nTransfer-Encoding: not-chunked\r\n\r\n").is_err());
        assert!(parse("POST /x HTTP/1.1\r\nTransfer-Encoding: gzip, chunked\r\n\r\n").is_err());
        assert!(parse("POST /x HTTP/1.1\r\nTransfer-Encoding: chunked\r\nTransfer-Encoding: chunked\r\n\r\n").is_err());

        // Signed, blank, overflowing, and conflicting Content-Length must be rejected.
        assert!(parse("POST /x HTTP/1.1\r\nContent-Length: +5\r\n\r\n").is_err());
        assert!(parse("POST /x HTTP/1.1\r\nContent-Length: -5\r\n\r\n").is_err());
        assert!(parse("POST /x HTTP/1.1\r\nContent-Length: \r\n\r\n").is_err());
        assert!(parse("POST /x HTTP/1.1\r\nContent-Length: 5\r\nContent-Length: 6\r\n\r\n").is_err());
        assert!(parse("POST /x HTTP/1.1\r\nContent-Length: 999999999999999999999999\r\n\r\n").is_err());

        // Normal chunked and Content-Length requests still parse.
        let (chunk_head, mut chunk_reader) = parse("POST /x HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n0\r\n\r\n").unwrap();
        let body = read_body_bytes(&mut chunk_reader, &chunk_head, 1024).unwrap();
        assert_eq!(body, b"hello");

        // Endless / too-many trailers must fail cleanly.
        let mut endless = String::from("0\r\n");
        for i in 0..40 {
            endless.push_str(&format!("X-T{i}: val\r\n"));
        }
        endless.push_str("\r\n");
        let noop = AtomicBool::new(false);
        let mut end_cur = Cursor::new(endless.into_bytes());
        assert!(matches!(stream_body_to_sink(&mut end_cur, &chunk_head, 1024, &noop, |_| Ok(())), Err(BodyError::Malformed)));

        // Oversize single trailer line must fail cleanly.
        let mut big_tr = String::from("0\r\nX-Big: ");
        big_tr.push_str(&"A".repeat(2048));
        big_tr.push_str("\r\n\r\n");
        let mut big_cur = Cursor::new(big_tr.into_bytes());
        assert!(matches!(stream_body_to_sink(&mut big_cur, &chunk_head, 1024, &noop, |_| Ok(())), Err(BodyError::Malformed)));

        // Large Content-Length streaming body (> 1 MB) still streams cleanly.
        let large_len = 1024 * 1024 + 64 * 1024;
        let large_req = format!("POST /upload HTTP/1.1\r\nContent-Length: {large_len}\r\n\r\n");
        let mut raw = large_req.into_bytes();
        raw.extend(std::iter::repeat_n(0x42u8, large_len));
        let (lh, mut lr) = read_request_head(Cursor::new(raw)).unwrap();
        let mut seen = 0u64;
        let streamed = stream_body_to_sink(&mut lr, &lh, large_len as u64, &noop, |c| {
            seen += c.len() as u64;
            Ok(())
        }).unwrap();
        assert_eq!(streamed, large_len as u64);
        assert_eq!(seen, large_len as u64);
    }
}
