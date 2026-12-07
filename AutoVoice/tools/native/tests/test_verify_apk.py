import struct
import sys
import tempfile
import unittest
import warnings
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from verify_apk import verify


WAKE = "Lcom/autovoice/adapteriflytek/IflytekWakeWordObserver;"
OPEN = ["Lcom/autovoice/adapterfirered/FireRedAsrEngine;", "Lcom/autovoice/tts/android/OpenPcmPlaybackDriver;"]
IFLYTEK = ["Lcom/autovoice/adapteriflytek/IflytekOfflineCommandAsrStage;", "Lcom/autovoice/tts/android/TtsPlayer;"]


def dex(definitions, references=()):
    # Only the class definitions, type IDs and string IDs are needed by the inventory.
    strings = sorted(set(definitions) | set(references))
    string_ids = 112
    type_ids = string_ids + 4 * len(strings)
    classes = type_ids + 4 * len(strings)
    data = classes + 32 * len(definitions)
    buf = bytearray(data)
    buf[:8] = b"dex\n038\0"
    for field, size, offset in [(56, len(strings), string_ids), (64, len(strings), type_ids),
                                (96, len(definitions), classes)]:
        struct.pack_into("<II", buf, field, size, offset if size else 0)
    for index, name in enumerate(strings):
        struct.pack_into("<I", buf, string_ids + 4 * index, len(buf))
        struct.pack_into("<I", buf, type_ids + 4 * index, index)
        buf.extend(bytes([len(name)]) + name.encode("ascii") + b"\0")
    for index, name in enumerate(definitions):
        struct.pack_into("<I", buf, classes + 32 * index, strings.index(name))
    struct.pack_into("<III", buf, 32, len(buf), 112, 0x12345678)
    struct.pack_into("<II", buf, 104, len(buf) - data, data)
    return bytes(buf)


class ApkVerificationTest(unittest.TestCase):
    common = ["libandroidx.graphics.path.so"]
    wake = ["libAIKIT.so", "libef7d69542_v10260_aee.so"]
    command = ["libeabb2f029_v10170_aee.so"]
    legacy = ["libonnxruntime.so", "libonnxruntime4j_jni.so", "librnnoise_jni.so"]
    opened = ["libonnxruntime.so", "libautovoice_frontend_jni.so", "libsherpa-onnx-jni.so"]
    assets = ["cloud-test.pcm", "demo-dev.json", "demo-full.json", "demo-offline.json"]
    elf = b"\x7fELF\x02\x01" + bytes(12) + b"\xb7\x00"

    def archive(self, libraries, assets, extras=(), bundle=False, definitions=None):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        apk = Path(folder.name) / ("app.aab" if bundle else "app.apk")
        prefix = "base/" if bundle else ""
        with warnings.catch_warnings(), zipfile.ZipFile(apk, "w") as archive:
            warnings.simplefilter("ignore", UserWarning)
            if definitions is None:
                definitions = [WAKE] + (IFLYTEK if "silero_vad.onnx" in assets else OPEN)
            archive.writestr("base/dex/classes.dex" if bundle else "classes.dex", dex(definitions, OPEN + IFLYTEK))
            for name in libraries:
                archive.writestr(f"{prefix}lib/arm64-v8a/{name}", self.elf)
            for name in assets:
                archive.writestr(f"{prefix}assets/{name}", b"fixture")
            for name, content in extras:
                archive.writestr(name, content)
        return apk

    def test_real_and_compile_only_profiles(self):
        for profile, libraries, assets in [
            ("open-real", self.common + self.wake + self.opened, self.assets + ["supplierconfig.json"]),
            ("iflytek-real", self.common + self.wake + self.command + self.legacy, self.assets + ["supplierconfig.json", "silero_vad.onnx"]),
            ("open-ci", self.common, self.assets),
            ("iflytek-ci", self.common + self.legacy, self.assets + ["silero_vad.onnx"]),
        ]:
            for bundle in (False, True):
                with self.subTest(profile=profile, bundle=bundle):
                    self.assertEqual([], verify(self.archive(libraries, assets, bundle=bundle), profile))
        self.assertTrue(verify(self.archive(self.common, self.assets), "open-real"))

    def test_real_vendor_inventories_reject_extra_or_missing_plugins_and_cores(self):
        for bundle in (False, True):
            for profile, libraries, assets in [
                ("open-real", self.wake + self.opened + self.command, ["supplierconfig.json"]),
                ("iflytek-real", self.wake + self.legacy, ["supplierconfig.json", "silero_vad.onnx"]),
                ("iflytek-real", self.wake + self.command + self.legacy + ["libAIKIT_esr.so"],
                 ["supplierconfig.json", "silero_vad.onnx"]),
                ("open-real", self.wake + self.opened + ["libAIKIT.so"], ["supplierconfig.json"]),
            ]:
                with self.subTest(profile=profile, libraries=libraries, bundle=bundle):
                    apk = self.archive(self.common + libraries, self.assets + assets, bundle=bundle)
                    self.assertTrue(verify(apk, profile))

    def test_only_definitions_count_across_multidex_files(self):
        for bundle in (False, True):
            secondary = "feature/dex/classes2.dex" if bundle else "classes2.dex"
            for implemented, issues in [
                (OPEN, []),
                (OPEN[:1], ["missing class: " + OPEN[1]]),
                (OPEN + IFLYTEK[:1], ["unexpected class: " + IFLYTEK[0]]),
            ]:
                with self.subTest(bundle=bundle, implemented=implemented):
                    apk = self.archive(self.common, self.assets, [(secondary, dex(implemented))],
                                       bundle=bundle, definitions=[WAKE])
                    self.assertEqual(issues, verify(apk, "open-ci"))

    def test_out_of_bounds_class_index_fails_closed(self):
        malformed = bytearray(dex([WAKE]))
        classes, = struct.unpack_from("<I", malformed, 100)
        struct.pack_into("<I", malformed, classes, 1000)
        apk = self.archive(self.common, self.assets, [("classes2.dex", malformed)])
        self.assertTrue(any("classes2.dex" in issue for issue in verify(apk, "open-ci")))

    def test_bundle_rejects_extra_assets_and_libraries_in_other_modules(self):
        for extra in ["feature/assets/unexpected.json", "feature/lib/arm64-v8a/extra.dat"]:
            with self.subTest(extra=extra):
                bundle = self.archive(self.common, self.assets, [(extra, b"extra")], bundle=True)
                self.assertTrue(any(extra in issue for issue in verify(bundle, "open-ci")))

    def test_rejects_duplicate_ort_even_with_identical_member_name(self):
        apk = self.archive(self.common + self.wake + self.opened + ["libonnxruntime.so"],
                           self.assets + ["supplierconfig.json"])
        self.assertTrue(any("duplicate" in issue for issue in verify(apk, "open-real")))

    def test_rejects_wrong_channel_abi_and_embedded_fixtures(self):
        for extra in [
            ("lib/arm64-v8a/librnnoise_jni.so", self.elf),
            ("lib/x86_64/libonnxruntime.so", self.elf),
            ("assets/silero_vad.onnx", b"model"),
            ("assets/playback/command-24k-mono.wav", b"audio"),
            ("assets/synthetic-open-window-once.pcm", b"audio"),
            ("model.int8.onnx", b"model"),
        ]:
            with self.subTest(extra=extra[0]):
                apk = self.archive(self.common + self.wake + self.opened,
                                   self.assets + ["supplierconfig.json"], [extra])
                self.assertTrue(verify(apk, "open-real"))

    def test_arm64_path_cannot_hide_wrong_elf_abi(self):
        apk = self.archive([], self.assets,
                           [("lib/arm64-v8a/libandroidx.graphics.path.so", self.elf[:-2] + b"\x3e\x00")])
        self.assertTrue(any("ELF" in issue for issue in verify(apk, "open-ci")))

    def test_real_profile_accepts_only_the_complete_standard_baseline_pair(self):
        libraries = self.common + self.wake + self.opened
        assets = self.assets + ["supplierconfig.json", "dexopt/baseline.prof"]
        self.assertTrue(verify(self.archive(libraries, assets), "open-real"))
        assets.append("dexopt/baseline.profm")
        self.assertEqual([], verify(self.archive(libraries, assets), "open-real"))
        assets.append("dexopt/custom.prof")
        self.assertTrue(verify(self.archive(libraries, assets), "open-real"))
