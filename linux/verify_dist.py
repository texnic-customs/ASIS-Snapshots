"""Verify every archive's embedded executable against the linked ELF."""
import argparse
import gzip
import hashlib
from pathlib import Path
import struct
import zlib
import tarfile
from packages import VERSION,validate_elf
from test_packages import inspect

RUNTIME={
    'x64':(944632,'617aa77314d57c8b8e4fae9c3f0b35af7b30d5529cb69e98f64f92510ed98a46'),
    'arm64':(936456,'9a72a744d221576c9347ec074243acc5c3c7568896b12714e0e82e9f0bf47900')
}


def rpm_binary(blob):
    # Lead, signature, 8-byte padding, main header, gzip CPIO.
    assert blob[:4] == b'\xed\xab\xee\xdb'
    offset = 96
    for header in range(2):
        assert blob[offset:offset+3] == b'\x8e\xad\xe8'
        count,size=struct.unpack_from('>II',blob,offset+8)
        offset += 16 + 16*count + size
        if not header:
            offset=(offset+7)&~7
    payload=gzip.decompress(blob[offset:])
    offset=0
    while offset<len(payload):
        assert payload[offset:offset+6] in (b'070701',b'070702')
        fields=[int(payload[offset+i:offset+i+8],16) for i in range(6,110,8)]
        mode,size,namelen=fields[1],fields[6],fields[11]
        offset+=110
        name=payload[offset:offset+namelen-1]
        offset=(offset+namelen+3)&~3
        if name.lstrip(b'./')==b'usr/bin/asis-music':
            assert mode & 0o777==0o755
            return payload[offset:offset+size]
        offset=(offset+size+3)&~3
    raise ValueError('missing RPM binary')


def verify(folder,arch,binary):
    stem=f'ASIS-{VERSION}-Linux-{arch}'
    validate_elf(binary,arch)
    directories=inspect((folder/(stem+'.deb')).read_bytes(),arch,binary)
    print(arch, directories, 'DEB directories verified before file entries (root, 0755)')
    with tarfile.open(folder/(stem+'.tar.gz')) as bundle:
        executable=bundle.getmember('./'+stem+'/asis-music')
        assert executable.mode==0o755
        assert bundle.extractfile(executable).read()==binary
    assert rpm_binary((folder/(stem+'.rpm')).read_bytes())==binary
    blob=(folder/(stem+'.AppImage')).read_bytes()
    offset,digest=RUNTIME[arch]
    assert hashlib.sha256(blob[:offset]).hexdigest()==digest
    assert blob[offset:offset+4]==b'hsqs'
    assert struct.unpack_from('<H',blob,offset+28)[0]==4
    root,=struct.unpack_from('<Q',blob,offset+32)
    table,=struct.unpack_from('<Q',blob,offset+64)
    block,position=divmod(root,65536)
    start=offset+table+block
    size,=struct.unpack_from('<H',blob,start)
    metadata=blob[start+2:start+2+(size&32767)]
    if not size&32768:
        metadata=zlib.decompress(metadata)
    kind,mode=struct.unpack_from('<HH',metadata,position)
    assert kind in (1,8) and mode & 0o777==0o755
    print(arch,'DEB, tar and RPM payloads verified. AppImage runtime, SquashFS and root mode verified.')


if __name__=='__main__':
    args=argparse.ArgumentParser()
    args.add_argument('folder',type=Path)
    args.add_argument('binary',type=Path)
    args.add_argument('arch',choices=['x64','arm64'])
    params=args.parse_args()
    verify(params.folder,params.arch,params.binary.read_bytes())
