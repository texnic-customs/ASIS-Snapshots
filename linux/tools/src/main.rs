//! Rootless RPM and type-2 AppImage packaging. No network, installation
//! scripts, publishing or access to the release-signing credentials.
use backhand::{
    compression::Compressor, FilesystemCompressor, FilesystemReader, FilesystemWriter, NodeHeader,
};
use std::{
    env,
    fs::{self, File},
    io::{BufReader, Cursor},
    path::PathBuf,
};
fn main() -> Result<(), Box<dyn std::error::Error>> {
    let args: Vec<_> = env::args().skip(1).collect();
    if args.len() != 5 {
        return Err("usage: asis-pack BINARY VERSION ARCH RUNTIME OUTPUT".into());
    }
    let arch = match args[2].as_str() {
        "x64" => "x86_64",
        "arm64" => "aarch64",
        _ => return Err("unknown architecture".into()),
    };
    let version = &args[1];
    let dest = PathBuf::from(&args[4]);
    fs::create_dir_all(&dest)?;
    let prefix = format!("ASIS-{version}-Linux-{}", args[2]);
    let root = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("..");
    let desktop = fs::read_to_string(root.join("asis-music.desktop"))?.replace("\r\n", "\n");
    let icon = fs::read(root.join("../assets/tune.png"))?;
    let elf = fs::read(&args[0])?;
    let runtime = fs::read(&args[3])?;
    assert_eq!(&elf[..6], b"\x7fELF\x02\x01");
    assert_eq!(&runtime[8..11], b"AI\x02");
    assert_eq!(&elf[18..20], &runtime[18..20]);
    assert_eq!(elf[18], if arch == "aarch64" { 183 } else { 62 });
    let files = [
        ("usr/bin/asis-music", elf, 0o755),
        (
            "usr/share/doc/asis-music/copyright",
            fs::read(root.join("../LICENSE"))?,
            0o644,
        ),
        (
            "usr/share/doc/asis-music/README.md",
            fs::read(root.join("README.md"))?,
            0o644,
        ),
        (
            "usr/share/applications/asis-music.desktop",
            desktop.as_bytes().to_vec(),
            0o644,
        ),
        (
            "usr/share/icons/hicolor/256x256/apps/asis-music.png",
            icon.clone(),
            0o644,
        ),
    ];
    let mut rpm = rpm::PackageBuilder::new(
        "asis-music",
        version,
        "GPL-3.0-only",
        arch,
        "ASIS music player",
    );
    rpm.using_config(rpm::BuildConfig::default().compression(rpm::CompressionType::Gzip))
        .release("1")
        .url("https://github.com/texnic-customs/ASIS");
    for dep in [
        "alsa-lib",
        "dbus-libs",
        "gtk3",
        "webkit2gtk4.1",
        "libmpv",
        "libsecret",
        "/usr/bin/secret-tool",
        "pulseaudio-utils",
        "xdg-utils",
        "xdg-user-dirs",
        "/usr/bin/ffmpeg",
        "ca-certificates",
    ] {
        rpm.requires(rpm::Dependency::any(dep));
    }
    for (name, data, mode) in &files {
        rpm.with_file_contents(
            data.clone(),
            rpm::FileOptions::new(format!("/{name}")).permissions(*mode),
        )?;
    }
    rpm.with_file_contents(
        "rpm\n",
        rpm::FileOptions::new("/usr/share/asis-music/package-format").permissions(0o644),
    )?;
    let rpm_path = dest.join(format!("{prefix}.rpm"));
    rpm.build()?.write_file(&rpm_path)?;
    let fresh = rpm::Package::open(&rpm_path)?;
    fresh.verify_digests()?;
    assert_eq!(fresh.metadata.get_arch()?, arch);
    assert_eq!(fresh.metadata.get_version()?, version);

    let image = dest.join(format!("{prefix}.AppImage"));
    let offset = runtime.len() as u64;
    let mut writer = FilesystemWriter::default();
    writer.set_root_mode(0o755);
    let hdr = |permissions| NodeHeader {
        permissions,
        ..NodeHeader::default()
    };
    writer.set_compressor(FilesystemCompressor::new(Compressor::Gzip, None)?);
    for dir in [
        "usr/bin",
        "usr/share/doc/asis-music",
        "usr/share/applications",
        "usr/share/icons/hicolor/256x256/apps",
    ] {
        writer.push_dir_all(dir, hdr(0o755))?;
    }
    for (name, data, mode) in files {
        writer.push_file(Cursor::new(data), name, hdr(mode))?;
    }
    writer.push_file(Cursor::new(icon.clone()), "asis-music.png", hdr(0o644))?;
    writer.push_file(Cursor::new(icon), ".DirIcon", hdr(0o644))?;
    writer.push_file(
        Cursor::new(desktop.replace("TryExec=asis-music\n", "").into_bytes()),
        "asis-music.desktop",
        hdr(0o644),
    )?;
    writer.push_file(
        Cursor::new(b"#!/bin/sh\nexec \"$APPDIR/usr/bin/asis-music\" \"$@\"\n"),
        "AppRun",
        hdr(0o755),
    )?;
    fs::write(&image, runtime)?;
    writer.write_with_offset(fs::OpenOptions::new().write(true).open(&image)?, offset)?;
    let mounted =
        FilesystemReader::from_reader_with_offset(BufReader::new(File::open(&image)?), offset)?;
    for item in [
        "AppRun",
        "usr/bin/asis-music",
        "asis-music.desktop",
        "asis-music.png",
    ] {
        assert!(
            mounted.files().any(|f| f.fullpath.ends_with(item)),
            "not packed: {}",
            item
        );
    }
    Ok(())
}
