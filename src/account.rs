//! Windows account storage for ASIS only. Never import another client's credentials.
use std::ffi::c_void;
use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Write};
use std::path::Path;
use std::ptr::{null, null_mut};

const MAX_TOKEN: usize = 8192;
const MAX_BLOB: usize = 65536;
const UI_FORBIDDEN: u32 = 1;
// Domain separation, not a secret. Do not pass CRYPTPROTECT_LOCAL_MACHINE.
const PURPOSE: &[u8] = b"ASIS/Windows/YandexMusic/OAuth/v1";

#[repr(C)]
struct Blob {
    len: u32,
    data: *mut u8,
}

#[link(name = "crypt32")]
extern "system" {
    fn CryptProtectData(input: *const Blob, description: *const u16, entropy: *const Blob,
        reserved: *mut c_void, prompt: *const c_void, flags: u32, output: *mut Blob) -> i32;
    fn CryptUnprotectData(input: *const Blob, description: *mut *mut u16, entropy: *const Blob,
        reserved: *mut c_void, prompt: *const c_void, flags: u32, output: *mut Blob) -> i32;
}
#[link(name = "kernel32")]
extern "system" {
    fn LocalFree(memory: *mut c_void) -> *mut c_void;
}
#[link(name = "bcrypt")]
extern "system" {
    fn BCryptGenRandom(algorithm: *mut c_void, buffer: *mut u8, size: u32, flags: u32) -> i32;
}

pub(super) fn nonce() -> io::Result<String> {
    let mut bytes = [0u8; 32];
    // BCRYPT_USE_SYSTEM_PREFERRED_RNG requires a null algorithm handle.
    let status = unsafe { BCryptGenRandom(null_mut(), bytes.as_mut_ptr(), bytes.len() as u32, 2) };
    if status < 0 {
        return Err(io::Error::other("Не удалось создать код входа"));
    }
    Ok(base64::Engine::encode(&base64::engine::general_purpose::URL_SAFE_NO_PAD, bytes))
}

pub(super) fn valid_token(token: &str) -> bool {
    !token.is_empty() && token.len() <= MAX_TOKEN
        && token.bytes().all(|b| b.is_ascii_alphanumeric() || b"-_.~+/=".contains(&b))
}

fn transform(bytes: &[u8], protect: bool) -> io::Result<Vec<u8>> {
    protected_bytes(bytes, protect, PURPOSE)
}

pub(crate) fn protected_bytes(bytes: &[u8], protect: bool, purpose: &[u8]) -> io::Result<Vec<u8>> {
    if bytes.is_empty() || bytes.len() > MAX_BLOB {
        return Err(io::ErrorKind::InvalidData.into());
    }
    let input = Blob { len: bytes.len() as u32, data: bytes.as_ptr().cast_mut() };
    let entropy = Blob { len: purpose.len() as u32, data: purpose.as_ptr().cast_mut() };
    let mut out = Blob { len: 0, data: null_mut() };
    // Both input buffers are read-only and live through these synchronous calls.
    let success = unsafe {
        if protect {
            CryptProtectData(&input, null(), &entropy, null_mut(), null(), UI_FORBIDDEN, &mut out)
        } else {
            CryptUnprotectData(&input, null_mut(), &entropy, null_mut(), null(), UI_FORBIDDEN, &mut out)
        }
    };
    if success == 0 {
        return Err(io::Error::last_os_error());
    }
    if out.data.is_null() {
        return Err(io::ErrorKind::InvalidData.into());
    }
    // DPAPI owns the allocation until success. Copy it once, clear the system
    // plaintext buffer before freeing it, and never write plaintext to disk.
    let value = unsafe {
        let data = std::slice::from_raw_parts_mut(out.data, out.len as usize);
        let copy = data.to_vec();
        if !protect {
            for byte in data.iter_mut() {
                std::ptr::write_volatile(byte, 0);
            }
        }
        LocalFree(out.data.cast());
        copy
    };
    Ok(value)
}

pub(super) fn load(path: &Path) -> Option<String> {
    let mut blob = Vec::new();
    File::open(path).ok()?.take(MAX_BLOB as u64 + 1).read_to_end(&mut blob).ok()?;
    let token = String::from_utf8(transform(&blob, false).ok()?).ok()?;
    valid_token(&token).then_some(token)
}

pub(super) fn save(path: &Path, token: &str) -> io::Result<()> {
    if !valid_token(token) {
        return Err(io::ErrorKind::InvalidInput.into());
    }
    let encrypted = transform(token.as_bytes(), true)?;
    fs::create_dir_all(path.parent().ok_or(io::ErrorKind::InvalidInput)?)?;
    let temp = path.with_extension(format!("{}.tmp", nonce()?));
    let mut file = OpenOptions::new().create_new(true).write(true).open(&temp)?;
    let written = file.write_all(&encrypted).and_then(|_| file.sync_all());
    drop(file);
    let result = written.and_then(|_| fs::rename(&temp, path));
    if result.is_err() {
        let _ = fs::remove_file(temp);
    }
    result
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn encrypted_roundtrip_and_no_plaintext_fallback() {
        let root = std::env::temp_dir().join(format!("asis-test-{}", nonce().unwrap()));
        let path = root.join("session.dpapi");
        let value = "synthetic-asis-token-for-local-test";
        save(&path, value).unwrap();
        let blob = fs::read(&path).unwrap();
        assert!(!blob.windows(value.len()).any(|part| part == value.as_bytes()));
        assert_eq!(load(&path).as_deref(), Some(value));
        save(&path, "other-value").unwrap();
        assert!(save(&path, "invalid\r\nheader").is_err());
        assert_eq!(load(&path).as_deref(), Some("other-value"));
        fs::write(&path, &blob[..blob.len()/2]).unwrap();
        assert!(load(&path).is_none());
        fs::write(&path, b"raw-value").unwrap();
        assert!(load(&path).is_none());
        fs::remove_file(path).unwrap();
        fs::remove_dir(root).unwrap();
    }
}
