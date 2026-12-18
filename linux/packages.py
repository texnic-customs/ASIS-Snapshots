"""Create native ASIS packages on the build host, without root or maintainer scripts."""
from argparse import ArgumentParser
from pathlib import Path, PurePosixPath
import gzip
import hashlib
import io
import os
import re
import struct
import tarfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
VERSION = re.search(r'^version = "(\d+\.\d+\.\d+)"', (ROOT / 'Cargo.toml').read_text('utf-8'), re.M)[1]
ARCH = {'x64': ('amd64', 62), 'arm64': ('arm64', 183)}
STAMP = int(os.environ.get('SOURCE_DATE_EPOCH', '1735689600'))
DEPENDENCIES = ('libc6 (>= 2.35), libasound2t64 | libasound2, libgtk-3-0t64 | libgtk-3-0, '
                'libdbus-1-3, libwebkit2gtk-4.1-0, libxkbcommon0, libxkbcommon-x11-0, '
                'libwayland-client0, libx11-6, libxdo3, libmpv2, libsecret-tools, pulseaudio-utils, '
                'xdg-utils, xdg-user-dirs, ffmpeg, ca-certificates')


def validate_elf(blob, arch):
    if blob[:6] != b'\x7fELF\x02\x01' or len(blob) < 1_000_000:
        raise ValueError('Expected a complete Linux ELF64 executable')
    if struct.unpack_from('<H', blob, 18)[0] != ARCH[arch][1]:
        raise ValueError(f'Wrong architecture for {arch}')
    if b'libwebkit2gtk-4.1.so' not in blob or b'libasound.so' not in blob:
        raise ValueError('Missing Linux webview or audio dependency')


def entries(binary, kind):
    docs = 'usr/share/doc/asis-music/'
    files = {'usr/bin/asis-music': (binary, 0o755),
             'usr/share/applications/asis-music.desktop': ((HERE / 'asis-music.desktop').read_bytes().replace(b'\r\n', b'\n'), 0o644),
             'usr/share/icons/hicolor/256x256/apps/asis-music.png': ((ROOT / 'assets/tune.png').read_bytes(), 0o644),
             docs + 'copyright': ((ROOT / 'LICENSE').read_bytes(), 0o644),
             docs + 'README.md': ((HERE / 'README.md').read_bytes(), 0o644)}
    if kind:
        files['usr/share/asis-music/package-format'] = ((kind + '\n').encode(), 0o644)
    return files


def tar(items, *, directories=False):
    output = io.BytesIO()
    with gzip.GzipFile(fileobj=output, mode='wb', mtime=STAMP, compresslevel=6) as gz:
        with tarfile.open(fileobj=gz, mode='w|', format=tarfile.GNU_FORMAT) as pack:
            if directories:
                # dpkg creates parents only when they have their own archive
                # entries. Declare every directory before installing files.
                parents = {p for name in items for p in PurePosixPath(name).parents if p.parts}
                for path in sorted(parents, key=lambda p: (len(p.parts), p.parts)):
                    info = tarfile.TarInfo('./' + path.as_posix() + '/')
                    info.type = tarfile.DIRTYPE
                    info.mode, info.mtime = 0o755, STAMP
                    info.uname = info.gname = 'root'
                    pack.addfile(info)
            for name, (payload, mode) in sorted(items.items()):
                info = tarfile.TarInfo('./' + name)
                info.size, info.mode, info.mtime = len(payload), mode, STAMP
                info.uname = info.gname = 'root'
                pack.addfile(info, io.BytesIO(payload))
    return output.getvalue()


def member(name, blob):
    header = f'{name:<16}{STAMP:<12}{0:<6}{0:<6}100644  {len(blob):<10}'.encode() + bytes([96, 10])
    assert len(header) == 60
    return header + blob + (b'\n' if len(blob) % 2 else b'')


def deb(files, arch):
    control = (
        f'Package: asis-music\nVersion: {VERSION}\nArchitecture: {ARCH[arch][0]}\n'
        'Section: sound\nPriority: optional\nMaintainer: TEXNIC Customs <texnic-customs@users.noreply.github.com>\n'
        'Homepage: https://github.com/texnic-customs/ASIS\n'
        f'Depends: {DEPENDENCIES}\n'
        f'Installed-Size: {sum((len(x[0])+1023)//1024 for x in files.values())}\n'
        'Description: ASIS desktop music player\n'
        ' Native desktop client for your music collection, lyrics and sound settings.\n'
    )
    sums = ''.join(f'{hashlib.md5(data).hexdigest()}  {name}\n' for name,(data,_) in sorted(files.items()))
    return (b'!<arch>\n' + member('debian-binary', b'2.0\n')
            + member('control.tar.gz', tar({'control': (control.encode(), 0o644), 'md5sums': (sums.encode(), 0o644)}))
            + member('data.tar.gz', tar(files, directories=True)))


def main():
    parser = ArgumentParser()
    parser.add_argument('binary', type=Path)
    parser.add_argument('arch', choices=ARCH)
    parser.add_argument('out', type=Path)
    parser.add_argument('--tree', choices=['rpm', 'appimage'])
    args = parser.parse_args()
    args.out.mkdir(exist_ok=True, parents=True)
    binary = args.binary.read_bytes()
    validate_elf(binary, args.arch)
    stem = f'ASIS-{VERSION}-Linux-{args.arch}'
    if args.tree:
        for name, (payload, mode) in entries(binary, 'rpm' if args.tree == 'rpm' else '').items():
            file = args.out / name
            file.parent.mkdir(parents=True, exist_ok=True)
            file.write_bytes(payload)
            file.chmod(mode)
        return
    (args.out / (stem + '.deb')).write_bytes(deb(entries(binary, 'deb'), args.arch))
    portable = {stem + '/' + Path(name).name: item for name,item in entries(binary, '').items()}
    (args.out / (stem + '.tar.gz')).write_bytes(tar(portable))


if __name__ == '__main__':
    main()
