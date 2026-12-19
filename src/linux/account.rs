//! OAuth and Studio use independently authenticated envelopes. The key stays
//! in Secret Service. A locked provider never triggers a replacement key.
use base64::{engine::general_purpose::URL_SAFE_NO_PAD as B64, Engine};
use ring::{
    aead,
    rand::{SecureRandom, SystemRandom},
};
use std::{
    fs,
    io::{self, Write},
    os::unix::fs::OpenOptionsExt,
    path::Path,
    process::{Child, Command, Output, Stdio},
    time::{Duration, Instant},
    sync::Mutex,
};
use zeroize::Zeroizing;

static TEMP: Mutex<Option<Zeroizing<String>>> = Mutex::new(None);
static KEY: Mutex<Option<Zeroizing<[u8; 32]>>> = Mutex::new(None);
const PURPOSE: &[u8] = b"ASIS/Linux/YandexMusic/OAuth/v1";
fn error() -> io::Error {
    io::Error::other("Связка ключей ASIS недоступна")
}
fn random<const N: usize>() -> io::Result<[u8; N]> {
    let mut value = [0; N];
    SystemRandom::new().fill(&mut value).map_err(|_| error())?;
    Ok(value)
}
pub(super) fn nonce() -> io::Result<String> {
    Ok(B64.encode(random::<32>()?))
}
pub(super) fn valid_token(token: &str) -> bool {
    !token.is_empty()
        && token.len() <= 8192
        && token
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"-_.~+/=".contains(&b))
}
pub(crate) fn session_only() -> bool {
    TEMP.lock().unwrap().is_some()
}
pub(crate) fn remember(token: String) {
    if valid_token(&token) {
        *TEMP.lock().unwrap() = Some(Zeroizing::new(token));
    }
}
pub(super) fn forget() {
    TEMP.lock().unwrap().take();
    KEY.lock().unwrap().take();
}
// Give an unlocked desktop time to advertise the service. A broken prompt must
// not hold startup or a sign-out operation indefinitely.
fn tool() -> Command {
    let program = ["/usr/bin/secret-tool", "/run/current-system/sw/bin/secret-tool"]
        .into_iter().find(|p| Path::new(p).is_file()).unwrap_or("/usr/bin/secret-tool");
    Command::new(program)
}
fn finish(mut child: Child) -> io::Result<Output> {
    let limit = Instant::now() + Duration::from_secs(20);
    loop {
        if child.try_wait()?.is_some() { return child.wait_with_output(); }
        if Instant::now() >= limit {
            let _ = child.kill();
            let _ = child.wait();
            return Err(io::ErrorKind::TimedOut.into());
        }
        std::thread::sleep(Duration::from_millis(40));
    }
}
fn lookup(id: &str) -> io::Result<Zeroizing<[u8; 32]>> {
    let out = finish(tool()
        .args(["lookup", "application", "asis-music", "id", id])
        .stdin(Stdio::null())
        .stderr(Stdio::null())
        .stdout(Stdio::piped())
        .spawn()?)?;
    if !out.status.success() {
        return Err(error());
    }
    let bytes = Zeroizing::new(out.stdout);
    let mut value = Zeroizing::new([0; 32]);
    let raw = Zeroizing::new(
        B64.decode(std::str::from_utf8(&bytes).map_err(|_| error())?.trim())
            .map_err(|_| error())?,
    );
    if raw.len() != 32 {
        return Err(error());
    }
    value.copy_from_slice(&raw);
    Ok(value)
}
fn key(create: bool) -> io::Result<Zeroizing<[u8; 32]>> {
    let mut guard = KEY.lock().unwrap();
    if let Some(value) = guard.as_ref() {
        return Ok(value.clone());
    }
    let dir = super::data_dir();
    let marker = dir.join("secret-service-id");
    let value = match fs::read_to_string(&marker) {
        Ok(id)
            if id.len() == 43
                && id
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b"-_".contains(&b)) =>
        {
            lookup(&id)?
        }
        Err(e) if create && e.kind() == io::ErrorKind::NotFound => {
            fs::create_dir_all(&dir)?;
            let id = nonce()?;
            let key = Zeroizing::new(random::<32>()?);
            let mut child = tool()
                .args([
                    "store",
                    "--label=ASIS Music",
                    "application",
                    "asis-music",
                    "id",
                    &id,
                ])
                .stdin(Stdio::piped())
                .stdout(Stdio::null())
                .stderr(Stdio::null())
                .spawn()?;
            let sent = child
                .stdin
                .take()
                .ok_or_else(error)?
                .write_all(Zeroizing::new(B64.encode(*key)).as_bytes());
            if !finish(child)?.status.success() || sent.is_err() || lookup(&id)? != key {
                return Err(error());
            }
            // Do not expose a partially written marker after a crash or
            // overwrite a key created by a second instance.
            let stage = marker.with_extension(nonce()?);
            let mut f = fs::OpenOptions::new().write(true).create_new(true)
                .mode(0o600).open(&stage)?;
            let stored = f.write_all(id.as_bytes()).and_then(|_| f.sync_all())
                .and_then(|_| fs::hard_link(&stage, &marker));
            let _ = fs::remove_file(stage);
            stored?;
            key
        }
        _ => return Err(error()),
    };
    *guard = Some(value.clone());
    Ok(value)
}
fn transform(data: &[u8], protect: bool, purpose: &[u8], key: &[u8]) -> io::Result<Vec<u8>> {
    if data.len() > 65536 || (!protect && data.len() < 28) {
        return Err(error());
    }
    let key = aead::LessSafeKey::new(
        aead::UnboundKey::new(&aead::AES_256_GCM, key).map_err(|_| error())?,
    );
    let aad = aead::Aad::from(purpose);
    if protect {
        let nonce = random::<12>()?;
        let mut bytes = data.to_vec();
        key.seal_in_place_append_tag(aead::Nonce::assume_unique_for_key(nonce), aad, &mut bytes)
            .map_err(|_| error())?;
        Ok([nonce.as_slice(), &bytes].concat())
    } else {
        let mut bytes = Zeroizing::new(data[12..].to_vec());
        let nonce = aead::Nonce::try_assume_unique_for_key(&data[..12]).map_err(|_| error())?;
        Ok(key
            .open_in_place(nonce, aad, &mut bytes)
            .map_err(|_| error())?
            .to_vec())
    }
}
pub(crate) fn protected_bytes(data: &[u8], protect: bool, purpose: &[u8]) -> io::Result<Vec<u8>> {
    transform(data, protect, purpose, &key(protect)?[..])
}
pub(super) fn load(path: &Path) -> Option<String> {
    if let Some(token) = TEMP.lock().ok()?.as_ref() {
        return Some(token.to_string());
    }
    read_saved(path)
}
fn read_saved(path: &Path) -> Option<String> {
    if fs::metadata(path).ok()?.len() > 65536 {
        return None;
    }
    let value =
        String::from_utf8(protected_bytes(&fs::read(path).ok()?, false, PURPOSE).ok()?).ok()?;
    valid_token(&value).then_some(value)
}
pub(super) fn save(path: &Path, token: &str) -> io::Result<()> {
    let mut pending = TEMP.lock().map_err(|_| error())?;
    write_saved(path, token)?;
    pending.take();
    Ok(())
}

// Serialize retry with logout. A delayed retry cannot resurrect a signed-out session.
pub(super) fn persist_pending(path: &Path) -> bool {
    let Ok(mut pending) = TEMP.lock() else { return false };
    let Some(token) = pending.as_ref() else { return false };
    if write_saved(path, token).is_err() { return false; }
    pending.take();
    true
}

fn write_saved(path: &Path, token: &str) -> io::Result<()> {
    if !valid_token(token) {
        return Err(error());
    }
    // Check persistence using a fresh lookup, not the in-process key cache.
    let dir = super::data_dir();
    let marker = dir.join("secret-service-id");
    if path.try_exists()? && !marker.try_exists()? { return Err(error()); }
    let k = key(true)?;
    let id = fs::read_to_string(marker)?;
    if id.len() != 43 || !id.bytes().all(|b| b.is_ascii_alphanumeric() || b"-_".contains(&b))
        || lookup(&id)? != k { return Err(error()); }
    let data = transform(token.as_bytes(), true, PURPOSE, &k[..])?;
    let temp = path.with_extension(nonce()?);
    let mut stream = fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .mode(0o600)
        .open(&temp)?;
    let result = stream
        .write_all(&data)
        .and_then(|_| stream.sync_all())
        .and_then(|_| {
            if read_saved(&temp).as_deref() != Some(token) { return Err(error()); }
            fs::rename(&temp, path)
        });
    if result.is_err() {
        let _ = fs::remove_file(temp);
    }
    if result.is_ok() {
        if let Ok(directory) = fs::File::open(&dir) { let _ = directory.sync_all(); }
    }
    result
}
#[test]
fn secret_service_authenticates_context_and_ciphertext() {
    let key = [24; 32];
    let mut sample = transform(b"synthetic-session", true, PURPOSE, &key).unwrap();
    assert_eq!(
        transform(&sample, false, PURPOSE, &key).unwrap(),
        b"synthetic-session"
    );
    assert!(transform(&sample, false, b"Studio", &key).is_err());
    sample[15] ^= 1;
    assert!(transform(&sample, false, PURPOSE, &key).is_err());
    assert!(transform(b"plaintext", false, PURPOSE, &key).is_err());
}
