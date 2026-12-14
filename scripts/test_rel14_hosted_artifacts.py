"""Offline artifact integrity and recovery controls; no remote writes."""
import hashlib
import json
import stat
import subprocess
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest.mock import patch

from scripts import bkx_hosted_artifacts as artifacts

HEAD = 'a' * 40
PIN = 'b' * 64


class ArtifactTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.source = self.root / 'archive.zip'
        self.output = self.root / 'output'
        self.names = {'manifest.json', 'bkx-lite-release-unsigned.apk'}
        with zipfile.ZipFile(self.source, 'w') as z:
            for name in self.names:
                z.writestr(name, name.encode())
        self.digest = hashlib.sha256(self.source.read_bytes()).hexdigest()
        self.row = {'id': 12, 'name': 'bkx-android-lite-unsigned-release', 'expired': False,
                    'workflow_run': {'id': 42, 'head_sha': HEAD}, 'digest': 'sha256:' + self.digest,
                    'size_in_bytes': self.source.stat().st_size}

    def command(self, args, **kwargs):
        kwargs['stdout'].write(self.source.read_bytes())
        return subprocess.CompletedProcess(args, 0, None, b'')

    def fetch(self):
        with patch.object(artifacts, 'api', return_value=self.row), patch.object(artifacts.subprocess, 'run', side_effect=self.command):
            artifacts.fetch(12, self.row['name'], 42, HEAD, self.digest, self.output, self.names)

    def test_fetch_and_extract_exact_digest(self):
        self.fetch()
        self.assertEqual({p.name for p in self.output.iterdir()}, self.names)
        self.assertFalse(list(self.root.glob('bkx-artifact-*')))

    def test_stale_run(self):
        self.row['workflow_run']['id'] = 43
        with self.assertRaisesRegex(artifacts.signing.Refused, 'run/source'):
            self.fetch()
        self.assertFalse(self.output.exists())

    def test_expired_artifact(self):
        self.row['expired'] = True
        with self.assertRaisesRegex(artifacts.signing.Refused, 'expired'):
            self.fetch()

    def test_wrong_archive_digest(self):
        self.row['digest'] = 'sha256:' + 'c' * 64
        with self.assertRaisesRegex(artifacts.signing.Refused, 'metadata mismatch'):
            self.fetch()

    def test_corrupted_download(self):
        raw = bytearray(self.source.read_bytes())
        raw[10] ^= 1
        self.source.write_bytes(raw)
        with self.assertRaisesRegex(artifacts.signing.Refused, 'download or digest'):
            self.fetch()
        self.assertFalse(self.output.exists())

    def test_archive_unexpected_path(self):
        with zipfile.ZipFile(self.source, 'a') as z:
            z.writestr('../escape', 'bad')
        with self.assertRaisesRegex(artifacts.signing.Refused, 'unexpected members'):
            artifacts.extract(self.source, self.output, self.names)
        self.assertFalse(self.output.exists())

    def test_archive_symlink_refused(self):
        with zipfile.ZipFile(self.source, 'w') as z:
            z.writestr('manifest.json', '{}')
            link = zipfile.ZipInfo('bkx-lite-release-unsigned.apk')
            link.create_system = 3
            link.external_attr = (stat.S_IFLNK | 0o777) << 16
            z.writestr(link, 'manifest.json')
        with self.assertRaisesRegex(artifacts.signing.Refused, 'invalid artifact entry'):
            artifacts.extract(self.source, self.output, self.names)


class RecoveryTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.output = Path(temp.name) / 'signed'
        self.run = {'id': 42, 'head_sha': HEAD, 'head_branch': 'main', 'path': artifacts.WORKFLOW,
                    'event': 'workflow_dispatch', 'run_attempt': 1, 'status': 'completed', 'conclusion': 'success'}
        self.rows = [{'id': 12, 'name': artifacts.PAIR, 'digest': 'sha256:' + 'c' * 64, 'expired': False}]
        for n, edition in enumerate(('embedded', 'lite'), start=13):
            self.rows.append({'id': n, 'name': f'bkx-android-{edition}-unsigned-release',
                              'digest': 'sha256:' + 'd' * 64, 'expired': False})

    def api(self, endpoint):
        return {'artifacts': self.rows, 'total_count': len(self.rows)} if 'artifacts?' in endpoint else self.run

    def fetch(self, artifact_id, name, run_id, head, digest, destination, names):
        destination.mkdir()
        rows = []
        for n, edition in enumerate(('embedded', 'lite'), start=13):
            apk = destination / f'bkx-{edition}-release.apk'
            apk.write_bytes(edition.encode())
            rows.append({'edition': f'bkx-{edition}', 'variant': f'{edition}Release', 'apk_file': apk.name,
                         'apk_size_bytes': apk.stat().st_size, 'apk_sha256': hashlib.sha256(apk.read_bytes()).hexdigest(),
                         'unsigned_artifact_id': n, 'unsigned_artifact_digest': 'd' * 64,
                         'unsigned_sha256': 'e' * 64, 'signer_sha256': PIN})
        m = {'schema_version': 1, 'kind': 'bkx.hosted-signed-pair', 'repository': artifacts.REPO,
             'head_sha': HEAD, 'run_id': 42, 'run_attempt': 1, 'ref': 'refs/heads/main',
             'workflow_path': artifacts.WORKFLOW, 'application_id': 'com.mikeyphw.bkx.android',
             'signer_sha256': PIN, 'signing_state': 'github-hosted', 'qualified_release': False,
             'device_qualified': False, 'source_attested': False, 'version_code': 1, 'version_name': '1', 'apks': rows}
        (destination / 'manifest.json').write_text(json.dumps(m))

    def recover(self, pin=PIN):
        with patch.object(artifacts, 'api', side_effect=self.api), patch.object(artifacts, 'fetch', side_effect=self.fetch):
            artifacts.recover(42, HEAD, pin, self.output)

    def test_success_recovery_preserves_verified_digests_without_claiming_local_signature(self):
        self.recover()
        receipt = json.loads((self.output / 'recovery.json').read_text())
        self.assertTrue(receipt['local_apk_digest_verified'])
        self.assertFalse(receipt['local_signature_verified'])
        self.assertFalse(receipt['qualified_release'])

    def test_failed_run(self):
        self.run['conclusion'] = 'failure'
        with self.assertRaisesRegex(artifacts.signing.Refused, 'successful hosted'):
            self.recover()
        self.assertFalse(self.output.exists())

    def test_duplicate_signed_pair(self):
        self.rows.append(self.rows[0])
        with self.assertRaisesRegex(artifacts.signing.Refused, 'pair unavailable'):
            self.recover()

    def test_wrong_certificate_pin(self):
        with self.assertRaisesRegex(artifacts.signing.Refused, 'manifest identity mismatch'):
            self.recover('f' * 64)
        self.assertFalse(self.output.exists())

    def test_missing_unsigned_binding(self):
        self.rows.pop()
        with self.assertRaisesRegex(artifacts.signing.Refused, 'unsigned artifact metadata mismatch'):
            self.recover()


if __name__ == '__main__':
    unittest.main()
