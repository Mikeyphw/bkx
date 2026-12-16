#!/usr/bin/env python3
"""IQ05–18: isolated hosted emulator adapter, not a physical device runner.

Build verification is shared with IQ01–04. This adapter admits only same-run
APK pairs and a source-defined exact campaign or matrix roster on a fresh API29/36 x86_64 AVD. The
independent verify/aggregate commands never call ADB or trust a PASS label.
"""
from __future__ import annotations
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import runpy
import shutil
import subprocess
import sys
import time
import tempfile
from decimal import Decimal
from statistics import median
import zipfile

ROOT = Path(__file__).resolve().parents[1]
PAIR = runpy.run_path(str(ROOT / 'scripts/verify-bkx-instrumentation-apk-pair.py'))
PACKAGE = PAIR['PACKAGE'] + '.instrumentation'
RUNNER = PACKAGE + '.test/' + PAIR['RUNNER']
PRODUCTION = PAIR['PACKAGE']
SERIAL = 'emulator-5554'
EDITIONS = ('embedded', 'lite')
CLASS = 'com.mikeyphw.bkx.android.embedded.NativeInstrumentationFoundationTest'
METHODS = ('nativeAbiAndEditionContract', 'nativeProjectionHasArchitectureIndependentResults')
ROSTER = tuple(CLASS + '#' + method for method in METHODS)

# Both hosted campaigns run the actual packaged Android Go runtime. Privileged
# cases are deliberately NOT admitted by this unprivileged emulator adapter.
DIRECTORY_CLASS = 'com.mikeyphw.bkx.android.embedded.ProductionDirectoryIntegrationTest'
UI_PREFIX = 'com.mikeyphw.bkx.android.feature.home.'

def methods(cls, *names):
    return tuple(cls + '#' + name for name in names)

STGUI13M_ROSTER = ROSTER + methods(DIRECTORY_CLASS,
    'appOwnedProjectionAndReplay', 'appOwnedCancellationAndBackupIsolation',
    'appOwnedBackendPublicationAndEarlyCancellation') + methods(
    UI_PREFIX + 'ProductionDirectoryComposeInstrumentationTest', 'nativeSearchAndNavigationRoundTrip') + methods(
    UI_PREFIX + 'StorageDirectoryViewInstrumentationTest', 'searchAndSortApplyExplicitly',
    'presentationOptionsApplyWithoutChangingListingOptions', 'advancedFiltersAreExplicitAndRejectWildcard',
    'inlineSearchFiltersAndClearsWithoutUiPageRequest', 'fullDirectorySearchCancelsAndRestartsProjection') + methods(
    UI_PREFIX + 'StorageSelectionInstrumentationTest', 'batchConfirmationIsExplicitAndRequestBound',
    'basketSurvivesDirectoryNavigationAndCanRemoveOffscreenItems', 'folderCheckboxSelectsWithoutNavigatingAndBulkInvertsShownRows',
    'interruptedSelectionNeedsExplicitResumeAndFreshListing', 'incompatibleInterruptedDraftCanBeDiscardedWithoutNavigation') + methods(
    UI_PREFIX + 'StorageListingStatusInstrumentationTest', 'statusPanelExposesOnlyExplicitRecoveryAction',
    'failedListingHidesRowsAndDisablesConfirmation') + methods(
    UI_PREFIX + 'StoragePickerLayoutInstrumentationTest', 'sharedPickerPreservesExactFolderAndRejectsStaleListing',
    'persistentNavigationAndManualPathUseExistingEvents', 'historyJumpDispatchesRequestBoundReference') + methods(
    UI_PREFIX + 'StorageDirectoryRowInstrumentationTest', 'oneActionPerRowAndDisabledKinds',
    'gridFolderCheckboxIsIndependentOfNavigationAndFileToggle')
CAMPAIGNS = {'foundation': ROSTER, 'stgui13m': STGUI13M_ROSTER}
PRIVILEGED_ROSTER = methods(DIRECTORY_CLASS, 'privilegedBinderProjectionAndReplay',
    'privilegedBinderEarlyCancellationAndIndependentRequest',
    'privilegedBinderActiveCancellationAndQueuedSupersession', 'privilegedBackupAndQueuedListingIsolation')

def campaign_roster(campaign):
    require(campaign in CAMPAIGNS, 'Unknown hosted campaign')
    return CAMPAIGNS[campaign]

# IQ15–18: same-run-only matrix. The standard shards partition the complete
# STGUI13M roster; adaptive profiles deliberately repeat a smaller UI roster.
CONFIG_TEST = methods(DIRECTORY_CLASS, 'instrumentationProfileMatchesDevice')[0]
ADAPTIVE_ROSTER = methods(UI_PREFIX + 'ProductionDirectoryComposeInstrumentationTest', 'nativeSearchAndNavigationRoundTrip') + methods(
    UI_PREFIX + 'StoragePickerLayoutInstrumentationTest', 'compactPanesAndConfirmationDoNotCompeteForSpace',
    'narrowLargeTextKeepsConfirmationAndCancelReachable', 'shortViewportHidesPathButKeepsFolderAction') + methods(
    UI_PREFIX + 'StorageDirectoryRowInstrumentationTest', 'oneActionPerRowAndDisabledKinds', 'gridFolderCheckboxIsIndependentOfNavigationAndFileToggle', 'hardwareKeyTraversalAndActivation')
RESTART_ROSTER = methods('com.mikeyphw.bkx.android.app.store.PickerProcessRestartInstrumentationTest',
    'prepareDurablePickerRecovery', 'verifyRecoveryAfterProcessRestart')
LIFECYCLE_ROSTER = methods('com.mikeyphw.bkx.android.app.MainActivityLifecycleInstrumentationTest',
    'mainActivityRecreatesForRotationStyleLifecycle') + methods('com.mikeyphw.bkx.android.app.store.PickerPreferenceStoreInstrumentationTest',
    'preferencesAndOwnerBoundRecoverySurviveStoreRecreation') + RESTART_ROSTER
MATRIX_TESTS = set(STGUI13M_ROSTER + ADAPTIVE_ROSTER + LIFECYCLE_ROSTER + (CONFIG_TEST,))
PROFILES = {
    'standard': {'width': 780, 'height': 1680, 'density': 320, 'font': '1.0', 'rotation': 0, 'night': 'no'},
    'compact': {'width': 640, 'height': 1440, 'density': 320, 'font': '1.6', 'rotation': 0, 'night': 'no'},
    'landscape': {'width': 780, 'height': 1680, 'density': 320, 'font': '1.0', 'rotation': 1, 'night': 'no'},
    'dark': {'width': 780, 'height': 1680, 'density': 320, 'font': '1.0', 'rotation': 0, 'night': 'yes'},
}
METRICS = {
    DIRECTORY_CLASS+'#appOwnedProjectionAndReplay': ('first_page_ns','projection_ns','page_ns','replay_ns','projection_traversal_ns','app_pss_kib','request_files_bytes'),
    DIRECTORY_CLASS+'#appOwnedCancellationAndBackupIsolation': ('cancellation_ns','backup_overlap_ns','app_pss_kib'),
    UI_PREFIX+'ProductionDirectoryComposeInstrumentationTest#nativeSearchAndNavigationRoundTrip': ('first_page_ns','search_ns','scroll_to_result_ns','navigation_ns','app_pss_kib'),
}
# Deliberately narrow: only this human guide may choose the smaller matrix.
# All code, config, build, test, unknown, rename, delete, or absent history -> full.
DOC_ONLY = {'docs/guide/ANDROID_HOSTED_INSTRUMENTATION.md'}


def impact(mode, base, bind):
    require(mode in ('auto','fast','extended'), 'Unknown matrix mode')
    require(not base or re.fullmatch(r'[0-9a-f]{40}',base), 'Invalid base commit')
    paths, reason, selected = [], 'explicit-extended', 'extended'
    if mode != 'extended':
        reason = 'unverified-history'
        if base and command('git','-C',ROOT,'merge-base','--is-ancestor',base,bind['source_sha'],check=False).returncode == 0 and command('git','-C',ROOT,'rev-parse','--is-shallow-repository').stdout.strip() == 'false':
            diff = command('git','-C',ROOT,'diff','--name-status','-z','--no-renames','--no-ext-diff','--no-textconv',base,bind['source_sha'],'--').stdout.split('\0')
            require(diff[-1] == '' and len(diff[:-1]) % 2 == 0, 'Malformed impact diff')
            paths = [{'status':diff[i],'path':diff[i+1]} for i in range(0,len(diff)-1,2)]
            if paths and all(x['status']=='M' and x['path'] in DOC_ONLY and all(
                command('git','-C',ROOT,'ls-tree',ref,'--',x['path']).stdout.startswith('100644 blob ')
                for ref in (base,bind['source_sha'])) for x in paths):
                selected,reason = 'fast','allowlisted-documentation-only'
            else: reason = 'code-or-unknown-impact'
        # Even explicit fast cannot override unresolved or broad changes.
    return {'requested':mode,'base':base,'selected':selected,'reason':reason,'changes':paths}


def matrix_plan(mode, base, bind):
    decision = impact(mode,base,bind)
    standard = STGUI13M_ROSTER + methods(UI_PREFIX+'StorageDirectoryRowInstrumentationTest','hardwareKeyTraversalAndActivation') + LIFECYCLE_ROSTER
    shards = (standard[:5], standard[5:14], standard[14:24], standard[24:])
    require(tuple(t for shard in shards for t in shard)==standard and len(set(standard))==len(standard), 'Invalid standard partition')
    cases = []
    for edition in EDITIONS:
        for api in ((36,29) if decision['selected']=='extended' else (36,)):
            for i,roster in enumerate(shards,1):
                cases.append({'id':f'{edition}-api{api}-standard-{i}','edition':edition,'api':api,'profile':'standard','roster':[CONFIG_TEST,*roster]})
        if decision['selected']=='extended':
            for repeat in (2,3):
                cases.append({'id':f'{edition}-api36-performance-{repeat}','edition':edition,'api':36,'profile':'standard','roster':[CONFIG_TEST,*METRICS]})
            for profile in ('compact','landscape','dark'):
                cases.append({'id':f'{edition}-api36-{profile}','edition':edition,'api':36,'profile':profile,'roster':[CONFIG_TEST,*ADAPTIVE_ROSTER,*LIFECYCLE_ROSTER[:1]]})
    return {'schema':'bkx-hosted-matrix-v1',**bind,'impact':decision,'cases':cases}


def plan_digest(plan):
    return hashlib.sha256(json.dumps(plan,sort_keys=True,separators=(',',':'),allow_nan=False).encode()).hexdigest()


def select_case(plan, case_id):
    matches = [c for c in plan['cases'] if c['id']==case_id]
    require(len(matches)==1,'Unknown or ambiguous matrix case')
    return {**matches[0],'plan_sha256':plan_digest(plan)}


def nonce_for(case, test):
    return hashlib.sha256((case['plan_sha256']+':'+case['id']+':'+test).encode()).hexdigest()


def metric_receipt(value, case, test):
    require(isinstance(value,dict) and set(value)=={'nonce','metrics'} and value['nonce']==nonce_for(case,test),'Performance nonce mismatch')
    metrics=value['metrics']
    require(isinstance(metrics,dict) and set(metrics)==set(METRICS[test]),'Unexpected performance metric roster')
    require(all(type(v) is int and 0<=v<=10**15 for v in metrics.values()),'Invalid performance measurement')
    require(all(metrics[k]>0 for k in metrics if k.endswith('_ns') or k=='app_pss_kib'),'Empty performance measurement')
    return metrics


def runner_time(raw):
    values=re.findall(r'^Time: ([0-9]+(?:[.][0-9]+)?)\s*$',raw,re.M)
    require(len(values)==1 and len(values[0])<=20,'Missing or invalid runner duration')
    micros=Decimal(values[0])*1000000
    require(0<=micros<=180000000 and micros==micros.to_integral_value(),'Invalid runner duration')
    return int(micros)

MAX_LOG = 2 * 1024 * 1024
TOOLCHAIN_FILES = ('java-version.txt','gradle-version.txt','go-version.txt','ndk.properties',
                   'platform.properties','build-tools.properties')


def require(ok, message):
    if not ok:
        raise ValueError(message)


def sha(path):
    return PAIR['sha'](path)


def regular(path, limit=None):
    require(path.is_file() and not path.is_symlink(), f'Missing or nonregular file: {path.name}')
    require(limit is None or path.stat().st_size <= limit, f'Oversize file: {path.name}')
    return path


def unique(pairs):
    out = {}
    for key, value in pairs:
        require(key not in out, 'Duplicate JSON field')
        out[key] = value
    return out


def load(path):
    return json.loads(regular(path, MAX_LOG).read_text(), object_pairs_hook=unique,
                      parse_constant=lambda _: (_ for _ in ()).throw(ValueError('Nonfinite JSON')))


def dump(path, value):
    path.write_text(json.dumps(value, sort_keys=True, indent=2, allow_nan=False) + '\n')


def new_dir(path):
    path.mkdir(parents=True, exist_ok=False)
    require(not path.is_symlink(), 'Symlink output directory')


def exact_members(path, names):
    require(path.is_dir() and not path.is_symlink() and {p.name for p in path.iterdir()} == set(names),
            f'Unexpected evidence members in {path.name}')


def command(*args, timeout=60, check=True):
    p = subprocess.run([str(a) for a in args], capture_output=True, text=True,
                       errors='replace', timeout=timeout)
    if check:
        require(p.returncode == 0, f'{Path(str(args[0])).name} command failed ({p.returncode})')
    return p


def binding():
    # Explicitly reject a different checkout, run or attempt. No cross-run reuse.
    sha_value = command('git', '-C', ROOT, 'rev-parse', 'HEAD').stdout.strip()
    tree = command('git', '-C', ROOT, 'rev-parse', 'HEAD^{tree}').stdout.strip()
    require(sha_value == os.environ.get('GITHUB_SHA') and re.fullmatch(r'[0-9a-f]{40}', sha_value), 'Source mismatch')
    require(not command('git', '-C', ROOT, 'status', '--porcelain', '--untracked-files=normal').stdout.strip(), 'Dirty source')
    run, attempt = (os.environ.get(k, '') for k in ('GITHUB_RUN_ID','GITHUB_RUN_ATTEMPT'))
    require(all(re.fullmatch(r'[1-9][0-9]*', x) for x in (run, attempt)), 'Missing run identity')
    require(os.environ.get('GITHUB_REPOSITORY','').lower() == 'mikeyphw/bkx', 'Repository mismatch')
    return {'source_sha': sha_value, 'source_tree': tree, 'repository': 'Mikeyphw/bkx',
            'run_id': run, 'run_attempt': attempt}


def file_members(folder, files):
    exact_members(folder, files)
    for name in files:
        regular(folder / name)


def toolchain(folder):
    file_members(folder, TOOLCHAIN_FILES)
    values = {name:regular(folder/name,65536).read_text() for name in TOOLCHAIN_FILES}
    require(re.search(r'version "21(?:[.]|")',values['java-version.txt']), 'Wrong Java toolchain')
    require('Gradle 9.7.1' in values['gradle-version.txt'].splitlines(), 'Wrong Gradle toolchain')
    require(re.fullmatch(r'go version go1\.27\.2 linux/amd64\s*',values['go-version.txt']), 'Wrong Go toolchain')
    for name, pattern in (('ndk.properties',r'Pkg\.Revision\s*=\s*29\.0\.14206865'),
                          ('platform.properties',r'AndroidVersion\.ApiLevel\s*=\s*36'),
                          ('build-tools.properties',r'Pkg\.Revision\s*=\s*36\.0\.0')):
        require(re.search(r'^'+pattern+r'\s*$',values[name],re.M),'Wrong Android toolchain: '+name)
    return {name:sha(folder/name) for name in TOOLCHAIN_FILES}


def pair_receipt(folder, edition, bind, tools=None):
    exact_members(folder, ('app.apk','test.apk','pair.json','producer.json','toolchain'))
    for name in ('app.apk','test.apk','pair.json','producer.json'):
        regular(folder/name)
    r, p = load(folder/'pair.json'), load(folder/'producer.json')
    expected = {'schema':'bkx-instrumentation-foundation-v1', 'source_sha':bind['source_sha'],
                'source_tree':bind['source_tree'], 'edition':edition, 'abi':'x86_64',
                'application_id':PACKAGE, 'runner':RUNNER, 'build_verified':True,
                'device_qualified':False,'release_qualified':False,'parity_qualified':False,
                'bclone_source_lock_sha256':sha(ROOT/'config/bclone-android-source.lock')}
    require(all(r.get(k) == v for k,v in expected.items()), 'Foundation receipt identity mismatch')
    require(p == {'schema':'bkx-hosted-pair-v1', **bind, 'edition':edition, 'abi':'x86_64',
                  'pair_sha256':sha(folder/'pair.json'), 'toolchain_sha256':toolchain(folder/'toolchain'), 'test_only':True}, 'Producer receipt mismatch')
    for name, field in [('app.apk','app_sha256'),('test.apk','test_apk_sha256')]:
        require(sha(folder/name) == r[field], 'APK byte identity mismatch')
    require(re.fullmatch(r'[0-9a-f]{64}', r['signing_certificate_sha256']), 'Invalid signer digest')
    # Independently re-read packaged native members; the build-only verifier also
    # checked ELF/linker, module metadata and original generated runtime bytes.
    with zipfile.ZipFile(folder/'app.apk') as z:
        native, _, _ = PAIR['members'](z, edition, 'x86_64')
        hashes = {}
        for member in native:
            require(20 <= z.getinfo(member).file_size <= PAIR['MAX_NATIVE'], 'Invalid native member size')
            with z.open(member) as stream:
                h = hashlib.sha256()
                for chunk in iter(lambda: stream.read(1 << 20), b''):
                    h.update(chunk)
                hashes[member] = h.hexdigest()
        require(hashes == r['native_sha256'], 'Native member byte identity mismatch')
    if tools is not None:
        aapt, signer = (tools / n for n in ('aapt','apksigner'))
        require(PAIR['check_apk_identity'](aapt,folder/'app.apk',folder/'test.apk','x86_64') == PACKAGE, 'Package identity mismatch')
        for name in ('app.apk','test.apk'):
            require(PAIR['cert'](signer,folder/name) == r['signing_certificate_sha256'], 'Signer mismatch')
    return r


def shared_pairs(pairs, bind):
    exact_members(pairs, EDITIONS)
    r = [pair_receipt(pairs/edition,edition,bind) for edition in EDITIONS]
    require(r[0]['app_sha256'] != r[1]['app_sha256'], 'Same app APK used for both editions')
    require(r[0]['signing_certificate_sha256'] == r[1]['signing_certificate_sha256'], 'Shared producer signer mismatch')
    require(r[0]['native_sha256']['lib/x86_64/libbkxgo.so'] == r[1]['native_sha256']['lib/x86_64/libbkxgo.so'], 'Shared Go runtime mismatch')
    require(toolchain(pairs/EDITIONS[0]/'toolchain') == toolchain(pairs/EDITIONS[1]/'toolchain'), 'Shared toolchain mismatch')


def publish(build, receipts, out, bind):
    new_dir(out)
    for edition in EDITIONS:
        dest = out / edition
        dest.mkdir()
        app = build / f'outputs/apk/{edition}/debug/app-{edition}-debug.apk'
        test = build / f'outputs/apk/androidTest/{edition}/debug/app-{edition}-debug-androidTest.apk'
        for src, name in ((app,'app.apk'),(test,'test.apk'),(receipts/f'{edition}.json','pair.json')):
            shutil.copyfile(regular(src), dest/name)
        (dest/'toolchain').mkdir()
        for name in TOOLCHAIN_FILES:
            shutil.copyfile(regular(receipts/name,65536),dest/'toolchain'/name)
        dump(dest/'producer.json', {'schema':'bkx-hosted-pair-v1',**bind,'edition':edition,'abi':'x86_64',
                                  'pair_sha256':sha(dest/'pair.json'),'toolchain_sha256':toolchain(dest/'toolchain'),'test_only':True})
    shared_pairs(out, bind)


def parse_instrumentation(raw, expected, *, admitted=None):
    """One exact method per invocation; AndroidJUnitRunner raw status protocol.

    Reject incomplete, failed, ignored, assumption-skipped, duplicate, foreign,
    and empty tests even when the shell exit is zero or a summary says OK.
    """
    require(expected in (MATRIX_TESTS if admitted is None else admitted) and isinstance(raw,str) and len(raw.encode()) <= MAX_LOG, 'Invalid instrumentation input')
    target_class, method = expected.split('#')
    statuses, fields, finals = [], {}, []
    in_result = False
    summaries = []
    for line in raw.splitlines():
        require(not finals or not line.strip(),'Unexpected content after terminal code')
        if re.match(r'^\s*(?:FAILURES!!!|INSTRUMENTATION_FAILED|INSTRUMENTATION_ABORTED|INSTRUMENTATION_RESULT: shortMsg=|INSTRUMENTATION_RESULT: longMsg=|Error:)',line):
            raise ValueError('Instrumentation error marker')
        m = re.fullmatch(r'INSTRUMENTATION_STATUS: ([^=]+)=(.*)',line)
        if m:
            require(not in_result and not finals, 'Unexpected status after terminal result')
            key,val = m.groups()
            require(key not in fields, 'Duplicate status field')
            fields[key] = val
        elif line.startswith('INSTRUMENTATION_STATUS_CODE:'):
            require(not in_result and not finals, 'Unexpected status code after terminal result')
            m = re.fullmatch(r'INSTRUMENTATION_STATUS_CODE: (-?\d+)',line)
            require(m is not None, 'Invalid status code')
            code = int(m[1])
            require(code in (0,1), 'Instrumentation failure or skip')
            require(fields.get('class') == target_class and fields.get('test') == method,
                    'Unexpected test identity')
            require(fields.get('numtests') == '1' and fields.get('current') == '1', 'Wrong executed test count')
            statuses.append(code)
            fields = {}
        elif line.startswith('INSTRUMENTATION_RESULT:'):
            require(not fields and not finals and not in_result and line.startswith('INSTRUMENTATION_RESULT: stream='), 'Malformed terminal result')
            in_result = True
        elif line.startswith('INSTRUMENTATION_CODE:'):
            require(in_result and not fields, 'No terminal result bundle')
            finals.append(line)
        elif re.fullmatch(r'\s*OK \(\d+ tests?\)\s*', line):
            require(in_result and not finals, 'Summary outside terminal result')
            summaries.append(line.strip())
        elif line.startswith('INSTRUMENTATION_'):
            raise ValueError('Unexpected instrumentation protocol marker')
    require(statuses == [1,0] and not fields and finals == ['INSTRUMENTATION_CODE: -1'] and summaries == ['OK (1 test)'],
            'Missing or inconsistent exact test completion')
    return {'test_id':expected,'passed':1,'failed':0,'skipped':0}


def adb(*args, **kwargs):
    return command('adb','-s',SERIAL,*args,**kwargs)


def installed_path(pkg):
    p = adb('shell','pm','path',pkg,check=False)
    lines = p.stdout.strip().splitlines()
    if not lines and p.returncode in (0,1) and not p.stderr.strip():
        return None
    require(p.returncode == 0 and len(lines) == 1 and re.fullmatch(r'package:/data/app/[A-Za-z0-9_./+=~-]+/base\.apk',lines[0]),
            'Unexpected installed package path')
    path = lines[0].removeprefix('package:')
    require('..' not in path.split('/'), 'Unsafe installed APK path')
    return path


def installed_hash(pkg):
    path = installed_path(pkg)
    require(path is not None,'Missing installed APK')
    fields = adb('shell','sha256sum',path).stdout.strip().split()
    require(len(fields) == 2 and fields[1] == path and re.fullmatch(r'[0-9a-f]{64}',fields[0]),'Unexpected installed hash')
    return fields[0]


def device(api=36):
    require(os.environ.get('GITHUB_ACTIONS') == 'true' and os.environ.get('RUNNER_OS') == 'Linux' and
            os.uname().machine == 'x86_64', 'Hosted Linux x86_64 runner required')
    lines = command('adb','devices').stdout.strip().splitlines()
    require(lines == ['List of devices attached',SERIAL+'\tdevice'], 'Require exactly one isolated emulator')
    props = {k:adb('shell','getprop',k).stdout.strip() for k in ('ro.kernel.qemu','ro.build.version.sdk','ro.product.cpu.abi','sys.boot_completed')}
    require(props == {'ro.kernel.qemu':'1','ro.build.version.sdk':str(api),'ro.product.cpu.abi':'x86_64','sys.boot_completed':'1'},'Wrong or unready emulator')
    require(adb('shell','id','-u').stdout.strip() == '2000','Unprivileged emulator shell required')
    fingerprint = adb('shell','getprop','ro.build.fingerprint').stdout.strip()
    require(0 < len(fingerprint) < 512 and '\n' not in fingerprint,'Invalid emulator fingerprint')
    return {'serial':SERIAL,'api':api,'abi':'x86_64','emulator':True,'shell_uid':2000,'fingerprint':fingerprint}


class ProfileMismatch(ValueError):
    """A recognized configuration mismatch, never an ADB transport failure."""


class RotationMismatch(ProfileMismatch):
    """Known rotation-state restoration, not malformed or failed readback."""


def profile_observation(profile, api=36):
    cfg=PROFILES[profile]
    def shell(*args):
        result=adb('shell',*args,timeout=10)
        require(not result.stderr.strip(), 'Configuration query transport warning/error')
        return result.stdout.strip()
    def match(ok, field, actual=None):
        if not ok:
            # Only export bounded, known configuration values; no arbitrary shell output.
            detail=f' ({actual})' if actual is not None else ''
            raise ProfileMismatch(f'{field} readback mismatch{detail}')
    match(f"Override size: {cfg['width']}x{cfg['height']}" in shell('wm','size').splitlines(),'Viewport')
    match(f"Override density: {cfg['density']}" in shell('wm','density').splitlines(),'Density')
    font=shell('settings','get','system','font_scale')
    match(font==cfg['font'],'Font')
    night=shell('cmd','uimode','night')
    mode=re.fullmatch(r'Night mode: (yes|no|auto|custom_schedule|custom_bedtime|unknown)',night)
    match(mode is not None and mode[1]==cfg['night'],'Theme',f"expected={cfg['night']} observed={mode[1] if mode else 'unrecognized'}")
    # Read and validate every field before allowing a rotation-only repair.
    sensor=shell('settings','get','system','accelerometer_rotation')
    user=shell('settings','get','system','user_rotation')
    wm=shell('wm','user-rotation') if api>=36 else None
    require(sensor in ('0','1') and user in ('0','1','2','3') and
            (wm is None or re.fullmatch(r'(?:free|lock [0-3])',wm) is not None), 'Malformed rotation readback')
    if sensor!='0' or user!=str(cfg['rotation']) or (wm is not None and wm!=f"lock {cfg['rotation']}"):
        raise RotationMismatch(f"Rotation readback mismatch (sensor={sensor}, user={user}, wm={wm})")
    return dict(cfg)


def request_rotation_lock(profile, api):
    cfg=PROFILES[profile]
    for args in [('settings','put','system','accelerometer_rotation','0'),
                 ('settings','put','system','user_rotation',str(cfg['rotation']))]:
        adb('shell',*args,timeout=10)
    if api>=36:
        adb('shell','wm','user-rotation','lock',str(cfg['rotation']),timeout=10)


def request_profile_lock(profile, api):
    request_rotation_lock(profile,api)
    adb('shell','cmd','uimode','night',PROFILES[profile]['night'],timeout=10)


def settle_profile(profile, api, *, reassert=False):
    # HookLab's stable-sample approach: repair only requested settings, before
    # executing a test. Post-test convergence is controlled separately below.
    deadline=time.monotonic()+30
    stable=0
    last=ProfileMismatch('Configuration did not converge')
    for poll in range(40):
        if poll==10 and reassert:
            request_profile_lock(profile,api)
            stable=0
        try:
            value=profile_observation(profile,api)
            stable+=1
            if stable==2: return value
        except ProfileMismatch as exc:
            last=exc
            stable=0
        if time.monotonic()>=deadline: break
        time.sleep(.25)
    raise last


def restore_profile_after_session(profile, api):
    # UiAutomation may restore rotation on disconnect. The test has already
    # passed; re-establish ONLY the exact host-owned landscape lock between
    # sessions. Never rerun a test, repair a different setting or mask ADB errors.
    try:
        settle_profile(profile,api)
        return False
    except RotationMismatch:
        if profile!='landscape' or api<36: raise
        try:
            profile_observation(profile,api)
        except RotationMismatch:
            request_rotation_lock(profile,api)
            settle_profile(profile,api)
            return True
        settle_profile(profile,api)
        return False


def restart_storage_witness():
    # Read only the two synthetic fixture files as the test-only package UID.
    # Do not export contents; a missing file or malformed digest is a failure.
    result={}
    for key,name in (('record','bkx-iq-process-restart'),('metadata','bkx-iq-process-restart-meta')):
        path=f'shared_prefs/{name}.xml'
        p=adb('shell','run-as',PACKAGE,'sha256sum',path,timeout=10)
        fields=p.stdout.strip().split()
        require(not p.stderr.strip() and len(fields)==2 and fields[1]==path and
                re.fullmatch(r'[0-9a-f]{64}',fields[0]) is not None,f'Restart storage witness invalid: {key}')
        result[key]=fields[0]
    return result


def verify_restart_storage(before,after):
    require(isinstance(before,dict) and set(before)=={'record','metadata'} and
            all(isinstance(v,str) and re.fullmatch(r'[0-9a-f]{64}',v) for v in before.values()) and
            before==after,'Missing or changed durable restart storage witness')


def configure_profile(profile, api=36):
    cfg=PROFILES[profile]
    for args in [('wm','size',f"{cfg['width']}x{cfg['height']}"),('wm','density',str(cfg['density'])),
                 ('settings','put','system','font_scale',cfg['font'])]:
        adb('shell',*args,timeout=10)
    request_profile_lock(profile,api)
    return settle_profile(profile,api,reassert=True)


def await_process_absence():
    # ADB exit 1 with empty stdout/stderr is the only admitted absence result.
    # Never mistake transport errors or a malformed process query for process death.
    stable=0
    for _ in range(20):
        result=adb('shell','pidof',PACKAGE,timeout=10,check=False)
        value=result.stdout.strip()
        require(not result.stderr.strip(),'Restart process query transport failure')
        if result.returncode==1 and not value:
            stable+=1
            if stable==2: return stable
        else:
            require(result.returncode==0 and re.fullmatch(r'[1-9][0-9]*(?:\s+[1-9][0-9]*)*',value) is not None,
                    'Restart process query invalid')
            stable=0
        time.sleep(.25)
    raise ValueError('Test process did not become stably absent')

def failure_diagnostics(out):
    # Only retain exception class names and log tags, never whole logcat lines.
    # Raw instrumentation is restricted to the fresh synthetic fixture roster.
    try:
        p = adb('logcat','-d','-t','200','-s','AndroidRuntime:E',timeout=15,check=False)
        names = sorted(set(re.findall(r'\b(?:java|android|androidx|kotlin|com\.mikeyphw)\.[\w.$]+(?:Exception|Error)\b',p.stdout)))
        dump(out/'diagnostics.json',{'logcat_exit':p.returncode,'exception_classes':names[:100]})
    except (OSError,ValueError,subprocess.SubprocessError):
        dump(out/'diagnostics.json',{'logcat_exit':None,'exception_classes':[]})


def run_case(folder, out, edition, bind, tools, campaign="foundation", case=None):
    roster = case['roster'] if case else campaign_roster(campaign)
    if case: require(case['edition']==edition and campaign=='stgui13m','Matrix case mismatch')
    def target(): return device(case['api']) if case else device()
    new_dir(out)
    state = {'schema':'bkx-hosted-execution-v1',**bind,'edition':edition,'abi':'x86_64',
             'scope':'hosted-emulator-only','campaign':campaign,'physical_device_qualified':False,'release_qualified':False,
             'root_qualified':False,'live_provider_qualified':False,'status':'NOT_RUN','tests':[], 'cleanup':False}
    if case: state['matrix_case']=case
    dump(out/'execution.json',state)
    owned = []
    verified_target = False
    stage = 'artifact-admission'
    try:
        r = pair_receipt(folder,edition,bind,tools)
        state['pair_sha256'] = sha(folder/'pair.json')
        state['producer_sha256'] = sha(folder/'producer.json')
        state['verified_signers'] = {'app':r['signing_certificate_sha256'],'test':r['signing_certificate_sha256']}
        stage = 'device-admission'
        state['device'] = target()
        require(all(installed_path(pkg) is None for pkg in (PRODUCTION,PRODUCTION+'.test',PACKAGE,PACKAGE+'.test')),'Nonfresh emulator refused')
        verified_target = True
        if case:
            stage = 'profile-configuration'
            state['profile_before']=configure_profile(case['profile'],case['api'])
        stage = 'installation'
        for name,pkg in (('app.apk',PACKAGE),('test.apk',PACKAGE+'.test')):
            # A failed install can still leave state; cleanup only packages proven absent before this run.
            require(target() == state['device'] and installed_path(pkg) is None,'Device or installation state changed before install')
            owned.append(pkg)
            p = adb('install','-t',folder/name,timeout=180)
            require('Success' in p.stdout.splitlines(),'APK installation not acknowledged')
        expected = {PACKAGE:r['app_sha256'],PACKAGE+'.test':r['test_apk_sha256']}
        if case:
            stage = 'post-install-profile'
            request_profile_lock(case['profile'],case['api'])
            state['profile_before']=settle_profile(case['profile'],case['api'],reassert=True)
        def observe():
            require(target() == state['device'],'Device identity changed')
            require(installed_path(PRODUCTION) is None and installed_path(PRODUCTION+'.test') is None,'Production APK unexpectedly present')
            if case: settle_profile(case['profile'],case['api'])
            actual = {pkg:installed_hash(pkg) for pkg in expected}
            require(actual == expected,'Installed APK bytes differ')
            return actual
        stage = 'installed-identity'
        state['installed_before'] = observe()
        stage = 'runner-registration'
        runners = adb('shell','pm','list','instrumentation').stdout.splitlines()
        require([line for line in runners if PACKAGE in line] == [f'instrumentation:{RUNNER} (target={PACKAGE})'],'Installed runner mismatch')
        for i,test in enumerate(roster):
            stage = 'instrumentation-transport'
            logfile = out/f'test-{i+1}.txt'
            args=[]
            if case:
                stage = 'pre-test-profile'
                settle_profile(case['profile'],case['api'],reassert=True)
                args=['-e','bkxIqProfile',case['profile'],'-e','bkxIqApi',str(case['api'])]
                if test in RESTART_ROSTER:
                    args += ['-e','bkxIqRestartNonce',nonce_for(case,'picker-process-restart')]
                    if test==RESTART_ROSTER[1]:
                        require(roster[i-1]==RESTART_ROSTER[0],'Restart order mismatch')
                        stage = 'process-restart'
                        adb('shell','am','force-stop',PACKAGE)
                        state['restart_absence_samples']=await_process_absence()
                        state['restart_storage_after']=restart_storage_witness()
                        verify_restart_storage(state.get('restart_storage_before'),state['restart_storage_after'])
                if test in METRICS:
                    adb('shell','run-as',PACKAGE,'rm','-f','files/bkx-iq-metrics.json')
                    args += ['-e','bkxIqNonce',nonce_for(case,test)]
            stage = 'instrumentation-transport'
            started=time.monotonic_ns()
            try:
                p = adb('shell','am','instrument','-w','-r','-e','class',test,*args,RUNNER,timeout=180,check=False)
                raw,rc = p.stdout + ('\n' + p.stderr if p.stderr else ''), p.returncode
            except subprocess.TimeoutExpired as exc:
                raw = (exc.stdout or b'').decode('utf-8','replace') if isinstance(exc.stdout,bytes) else (exc.stdout or '')
                rc = 124
            elapsed=time.monotonic_ns()-started
            data = raw.encode('utf-8')
            logfile.write_bytes(data[:MAX_LOG])
            record = {'test_id':test,'exit_code':rc,'output_sha256':sha(logfile),'output_truncated':len(data)>MAX_LOG}
            state['tests'].append(record)
            require(rc == 0 and not record['output_truncated'],'Instrumentation transport failed or output truncated')
            stage = 'instrumentation-result'
            parse_instrumentation(raw,test)
            if case:
                record['wall_ns']=elapsed
                record['runner_us']=runner_time(raw)
                if test==RESTART_ROSTER[0]:
                    stage = 'restart-storage-prepared'
                    state['restart_storage_before']=restart_storage_witness()
                if test in METRICS:
                    metric=adb('exec-out','run-as',PACKAGE,'cat','files/bkx-iq-metrics.json').stdout
                    require(len(metric.encode())<=65536,'Oversize measurement')
                    path=out/f'metrics-{i+1}.json'
                    path.write_text(metric)
                    metric_receipt(load(path),case,test)
                    record['metrics_sha256']=sha(path)
            if case:
                stage = 'post-test-profile'
                require(target() == state['device'],'Device identity changed after instrumentation')
                record['rotation_reasserted']=restore_profile_after_session(case['profile'],case['api'])
            stage = 'installed-identity'
            observe()
        state['installed_after'] = observe()
        if case: state['profile_after']=settle_profile(case['profile'],case['api'])
        state['status'] = 'PASS'
    except (OSError,ValueError,KeyError,TypeError,zipfile.BadZipFile,subprocess.SubprocessError) as exc:
        state['status'] = 'FAIL'
        state['error'] = str(exc)[:500]
        state['failure_kind'] = stage
        if state['tests'] and stage.startswith('instrumentation-'):
            state['failure_test'] = state['tests'][-1]['test_id']
        if verified_target:
            try:
                if target() == state['device']:
                    failure_diagnostics(out)
            except (OSError,ValueError,subprocess.SubprocessError):
                pass
    finally:
        if verified_target:
            try:
                require(target() == state['device'],'Device changed before cleanup')
                cleanup_ok = True
                for pkg in reversed(owned):
                    try:
                        require(target() == state['device'],'Device changed before cleanup')
                        if installed_path(pkg) is not None:
                            p = adb('uninstall',pkg,timeout=60)
                            require('Success' in p.stdout.splitlines(),'Cleanup uninstall not acknowledged')
                    except (OSError,ValueError,subprocess.SubprocessError):
                        cleanup_ok = False
                require(target() == state['device'],'Device changed after cleanup')
                state['cleanup'] = cleanup_ok and all(installed_path(pkg) is None for pkg in (PACKAGE,PACKAGE+'.test',PRODUCTION,PRODUCTION+'.test'))
            except (OSError,ValueError,subprocess.SubprocessError):
                state['cleanup'] = False
        if not state['cleanup']:
            if state['status'] == 'PASS':
                state['failure_kind'] = 'cleanup'
                state['error'] = 'Owned package cleanup could not be verified'
            state['status'] = 'FAIL'
        dump(out/'execution.json',state)
    require(state['status'] == 'PASS',f"Hosted execution failed at {state.get('failure_kind','unknown')}; see bounded evidence")


def verify(folder,out,edition,bind,campaign="foundation",case=None):
    roster = case['roster'] if case else campaign_roster(campaign)
    r = pair_receipt(folder,edition,bind)
    file_members(out, ('execution.json',*(f'test-{i+1}.txt' for i in range(len(roster))),*(f'metrics-{i+1}.json' for i,t in enumerate(roster) if case and t in METRICS)))
    s = load(out/'execution.json')
    required = {'schema':'bkx-hosted-execution-v1',**bind,'edition':edition,'abi':'x86_64',
                'scope':'hosted-emulator-only','campaign':campaign,'physical_device_qualified':False,'release_qualified':False,
                'root_qualified':False,'live_provider_qualified':False,'status':'PASS','cleanup':True,
                'pair_sha256':sha(folder/'pair.json'),'producer_sha256':sha(folder/'producer.json')}
    require(all(s.get(k) == v for k,v in required.items()),'Execution identity or acceptance mismatch')
    expected = {PACKAGE:r['app_sha256'],PACKAGE+'.test':r['test_apk_sha256']}
    require(s.get('verified_signers') == {'app':r['signing_certificate_sha256'],'test':r['signing_certificate_sha256']}, 'Verified signer evidence mismatch')
    require(s.get('installed_before') == expected == s.get('installed_after'),'Installed byte evidence mismatch')
    if case:
        require(case['edition']==edition and campaign=='stgui13m' and s.get('matrix_case')==case,'Wrong matrix case')
        require(s.get('profile_before')==PROFILES[case['profile']]==s.get('profile_after'),'Profile evidence mismatch')
        if RESTART_ROSTER[1] in roster:
            require(type(s.get('restart_absence_samples')) is int and s['restart_absence_samples']==2,'Missing stable process-absence witness')
            verify_restart_storage(s.get('restart_storage_before'),s.get('restart_storage_after'))
        else: require(not any(k in s for k in ('restart_absence_samples','restart_storage_before','restart_storage_after')),'Unexpected restart witness')
    else: require('matrix_case' not in s,'Matrix receipt cannot satisfy nonmatrix campaign')
    d = s['device']
    require(all(d.get(k)==v for k,v in {'serial':SERIAL,'api':case['api'] if case else 36,'abi':'x86_64','emulator':True,'shell_uid':2000}.items()) and
            isinstance(d.get('fingerprint'),str) and 0<len(d['fingerprint'])<512,'Invalid device evidence')
    require(isinstance(s['tests'],list) and len(s['tests']) == len(roster),'Missing or extra tests')
    observations=[]
    for i,test in enumerate(roster):
        path = regular(out/f'test-{i+1}.txt',MAX_LOG)
        expected_record={'test_id':test,'exit_code':0,'output_sha256':sha(path),'output_truncated':False}
        raw=path.read_text()
        parse_instrumentation(raw,test)
        if case:
            record=s['tests'][i]
            wall=record.get('wall_ns')
            require(type(wall) is int and 0<wall<=190000000000,'Invalid wall duration')
            rotation_reasserted=record.get('rotation_reasserted')
            require(type(rotation_reasserted) is bool and (not rotation_reasserted or case['profile']=='landscape' and case['api']>=36),'Invalid session rotation witness')
            expected_record.update(wall_ns=wall,runner_us=runner_time(raw),rotation_reasserted=rotation_reasserted)
            observation={'test_id':test,'wall_ns':wall,'runner_us':expected_record['runner_us']}
            if test in METRICS:
                metric_path=regular(out/f'metrics-{i+1}.json',65536)
                expected_record['metrics_sha256']=sha(metric_path)
                observation['metrics']=metric_receipt(load(metric_path),case,test)
            observations.append(observation)
        require(s['tests'][i] == expected_record,'Test receipt mismatch')
    return {'edition':edition,'test_ids':list(roster),'passed':len(roster),'failed':0,'skipped':0,
            'execution_sha256':sha(out/'execution.json'),'pair_sha256':sha(folder/'pair.json'),**({'case':case,'device':d,'observations':observations} if case else {})}


def aggregate(pairs, evidence, out, bind, campaign="foundation"):
    campaign_roster(campaign)
    shared_pairs(pairs,bind)
    exact_members(evidence,EDITIONS)
    rows = [verify(pairs/edition,evidence/edition,edition,bind,campaign) for edition in EDITIONS]
    dump(out,{'schema':'bkx-hosted-aggregate-v1',**bind,'status':'PASS','scope':'hosted-emulator-only','campaign':campaign,
              'editions':rows,'passed':sum(r['passed'] for r in rows),'failed':0,'skipped':0,
              'physical_device_qualified':False,'release_qualified':False,'root_qualified':False,
              'live_provider_qualified':False,'arm64_parity_qualified':False})


def baseline_summary(rows):
    # Keep incomparable OS images, editions and configurations separate. Three
    # independent same-run samples are planned for API36 standard measurements.
    groups={}
    for row in rows:
        c=row['case']
        for obs in row['observations']:
            if 'metrics' not in obs: continue
            key=(c['edition'],c['api'],c['profile'],row['device']['fingerprint'],obs['test_id'])
            groups.setdefault(key,[]).append({'case':c['id'],**obs['metrics'],
                                              'wall_ns':obs['wall_ns'],'runner_us':obs['runner_us']})
    result=[]
    for (edition,api,profile,fingerprint,test),samples in sorted(groups.items()):
        require(len({s['case'] for s in samples})==len(samples),'Duplicate performance sample')
        stats={}
        for name in sorted(set(samples[0])-{'case'}):
            values=[s[name] for s in samples]
            stats[name]={'min':min(values),'median':median(values),'max':max(values)}
        result.append({'edition':edition,'api':api,'profile':profile,'fingerprint':fingerprint,'test_id':test,
                       'sample_count':len(samples),'status':'BASELINE_SAMPLES' if len(samples)>=3 else 'OBSERVATIONS_ONLY',
                       'statistics':stats,'sample_cases':[s['case'] for s in samples]})
    return result


def atomic_summary(out,value):
    require(not out.is_symlink(),'Symlink summary destination')
    fd,tmp=tempfile.mkstemp(prefix='.bkx-summary-',dir=out.parent)
    try:
        with os.fdopen(fd,'w') as f:
            json.dump(value,f,sort_keys=True,indent=2,allow_nan=False);f.write('\n');f.flush();os.fsync(f.fileno())
        os.replace(tmp,out)
    finally:
        if os.path.exists(tmp): os.unlink(tmp)


def matrix_aggregate(pairs,evidence,out,bind,plan):
    atomic_summary(out,{'schema':'bkx-hosted-matrix-aggregate-v1',**bind,'status':'NOT_QUALIFIED'})
    require(plan['cases'] and all(plan.get(k)==v for k,v in bind.items()),'Invalid matrix plan binding')
    require(len({c['id'] for c in plan['cases']})==len(plan['cases']),'Duplicate matrix cases')
    shared_pairs(pairs,bind)
    exact_members(evidence,[c['id'] for c in plan['cases']])
    rows=[]
    for c in plan['cases']:
        case=select_case(plan,c['id'])
        rows.append(verify(pairs/c['edition'],evidence/c['id'],c['edition'],bind,'stgui13m',case))
    atomic_summary(out,{'schema':'bkx-hosted-matrix-aggregate-v1',**bind,'status':'PASS','plan_sha256':plan_digest(plan),
              'impact':plan['impact'],'cases':rows,'passed':sum(r['passed'] for r in rows),'failed':0,'skipped':0,
              'scope':'hosted-emulator-only',
              'performance_scope':'observations-only-no-regression-thresholds','performance_baselines':baseline_summary(rows),
              'physical_device_qualified':False,'release_qualified':False,'root_qualified':False,
              'live_provider_qualified':False,'arm64_parity_qualified':False})


def main():
    p = argparse.ArgumentParser(description=__doc__)
    sub = p.add_subparsers(dest='op',required=True)
    pub = sub.add_parser('publish')
    for k in ('build','receipts','out'): pub.add_argument('--'+k,type=Path,required=True)
    for op in ('run','verify'):
        s = sub.add_parser(op)
        s.add_argument('--edition',choices=EDITIONS,required=True)
        s.add_argument('--campaign',choices=CAMPAIGNS,default='foundation')
        for k in ('pair','out'): s.add_argument('--'+k,type=Path,required=True)
        if op == 'run': s.add_argument('--tools',type=Path,required=True)
    agg = sub.add_parser('aggregate')
    agg.add_argument('--campaign',choices=CAMPAIGNS,default='foundation')
    for k in ('pairs','evidence','out'): agg.add_argument('--'+k,type=Path,required=True)
    for op in ('matrix-plan','matrix-run','matrix-verify','matrix-aggregate'):
        m=sub.add_parser(op)
        m.add_argument('--mode',choices=('auto','fast','extended'),default='auto')
        m.add_argument('--base',default='')
        if op in ('matrix-run','matrix-verify'):
            m.add_argument('--case',required=True)
            for k in ('pair','out'): m.add_argument('--'+k,type=Path,required=True)
            if op=='matrix-run': m.add_argument('--tools',type=Path,required=True)
        if op=='matrix-aggregate':
            for k in ('pairs','evidence','out'): m.add_argument('--'+k,type=Path,required=True)
    a = p.parse_args()
    try:
        b = binding()
        if a.op.startswith('matrix-'):
            plan=matrix_plan(a.mode,a.base,b)
            if a.op!='matrix-plan':
                require(os.environ.get('BKX_MATRIX_PLAN_SHA256')==plan_digest(plan),'Matrix plan binding mismatch')
            if a.op=='matrix-plan':
                print(json.dumps({'plan':plan,'plan_sha256':plan_digest(plan),'matrix':{'include':[{k:c[k] for k in ('id','edition','api','profile')} for c in plan['cases']]}},sort_keys=True))
            elif a.op=='matrix-aggregate': matrix_aggregate(a.pairs,a.evidence,a.out,b,plan)
            else:
                c=select_case(plan,a.case)
                if a.op=='matrix-run': run_case(a.pair,a.out,c['edition'],b,a.tools,'stgui13m',c)
                else: print(json.dumps(verify(a.pair,a.out,c['edition'],b,'stgui13m',c),sort_keys=True))
        elif a.op == 'publish': publish(a.build,a.receipts,a.out,b)
        elif a.op == 'run': run_case(a.pair,a.out,a.edition,b,a.tools,a.campaign)
        elif a.op == 'verify': print(json.dumps(verify(a.pair,a.out,a.edition,b,a.campaign),sort_keys=True))
        else: aggregate(a.pairs,a.evidence,a.out,b,a.campaign)
    except (OSError,ValueError,KeyError,TypeError,zipfile.BadZipFile,subprocess.SubprocessError) as exc:
        p.exit(2,f'BKX_HOSTED_INSTRUMENTATION_REJECTED: {exc}\n')


if __name__ == '__main__': main()
