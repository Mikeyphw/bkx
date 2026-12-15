#!/usr/bin/env python3
"""Build-only APK pair gate shared by BKX's ARM64 and x86_64 instrumentation lanes.

No install, emulator launch, release authority or network access. Read the actual
APK members and package/signing metadata rather than trusting artifact names.
"""
from __future__ import annotations
import argparse
import hashlib
import json
from pathlib import Path
import re
import runpy
import shutil
import struct
import subprocess
import tempfile
import zipfile

from bkx_apksigner_certificate import parse_certificate

ROOT = Path(__file__).resolve().parents[1]
ELF = runpy.run_path(str(ROOT / 'scripts/verify-bkx-go-android-executable.py'))
LOCK = runpy.run_path(str(ROOT / 'scripts/verify-bclone-source-lock.py'))
ABI_ARCH = {'arm64-v8a': 'arm64', 'x86_64': 'amd64'}
RCLONE_PROVENANCE = 'assets/bkx-rclone-runtime.properties'
PACKAGE = 'com.mikeyphw.bkx.android'
RUNNER = 'androidx.test.runner.AndroidJUnitRunner'
MAX_NATIVE = 250 * 1024 * 1024


def require(ok, why):
    if not ok:
        raise ValueError(why)


def run(*args):
    return subprocess.run([str(a) for a in args], check=True, text=True,
                          stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=180).stdout


def sha(path):
    h = hashlib.sha256()
    with path.open('rb') as stream:
        for block in iter(lambda: stream.read(1 << 20), b''):
            h.update(block)
    return h.hexdigest()


def properties(raw):
    out = {}
    for line in raw.decode('utf-8').splitlines():
        if not line or line.startswith('#'):
            continue
        k, sep, v = line.partition('=')
        require(sep and k and v and k not in out, 'Invalid or duplicate provenance field')
        out[k] = v
    return out


def members(archive, edition, abi):
    names = archive.namelist()
    require(len(names) == len(set(names)), 'Duplicate APK member')
    native = [n for n in names if n.startswith('lib/') and not n.endswith('/')]
    require(all(n.startswith(f'lib/{abi}/') and n.count('/') == 2 and n.endswith('.so')
                for n in native), 'Foreign or malformed native ABI member')
    go = f'lib/{abi}/libbkxgo.so'
    rclone = f'lib/{abi}/libbkxrclone_exec.so'
    require(go in native, 'Missing BKX Go runtime')
    require(edition in ('embedded', 'lite'), 'Unknown edition')
    require((rclone in native) == (edition == 'embedded') and
            (RCLONE_PROVENANCE in names) == (edition == 'embedded'), 'Edition runtime mismatch')
    return native, go, rclone


def check_metadata(text, abi, cgo, go_version):
    lines = text.splitlines()
    require(lines and lines[0].endswith(': ' + go_version), 'Unexpected Go toolchain')
    builds = {}
    for line in lines[1:]:
        fields = line.strip().split('\t')
        if len(fields) == 2 and fields[0] == 'build':
            key, sep, value = fields[1].partition('=')
            require(sep and key not in builds, 'Malformed Go build metadata')
            builds[key] = value
    expected = {'GOOS': 'android', 'GOARCH': ABI_ARCH[abi], 'CGO_ENABLED': str(cgo), '-buildmode': 'pie'}
    require(all(builds.get(k) == v for k, v in expected.items()), 'Go target metadata mismatch')
    return builds


def inspect_native(apk, edition, abi, lock_path, generated=None):
    lock = LOCK['load'](lock_path)
    with zipfile.ZipFile(apk) as archive, tempfile.TemporaryDirectory(prefix='bkx-iq-apk-') as tmp:
        native, go, rclone = members(archive, edition, abi)
        hashes = {}
        for member in native:
            info = archive.getinfo(member)
            require(20 <= info.file_size <= MAX_NATIVE, 'Native member size out of bounds')
            path = Path(tmp) / Path(member).name
            with archive.open(info) as src, path.open('wb') as dst:
                shutil.copyfileobj(src, dst)
            with path.open('rb') as src:
                header = src.read(64)
            require(header[:6] == b'\x7fELF\x02\x01' and struct.unpack_from('<H', header, 18)[0] == ELF['MACHINES'][abi], 'Native member ELF architecture mismatch')
            hashes[member] = sha(path)
            if member not in (go, rclone):
                continue
            ELF['inspect'](path, abi)
            info = run('go', 'version', '-m', path)
            meta = check_metadata(info, abi, int(member == rclone or abi == 'x86_64'), lock['go_version'])
            if member == go:
                require('\n\tpath\tbkx/cmd/bkx\n' in info, 'BKX executable module identity mismatch')
                for line in (ROOT / 'go.sum').read_text().splitlines():
                    mod, version, digest = line.split()
                    if not version.endswith('/go.mod'):
                        require(f'\n\tdep\t{mod}\t{version}\t{digest}\n' in info, 'BKX dependency metadata mismatch')
            else:
                require('\n\tpath\tgithub.com/rclone/rclone\n' in info or '\n\tmod\tgithub.com/rclone/rclone\t' in info, 'bclone module identity mismatch')
                require(meta.get('vcs.revision') == lock['commit'] and meta.get('vcs.modified') == 'false', 'bclone revision mismatch')
            if abi == 'x86_64':
                require(generated is not None, 'x86_64 requires independently generated runtime bytes')
                folder = 'bkx-go-runtime' if member == go else 'bkx-rclone-runtime'
                original = generated / folder / 'jniLibs' / abi / path.name
                require(original.is_file() and not original.is_symlink() and sha(original) == hashes[member], 'Packaged runtime differs from generated test runtime')
        if edition == 'embedded':
            prop = archive.getinfo(RCLONE_PROVENANCE)
            require(prop.file_size <= 4096, 'Unbounded provenance')
            data = properties(archive.read(prop))
            expected = {'provider':'bclone', 'resolution':'reviewed-source-lock', 'repository':lock['repository'],
                        'tag':lock['tag'], 'version':lock['tag'][1:], 'commit':lock['commit'],
                        'go_toolchain':lock['go_version'], 'ndk_revision':lock['ndk_revision'],
                        'android_arch':ABI_ARCH[abi], 'android_api':lock['android_api'], 'page_size':lock['page_size']}
            require(all(data.get(k) == v for k, v in expected.items()), 'Packaged bclone provenance differs from reviewed lock')
            require(re.fullmatch('[0-9a-f]{40}', data.get('tree','')), 'Missing bclone tree identity')
            if abi == 'x86_64':
                require(data.get('instrumentation_only') == 'true' and data.get('source_lock_sha256') == sha(lock_path) and
                        data.get('runtime_sha256') == hashes[rclone], 'Instrumentation bclone provenance mismatch')
            else:
                require(data.get('instrumentation_only') is None, 'Test-only provenance in ARM64 candidate')
        return hashes


def check_instrumentation_manifest(xml, package):
    # Legacy aapt badging does not promise instrumentation metadata. Read the
    # compiled manifest tree, requiring one direct manifest child and literals.
    elements = []
    stack = []
    for line in xml.splitlines():
        node = re.fullmatch(r'( *)E: ([^ ]+) \(line=\d+\)', line)
        if node:
            depth, name = len(node[1]), node[2]
            while stack and stack[-1][0] >= depth:
                stack.pop()
            item = (depth, name, {})
            if name == 'instrumentation':
                require(len(stack) == 1 and stack[0][1] == 'manifest', 'Unexpected instrumentation nesting')
                elements.append(item[2])
            stack.append(item)
            continue
        if not stack or stack[-1][1] != 'instrumentation':
            continue
        attr = re.match(r'( *)A: android:(name|targetPackage)(?:\(0x[0-9a-fA-F]+\))?=', line)
        if not attr:
            continue
        require(len(attr[1]) > stack[-1][0], 'Malformed instrumentation attribute depth')
        field = attr[2]
        literal = re.fullmatch(r'"([^"\r\n]+)"(?: \(Raw: "([^"\r\n]+)"\))?', line[attr.end():])
        require(literal and (literal[2] is None or literal[1] == literal[2]), 'Nonliteral instrumentation attribute')
        values = stack[-1][2]
        require(field not in values, 'Duplicate instrumentation attribute')
        values[field] = literal[1]
    require(elements == [{'name': RUNNER, 'targetPackage': package}], 'Instrumentation runner or target mismatch')


def check_badging(app_text, test_text, abi, test_manifest):
    package = PACKAGE + ('.instrumentation' if abi == 'x86_64' else '')
    pattern = r"^package: name='([^']+)'"
    require(re.findall(pattern, app_text, re.M) == [package], 'Application identity mismatch')
    require(re.findall(pattern, test_text, re.M) == [package + '.test'], 'Test package identity mismatch')
    check_instrumentation_manifest(test_manifest, package)
    require(re.search(r'^application-debuggable\s*$', app_text, re.M), 'Application must be a debug candidate')
    return package


def check_apk_identity(aapt, app, test, abi):
    return check_badging(run(aapt, 'dump', 'badging', app), run(aapt, 'dump', 'badging', test), abi,
                         run(aapt, 'dump', 'xmltree', test, 'AndroidManifest.xml'))

def cert(tool, apk):
    out = run(tool, 'verify', '--verbose', '--print-certs', apk)
    require(re.search(r'^Verifies\s*$', out, re.M), 'APK signature not verified')
    return parse_certificate(out)


def verify(args):
    source = run('git', '-C', ROOT, 'rev-parse', 'HEAD').strip()
    require(source == args.source and not run('git', '-C', ROOT, 'status', '--porcelain', '--untracked-files=normal').strip(), 'Source identity or cleanliness mismatch')
    tree = run('git', '-C', ROOT, 'rev-parse', 'HEAD^{tree}').strip()
    for path in (args.app, args.test):
        require(path.is_file() and not path.is_symlink(), 'Missing or nonregular APK')
    package = check_apk_identity(args.aapt, args.app, args.test, args.abi)
    app_cert, test_cert = cert(args.apksigner, args.app), cert(args.apksigner, args.test)
    require(app_cert == test_cert, 'App/test signer mismatch')
    lock = ROOT / 'config/bclone-android-source.lock'
    hashes = inspect_native(args.app, args.edition, args.abi, lock, args.generated)
    # Test APKs may include libraries for test helpers, but never a second BKX runtime.
    with zipfile.ZipFile(args.test) as archive:
        names = archive.namelist()
        require(len(names) == len(set(names)), 'Duplicate test APK member')
        require(not any(n.endswith(('/libbkxgo.so','/libbkxrclone_exec.so')) for n in names), 'Test APK contains independent BKX native executable')
        for n in names:
            if not n.startswith('lib/') or n.endswith('/'):
                continue
            require(n.startswith(f'lib/{args.abi}/') and n.count('/') == 2 and n.endswith('.so'), 'Foreign test APK ABI member')
            with archive.open(n) as src:
                header = src.read(20)
            require(len(header) == 20 and header[:6] == b'\x7fELF\x02\x01' and
                    struct.unpack_from('<H', header, 18)[0] == ELF['MACHINES'][args.abi], 'Test native member ELF architecture mismatch')
    return {'schema':'bkx-instrumentation-foundation-v1', 'source_sha':source, 'source_tree':tree,
            'edition':args.edition, 'abi':args.abi, 'application_id':package, 'runner':package+'.test/'+RUNNER,
            'app_sha256':sha(args.app), 'test_apk_sha256':sha(args.test), 'signing_certificate_sha256':app_cert,
            'native_sha256':hashes, 'bclone_source_lock_sha256':sha(lock), 'build_verified':True,
            'device_qualified':False, 'release_qualified':False, 'parity_qualified':False}


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--app', type=Path, required=True)
    p.add_argument('--test', type=Path, required=True)
    p.add_argument('--abi', choices=ABI_ARCH, required=True)
    p.add_argument('--edition', choices=('embedded','lite'), required=True)
    p.add_argument('--source', required=True)
    p.add_argument('--aapt', required=True)
    p.add_argument('--apksigner', required=True)
    p.add_argument('--generated', type=Path)
    args = p.parse_args()
    try:
        print(json.dumps(verify(args), sort_keys=True, indent=2))
    except (OSError, ValueError, zipfile.BadZipFile, subprocess.SubprocessError) as exc:
        p.exit(2, f'BKX_INSTRUMENTATION_PAIR_REJECTED: {exc}\n')


if __name__ == '__main__':
    main()
