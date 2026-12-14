"""REL08 hardening regressions and historical receipt suite (offline)."""
import importlib.util
import shutil
import subprocess
import unittest
from pathlib import Path
from unittest.mock import patch

_spec = importlib.util.spec_from_file_location(
    "rel08_historical", Path(__file__).with_name("test-bkx-rel08-evidence.py"))
if _spec is None or _spec.loader is None:
    raise RuntimeError("Historical REL08 suite unavailable")
_original = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(_original)
index = _original.index
options = _original.options


class TestREL08Hardening(_original.TestREL08):
    def setUp(self):
        super().setUp()
        # Native validation runs after applying source and before committing it.
        # The inherited receipts are synthetic, not authorization to bind the
        # actual dirty transaction checkout. Pin only the synthetic fixture's
        # source manifest, retaining the real promise inventory and HEAD SHA.
        self.real_source_manifest = index.source_manifest
        fixture = patch.object(index, 'source_manifest',
                               return_value=(self.sha, True, self.promise))
        fixture.start()
        self.addCleanup(fixture.stop)

    def test_real_git_manifest_detects_dirty_checkout(self):
        root = self.work / 'source'
        root.mkdir()
        ledger = Path('docs/release/BKX_RELEASE_ROADMAP_STATUS.json')
        # Build a minimal tracked source inventory without changing the actual
        # transaction checkout or treating synthetic receipts as device proof.
        for paths in (*index.FILES.values(), *index.SUCCESSOR_FILES.values()):
            for relative in paths:
                target = root / relative
                target.parent.mkdir(parents=True, exist_ok=True)
                target.touch()
        (root / ledger).parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(index.ROOT / ledger, root / ledger)
        def git(*args):
            return subprocess.check_output(['git', '-C', str(root), *args],
                                           stderr=subprocess.STDOUT, text=True).strip()
        git('init', '-q')
        git('add', '.')
        git('-c', 'user.name=Fixture', '-c', 'user.email=fixture@localhost',
            '-c', 'commit.gpgsign=false', 'commit', '-qm', 'fixture')
        with patch.object(index, 'ROOT', root), patch.object(
                index, 'source_manifest', self.real_source_manifest):
            sha, clean, _ = index.source_manifest()
            self.assertEqual(sha, git('rev-parse', 'HEAD'))
            self.assertTrue(clean)
            (root / ledger).write_text((root / ledger).read_text() + '\n')
            self.assertFalse(index.source_manifest()[1])
            self.assertFalse(index.build(options())['source_checkout_clean'])
            with self.assertRaisesRegex(ValueError, 'clean source checkout'):
                index.build(options(gradle=self.save('gradle', {})))

    def test_native_signing_consistency_is_not_source_attestation(self):
        for row in self.signed['signed']:
            row['signing']['source_attested']=False
        result=index.build(self.sources())
        self.assertFalse(result['gates']['life_dual_signed']['source_attested'])
        self.assertTrue(result['gates']['life_dual_signed']['receipt_consistency_only'])
        self.assertRegex(result['source_tree'],r'^[a-f0-9]{40}$')
        self.signed['signed'][0]['signing']['source_attested']=True
        with self.assertRaisesRegex(ValueError,'self-attest'):
            index.build(self.sources())

    def test_unsigned_registry_alias_rejected(self):
        self.imported['imports'][1]['registry_id']=self.imported['imports'][0]['registry_id']
        self.signed['signed'][1]['signing']['registry_id']=self.imported['imports'][0]['registry_id']
        with self.assertRaisesRegex(ValueError,'Distinct immutable unsigned registry'):
            index.build(self.sources())

    def test_signed_registry_alias_rejected(self):
        first=self.signed['signed'][0]['signing']
        second=self.signed['signed'][1]['signing']
        for alias in (first['signed_registry_id'],first['registry_id'],'   '):
            with self.subTest(alias=alias):
                second['signed_registry_id']=alias
                with self.assertRaisesRegex(ValueError,'Distinct immutable signed registry'):
                    index.build(self.sources())

    def test_dirty_checkout_cannot_bind_external_receipts(self):
        with patch.object(index,'source_manifest',return_value=(self.sha,False,self.promise)):
            source_only=index.build(options())
            self.assertFalse(source_only['source_checkout_clean'])
            with self.assertRaisesRegex(ValueError,'clean source checkout'):
                index.build(self.sources())
            with self.assertRaisesRegex(ValueError,'clean source checkout'):
                index.build(options(gradle=self.save('gradle',{})))


if __name__ == "__main__":
    unittest.main()
