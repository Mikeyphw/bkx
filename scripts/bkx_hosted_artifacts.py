"""Fetch immutable GitHub artifacts and verify the hosted pair without LIFE or secrets."""
from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import stat
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import sign_bkx_hosted_pair as signing

REPO = 'Mikeyphw/bkx'
PAIR = 'bkx-android-signed-release-pair'
WORKFLOW = signing.WORKFLOW
MAX_ARCHIVE = 2 * signing.UNSIGNED.MAX_APK + 1024 * 1024
SHA40 = re.compile(r'[0-9a-f]{40}\Z')
SHA64 = signing.SHA
require = signing.require


def api(endpoint):
    proc = subprocess.run(['gh', 'api', endpoint], capture_output=True, timeout=60, check=False)
    require(proc.returncode == 0, 'GitHub metadata request failed')
    return json.loads(proc.stdout)


def metadata(artifact_id, name, run_id, head, digest):
    row = api(f'repos/{REPO}/actions/artifacts/{artifact_id}')
    require(row.get('id') == artifact_id and row.get('name') == name and row.get('expired') is False,
            'wrong or expired artifact')
    run = row.get('workflow_run') or {}
    require(run.get('id') == run_id and run.get('head_sha') == head, 'artifact run/source mismatch')
    require(row.get('digest') == 'sha256:' + digest, 'artifact digest metadata mismatch')
    size = row.get('size_in_bytes')
    require(type(size) is int and 0 < size <= MAX_ARCHIVE, 'artifact archive size outside bound')
    return size


def extract(archive_path, destination, names):
    with zipfile.ZipFile(archive_path) as archive:
        infos = archive.infolist()
        require({i.filename for i in infos} == names and len(infos) == len(names), 'artifact has unexpected members')
        require(sum(i.file_size for i in infos) <= MAX_ARCHIVE, 'artifact uncompressed size outside bound')
        destination.mkdir()
        for info in infos:
            mode = info.external_attr >> 16
            require(not info.is_dir() and not stat.S_ISLNK(mode) and
                    0 < info.file_size <= (65536 if info.filename == 'manifest.json' else signing.UNSIGNED.MAX_APK),
                    'invalid artifact entry')
            with archive.open(info) as inp, (destination / info.filename).open('xb') as out:
                shutil.copyfileobj(inp, out, 1024 * 1024)


def fetch(artifact_id, name, run_id, head, digest, destination, names):
    require(type(artifact_id) is int and artifact_id > 0 and type(run_id) is int and run_id > 0 and
            SHA40.fullmatch(head) and SHA64.fullmatch(digest), 'invalid artifact binding')
    require(not destination.exists() and not destination.is_symlink(), 'destination already exists')
    size = metadata(artifact_id, name, run_id, head, digest)
    destination.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='bkx-artifact-', dir=destination.parent) as temp:
        scratch = Path(temp)
        archive = scratch / 'artifact.zip'
        # gh uses the authenticated GitHub API, follows the signed download URL,
        # and never sends its authorization header to a different host.
        with archive.open('xb') as out:
            proc = subprocess.run(['gh', 'api', f'repos/{REPO}/actions/artifacts/{artifact_id}/zip'],
                                  stdout=out, stderr=subprocess.PIPE, timeout=300, check=False)
        require(proc.returncode == 0 and archive.stat().st_size == size and
                signing.UNSIGNED.sha256_file(archive) == digest, 'artifact archive download or digest mismatch')
        unpacked = scratch / 'files'
        extract(archive, unpacked, names)
        unpacked.rename(destination)


def pair_manifest(root, run_id, head, pin):
    require(root.is_dir() and not root.is_symlink() and {p.name for p in root.iterdir()} ==
            {'manifest.json', 'bkx-embedded-release.apk', 'bkx-lite-release.apk'}, 'unexpected signed pair members')
    manifest_path = root / 'manifest.json'
    require(manifest_path.is_file() and not manifest_path.is_symlink() and manifest_path.stat().st_size <= 65536,
            'invalid signed pair manifest')
    m = json.loads(manifest_path.read_text(encoding='utf-8'))
    expected = {'schema_version': 1, 'kind': 'bkx.hosted-signed-pair', 'repository': REPO,
                'head_sha': head, 'run_id': run_id, 'run_attempt': 1, 'ref': 'refs/heads/main',
                'workflow_path': WORKFLOW, 'application_id': 'com.mikeyphw.bkx.android',
                'signer_sha256': pin, 'signing_state': 'github-hosted', 'qualified_release': False,
                'device_qualified': False, 'source_attested': False}
    require(isinstance(m, dict) and all(type(m.get(k)) is type(v) and m[k] == v for k, v in expected.items()),
            'signed pair manifest identity mismatch')
    require(type(m.get('version_code')) is int and m['version_code'] > 0 and
            isinstance(m.get('version_name'), str) and m['version_name'], 'invalid signed pair version')
    doc = signing.UNSIGNED.contracts()
    rows = m.get('apks')
    require(isinstance(rows, list) and len(rows) == 2, 'signed pair must contain exactly two records')
    for consumer, row in zip(doc['consumers'], rows):
        name = consumer['id'] + '-release.apk'
        apk = root / name
        require(isinstance(row, dict) and row.get('edition') == consumer['id'] and
                row.get('variant') == consumer['variant'] and row.get('apk_file') == name and
                row.get('signer_sha256') == pin and apk.is_file() and not apk.is_symlink() and
                0 < apk.stat().st_size <= signing.UNSIGNED.MAX_APK and
                row.get('apk_size_bytes') == apk.stat().st_size and
                row.get('apk_sha256') == signing.UNSIGNED.sha256_file(apk), 'signed APK record mismatch')
        require(type(row.get('unsigned_artifact_id')) is int and row['unsigned_artifact_id'] > 0 and
                isinstance(row.get('unsigned_artifact_digest'), str) and SHA64.fullmatch(row['unsigned_artifact_digest']) and
                isinstance(row.get('unsigned_sha256'), str) and SHA64.fullmatch(row['unsigned_sha256']),
                'invalid unsigned artifact binding')
    require(rows[0]['apk_sha256'] != rows[1]['apk_sha256'] and
            rows[0]['unsigned_artifact_id'] != rows[1]['unsigned_artifact_id'], 'duplicate pair identity')
    return m


def verify_pair(root, unsigned_root, env):
    doc = signing.UNSIGNED.contracts()
    pin = signing.provenance(env, doc)
    run_id, head = int(env['GITHUB_RUN_ID']), env['GITHUB_SHA']
    m = pair_manifest(root, run_id, head, pin)
    clean_env = {k: v for k, v in env.items() if k not in signing.SECRET_NAMES}
    tools = signing.UNSIGNED.android_tools(clean_env)
    for consumer, row in zip(doc['consumers'], m['apks']):
        _, manifest, members, identity, artifact_id, artifact_digest = signing.input_candidate(
            unsigned_root, consumer, doc, env, tools, clean_env)
        require(row['unsigned_artifact_id'] == artifact_id and row['unsigned_artifact_digest'] == artifact_digest and
                row['unsigned_sha256'] == manifest['apk_sha256'] and
                identity == (m['application_id'], m['version_code'], m['version_name']), 'unsigned input binding mismatch')
        apk = root / row['apk_file']
        result = signing.checked([tools['apksigner'], 'verify', '--verbose', '--print-certs', apk], clean_env,
                                 'independent APK verification')
        require(re.search(r'^Verifies\s*$', result, re.MULTILINE) and
                re.search(r'^Verified using v2 scheme .*: true$', result, re.MULTILINE) and
                signing.parse_certificate(result) == pin, 'independent signer verification failed')
        signing.checked([tools['zipalign'], '-c', '-P', '16', '4', apk], clean_env, 'independent alignment')
        require(signing.apk_identity(apk, tools, clean_env) == identity and signing.payload(apk, consumer) == members,
                'independent APK payload verification failed')
    print('PASS_BKX_INDEPENDENT_SIGNED_PAIR source=' + head + ' run=' + str(run_id))


def recover(run_id, head, pin, output):
    require(type(run_id) is int and run_id > 0 and SHA40.fullmatch(head) and SHA64.fullmatch(pin),
            'invalid recovery identity')
    run = api(f'repos/{REPO}/actions/runs/{run_id}')
    require(run.get('id') == run_id and run.get('head_sha') == head and run.get('head_branch') == 'main' and
            run.get('path') == WORKFLOW and run.get('event') == 'workflow_dispatch' and
            run.get('run_attempt') == 1 and run.get('status') == 'completed' and run.get('conclusion') == 'success',
            'exact successful hosted release run required')
    records = api(f'repos/{REPO}/actions/runs/{run_id}/artifacts?per_page=100')
    artifacts = records.get('artifacts', [])
    require(records.get('total_count') == len(artifacts), 'incomplete artifact inventory')
    pairs = [a for a in artifacts if a.get('name') == PAIR]
    require(len(pairs) == 1 and pairs[0].get('expired') is False, 'exact signed pair unavailable')
    row = pairs[0]
    digest = row.get('digest', '').removeprefix('sha256:')
    require(SHA64.fullmatch(digest), 'missing signed archive digest')
    require(not output.exists() and not output.is_symlink(), 'destination already exists')
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='bkx-recover-', dir=output.parent) as temp:
        stage = Path(temp) / 'pair'
        fetch(row['id'], PAIR, run_id, head, digest, stage,
              {'manifest.json', 'bkx-embedded-release.apk', 'bkx-lite-release.apk'})
        m = pair_manifest(stage, run_id, head, pin)
        for item in m['apks']:
            match = [a for a in artifacts if a.get('id') == item['unsigned_artifact_id']]
            require(len(match) == 1 and match[0].get('name') == 'bkx-android-' + item['edition'].split('-')[1] + '-unsigned-release' and
                    match[0].get('digest') == 'sha256:' + item['unsigned_artifact_digest'], 'unsigned artifact metadata mismatch')
        (stage / 'recovery.json').write_text(json.dumps({'schema_version': 1, 'run_id': run_id, 'head_sha': head,
                'artifact_id': row['id'], 'archive_sha256': digest, 'signer_sha256': pin,
                'hosted_workflow_success': True, 'local_apk_digest_verified': True, 'local_signature_verified': False,
                'qualified_release': False}, indent=2, sort_keys=True) + '\n', encoding='utf-8')
        stage.rename(output)
    print('PASS_BKX_HOSTED_PAIR_RECOVERY run=' + str(run_id))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest='command', required=True)
    get = sub.add_parser('fetch')
    get.add_argument('--id', type=int, required=True)
    get.add_argument('--name', required=True)
    get.add_argument('--digest', required=True)
    get.add_argument('--output', type=Path, required=True)
    verify = sub.add_parser('verify')
    verify.add_argument('--input', type=Path, required=True)
    verify.add_argument('--unsigned', type=Path, required=True)
    restore = sub.add_parser('recover')
    restore.add_argument('--run-id', type=int, required=True)
    restore.add_argument('--expected-sha', required=True)
    restore.add_argument('--signer-sha256', required=True)
    restore.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    try:
        if args.command == 'fetch':
            consumers = signing.UNSIGNED.contracts()['consumers']
            allowed = {c['artifact']: {'manifest.json', c['apk']} for c in consumers}
            allowed[PAIR] = {'manifest.json', 'bkx-embedded-release.apk', 'bkx-lite-release.apk'}
            require(args.name in allowed, 'unknown artifact')
            fetch(args.id, args.name, int(os.environ['GITHUB_RUN_ID']), os.environ['GITHUB_SHA'],
                  args.digest.lower().removeprefix('sha256:'), args.output, allowed[args.name])
        elif args.command == 'verify':
            verify_pair(args.input, args.unsigned, os.environ)
        else:
            recover(args.run_id, args.expected_sha, args.signer_sha256.lower(), args.output)
    except signing.Refused as exc:
        print('BKX_REL14_REFUSED: ' + str(exc), file=sys.stderr)
        return 2
    except (OSError, ValueError, TypeError, KeyError, subprocess.SubprocessError, zipfile.BadZipFile, signing.UNSIGNED.ContractError):
        print('BKX_REL14_REFUSED: malformed artifact or unavailable verification environment', file=sys.stderr)
        return 2
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
