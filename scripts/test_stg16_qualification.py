"""STG16 evidence-collector and hosted-roster controls. No simulated device PASS."""
from __future__ import annotations

import importlib.util
import json
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def module(name, filename):
    spec = importlib.util.spec_from_file_location(name, ROOT / 'scripts' / filename)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


device = module('stg16_device', 'bkx-stg16-device.py')


class DeviceEvidenceTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory(prefix='bkx-stg16-test-')
        self.addCleanup(tmp.cleanup)
        self.tmp = Path(tmp.name)
        self.root = self.tmp / 'evidence'
        self.binding = {'commit': 'a' * 40, 'tree': 'b' * 40, 'roster_sha256': device.sha(device.read_bytes(device.ROSTER))}
        self.apks = {'embedded': 'c' * 64, 'lite': 'd' * 64}
        self.snapshot = {'serial_sha256': 'e' * 64, 'apk_sha256': self.apks['embedded'], 'sdk': 35,
                         'public_volume_observation_sha256': None, 'observed_at': '2026-01-01T00:00:00+00:00'}
        self.case = 'usb-fat32'
        self.artifact = self.tmp / 'observation.txt'
        self.artifact.write_text('Synthetic case evidence; NOT physical acceptance.\n')

    def begin(self):
        return device.begin(self.root, 'embedded', self.case, self.binding, self.snapshot)

    def finish(self, result='OBSERVED_PASS', snapshot=None):
        return device.finish(self.root, 'embedded', self.case, self.binding, snapshot or self.snapshot, result, self.artifact)

    def review(self):
        return device.review(self.root, self.binding, self.apks)

    def status(self):
        return next(r['status'] for r in self.review()['cases'] if r['case'] == self.case and r['edition'] == 'embedded')

    def test_empty_and_partial_stay_pending(self):
        r = self.review()
        self.assertEqual(len(r['cases']), 38)
        self.assertEqual(r['state'], 'PENDING_OR_FAILED')
        self.begin()
        self.assertEqual(self.status(), 'PENDING')
        self.finish()
        self.assertEqual(self.status(), 'OBSERVED_PASS')
        self.assertFalse(self.review()['device_qualified'])
        self.assertEqual(self.review()['state'], 'PENDING_OR_FAILED')

    def test_full_roster_still_requires_independent_review(self):
        for edition, apk in self.apks.items():
            for case in device.roster()['cases']:
                s = dict(self.snapshot, apk_sha256=apk)
                self.artifact.write_text(f'Synthetic observation {edition}/{case}; NOT physical acceptance')
                device.begin(self.root, edition, case, self.binding, s)
                device.finish(self.root, edition, case, self.binding, s, 'OBSERVED_PASS', self.artifact)
        r = self.review()
        self.assertEqual(r['state'], 'OBSERVATIONS_COMPLETE_REVIEW_REQUIRED')
        self.assertFalse(r['device_qualified'])
        self.assertFalse(r['release_qualified'])
        self.assertEqual(r['ci24_qualification'], 'SEPARATE')

    def test_no_overwrite_or_implicit_retry(self):
        p = self.begin()
        with self.assertRaises(FileExistsError):
            self.begin()
        self.finish()
        raw = (p / 'after.json').read_bytes()
        with self.assertRaises(device.Refusal):
            self.finish()
        self.assertEqual((p / 'after.json').read_bytes(), raw)

    def test_failed_and_interrupted_records_do_not_pass(self):
        p = self.begin()
        self.finish('OBSERVED_FAIL')
        self.assertEqual(self.status(), 'OBSERVED_FAIL')
        (p / 'after.json').unlink()  # Test fixture, not operator cleanup.
        self.assertEqual(self.status(), 'INTERRUPTED')
        with self.assertRaises(device.Refusal):
            self.finish()

    def test_tamper_and_source_drift(self):
        p = self.begin()
        self.finish()
        (p / 'observation.bin').write_bytes(b'tamper')
        self.assertEqual(self.status(), 'INVALID')
        self.assertEqual(device.review(self.root, dict(self.binding, tree='f'*40), self.apks)['cases'][0]['status'], 'INVALID')

    def test_mismatched_device_apk_and_timestamp(self):
        self.begin()
        for changes in ({'serial_sha256':'f'*64}, {'apk_sha256':'f'*64}, {'sdk':36}, {'observed_at':'2025-01-01T00:00:00+00:00'}):
            with self.subTest(changes=changes), self.assertRaises(device.Refusal):
                self.finish(snapshot=dict(self.snapshot, **changes))
        self.assertEqual(self.status(), 'PENDING')

    def test_reuse_and_symlink_refusal(self):
        self.begin()
        self.finish()
        device.begin(self.root, 'embedded', 'usb-exfat', self.binding, self.snapshot)
        device.finish(self.root, 'embedded', 'usb-exfat', self.binding, self.snapshot, 'OBSERVED_PASS', self.artifact)
        self.assertIn('INVALID', [r['status'] for r in self.review()['cases']])
        alias = self.tmp / 'alias'
        alias.symlink_to(self.root, target_is_directory=True)
        with self.assertRaises(device.Refusal):
            device.review(alias, self.binding, self.apks)
        with self.assertRaises(device.Refusal):
            device.case_path(self.root, 'embedded', '../escape')

    def test_read_only_adb_transport_and_no_sensitive_outputs(self):
        calls = []
        apk_path = '/data/app/~~token/package-token/base.apk'
        responses = {('get-state',):'device', ('shell','getprop','ro.build.version.sdk'):'35',
                     ('shell','pm','path',device.PACKAGE):'package:'+apk_path,
                     ('shell','sha256sum',apk_path):self.apks['embedded']+'  '+apk_path,
                     ('shell','sm','list-volumes','public'):'public:8,1 mounted private-uuid'}
        def run(argv):
            self.assertEqual(argv[:3], ['adb','-s','fixture-device'])
            calls.append(tuple(argv[3:]))
            return responses[tuple(argv[3:])]
        got = device.device_snapshot('fixture-device', self.apks['embedded'], run)
        self.assertEqual(set(calls), set(responses))
        text = json.dumps(got)
        for private in ('fixture-device', 'private-uuid', apk_path):
            self.assertNotIn(private, text)
        responses[('shell','pm','path',device.PACKAGE)] += '\npackage:/data/app/split.apk'
        with self.assertRaises(device.Refusal):
            device.device_snapshot('fixture-device', self.apks['embedded'], run)
        with self.assertRaises(device.Refusal):
            device.device_snapshot('-bad', self.apks['embedded'], run)

    def test_device_digest_mismatch_and_unsafe_shell_path(self):
        path = '/data/app/valid/base.apk'
        responses = {('get-state',):'device', ('shell','getprop','ro.build.version.sdk'):'35',
                     ('shell','pm','path',device.PACKAGE):'package:'+path,
                     ('shell','sha256sum',path):'f'*64+'  '+path}
        run = lambda argv: responses[tuple(argv[3:])]
        with self.assertRaises(device.Refusal):
            device.device_snapshot('fixture', self.apks['embedded'], run)
        responses[('shell','pm','path',device.PACKAGE)] = 'package:/data/app/evil;id/base.apk'
        with self.assertRaises(device.Refusal):
            device.device_snapshot('fixture', self.apks['embedded'], run)

    def test_dirty_or_wrong_source_is_refused(self):
        vals = {'HEAD':self.binding['commit'], 'HEAD^{tree}':self.binding['tree']}
        def run(argv):
            return vals[argv[-1]] if argv[-2] == 'rev-parse' else ' M changed'
        with self.assertRaises(device.Refusal):
            device.source_binding(self.binding['commit'], self.binding['tree'], run)
        with self.assertRaises(device.Refusal):
            device.source_binding('f'*40, self.binding['tree'], run)


if __name__ == '__main__':
    unittest.main()
