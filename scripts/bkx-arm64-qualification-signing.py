#!/usr/bin/env python3
"""IQ19 persistent ARM64 debug pair signing. No Gradle, device or release authority."""
from __future__ import annotations
import argparse
import base64
import hashlib
import os
from pathlib import Path
import re
import runpy
import shutil
import stat
import subprocess
import sys
import tempfile
from types import SimpleNamespace
import zipfile

sys.path.insert(0, str(Path(__file__).resolve().parent))
import sign_bkx_hosted_pair as S
import bkx_hosted_artifacts as A

D = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name('bkx-device-instrumentation.py'))))
H = D.H
require = S.require
WORKFLOW = 'bkx-instrumentation-foundation.yml'
BRANCH = 'refs/heads/qualification/stgui13m-partial12'
FILES = ('app.apk', 'test.apk', 'pair.json', 'producer.json')
MEMBERS = {f'{e}/{n}' for e in H.EDITIONS for n in FILES} | {
    f'{e}/toolchain/{n}' for e in H.EDITIONS for n in H.TOOLCHAIN_FILES}
MAX_ARCHIVE = 4 * D.MAX_APK + 1024 * 1024
JAR_SIGNATURE = re.compile(r'META-INF/(?:MANIFEST\.MF|[^/]+\.(?:SF|RSA|DSA|EC)|SIG-[^/]+)\Z', re.I)


def admission(expected, env):
    require(env.get('GITHUB_REPOSITORY') == A.REPO and env.get('GITHUB_REF') == BRANCH and
            env.get('GITHUB_EVENT_NAME') == 'workflow_dispatch' and env.get('GITHUB_RUN_ATTEMPT') == '1' and
            env.get('GITHUB_WORKFLOW_REF') == f'{A.REPO}/.github/workflows/{WORKFLOW}@{BRANCH}',
            'explicit qualification branch dispatch attempt 1 required')
    bind = D.source_binding(env['GITHUB_RUN_ID'], env['GITHUB_RUN_ATTEMPT'])
    require(D.HEX40.fullmatch(expected) and expected == bind['source_sha'] == env.get('GITHUB_SHA'),
            'qualification source mismatch')
    return bind


def artifact_name(kind, bind):
    require(kind in ('debug-input', 'signed-intermediate'), 'unexpected artifact role')
    return f"bkx-arm64-{kind}-{bind['run_id']}-{bind['run_attempt']}"


def extract(archive, out):
    require(not out.exists() and not out.is_symlink(), 'artifact output already exists')
    with zipfile.ZipFile(archive) as z:
        infos = z.infolist()
        allowed_dirs = {f'{e}/' for e in H.EDITIONS} | {f'{e}/toolchain/' for e in H.EDITIONS}
        names = [i.filename for i in infos]
        require(len(names) == len(set(names)) and {i.filename for i in infos if not i.is_dir()} == MEMBERS and
                all(not i.is_dir() or i.filename in allowed_dirs for i in infos), 'artifact member roster mismatch')
        require(sum(i.file_size for i in infos) <= MAX_ARCHIVE, 'artifact expanded size outside bound')
        for i in infos:
            mode = i.external_attr >> 16
            require(not stat.S_ISLNK(mode) and (stat.S_IFMT(mode) in (0, stat.S_IFDIR if i.is_dir() else stat.S_IFREG)),
                    'artifact member type refused')
            if not i.is_dir():
                require(0 < i.file_size <= (D.MAX_APK if i.filename.endswith('.apk') else 65536),
                        'artifact member size outside bound')
        out.mkdir()
        for i in infos:
            if i.is_dir():
                continue
            p = out / i.filename
            p.parent.mkdir(parents=True, exist_ok=True)
            with z.open(i) as src, p.open('xb') as dst:
                shutil.copyfileobj(src, dst, 1 << 20)


def fetch(kind, out, bind):
    name = artifact_name(kind, bind)
    run = int(bind['run_id'])
    rows = A.api(f'repos/{A.REPO}/actions/runs/{run}/artifacts?per_page=100')
    matches = [x for x in rows['artifacts'] if x.get('name') == name]
    require(len(matches) == 1, 'missing or ambiguous same-run artifact')
    row = matches[0]
    ident = row['id']
    digest = row.get('digest', '')
    require(type(ident) is int and ident > 0 and re.fullmatch(r'sha256:[0-9a-f]{64}', digest), 'invalid artifact reference')
    meta = A.api(f'repos/{A.REPO}/actions/artifacts/{ident}')
    origin = meta.get('workflow_run') or {}
    size = meta.get('size_in_bytes')
    require(meta.get('id') == ident and meta.get('name') == name and meta.get('expired') is False and
            meta.get('digest') == digest and origin.get('id') == run and origin.get('head_sha') == bind['source_sha'] and
            type(size) is int and 0 < size <= MAX_ARCHIVE, 'artifact identity mismatch')
    require(not out.exists() and not out.is_symlink(), 'artifact destination already exists')
    out.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='bkx-arm64-fetch-', dir=out.parent) as tmp:
        p = Path(tmp)
        archive = p / 'artifact.zip'
        with archive.open('xb') as stream:
            proc = subprocess.run(['gh', 'api', f'repos/{A.REPO}/actions/artifacts/{ident}/zip'],
                                  stdout=stream, stderr=subprocess.PIPE, timeout=600)
        require(proc.returncode == 0 and archive.stat().st_size == size and H.sha(archive) == digest[7:],
                'artifact download digest mismatch')
        extract(archive, p/'unpacked')
        (p/'unpacked').rename(out)
    print(f'VERIFIED_ARM64_INPUT role={kind} artifact={ident} digest={digest}')


def payload(apk):
    H.regular(apk, D.MAX_APK)
    with zipfile.ZipFile(apk) as z:
        infos = z.infolist()
        names = [i.filename for i in infos]
        require(len(names) == len(set(names)) and all(n and not n.startswith('/') and '\\' not in n and
                '..' not in n.split('/') for n in names), 'unsafe APK member roster')
        require(sum(i.file_size for i in infos) <= 2 * D.MAX_APK, 'APK expanded size outside bound')
        result = {}
        for i in infos:
            if i.is_dir() or JAR_SIGNATURE.fullmatch(i.filename):
                continue
            h = hashlib.sha256()
            with z.open(i) as stream:
                for block in iter(lambda: stream.read(1 << 20), b''):
                    h.update(block)
            result[i.filename] = (i.file_size, i.compress_type, h.hexdigest())
        return result


def signer_identity(apk, tools, env, pin):
    report = S.checked([tools['apksigner'], 'verify', '--verbose', '--print-certs', apk], env, 'signed APK verification')
    require(re.search(r'^Verifies\s*$', report, re.M) and
            re.search(r'^Verified using v2 scheme .*: true$', report, re.M) and S.parse_certificate(report) == pin,
            'qualification signer verification mismatch')
    sha1 = re.findall(r'^Signer #1 certificate SHA-1 digest:\s*([0-9a-fA-F]{40})\s*$', report, re.M)
    require(len(sha1) == 1, 'certificate SHA-1 unavailable')
    S.checked([tools['zipalign'], '-c', '-P', '16', '4', apk], env, 'signed APK alignment')
    return sha1[0].lower()


def check_root(root, bind, tools):
    H.exact_members(root, H.EDITIONS)
    rows = {e: D.check_pair(root/e, e, bind, tools['aapt'].parent) for e in H.EDITIONS}
    require(rows['embedded']['app_sha256'] != rows['lite']['app_sha256'] and
            rows['embedded']['signing_certificate_sha256'] == rows['lite']['signing_certificate_sha256'] and
            rows['embedded']['native_sha256']['lib/arm64-v8a/libbkxgo.so'] ==
            rows['lite']['native_sha256']['lib/arm64-v8a/libbkxgo.so'], 'shared ARM64 pair mismatch')
    return rows


def verify(original, signed, bind, tools, env, pin):
    before, after = check_root(original, bind, tools), check_root(signed, bind, tools)
    fingerprints = set()
    for e in H.EDITIONS:
        expected = {**before[e], 'app_sha256': H.sha(signed/e/'app.apk'),
                    'test_apk_sha256': H.sha(signed/e/'test.apk'), 'signing_certificate_sha256': pin}
        require(after[e] == expected, 'signed pair changed non-signing identity')
        require(H.toolchain(original/e/'toolchain') == H.toolchain(signed/e/'toolchain'), 'toolchain evidence changed')
        for name in ('app.apk', 'test.apk'):
            old, new = original/e/name, signed/e/name
            require(payload(old) == payload(new), 'APK member bytes or compression changed')
            fingerprints.add(signer_identity(new, tools, env, pin))
    require(len(fingerprints) == 1, 'certificate SHA-1 mismatch between APKs')
    return next(iter(fingerprints))


def sign(original, output, bind, tools, env, secrets, pin):
    rows = check_root(original, bind, tools)
    require(all(secrets.get(k) for k in S.SECRET_NAMES), 'missing REL14 signing secrets')
    alias = secrets['BKX_KEY_ALIAS']
    require(re.fullmatch(r'[A-Za-z0-9_.-]{1,128}', alias) and len(secrets['BKX_KEYSTORE_BASE64']) <= 65536,
            'invalid signing configuration')
    require(not output.exists() and not output.is_symlink(), 'signed output exists')
    output.parent.mkdir(parents=True, exist_ok=True)
    keytool = shutil.which('keytool', path=env.get('PATH'))
    require(keytool, 'keytool unavailable')
    passwords = {**env, 'BKX_KEYSTORE_PASSWORD': secrets['BKX_KEYSTORE_PASSWORD'],
                 'BKX_KEY_PASSWORD': secrets['BKX_KEY_PASSWORD']}
    with tempfile.TemporaryDirectory(prefix='bkx-iq-sign-', dir=output.parent) as tmp:
        private = Path(tmp)
        key = private/'key.jks'
        data = base64.b64decode(secrets['BKX_KEYSTORE_BASE64'], validate=True)
        require(data, 'empty keystore')
        with os.fdopen(os.open(key, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), 'wb') as handle:
            handle.write(data)
        der = S.checked([keytool, '-exportcert', '-keystore', key, '-storetype', 'JKS',
                         '-alias', alias, '-storepass:env', 'BKX_KEYSTORE_PASSWORD'],
                        passwords, 'keystore certificate', binary=True)
        require(hashlib.sha256(der).hexdigest() == pin, 'REL14 key differs from public signer pin')
        staged = private/'pairs'
        staged.mkdir()
        for e in H.EDITIONS:
            dest = staged/e
            dest.mkdir()
            shutil.copytree(original/e/'toolchain', dest/'toolchain')
            for name in ('app.apk', 'test.apk'):
                # Alignment does not authorize any payload changes. Re-sign both
                # APKs; no old debug certificate may survive the verification.
                aligned = private/f'{e}-{name}'
                S.checked([tools['zipalign'], '-f', '-P', '16', '4', original/e/name, aligned], env, 'APK alignment')
                S.checked([tools['apksigner'], 'sign', '--ks', key, '--ks-type', 'JKS',
                           '--ks-key-alias', alias, '--ks-pass', 'env:BKX_KEYSTORE_PASSWORD',
                           '--key-pass', 'env:BKX_KEY_PASSWORD', '--v1-signing-enabled', 'false',
                           '--v2-signing-enabled', 'true', '--v3-signing-enabled', 'true',
                           '--v4-signing-enabled', 'false', '--out', dest/name, aligned], passwords, 'APK signing')
            row = {**rows[e], 'app_sha256': H.sha(dest/'app.apk'), 'test_apk_sha256': H.sha(dest/'test.apk'),
                   'signing_certificate_sha256': pin}
            H.dump(dest/'pair.json', row)
            H.dump(dest/'producer.json', {**H.load(original/e/'producer.json'), 'pair_sha256': H.sha(dest/'pair.json')})
        fingerprint = verify(original, staged, bind, tools, env, pin)
        require(hashlib.sha1(der).hexdigest() == fingerprint, 'APK certificate differs from exported key certificate')
        staged.rename(output)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=('admit','fetch','sign','verify'))
    parser.add_argument('--expected-sha', required=True)
    parser.add_argument('--kind', choices=('debug-input','signed-intermediate'))
    parser.add_argument('--input', type=Path)
    parser.add_argument('--output', type=Path)
    args = parser.parse_args()
    # Secret-bearing child processes receive only passwords, not the keystore
    # base64. All other subprocesses inherit a scrubbed environment.
    secrets = {k: os.environ.pop(k, '') for k in S.SECRET_NAMES}
    try:
        env = dict(os.environ)
        bind = admission(args.expected_sha, env)
        pin = env.get('BKX_SIGNER_SHA256', '').lower()
        require(S.SHA.fullmatch(pin), 'missing permanent signer pin')
        if args.action == 'admit':
            require(not any(secrets.values()), 'unexpected signing secrets in admission')
        elif args.action == 'fetch':
            require(args.kind and args.output and not any(secrets.values()), 'invalid fetch arguments')
            fetch(args.kind, args.output, bind)
        else:
            require(args.input and args.output, 'missing pair directory')
            tools = S.UNSIGNED.android_tools(env)
            if args.action == 'sign':
                sign(args.input, args.output, bind, tools, env, secrets, pin)
            else:
                require(not any(secrets.values()), 'verification must not receive secrets')
                fingerprint = verify(args.input, args.output, bind, tools, env, pin)
                print(f'PASS_ARM64_QUALIFICATION_SIGNER sha256={pin} sha1={fingerprint}')
    except S.Refused as exc:
        # Refused messages are fixed labels, not tool output or secret values.
        print('BKX_IQ19_REFUSED: ' + str(exc), file=sys.stderr)
        return 2
    except (OSError, ValueError, TypeError, KeyError, subprocess.SubprocessError, zipfile.BadZipFile, S.UNSIGNED.ContractError):
        print('BKX_IQ19_REFUSED: malformed input or unavailable verification environment', file=sys.stderr)
        return 2
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
