"""Generate the signed body, or validate an already signed ASIS release.
The private signing service never runs here. Verification uses Node's crypto.
"""
import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
from packages import VERSION, ROOT


def manifest(folder):
    pattern = re.compile('ASIS-' + re.escape(VERSION) + r'-Linux-(x64|arm64)\.(deb|rpm|AppImage|tar\.gz)')
    files = {}
    for file in sorted(folder.iterdir()):
        if not pattern.fullmatch(file.name):
            continue
        if file.is_symlink() or not file.is_file():
            raise ValueError(file)
        with file.open('rb') as binary:
            files[file.name] = hashlib.file_digest(binary, 'sha256').hexdigest()
    if not files:
        raise ValueError('No matching Linux packages')
    return {'schema':'asis-linux-v1', 'version':VERSION, 'files':files}


def check_signature(envelope):
    if not isinstance(envelope.get('body'), str) or not re.fullmatch('[a-fA-F0-9]{128}', envelope.get('sig','')):
        raise ValueError('Malformed signature envelope')
    js = """
const fs=require('node:fs'),crypto=require('node:crypto');
const {body,sig}=JSON.parse(fs.readFileSync(0,'utf8'));
const key=crypto.createPublicKey({key:fs.readFileSync(process.argv[1]),format:'der',type:'spki'});
if(!crypto.verify('sha256',Buffer.from(body,'utf8'),{key,dsaEncoding:'ieee-p1363'},Buffer.from(sig,'hex')))process.exit(1);
"""
    subprocess.run(['node','-e',js,str(ROOT / 'assets/library210.pub')],
                   input=json.dumps(envelope).encode('utf-8'), check=True)


if __name__ == '__main__':
    cli = argparse.ArgumentParser()
    cli.add_argument('folder', type=Path)
    commands = cli.add_mutually_exclusive_group(required=True)
    commands.add_argument('--body', type=Path)
    commands.add_argument('--verify', type=Path)
    args = cli.parse_args()
    expected = manifest(args.folder)
    if args.body:
        args.body.write_bytes(json.dumps(expected, separators=(',',':')).encode('utf-8'))
    else:
        envelope = json.loads(args.verify.read_text('utf-8'))
        check_signature(envelope)
        if json.loads(envelope['body']) != expected:
            raise ValueError('Packages differ from signed release')
        print('Signature and package hashes verified:', len(expected['files']))
