use std::sync::Arc;

use ring::digest::{SHA256, digest};
use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::crypto::{CryptoProvider, ring as ring_provider, verify_tls12_signature, verify_tls13_signature};
use rustls::pki_types::{CertificateDer, PrivateKeyDer, ServerName, UnixTime};
use rustls::server::danger::{ClientCertVerified, ClientCertVerifier};
use rustls::{ClientConfig, DigitallySignedStruct, DistinguishedName, Error, ServerConfig, SignatureScheme};

use crate::certs::DeviceIdentity;
use crate::protocol::digest_eq;

// We intentionally use `ring` instead of `aws-lc-rs` for smaller binary size and zero
// external CMake/NASM build dependencies. rustls 0.23.49 deprecated `ring::default_provider`
// solely because `ring` does not include post-quantum key exchange (X25519MLKEM768).
#[allow(deprecated)]
pub fn build_provider() -> Arc<CryptoProvider> {
    Arc::new(ring_provider::default_provider())
}

pub fn build_server_config(
    identity: DeviceIdentity,
    provider: Arc<CryptoProvider>,
) -> Result<Arc<ServerConfig>, String> {
    let verifier = Arc::new(OptionalClientCertVerifier {
        provider: Arc::clone(&provider),
    });
    let config = ServerConfig::builder_with_provider(provider)
        .with_safe_default_protocol_versions()
        .map_err(|e| format!("failed to configure TLS protocol versions: {e}"))?
        .with_client_cert_verifier(verifier)
        .with_single_cert(vec![identity.cert_der], identity.key_der)
        .map_err(|e| format!("failed to load server certificate/key: {e}"))?;

    Ok(Arc::new(config))
}

#[derive(Debug)]
struct OptionalClientCertVerifier {
    provider: Arc<CryptoProvider>,
}

impl ClientCertVerifier for OptionalClientCertVerifier {
    fn root_hint_subjects(&self) -> &[DistinguishedName] {
        &[]
    }

    fn offer_client_auth(&self) -> bool {
        true
    }

    fn client_auth_mandatory(&self) -> bool {
        false
    }

    fn verify_client_cert(
        &self,
        end_entity: &CertificateDer<'_>,
        _intermediates: &[CertificateDer<'_>],
        _now: UnixTime,
    ) -> Result<ClientCertVerified, Error> {
        if end_entity.as_ref().is_empty() {
            return Err(Error::General("empty client certificate".into()));
        }
        // Accept self-signed (including EKU=serverAuth-only legacy Android certs).
        // TLS handshake CertificateVerify proves private key ownership; trust and
        // blocklist are strictly enforced at the application layer per request.
        Ok(ClientCertVerified::assertion())
    }

    fn verify_tls12_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, Error> {
        verify_tls12_signature(
            message,
            cert,
            dss,
            &self.provider.signature_verification_algorithms,
        )
    }

    fn verify_tls13_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, Error> {
        verify_tls13_signature(
            message,
            cert,
            dss,
            &self.provider.signature_verification_algorithms,
        )
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.provider
            .signature_verification_algorithms
            .supported_schemes()
    }
}

/// Builds a client TLS configuration that strictly pins the peer certificate's
/// SHA-256 hash to `expected_fingerprint`, verifies the server handshake signature,
/// AND presents this laptop's own client certificate (mTLS).
pub fn build_pinned_mtls_client_config(
    expected_fingerprint: [u8; 32],
    client_cert: CertificateDer<'static>,
    client_key: PrivateKeyDer<'static>,
    provider: Arc<CryptoProvider>,
) -> Result<Arc<ClientConfig>, String> {
    let verifier = Arc::new(PinnedFingerprintVerifier {
        expected: expected_fingerprint,
        provider: Arc::clone(&provider),
    });

    let config = ClientConfig::builder_with_provider(provider)
        .with_safe_default_protocol_versions()
        .map_err(|e| format!("failed to configure client TLS versions: {e}"))?
        .dangerous()
        .with_custom_certificate_verifier(verifier)
        .with_client_auth_cert(vec![client_cert], client_key)
        .map_err(|e| format!("failed to attach client identity cert: {e}"))?;

    Ok(Arc::new(config))
}

/// Builds a client TLS configuration that strictly pins the peer certificate's
/// SHA-256 hash to `expected_fingerprint` AND verifies the TLS handshake signature
/// proving the peer possesses the matching private key.
pub fn build_pinned_client_config(
    expected_fingerprint: [u8; 32],
    provider: Arc<CryptoProvider>,
) -> Result<Arc<ClientConfig>, String> {
    let verifier = Arc::new(PinnedFingerprintVerifier {
        expected: expected_fingerprint,
        provider: Arc::clone(&provider),
    });

    let config = ClientConfig::builder_with_provider(provider)
        .with_safe_default_protocol_versions()
        .map_err(|e| format!("failed to configure client TLS versions: {e}"))?
        .dangerous()
        .with_custom_certificate_verifier(verifier)
        .with_no_client_auth();

    Ok(Arc::new(config))
}

/// Builds a first-use pairing probe client config that captures the leaf cert's
/// SHA-256 fingerprint and immediately aborts the handshake so zero HTTP bytes are sent.
pub fn build_probe_client_config(
    captured: Arc<std::sync::Mutex<Option<String>>>,
    provider: Arc<CryptoProvider>,
) -> Result<Arc<ClientConfig>, String> {
    let verifier = Arc::new(ProbeAbortVerifier { captured });
    let config = ClientConfig::builder_with_provider(provider)
        .with_safe_default_protocol_versions()
        .map_err(|e| format!("failed to configure probe TLS versions: {e}"))?
        .dangerous()
        .with_custom_certificate_verifier(verifier)
        .with_no_client_auth();
    Ok(Arc::new(config))
}

#[derive(Debug)]
struct ProbeAbortVerifier {
    captured: Arc<std::sync::Mutex<Option<String>>>,
}

impl ServerCertVerifier for ProbeAbortVerifier {
    fn verify_server_cert(
        &self,
        end_entity: &CertificateDer<'_>,
        _intermediates: &[CertificateDer<'_>],
        _server_name: &ServerName<'_>,
        _ocsp_response: &[u8],
        _now: UnixTime,
    ) -> Result<ServerCertVerified, Error> {
        let actual = digest(&SHA256, end_entity.as_ref());
        let hex = crate::protocol::hex_encode_upper(actual.as_ref());
        if let Ok(mut g) = self.captured.lock() {
            *g = Some(hex);
        }
        Err(Error::General("pairing-probe-abort".into()))
    }

    fn verify_tls12_signature(
        &self,
        _message: &[u8],
        _cert: &CertificateDer<'_>,
        _dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, Error> {
        Err(Error::General("pairing-probe-abort".into()))
    }

    fn verify_tls13_signature(
        &self,
        _message: &[u8],
        _cert: &CertificateDer<'_>,
        _dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, Error> {
        Err(Error::General("pairing-probe-abort".into()))
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        vec![
            SignatureScheme::ECDSA_NISTP256_SHA256,
            SignatureScheme::ECDSA_NISTP384_SHA384,
            SignatureScheme::RSA_PSS_SHA256,
            SignatureScheme::RSA_PKCS1_SHA256,
        ]
    }
}

#[derive(Debug)]
struct PinnedFingerprintVerifier {
    expected: [u8; 32],
    provider: Arc<CryptoProvider>,
}

impl ServerCertVerifier for PinnedFingerprintVerifier {
    fn verify_server_cert(
        &self,
        end_entity: &CertificateDer<'_>,
        _intermediates: &[CertificateDer<'_>],
        _server_name: &ServerName<'_>,
        _ocsp_response: &[u8],
        _now: UnixTime,
    ) -> Result<ServerCertVerified, Error> {
        let actual_digest = digest(&SHA256, end_entity.as_ref());
        let actual: [u8; 32] = actual_digest
            .as_ref()
            .try_into()
            .map_err(|_| Error::General("unexpected SHA-256 digest length".into()))?;

        if digest_eq(&actual, &self.expected) {
            Ok(ServerCertVerified::assertion())
        } else {
            Err(Error::General(
                "peer certificate SHA-256 does not match announced fingerprint".into(),
            ))
        }
    }

    fn verify_tls12_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, Error> {
        verify_tls12_signature(
            message,
            cert,
            dss,
            &self.provider.signature_verification_algorithms,
        )
    }

    fn verify_tls13_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, Error> {
        verify_tls13_signature(
            message,
            cert,
            dss,
            &self.provider.signature_verification_algorithms,
        )
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.provider
            .signature_verification_algorithms
            .supported_schemes()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use rcgen::{CertificateParams, KeyPair, PKCS_ECDSA_P256_SHA256};
    use std::io::{Read, Write};
    use std::net::{TcpListener, TcpStream};
    use std::thread;

    use crate::certs::cert_sha256_hex;
    use crate::protocol::parse_sha256_hex;

    fn make_self_signed() -> (CertificateDer<'static>, rustls::pki_types::PrivateKeyDer<'static>, [u8; 32]) {
        let kp = KeyPair::generate_for(&PKCS_ECDSA_P256_SHA256).unwrap();
        let cert = CertificateParams::new(vec!["localhost".to_string()])
            .unwrap()
            .self_signed(&kp)
            .unwrap();
        let der = cert.der().to_vec();
        let fp = parse_sha256_hex(&cert_sha256_hex(&der)).unwrap();
        let key = rustls::pki_types::PrivateKeyDer::Pkcs8(
            rustls::pki_types::PrivatePkcs8KeyDer::from(kp.serialize_der()),
        );
        (CertificateDer::from(der), key, fp)
    }

    fn tls_roundtrip(expected_fp: [u8; 32]) -> Result<(), rustls::Error> {
        let provider = build_provider();
        let (cert, key, _) = make_self_signed();
        let server_cfg = Arc::new(
            ServerConfig::builder_with_provider(Arc::clone(&provider))
                .with_safe_default_protocol_versions()
                .unwrap()
                .with_no_client_auth()
                .with_single_cert(vec![cert], key)
                .unwrap(),
        );
        let client_cfg = build_pinned_client_config(expected_fp, provider).unwrap();

        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();

        let server_thread = thread::spawn(move || {
            if let Ok((sock, _)) = listener.accept() {
                let conn = rustls::ServerConnection::new(server_cfg).unwrap();
                let mut tls = rustls::StreamOwned::new(conn, sock);
                let mut buf = [0u8; 4];
                let _ = tls.read_exact(&mut buf);
                let _ = tls.write_all(b"pong");
                let _ = tls.flush();
            }
        });

        let sock = TcpStream::connect(addr).unwrap();
        let _ = sock.set_read_timeout(Some(std::time::Duration::from_secs(3)));
        let _ = sock.set_write_timeout(Some(std::time::Duration::from_secs(3)));
        let conn = rustls::ClientConnection::new(client_cfg, ServerName::from(addr.ip())).unwrap();
        let mut tls = rustls::StreamOwned::new(conn, sock);
        let res = tls
            .write_all(b"ping")
            .and_then(|()| tls.flush())
            .and_then(|()| {
                let mut buf = [0u8; 4];
                tls.read_exact(&mut buf)
            });
        drop(tls);

        let _ = server_thread.join();
        match res {
            Ok(()) => Ok(()),
            Err(e) => Err(rustls::Error::General(e.to_string())),
        }
    }

    #[test]
    fn accepts_matching_certificate_fingerprint() {
        let provider = build_provider();
        let (cert, key, fp) = make_self_signed();
        let server_cfg = Arc::new(
            ServerConfig::builder_with_provider(Arc::clone(&provider))
                .with_safe_default_protocol_versions()
                .unwrap()
                .with_no_client_auth()
                .with_single_cert(vec![cert], key)
                .unwrap(),
        );
        let client_cfg = build_pinned_client_config(fp, provider).unwrap();
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();

        let st = thread::spawn(move || {
            let (sock, _) = listener.accept().unwrap();
            let conn = rustls::ServerConnection::new(server_cfg).unwrap();
            let mut tls = rustls::StreamOwned::new(conn, sock);
            let mut buf = [0u8; 4];
            tls.read_exact(&mut buf).unwrap();
            tls.write_all(b"pong").unwrap();
            tls.flush().unwrap();
        });

        let sock = TcpStream::connect(addr).unwrap();
        let conn = rustls::ClientConnection::new(client_cfg, ServerName::from(addr.ip())).unwrap();
        let mut tls = rustls::StreamOwned::new(conn, sock);
        tls.write_all(b"ping").unwrap();
        tls.flush().unwrap();
        let mut buf = [0u8; 4];
        tls.read_exact(&mut buf).unwrap();
        assert_eq!(&buf, b"pong");
        st.join().unwrap();
    }

    #[test]
    fn rejects_mismatched_certificate_fingerprint() {
        let mut wrong_fp = [0xAAu8; 32];
        wrong_fp[0] ^= 0x01;
        let err = tls_roundtrip(wrong_fp).unwrap_err();
        let msg = err.to_string();
        assert!(
            msg.contains("fingerprint"),
            "expected fingerprint mismatch error, got: {msg}"
        );
    }

    #[test]
    fn optional_mtls_accepts_client_cert_and_pin_only_client() {
        let provider = build_provider();
        let (srv_cert, srv_key, srv_fp) = make_self_signed();
        let (cli_cert, cli_key, cli_fp) = make_self_signed();
        let srv_id = DeviceIdentity {
            cert_der: srv_cert,
            key_der: srv_key,
            fingerprint: crate::protocol::hex_encode_upper(&srv_fp),
            generated: true,
        };
        let server_cfg = build_server_config(srv_id, Arc::clone(&provider)).unwrap();
        let mtls_client_cfg = build_pinned_mtls_client_config(srv_fp, cli_cert, cli_key, Arc::clone(&provider)).unwrap();
        let no_cert_client_cfg = build_pinned_client_config(srv_fp, provider).unwrap();

        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();

        let st = thread::spawn(move || {
            let mut results = Vec::new();
            for _ in 0..2 {
                let (sock, _) = listener.accept().unwrap();
                let conn = rustls::ServerConnection::new(Arc::clone(&server_cfg)).unwrap();
                let mut tls = rustls::StreamOwned::new(conn, sock);
                let mut b = [0u8; 1];
                let _ = tls.read_exact(&mut b);
                let fp = tls
                    .conn
                    .peer_certificates()
                    .and_then(|c| c.first())
                    .map(|d| cert_sha256_hex(d.as_ref()));
                results.push(fp);
                let _ = tls.write_all(b"k");
                let _ = tls.flush();
            }
            results
        });

        for cfg in [mtls_client_cfg, no_cert_client_cfg] {
            let sock = TcpStream::connect(addr).unwrap();
            let conn = rustls::ClientConnection::new(cfg, ServerName::from(addr.ip())).unwrap();
            let mut tls = rustls::StreamOwned::new(conn, sock);
            tls.write_all(b"x").unwrap();
            tls.flush().unwrap();
            let mut b = [0u8; 1];
            tls.read_exact(&mut b).unwrap();
        }

        let got = st.join().unwrap();
        assert_eq!(got[0].as_deref(), Some(crate::protocol::hex_encode_upper(&cli_fp).as_str()));
        assert_eq!(got[1], None);
    }
}
