#!/usr/bin/env python3
"""IQ19–23 host-only adversarial fixtures; no actual Android is represented."""
import importlib.util
import hashlib
import json
from pathlib import Path
import re
import runpy
import subprocess
import tempfile
import unittest
from unittest.mock import patch
import zipfile

ROOT=Path(__file__).resolve().parents[1]
S=importlib.util.spec_from_file_location('bkx_device',ROOT/'scripts/bkx-device-instrumentation.py')
D=importlib.util.module_from_spec(S);S.loader.exec_module(D)
F=runpy.run_path(str(ROOT/'scripts/test-bkx-hosted-instrumentation.py'))
H=D.H; B=F['BIND']; raw=F['raw']
SERIAL='physical-fixture'; FIXTURE='bkx-iq-'+'a'*32

class DeviceContracts(unittest.TestCase):
    def setUp(self):
        f=F['HostedContracts']();f.setUp();self.addCleanup(f.doCleanups);self.f=f;self.root=f.root
        self.pairs=self.root/'arm';self.pairs.mkdir()

    def pair(self,edition='embedded'):
        folder=self.pairs/edition;folder.mkdir()
        header=b'\x7fELF\x02\x01'+bytes(12)+(183).to_bytes(2,'little')+b'fixture only'
        with zipfile.ZipFile(folder/'app.apk','w') as z:
            z.writestr('lib/arm64-v8a/libbkxgo.so',header)
            if edition=='embedded':
                z.writestr('lib/arm64-v8a/libbkxrclone_exec.so',header+b'bclone')
                z.writestr('assets/bkx-rclone-runtime.properties',b'fixture')
        with zipfile.ZipFile(folder/'test.apk','w') as z:z.writestr('classes.dex',b'fixture')
        with zipfile.ZipFile(folder/'app.apk') as z: native={n:hashlib.sha256(z.read(n)).hexdigest() for n in z.namelist() if n.startswith('lib/')}
        r={'schema':'bkx-instrumentation-foundation-v1','source_sha':B['source_sha'],'source_tree':B['source_tree'],
           'edition':edition,'abi':D.ABI,'application_id':D.PACKAGE,'runner':D.RUNNER,'build_verified':True,'device_qualified':False,'release_qualified':False,'parity_qualified':False,
           'bclone_source_lock_sha256':H.sha(ROOT/'config/bclone-android-source.lock'),'native_sha256':native,
           'app_sha256':H.sha(folder/'app.apk'),'test_apk_sha256':H.sha(folder/'test.apk'),'signing_certificate_sha256':'3'*64}
        H.dump(folder/'pair.json',r);H.dump(folder/'producer.json',{'schema':'bkx-arm64-device-pair-v1',**B,'edition':edition,'abi':D.ABI,
            'pair_sha256':H.sha(folder/'pair.json'),'toolchain_sha256':self.f.toolchain(folder/'toolchain'),'debug_only':True})
        return folder,r

    def pins(self,r):return {k:r[k] for k in ('app_sha256','test_apk_sha256','signing_certificate_sha256')}
    def plan(self,r,lane='physical',edition='embedded'):
        return D.plan_for(r,edition,B,self.pins(r),lane,SERIAL,FIXTURE if lane=='live-drive' else '')
    def update_pair(self,folder,r):
        H.dump(folder/'pair.json',r);p=H.load(folder/'producer.json');p['pair_sha256']=H.sha(folder/'pair.json');H.dump(folder/'producer.json',p)

    def test_arm_pair_and_wrong_run(self):
        folder,r=self.pair();self.assertEqual(D.check_pair(folder,'embedded',B),r)
        with self.assertRaises(ValueError):D.check_pair(folder,'embedded',{**B,'run_attempt':'2'})
        with self.assertRaises(ValueError):D.check_pair(folder,'lite',B)
        with self.assertRaises(ValueError):D.check_pair(folder,'embedded',{**B,'source_tree':'f'*40})

    def test_native_architecture_cannot_be_forged_by_matching_hash(self):
        folder,r=self.pair('lite');p=folder/'app.apk';header=b'\x7fELF\x02\x01'+bytes(12)+(62).to_bytes(2,'little')+b'wrong abi'
        with zipfile.ZipFile(p,'w') as z:z.writestr('lib/arm64-v8a/libbkxgo.so',header)
        r['app_sha256']=H.sha(p);r['native_sha256']['lib/arm64-v8a/libbkxgo.so']=hashlib.sha256(header).hexdigest();self.update_pair(folder,r)
        with self.assertRaisesRegex(ValueError,'not ARM64'):D.check_pair(folder,'lite',B)

    def test_pair_tamper_and_independent_full_validation(self):
        folder,r=self.pair();self.assertEqual(D.check_pair(folder,'embedded',B),r)
        with patch.dict(D.PAIR,{'verify':lambda _: {**r,'signing_certificate_sha256':'4'*64}}):
            with self.assertRaisesRegex(ValueError,'Independent APK'):D.check_pair(folder,'embedded',B,self.root)
        (folder/'test.apk').write_bytes(b'changed')
        with self.assertRaisesRegex(ValueError,'APK bytes'):D.check_pair(folder,'embedded',B)

    def test_separate_device_rosters_and_explicit_opt_in(self):
        _,r=self.pair();p=self.plan(r);root=self.plan(r,'privileged');live=self.plan(r,'live-drive')
        self.assertEqual(p['roster'],list(H.STGUI13M_ROSTER));self.assertEqual(len(root['roster']),4);self.assertEqual(live['roster'],[D.LIVE]);self.assertFalse(set(p['roster'])&set(root['roster']))
        self.assertNotIn(D.SKYBIND,D.ALL);self.assertNotIn(D.LIVE,H.MATRIX_TESTS)
        for test in D.ALL|{D.SKYBIND}:
            cls,name=test.split('#');src=(ROOT/'android/BKX.Android/app/src/androidTest/java'/(cls.replace('.','/')+'.kt')).read_text();self.assertRegex(src,r'@Test\s+fun\s+'+re.escape(name)+r'\(')
        for lane,edition,serial,fixture in [('physical','embedded','emulator-5554',''),('live-drive','lite',SERIAL,FIXTURE),('live-drive','embedded',SERIAL,'../personal'),('physical','embedded',SERIAL,FIXTURE),('privileged','embedded','local','')]:
            with self.assertRaises(ValueError):D.plan_for(r,edition,B,self.pins(r),lane,serial,fixture)
        with self.assertRaises(ValueError):D.plan_for(r,'embedded',B,{**self.pins(r),'app_sha256':'a'*64},'physical',SERIAL)

    def test_protected_existing_install_and_root_live_admission(self):
        _,r=self.pair();p=self.plan(r);expected=D.expected_installed(p)
        D.check_admission({},p,False);D.check_admission(expected,p,True)
        for v in ({D.PACKAGE:'a'*64},{D.PACKAGE:expected[D.PACKAGE]},{**expected,D.PACKAGE:'a'*64}):
            with self.assertRaises(ValueError):D.check_admission(v,p,True)
        with self.assertRaises(ValueError):D.check_admission(expected,p,False)
        for lane in ('privileged','live-drive'):
            with self.assertRaises(ValueError):D.check_admission({},self.plan(r,lane),True)
            D.check_admission(expected,self.plan(r,lane),True)

    def test_devtool_argv_no_build_or_device_mutation_bypass(self):
        _,r=self.pair();p=self.plan(r,'live-drive');argv=D.devtool_argv(self.root,p,SERIAL,D.LIVE,self.root/'report',Path('/bin/adb'))
        self.assertIn('--skip-build',argv);self.assertIn('--canonical',argv);self.assertIn('--keep-installed',argv);self.assertIn('--no-logcat-on-failure',argv);self.assertIn('bkxLiveDriveQualification=true',argv);self.assertIn('bkxDriveFixture='+FIXTURE,argv);self.assertNotIn('--cleanup-app',argv)
        with self.assertRaises(ValueError):D.devtool_argv(self.root,p,SERIAL,D.SKYBIND,self.root/'report',Path('/bin/adb'))

    def fixture_receipt(self,plan,test_id,app,test):
        ids={'intent_id':'1'*64,'plan_id':'2'*64,'artifact_pair_id':'3'*64,'device_lease_id':'4'*64}
        install={'serial':SERIAL,'returncode':0,'status':'passed'}
        payload={**ids,'status':'passed','failure_kind':'','destination_id':'android-device:'+SERIAL,'install_results':[install,install],
            'execution_result':{**install,'stdout':raw(test_id),'stderr':''},'evidence':{},'cleanup_results':[],'cleanup_authority':{},'snapshot_id':'5'*64,'snapshot_attachment_id':'','advanced_plan_id':'','advanced_child_id':''}
        rid=hashlib.sha256(json.dumps(payload,sort_keys=True,separators=(',',':'),ensure_ascii=False,default=str).encode('utf-8','surrogatepass')).hexdigest()
        receipt={'schema_version':1,'receipt_id':rid,**payload}
        report={**ids,'receipt_id':rid,'status':'passed','returncode':0,'passed':1,'executed':1,'failed':0,'skipped':0,'total':1,'device_serial':SERIAL,
                'runner':D.RUNNER,'target_package':D.PACKAGE,'test_package':D.PACKAGE+'.test','app_apk':str(app),'test_apk':str(test),'execution_snapshot_id':'5'*64,'cleanup_status':'skipped'}
        return report,receipt

    def test_exact_devtool_receipt_and_reject_zero_skip_wrong_pair(self):
        _,r=self.pair();p=self.plan(r,'privileged');tid=p['roster'][0];app=self.root/'app.apk';test=self.root/'test.apk';rp,rc=self.fixture_receipt(p,tid,app,test)
        self.assertIn('OK (1 test)',D.receipt_result(rp,rc,p,tid,SERIAL,app,test))
        for mutation in ({'skipped':1},{'passed':0},{'total':2},{'runner':'other'},{'app_apk':'different'},{'device_lease_id':''}):
            with self.assertRaises(ValueError):D.receipt_result({**rp,**mutation},rc,p,tid,SERIAL,app,test)
        with self.assertRaises(ValueError):D.receipt_result(rp,{**rc,'destination_id':'tampered'},p,tid,SERIAL,app,test)
        with self.assertRaises(ValueError):D.receipt_result(rp,rc,p,p['roster'][1],SERIAL,app,test)

    def test_review_rejects_missing_or_mutated_evidence(self):
        _,r=self.pair();p=self.plan(r,'live-drive');stage=self.root/'stage';stage.mkdir();out=stage/'evidence';out.mkdir();project=stage/'source';app=project/'app.apk';test=project/'test.apk'
        tid=D.LIVE;rp,rc=self.fixture_receipt(p,tid,app,test);rawtext=D.receipt_result(rp,rc,p,tid,SERIAL,app,test)
        H.dump(out/'devtool-1.json',rp);H.dump(out/'receipt-1.json',rc);(out/'test-1.txt').write_text(rawtext)
        expected=D.expected_installed(p);state={'schema':'bkx-device-execution-v1','plan_sha256':H.plan_digest(p),'device':{'serial_sha256':p['serial_sha256'],'api':36,'abi':D.ABI,'fingerprint_sha256':'f'*64},'status':'EXECUTED_REVIEW_REQUIRED','initial_installed':expected,'cleanup':'operator-retained-exact-debug-pair','release_qualified':False,
            'tests':[{'test_id':tid,'report_sha256':H.sha(out/'devtool-1.json'),'receipt_sha256':H.sha(out/'receipt-1.json'),'output_sha256':H.sha(out/'test-1.txt'),'installed_before':expected,'installed_after':expected,'receipt_id':rc['receipt_id']}]}
        H.dump(out/'execution.json',state)
        with patch.object(D,'verify_stage',return_value=(project,app,test)):
            result=D.review_execution(stage,p,SERIAL);self.assertEqual(result['passed'],1);self.assertFalse(result['device_qualified'])
            (out/'test-1.txt').write_text('OK (1 test)')
            with self.assertRaises(ValueError):D.review_execution(stage,p,SERIAL)
            (out/'test-1.txt').unlink()
            with self.assertRaises(ValueError):D.review_execution(stage,p,SERIAL)

    def test_skybind_scope_and_nonpromotion(self):
        good={'schema':'skybind-r1-bkx-device-acceptance-v1','state':'PASS_R1_BKX_LIVE_SOCKET_ACCEPTANCE_ONLY','receipt':'/data/adb/skybind/r1-bkx-acceptance/r1-bkx-'+'f'*32+'.json','captured_utc':'2026-12-15T00:00:00.123456789Z','socket_peer_attested':True,'instrumentation_terminal_pass':True,'bkx_negative_socket_qualified':True,'external_provider_qualified':False,'release_qualified':False,'cases':{name:{'state':'PASS','evidence':'bkx_installed_app_abstract_unix_socket'} for name in D.SKYBIND_CASES}}
        review=D.skybind_receipt_review(good);self.assertEqual(review['cases'],12);self.assertFalse(review['device_qualified'])
        for bad in ({**good,'state':'PASS'},{**good,'external_provider_qualified':True},{**good,'socket_peer_attested':False},{**good,'cases':{'no_token':good['cases']['no_token']}}):
            with self.assertRaises(ValueError):D.skybind_receipt_review(bad)
        result=D.reconciliation(B['source_sha'],B['source_tree'],skybind=[review]);self.assertEqual(result['stgui13n'],'BLOCKED');self.assertFalse(result['ready_for_delivery']);self.assertEqual(result['gates']['hosted_extended'],'NOT_RUN')

    def test_reconciliation_rejects_wrong_source_and_mixed_edition_pair(self):
        _,r=self.pair();base={**B,'edition':'embedded','lane':'physical','status':'EVIDENCE_CONSISTENT_REVIEW_REQUIRED','passed':len(H.STGUI13M_ROSTER),'failed':0,'skipped':0,**self.pins(r)}
        q={**base,'lane':'privileged','passed':len(H.PRIVILEGED_ROSTER),'app_sha256':'b'*64}
        with self.assertRaises(ValueError):D.reconciliation(B['source_sha'],B['source_tree'],devices=[base,q])
        with self.assertRaises(ValueError):D.reconciliation('a'*40,B['source_tree'],devices=[base])
        with self.assertRaises(ValueError):D.reconciliation(B['source_sha'],B['source_tree'],devices=[base,base])

    def test_stage_worktree_exact_and_ambiguous_apk_rejected(self):
        folder,r=self.pair();repo=self.root/'git';repo.mkdir()
        def git(*args):return subprocess.check_output(['git','-C',str(repo),*args],text=True).strip()
        git('init','-q');git('config','user.name','fixture');git('config','user.email','fixture@example.invalid');(repo/'android/BKX.Android').mkdir(parents=True);(repo/'android/BKX.Android/settings.gradle.kts').write_text('fixture')
        (repo/'.gitignore').write_text('**/build/\n**/.devtool/\n');git('add','.');git('commit','-qm','fixture');bind={**B,'source_sha':git('rev-parse','HEAD'),'source_tree':git('rev-parse','HEAD^{tree}')};p=D.plan_for(r,'embedded',bind,self.pins(r),'physical',SERIAL);stage=self.root/'stage'
        with patch.object(D,'ROOT',repo):
            D.stage(folder,'embedded',stage,p);project,app,test=D.verify_stage(stage,p);self.assertEqual(H.sha(app),r['app_sha256']);self.assertIn('embeddeddebug',app.name)
            extra=app.parent/'other.apk';extra.write_bytes(b'bad')
            with self.assertRaises(ValueError):D.verify_stage(stage,p)
            extra.unlink();app.chmod(0o600);app.write_bytes(b'changed')
            with self.assertRaises(ValueError):D.verify_stage(stage,p)

if __name__=='__main__':unittest.main(verbosity=2)
