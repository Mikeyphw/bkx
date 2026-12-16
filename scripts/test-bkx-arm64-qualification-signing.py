#!/usr/bin/env python3
"""Host-only contracts for the REL14 ARM64 qualification signer."""
import io
import os
from pathlib import Path
import runpy
import tempfile
import unittest
from unittest.mock import patch
import zipfile

ROOT = Path(__file__).resolve().parents[1]
M = runpy.run_path(str(ROOT/'scripts/bkx-arm64-qualification-signing.py'))
D, S, H = M['D'], M['S'], M['H']
SHA = 'a'*40
BIND = {'source_sha': SHA, 'source_tree': 'b'*40, 'repository': 'Mikeyphw/bkx',
        'run_id': '100', 'run_attempt': '1'}
ENV = {'GITHUB_REPOSITORY': 'Mikeyphw/bkx', 'GITHUB_REF': M['BRANCH'],
       'GITHUB_EVENT_NAME': 'workflow_dispatch', 'GITHUB_RUN_ATTEMPT': '1',
       'GITHUB_RUN_ID': '100', 'GITHUB_SHA': SHA,
       'GITHUB_WORKFLOW_REF': f"Mikeyphw/bkx/.github/workflows/{M['WORKFLOW']}@{M['BRANCH']}"}


class SigningContracts(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)

    def test_exact_dispatch_only(self):
        with patch.object(D, 'source_binding', return_value=BIND):
            self.assertEqual(M['admission'](SHA, ENV), BIND)
            for k, v in [('GITHUB_REF', 'refs/heads/main'), ('GITHUB_EVENT_NAME','push'),
                         ('GITHUB_RUN_ATTEMPT','2'), ('GITHUB_WORKFLOW_REF','wrong'),
                         ('GITHUB_REPOSITORY','other/bkx'), ('GITHUB_SHA','c'*40)]:
                with self.subTest(k=k), self.assertRaises(S.Refused):
                    M['admission'](SHA, {**ENV,k:v})
            with self.assertRaises(S.Refused):
                M['admission']('c'*40, ENV)

    def archive(self, name, members):
        p = self.root/name
        with zipfile.ZipFile(p,'w') as z:
            for n, data in members:
                z.writestr(n,data)
        return p

    def test_exact_artifact_members(self):
        members = [(n,b'fixture') for n in sorted(M['MEMBERS'])]
        M['extract'](self.archive('good.zip',members),self.root/'good')
        self.assertEqual({p.relative_to(self.root/'good').as_posix() for p in (self.root/'good').rglob('*') if p.is_file()}, M['MEMBERS'])
        for i,bad in enumerate((members[:-1],members+[('../escape',b'x')],members+[('extra.apk',b'x')])):
            with self.subTest(i=i), self.assertRaises(S.Refused):
                M['extract'](self.archive(f'bad{i}.zip',bad),self.root/f'bad{i}')
        with self.assertRaises(S.Refused):
            M['extract'](self.root/'good.zip',self.root/'good')

    def test_payload_preserved_except_signature_members(self):
        original = self.archive('original.apk',[('AndroidManifest.xml',b'manifest'),('classes.dex',b'dex'),
                          ('META-INF/CERT.SF',b'old'),('META-INF/CERT.RSA',b'old'),('META-INF/services/entry',b'service')])
        signed = self.archive('signed.apk',[('AndroidManifest.xml',b'manifest'),('classes.dex',b'dex'),
                         ('META-INF/services/entry',b'service')])
        self.assertEqual(M['payload'](original),M['payload'](signed))
        changed = self.archive('changed.apk',[('AndroidManifest.xml',b'manifest'),('classes.dex',b'other'),
                          ('META-INF/services/entry',b'service')])
        self.assertNotEqual(M['payload'](original),M['payload'](changed))
        traversal = self.archive('unsafe.apk',[('../classes.dex',b'dex')])
        with self.assertRaises(S.Refused):
            M['payload'](traversal)

    def test_certificate_pin_and_single_public_sha1(self):
        pin, sha1 = 'a'*64,'b'*40
        report = f'Verifies\nVerified using v2 scheme (APK Signature Scheme v2): true\nSigner #1 certificate SHA-1 digest: {sha1}\n'
        tools = {'apksigner':Path('/fixture/apksigner'),'zipalign':Path('/fixture/zipalign')}
        with patch.object(S,'checked',return_value=report),patch.object(S,'parse_certificate',return_value=pin):
            self.assertEqual(M['signer_identity'](Path('app.apk'),tools,{},pin),sha1)
            with self.assertRaises(S.Refused):
                M['signer_identity'](Path('app.apk'),tools,{},'c'*64)
        with patch.object(S,'checked',return_value=report+report),patch.object(S,'parse_certificate',return_value=pin):
            with self.assertRaises(S.Refused):
                M['signer_identity'](Path('app.apk'),tools,{},pin)

    def test_workflow_secret_boundary(self):
        s=(ROOT/'.github/workflows/bkx-instrumentation-foundation.yml').read_text()
        native, rest=s.split('\n  sign-arm64-qualification:',1)
        sign, verify=rest.split('\n  verify-arm64-qualification:',1)
        self.assertNotIn('secrets.',native)
        self.assertNotIn('secrets.',verify)
        for k in S.SECRET_NAMES:
            self.assertEqual(sign.count('secrets.'+k),1)
        self.assertIn('inputs.sign_arm64 == true',sign)
        self.assertIn('inputs.sign_arm64 == true',verify)
        self.assertIn('needs: [native-foundation, sign-arm64-qualification]',verify)
        self.assertIn('--kind debug-input',verify)
        self.assertIn('--kind signed-intermediate',verify)
        self.assertIn('bkx-arm64-device-pairs-',verify)
        self.assertNotIn('bkx-arm64-device-pairs-',sign)
        for name in ('bkx-hosted-instrumentation.yml', 'bkx-instrumentation-matrix.yml'):
            caller = (ROOT/'.github/workflows'/name).read_text()
            self.assertIn('actions: read', caller.split('\njobs:', 1)[0])
            self.assertIn('hosted_x86_only: true', caller)
            self.assertNotIn('secrets: inherit', caller)


if __name__=='__main__':
    unittest.main(verbosity=2)
