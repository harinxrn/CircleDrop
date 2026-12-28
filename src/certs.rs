use std::fs;
use std::path::Path;
use std::ptr;
use std::sync::atomic::{Ordering, compiler_fence};

use rcgen::{CertificateParams, DistinguishedName, DnType, KeyPair, PKCS_ECDSA_P256_SHA256};
use ring::digest::{SHA256, digest};
use rustls::pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer};
use windows_sys::Win32::Foundation::LocalFree;
use windows_sys::Win32::Security::Cryptography::{
    CRYPT_INTEGER_BLOB, CRYPTPROTECT_UI_FORBIDDEN, CryptProtectData, CryptUnprotectData,
};

use crate::config::{default_device_name, write_atomic};
use crate::log;
use crate::protocol::hex_encode_upper;

pub struct DeviceIdentity {
    pub cert_der: CertificateDer<'static>,
    pub key_der: PrivateKeyDer<'static>,
    pub fingerprint: String,
    pub generated: bool,
}

pub fn load_or_generate(cert_path: &Path, key_path: &Path) -> Result<DeviceIdentity, String> {
    let cert_exists = cert_path.exists();
    let key_exists = key_path.exists();

    match (cert_exists, key_exists) {
        (false, false) => generate_and_save(cert_path, key_path),
        (true, true) => load_existing(cert_path, key_path),
        (true, false) => Err(format!(
            "certificate exists ({}) but DPAPI key is missing ({}); refusing to silently replace identity",
            cert_path.display(),
            key_path.display()
        )),
        (false, true) => Err(format!(
            "DPAPI key exists ({}) but certificate is missing ({}); refusing to silently replace identity",
            key_path.display(),
            cert_path.display()
        )),
    }
}

fn generate_and_save(cert_path: &Path, key_path: &Path) -> Result<DeviceIdentity, String> {
    let mut params = CertificateParams::default();
    let mut dn = DistinguishedName::new();
    dn.push(DnType::CommonName, default_device_name());
    params.distinguished_name = dn;

    let key_pair = KeyPair::generate_for(&PKCS_ECDSA_P256_SHA256)
        .map_err(|e| format!("failed to generate ECDSA P-256 key pair: {e}"))?;
    let cert = params
        .self_signed(&key_pair)
        .map_err(|e| format!("failed to self-sign certificate: {e}"))?;

    let cert_bytes = cert.der().to_vec();
    let mut key_bytes = key_pair.serialize_der();

    let protected = dpapi_protect(&key_bytes);
    zeroize_bytes(&mut key_bytes);
    let protected = protected?;

    write_atomic(cert_path, &cert_bytes)?;
    write_atomic(key_path, &protected)?;

    let fingerprint = cert_sha256_hex(&cert_bytes);
    let plain_key = dpapi_unprotect(&protected)?;
    let key_der = PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(plain_key));

    log::info(&format!(
        "generated new self-signed certificate (fingerprint={fingerprint})"
    ));

    Ok(DeviceIdentity {
        cert_der: CertificateDer::from(cert_bytes),
        key_der,
        fingerprint,
        generated: true,
    })
}

fn load_existing(cert_path: &Path, key_path: &Path) -> Result<DeviceIdentity, String> {
    let cert_bytes = fs::read(cert_path)
        .map_err(|e| format!("failed to read {}: {e}", cert_path.display()))?;
    let protected = fs::read(key_path)
        .map_err(|e| format!("failed to read {}: {e}", key_path.display()))?;

    let plain_key = dpapi_unprotect(&protected)?;
    let key_der = PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(plain_key));

    let fingerprint = cert_sha256_hex(&cert_bytes);
    Ok(DeviceIdentity {
        cert_der: CertificateDer::from(cert_bytes),
        key_der,
        fingerprint,
        generated: false,
    })
}

pub fn cert_sha256_hex(cert_der: &[u8]) -> String {
    let d = digest(&SHA256, cert_der);
    hex_encode_upper(d.as_ref())
}

pub fn dpapi_protect(plaintext: &[u8]) -> Result<Vec<u8>, String> {
    let input = CRYPT_INTEGER_BLOB {
        cbData: u32::try_from(plaintext.len()).map_err(|_| "key too large for DPAPI".to_string())?,
        pbData: plaintext.as_ptr() as *mut u8,
    };
    let mut output = CRYPT_INTEGER_BLOB {
        cbData: 0,
        pbData: ptr::null_mut(),
    };
    let desc: Vec<u16> = "DropIT TLS Private Key\0".encode_utf16().collect();

    unsafe {
        let ok = CryptProtectData(
            &input,
            desc.as_ptr(),
            ptr::null(),
            ptr::null_mut(),
            ptr::null(),
            CRYPTPROTECT_UI_FORBIDDEN,
            &mut output,
        );
        if ok == 0 {
            let err = std::io::Error::last_os_error();
            return Err(format!("DPAPI CryptProtectData failed: {err}"));
        }
        let slice = std::slice::from_raw_parts(output.pbData, output.cbData as usize);
        let encrypted = slice.to_vec();
        LocalFree(output.pbData as *mut _);
        Ok(encrypted)
    }
}

pub fn dpapi_unprotect(ciphertext: &[u8]) -> Result<Vec<u8>, String> {
    let input = CRYPT_INTEGER_BLOB {
        cbData: u32::try_from(ciphertext.len())
            .map_err(|_| "encrypted key too large for DPAPI".to_string())?,
        pbData: ciphertext.as_ptr() as *mut u8,
    };
    let mut output = CRYPT_INTEGER_BLOB {
        cbData: 0,
        pbData: ptr::null_mut(),
    };

    unsafe {
        let ok = CryptUnprotectData(
            &input,
            ptr::null_mut(),
            ptr::null(),
            ptr::null_mut(),
            ptr::null(),
            CRYPTPROTECT_UI_FORBIDDEN,
            &mut output,
        );
        if ok == 0 {
            let err = std::io::Error::last_os_error();
            return Err(format!("DPAPI CryptUnprotectData failed: {err}"));
        }
        let slice = std::slice::from_raw_parts(output.pbData, output.cbData as usize);
        let plaintext = slice.to_vec();
        // Zero DPAPI's output buffer before releasing it back to the heap.
        for i in 0..output.cbData as usize {
            ptr::write_volatile(output.pbData.add(i), 0);
        }
        compiler_fence(Ordering::SeqCst);
        LocalFree(output.pbData as *mut _);
        Ok(plaintext)
    }
}

pub fn zeroize_bytes(buf: &mut [u8]) {
    for b in buf.iter_mut() {
        unsafe { ptr::write_volatile(b, 0) };
    }
    compiler_fence(Ordering::SeqCst);
}
