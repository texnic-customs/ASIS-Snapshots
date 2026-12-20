//! ALSA may expose all PipeWire/PulseAudio sinks as the same "default" PCM.
//! Keep one idle subscription and refresh the profile key on server events.
//! No changes to the mixer, selected sink, codec or system sound server.
use std::{
    io::{BufRead, BufReader},
    os::unix::process::CommandExt,
    process::{Command, Stdio},
    sync::{OnceLock, RwLock},
    time::{Duration, Instant},
};

static ROUTE: OnceLock<RwLock<String>> = OnceLock::new();
const PACTL: &str = "/usr/bin/pactl";

fn read_default() -> Option<String> {
    let out = Command::new("/usr/bin/timeout")
        .args(["0.35", PACTL, "get-default-sink"])
        .env("LC_ALL", "C")
        .stderr(Stdio::null())
        .stdin(Stdio::null())
        .output()
        .ok()?;
    if !out.status.success() {
        return None;
    }
    let id = String::from_utf8(out.stdout).ok()?.trim().to_owned();
    (id.len() <= 256
        && !id.is_empty()
        && id
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"._-:".contains(&b)))
    .then_some(id)
}
fn refresh() {
    if let Some(id) = read_default() {
        if let Some(route) = ROUTE.get() {
            *route.write().unwrap() = id;
        }
    }
}
fn monitor() {
    loop {
        let mut cmd = Command::new(PACTL);
        cmd.arg("subscribe")
            .env("LC_ALL", "C")
            .stdin(Stdio::null())
            .stderr(Stdio::null())
            .stdout(Stdio::piped());
        // The helper may be sleeping when ASIS exits, so close it with the parent.
        let pid = std::process::id();
        unsafe {
            cmd.pre_exec(move || {
                if libc::prctl(libc::PR_SET_PDEATHSIG, libc::SIGTERM) != 0
                    || libc::getppid() as u32 != pid
                {
                    return Err(std::io::Error::last_os_error());
                }
                Ok(())
            });
        }
        let Ok(mut child) = cmd.spawn() else { return };
        let reader = BufReader::new(child.stdout.take().unwrap());
        let started = Instant::now();
        refresh();
        for line in reader.lines().map_while(Result::ok) {
            if line.contains(" on server ")
                || line.contains(" on server #")
                || line.ends_with(" on server")
            {
                refresh()
            }
        }
        let _ = child.wait();
        if started.elapsed() < Duration::from_secs(2) {
            return;
        }
        std::thread::sleep(Duration::from_secs(3));
    }
}
pub fn endpoint(base: String) -> String {
    let route = ROUTE
        .get_or_init(|| {
            let init = read_default();
            if init.is_some() {
                let _ = std::thread::Builder::new()
                    .name("asis-pulse".into())
                    .spawn(monitor);
            }
            RwLock::new(init.unwrap_or_default())
        })
        .read()
        .unwrap();
    if route.is_empty() {
        base
    } else {
        format!("pulse:{route}")
    }
}

/// Match by sink ID, never by display name. Called only by the open worker.
pub fn device_name(endpoint:&str)->Option<String>{
    let id=endpoint.strip_prefix("pulse:")?;
    let out=Command::new("/usr/bin/timeout")
        .args(["0.35",PACTL,"--format=json","list","sinks"])
        .env("LC_ALL","C").stdin(Stdio::null()).stderr(Stdio::null()).output().ok()?;
    let sinks:serde_json::Value=serde_json::from_slice(&out.stdout).ok()?;
    let sink=sinks.as_array()?.iter().find(|s|s["name"]==id)?;
    let name=sink["description"].as_str()?.trim();
    (!name.is_empty() && name!=id).then(||name.to_owned())
}
