#!/usr/bin/env python3
"""Host-only adversarial regressions. Fixtures are not Android build/device proof."""
import importlib.util
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
import warnings
import zipfile

ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location('iq_pair', ROOT / 'scripts/verify-bkx-instrumentation-apk-pair.py')
V = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(V)
LOCK = ROOT / 'config/bclone-android-source.lock'


class NativeFoundationTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)

    def reject(self, script, args, message, **env):
        environment = dict(os.environ)
        for key in ('BKX_INSTRUMENTATION_ONLY', 'BKX_UNSIGNED_CI_RELEASE', 'BKX_RCLONE_REQUIRE_LOCK', 'BKX_RCLONE_SOURCE_LOCK', 'BKX_RCLONE_CC', 'BKX_RCLONE_CXX'):
            environment.pop(key, None)
        environment.update(env)
        p = subprocess.run(['bash', str(ROOT / 'scripts' / script), *map(str,args)], env=environment,
                           text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=10)
        self.assertNotEqual(p.returncode, 0)
        self.assertIn(message, p.stderr)
        self.assertFalse((self.root / 'output/x86_64/libbkxgo.so').exists())
        self.assertFalse((self.root / 'output/x86_64/libbkxrclone_exec.so').exists())

    def test_go_requires_opt_in(self):
        self.reject('build-go-android-runtime.sh', [self.root/'output','x86_64'], 'instrumentation-only')

    def test_go_release_refused(self):
        self.reject('build-go-android-runtime.sh', [self.root/'output','x86_64'], 'instrumentation-only', BKX_INSTRUMENTATION_ONLY='1', BKX_UNSIGNED_CI_RELEASE='1')

    def test_go_requires_ndk(self):
        self.reject('build-go-android-runtime.sh', [self.root/'output','x86_64',self.root/'ndk'], 'pinned NDK', BKX_INSTRUMENTATION_ONLY='1')

    def test_go_wrong_abi(self):
        self.reject('build-go-android-runtime.sh', [self.root/'output','x86'], 'Unsupported BKX ABI')

    def test_go_arm_refuses_test_output(self):
        (self.root/'output/x86_64').mkdir(parents=True)
        self.reject('build-go-android-runtime.sh', [self.root/'output'], 'Mixed ABI output')

    def bclone(self, message, **env):
        self.reject('install-rclone-android-runtime.sh', [self.root/'output',self.root/'ndk',self.root/'assets','x86_64'], message, **env)

    def test_bclone_requires_opt_in(self):
        self.bclone('instrumentation-only')

    def test_bclone_release_refused(self):
        self.bclone('instrumentation-only', BKX_INSTRUMENTATION_ONLY='1', BKX_UNSIGNED_CI_RELEASE='1')

    def test_bclone_requires_lock(self):
        self.bclone('requires reviewed source lock', BKX_INSTRUMENTATION_ONLY='1')

    def test_bclone_refuses_alternate_lock(self):
        lock=self.root/'other.lock';lock.write_text(LOCK.read_text().replace('tag=v1.75.3','tag=v1.75.4'))
        self.bclone('repository reviewed source lock', BKX_INSTRUMENTATION_ONLY='1', BKX_RCLONE_REQUIRE_LOCK='1', BKX_RCLONE_SOURCE_LOCK=str(lock))

    def test_bclone_refuses_compiler_override(self):
        self.bclone('refuses compiler overrides', BKX_INSTRUMENTATION_ONLY='1', BKX_RCLONE_REQUIRE_LOCK='1', BKX_RCLONE_SOURCE_LOCK=str(LOCK), BKX_RCLONE_CC='/usr/bin/cc')

    def test_bclone_arm_refuses_test_output(self):
        (self.root/'output/x86_64').mkdir(parents=True)
        self.reject('install-rclone-android-runtime.sh', [self.root/'output'], 'mixed ABI output')

    def apk(self, members):
        p=self.root/'fixture.apk'
        with warnings.catch_warnings(), zipfile.ZipFile(p,'w') as a:
            warnings.simplefilter('ignore', UserWarning)
            for n in members:a.writestr(n,b'fixture')
        return p

    def test_apk_members(self):
        with zipfile.ZipFile(self.apk(['lib/x86_64/libbkxgo.so'])) as a:
            self.assertEqual(V.members(a,'lite','x86_64')[1],'lib/x86_64/libbkxgo.so')
        for members,edition,abi in [
            (['lib/x86_64/libbkxgo.so'],'lite','arm64-v8a'),
            (['lib/x86_64/libbkxgo.so','lib/arm64-v8a/libbkxgo.so'],'lite','x86_64'),
            (['lib/x86_64/libbkxgo.so','lib/x86_64/libbkxgo.so'],'lite','x86_64'),
            (['lib/x86_64/libbkxgo.so','lib/x86_64/libbkxrclone_exec.so'],'lite','x86_64'),
            (['lib/x86_64/libbkxgo.so'],'embedded','x86_64'),
        ]:
            with self.subTest(members=members), zipfile.ZipFile(self.apk(members)) as a, self.assertRaises(ValueError):
                V.members(a,edition,abi)

    def test_badging_identity(self):
        app="package: name='com.mikeyphw.bkx.android.instrumentation'\napplication-debuggable\n"
        test="package: name='com.mikeyphw.bkx.android.instrumentation.test'\ninstrumentation: name='androidx.test.runner.AndroidJUnitRunner' targetPackage='com.mikeyphw.bkx.android.instrumentation'\n"
        self.assertEqual(V.check_badging(app,test,'x86_64'),V.PACKAGE+'.instrumentation')
        for a,b,abi in [(app,test,'arm64-v8a'),(app,test.replace('AndroidJUnitRunner','Other'),'x86_64'),(app.replace('application-debuggable',''),test,'x86_64')]:
            with self.assertRaises(ValueError): V.check_badging(a,b,abi)

    def test_metadata(self):
        text='fixture: go1.27.2\n\tbuild\tGOOS=android\n\tbuild\tGOARCH=amd64\n\tbuild\tCGO_ENABLED=1\n\tbuild\t-buildmode=pie\n'
        self.assertEqual(V.check_metadata(text,'x86_64',1,'go1.27.2')['GOARCH'],'amd64')
        for bad in [text.replace('android','linux'),text.replace('amd64','arm64'),text.replace('CGO_ENABLED=1','CGO_ENABLED=0'),text.replace('go1.27.2','go1.23.2'),text+'\tbuild\tGOARCH=amd64\n']:
            with self.assertRaises(ValueError): V.check_metadata(bad,'x86_64',1,'go1.27.2')

    def test_duplicate_provenance_rejected(self):
        with self.assertRaises(ValueError): V.properties(b'android_arch=amd64\nandroid_arch=arm64\n')

    def test_source_profile_guards(self):
        text=(ROOT/'android/BKX.Android/app/build.gradle.kts').read_text()
        for marker in ('bkxRequestedInstrumentationAbi ?: "arm64-v8a"','if (bkxInstrumentationOnly) variant.enable = false','applicationIdSuffix = ".instrumentation"','build-instrumentation-x86_64','release/publication is forbidden','if (bkxInstrumentationOnly) {\n        outputs.upToDateWhen { false }'):
            self.assertIn(marker,text)
        self.assertIn('buildConfigField("String", "BKX_RUNTIME_ABI"',text)
        # Production APK verifier remains ARM64-only, with no ABI override.
        verifier=(ROOT/'scripts/verify-native-page-size.go').read_text().split('func apkCommand(',1)[1].split('func ',1)[0]
        self.assertIn('info.Machine != emAarch64',verifier)
        self.assertNotIn('fs.String("abi"',verifier)


if __name__ == '__main__': unittest.main(verbosity=2)
