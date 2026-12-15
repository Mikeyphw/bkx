#!/usr/bin/env python3
"""IQ19–23: source-bound ARM64 handoff; Devtool owns all device mutation.

No Gradle on device, no release authority, no automatic uninstall, no root or
account provisioning. Authenticated Actions download is an operator prerequisite;
local hashes bind the supplied artifact, not its remote origin.
"""
from __future__ import annotations
import argparse
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import runpy
from types import SimpleNamespace
import zipfile

ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location('bkx_hosted', ROOT/'scripts/bkx-hosted-instrumentation.py')
H = importlib.util.module_from_spec(SPEC); SPEC.loader.exec_module(H)
PAIR = H.PAIR
PACKAGE = PAIR['PACKAGE']
RUNNER = PACKAGE+'.test/'+PAIR['RUNNER']
ABI = 'arm64-v8a'
# Reviewed canonical Devtool interface; a new revision requires compatibility review.
DEVTOOL_SHA = '35cbfb5e9abeb48f12c947e3feeb806ca69d266a'
LIVE = H.DIRECTORY_CLASS+'#liveManagedDriveCancellationAndBackupIsolation'
# The Skybind test must be started by the existing root coordinator, not by
# Devtool's generic am instrument invocation. It is separately reconciled.
SKYBIND = 'com.mikeyphw.bkx.android.r1.SkybindR1LiveBrokerAcceptanceTest#oneOperatorSessionAllBKXLiveSocketCases'
ROSTERS = {'physical': H.STGUI13M_ROSTER, 'privileged': H.PRIVILEGED_ROSTER, 'live-drive': (LIVE,)}
ALL = set().union(*ROSTERS.values())
HEX64 = re.compile(r'[0-9a-f]{64}')
HEX40 = re.compile(r'[0-9a-f]{40}')
MAX_APK = 512*1024*1024
MAX_PRIVATE = 8*1024*1024
require, sha, load, dump, regular, command = H.require, H.sha, H.load, H.dump, H.regular, H.command


def clean_source():
    require(not command('git','-C',ROOT,'status','--porcelain','--untracked-files=normal').stdout.strip(),'Source must be clean')
    return command('git','-C',ROOT,'rev-parse','HEAD').stdout.strip(),command('git','-C',ROOT,'rev-parse','HEAD^{tree}').stdout.strip()


def source_binding(run, attempt):
    source, tree = clean_source()
    require(all(re.fullmatch('[1-9][0-9]*',v) for v in (run,attempt)), 'Invalid hosted run/attempt')
    return {'repository':'Mikeyphw/bkx','source_sha':source,'source_tree':tree,'run_id':run,'run_attempt':attempt}


def check_pair(folder, edition, bind, tools=None):
    H.exact_members(folder, ('app.apk','test.apk','pair.json','producer.json','toolchain'))
    r,p=load(folder/'pair.json'),load(folder/'producer.json')
    expected={'schema':'bkx-instrumentation-foundation-v1','source_sha':bind['source_sha'],'source_tree':bind['source_tree'],
              'edition':edition,'abi':ABI,'application_id':PACKAGE,'runner':RUNNER,'build_verified':True,
              'device_qualified':False,'release_qualified':False,'parity_qualified':False,
              'bclone_source_lock_sha256':sha(ROOT/'config/bclone-android-source.lock')}
    require(all(r.get(k)==v for k,v in expected.items()),'ARM64 pair identity mismatch')
    require(p=={'schema':'bkx-arm64-device-pair-v1',**bind,'edition':edition,'abi':ABI,
                'pair_sha256':sha(folder/'pair.json'),'toolchain_sha256':H.toolchain(folder/'toolchain'),
                'debug_only':True},'Producer mismatch')
    require(HEX64.fullmatch(r.get('signing_certificate_sha256','')),'Invalid signer')
    for name,key in (('app.apk','app_sha256'),('test.apk','test_apk_sha256')):
        require(sha(regular(folder/name,MAX_APK))==r.get(key),'APK bytes differ')
    with zipfile.ZipFile(folder/'app.apk') as z:
        names,_,_=PAIR['members'](z,edition,ABI)
        native={}
        for name in names:
            require(20<=z.getinfo(name).file_size<=PAIR['MAX_NATIVE'],'Native size outside bounds')
            h=hashlib.sha256()
            with z.open(name) as stream:
                header=stream.read(20)
                require(header[:6]==b'\x7fELF\x02\x01' and int.from_bytes(header[18:20],'little')==183,'Native member is not ARM64 ELF')
                h.update(header)
                for chunk in iter(lambda:stream.read(1<<20),b''):h.update(chunk)
            native[name]=h.hexdigest()
        require(native==r.get('native_sha256'),'Native bytes differ')
    if tools is not None:
        # Independent full verification, not a producer PASS label. Requires
        # host-runnable aapt/apksigner and go version -m, not Gradle or NDK.
        fresh=PAIR['verify'](SimpleNamespace(app=folder/'app.apk',test=folder/'test.apk',abi=ABI,
            edition=edition,source=bind['source_sha'],aapt=str(tools/'aapt'),apksigner=str(tools/'apksigner'),generated=None))
        require(fresh==r,'Independent APK validation differs from producer')
    return r


def publish(build, receipts, out, bind):
    H.new_dir(out)
    for edition in H.EDITIONS:
        dest=out/edition; dest.mkdir()
        for src,name in ((build/f'outputs/apk/{edition}/debug/app-{edition}-debug.apk','app.apk'),
                         (build/f'outputs/apk/androidTest/{edition}/debug/app-{edition}-debug-androidTest.apk','test.apk'),
                         (receipts/f'{edition}.json','pair.json')):
            shutil.copyfile(regular(src,MAX_APK),dest/name)
        (dest/'toolchain').mkdir()
        for name in H.TOOLCHAIN_FILES:shutil.copyfile(regular(receipts/name,65536),dest/'toolchain'/name)
        dump(dest/'producer.json',{'schema':'bkx-arm64-device-pair-v1',**bind,'edition':edition,'abi':ABI,
            'pair_sha256':sha(dest/'pair.json'),'toolchain_sha256':H.toolchain(dest/'toolchain'),'debug_only':True})
    rows=[check_pair(out/e,e,bind) for e in H.EDITIONS]
    require(rows[0]['app_sha256']!=rows[1]['app_sha256'] and rows[0]['signing_certificate_sha256']==rows[1]['signing_certificate_sha256'],'Shared ARM64 producer identity mismatch')
    require(rows[0]['native_sha256']['lib/arm64-v8a/libbkxgo.so']==rows[1]['native_sha256']['lib/arm64-v8a/libbkxgo.so'],'Shared ARM64 Go runtime mismatch')


def plan_for(pair, edition, bind, pins, lane, serial, drive_fixture=''):
    require(edition in H.EDITIONS and lane in ROSTERS,'Unsupported device campaign')
    require(re.fullmatch(r'[A-Za-z0-9._:-]{1,128}',serial) and not serial.startswith('emulator-') and serial!='local','Explicit physical ADB serial required')
    require(lane!='live-drive' or edition=='embedded','Live managed Drive requires Embedded')
    require(bool(drive_fixture)==(lane=='live-drive') and (not drive_fixture or re.fullmatch(r'bkx-iq-[a-f0-9]{32}',drive_fixture)),'Dedicated synthetic Drive fixture required only for live lane')
    for key in ('app_sha256','test_apk_sha256','signing_certificate_sha256'):
        require(HEX64.fullmatch(pins.get(key,'')) and pins[key]==pair.get(key),'Operator APK/signer pin mismatch')
    return {'schema':'bkx-device-plan-v1',**bind,'edition':edition,'abi':ABI,'lane':lane,
            'serial_sha256':hashlib.sha256(serial.encode()).hexdigest(), 'pins':pins,
            'roster':list(ROSTERS[lane]),'drive_fixture':drive_fixture,'debug_only':True,
            'device_qualified':False,'release_qualified':False,'devtool_source_sha':DEVTOOL_SHA}


def stage(pairdir, edition, stage_root, plan):
    require(not stage_root.exists() and not stage_root.is_symlink(), 'Stage must not exist')
    require(ROOT not in stage_root.resolve().parents and ROOT != stage_root.resolve(),'Stage must be outside source checkout')
    stage_root.mkdir(mode=0o700,parents=True)
    checkout=stage_root/'source'
    command('git','-C',ROOT,'worktree','add','--detach',checkout,plan['source_sha'],timeout=180)
    require(command('git','-C',checkout,'rev-parse','HEAD^{tree}').stdout.strip()==plan['source_tree'],'Staged source mismatch')
    project=checkout/'android/BKX.Android'
    variant=edition+'debug'
    app=project/f'app/build/outputs/apk/{edition}/debug/bkx-{variant}.apk'
    test=project/f'app/build/outputs/apk/androidTest/{edition}/debug/bkx-{variant}-androidtest.apk'
    for src,dst,key in ((pairdir/'app.apk',app,'app_sha256'),(pairdir/'test.apk',test,'test_apk_sha256')):
        dst.parent.mkdir(parents=True,exist_ok=False);shutil.copyfile(src,dst);dst.chmod(0o400)
        require(sha(dst)==plan['pins'][key],'Staged bytes differ')
    for name in ('pair.json','producer.json'):
        shutil.copyfile(pairdir/name,stage_root/name)
    dump(stage_root/'plan.json',plan)
    verify_stage(stage_root,plan)
    return project


def verify_stage(stage_root,plan):
    checkout=stage_root/'source';project=checkout/'android/BKX.Android';variant=plan['edition']+'debug'
    require(command('git','-C',checkout,'rev-parse','HEAD').stdout.strip()==plan['source_sha'] and command('git','-C',checkout,'rev-parse','HEAD^{tree}').stdout.strip()==plan['source_tree'],'Staged source changed')
    require(not command('git','-C',checkout,'status','--porcelain','--untracked-files=normal').stdout.strip(),'Staged source dirty')
    app=project/f'app/build/outputs/apk/{plan["edition"]}/debug/bkx-{variant}.apk'
    test=project/f'app/build/outputs/apk/androidTest/{plan["edition"]}/debug/bkx-{variant}-androidtest.apk'
    require(set(project.rglob('*.apk'))=={app,test},'Ambiguous staged APK discovery')
    require(sha(regular(app,MAX_APK))==plan['pins']['app_sha256'] and sha(regular(test,MAX_APK))==plan['pins']['test_apk_sha256'],'Staged APK identity changed')
    return project,app,test


def devtool_argv(project, plan, serial, test_id, report, adb):
    require(test_id in plan['roster'],'Method not admitted')
    argv=[sys.executable,'-B','-m','devtool.android_instrumentation',str(project),'--canonical','--skip-build',
          '--variant',plan['edition']+'Debug','--policy','required','--device-policy','serial','--device-serial',serial,
          '--adb-provider','path','--adb-path',str(adb),'--runner',RUNNER,'--target-package',PACKAGE,'--method',test_id,
          '--report',str(report),'--keep-installed','--no-logcat-on-failure','--no-screenshot-on-failure']
    if plan['lane']=='privileged':argv+=['--runner-arg','bkxRootQualification=true']
    if plan['lane']=='live-drive':argv+=['--runner-arg','bkxLiveDriveQualification=true','--runner-arg','bkxDriveFixture='+plan['drive_fixture']]
    return argv


def read_device(adb,serial):
    def shell(*args):return command(adb,'-s',serial,'shell',*args).stdout.strip()
    require(command(adb,'-s',serial,'get-state').stdout.strip()=='device','Device unavailable')
    require(shell('getprop','ro.kernel.qemu') not in ('1','true') and shell('getprop','ro.boot.qemu') not in ('1','true'),'Emulator refused')
    require(shell('getprop','ro.product.cpu.abi')==ABI,'Physical ARM64 required')
    api=shell('getprop','ro.build.version.sdk');fingerprint=shell('getprop','ro.build.fingerprint')
    require(api.isdigit() and 29<=int(api)<=100 and bool(fingerprint),'Device identity unavailable')
    return {'serial_sha256':hashlib.sha256(serial.encode()).hexdigest(),'api':int(api),'abi':ABI,
            'fingerprint_sha256':hashlib.sha256(fingerprint.encode()).hexdigest()}


def installed(adb,serial):
    hashes={}
    for pkg in (PACKAGE,PACKAGE+'.test'):
        r=command(adb,'-s',serial,'shell','pm','path',pkg,check=False)
        lines=r.stdout.strip().splitlines()
        if not lines and r.returncode in (0,1) and not r.stderr.strip():continue
        require(r.returncode==0 and len(lines)==1 and re.fullmatch(r'package:/data/app/[A-Za-z0-9_./+=~-]+/base\.apk',lines[0]),'Unrecognized installed package (including splits)')
        path=lines[0][8:];require('..' not in path.split('/'),'Unsafe installed path')
        fields=command(adb,'-s',serial,'shell','sha256sum',path).stdout.strip().split()
        require(len(fields)==2 and fields[1]==path and HEX64.fullmatch(fields[0]),'Installed APK identity unavailable')
        hashes[pkg]=fields[0]
    return hashes


def expected_installed(plan):return {PACKAGE:plan['pins']['app_sha256'],PACKAGE+'.test':plan['pins']['test_apk_sha256']}


def check_admission(hashes,plan,allow_existing):
    require(hashes=={} or hashes==expected_installed(plan),'Refusing partial, unrelated or different installed APK pair')
    require(not hashes or allow_existing,'Existing exact pair needs explicit operator approval')
    require(plan['lane']=='physical' or hashes==expected_installed(plan),'Root/live requires preinstalled exact pair and operator provisioning')


def receipt_result(report, receipt, plan, test_id, serial, app, test):
    # Read exact Devtool canonical receipt, not console summaries or zero exit.
    require(report.get('status')=='passed' and all(type(report.get(k)) is int and report[k]==v for k,v in {'returncode':0,'passed':1,'executed':1,'failed':0,'skipped':0,'total':1}.items()),'Devtool did not execute exactly one passing method')
    require(report.get('device_serial')==serial and report.get('runner')==RUNNER and report.get('target_package')==PACKAGE and report.get('test_package')==PACKAGE+'.test','Devtool target mismatch')
    require(report.get('app_apk')==str(app) and report.get('test_apk')==str(test),'Devtool selected different APKs')
    for key in ('receipt_id','intent_id','plan_id','artifact_pair_id','device_lease_id'):
        require(HEX64.fullmatch(str(report.get(key,''))) and report[key]==receipt.get(key),'Missing or mismatched canonical identity: '+key)
    require(receipt.get('status')=='passed' and report.get('execution_snapshot_id') and report['execution_snapshot_id']==receipt.get('snapshot_id'),'Canonical snapshot absent')
    # Devtool's canonical receipt ID covers the original payload.
    payload={k:v for k,v in receipt.items() if k not in ('schema_version','receipt_id')}
    require(receipt.get('schema_version')==1 and hashlib.sha256(json.dumps(payload,sort_keys=True,separators=(',',':'),ensure_ascii=False,default=str).encode('utf-8','surrogatepass')).hexdigest()==receipt['receipt_id'],'Devtool receipt digest differs')
    result=receipt.get('execution_result',{})
    require(result.get('serial')==serial and result.get('returncode')==0 and result.get('status')=='passed','Device execution failed')
    installs=receipt.get('install_results',[])
    require(len(installs)==2 and all(i.get('serial')==serial and i.get('returncode')==0 and i.get('status')=='passed' for i in installs),'Unverified device installations')
    require(not receipt.get('cleanup_results') and report.get('cleanup_status')=='skipped','Unexpected device cleanup')
    raw=result.get('stdout','')+'\n'+result.get('stderr','')
    H.parse_instrumentation(raw,test_id,admitted=ALL)
    return raw


def devtool_environment(repo):
    repo=repo.resolve()
    require(command('git','-C',repo,'rev-parse','HEAD').stdout.strip()==DEVTOOL_SHA and
            not command('git','-C',repo,'status','--porcelain','--untracked-files=all').stdout.strip(), 'Reviewed clean Devtool checkout required')
    require((repo/'devtool/android/instrumentation.py').is_file() and (repo/'devtool/android_instrumentation.py').is_file(),'Devtool interface missing')
    env=dict(os.environ)
    # Avoid loading a different installed package or ambient Python path.
    for key in ('PYTHONHOME','PYTHONSTARTUP','DEVTOOL_RUN_ID','ANDROID_SERIAL','DEVTOOL_ANDROID_ADB_PROVIDER','DEVTOOL_ANDROID_ADB_PATH'):
        env.pop(key,None)
    env.update(PYTHONPATH=str(repo),PYTHONDONTWRITEBYTECODE='1',PYTHONNOUSERSITE='1')
    return env


def run_device(stage_root, plan, adb, serial, allow_existing, devtool_repo):
    project,app,test=verify_stage(stage_root,plan)
    require(hashlib.sha256(serial.encode()).hexdigest()==plan['serial_sha256'],'Serial differs from plan')
    env=devtool_environment(devtool_repo)
    device=read_device(adb,serial);before=installed(adb,serial);check_admission(before,plan,allow_existing)
    out=stage_root/'evidence';H.new_dir(out);out.chmod(0o700)
    state={'schema':'bkx-device-execution-v1','plan_sha256':H.plan_digest(plan),'device':device,'status':'NOT_QUALIFIED',
           'initial_installed':before,'tests':[],'cleanup':'operator-retained-exact-debug-pair','release_qualified':False}
    H.atomic_summary(out/'execution.json',state)
    for i,test_id in enumerate(plan['roster'],1):
        verify_stage(stage_root,plan)
        require(read_device(adb,serial)==device,'Device identity changed')
        pre=installed(adb,serial)
        check_admission(pre,plan,allow_existing or i>1)
        report_file=out/f'devtool-{i}.json'
        # No raw console publication; reports are private on the operator's device.
        require(devtool_environment(devtool_repo)==env,'Devtool environment changed')
        p=subprocess.run(devtool_argv(project,plan,serial,test_id,report_file,adb),cwd=project,env=env,
                         stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,timeout=2100)
        require(p.returncode==0,'Devtool execution failed; inspect private local report')
        report=load(report_file);rid=report.get('receipt_id','')
        require(HEX64.fullmatch(rid),'Invalid Devtool receipt ID')
        rc=project/'.devtool/private/android/instrumentation'/f'{rid}.json'
        receipt=load(regular(rc,MAX_PRIVATE))
        raw=receipt_result(report,receipt,plan,test_id,serial,app,test)
        after=installed(adb,serial)
        require(after==expected_installed(plan) and read_device(adb,serial)==device,'Installed bytes or device identity changed')
        # Keep original canonical report/receipt locally. This compact manifest
        # intentionally does not carry remote listings, screenshots or logcat.
        raw_file=out/f'test-{i}.txt';raw_file.write_text(raw)
        receipt_file=out/f'receipt-{i}.json';shutil.copyfile(rc,receipt_file)
        state['tests'].append({'test_id':test_id,'report_sha256':sha(report_file),'receipt_sha256':sha(receipt_file),
                              'output_sha256':sha(raw_file),'installed_before':pre,'installed_after':after,'receipt_id':rid})
        H.atomic_summary(out/'execution.json',state)
    state['status']='EXECUTED_REVIEW_REQUIRED';H.atomic_summary(out/'execution.json',state)
    # Do not auto-uninstall or publish device qualification. Existing state is
    # intentionally retained for explicit privileged/Drive follow-up.
    return state



def supplied_plan(args):
    root=args.stage.resolve();stored=load(root/'plan.json')
    bind=source_binding(args.run_id,args.run_attempt)
    actual=check_pair(args.pair,args.edition,bind,args.tools)
    pins={'app_sha256':args.app_sha256,'test_apk_sha256':args.test_sha256,'signing_certificate_sha256':args.signer_sha256}
    plan=plan_for(actual,args.edition,bind,pins,args.lane,args.serial,args.drive_fixture)
    require(stored==plan,'Stored plan does not match independent operator inputs')
    for name in ('pair.json','producer.json'):
        require(sha(regular(root/name,65536))==sha(regular(args.pair/name,65536)),'Staged producer receipt changed')
    verify_stage(root,plan)
    return root,plan


def review_execution(stage_root,plan,serial):
    project,app,test=verify_stage(stage_root,plan)
    out=stage_root/'evidence';state=load(out/'execution.json')
    require(state.get('schema')=='bkx-device-execution-v1' and state.get('plan_sha256')==H.plan_digest(plan),'Execution plan mismatch')
    require(state.get('status')=='EXECUTED_REVIEW_REQUIRED' and state.get('cleanup')=='operator-retained-exact-debug-pair' and state.get('release_qualified') is False,'Incomplete device execution')
    d=state.get('device',{})
    require(d.get('serial_sha256')==plan['serial_sha256'] and d.get('abi')==ABI and type(d.get('api')) is int and 29<=d['api']<=100 and HEX64.fullmatch(d.get('fingerprint_sha256','')),'Device evidence mismatch')
    check_admission(state['initial_installed'],plan,True)
    require(len(state['tests'])==len(plan['roster']),'Missing or extra device tests')
    names=['execution.json']
    seen=set()
    for i,test_id in enumerate(plan['roster'],1):
        files=[f'devtool-{i}.json',f'receipt-{i}.json',f'test-{i}.txt'];names+=files
        rp,rc,raw=[regular(out/n,H.MAX_LOG) for n in files]
        report,receipt=load(rp),load(rc)
        text=receipt_result(report,receipt,plan,test_id,serial,app,test)
        require(raw.read_text()==text,'Raw output differs from canonical receipt')
        rid=receipt['receipt_id'];require(rid not in seen,'Duplicate canonical receipt');seen.add(rid)
        record=state['tests'][i-1]
        before=state['initial_installed'] if i==1 else expected_installed(plan)
        require(record=={'test_id':test_id,'report_sha256':sha(rp),'receipt_sha256':sha(rc),'output_sha256':sha(raw),
                         'installed_before':before,'installed_after':expected_installed(plan),'receipt_id':rid},'Method evidence differs')
    H.exact_members(out,names)
    # Local integrity, not authenticated remote origin or release approval.
    return {'schema':'bkx-device-review-v1',**{k:plan[k] for k in ('source_sha','source_tree','edition','lane','run_id','run_attempt','serial_sha256')},
            'app_sha256':plan['pins']['app_sha256'],'test_apk_sha256':plan['pins']['test_apk_sha256'],
            'signing_certificate_sha256':plan['pins']['signing_certificate_sha256'],'plan_sha256':H.plan_digest(plan),
            'execution_sha256':sha(out/'execution.json'),'passed':len(plan['roster']),'failed':0,'skipped':0,
            'status':'EVIDENCE_CONSISTENT_REVIEW_REQUIRED','device_qualified':False,'release_qualified':False}


SKYBIND_CASES=('no_token','positive_capabilities','positive_version','positive_remotes','positive_list','positive_size',
               'wrong_operation','wrong_remote','wrong_path','wrong_process','revocation','expiry')


def skybind_receipt_review(receipt):
    # This existing root-private receipt does NOT bind BKX APK hashes or the
    # Skybind binary hash. Do not allow its PASS to confer candidate identity.
    require(receipt.get('schema')=='skybind-r1-bkx-device-acceptance-v1' and receipt.get('state')=='PASS_R1_BKX_LIVE_SOCKET_ACCEPTANCE_ONLY','Skybind campaign did not pass')
    require(all(receipt.get(k) is True for k in ('socket_peer_attested','instrumentation_terminal_pass','bkx_negative_socket_qualified')),'Skybind socket proof incomplete')
    require(receipt.get('external_provider_qualified') is False and receipt.get('release_qualified') is False,'Unexpected broader Skybind claim')
    require(re.fullmatch(r'/data/adb/skybind/r1-bkx-acceptance/r1-bkx-[0-9a-f]{32}\.json',receipt.get('receipt','')) and re.fullmatch(r'\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?Z',receipt.get('captured_utc','')),'Missing root receipt path/time')
    cases=receipt.get('cases',{});require(set(cases)==set(SKYBIND_CASES),'Incomplete or foreign Skybind case roster')
    require(all(cases[k].get('state')=='PASS' and cases[k].get('evidence')=='bkx_installed_app_abstract_unix_socket' and not cases[k].get('reason') for k in SKYBIND_CASES),'Skybind case failed')
    return {'status':'SOCKET_SCOPE_REVIEW_REQUIRED','cases':len(SKYBIND_CASES),'apk_binding':'EXTERNAL_OPERATOR_REQUIRED','device_qualified':False,'release_qualified':False}


def reconciliation(source,tree,hosted=None,devices=(),skybind=(),storage=None):
    # Consumes only independently reconstructed summaries within this process.
    # External manual/provider/release authority cannot be minted here.
    required={(e,l) for e in H.EDITIONS for l in ('physical','privileged')}|{('embedded','live-drive')}
    rows={}
    for r in devices:
        key=(r['edition'],r['lane']);require(key in required and key not in rows,'Duplicate/foreign device lane')
        require(r['source_sha']==source and r['source_tree']==tree and r['status']=='EVIDENCE_CONSISTENT_REVIEW_REQUIRED','Device source/receipt mismatch')
        require(r['passed']==len(ROSTERS[key[1]]) and r['failed']==0 and r['skipped']==0,'Incomplete device roster')
        rows[key]=r
    for e in H.EDITIONS:
        matches=[r for (edition,_),r in rows.items() if edition==e]
        require(len({(r['app_sha256'],r['test_apk_sha256'],r['signing_certificate_sha256'],r['run_id'],r['run_attempt']) for r in matches})<=1,'Mixed edition candidate inputs')
    if hosted is not None:
        require(hosted.get('source_sha')==source and hosted.get('source_tree')==tree and hosted.get('status')=='PASS' and hosted.get('impact',{}).get('selected')=='extended','Exact extended hosted matrix required')
    gates={'hosted_extended':'EVIDENCE_CONSISTENT' if hosted else 'NOT_RUN',
           **{f'{e}:{l}':rows[(e,l)]['status'] if (e,l) in rows else 'NOT_RUN' for e,l in sorted(required)},
           'skybind_socket':'SOCKET_SCOPE_REVIEW_REQUIRED' if skybind else 'NOT_RUN',
           'physical_storage':'OBSERVATIONS_REVIEW_REQUIRED' if storage else 'NOT_RUN',
           'exact_source_go_jvm_lint':'INDEPENDENT_CI_REVIEW_REQUIRED',
           'hosted_artifact_authentication':'INDEPENDENT_ACTIONS_REVIEW_REQUIRED',
           'physical_root_provider_and_cleanup':'OPERATOR_REVIEW_REQUIRED',
           'arm64_release':'SEPARATE_SIGNED_RELEASE_QUALIFICATION'}
    return {'schema':'bkx-iq23-reconciliation-v1','source_sha':source,'source_tree':tree,'gates':gates,
            'device_evidence':list(rows.values()),'skybind_observations':list(skybind),
            'status':'PARTIAL_REVIEW_REQUIRED','ready_for_delivery':False,'release_qualified':False,
            'stgui13m':'PARTIAL','stgui13n':'BLOCKED'}


def main():
    p=argparse.ArgumentParser(description=__doc__);sub=p.add_subparsers(dest='action',required=True)
    x=sub.add_parser('publish');x.add_argument('--build',type=Path,required=True);x.add_argument('--receipts',type=Path,required=True);x.add_argument('--out',type=Path,required=True)
    for action in ('prepare','execute','review'):
        x=sub.add_parser(action)
        for name in ('pair','tools','stage'):x.add_argument('--'+name,type=Path,required=True)
        x.add_argument('--edition',choices=H.EDITIONS,required=True);x.add_argument('--lane',choices=ROSTERS,required=True)
        for name in ('serial','run-id','run-attempt','app-sha256','test-sha256','signer-sha256'):x.add_argument('--'+name,required=True)
        x.add_argument('--drive-fixture',default='')
        if action=='execute':
            x.add_argument('--adb',type=Path,required=True);x.add_argument('--devtool-repo',type=Path,required=True);x.add_argument('--confirm-exclusive-device',action='store_true');x.add_argument('--allow-existing-exact-pair',action='store_true')
    x=sub.add_parser('reconcile');x.add_argument('--inputs',type=Path,required=True);x.add_argument('--out',type=Path,required=True)
    a=p.parse_args()
    try:
        if a.action=='publish':publish(a.build,regular(a.receipts/'embedded.json').parent,a.out,H.binding())
        elif a.action=='prepare':
            b=source_binding(a.run_id,a.run_attempt);r=check_pair(a.pair,a.edition,b,a.tools)
            plan=plan_for(r,a.edition,b,{'app_sha256':a.app_sha256,'test_apk_sha256':a.test_sha256,'signing_certificate_sha256':a.signer_sha256},a.lane,a.serial,a.drive_fixture)
            stage(a.pair.resolve(),a.edition,a.stage.resolve(),plan);print('BKX_DEVICE_HANDOFF_PREPARED_NO_INSTALL')
        elif a.action=='execute':
            require(a.confirm_exclusive_device,'Explicit exclusive disposable-device approval required')
            root,plan=supplied_plan(a)
            require(a.adb.is_absolute() and a.adb.is_file() and os.access(a.adb,os.X_OK),'Explicit runnable ADB required')
            run_device(root,plan,a.adb,a.serial,a.allow_existing_exact_pair,a.devtool_repo);print('BKX_DEVICE_EXECUTED_REVIEW_REQUIRED')
        elif a.action=='review':
            root,plan=supplied_plan(a);print(json.dumps(review_execution(root,plan,a.serial),sort_keys=True))
        else:
            source,tree=clean_source();H.atomic_summary(a.out,reconciliation(source,tree))
            spec=load(a.inputs);require(set(spec)<={'devices','hosted','skybind','storage'},'Unknown reconciliation input')
            rows=[];hosted=None;skybind=[];storage=None
            for item in spec.get('devices',[]):
                require(set(item)=={'pair','tools','stage','edition','lane','serial','run_id','run_attempt','app_sha256','test_sha256','signer_sha256','drive_fixture'},'Device reconciliation input mismatch')
                arg=SimpleNamespace(**{k:Path(v) if k in ('pair','tools','stage') else v for k,v in item.items()})
                root,plan=supplied_plan(arg);rows.append(review_execution(root,plan,arg.serial))
            if 'hosted' in spec:
                item=spec['hosted'];require(set(item)=={'pairs','evidence','run_id','run_attempt','mode','base'},'Hosted reconciliation input mismatch')
                b=source_binding(item['run_id'],item['run_attempt']);plan=H.matrix_plan(item['mode'],item['base'],b)
                require(plan['impact']['selected']=='extended','Extended matrix required for reconciliation')
                # Use exact full matrix evidence; reparse every method and metric.
                with tempfile.TemporaryDirectory(prefix='bkx-iq23-') as d:
                    summary=Path(d)/'summary.json';H.matrix_aggregate(Path(item['pairs']),Path(item['evidence']),summary,b,plan);hosted=load(summary)
            for name in spec.get('skybind',[]):
                path=Path(name);row=skybind_receipt_review(load(path));skybind.append({**row,'receipt_sha256':sha(path)})
            require(len({r['receipt_sha256'] for r in skybind})==len(skybind),'Repeated Skybind evidence')
            if 'storage' in spec:
                physical={r['edition']:r['app_sha256'] for r in rows if r['lane']=='physical'}
                require(set(physical)==set(H.EDITIONS),'Storage observations require both reviewed physical APK identities')
                stg=runpy.run_path(str(ROOT/'scripts/bkx-stg16-device.py'))
                storage=stg['review'](Path(spec['storage']),stg['source_binding'](source,tree),physical)
                require(storage['state']=='OBSERVATIONS_COMPLETE_REVIEW_REQUIRED','Physical storage observations incomplete')
            H.atomic_summary(a.out,reconciliation(source,tree,hosted,rows,skybind,storage));print('BKX_IQ23_REVIEW_REQUIRED')
    except (ValueError,KeyError,TypeError,OSError,subprocess.SubprocessError,zipfile.BadZipFile) as exc:
        # Tool errors can contain local paths or remote data. Detailed reports
        # stay in the private stage; only controlled validation errors escape.
        p.exit(2,f'BKX_DEVICE_REFUSED: {str(exc) if type(exc) is ValueError else type(exc).__name__}\n')

if __name__=='__main__':main()
