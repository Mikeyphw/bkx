"""Read-only STG16 evidence collection; owner performs the physical scenarios.

Never installs, formats, mounts, requests root, grants permission or runs a job.
A complete observation roster is review input, not device/release acceptance.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import subprocess
import sys
from datetime import UTC, datetime
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
PACKAGE = 'com.mikeyphw.bkx.android'
MAX_EVIDENCE = 32 * 1024 * 1024
ROSTER = ROOT / 'config/storage-device-cases.json'
HEX64 = re.compile(r'[0-9a-f]{64}')
HEX40 = re.compile(r'[0-9a-f]{40}')
SERIAL = re.compile(r'[A-Za-z0-9][A-Za-z0-9._:-]{0,127}')
APK_PATH = re.compile(r'/data/app/[A-Za-z0-9._/+=~-]+/base\.apk')
RESULTS = ('OBSERVED_PASS', 'OBSERVED_FAIL', 'BLOCKED')


class Refusal(ValueError):
    pass


def require(ok, message):
    if not ok:
        raise Refusal(message)


def sha(raw):
    return hashlib.sha256(raw).hexdigest()


def unique_pairs(pairs):
    out = {}
    for k, v in pairs:
        require(k not in out, 'Duplicate JSON field')
        out[k] = v
    return out


def checked_path(path):
    # Refuse symbolic links in every existing path component. No user-directed
    # writes to an alias of a checkout, APK, or earlier evidence record.
    path = Path(os.path.abspath(path))
    require(not any(p.is_symlink() for p in (path, *path.parents)), 'Symlink path refused')
    return path


def read_bytes(path, limit=MAX_EVIDENCE):
    path = checked_path(path)
    require(path.is_file(), 'Missing regular evidence file')
    with path.open('rb') as f:
        data = f.read(limit + 1)
    require(0 < len(data) <= limit, 'Empty or oversized evidence file')
    return data


def load(path):
    return json.loads(read_bytes(path, 1024 * 1024), object_pairs_hook=unique_pairs)


def save(path, data):
    path = checked_path(path)
    with path.open('xb') as out:
        out.write(data)
        out.flush()
        os.fsync(out.fileno())


def encode(value):
    return (json.dumps(value, sort_keys=True, indent=2, allow_nan=False) + '\n').encode()


def file_digest(path):
    path = checked_path(path)
    require(path.is_file(), 'APK file missing')
    h = hashlib.sha256()
    with path.open('rb') as f:
        for block in iter(lambda: f.read(1024 * 1024), b''):
            h.update(block)
    return h.hexdigest()


def command(argv):
    p = subprocess.run(argv, check=False, capture_output=True, timeout=60)
    require(p.returncode == 0 and len(p.stdout) <= 1024 * 1024, 'Read-only command failed: ' + argv[0])
    return p.stdout.decode('utf-8', 'strict').strip()


def source_binding(commit, tree, run=command):
    require(bool(HEX40.fullmatch(commit) and HEX40.fullmatch(tree)), 'Full Git identities required')
    def git(*args):
        return run(['git', '-C', str(ROOT), *args])
    require(git('rev-parse', 'HEAD') == commit and git('rev-parse', 'HEAD^{tree}') == tree,
            'Source checkout differs')
    require(not git('status', '--porcelain', '--untracked-files=all'), 'Source checkout is dirty')
    return {'commit': commit, 'tree': tree, 'roster_sha256': sha(read_bytes(ROSTER))}


def device_snapshot(serial, expected, run=command):
    require(bool(SERIAL.fullmatch(serial)), 'Explicit valid ADB serial required')
    require(bool(HEX64.fullmatch(expected)), 'Exact APK SHA-256 required')
    def adb(*args):
        return run(['adb', '-s', serial, *args])
    require(adb('get-state') == 'device', 'Device not online')
    sdk = adb('shell', 'getprop', 'ro.build.version.sdk')
    require(sdk.isascii() and sdk.isdigit() and 24 <= int(sdk) <= 999, 'Unsupported Android SDK')
    paths = adb('shell', 'pm', 'path', PACKAGE).splitlines()
    require(len(paths) == 1 and paths[0].startswith('package:'), 'Exactly one installed base APK required')
    apk = paths[0].removeprefix('package:')
    require(APK_PATH.fullmatch(apk) and '..' not in apk.split('/'), 'Unexpected installed APK path')
    digest = adb('shell', 'sha256sum', apk).split()
    require(len(digest) == 2 and digest[0] == expected and digest[1] == apk, 'Installed APK digest differs')
    # Volume roster is advisory. Hash only; no raw labels, UUIDs, paths or serial.
    try:
        volumes = adb('shell', 'sm', 'list-volumes', 'public')
        volume_sha = sha(volumes.encode())
    except (Refusal, OSError, subprocess.SubprocessError, UnicodeError):
        volume_sha = None
    return {'serial_sha256': sha(serial.encode()), 'apk_sha256': expected,
            'sdk': int(sdk), 'public_volume_observation_sha256': volume_sha,
            'observed_at': datetime.now(UTC).isoformat()}


def roster():
    value = load(ROSTER)
    require(value['schema'] == 'bkx.storage-device-cases.v1' and value['editions'] == ['embedded', 'lite'], 'Invalid roster')
    return value


def evidence_root(path):
    path = checked_path(path)
    require(path != ROOT and ROOT not in path.parents, 'Evidence must be outside source checkout')
    return path


def case_path(root, edition, case):
    r = roster()
    require(edition in r['editions'] and case in r['cases'], 'Unknown edition or case')
    return checked_path(evidence_root(root) / edition / case)


def begin(root, edition, case, binding, snapshot):
    path = case_path(root, edition, case)
    valid_snapshot(snapshot, snapshot['apk_sha256'])
    path.mkdir(mode=0o700, parents=True, exist_ok=False)
    save(path / 'before.json', encode({'schema': 'bkx.storage-case-start.v1', 'edition': edition,
                                      'case': case, 'source': binding, 'device': snapshot}))
    return path


def valid_snapshot(s, expected):
    require(isinstance(s, dict) and set(s) == {'serial_sha256', 'apk_sha256', 'sdk', 'public_volume_observation_sha256', 'observed_at'}, 'Invalid device observation')
    require(bool(HEX64.fullmatch(expected) and HEX64.fullmatch(s['serial_sha256'])) and s['apk_sha256'] == expected and
            type(s['sdk']) is int and 24 <= s['sdk'] <= 999, 'Device/APK identity differs')
    require(s['public_volume_observation_sha256'] is None or HEX64.fullmatch(s['public_volume_observation_sha256']), 'Invalid volume observation')
    timestamp = datetime.fromisoformat(s['observed_at'])
    require(timestamp.tzinfo is not None, 'Observation timestamp missing offset')
    return timestamp


def validate_start(path, edition, case, binding, expected):
    s = load(path / 'before.json')
    require(set(s) == {'schema', 'edition', 'case', 'source', 'device'} and
            s['schema'] == 'bkx.storage-case-start.v1' and s['edition'] == edition and
            s['case'] == case and s['source'] == binding, 'Start identity differs')
    valid_snapshot(s['device'], expected)
    return s


def compare_devices(before, after, expected):
    first = valid_snapshot(before, expected)
    last = valid_snapshot(after, expected)
    require(before['serial_sha256'] == after['serial_sha256'] and before['sdk'] == after['sdk'] and
            last >= first, 'Device changed or observations out of order')


def finish(root, edition, case, binding, snapshot, result, evidence):
    path = case_path(root, edition, case)
    require(result in RESULTS, 'Invalid observation result')
    start = validate_start(path, edition, case, binding, snapshot['apk_sha256'])
    compare_devices(start['device'], snapshot, snapshot['apk_sha256'])
    raw = read_bytes(evidence)
    # Exclusive publication. Partial records are NOT silently replaced.
    require(not (path / 'observation.bin').exists() and not (path / 'after.json').exists(), 'Case already recorded or interrupted')
    save(path / 'observation.bin', raw)
    save(path / 'after.json', encode({'schema': 'bkx.storage-case-end.v1', 'edition': edition, 'case': case,
                                    'source': binding, 'device': snapshot, 'result': result,
                                    'before_sha256': sha(read_bytes(path / 'before.json')),
                                    'observation_sha256': sha(raw), 'observation_size': len(raw)}))


def review(root, binding, apks):
    root = evidence_root(root)
    r = roster()
    require(set(apks) == set(r['editions']) and all(HEX64.fullmatch(v) for v in apks.values()) and
            len(set(apks.values())) == 2, 'Two distinct exact APK digests required')
    rows = []
    seen_evidence = set()
    if root.exists():
        require(root.is_dir() and all(p.name in r['editions'] and p.is_dir() and not p.is_symlink() for p in root.iterdir()), 'Unexpected evidence root entry')
    for edition in r['editions']:
        edition_dir = checked_path(root / edition)
        if edition_dir.exists():
            require(edition_dir.is_dir() and all(p.name in r['cases'] and p.is_dir() and not p.is_symlink() for p in edition_dir.iterdir()), 'Unexpected edition evidence entry')
        for case in r['cases']:
            path = case_path(root, edition, case)
            status = 'PENDING'
            if path.exists():
                try:
                    require(path.is_dir() and all(p.name in {'before.json', 'after.json', 'observation.bin'} and p.is_file() and not p.is_symlink() for p in path.iterdir()), 'Unexpected case evidence entry')
                    start = validate_start(path, edition, case, binding, apks[edition])
                    if (path / 'after.json').exists():
                        end = load(path / 'after.json')
                        require(set(end) == {'schema','edition','case','source','device','result','before_sha256','observation_sha256','observation_size'} and
                                end['schema'] == 'bkx.storage-case-end.v1' and end['edition'] == edition and end['case'] == case and
                                end['source'] == binding and end['result'] in RESULTS and end['before_sha256'] == sha(read_bytes(path / 'before.json')), 'End identity differs')
                        compare_devices(start['device'], end['device'], apks[edition])
                        raw = read_bytes(path / 'observation.bin')
                        require(sha(raw) == end['observation_sha256'] and len(raw) == end['observation_size'], 'Observation bytes differ')
                        require(end['observation_sha256'] not in seen_evidence, 'Reused observation bytes')
                        seen_evidence.add(end['observation_sha256'])
                        status = end['result']
                    elif (path / 'observation.bin').exists():
                        status = 'INTERRUPTED'
                except (ValueError, KeyError, TypeError, OSError):
                    status = 'INVALID'
            rows.append({'edition': edition, 'case': case, 'status': status})
    complete = all(row['status'] == 'OBSERVED_PASS' for row in rows)
    return {'schema': 'bkx.storage-device-review.v1', 'source': binding, 'cases': rows,
            'state': 'OBSERVATIONS_COMPLETE_REVIEW_REQUIRED' if complete else 'PENDING_OR_FAILED',
            'device_qualified': False, 'release_qualified': False,
            'hosted_qualification': 'SEPARATE', 'ci24_qualification': 'SEPARATE'}


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__)
    sub = p.add_subparsers(dest='action', required=True)
    sub.add_parser('list')
    for action in ('begin', 'finish', 'review'):
        q = sub.add_parser(action)
        q.add_argument('--evidence-root', type=Path, required=True)
        q.add_argument('--source', required=True)
        q.add_argument('--tree', required=True)
        if action == 'review':
            q.add_argument('--embedded-apk-sha256', required=True)
            q.add_argument('--lite-apk-sha256', required=True)
        else:
            q.add_argument('--edition', required=True)
            q.add_argument('--case', required=True)
            q.add_argument('--serial', required=True)
            q.add_argument('--apk', type=Path, required=True)
            q.add_argument('--apk-sha256', required=True)
            if action == 'finish':
                q.add_argument('--result', choices=RESULTS, required=True)
                q.add_argument('--observation', type=Path, required=True)
    a = p.parse_args(argv)
    try:
        if a.action == 'list':
            print(encode(roster()).decode(), end='')
            return 0
        binding = source_binding(a.source, a.tree)
        if a.action == 'review':
            result = review(a.evidence_root, binding, {'embedded': a.embedded_apk_sha256, 'lite': a.lite_apk_sha256})
            print(encode(result).decode(), end='')
            return 0 if result['state'] == 'OBSERVATIONS_COMPLETE_REVIEW_REQUIRED' else 3
        case_path(a.evidence_root, a.edition, a.case)
        require(file_digest(a.apk) == a.apk_sha256, 'Local APK digest differs')
        snapshot = device_snapshot(a.serial, a.apk_sha256)
        if a.action == 'begin':
            begin(a.evidence_root, a.edition, a.case, binding, snapshot)
        else:
            finish(a.evidence_root, a.edition, a.case, binding, snapshot, a.result, a.observation)
        print(encode({'case': a.case, 'edition': a.edition, 'state': 'RECORDED_REVIEW_REQUIRED', 'device_qualified': False}).decode(), end='')
        return 0
    except (ValueError, KeyError, TypeError, OSError, subprocess.SubprocessError) as exc:
        # Do not print command outputs or raw device paths/identifiers.
        print('STG16_REFUSED: ' + (str(exc) if isinstance(exc, Refusal) else type(exc).__name__), file=sys.stderr)
        return 2


if __name__ == '__main__':
    raise SystemExit(main())
