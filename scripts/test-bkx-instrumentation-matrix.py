#!/usr/bin/env python3
"""IQ15–18 host contract fixtures. No Android execution is claimed."""
import re
import runpy
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

ROOT=Path(__file__).resolve().parents[1]
prior=runpy.run_path(str(ROOT/'scripts/test-bkx-hosted-instrumentation.py'))
H=prior['H']; BIND=prior['BIND']; DEVICE=prior['DEVICE']; raw=prior['raw']


class MatrixContracts(unittest.TestCase):
    def setUp(self):
        fixture=prior['HostedContracts']()
        fixture.setUp()
        self.addCleanup(fixture.doCleanups)
        self.fixture=fixture; self.root=fixture.root
        self.pairs=fixture.pairs; self.evidence=fixture.evidence
        self.plan=H.matrix_plan('extended','',BIND)

    def test_full_matrix_exact_partition_and_source_methods(self):
        self.assertEqual(len(self.plan['cases']),26)
        for edition in H.EDITIONS:
            for api in (29,36):
                tests=[t for c in self.plan['cases'] if c['edition']==edition and c['api']==api and c['profile']=='standard' and '-standard-' in c['id'] for t in c['roster'][1:]]
                self.assertEqual(len(tests),len(set(tests)))
                self.assertEqual(len(tests),28)
                self.assertEqual(tests[:len(H.STGUI13M_ROSTER)],list(H.STGUI13M_ROSTER))
                self.assertEqual(tests[-2:],list(H.RESTART_ROSTER))
        for c in self.plan['cases']:
            self.assertEqual(c['roster'][0],H.CONFIG_TEST)
            self.assertFalse(set(c['roster'])&set(H.PRIVILEGED_ROSTER))
            if H.RESTART_ROSTER[0] in c['roster']:
                i=c['roster'].index(H.RESTART_ROSTER[0]); self.assertEqual(c['roster'][i+1],H.RESTART_ROSTER[1])
        for test in H.MATRIX_TESTS:
            cls,name=test.split('#')
            src=(ROOT/'android/BKX.Android/app/src/androidTest/java'/(cls.replace('.','/')+'.kt')).read_text()
            self.assertRegex(src,r'@Test\s+fun\s+'+re.escape(name)+r'\(')
        self.assertEqual(sum(len(c['roster']) for c in self.plan['cases']),198)

    def test_unknown_base_fails_broad_even_fast(self):
        for mode in ('auto','fast'):
            self.assertEqual(H.matrix_plan(mode,'',BIND)['impact']['selected'],'extended')
        with self.assertRaises(ValueError): H.matrix_plan('auto','main',BIND)
        with self.assertRaises(ValueError): H.select_case(self.plan,'unknown')

    def test_real_git_impact(self):
        repo=self.root/'git';repo.mkdir()
        def git(*args):return subprocess.check_output(['git','-C',str(repo),*args],text=True).strip()
        git('init','-q');git('config','user.email','fixture@example.invalid');git('config','user.name','fixture')
        doc=repo/next(iter(H.DOC_ONLY));doc.parent.mkdir(parents=True);doc.write_text('before')
        (repo/'go.mod').write_text('before');git('add','.');git('commit','-qm','base');base=git('rev-parse','HEAD')
        doc.write_text('after');git('commit','-qam','docs');dochead=git('rev-parse','HEAD')
        with patch.object(H,'ROOT',repo):
            plan=H.matrix_plan('auto',base,{**BIND,'source_sha':dochead})
            self.assertEqual(plan['impact']['selected'],'fast');self.assertEqual(len(plan['cases']),8)
            self.assertEqual(sum(len(c['roster']) for c in plan['cases']),64)
            self.assertEqual(H.impact('fast',dochead,{**BIND,'source_sha':dochead})['selected'],'extended')
            (repo/'go.mod').write_text('changed');git('commit','-qam','code')
            self.assertEqual(H.impact('fast',base,{**BIND,'source_sha':git('rev-parse','HEAD')})['selected'],'extended')
            git('reset','--hard',dochead);doc.unlink();doc.symlink_to('../../go.mod');git('add','.');git('commit','-qm','symlink')
            self.assertEqual(H.impact('fast',base,{**BIND,'source_sha':git('rev-parse','HEAD')})['selected'],'extended')
            self.assertEqual(H.impact('auto','f'*40,{**BIND,'source_sha':dochead})['selected'],'extended')

    def synthetic_case(self,case):
        edition=case['edition']; folder=self.pairs/edition
        r=H.load(folder/'pair.json') if folder.exists() else self.fixture.pair(edition)[1]
        out=self.evidence/case['id'];out.mkdir()
        installed={H.PACKAGE:r['app_sha256'],H.PACKAGE+'.test':r['test_apk_sha256']}
        state={'schema':'bkx-hosted-execution-v1',**BIND,'edition':edition,'abi':'x86_64','scope':'hosted-emulator-only','campaign':'stgui13m',
               'physical_device_qualified':False,'release_qualified':False,'root_qualified':False,'live_provider_qualified':False,
               'status':'PASS','cleanup':True,'device':{**DEVICE,'api':case['api']},'installed_before':installed,'installed_after':installed,
               'verified_signers':{'app':r['signing_certificate_sha256'],'test':r['signing_certificate_sha256']},
               'pair_sha256':H.sha(folder/'pair.json'),'producer_sha256':H.sha(folder/'producer.json'),'tests':[],
               'matrix_case':case,'profile_before':H.PROFILES[case['profile']],'profile_after':H.PROFILES[case['profile']]}
        for i,test in enumerate(case['roster'],1):
            f=out/f'test-{i}.txt';f.write_text(raw(test))
            entry={'test_id':test,'exit_code':0,'output_sha256':H.sha(f),'output_truncated':False,'wall_ns':500000000,'runner_us':400000,'rotation_reasserted':False}
            if test in H.METRICS:
                m=out/f'metrics-{i}.json';H.dump(m,{'nonce':H.nonce_for(case,test),'metrics':{k:42 for k in H.METRICS[test]}})
                entry['metrics_sha256']=H.sha(m)
            state['tests'].append(entry)
        if H.RESTART_ROSTER[1] in case['roster']:
            state['restart_absence_samples']=2
            state['restart_storage_before']={'record':'a'*64,'metadata':'b'*64}
            state['restart_storage_after']=dict(state['restart_storage_before'])
        H.dump(out/'execution.json',state)
        return folder,out,state

    def test_complete_aggregate_and_missing_case(self):
        for c in self.plan['cases']:self.synthetic_case(H.select_case(self.plan,c['id']))
        output=self.root/'summary.json';H.matrix_aggregate(self.pairs,self.evidence,output,BIND,self.plan)
        data=H.load(output)
        self.assertEqual(data['passed'],198);self.assertEqual(len(data['cases']),26)
        repeated=[g for g in data['performance_baselines'] if g['status']=='BASELINE_SAMPLES']
        self.assertEqual(len(repeated),6)
        self.assertTrue(all(g['sample_count']==3 and g['profile']=='standard' and g['api']==36 for g in repeated))
        self.assertFalse(data['root_qualified']);self.assertFalse(data['arm64_parity_qualified'])
        self.assertEqual(data['performance_scope'],'observations-only-no-regression-thresholds')
        p=self.evidence/self.plan['cases'][0]['id'];p.rename(self.root/'missing')
        with self.assertRaises(ValueError):H.matrix_aggregate(self.pairs,self.evidence,output,BIND,self.plan)
        self.assertEqual(H.load(output)['status'],'NOT_QUALIFIED')

    def test_cross_case_and_stale_attempt_refused(self):
        case=H.select_case(self.plan,self.plan['cases'][0]['id']);folder,out,state=self.synthetic_case(case)
        H.verify(folder,out,case['edition'],BIND,'stgui13m',case)
        for changed in ({**case,'api':29},{**case,'profile':'dark'},{**case,'plan_sha256':'b'*64}):
            with self.assertRaises(ValueError):H.verify(folder,out,case['edition'],BIND,'stgui13m',changed)
        with self.assertRaises(ValueError):H.verify(folder,out,case['edition'],{**BIND,'run_attempt':'2'},'stgui13m',case)
        with self.assertRaises(ValueError):H.verify(folder,out,case['edition'],BIND,'stgui13m')
        state['profile_after']={**state['profile_after'],'font':'2.0'};H.dump(out/'execution.json',state)
        with self.assertRaises(ValueError):H.verify(folder,out,case['edition'],BIND,'stgui13m',case)

    def test_metric_missing_tampered_nonce_and_nonfinite(self):
        case=H.select_case(self.plan,self.plan['cases'][0]['id']);folder,out,state=self.synthetic_case(case)
        i=next(i for i,t in enumerate(case['roster'],1) if t in H.METRICS);test=case['roster'][i-1];m=out/f'metrics-{i}.json';original=m.read_bytes()
        for mutate in (lambda d:d.update(nonce='a'*64),lambda d:d['metrics'].update(first_page_ns=-1),lambda d:d['metrics'].update(first_page_ns=True),lambda d:d['metrics'].update(extra=42)):
            m.write_bytes(original);d=H.load(m);mutate(d);H.dump(m,d);state['tests'][i-1]['metrics_sha256']=H.sha(m);H.dump(out/'execution.json',state)
            with self.assertRaises(ValueError):H.verify(folder,out,case['edition'],BIND,'stgui13m',case)
        m.unlink()
        with self.assertRaises(ValueError):H.verify(folder,out,case['edition'],BIND,'stgui13m',case)

    def test_raw_time_and_scope(self):
        self.assertEqual(H.runner_time(raw(H.CONFIG_TEST)),400000)
        for value in ('-1','NaN','1e3','181','0.0000001','999999999999999999999'):
            with self.assertRaises(ValueError):H.runner_time(raw(H.CONFIG_TEST).replace('0.4',value))
        with self.assertRaises(ValueError):H.runner_time(raw(H.CONFIG_TEST).replace('Time: 0.4','Time: 0.4\nTime: 0.5'))
        with self.assertRaises(ValueError):H.parse_instrumentation(raw(H.PRIVILEGED_ROSTER[0]),H.PRIVILEGED_ROSTER[0])

    def test_profile_readback_refuses_mismatch(self):
        responses={('wm','size'):'Physical size: 1080x2400\nOverride size: 640x1440',('wm','density'):'Override density: 320',
            ('settings','get','system','font_scale'):'1.6',('settings','get','system','accelerometer_rotation'):'0',
            ('settings','get','system','user_rotation'):'0',('wm','user-rotation'):'lock 0',('cmd','uimode','night'):'Night mode: no'}
        def fake(*args,**kw):return subprocess.CompletedProcess(args,0,responses[args[1:]],'')
        with patch.object(H,'adb',side_effect=fake):
            self.assertEqual(H.profile_observation('compact'),H.PROFILES['compact'])
            responses[('settings','get','system','font_scale')]='1.0'
            with self.assertRaises(ValueError):H.profile_observation('compact')

    def test_profile_convergence_and_transport_refusal(self):
        ok=H.PROFILES['standard']; mismatch=H.ProfileMismatch('Theme readback mismatch')
        with patch.object(H,'profile_observation',side_effect=[mismatch,ok,mismatch,ok,ok]),patch.object(H.time,'sleep'),patch.object(H,'request_profile_lock') as lock:
            self.assertEqual(H.settle_profile('standard',36,reassert=True),ok)
            lock.assert_not_called()
        with patch.object(H,'profile_observation',side_effect=[mismatch]*10+[ok,ok]),patch.object(H.time,'sleep'),patch.object(H,'request_profile_lock') as lock:
            self.assertEqual(H.settle_profile('standard',36,reassert=True),ok)
            lock.assert_called_once_with('standard',36)
        with patch.object(H,'profile_observation',side_effect=mismatch),patch.object(H.time,'sleep'),patch.object(H,'request_profile_lock') as lock:
            with self.assertRaises(H.ProfileMismatch):H.settle_profile('standard',36)
            lock.assert_not_called()
        with patch.object(H,'profile_observation',side_effect=ValueError('ADB failed')) as obs,patch.object(H,'request_profile_lock') as lock:
            with self.assertRaisesRegex(ValueError,'ADB failed'):H.settle_profile('standard',36,reassert=True)
            self.assertEqual(obs.call_count,1);lock.assert_not_called()

    def test_process_absence_requires_two_clean_consecutive_samples(self):
        def result(rc,stdout='',stderr=''):return subprocess.CompletedProcess([],rc,stdout,stderr)
        with patch.object(H,'adb',side_effect=[result(1),result(0,'123'),result(1),result(1)]),patch.object(H.time,'sleep'):
            self.assertEqual(H.await_process_absence(),2)
        for bad in (result(1,'','device offline'),result(2),result(0,'oops'),result(1,'123')):
            with patch.object(H,'adb',return_value=bad),patch.object(H.time,'sleep'),self.assertRaises(ValueError):H.await_process_absence()
        with patch.object(H,'adb',return_value=result(0,'123')),patch.object(H.time,'sleep'),self.assertRaisesRegex(ValueError,'stably absent'):
            H.await_process_absence()
        case=H.select_case(self.plan,'lite-api29-standard-4');folder,out,state=self.synthetic_case(case)
        H.verify(folder,out,'lite',BIND,'stgui13m',case)
        for value in (None,True,1,3):
            state['restart_absence_samples']=value;H.dump(out/'execution.json',state)
            with self.assertRaises(ValueError):H.verify(folder,out,'lite',BIND,'stgui13m',case)

    def test_rotation_session_boundary_repairs_only_known_landscape_restoration(self):
        cfg=H.PROFILES['landscape']; changed=H.RotationMismatch('Rotation readback mismatch')
        with patch.object(H,'settle_profile',side_effect=[changed,cfg]),patch.object(H,'profile_observation',side_effect=changed),patch.object(H,'request_rotation_lock') as lock:
            self.assertTrue(H.restore_profile_after_session('landscape',36))
            lock.assert_called_once_with('landscape',36)
        with patch.object(H,'settle_profile',return_value=cfg),patch.object(H,'request_rotation_lock') as lock:
            self.assertFalse(H.restore_profile_after_session('landscape',36));lock.assert_not_called()
        for profile,error in (('standard',changed),('landscape',H.ProfileMismatch('Font readback mismatch')),('landscape',ValueError('ADB failed'))):
            with patch.object(H,'settle_profile',side_effect=error),patch.object(H,'request_rotation_lock') as lock:
                with self.assertRaises(ValueError):H.restore_profile_after_session(profile,36)
                lock.assert_not_called()
        with patch.object(H,'settle_profile',side_effect=changed),patch.object(H,'profile_observation',side_effect=H.ProfileMismatch('Theme readback mismatch')),patch.object(H,'request_rotation_lock') as lock:
            with self.assertRaises(H.ProfileMismatch):H.restore_profile_after_session('landscape',36)
            lock.assert_not_called()
        with patch.object(H,'settle_profile',side_effect=changed),patch.object(H,'profile_observation',side_effect=changed),patch.object(H,'request_rotation_lock') as lock:
            with self.assertRaises(H.RotationMismatch):H.restore_profile_after_session('landscape',36)
            lock.assert_called_once_with('landscape',36)
        # Rotation-only mutations are restricted to exact requested settings.
        with patch.object(H,'adb') as adb:
            H.request_rotation_lock('landscape',36)
            self.assertEqual([c.args for c in adb.call_args_list],[('shell','settings','put','system','accelerometer_rotation','0'),('shell','settings','put','system','user_rotation','1'),('shell','wm','user-rotation','lock','1')])

    def test_restart_storage_hashes_and_receipt_refuse_drift(self):
        def fake(*args,**kw):
            self.assertEqual(args[:4],('shell','run-as',H.PACKAGE,'sha256sum'))
            return subprocess.CompletedProcess(args,0,'a'*64+'  '+args[-1]+'\n','')
        with patch.object(H,'adb',side_effect=fake):
            witness=H.restart_storage_witness()
            self.assertEqual(witness,{'record':'a'*64,'metadata':'a'*64})
        for bad in ('a'*64+'  wrong','bad','a'*64+'  shared_prefs/bkx-iq-process-restart.xml\nextra'):
            with patch.object(H,'adb',return_value=subprocess.CompletedProcess([],0,bad,'')),self.assertRaises(ValueError):H.restart_storage_witness()
        for bad in (None,{}, {'record':'a'*64,'metadata':'c'*64}, {'record':'a'*64,'metadata':True}):
            with self.assertRaises(ValueError):H.verify_restart_storage(witness,bad)
        case=H.select_case(self.plan,'lite-api29-standard-4');folder,out,state=self.synthetic_case(case)
        H.verify(folder,out,'lite',BIND,'stgui13m',case)
        state['restart_storage_after']['record']='c'*64;H.dump(out/'execution.json',state)
        with self.assertRaises(ValueError):H.verify(folder,out,'lite',BIND,'stgui13m',case)
        state['restart_storage_after']=dict(state['restart_storage_before']);state['tests'][0]['rotation_reasserted']=True;H.dump(out/'execution.json',state)
        with self.assertRaises(ValueError):H.verify(folder,out,'lite',BIND,'stgui13m',case)

    def test_runner_matrix_metrics_restart_and_cleanup(self):
        for id in ('embedded-api36-standard-1','lite-api29-standard-4'):
            case=H.select_case(self.plan,id);edition=case['edition']
            folder,r=self.fixture.pair(edition);out=self.evidence/id;installed={};events=[];measurement={}
            def fake_adb(*args,**kwargs):
                events.append(args)
                if args[0]=='install':
                    pkg=H.PACKAGE+('.test' if Path(args[-1]).name=='test.apk' else '')
                    installed[pkg]=r['test_apk_sha256' if pkg.endswith('.test') else 'app_sha256'];answer='Success\n'
                elif args[0]=='uninstall':installed.pop(args[1]);answer='Success\n'
                elif args[:4]==('shell','pm','list','instrumentation'):answer=f'instrumentation:{H.RUNNER} (target={H.PACKAGE})\n'
                elif args[:3]==('shell','am','instrument'):
                    test=args[args.index('class')+1];answer=raw(test)
                    self.assertEqual(args[args.index('bkxIqApi')+1],str(case['api']))
                    self.assertEqual(args[args.index('bkxIqProfile')+1],case['profile'])
                    if test in H.METRICS:
                        measurement.clear();measurement.update(nonce=args[args.index('bkxIqNonce')+1],metrics={k:42 for k in H.METRICS[test]})
                    if test in H.RESTART_ROSTER:
                        self.assertEqual(args[args.index('bkxIqRestartNonce')+1],H.nonce_for(case,'picker-process-restart'))
                elif args[:3]==('shell','am','force-stop'):
                    self.assertEqual(args[-1],H.PACKAGE);answer=''
                elif args==('shell','pidof',H.PACKAGE):return subprocess.CompletedProcess(args,1,'','')
                elif args[:4]==('shell','run-as',H.PACKAGE,'sha256sum'):answer='a'*64+'  '+args[-1]+'\n'
                elif args[:3]==('shell','run-as',H.PACKAGE):measurement.clear();answer=''
                elif args[:3]==('exec-out','run-as',H.PACKAGE):answer=H.json.dumps(measurement)
                else:raise AssertionError(args)
                return subprocess.CompletedProcess(args,0,answer,'')
            with patch.object(H,'pair_receipt',return_value=r),patch.object(H,'device',return_value={**DEVICE,'api':case['api']}),patch.object(H,'installed_path',side_effect=lambda p:'/fake/base.apk' if p in installed else None),patch.object(H,'installed_hash',side_effect=lambda p:installed[p]),patch.object(H,'adb',side_effect=fake_adb),patch.object(H,'configure_profile',return_value=H.PROFILES[case['profile']]),patch.object(H,'profile_observation',return_value=H.PROFILES[case['profile']]),patch.object(H,'request_profile_lock'),patch.object(H.time,'sleep'):
                H.run_case(folder,out,edition,BIND,self.root,'stgui13m',case)
            self.assertEqual(installed,{})
            H.verify(folder,out,edition,BIND,'stgui13m',case)
            if H.RESTART_ROSTER[1] in case['roster']:
                stop=events.index(('shell','am','force-stop',H.PACKAGE))
                prep=next(i for i,e in enumerate(events) if H.RESTART_ROSTER[0] in e)
                verify=next(i for i,e in enumerate(events) if H.RESTART_ROSTER[1] in e)
                self.assertLess(prep,stop);self.assertLess(stop,verify)
                self.assertEqual(events[stop+1:stop+3],[('shell','pidof',H.PACKAGE)]*2)
                reads=[i for i,e in enumerate(events) if e[:4]==('shell','run-as',H.PACKAGE,'sha256sum')]
                self.assertEqual(len(reads),4)
                self.assertTrue(prep<reads[0]<reads[1]<stop<reads[2]<reads[3]<verify)

    def test_baseline_never_combines_distinct_system_images(self):
        for c in self.plan['cases']:
            case=H.select_case(self.plan,c['id']);_,out,state=self.synthetic_case(case)
            if '-performance-3' in c['id']:
                state['device']['fingerprint']='fixture/other-image';H.dump(out/'execution.json',state)
        output=self.root/'summary.json';H.matrix_aggregate(self.pairs,self.evidence,output,BIND,self.plan)
        self.assertFalse(any(g['status']=='BASELINE_SAMPLES' for g in H.load(output)['performance_baselines']))

    def test_workflow_contract(self):
        s=(ROOT/'.github/workflows/bkx-instrumentation-matrix.yml').read_text()
        for marker in ('fetch-depth: 0','needs: [plan, build]','max-parallel: 6','fail-fast: false','BKX_MATRIX_PLAN_SHA256','matrix-aggregate','-accel on','-wipe-data','test "$PLAN_RESULT" = success && test "$BUILD_RESULT" = success && test "$EMULATOR_RESULT" = success','bkx-hosted-pairs-${{ github.run_id }}-${{ github.run_attempt }}'):
            self.assertIn(marker,s)
        self.assertNotIn('assembleEmbeddedDebug',s)


if __name__=='__main__':unittest.main(verbosity=2)
