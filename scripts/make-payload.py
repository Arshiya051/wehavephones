#!/usr/bin/env python3
"""Collects the big archives that the slim APK leaves out and writes the signed download list.

Output (default payload-out/):
  <flat file names>   every archive, with '/' in its asset path replaced by '__'
  payload.json        {"version", "files":[{path,name,size,sha256}]}
  payload.sig         Base64 DER ECDSA signature of payload.json (key from env PAYLOAD_SIGNING_KEY)
"""
import base64
import fnmatch
import hashlib
import json
import os
import pathlib
import shutil
import sys
import time

ROOT = pathlib.Path(__file__).resolve().parents[1]
OUT = pathlib.Path(sys.argv[1]) if len(sys.argv) > 1 else ROOT / 'payload-out'
ARCHIVE = ('*.tzst', '*.txz', '*.xz', '*.wcp', '*.zst')
# same files the ParsWow build already leaves out of the APK
SKIP_MAIN = ('proton-*.txz', 'proton-*_container_pattern.tzst', 'preinstall/proton-*.wcp.xz')


def collect():
    found = {}
    for base, skip in ((ROOT / 'app/src/main/assets', SKIP_MAIN), (ROOT / 'app/src/parswow/assets', ())):
        for path in sorted(base.rglob('*')):
            if not path.is_file():
                continue
            rel = path.relative_to(base).as_posix()
            if not any(fnmatch.fnmatch(path.name, pattern) for pattern in ARCHIVE):
                continue
            if any(fnmatch.fnmatch(rel, pattern) or fnmatch.fnmatch(path.name, pattern) for pattern in skip):
                continue
            found[rel] = path
    return found


def sha256(path):
    digest = hashlib.sha256()
    with path.open('rb') as stream:
        while chunk := stream.read(1 << 20):
            digest.update(chunk)
    return digest.hexdigest()


def main():
    files = collect()
    if not files:
        sys.exit('make-payload: no archives found; run scripts/fetch-large-assets.sh and fetch-parswow-wine.py first')
    if OUT.exists():
        shutil.rmtree(OUT)
    OUT.mkdir(parents=True)
    entries = []
    for rel, path in files.items():
        name = rel.replace('/', '__')
        shutil.copyfile(path, OUT / name)
        entries.append({'path': rel, 'name': name, 'size': path.stat().st_size, 'sha256': sha256(path)})
    version = int(os.environ.get('PAYLOAD_VERSION') or time.time())
    manifest = json.dumps({'version': version, 'files': entries}, indent=1, sort_keys=True).encode()
    (OUT / 'payload.json').write_bytes(manifest)

    key_b64 = os.environ.get('PAYLOAD_SIGNING_KEY', '').strip()
    if not key_b64:
        sys.exit('make-payload: environment variable PAYLOAD_SIGNING_KEY is not set (see scripts/payload-keygen.py)')
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import ec
    key = serialization.load_der_private_key(base64.b64decode(key_b64), password=None)
    signature = key.sign(manifest, ec.ECDSA(hashes.SHA256()))   # DER, what Java's SHA256withECDSA expects
    (OUT / 'payload.sig').write_text(base64.b64encode(signature).decode() + '\n')
    total = sum(e['size'] for e in entries)
    print('make-payload: %d files, %.0f MB, version %d -> %s' % (len(entries), total / 1048576, version, OUT))


main()
