#!/usr/bin/env python3
"""Host-only adversarial regressions. Fixtures are not Android build/device proof."""
import importlib.util
import os
import shlex
import textwrap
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
        for abi in ('arm64-v8a', 'x86_64'):
            package = V.PACKAGE + ('.instrumentation' if abi == 'x86_64' else '')
            app = f"package: name='{package}'\napplication-debuggable\n"
            test = f"package: name='{package}.test'\n"
            node = f'    E: instrumentation (line=8)\n      A: android:targetPackage(0x01010021)="{package}" (Raw: "{package}")\n      A: android:name(0x01010003)="{V.RUNNER}" (Raw: "{V.RUNNER}")\n'
            manifest = 'N: android=http://schemas.android.com/apk/res/android\n  E: manifest (line=2)\n' + node
            self.assertEqual(V.check_badging(app,test,abi,manifest),package)
            # Badging alone, even with a plausible runner line, is not proof.
            fake = test + f"instrumentation: name='{V.RUNNER}' targetPackage='{package}'\n"
            for bad in ('', manifest.replace(V.RUNNER,'Other'), manifest.replace(package,'foreign'),
                        manifest+node, manifest.replace('android:name','android:label'),
                        manifest.replace(' (Raw: "'+package+'")',' (Raw: "foreign")'),
                        manifest + node.splitlines()[-1]+'\n',
                        manifest.replace('    E: instrumentation','    E: application (line=5)\n      E: instrumentation')):
                with self.subTest(abi=abi,bad=bad), self.assertRaises(ValueError):
                    V.check_badging(app,fake,abi,bad)
            for a,b in ((app.replace('application-debuggable',''),test),(app,test.replace('.test','.wrong'))):
                with self.assertRaises(ValueError): V.check_badging(a,b,abi,manifest)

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


    def test_gateway_abi_visible_without_exposing_runtime_internals(self):
        gateway=(ROOT/'android/BKX.Android/app/src/main/java/com/mikeyphw/bkx/android/embedded/GoNativeGateway.kt').read_text()
        companion=gateway.split('    companion object {',1)[1].split('\n    }',1)[0]
        public=[line.strip() for line in companion.splitlines() if line.strip() and not line.strip().startswith('private ')]
        self.assertEqual(public,['const val ABI = BuildConfig.BKX_RUNTIME_ABI'])

    def test_gradle_retry_is_bounded_and_fails_closed(self):
        workflow=(ROOT/'.github/workflows/bkx-instrumentation-foundation.yml').read_text()
        self.assertIn('max-parallel: 1',workflow)
        start=workflow.index('          # Retry only the observed transient Maven Central resolution failure.')
        end=workflow.index('      - name:',start)
        block=textwrap.dedent(workflow[start:end])
        rate_limit="ArtifactResolveException: Could not HEAD 'https://repo.maven.apache.org/maven2/example.jar'. Received status code 429 from server: Too Many Requests"
        for name, message, success_after, rc, attempts, expected, delays in (
            ('immediate success','',1,1,1,0,[]),
            ('recover',rate_limit,2,1,2,0,['45']),
            ('exhausted',rate_limit,99,1,3,1,['45','90']),
            ('compile','Kotlin compiler error',99,1,1,1,[]),
            ('mixed',rate_limit+'\nKotlin compiler error',99,1,1,1,[]),
            ('foreign repository',rate_limit.replace('repo.maven.apache.org','other.invalid'),99,1,1,1,[]),
            ('nonresolution',rate_limit.replace('ArtifactResolveException','OtherException'),99,1,1,1,[]),
            ('signal',rate_limit,99,137,1,137,[]),
        ):
            with self.subTest(name=name):
                folder=self.root/name; (folder/'bkx-foundation').mkdir(parents=True)
                setup=f"""set -euo pipefail
export RUNNER_TEMP={shlex.quote(str(folder))}
flags=(-PbkxInstrumentationAbi=x86_64)
count=0
gradle() {{
  count=$(find "$RUNNER_TEMP/bkx-foundation" -name 'call-*' | wc -l)
  count=$((count+1))
  touch "$RUNNER_TEMP/bkx-foundation/call-$count"
  if [[ "$count" -ge {success_after} ]]; then echo 'BUILD SUCCESSFUL'; return 0; fi
  printf '%s\\n' {shlex.quote(message)}
  return {rc}
}}
sleep() {{ echo "$1" >> "$RUNNER_TEMP/delays"; }}
"""
                result=subprocess.run(['bash','-c',setup+block],capture_output=True,text=True,timeout=10)
                self.assertEqual(result.returncode,expected,result.stdout+result.stderr)
                self.assertEqual(len(list((folder/'bkx-foundation').glob('build-attempt-*.log'))),attempts)
                delay_file=folder/'delays'
                self.assertEqual(delay_file.read_text().splitlines() if delay_file.exists() else [],delays)
                self.assertEqual('BUILD SUCCESSFUL' in (folder/'bkx-foundation/build.log').read_text(),expected==0)

if __name__ == '__main__': unittest.main(verbosity=2)
