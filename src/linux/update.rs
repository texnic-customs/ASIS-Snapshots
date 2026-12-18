//! Verify a detached release manifest with the bundled ASIS public key.
//! Package-manager files are handed back to the desktop, never overwritten.
use super::*;
use ring::signature::{UnparsedPublicKey, ECDSA_P256_SHA256_FIXED};
use std::os::unix::fs::PermissionsExt;
const SIGNATURE: &str = "Не удалось проверить подпись выпуска Linux";
const PUBLIC_KEY: &[u8] = include_bytes!("../../assets/library210.pub");

fn package(arm: bool, kind: &str) -> &'static str {
    match (arm, kind) {
        (true, "rpm") => "-Linux-arm64.rpm",
        (false, "rpm") => "-Linux-x64.rpm",
        (true, "deb") => "-Linux-arm64.deb",
        (false, "deb") => "-Linux-x64.deb",
        (true, "AppImage") => "-Linux-arm64.AppImage",
        (false, "AppImage") => "-Linux-x64.AppImage",
        (true, _) => "-Linux-arm64.tar.gz",
        (false, _) => "-Linux-x64.tar.gz",
    }
}
pub fn linux_suffix() -> &'static str {
    let kind = if std::env::var_os("APPIMAGE").is_some() {
        "AppImage".to_string()
    } else if std::env::current_exe().ok().as_deref() == Some(Path::new("/usr/bin/asis-music")) {
        fs::read_to_string("/usr/share/asis-music/package-format").unwrap_or_default()
    } else {
        String::new()
    };
    package(cfg!(target_arch = "aarch64"), kind.trim())
}

fn signed(raw: &[u8], key: &[u8], version: &str, asset: &str, digest: &str) -> bool {
    let Ok(data) = serde_json::from_slice::<Value>(raw) else {
        return false;
    };
    let (Some(body), Some(sig)) = (data["body"].as_str(), data["sig"].as_str()) else {
        return false;
    };
    if !sig.is_ascii() || sig.len() != 128 {
        return false;
    }
    let mut bytes = [0u8; 64];
    for (i, b) in bytes.iter_mut().enumerate() {
        let Ok(value) = u8::from_str_radix(&sig[2 * i..2 * i + 2], 16) else {
            return false;
        };
        *b = value;
    }
    if UnparsedPublicKey::new(&ECDSA_P256_SHA256_FIXED, key)
        .verify(body.as_bytes(), &bytes)
        .is_err()
    {
        return false;
    }
    let Ok(list) = serde_json::from_str::<Value>(body) else {
        return false;
    };
    list["schema"] == "asis-linux-v1"
        && list["version"] == version
        && list["files"][asset] == digest
}
fn validate(release: &Release, name: &str) -> Result<(), String> {
    let ver = &release.version;
    if stable_version(&format!("v{ver}")).is_none()
        || release.url != format!("{DOWNLOADS}v{ver}/{name}")
    {
        return Err(SIGNATURE.into());
    }
    let raw = agent()
        .get(format!("{DOWNLOADS}v{ver}/ASIS-{ver}-Linux.json"))
        .header("User-Agent", USER_AGENT)
        .call()
        .map_err(|_| SIGNATURE)?
        .body_mut()
        .with_config()
        .limit(65536)
        .read_to_vec()
        .map_err(|_| SIGNATURE)?;
    if !signed(
        &raw,
        &PUBLIC_KEY[26..],
        ver,
        name,
        release.sha256.as_deref().ok_or(SIGNATURE)?,
    ) {
        return Err(SIGNATURE.into());
    }
    Ok(())
}

pub fn install(release: &Release, progress: impl Fn(u64, u64)) -> Result<(), String> {
    let suffix = linux_suffix();
    let name = format!("ASIS-{}{suffix}", release.version);
    validate(release, &name)?;
    let image = std::env::var_os("APPIMAGE")
        .map(PathBuf::from)
        .filter(|p| p.is_absolute());
    let mut dir = image
        .as_ref()
        .and_then(|p| p.parent().map(Path::to_owned))
        .unwrap_or_else(crate::export::downloads_dir);
    let mut staging = dir.join(format!(
        ".asis-update-{}",
        crate::api::login_nonce().map_err(|e| e.to_string())?
    ));
    if fs::create_dir_all(&dir)
        .and_then(|_| fs::create_dir(&staging))
        .is_err()
    {
        dir = crate::pick::folder(None, "Сохранить проверенное обновление ASIS")
            .ok_or("Скачивание отменено")?;
        staging = dir.join(staging.file_name().unwrap());
        fs::create_dir(&staging).map_err(|e| e.to_string())?;
    }
    let file = staging.join(&name);
    let result = (|| -> Result<(), String> {
        fetch(release, &file, &progress)?;
        if suffix.ends_with(".AppImage") {
            fs::set_permissions(&file, fs::Permissions::from_mode(0o755))
                .map_err(|e| e.to_string())?;
            if let Some(old) = image.as_ref().filter(|old| old.parent() == Some(&dir)) {
                let backup = dir.join(format!("ASIS-{VERSION}{suffix}.previous"));
                // Hard link preserves the exact working inode across an atomic replacement.
                if old.is_symlink() || !old.is_file() {
                    return Err("Проверьте путь к AppImage".into());
                }
                fs::hard_link(old, &backup)
                    .map_err(|e| format!("Не удалось сохранить прежнюю версию ({e})"))?;
                if let Err(e) = fs::rename(&file, old) {
                    let _ = fs::remove_file(backup);
                    return Err(e.to_string());
                }
                if let Err(e) = std::process::Command::new(old)
                    .arg(format!("--asis-restart={}", std::process::id()))
                    .spawn()
                {
                    fs::rename(&backup, old).map_err(|e| {
                        format!("Верните прежнюю версию из {} ({e})", backup.display())
                    })?;
                    return Err(e.to_string());
                }
                return Ok(());
            }
        }
        let dest = dir.join(&name);
        fs::hard_link(&file, &dest)
            .map_err(|e| format!("Проверьте свободное место и имя файла ({e})"))?;
        if suffix.ends_with(".AppImage") {
            crate::linux::reveal(&dir);
            return Err(format!(
                "Обновление проверено. Запустите {}",
                dest.display()
            ));
        }
        if suffix.ends_with(".tar.gz") {
            crate::linux::reveal(&dir);
        } else if let Ok(mut child) = std::process::Command::new("xdg-open").arg(&dest).spawn() {
            std::thread::spawn(move || {
                let _ = child.wait();
            });
        } else {
            crate::linux::reveal(&dir);
        }
        Ok(())
    })();
    let _ = fs::remove_file(file);
    let _ = fs::remove_dir(staging);
    result
}
#[test]
fn signed_linux_manifest_binds_file_platform_digest_and_version() {
    use ring::{
        rand::SystemRandom,
        signature::{EcdsaKeyPair, KeyPair, ECDSA_P256_SHA256_FIXED_SIGNING},
    };
    let rng = SystemRandom::new();
    let alg = &ECDSA_P256_SHA256_FIXED_SIGNING;
    let der = EcdsaKeyPair::generate_pkcs8(alg, &rng).unwrap();
    let key = EcdsaKeyPair::from_pkcs8(alg, der.as_ref(), &rng).unwrap();
    let public = key.public_key().as_ref();
    let file = "ASIS-2.2.0-Linux-x64.deb";
    let body =
        json!({"schema":"asis-linux-v1","version":"2.2.0","files":{(file):"abc"}}).to_string();
    let sig = hex(key.sign(&rng, body.as_bytes()).unwrap().as_ref());
    let raw = json!({"body":body,"sig":sig}).to_string();
    let check = |v: &str, f: &str, d: &str| signed(raw.as_bytes(), public, v, f, d);
    assert!(check("2.2.0", file, "abc"));
    assert!(!check("2.2.0", file, "def") && !check("2.2.0", "ASIS-2.2.0-Linux-arm64.deb", "abc"));
    assert!(
        !check("2.2.1", file, "abc")
            && !signed(
                raw.replace("abc", "def").as_bytes(),
                public,
                "2.2.0",
                file,
                "def"
            )
    );
    assert_eq!(package(false, "rpm"), "-Linux-x64.rpm");
    assert_eq!(package(true, "AppImage"), "-Linux-arm64.AppImage");
    assert_eq!(package(true, "deb"), "-Linux-arm64.deb");
    assert_eq!(package(false, ""), "-Linux-x64.tar.gz");
}
