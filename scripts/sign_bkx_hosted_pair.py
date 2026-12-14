"""REL14: signed pair admission. Never expose passwords or private key bytes."""
from __future__ import annotations

import argparse
import base64
import binascii
import hashlib
import importlib.util
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

SCRIPTS = Path(__file__).resolve().parent
sys.path.insert(0, str(SCRIPTS))
from bkx_apksigner_certificate import parse_certificate

SPEC = importlib.util.spec_from_file_location('unsigned', SCRIPTS / 'produce-bkx-unsigned-candidates.py')
UNSIGNED = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(UNSIGNED)
WORKFLOW = '.github/workflows/bkx-android-signed-dual-release.yml'
SECRET_NAMES = ('BKX_KEYSTORE_BASE64', 'BKX_KEYSTORE_PASSWORD', 'BKX_KEY_PASSWORD', 'BKX_KEY_ALIAS')
SHA = re.compile(r'[0-9a-f]{64}\Z')


class Refused(ValueError):
    """Safe diagnostic, never contains subprocess stderr or secret values."""


def require(condition, message):
    if not condition:
        raise Refused(message)


def checked(command, env, label, *, binary=False):
    try:
        proc = subprocess.run([str(x) for x in command], env=env, capture_output=True,
                              text=not binary, timeout=180, check=False)
    except (OSError, subprocess.TimeoutExpired):
        raise Refused(label + ' unavailable or timed out') from None
    require(proc.returncode == 0, label + ' failed')
    return proc.stdout


def provenance(env, doc):
    require(env.get('GITHUB_EVENT_NAME') == 'workflow_dispatch' and
            env.get('GITHUB_REF') == 'refs/heads/main' and
            env.get('GITHUB_RUN_ATTEMPT') == '1', 'main dispatch attempt 1 required')
    require(UNSIGNED.provenance(env, doc) == WORKFLOW, 'wrong release workflow')
    pin = env.get('BKX_SIGNER_SHA256', '').lower()
    require(SHA.fullmatch(pin), 'missing or malformed public certificate pin')
    return pin


def apk_identity(path, tools, env):
    text = checked([tools['aapt'], 'dump', 'badging', path], env, 'APK identity')
    match = re.search(r"^package: name='([^']+)' versionCode='([0-9]+)' versionName='([^']+)'", text, re.MULTILINE)
    require(match and int(match[2]) > 0 and match[3] and
            not re.search(r'^application-debuggable\b', text, re.MULTILINE), 'invalid release package identity')
    return match[1], int(match[2]), match[3]


def payload(path, consumer):
    require(path.is_file() and not path.is_symlink() and
            0 < path.stat().st_size <= UNSIGNED.MAX_APK, 'invalid APK file')
    with zipfile.ZipFile(path) as archive:
        infos = archive.infolist()
        names = [i.filename for i in infos]
        require(len(names) == len(set(names)) and all(
            not n.startswith('/') and '\\' not in n and '..' not in n.split('/') for n in names
        ), 'unsafe or duplicate APK entries')
        files = {i.filename for i in infos if not i.is_dir()}
        require(set(consumer['required_files']) <= files and not set(consumer['forbidden_files']) & files,
                'edition packaging mismatch')
        require(not any(re.fullmatch(r'META-INF/[^/]+\.(RSA|DSA|EC|SF)', n, re.IGNORECASE) for n in files),
                'unexpected JAR signature files')
        require(sum(i.file_size for i in infos) <= 2 * UNSIGNED.MAX_APK, 'APK payload exceeds bound')
        result = {}
        for info in infos:
            if info.is_dir():
                continue
            digest = hashlib.sha256()
            with archive.open(info) as stream:
                for block in iter(lambda: stream.read(1024 * 1024), b''):
                    digest.update(block)
            result[info.filename] = (info.file_size, info.compress_type, digest.hexdigest())
        return result


def input_candidate(root, consumer, doc, env, tools, clean_env):
    directory = root / consumer['id']
    require(directory.is_dir() and not directory.is_symlink() and
            {p.name for p in directory.iterdir()} == {'manifest.json', consumer['apk']}, 'unexpected candidate members')
    manifest_path = directory / 'manifest.json'
    require(manifest_path.is_file() and not manifest_path.is_symlink() and
            manifest_path.stat().st_size <= 65536, 'invalid candidate manifest')
    manifest = json.loads(manifest_path.read_text(encoding='utf-8'))
    apk = directory / consumer['apk']
    expected = {'schema_version': 1, 'kind': 'devtool.unsigned-android-apk', 'repository': doc['repository'],
                'head_sha': env['GITHUB_SHA'], 'run_id': int(env['GITHUB_RUN_ID']), 'run_attempt': 1,
                'ref': 'refs/heads/main', 'workflow_path': WORKFLOW, 'artifact_name': consumer['artifact'],
                'apk_file': consumer['apk'], 'application_id': doc['application_id'], 'variant': consumer['variant'],
                'format': 'apk', 'debuggable': False, 'signing_state': 'unsigned',
                'qualified_release': False, 'source_attested': False}
    require(isinstance(manifest, dict) and all(type(manifest.get(k)) is type(v) and manifest[k] == v
                                               for k, v in expected.items()), 'candidate provenance mismatch')
    members = payload(apk, consumer)
    require(manifest.get('apk_sha256') == UNSIGNED.sha256_file(apk) and
            manifest.get('apk_size_bytes') == apk.stat().st_size, 'candidate bytes mismatch')
    with apk.open('rb') as stream:
        stream.seek(max(0, apk.stat().st_size - 4 * 1024 * 1024))
        require(b'APK Sig Block 42' not in stream.read(), 'candidate already contains a signing block')
    signature = subprocess.run([str(tools['apksigner']), 'verify', str(apk)], env=clean_env,
                               capture_output=True, timeout=120, check=False)
    require(signature.returncode != 0, 'candidate already signed')
    checked([tools['zipalign'], '-c', '-P', '16', '4', apk], clean_env, 'unsigned alignment')
    identity = apk_identity(apk, tools, clean_env)
    require(identity == (doc['application_id'], manifest.get('version_code'), manifest.get('version_name')),
            'candidate version mismatch')
    prefix = 'BKX_' + consumer['id'].split('-')[1].upper() + '_ARTIFACT_'
    artifact_id = env.get(prefix + 'ID', '')
    artifact_digest = env.get(prefix + 'DIGEST', '').lower().removeprefix('sha256:')
    require(artifact_id.isdecimal() and int(artifact_id) > 0 and SHA.fullmatch(artifact_digest),
            'missing immutable unsigned artifact reference')
    return apk, manifest, members, identity, int(artifact_id), artifact_digest


def sign_pair(root, output, env):
    doc = UNSIGNED.contracts()
    pin = provenance(env, doc)
    require(all(env.get(k) for k in SECRET_NAMES), 'missing signing secrets')
    require(re.fullmatch(r'[A-Za-z0-9_.-]{1,128}', env['BKX_KEY_ALIAS']), 'invalid key alias')
    require(len(env['BKX_KEYSTORE_BASE64']) <= 65536, 'keystore exceeds secret bound')
    clean_env = {k: v for k, v in env.items() if k not in SECRET_NAMES}
    tools = UNSIGNED.android_tools(clean_env)
    require(root.is_dir() and not root.is_symlink() and
            {p.name for p in root.iterdir()} == {c['id'] for c in doc['consumers']}, 'invalid candidate root')
    candidates = [input_candidate(root, c, doc, env, tools, clean_env) for c in doc['consumers']]
    require(candidates[0][3] == candidates[1][3] and candidates[0][4] != candidates[1][4],
            'pair version or artifact identity mismatch')
    require(not output.exists() and not output.is_symlink(), 'output already exists')
    output.parent.mkdir(parents=True, exist_ok=True)
    keytool = shutil.which('keytool', path=clean_env.get('PATH'))
    require(keytool, 'JDK keytool missing')
    passwords = {**clean_env, 'BKX_KEYSTORE_PASSWORD': env['BKX_KEYSTORE_PASSWORD'],
                 'BKX_KEY_PASSWORD': env['BKX_KEY_PASSWORD']}
    with tempfile.TemporaryDirectory(prefix='bkx-private-signing-', dir=output.parent) as temp:
        private = Path(temp)
        key = private / 'key.jks'
        try:
            data = base64.b64decode(env['BKX_KEYSTORE_BASE64'], validate=True)
        except (ValueError, binascii.Error):
            raise Refused('invalid base64 keystore') from None
        require(data, 'empty keystore')
        with os.fdopen(os.open(key, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), 'wb') as handle:
            handle.write(data)
        certificate = checked([keytool, '-exportcert', '-keystore', key, '-storetype', 'JKS',
                               '-alias', env['BKX_KEY_ALIAS'], '-storepass:env', 'BKX_KEYSTORE_PASSWORD'],
                              passwords, 'keystore certificate', binary=True)
        require(hashlib.sha256(certificate).hexdigest() == pin, 'keystore certificate does not match pinned signer')
        staged = private / 'pair'
        staged.mkdir()
        records = []
        for consumer, candidate in zip(doc['consumers'], candidates):
            apk, manifest, members, identity, artifact_id, artifact_digest = candidate
            signed = staged / (consumer['id'] + '-release.apk')
            checked([tools['apksigner'], 'sign', '--ks', key, '--ks-type', 'JKS',
                     '--ks-key-alias', env['BKX_KEY_ALIAS'], '--ks-pass', 'env:BKX_KEYSTORE_PASSWORD',
                     '--key-pass', 'env:BKX_KEY_PASSWORD', '--v1-signing-enabled', 'false',
                     '--v2-signing-enabled', 'true', '--v3-signing-enabled', 'true',
                     '--v4-signing-enabled', 'false', '--out', signed, apk], passwords, 'APK signing')
            verified = checked([tools['apksigner'], 'verify', '--verbose', '--print-certs', signed],
                               clean_env, 'APK signature verification')
            require(re.search(r'^Verifies\s*$', verified, re.MULTILINE) and
                    re.search(r'^Verified using v2 scheme .*: true$', verified, re.MULTILINE) and
                    parse_certificate(verified) == pin, 'APK signature or signer mismatch')
            checked([tools['zipalign'], '-c', '-P', '16', '4', signed], clean_env, 'signed alignment')
            require(apk_identity(signed, tools, clean_env) == identity and payload(signed, consumer) == members,
                    'signing changed package identity or APK payload')
            records.append({'edition': consumer['id'], 'variant': consumer['variant'], 'apk_file': signed.name,
                            'apk_sha256': UNSIGNED.sha256_file(signed), 'apk_size_bytes': signed.stat().st_size,
                            'unsigned_sha256': manifest['apk_sha256'], 'unsigned_artifact_id': artifact_id,
                            'unsigned_artifact_digest': artifact_digest, 'signer_sha256': pin})
        result = {'schema_version': 1, 'kind': 'bkx.hosted-signed-pair', 'repository': doc['repository'],
                  'head_sha': env['GITHUB_SHA'], 'run_id': int(env['GITHUB_RUN_ID']), 'run_attempt': 1,
                  'ref': env['GITHUB_REF'], 'workflow_path': WORKFLOW, 'application_id': candidates[0][3][0],
                  'version_code': candidates[0][3][1], 'version_name': candidates[0][3][2], 'apks': records,
                  'signer_sha256': pin, 'signing_state': 'github-hosted', 'qualified_release': False,
                  'device_qualified': False, 'source_attested': False}
        (staged / 'manifest.json').write_text(json.dumps(result, indent=2, sort_keys=True) + '\n', encoding='utf-8')
        require({p.name for p in staged.iterdir()} == {'manifest.json', 'bkx-embedded-release.apk', 'bkx-lite-release.apk'},
                'unexpected signed artifact contents')
        staged.rename(output)
    print('PASS_BKX_HOSTED_SIGNED_PAIR source=' + env['GITHUB_SHA'] + ' run=' + env['GITHUB_RUN_ID'])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--input', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    try:
        sign_pair(args.input, args.output, os.environ)
    except Refused as exc:
        print('BKX_REL14_REFUSED: ' + str(exc), file=sys.stderr)
        return 2
    except (OSError, ValueError, TypeError, KeyError, subprocess.SubprocessError, zipfile.BadZipFile, UNSIGNED.ContractError):
        # Never propagate exception text: tool output or malformed input may contain secrets.
        print('BKX_REL14_REFUSED: malformed candidate or signing environment', file=sys.stderr)
        return 2
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
