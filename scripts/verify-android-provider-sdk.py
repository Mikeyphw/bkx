"""Targeted, no-Gradle Android public SDK gate for provider recovery.

Requires a real independently pinned SDK android.jar, kotlinc, and the
compiler's coroutines runtime. The existing serialization annotation-only
host fixture is used for model annotations; no Android class is mocked.
This is not full Android compilation, lint, or device qualification.
"""
from __future__ import annotations

import argparse
import hashlib
import os
import shutil
import subprocess
import tempfile
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
ANDROID = ROOT / "android/BKX.Android"
MAIN = ANDROID / "app/src/main/java/com/mikeyphw/bkx/android"
SOURCES = [
    'core/files/StorageEndpoints.kt',
    'core/files/AndroidPathPolicy.kt',
    'core/files/SafModels.kt',
    'core/files/SafFileAccessPort.kt',
    'core/files/StagedFilePlanner.kt',
    'core/files/FilesystemBrowserModels.kt',
    'core/remotes/RcloneModels.kt',
    'core/files/ProviderStagingPort.kt',
    'core/files/ProviderStagingSafety.kt',
    'core/backup/BackupModels.kt',
    'core/backup/SnapshotBackupModels.kt',
    'core/settings/BkxSettings.kt',
    'root/RootExecutionPolicy.kt',
    'core/files/ProviderDestinationPort.kt',
    'core/files/ExternalPickerPolicy.kt',
    'root/RootRouteSession.kt',
    'core/files/RemovableVolumePolicy.kt',
    'core/files/ProviderDescriptorProtocol.kt',
    'core/files/SavedStoragePolicy.kt',
    'core/files/RecoveryDirectorySync.kt',
    'files/AndroidRecoveryDirectorySync.kt',
    'files/AndroidProviderDestinationManager.kt',
    'files/AndroidSafFileAccessAdapter.kt',
    'core/files/VolumeBackupTrigger.kt',
    'storage/AndroidVolumeAttachment.kt',
    'storage/AndroidVolumeTriggerIngress.kt',
    'automation/VolumeTriggerStore.kt',
]


# Reviewed STG10-STG12/HF01 framework additions (not the entire app API roster).
API_MEMBERS = {
    "android/content/Context": {"getFilesDir()Ljava/io/File;": 1},
    "android/content/Intent": {
        "FLAG_GRANT_READ_URI_PERMISSION": 1,
        "FLAG_GRANT_WRITE_URI_PERMISSION": 1,
        "FLAG_GRANT_PERSISTABLE_URI_PERMISSION": 19,
    },
    "android/net/Uri": {"parse(Ljava/lang/String;)Landroid/net/Uri;": 1},
    "android/os/Build$VERSION": {"SDK_INT": 4},
    "android/system/Os": {
        "lstat(Ljava/lang/String;)Landroid/system/StructStat;": 21,
        "open(Ljava/lang/String;II)Ljava/io/FileDescriptor;": 21,
        "fstat(Ljava/io/FileDescriptor;)Landroid/system/StructStat;": 21,
        "fsync(Ljava/io/FileDescriptor;)V": 21,
        "close(Ljava/io/FileDescriptor;)V": 21,
    },
    "android/system/OsConstants": {
        "O_RDONLY": 21, "O_NOFOLLOW": 21, "O_NONBLOCK": 21,
        "S_ISDIR(I)Z": 21, "O_CLOEXEC": 27,
    },
    "android/system/StructStat": {"st_dev": 21, "st_ino": 21, "st_mode": 21},
}


STG13_API_MEMBERS = {
    'android/os/storage/StorageManager': {'getStorageVolumes()Ljava/util/List;': 24, 'getStorageVolume(Ljava/io/File;)Landroid/os/storage/StorageVolume;': 24},
    'android/os/storage/StorageVolume': {'getUuid()Ljava/lang/String;': 24, 'isRemovable()Z': 24, 'isPrimary()Z': 24, 'getState()Ljava/lang/String;': 24},
    'android/app/job/JobInfo$Builder': {'<init>(ILandroid/content/ComponentName;)V': 21, 'setExtras(Landroid/os/PersistableBundle;)Landroid/app/job/JobInfo$Builder;': 21, 'setMinimumLatency(J)Landroid/app/job/JobInfo$Builder;': 21, 'build()Landroid/app/job/JobInfo;': 21},
    'android/app/job/JobScheduler': {'schedule(Landroid/app/job/JobInfo;)I': 21, 'cancel(I)V': 21, 'RESULT_SUCCESS': 21},
    'android/app/job/JobParameters': {'getJobId()I': 21, 'getExtras()Landroid/os/PersistableBundle;': 21},
    'android/app/job/JobService': {'onStartJob(Landroid/app/job/JobParameters;)Z': 21, 'onStopJob(Landroid/app/job/JobParameters;)Z': 21, 'jobFinished(Landroid/app/job/JobParameters;Z)V': 21},
    'android/content/BroadcastReceiver': {'goAsync()Landroid/content/BroadcastReceiver$PendingResult;': 11},
    'android/content/BroadcastReceiver$PendingResult': {'finish()V': 11},
    'android/os/SystemClock': {'elapsedRealtime()J': 1},
    'android/content/Context': {'getSystemService(Ljava/lang/Class;)Ljava/lang/Object;': 23, 'getSharedPreferences(Ljava/lang/String;I)Landroid/content/SharedPreferences;': 1},
    'android/content/SharedPreferences$Editor': {'commit()Z': 1},
}


# STG14 persistence/diagnostic and STG15 access checks; hosted lint still owns UI flow.
STG14_STG15_API_MEMBERS = {
    'android/content/Context': {'getApplicationContext()Landroid/content/Context;': 1, 'MODE_PRIVATE': 1},
    'android/content/SharedPreferences': {'getString(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;': 1, 'edit()Landroid/content/SharedPreferences$Editor;': 1},
    'android/content/SharedPreferences$Editor': {'putString(Ljava/lang/String;Ljava/lang/String;)Landroid/content/SharedPreferences$Editor;': 1},
    'android/content/ClipData': {'newPlainText(Ljava/lang/CharSequence;Ljava/lang/CharSequence;)Landroid/content/ClipData;': 11},
    'android/content/ClipboardManager': {'setPrimaryClip(Landroid/content/ClipData;)V': 11},
    'java/io/File': {'canExecute()Z': 9},
}


def check_api_versions(path: Path, digest: str) -> None:
    if hashlib.sha256(path.read_bytes()).hexdigest() != digest:
        raise SystemExit("Android API level database digest mismatch")
    classes = {node.attrib["name"]: node for node in ET.parse(path).getroot().findall("class")}
    for name, members in [*API_MEMBERS.items(), *STG13_API_MEMBERS.items(), *STG14_STG15_API_MEMBERS.items()]:
        cls = classes[name]
        actual = {node.attrib["name"]: int(node.get("since", cls.attrib["since"])) for node in cls if node.tag in {"method", "field"}}
        for member, expected in members.items():
            if actual.get(member) != expected:
                raise SystemExit(f"API review changed: {name}.{member}: {actual.get(member)} != {expected}")
    print(f"STG13 API-level inventory: {sum(map(len, STG13_API_MEMBERS.values()))} framework members at minSdk 24 or earlier")
    print(f"STG14/STG15 API-level inventory: {sum(map(len, STG14_STG15_API_MEMBERS.values()))} members verified")
    adapter = (MAIN / "files/AndroidRecoveryDirectorySync.kt").read_text(encoding="utf-8")
    # Guard the public API-27 flag at its use site, in addition to the
    # provider-selection gate. Hosted Android lint still verifies SDK flow.
    guard = "if (Build.VERSION.SDK_INT < 27) throw UnsupportedOperationException"
    if guard not in adapter or adapter.index(guard) > adapter.index("OsConstants.O_CLOEXEC"):
        raise SystemExit("Missing SDK-27 guard for close-on-exec")
    print(f"SDK API-level inventory: {sum(map(len, API_MEMBERS.values()))} framework members verified; guarded API-27 flag")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--android-jar", required=True, type=Path)
    parser.add_argument("--sdk-sha256", required=True)
    parser.add_argument("--api-versions", required=True, type=Path)
    parser.add_argument("--api-sha256", required=True)
    parser.add_argument("--kotlinc", default="kotlinc")
    parser.add_argument("--coroutines-jar", type=Path)
    args = parser.parse_args()
    sdk = args.android_jar.resolve(strict=True)
    if hashlib.sha256(sdk.read_bytes()).hexdigest() != args.sdk_sha256:
        parser.error("Android SDK archive digest differs from independently reviewed pin")
    with zipfile.ZipFile(sdk) as archive:
        if not {"android/system/Os.class", "android/system/OsConstants.class", "android/content/ContentResolver.class"} <= set(archive.namelist()):
            parser.error("Android SDK public API archive is incomplete")
    check_api_versions(args.api_versions.resolve(strict=True), args.api_sha256)
    compiler = Path(shutil.which(args.kotlinc) or args.kotlinc).resolve(strict=True)
    coroutines = (args.coroutines_jar or compiler.parent.parent / "lib/kotlinx-coroutines-core-jvm.jar").resolve(strict=True)
    classpath = os.pathsep.join(map(str, (sdk, coroutines)))
    with tempfile.TemporaryDirectory(prefix="bkx-provider-sdk-") as tmp:
        work = Path(tmp)
        # A real compiler negative control: the precise reported failure must
        # be rejected. Never define an Android shim or suppress compilation.
        negative = work / "Unsupported.kt"
        negative.write_text("fun rejected() = android.system.OsConstants.O_DIRECTORY\n", encoding="utf-8")
        result = subprocess.run([str(compiler), "-classpath", classpath, str(negative), "-d", str(work / "negative.jar")], capture_output=True, text=True, timeout=120, check=False)
        if result.returncode == 0 or "O_DIRECTORY" not in result.stderr or "unresolved reference" not in result.stderr.lower():
            raise SystemExit("SDK negative control failed: " + result.stderr)
        print("SDK negative control: unsupported O_DIRECTORY rejected", flush=True)
        sources = [MAIN / name for name in SOURCES]
        annotations = ANDROID / "host-tests/kotlinx/serialization/Annotations.kt"
        subprocess.run([str(compiler), "-classpath", classpath, *map(str, sources), str(annotations), "-d", str(work / "provider-sdk.jar")], cwd=ROOT, timeout=180, check=True)
        with zipfile.ZipFile(work / "provider-sdk.jar") as archive:
            for cls in ("AndroidProviderDestinationManager", "AndroidRecoveryDirectorySyncKt", "AndroidSafFileAccessAdapter"):
                if "com/mikeyphw/bkx/android/files/" + cls + ".class" not in archive.namelist():
                    raise SystemExit("missing compiled adapter: " + cls)
        print("SDK public API compile: actual provider destination, recovery and SAF adapters PASS")
        with zipfile.ZipFile(work / "provider-sdk.jar") as archive:
            for cls in ("storage/AndroidVolumeAttachment", "storage/AndroidVolumeMediaReceiver", "storage/AndroidVolumeJobService", "storage/AndroidVolumeTriggerScheduler", "automation/VolumeTriggerStore"):
                if "com/mikeyphw/bkx/android/" + cls + ".class" not in archive.namelist():
                    raise SystemExit("missing compiled volume trigger adapter: " + cls)
        print("STG13 SDK public API compile: actual mount, receiver, scheduler and durable store adapters PASS")
        print("Scope: provider and volume-trigger SDK adapters; full hosted Android build remains required")


if __name__ == "__main__":
    main()
