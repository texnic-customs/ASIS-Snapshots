"""Read the actual ELF program headers without executing code from the package."""
import argparse
import re
import struct
from pathlib import Path
from packages import validate_elf


def elf(binary):
    count=struct.unpack_from('<H',binary,56)[0]
    offset=struct.unpack_from('<Q',binary,32)[0]
    entsize=struct.unpack_from('<H',binary,54)[0]
    dynamic, loads, interpreter = None, [], b''
    for i in range(count):
        kind,flags,start,base,_,filesz,memsz,_=struct.unpack_from('<IIQQQQQQ',binary,offset+i*entsize)
        if kind==1:
            assert flags & 3 != 3, 'writable executable segment'
            loads.append((start,base,filesz))
        elif kind==2:
            dynamic=binary[start:start+filesz]
        elif kind==3:
            interpreter=binary[start:start+filesz].rstrip(b'\0')
        elif kind==0x6474e551:
            assert not flags & 1, 'executable stack'
    assert dynamic, 'no dynamic dependencies'
    items=list(struct.iter_unpack('<QQ',dynamic))
    table=next(value for key,value in items if key==5)
    origin=next(start+table-base for start,base,size in loads if base<=table<base+size)
    def string(index):
        return binary[origin+index:binary.index(b'\0',origin+index)].decode('ascii')
    libs=[string(index) for tag,index in items if tag==1]
    paths=[string(index) for tag,index in items if tag in (15,29)]
    return interpreter.decode(),libs,paths


if __name__=='__main__':
    args=argparse.ArgumentParser()
    args.add_argument('binary',type=Path)
    args.add_argument('arch',choices=['x64','arm64'])
    params=args.parse_args()
    binary=params.binary.read_bytes()
    validate_elf(binary,params.arch)
    interpreter,libs,rpath=elf(binary)
    print(interpreter,libs,rpath)
    assert interpreter=={'x64':'/lib64/ld-linux-x86-64.so.2','arm64':'/lib/ld-linux-aarch64.so.1'}[params.arch]
    assert not rpath and all('/' not in lib and '\\' not in lib and ':' not in lib for lib in libs)
    for dependency in ('libwebkit2gtk-4.1.so','libgtk-3.so','libasound.so','libdbus-1.so'):
        assert any(lib.startswith(dependency) for lib in libs), dependency
    versions=[tuple(map(int,v.split(b'.'))) for v in re.findall(rb'GLIBC_(\d+\.\d+)',binary)]
    print('GLIBC',max(versions))
    assert b'C:\\Users\\' not in binary, 'build path leak'
