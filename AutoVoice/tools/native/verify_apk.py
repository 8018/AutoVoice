#!/usr/bin/env python3
"""Check the expected native libraries, assets and DEX classes of an AutoVoice App APK or Android App Bundle."""

import argparse
from collections import Counter
import re
import struct
from pathlib import Path, PurePosixPath
import zipfile


SHARED_LIBS = {"libandroidx.graphics.path.so"}
IVW_LIBS = {"libAIKIT.so", "libef7d69542_v10260_aee.so"}
ESR_PLUGIN = "libeabb2f029_v10170_aee.so"
LEGACY_LIBS = {"libonnxruntime.so", "libonnxruntime4j_jni.so", "librnnoise_jni.so"}
OPEN_LIBS = {"libonnxruntime.so", "libautovoice_frontend_jni.so", "libsherpa-onnx-jni.so"}
COMMON_ASSETS = {"cloud-test.pcm", "demo-dev.json", "demo-full.json", "demo-offline.json"}
BASELINE_PROFILE = {"assets/dexopt/baseline.prof", "assets/dexopt/baseline.profm"}
PROFILES = {
    "open-real": (OPEN_LIBS | IVW_LIBS, {"supplierconfig.json"}),
    "iflytek-real": (LEGACY_LIBS | IVW_LIBS | {ESR_PLUGIN}, {"supplierconfig.json", "silero_vad.onnx"}),
    "open-ci": (set(), set()),
    "iflytek-ci": (LEGACY_LIBS, {"silero_vad.onnx"}),
}


WAKE_CLASS = "Lcom/autovoice/adapteriflytek/IflytekWakeWordObserver;"
CHANNEL_CLASSES = {
    "open": {"Lcom/autovoice/adapterfirered/FireRedAsrEngine;", "Lcom/autovoice/tts/android/OpenPcmPlaybackDriver;"},
    "iflytek": {"Lcom/autovoice/adapteriflytek/IflytekOfflineCommandAsrStage;", "Lcom/autovoice/tts/android/TtsPlayer;"},
}
MARKERS = {name.encode("ascii"): name for name in {WAKE_CLASS}.union(*CHANNEL_CLASSES.values())}


def defined_markers(dex: bytes) -> set[str]:
    """Follow class_defs -> type_ids -> string_ids in standard little-endian DEX."""
    if (len(dex) < 112 or not re.fullmatch(rb"dex\n0(?:35|37|38|39|40)\x00", dex[:8])
            or struct.unpack_from("<III", dex, 32) != (len(dex), 112, 0x12345678)):
        raise ValueError("unsupported or invalid DEX header")

    def table(field, stride):
        count, offset = struct.unpack_from("<II", dex, field)
        if offset + count * stride > len(dex) or (count and (offset < 112 or offset % 4)):
            raise ValueError("invalid DEX table bounds")
        return count, offset

    string_count, strings = table(56, 4)
    type_count, types = table(64, 4)
    class_count, classes = table(96, 32)
    data_size, data_start = struct.unpack_from("<II", dex, 104)
    data_end = data_start + data_size
    if data_end > len(dex) or (data_size and data_start < 112):
        raise ValueError("invalid DEX data bounds")
    max_marker_length = max(map(len, MARKERS))
    found = set()
    for index in range(class_count):
        type_id, = struct.unpack_from("<I", dex, classes + 32 * index)
        if type_id >= type_count:
            raise ValueError("invalid class type index")
        string_id, = struct.unpack_from("<I", dex, types + 4 * type_id)
        if string_id >= string_count:
            raise ValueError("invalid descriptor string index")
        start, = struct.unpack_from("<I", dex, strings + 4 * string_id)
        if not data_start <= start < data_end:
            raise ValueError("invalid descriptor offset")
        # String data starts with a ULEB128 UTF-16 length. Our markers are all ASCII.
        length = 0
        for shift in range(0, 35, 7):
            if start >= data_end:
                raise ValueError("truncated descriptor length")
            byte = dex[start]
            start += 1
            if shift == 28 and byte > 15:
                raise ValueError("invalid descriptor length")
            length |= (byte & 127) << shift
            if byte < 128:
                break
        if start + length >= data_end:
            raise ValueError("truncated descriptor")
        if length <= max_marker_length and dex[start + length] == 0:
            marker = MARKERS.get(dex[start:start + length])
            if marker:
                found.add(marker)
    return found


def verify(apk: Path, profile: str) -> list[str]:
    profile_libs, profile_assets = PROFILES[profile]
    is_bundle = apk.suffix.lower() == ".aab"
    prefix = "base/" if is_bundle else ""
    expected_libs = {f"{prefix}lib/arm64-v8a/{name}" for name in SHARED_LIBS | profile_libs}
    expected_assets = {f"{prefix}assets/{name}" for name in COMMON_ASSETS | profile_assets}
    with zipfile.ZipFile(apk) as archive:
        entries = archive.infolist()
        counts = Counter(entry.filename for entry in entries)
        issues = [f"duplicate member: {name}" for name, count in sorted(counts.items()) if count > 1]
        files = {entry.filename for entry in entries if not entry.is_dir()}
        libraries = set()
        assets = set()
        for name in files:
            # Each bundle module has its own lib/ and assets/ directories.
            module_path = name.partition("/")[2] if is_bundle else name
            if module_path.startswith("lib/") or name.lower().endswith(".so"):
                libraries.add(name)
            if module_path.startswith("assets/"):
                assets.add(name)
        baseline = {prefix + name for name in BASELINE_PROFILE}
        if profile.endswith("-real") and baseline <= assets:
            expected_assets |= baseline
        for label, actual, expected in (("library", libraries, expected_libs), ("asset", assets, expected_assets)):
            issues.extend(f"missing {label}: {name}" for name in sorted(expected - actual))
            issues.extend(f"unexpected {label}: {name}" for name in sorted(actual - expected))
        found_classes = set()
        dex_path = r"[^/]+/dex/" if is_bundle else ""
        for entry in entries:
            name = entry.filename
            if re.fullmatch(dex_path + r"classes(?:[2-9]|[1-9][0-9]+)?\.dex", name):
                try:
                    found_classes.update(defined_markers(archive.read(entry)))
                except ValueError as error:
                    issues.append(f"{name}: {error}")
            if name in expected_libs:
                with archive.open(entry) as library:
                    header = library.read(20)
                if header[:6] != b"\x7fELF\x02\x01" or header[18:20] != b"\xb7\x00":
                    issues.append(f"expected arm64 ELF: {name}")
            if name not in expected_assets and PurePosixPath(name).suffix.lower() in {".onnx", ".ort", ".pcm", ".wav", ".m4a"}:
                issues.append(f"embedded model or audio fixture: {name}")
        expected_classes = {WAKE_CLASS} | CHANNEL_CLASSES[profile.split("-")[0]]
        issues.extend(f"missing class: {name}" for name in sorted(expected_classes - found_classes))
        issues.extend(f"unexpected class: {name}" for name in sorted(found_classes - expected_classes))
    return issues


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("profile", choices=PROFILES)
    parser.add_argument("apk", type=Path)
    args = parser.parse_args()
    try:
        issues = verify(args.apk, args.profile)
    except (OSError, RuntimeError, zipfile.BadZipFile) as error:
        issues = [str(error)]
    for issue in issues:
        print(f"{args.apk}: {issue}")
    if issues:
        return 1
    print(f"{args.profile} package layout verified: {args.apk}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
