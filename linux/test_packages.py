import io
import tempfile
import tarfile
import unittest
from pathlib import Path, PurePosixPath
from packages import ARCH, VERSION, deb, entries, validate_elf
from manifest import manifest


def unpack(package):
    assert package.startswith(b'!<arch>\n')
    offset = 8
    while offset < len(package):
        header = package[offset:offset+60]
        assert header.endswith(bytes((96,10)))
        name = header[:16].decode().strip()
        length = int(header[48:58].decode())
        offset += 60
        yield name, package[offset:offset+length]
        offset += length + length%2
    assert offset == len(package)


def inspect_layout(members):
    seen = set()
    dirs = set()
    files = set()
    for member in members:
        path = PurePosixPath(member.name)
        assert path.parts and path.parts[0] == 'usr' and '..' not in path.parts
        assert path not in seen and member.uid == member.gid == 0
        assert path.parent == PurePosixPath('.') or path.parent in dirs, f'Missing parent of {path}'
        seen.add(path)
        if member.isdir():
            assert not files and member.mode == 0o755 and member.size == 0
            dirs.add(path)
        else:
            assert member.isfile()
            files.add(path)
    assert files and dirs == {p for name in files for p in name.parents if p.parts}
    return len(dirs)


def inspect(package, arch, binary):
    result = dict(unpack(package))
    assert result['debian-binary'] == b'2.0\n'
    with tarfile.open(fileobj=io.BytesIO(result['control.tar.gz'])) as meta:
        ctl=meta.extractfile('./control').read()
        assert ('Architecture: ' + ARCH[arch][0] + '\n').encode() in ctl
        assert ('Version: ' + VERSION + '\n').encode() in ctl
        assert b'libsecret-tools' in ctl and b'libwebkit2gtk-4.1-0' in ctl
    with tarfile.open(fileobj=io.BytesIO(result['data.tar.gz'])) as data:
        file = data.getmember('./usr/bin/asis-music')
        assert file.mode == 0o755
        assert data.extractfile(file).read() == binary
        assert data.extractfile('./usr/share/asis-music/package-format').read() == b'deb\n'
        assert b'Exec=asis-music %u' in data.extractfile('./usr/share/applications/asis-music.desktop').read()
        return inspect_layout(data.getmembers())


class TestPackage(unittest.TestCase):
    def test_roundtrip(self):
        for arch in ARCH:
            self.assertGreater(inspect(deb(entries(b'test','deb'),arch),arch,b'test'), 0)

    def test_missing_package_directory(self):
        blob = dict(unpack(deb(entries(b'test','deb'),'x64')))['data.tar.gz']
        with tarfile.open(fileobj=io.BytesIO(blob)) as data:
            members = data.getmembers()
        missing = [m for m in members if m.name != './usr/share/asis-music']
        with self.assertRaisesRegex(AssertionError, 'Missing parent of usr/share/asis-music/package-format'):
            inspect_layout(missing)
        with self.assertRaises(AssertionError):
            inspect_layout(list(reversed(members)))
        members[0].mode = 0o644
        with self.assertRaises(AssertionError):
            inspect_layout(members)

    def test_wrong_binary(self):
        with self.assertRaises(ValueError):
            validate_elf(b'MZ'+bytes(1200000),'x64')

    def test_manifest_no_drafts(self):
        with tempfile.TemporaryDirectory() as d:
            root=Path(d)
            for ext in ['.deb','.tar.gz','.deb.part','.json','.exe']:
                (root/f'ASIS-{VERSION}-Linux-x64{ext}').write_bytes(b'test')
            self.assertEqual(len(manifest(root)['files']),2)


if __name__ == '__main__':
    unittest.main()
