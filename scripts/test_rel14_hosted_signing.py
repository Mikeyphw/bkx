"""REL14 control-flow tests; mocked APK tools are not real APK qualification."""
import base64
import hashlib
import json
import os
import shutil
import subprocess
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest.mock import patch

from scripts import sign_bkx_hosted_pair as signer

ROOT = Path(__file__).resolve().parents[1]
CERT = b'fixture-public-certificate'
PIN = hashlib.sha256(CERT).hexdigest()


class SigningTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name) / 'input'
        self.root.mkdir()
        self.output = Path(self.temp.name) / 'output'
        self.env = {**os.environ, 'GITHUB_REPOSITORY': 'Mikeyphw/bkx', 'GITHUB_SHA': 'a' * 40,
                    'GITHUB_RUN_ID': '42', 'GITHUB_RUN_ATTEMPT': '1', 'GITHUB_REF': 'refs/heads/main',
                    'GITHUB_EVENT_NAME': 'workflow_dispatch',
                    'GITHUB_WORKFLOW_REF': 'Mikeyphw/bkx/' + signer.WORKFLOW + '@refs/heads/main',
                    'BKX_SIGNER_SHA256': PIN, 'BKX_KEYSTORE_BASE64': base64.b64encode(b'fixture-key').decode(),
                    'BKX_KEYSTORE_PASSWORD': 'fixture-store-pass', 'BKX_KEY_PASSWORD': 'fixture-key-pass',
                    'BKX_KEY_ALIAS': 'fixture-key', 'BKX_EMBEDDED_ARTIFACT_ID': '10', 'BKX_LITE_ARTIFACT_ID': '11',
                    'BKX_EMBEDDED_ARTIFACT_DIGEST': 'b' * 64, 'BKX_LITE_ARTIFACT_DIGEST': 'c' * 64}
        self.doc = signer.UNSIGNED.contracts()
        self.calls = []
        self.failed_lite = False
        self.changed_payload = False
        self.wrong_certificate = False
        self.wrong_apk_signer = False
        self.signed_input = False
        self.patches = [patch.object(signer.UNSIGNED, 'provenance', return_value=signer.WORKFLOW),
                        patch.object(signer.UNSIGNED, 'android_tools', return_value={n: n for n in ('aapt', 'zipalign', 'apksigner')}),
                        patch.object(signer.shutil, 'which', return_value='keytool'),
                        patch.object(signer.subprocess, 'run', side_effect=self.command)]
        for p in self.patches:
            p.start()
            self.addCleanup(p.stop)
        for c in self.doc['consumers']:
            d = self.root / c['id']
            d.mkdir()
            apk = d / c['apk']
            with zipfile.ZipFile(apk, 'w') as z:
                for f in c['required_files'] + ['classes.dex']:
                    z.writestr(f, f.encode())
            manifest = {'schema_version': 1, 'kind': 'devtool.unsigned-android-apk', 'repository': self.doc['repository'],
                        'head_sha': self.env['GITHUB_SHA'], 'run_id': 42, 'run_attempt': 1, 'ref': self.env['GITHUB_REF'],
                        'workflow_path': signer.WORKFLOW, 'artifact_name': c['artifact'], 'apk_file': c['apk'],
                        'apk_sha256': signer.UNSIGNED.sha256_file(apk), 'apk_size_bytes': apk.stat().st_size,
                        'application_id': self.doc['application_id'], 'variant': c['variant'], 'format': 'apk',
                        'debuggable': False, 'signing_state': 'unsigned', 'qualified_release': False,
                        'source_attested': False, 'version_code': 10, 'version_name': '1.0'}
            (d / 'manifest.json').write_text(json.dumps(manifest))

    def command(self, args, **kwargs):
        args = list(map(str, args))
        self.calls.append(args)
        child = kwargs['env']
        self.assertNotIn('BKX_KEYSTORE_BASE64', child)
        self.assertNotIn(self.env['BKX_KEY_PASSWORD'], args)
        self.assertNotIn(self.env['BKX_KEYSTORE_PASSWORD'], args)
        if args[0] == 'keytool':
            key = Path(args[args.index('-keystore') + 1])
            self.assertEqual(key.stat().st_mode & 0o777, 0o600)
            return subprocess.CompletedProcess(args, 0, b'wrong' if self.wrong_certificate else CERT, b'')
        if args[:2] == ['apksigner', 'sign']:
            self.assertEqual(child['BKX_KEY_PASSWORD'], self.env['BKX_KEY_PASSWORD'])
            out = Path(args[args.index('--out') + 1])
            if self.failed_lite and 'lite' in out.name:
                return subprocess.CompletedProcess(args, 1, '', self.env['BKX_KEY_PASSWORD'])
            shutil.copyfile(args[-1], out)
            if self.changed_payload:
                with zipfile.ZipFile(out, 'a') as z:
                    z.writestr('extra.dex', b'unexpected')
            return subprocess.CompletedProcess(args, 0, '', '')
        self.assertNotIn('BKX_KEY_PASSWORD', child)
        self.assertNotIn('BKX_KEYSTORE_PASSWORD', child)
        if args[:2] == ['apksigner', 'verify']:
            if '--print-certs' not in args:
                return subprocess.CompletedProcess(args, 0 if self.signed_input else 1, '', '')
            pin = '0' * 64 if self.wrong_apk_signer else PIN
            output = 'Verifies\nVerified using v2 scheme (APK Signature Scheme v2): true\nNumber of signers: 1\nSigner #1 certificate SHA-256 digest: ' + pin + '\n'
            return subprocess.CompletedProcess(args, 0, output, '')
        if args[0] == 'aapt':
            return subprocess.CompletedProcess(args, 0, "package: name='com.mikeyphw.bkx.android' versionCode='10' versionName='1.0'\n", '')
        return subprocess.CompletedProcess(args, 0, '', '')

    def mutate(self, **fields):
        p = self.root / 'bkx-lite' / 'manifest.json'
        doc = json.loads(p.read_text())
        doc.update(fields)
        p.write_text(json.dumps(doc))

    def run_sign(self):
        signer.sign_pair(self.root, self.output, self.env)

    def refused(self, reason):
        with self.assertRaisesRegex(signer.Refused, reason):
            self.run_sign()
        self.assertFalse(self.output.exists())
        self.assertEqual(list(self.output.parent.glob('bkx-private-signing-*')), [])

    def test_pair_atomic_and_manifest_binds_run_artifacts(self):
        self.run_sign()
        self.assertEqual({p.name for p in self.output.iterdir()}, {'manifest.json', 'bkx-embedded-release.apk', 'bkx-lite-release.apk'})
        m = json.loads((self.output / 'manifest.json').read_text())
        self.assertEqual([a['unsigned_artifact_id'] for a in m['apks']], [10, 11])
        self.assertEqual(m['signer_sha256'], PIN)
        self.assertFalse(m['qualified_release'])
        self.assertFalse(m['device_qualified'])
        self.assertNotIn('fixture-store-pass', json.dumps(m))
        self.assertEqual(list(self.output.parent.glob('bkx-private-signing-*')), [])

    def test_missing_secret(self):
        self.env.pop('BKX_KEY_PASSWORD')
        self.refused('missing signing secrets')

    def test_invalid_base64(self):
        self.env['BKX_KEYSTORE_BASE64'] = 'not base64!'
        self.refused('invalid base64')

    def test_wrong_pin(self):
        self.wrong_certificate = True
        self.refused('does not match pinned signer')

    def test_wrong_apk_signer(self):
        self.wrong_apk_signer = True
        self.refused('signer mismatch')

    def test_failed_lite_does_not_publish_embedded_or_secret(self):
        self.failed_lite = True
        self.refused('APK signing failed')

    def test_signing_payload_mutation_refused(self):
        self.changed_payload = True
        self.refused('signing changed')

    def test_stale_run(self):
        self.mutate(run_id=43)
        self.refused('provenance mismatch')

    def test_stale_attempt(self):
        self.mutate(run_attempt=2)
        self.refused('provenance mismatch')

    def test_stale_sha(self):
        self.mutate(head_sha='f' * 40)
        self.refused('provenance mismatch')

    def test_wrong_version(self):
        self.mutate(version_code=11)
        self.refused('version mismatch')

    def test_wrong_hash(self):
        self.mutate(apk_sha256='f' * 64)
        self.refused('candidate bytes mismatch')

    def test_duplicate_artifact_id(self):
        self.env['BKX_LITE_ARTIFACT_ID'] = '10'
        self.refused('artifact identity mismatch')

    def test_extra_file(self):
        (self.root / 'bkx-lite' / 'extra').write_text('bad')
        self.refused('unexpected candidate members')

    def test_unsigned_already_signed(self):
        self.signed_input = True
        self.refused('already signed')

    def test_non_main(self):
        self.env['GITHUB_REF'] = 'refs/heads/feature'
        self.refused('main dispatch')

    def test_rerun(self):
        self.env['GITHUB_RUN_ATTEMPT'] = '2'
        self.refused('main dispatch')

    def test_non_dispatch(self):
        self.env['GITHUB_EVENT_NAME'] = 'pull_request'
        self.refused('main dispatch')


class WorkflowTests(unittest.TestCase):
    def test_legacy_producer_secret_free(self):
        unsigned = (ROOT / '.github/workflows/bkx-android-unsigned-dual-release.yml').read_text()
        self.assertNotIn('secrets.', unsigned)
        self.assertIn('workflow_call:', unsigned)
        self.assertEqual(unsigned.count('gradle -p android/BKX.Android --no-daemon'), 1)

    def test_signed_route(self):
        flow = (ROOT / signer.WORKFLOW).read_text()
        self.assertIn('uses: ./.github/workflows/bkx-android-unsigned-dual-release.yml', flow)
        build = flow.split('  build-unsigned:', 1)[1].split('  sign-pair:', 1)[0]
        self.assertNotIn('${{ secrets.', build)
        self.assertEqual(flow.count('${{ secrets.'), 4)
        self.assertIn('event=push', flow)
        self.assertIn('bkx-android-signed-release-pair', flow)
        self.assertNotIn('bkx-devtool-life', flow)

    def test_reusable_producer_caller_identity(self):
        env = {'GITHUB_REF': 'refs/heads/main', 'GITHUB_EVENT_NAME': 'workflow_dispatch',
               'GITHUB_WORKFLOW_REF': 'Mikeyphw/bkx/' + signer.WORKFLOW + '@refs/heads/main'}
        doc = signer.UNSIGNED.contracts()
        self.assertEqual(signer.UNSIGNED.producer_workflow(env, doc), signer.WORKFLOW)
        with self.assertRaises(signer.UNSIGNED.ContractError):
            signer.UNSIGNED.producer_workflow({**env, 'GITHUB_EVENT_NAME': 'pull_request'}, doc)
        with self.assertRaises(signer.UNSIGNED.ContractError):
            signer.UNSIGNED.producer_workflow({**env, 'GITHUB_WORKFLOW_REF': 'other/' + env['GITHUB_WORKFLOW_REF']}, doc)


if __name__ == '__main__':
    unittest.main()
