#!/usr/bin/env python3
"""IQ05–08 host contract tests; no Android APK build or execution is claimed."""
import importlib.util
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch
import zipfile

ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location('bkx_hosted', ROOT/'scripts/bkx-hosted-instrumentation.py')
H = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(H)
BIND = {'source_sha':'1'*40,'source_tree':'2'*40,'repository':'Mikeyphw/bkx','run_id':'12345','run_attempt':'1'}
DEVICE = {'serial':H.SERIAL,'api':36,'abi':'x86_64','emulator':True,'shell_uid':2000,'fingerprint':'fixture/api36'}


def raw(test):
    cls,method=test.split('#')
    def block(code):
        return '\n'.join([f'INSTRUMENTATION_STATUS: class={cls}','INSTRUMENTATION_STATUS: current=1',
                          'INSTRUMENTATION_STATUS: id=AndroidJUnitRunner','INSTRUMENTATION_STATUS: numtests=1',
                          'INSTRUMENTATION_STATUS: stream=',f'INSTRUMENTATION_STATUS: test={method}',
                          f'INSTRUMENTATION_STATUS_CODE: {code}'])+'\n'
    return block(1)+block(0)+'INSTRUMENTATION_RESULT: stream=\n\nTime: 0.4\n\nOK (1 test)\n\nINSTRUMENTATION_CODE: -1\n'


class HostedContracts(unittest.TestCase):
    def setUp(self):
        tmp=tempfile.TemporaryDirectory();self.addCleanup(tmp.cleanup)
        self.root=Path(tmp.name)
        self.pairs=self.root/'pairs';self.evidence=self.root/'evidence'
        self.pairs.mkdir();self.evidence.mkdir()

    def toolchain(self,folder):
        folder.mkdir()
        for name,value in {
            'java-version.txt':'openjdk version "21.0.5"\n','gradle-version.txt':'Gradle 9.7.1\n',
            'go-version.txt':'go version go1.27.2 linux/amd64\n','ndk.properties':'Pkg.Revision = 29.0.14206865\n',
            'platform.properties':'AndroidVersion.ApiLevel=36\n','build-tools.properties':'Pkg.Revision=36.0.0\n'}.items():
            (folder/name).write_text(value)
        return H.toolchain(folder)

    def pair(self,edition):
        folder=self.pairs/edition;folder.mkdir()
        with zipfile.ZipFile(folder/'app.apk','w') as z:
            z.writestr('lib/x86_64/libbkxgo.so',b'fixture synthetic native library')
            if edition=='embedded':
                z.writestr('lib/x86_64/libbkxrclone_exec.so',b'fixture synthetic remote runtime')
                z.writestr('assets/bkx-rclone-runtime.properties',b'fixture')
        with zipfile.ZipFile(folder/'test.apk','w') as z:z.writestr('classes.dex',b'fixture')
        with zipfile.ZipFile(folder/'app.apk') as z:
            native={n:H.hashlib.sha256(z.read(n)).hexdigest() for n in z.namelist() if n.startswith('lib/')}
        receipt={'schema':'bkx-instrumentation-foundation-v1','source_sha':BIND['source_sha'],'source_tree':BIND['source_tree'],
                 'edition':edition,'abi':'x86_64','application_id':H.PACKAGE,'runner':H.RUNNER,
                 'build_verified':True,'device_qualified':False,'release_qualified':False,'parity_qualified':False,
                 'bclone_source_lock_sha256':H.sha(ROOT/'config/bclone-android-source.lock'),
                 'app_sha256':H.sha(folder/'app.apk'),'test_apk_sha256':H.sha(folder/'test.apk'),
                 'signing_certificate_sha256':'3'*64,'native_sha256':native}
        H.dump(folder/'pair.json',receipt)
        H.dump(folder/'producer.json',{'schema':'bkx-hosted-pair-v1',**BIND,'edition':edition,'abi':'x86_64',
                                      'pair_sha256':H.sha(folder/'pair.json'),'test_only':True,
                                      'toolchain_sha256':self.toolchain(folder/'toolchain')})
        return folder,receipt

    def execution(self,edition,campaign='foundation'):
        folder,r=self.pair(edition);out=self.evidence/edition;out.mkdir()
        installed={H.PACKAGE:r['app_sha256'],H.PACKAGE+'.test':r['test_apk_sha256']}
        state={'schema':'bkx-hosted-execution-v1',**BIND,'edition':edition,'abi':'x86_64','scope':'hosted-emulator-only','campaign':campaign,
               'physical_device_qualified':False,'release_qualified':False,'root_qualified':False,'live_provider_qualified':False,
               'status':'PASS','cleanup':True,'device':DEVICE,'installed_before':installed,'installed_after':installed,
               'verified_signers':{'app':r['signing_certificate_sha256'],'test':r['signing_certificate_sha256']},
               'pair_sha256':H.sha(folder/'pair.json'),'producer_sha256':H.sha(folder/'producer.json'),'tests':[]}
        for i,test in enumerate(H.campaign_roster(campaign)):
            f=out/f'test-{i+1}.txt';f.write_text(raw(test));state['tests'].append({'test_id':test,'exit_code':0,'output_sha256':H.sha(f),'output_truncated':False})
        H.dump(out/'execution.json',state)
        return folder,out,state

    def test_roster_in_source(self):
        src=(ROOT/'android/BKX.Android/app/src/androidTest/java/com/mikeyphw/bkx/android/embedded/NativeInstrumentationFoundationTest.kt').read_text()
        import re
        self.assertEqual(tuple(re.findall(r'@Test fun (\w+)\(',src)),H.METHODS)
        self.assertIn('digest(file.inputStream()).contentEquals',src)

    def test_exact_raw_success(self):
        for test in H.ROSTER:self.assertEqual(H.parse_instrumentation(raw(test),test)['passed'],1)

    def test_raw_refuses_failures_and_skips(self):
        test=H.ROSTER[0];good=raw(test)
        for code in (-1,-2,-3,-4,-5,2):
            with self.subTest(code=code),self.assertRaises(ValueError):H.parse_instrumentation(good.replace('STATUS_CODE: 0',f'STATUS_CODE: {code}'),test)

    def test_raw_refuses_missing_foreign_or_duplicate_tests(self):
        test=H.ROSTER[0];good=raw(test)
        for bad in ('OK (1 test)\nINSTRUMENTATION_CODE: -1\n',good.replace('numtests=1','numtests=2'),
                    good.replace('current=1','current=0'),good.replace(H.METHODS[0],H.METHODS[1]),
                    good.replace('STATUS_CODE: 0','STATUS_CODE: 1'),good+good,
                    good.replace('INSTRUMENTATION_STATUS_CODE: 1','INSTRUMENTATION_STATUS_CODE: 0'),
                    good.replace('class=','test='),good.replace('OK (1 test)','OK (0 tests)'),good.replace('INSTRUMENTATION_CODE: -1','')):
            with self.subTest(bad=bad[:90]),self.assertRaises(ValueError):H.parse_instrumentation(bad,test)

    def test_raw_refuses_abort_and_extra_terminal(self):
        good=raw(H.ROSTER[0])
        for bad in (good+'INSTRUMENTATION_ABORTED\n',good.replace('INSTRUMENTATION_RESULT: stream=','INSTRUMENTATION_RESULT: shortMsg=Process crashed.'),
                    good.replace('OK (1 test)','FAILURES!!!\nOK (1 test)'),good+'INSTRUMENTATION_CODE: -1\n',good+'extra\n',
                    good.replace('INSTRUMENTATION_RESULT: stream=','INSTRUMENTATION_RESULT: stream=\nINSTRUMENTATION_RESULT: stream=')):
            with self.assertRaises(ValueError):H.parse_instrumentation(bad,H.ROSTER[0])

    def test_pair_rejects_wrong_attempt_and_edition(self):
        folder,_=self.pair('lite')
        H.pair_receipt(folder,'lite',BIND)
        for bind,ed in (({**BIND,'run_attempt':'2'},'lite'),({**BIND,'source_tree':'f'*40},'lite'),(BIND,'embedded')):
            with self.assertRaises(ValueError):H.pair_receipt(folder,ed,bind)

    def test_apk_tamper(self):
        folder,_=self.pair('lite');(folder/'app.apk').write_bytes(b'changed')
        with self.assertRaises(ValueError):H.pair_receipt(folder,'lite',BIND)

    def test_toolchain_tamper(self):
        folder,_=self.pair('lite');(folder/'toolchain/go-version.txt').write_text('go version go1.23.2 linux/amd64\n')
        with self.assertRaises(ValueError):H.pair_receipt(folder,'lite',BIND)

    def test_native_member_identity(self):
        folder,r=self.pair('embedded');r['native_sha256']['lib/x86_64/libbkxgo.so']='a'*64
        H.dump(folder/'pair.json',r);p=H.load(folder/'producer.json');p['pair_sha256']=H.sha(folder/'pair.json');H.dump(folder/'producer.json',p)
        with self.assertRaises(ValueError):H.pair_receipt(folder,'embedded',BIND)

    def test_no_extra_or_symlink_artifacts(self):
        folder,_=self.pair('lite');(folder/'extra').write_text('extra')
        with self.assertRaises(ValueError):H.pair_receipt(folder,'lite',BIND)
        (folder/'extra').unlink();(folder/'test.apk').rename(self.root/'original.apk');(folder/'test.apk').symlink_to(self.root/'original.apk')
        with self.assertRaises(ValueError):H.pair_receipt(folder,'lite',BIND)

    def test_aggregate_complete(self):
        for edition in H.EDITIONS:self.execution(edition)
        out=self.root/'summary.json';H.aggregate(self.pairs,self.evidence,out,BIND);s=H.load(out)
        self.assertEqual(s['passed'],4);self.assertFalse(s['arm64_parity_qualified']);self.assertFalse(s['release_qualified'])

    def test_shared_runtime_mismatch(self):
        embedded,_=self.pair('embedded');lite,r=self.pair('lite')
        with zipfile.ZipFile(lite/'app.apk','w') as z:
            z.writestr('lib/x86_64/libbkxgo.so',b'different synthetic native library')
        r['native_sha256']['lib/x86_64/libbkxgo.so']=H.hashlib.sha256(b'different synthetic native library').hexdigest()
        r['app_sha256']=H.sha(lite/'app.apk');H.dump(lite/'pair.json',r)
        p=H.load(lite/'producer.json');p['pair_sha256']=H.sha(lite/'pair.json');H.dump(lite/'producer.json',p)
        H.pair_receipt(lite,'lite',BIND)
        with self.assertRaisesRegex(ValueError,'Shared Go runtime mismatch'):H.shared_pairs(self.pairs,BIND)

    def test_publish_exact_shared_pair(self):
        build=self.root/'build';receipts=self.root/'receipts';receipts.mkdir()
        for edition in H.EDITIONS:
            folder,_=self.pair(edition)
            for name,path in [('app.apk',build/f'outputs/apk/{edition}/debug/app-{edition}-debug.apk'),('test.apk',build/f'outputs/apk/androidTest/{edition}/debug/app-{edition}-debug-androidTest.apk')]:
                path.parent.mkdir(parents=True);path.write_bytes((folder/name).read_bytes())
            (receipts/f'{edition}.json').write_bytes((folder/'pair.json').read_bytes())
            for name in H.TOOLCHAIN_FILES:(receipts/name).write_bytes((folder/'toolchain'/name).read_bytes())
        out=self.root/'published';H.publish(build,receipts,out,BIND)
        H.shared_pairs(out,BIND)
        for edition in H.EDITIONS:
            self.assertEqual(H.sha(out/edition/'app.apk'),H.sha(self.pairs/edition/'app.apk'))
        with self.assertRaises(FileExistsError):H.publish(build,receipts,out,BIND)

    def test_aggregate_missing_edition(self):
        self.execution('lite');out=self.root/'summary.json'
        with self.assertRaises(ValueError):H.aggregate(self.pairs,self.evidence,out,BIND)
        self.assertFalse(out.exists())

    def test_verify_false_success_claim(self):
        folder,out,s=self.execution('lite');f=out/'test-1.txt';f.write_text(raw(H.ROSTER[0]).replace('STATUS_CODE: 0','STATUS_CODE: -4'))
        s['tests'][0]['output_sha256']=H.sha(f);H.dump(out/'execution.json',s)
        with self.assertRaises(ValueError):H.verify(folder,out,'lite',BIND)

    def test_verify_wrong_installed_cleanup_or_scope(self):
        folder,out,s=self.execution('embedded')
        for field,val in (('cleanup',False),('installed_after',{}),('verified_signers',{}),('root_qualified',True),('release_qualified',True),('run_attempt','2'),('device',{**DEVICE,'api':29}),('tests',s['tests'][:1]),('tests',[s['tests'][0]]*2)):
            H.dump(out/'execution.json',{**s,field:val})
            with self.subTest(field=field),self.assertRaises(ValueError):H.verify(folder,out,'embedded',BIND)

    def test_verify_raw_digest_mismatch(self):
        folder,out,_=self.execution('lite');(out/'test-1.txt').write_text(raw(H.ROSTER[0])+'\n')
        with self.assertRaises(ValueError):H.verify(folder,out,'lite',BIND)

    def test_duplicate_json_fields_refused(self):
        f=self.root/'duplicate.json';f.write_text('{"status":"FAIL","status":"PASS"}')
        with self.assertRaises(ValueError):H.load(f)

    def test_run_case_success_and_failed_test_cleanup(self):
        for edition,fail in (('lite',False),('embedded',True)):
            folder,r=self.pair(edition);out=self.evidence/edition;installed={};events=[]
            def fake_adb(*args,**kwargs):
                events.append(args)
                if args[0]=='install':
                    pkg=H.PACKAGE+('.test' if Path(args[-1]).name=='test.apk' else '')
                    installed[pkg]=r['test_apk_sha256' if pkg.endswith('.test') else 'app_sha256'];answer='Success\n'
                elif args[0]=='uninstall':installed.pop(args[1]);answer='Success\n'
                elif args[:4]==('shell','pm','list','instrumentation'):answer=f'instrumentation:{H.RUNNER} (target={H.PACKAGE})\n'
                elif args[:3]==('shell','am','instrument'):answer=raw(args[-2]);answer=answer.replace('STATUS_CODE: 0','STATUS_CODE: -2') if fail else answer
                else:raise AssertionError(args)
                return subprocess.CompletedProcess(args,0,answer,'')
            with patch.object(H,'pair_receipt',return_value=r),patch.object(H,'device',return_value=DEVICE),patch.object(H,'installed_path',side_effect=lambda p: '/fake/base.apk' if p in installed else None),patch.object(H,'installed_hash',side_effect=lambda p:installed[p]),patch.object(H,'adb',side_effect=fake_adb),patch.object(H,'failure_diagnostics'):
                if fail:
                    with self.assertRaises(ValueError):H.run_case(folder,out,edition,BIND,self.root)
                else:H.run_case(folder,out,edition,BIND,self.root)
            self.assertEqual(installed,{})
            self.assertEqual(H.load(out/'execution.json')['status'],'FAIL' if fail else 'PASS')
            self.assertTrue(H.load(out/'execution.json')['cleanup'])
            if fail:self.assertEqual(H.load(out/'execution.json')['failure_kind'],'instrumentation-result')
            self.assertEqual([e[1] for e in events if e[0]=='uninstall'],[H.PACKAGE+'.test',H.PACKAGE])
            if not fail:H.verify(folder,out,edition,BIND)

    def test_preexisting_production_app_refused_before_mutation(self):
        folder,r=self.pair('lite');out=self.evidence/'lite'
        with patch.object(H,'pair_receipt',return_value=r),patch.object(H,'device',return_value=DEVICE),patch.object(H,'installed_path',side_effect=lambda p:'/fake/base.apk' if p==H.PRODUCTION else None),patch.object(H,'adb') as adb:
            with self.assertRaises(ValueError):H.run_case(folder,out,'lite',BIND,self.root)
            adb.assert_not_called()

    def test_all_campaign_methods_exist_and_root_cases_are_separate(self):
        import re
        root = ROOT / 'android/BKX.Android/app/src/androidTest/java'
        self.assertEqual(len(H.STGUI13M_ROSTER), len(set(H.STGUI13M_ROSTER)))
        self.assertEqual(H.STGUI13M_ROSTER[:len(H.ROSTER)], H.ROSTER)
        self.assertFalse(set(H.STGUI13M_ROSTER) & set(H.PRIVILEGED_ROSTER))
        for test in (*H.STGUI13M_ROSTER, *H.PRIVILEGED_ROSTER):
            cls, name = test.split('#')
            source = (root / (cls.replace('.', '/') + '.kt')).read_text()
            self.assertRegex(source, r'@Test\s+fun\s+' + re.escape(name) + r'\(')
        for test in H.PRIVILEGED_ROSTER:
            with self.assertRaises(ValueError): H.parse_instrumentation(raw(test), test)
        with self.assertRaises(ValueError): H.campaign_roster('privileged')

    def test_extended_aggregate_and_cross_campaign_refusal(self):
        for edition in H.EDITIONS: self.execution(edition, 'stgui13m')
        out = self.root/'summary.json'
        H.aggregate(self.pairs,self.evidence,out,BIND,'stgui13m')
        summary = H.load(out)
        self.assertEqual(summary['campaign'],'stgui13m')
        self.assertEqual(summary['passed'],2*len(H.STGUI13M_ROSTER))
        self.assertFalse(summary['root_qualified'])
        with self.assertRaises(ValueError): H.aggregate(self.pairs,self.evidence,out,BIND,'foundation')

    def test_foundation_cannot_satisfy_extended_campaign(self):
        for edition in H.EDITIONS: self.execution(edition)
        out = self.root/'summary.json'
        with self.assertRaises(ValueError): H.aggregate(self.pairs,self.evidence,out,BIND,'stgui13m')
        self.assertFalse(out.exists())

    def test_extended_missing_middle_method_and_reordered_methods_refused(self):
        folder,out,state = self.execution('embedded','stgui13m')
        original = state['tests'][:]
        state['tests'][3],state['tests'][4] = state['tests'][4],state['tests'][3]
        H.dump(out/'execution.json',state)
        with self.assertRaises(ValueError): H.verify(folder,out,'embedded',BIND,'stgui13m')
        state['tests'] = original
        H.dump(out/'execution.json',state)
        (out/'test-4.txt').unlink()
        with self.assertRaises(ValueError): H.verify(folder,out,'embedded',BIND,'stgui13m')

    def test_extended_campaign_wrong_receipt_label_refused(self):
        folder,out,state = self.execution('lite','stgui13m')
        state['campaign'] = 'foundation'
        H.dump(out/'execution.json',state)
        with self.assertRaises(ValueError): H.verify(folder,out,'lite',BIND,'stgui13m')

    def test_workflow_shared_producer_and_guard(self):
        build=(ROOT/'.github/workflows/bkx-instrumentation-foundation.yml').read_text();workflow=(ROOT/'.github/workflows/bkx-hosted-instrumentation.yml').read_text()
        self.assertIn('workflow_call:',build);self.assertIn('hosted_x86_only: true',workflow)
        self.assertIn('uses: ./.github/workflows/bkx-instrumentation-foundation.yml',workflow)
        self.assertNotIn('assembleEmbeddedDebug',workflow)
        for marker in ('test -c /dev/kvm','-accel on','-wipe-data','api-level: 36','arch: x86_64','fail-fast: false','needs: [build, emulator]','test "$BUILD_RESULT" = success && test "$EMULATOR_RESULT" = success','bkx-hosted-pairs-${{ github.run_id }}-${{ github.run_attempt }}'):
            self.assertIn(marker,workflow)


if __name__=='__main__':unittest.main(verbosity=2)
