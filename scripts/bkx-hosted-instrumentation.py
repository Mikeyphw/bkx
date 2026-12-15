#!/usr/bin/env python3
"""IQ05–14: isolated hosted emulator adapter, not a physical device runner.

Build verification is shared with IQ01–04. This adapter admits only same-run
APK pairs and a source-defined exact campaign roster on a fresh API36 x86_64 AVD. The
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
        require(PAIR['check_badging'](PAIR['run'](aapt,'dump','badging',folder/'app.apk'),
                PAIR['run'](aapt,'dump','badging',folder/'test.apk'),'x86_64') == PACKAGE, 'Package identity mismatch')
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


def parse_instrumentation(raw, expected):
    """One exact method per invocation; AndroidJUnitRunner raw status protocol.

    Reject incomplete, failed, ignored, assumption-skipped, duplicate, foreign,
    and empty tests even when the shell exit is zero or a summary says OK.
    """
    require(expected in STGUI13M_ROSTER and isinstance(raw,str) and len(raw.encode()) <= MAX_LOG, 'Invalid instrumentation input')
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


def device():
    require(os.environ.get('GITHUB_ACTIONS') == 'true' and os.environ.get('RUNNER_OS') == 'Linux' and
            os.uname().machine == 'x86_64', 'Hosted Linux x86_64 runner required')
    lines = command('adb','devices').stdout.strip().splitlines()
    require(lines == ['List of devices attached',SERIAL+'\tdevice'], 'Require exactly one isolated emulator')
    props = {k:adb('shell','getprop',k).stdout.strip() for k in ('ro.kernel.qemu','ro.build.version.sdk','ro.product.cpu.abi','sys.boot_completed')}
    require(props == {'ro.kernel.qemu':'1','ro.build.version.sdk':'36','ro.product.cpu.abi':'x86_64','sys.boot_completed':'1'},'Wrong or unready emulator')
    require(adb('shell','id','-u').stdout.strip() == '2000','Unprivileged emulator shell required')
    fingerprint = adb('shell','getprop','ro.build.fingerprint').stdout.strip()
    require(0 < len(fingerprint) < 512 and '\n' not in fingerprint,'Invalid emulator fingerprint')
    return {'serial':SERIAL,'api':36,'abi':'x86_64','emulator':True,'shell_uid':2000,'fingerprint':fingerprint}


def failure_diagnostics(out):
    # Only retain exception class names and log tags, never whole logcat lines.
    # Raw instrumentation is restricted to the fresh synthetic fixture roster.
    try:
        p = adb('logcat','-d','-t','200','-s','AndroidRuntime:E',timeout=15,check=False)
        names = sorted(set(re.findall(r'\b(?:java|android|androidx|kotlin|com\.mikeyphw)\.[\w.$]+(?:Exception|Error)\b',p.stdout)))
        dump(out/'diagnostics.json',{'logcat_exit':p.returncode,'exception_classes':names[:100]})
    except (OSError,ValueError,subprocess.SubprocessError):
        dump(out/'diagnostics.json',{'logcat_exit':None,'exception_classes':[]})


def run_case(folder, out, edition, bind, tools, campaign="foundation"):
    roster = campaign_roster(campaign)
    new_dir(out)
    state = {'schema':'bkx-hosted-execution-v1',**bind,'edition':edition,'abi':'x86_64',
             'scope':'hosted-emulator-only','campaign':campaign,'physical_device_qualified':False,'release_qualified':False,
             'root_qualified':False,'live_provider_qualified':False,'status':'NOT_RUN','tests':[], 'cleanup':False}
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
        state['device'] = device()
        require(all(installed_path(pkg) is None for pkg in (PRODUCTION,PRODUCTION+'.test',PACKAGE,PACKAGE+'.test')),'Nonfresh emulator refused')
        verified_target = True
        stage = 'installation'
        for name,pkg in (('app.apk',PACKAGE),('test.apk',PACKAGE+'.test')):
            # A failed install can still leave state; cleanup only packages proven absent before this run.
            require(device() == state['device'] and installed_path(pkg) is None,'Device or installation state changed before install')
            owned.append(pkg)
            p = adb('install','-t',folder/name,timeout=180)
            require('Success' in p.stdout.splitlines(),'APK installation not acknowledged')
        expected = {PACKAGE:r['app_sha256'],PACKAGE+'.test':r['test_apk_sha256']}
        def observe():
            require(device() == state['device'],'Device identity changed')
            require(installed_path(PRODUCTION) is None and installed_path(PRODUCTION+'.test') is None,'Production APK unexpectedly present')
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
            try:
                p = adb('shell','am','instrument','-w','-r','-e','class',test,RUNNER,timeout=180,check=False)
                raw,rc = p.stdout + ('\n' + p.stderr if p.stderr else ''), p.returncode
            except subprocess.TimeoutExpired as exc:
                raw = (exc.stdout or b'').decode('utf-8','replace') if isinstance(exc.stdout,bytes) else (exc.stdout or '')
                rc = 124
            data = raw.encode('utf-8')
            logfile.write_bytes(data[:MAX_LOG])
            record = {'test_id':test,'exit_code':rc,'output_sha256':sha(logfile),'output_truncated':len(data)>MAX_LOG}
            state['tests'].append(record)
            require(rc == 0 and not record['output_truncated'],'Instrumentation transport failed or output truncated')
            stage = 'instrumentation-result'
            parse_instrumentation(raw,test)
            stage = 'installed-identity'
            observe()
        state['installed_after'] = observe()
        state['status'] = 'PASS'
    except (OSError,ValueError,KeyError,zipfile.BadZipFile,subprocess.SubprocessError) as exc:
        state['status'] = 'FAIL'
        state['error'] = str(exc)[:500]
        state['failure_kind'] = stage
        if verified_target:
            try:
                if device() == state['device']:
                    failure_diagnostics(out)
            except (OSError,ValueError,subprocess.SubprocessError):
                pass
    finally:
        if verified_target:
            try:
                require(device() == state['device'],'Device changed before cleanup')
                cleanup_ok = True
                for pkg in reversed(owned):
                    try:
                        require(device() == state['device'],'Device changed before cleanup')
                        if installed_path(pkg) is not None:
                            p = adb('uninstall',pkg,timeout=60)
                            require('Success' in p.stdout.splitlines(),'Cleanup uninstall not acknowledged')
                    except (OSError,ValueError,subprocess.SubprocessError):
                        cleanup_ok = False
                require(device() == state['device'],'Device changed after cleanup')
                state['cleanup'] = cleanup_ok and all(installed_path(pkg) is None for pkg in (PACKAGE,PACKAGE+'.test',PRODUCTION,PRODUCTION+'.test'))
            except (OSError,ValueError,subprocess.SubprocessError):
                state['cleanup'] = False
        if not state['cleanup']:
            if state['status'] == 'PASS':
                state['failure_kind'] = 'cleanup'
                state['error'] = 'Owned package cleanup could not be verified'
            state['status'] = 'FAIL'
        dump(out/'execution.json',state)
    require(state['status'] == 'PASS','Hosted execution failed; see bounded evidence')


def verify(folder,out,edition,bind,campaign="foundation"):
    roster = campaign_roster(campaign)
    r = pair_receipt(folder,edition,bind)
    file_members(out, ('execution.json',*(f'test-{i+1}.txt' for i in range(len(roster)))))
    s = load(out/'execution.json')
    required = {'schema':'bkx-hosted-execution-v1',**bind,'edition':edition,'abi':'x86_64',
                'scope':'hosted-emulator-only','campaign':campaign,'physical_device_qualified':False,'release_qualified':False,
                'root_qualified':False,'live_provider_qualified':False,'status':'PASS','cleanup':True,
                'pair_sha256':sha(folder/'pair.json'),'producer_sha256':sha(folder/'producer.json')}
    require(all(s.get(k) == v for k,v in required.items()),'Execution identity or acceptance mismatch')
    expected = {PACKAGE:r['app_sha256'],PACKAGE+'.test':r['test_apk_sha256']}
    require(s.get('verified_signers') == {'app':r['signing_certificate_sha256'],'test':r['signing_certificate_sha256']}, 'Verified signer evidence mismatch')
    require(s.get('installed_before') == expected == s.get('installed_after'),'Installed byte evidence mismatch')
    d = s['device']
    require(all(d.get(k)==v for k,v in {'serial':SERIAL,'api':36,'abi':'x86_64','emulator':True,'shell_uid':2000}.items()) and
            isinstance(d.get('fingerprint'),str) and 0<len(d['fingerprint'])<512,'Invalid device evidence')
    require(isinstance(s['tests'],list) and len(s['tests']) == len(roster),'Missing or extra tests')
    for i,test in enumerate(roster):
        path = regular(out/f'test-{i+1}.txt',MAX_LOG)
        require(s['tests'][i] == {'test_id':test,'exit_code':0,'output_sha256':sha(path),'output_truncated':False},'Test receipt mismatch')
        parse_instrumentation(path.read_text(),test)
    return {'edition':edition,'test_ids':list(roster),'passed':len(roster),'failed':0,'skipped':0,
            'execution_sha256':sha(out/'execution.json'),'pair_sha256':sha(folder/'pair.json')}


def aggregate(pairs, evidence, out, bind, campaign="foundation"):
    campaign_roster(campaign)
    shared_pairs(pairs,bind)
    exact_members(evidence,EDITIONS)
    rows = [verify(pairs/edition,evidence/edition,edition,bind,campaign) for edition in EDITIONS]
    dump(out,{'schema':'bkx-hosted-aggregate-v1',**bind,'status':'PASS','scope':'hosted-emulator-only','campaign':campaign,
              'editions':rows,'passed':sum(r['passed'] for r in rows),'failed':0,'skipped':0,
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
    a = p.parse_args()
    try:
        b = binding()
        if a.op == 'publish': publish(a.build,a.receipts,a.out,b)
        elif a.op == 'run': run_case(a.pair,a.out,a.edition,b,a.tools,a.campaign)
        elif a.op == 'verify': print(json.dumps(verify(a.pair,a.out,a.edition,b,a.campaign),sort_keys=True))
        else: aggregate(a.pairs,a.evidence,a.out,b,a.campaign)
    except (OSError,ValueError,KeyError,TypeError,zipfile.BadZipFile,subprocess.SubprocessError) as exc:
        p.exit(2,f'BKX_HOSTED_INSTRUMENTATION_REJECTED: {exc}\n')


if __name__ == '__main__': main()
