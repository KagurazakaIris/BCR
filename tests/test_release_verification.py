# SPDX-FileCopyrightText: 2026 BCR contributors
# SPDX-License-Identifier: GPL-3.0-only

"""Synthetic host-only release tests: never invoke Android SDK tools."""

import contextlib
import hashlib
import importlib.util
import io
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest import mock
import warnings
import zipfile


SCRIPT = Path(__file__).resolve().parents[1] / "tools/verify_release.py"
SPEC = importlib.util.spec_from_file_location("verify_release", SCRIPT)
release = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(release)
DIGEST = "ab" * 32
APP_ID = "io.github.kagurazakairis.bcr"
PROJECT = "https://github.com/KagurazakaIris/BCR"


class ReleaseVerificationTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.args = {
            "tag": "v4.0",
            "zip_path": self.root / "BCR-4.0-release.zip",
            "apk": self.root / "app-release.apk",
            "metadata": self.root / "update.json",
            "certificate": self.root / "certificate.sha256",
            "apksigner": self.root / "mock tools/apksigner",
            "aapt2": self.root / "mock tools/aapt2",
            "output": self.root / "dist",
        }
        # Synthetic archive contents test packaging only, not license wording.
        self.apk_members = {
            name: b"Nonempty synthetic license fixture\n"
            for name in release.APK_LICENSE_ASSETS
        }
        self.write_apk()
        self.args["certificate"].write_text(DIGEST + "\n")
        self.info = {
            "version": "4.0", "versionCode": 4 << 16,
            "zipUrl": f"{PROJECT}/releases/download/v4.0/BCR-4.0-release.zip",
            "changelog": f"{PROJECT}/raw/v4.0/app/magisk/updates/release/changelog.txt",
        }
        self.write_metadata()
        self.props = {
            "id": APP_ID, "name": "BCR (Iris)", "version": "v4.0",
            "versionCode": str(4 << 16), "author": "KagurazakaIris",
            "updateJson": f"{PROJECT}/releases/latest/download/update.json",
        }
        self.members = {
            "LICENSE": (SCRIPT.parents[1] / "LICENSE").read_bytes(),
            "apk_sync.sh": b"sync_apk() { :; }\n",
            "service.sh": b'source "${mod_dir}/apk_sync.sh"\nsync_apk\n',
            f"system/priv-app/{APP_ID}/app-release.apk": self.args["apk"].read_bytes(),
        }
        self.write_zip()
        self.signer = f"Signer #1 certificate SHA-256 digest: {DIGEST}\n"
        self.badging = (
            f"package: name='{APP_ID}' versionCode='{4 << 16}' "
            "versionName='4.0' platformBuildVersionName='16'\n"
            "sdkVersion:'28'\n")
        self.runner = mock.patch.object(release.subprocess, "run", side_effect=self.run_tool)
        self.run = self.runner.start()
        self.addCleanup(self.runner.stop)

    def write_metadata(self):
        self.args["metadata"].write_text(json.dumps(self.info))

    def write_apk(self, duplicate=None):
        with zipfile.ZipFile(self.args["apk"], "w") as archive:
            for name, content in self.apk_members.items():
                archive.writestr(name, content)
            if duplicate:
                with warnings.catch_warnings():
                    warnings.simplefilter("ignore", UserWarning)
                    archive.writestr(duplicate, b"duplicate")
        if hasattr(self, "members"):
            self.members[f"system/priv-app/{APP_ID}/app-release.apk"] = (
                self.args["apk"].read_bytes())
            self.write_zip()

    def write_zip(self, duplicate=None, raw_props=None):
        props = raw_props if raw_props is not None else "".join(
            f"{key}={value}\n" for key, value in self.props.items())
        with zipfile.ZipFile(self.args["zip_path"], "w") as archive:
            archive.writestr("module.prop", props)
            for name, content in self.members.items():
                archive.writestr(name, content)
            if duplicate:
                with warnings.catch_warnings():
                    warnings.simplefilter("ignore", UserWarning)
                    archive.writestr(duplicate, b"duplicate")

    def run_tool(self, argv, **kwargs):
        self.assertEqual(kwargs, {"check": True, "capture_output": True, "text": True})
        if argv[0] == str(self.args["apksigner"]):
            self.assertEqual(argv[1:], ["verify", "--print-certs", str(self.args["apk"])])
            return subprocess.CompletedProcess(argv, 0, self.signer, "")
        self.assertEqual(argv, [str(self.args["aapt2"]), "dump", "badging",
                               str(self.args["apk"])])
        return subprocess.CompletedProcess(argv, 0, self.badging, "")

    def reject(self, exception=ValueError):
        before = {key: self.args[key].read_bytes()
                  for key in ("zip_path", "apk", "metadata", "certificate")}
        with self.assertRaises(exception):
            release.verify_release(**self.args)
        self.assertFalse(self.args["output"].exists())
        for key, content in before.items():
            self.assertEqual(self.args[key].read_bytes(), content)

    def test_success_exact_assets_sorted_checksums_and_unchanged_inputs(self):
        before = {key: self.args[key].read_bytes()
                  for key in ("zip_path", "apk", "metadata", "certificate")}
        output = release.verify_release(**self.args)
        names = ["BCR-4.0-release.apk", "BCR-4.0-release.zip", "update.json"]
        self.assertEqual(sorted(p.name for p in output.iterdir()),
                         sorted(names + ["SHA256SUMS"]))
        self.assertEqual((output / "SHA256SUMS").read_text(), "".join(
            f"{hashlib.sha256((output / name).read_bytes()).hexdigest()}  {name}\n"
            for name in names))
        for key, name in (("apk", names[0]), ("zip_path", names[1]), ("metadata", names[2])):
            self.assertEqual((output / name).read_bytes(), before[key])
        for key, data in before.items():
            self.assertEqual(self.args[key].read_bytes(), data)
        self.assertEqual(self.run.call_count, 2)

    def test_tag_boundaries_and_zero_distance(self):
        for tag, version, code in (("v0.0", "0.0", 0),
                                    ("v255.255", "255.255", 0xFFFF00),
                                    ("v4.0", "4.0", 262144)):
            self.assertEqual(release.release_version(tag), (version, code))
        for tag in ("4.0", "v4", "v4.0.1", "v4.0-1", "v256.0", "v0.256",
                    "v-1.0", "v04.0", "v4.00", "v4.0\n", "v٤.٠"):
            with self.subTest(tag=tag):
                self.args["tag"] = tag
                self.reject()

    def test_metadata_mismatches(self):
        original = self.info.copy()
        for key, value in (
            ("version", "v4.0"), ("version", "4.1"),
            ("versionCode", (4 << 16) + 1), ("versionCode", str(4 << 16)),
            ("zipUrl", "https://github.com/chenxiaolong/BCR/releases/download/v4.0/BCR-4.0-release.zip"),
            ("zipUrl", self.info["zipUrl"] + "?redirect=1"),
            ("changelog", f"{PROJECT}/raw/main/app/magisk/updates/release/changelog.txt"),
            ("changelog", "https://github.com/other/BCR/raw/v4.0/changelog.txt"),
        ):
            with self.subTest(key=key, value=value):
                self.info = dict(original, **{key: value})
                self.write_metadata()
                self.reject()

    def test_metadata_parse_errors_and_duplicate_fields(self):
        for text in ("{", "[]", "null", '{"version": "4.0", "version": "4.0"}'):
            with self.subTest(text=text):
                self.args["metadata"].write_text(text)
                self.reject()
        self.args["metadata"].write_bytes(b"\xff")
        self.reject()

    def test_module_property_mismatches(self):
        original = self.props.copy()
        for key in original:
            with self.subTest(key=key):
                self.props = dict(original, **{key: "wrong"})
                self.write_zip()
                self.reject()

    def test_module_property_parse_errors(self):
        for props in ("id", "id=x\nid=y\n", "\ufffd"):
            with self.subTest(props=props):
                self.write_zip(raw_props=props)
                self.reject()

    def test_missing_members(self):
        original = self.members.copy()
        for name in original:
            with self.subTest(name=name):
                self.members = {key: value for key, value in original.items() if key != name}
                self.write_zip()
                self.reject()

    def test_missing_module_props(self):
        with zipfile.ZipFile(self.args["zip_path"], "w") as archive:
            archive.writestr("service.sh", "source apk_sync.sh")
        self.reject()

    def test_duplicate_zip_members(self):
        for name in ("module.prop", "apk_sync.sh", "unrelated.txt"):
            with self.subTest(name=name):
                if name == "unrelated.txt":
                    self.members[name] = b"first"
                self.write_zip(duplicate=name)
                self.reject()

    def test_embedded_apk_mismatch(self):
        self.members[f"system/priv-app/{APP_ID}/app-release.apk"] = b"different APK"
        self.write_zip()
        self.reject()
        self.run.assert_not_called()

    def test_each_apk_license_asset_is_required(self):
        original = self.apk_members.copy()
        for name in original:
            with self.subTest(name=name):
                self.apk_members = {key: value for key, value in original.items()
                                    if key != name}
                self.write_apk()
                self.reject()
        self.run.assert_not_called()

    def test_each_apk_license_asset_must_be_nonempty(self):
        original = self.apk_members.copy()
        for name in original:
            for empty in (b"", b" \r\n\t"):
                with self.subTest(name=name, content=empty):
                    self.apk_members = dict(original, **{name: empty})
                    self.write_apk()
                    self.reject()
        self.run.assert_not_called()

    def test_apk_duplicate_license_members_rejected(self):
        self.write_apk(duplicate=release.APK_LICENSE_ASSETS[0])
        self.reject()
        self.run.assert_not_called()

    def test_standalone_apk_must_be_a_zip(self):
        self.args["apk"].write_bytes(b"not an APK archive")
        self.members[f"system/priv-app/{APP_ID}/app-release.apk"] = (
            self.args["apk"].read_bytes())
        self.write_zip()
        self.reject(zipfile.BadZipFile)

    def test_module_license_requires_gpl_v3_header(self):
        for content in (b"", b" \n", b"unrelated license",
                        b"GNU GENERAL PUBLIC LICENSE\nVersion 2, June 1991"):
            with self.subTest(content=content):
                self.members["LICENSE"] = content
                self.write_zip()
                self.reject()
        self.run.assert_not_called()

    def test_service_must_source_not_mention_helper(self):
        for service in (b"# source apk_sync.sh\n", b'echo "source apk_sync.sh"\n',
                        b"source other.sh\n", b'source "unterminated\n'):
            with self.subTest(service=service):
                self.members["service.sh"] = service
                self.write_zip()
                self.reject()

    def test_dot_source_and_colon_uppercase_certificate(self):
        self.members["service.sh"] = b'. "$mod_dir/apk_sync.sh"\n'
        self.write_zip()
        self.args["certificate"].write_text(":".join(["AB"] * 32) + "\n")
        release.verify_release(**self.args)

    def test_invalid_pinned_certificate(self):
        for digest in ("", "a" * 63, "z" * 64, DIGEST + "ff", DIGEST + " other"):
            with self.subTest(digest=digest):
                self.args["certificate"].write_text(digest)
                self.reject()

    def test_signer_mismatch_missing_malformed_and_multiple(self):
        good = self.signer
        for signer in ("", good.replace(DIGEST, "cd" * 32),
                       good.replace(DIGEST, "xyz"), good.replace("#1", "#2"),
                       good + good, good + good.replace("#1", "#2"),
                       good + good.replace("#1", "#2").replace(DIGEST, "cd" * 32)):
            with self.subTest(signer=signer):
                self.signer = signer
                self.reject()

    def test_build_tools_37_v2_certificate_output(self):
        self.signer = (
            "V2 Signer: certificate DN: CN=Iris\n"
            f"V2 Signer: certificate SHA-256 digest: {DIGEST}\n"
            f"V2 Signer: certificate SHA-1 digest: {'cd' * 20}\n"
            f"V2 Signer: public key SHA-256 digest: {'ef' * 32}\n")
        release.verify_release(**self.args)

    def test_same_pinned_certificate_across_distinct_schemes(self):
        self.signer = "".join(
            f"{scheme} Signer: certificate SHA-256 digest: {DIGEST}\n"
            for scheme in ("V1", "V2", "V3.0", "V3.1", "V4"))
        release.verify_release(**self.args)

    def test_scheme_signers_fail_closed_even_with_identical_certificates(self):
        v2 = f"V2 Signer: certificate SHA-256 digest: {DIGEST}\n"
        v3 = v2.replace("V2", "V3.0")
        for signer in (
            v2 + v3.replace(DIGEST, "cd" * 32),
            v2 + v2,
            v3 + v3.replace("V3.0", "V3"),
            v2.replace("Signer:", "Signer #1:")
            + v2.replace("Signer:", "Signer #2:"),
            v2.replace("Signer:", "Signer #1:")
            + v2.replace("Signer:", "Signer #2:").replace(DIGEST, "cd" * 32),
            v2 + f"Unknown Signer: certificate SHA-256 digest: {DIGEST}\n",
            v2 + f"Source Stamp Signer: certificate SHA-256 digest: {DIGEST}\n",
            v2 + f"Signer #2 certificate SHA-256 digest: {DIGEST}\n",
            v2 + f"Signer #1 certificate SHA-256 digest: {DIGEST}\n",
            v2.replace("V2", "V99"),
            v2.replace("Signer:", "Signer: (minSdkVersion=33)"),
            v2.replace(DIGEST, "malformed"),
        ):
            with self.subTest(signer=signer):
                self.signer = signer
                self.reject()

    def test_badging_normal_package_attribute_with_spaces(self):
        self.badging = self.badging.replace(
            "platformBuildVersionName='16'",
            "platformBuildVersionName='Android 16 Preview'")
        release.verify_release(**self.args)

    def test_badging_mismatch_or_parse_failure(self):
        good = self.badging
        for badging in ("", good + good, "package: broken\n",
                        good.replace(APP_ID, "com.chiller3.bcr"),
                        good.replace("262144", "262145"),
                        good.replace("'4.0'", "'4.1'"),
                        good.replace("name=", "missing="),
                        good.replace("package:", "package: name='duplicate'"),
                        "package: name='unterminated"):
            with self.subTest(badging=badging):
                self.badging = badging
                self.reject()

    def test_external_tools_fail_closed(self):
        for call in (1, 2):
            with self.subTest(call=call):
                count = 0

                def failing(argv, **kwargs):
                    nonlocal count
                    count += 1
                    if count == call:
                        raise subprocess.CalledProcessError(1, argv, stderr="bad signature")
                    return self.run_tool(argv, **kwargs)

                self.run.side_effect = failing
                self.reject(subprocess.CalledProcessError)

    def test_output_existing_empty_allowed(self):
        self.args["output"].mkdir()
        release.verify_release(**self.args)
        self.assertTrue((self.args["output"] / "SHA256SUMS").is_file())

    def test_output_stale_files_rejected_untouched(self):
        output = self.args["output"]
        output.mkdir()
        (output / "injected.pem").write_bytes(b"keep")
        with self.assertRaises(release.VerificationError):
            release.verify_release(**self.args)
        self.assertEqual(list(output.iterdir()), [output / "injected.pem"])
        self.assertEqual((output / "injected.pem").read_bytes(), b"keep")
        self.run.assert_not_called()

    def test_empty_output_stays_empty_on_validation_failure(self):
        self.args["output"].mkdir()
        self.signer = ""
        with self.assertRaises(release.VerificationError):
            release.verify_release(**self.args)
        self.assertEqual(list(self.args["output"].iterdir()), [])

    def test_output_file_and_symlink_rejected(self):
        output = self.args["output"]
        output.write_bytes(b"existing")
        with self.assertRaises(release.VerificationError):
            release.verify_release(**self.args)
        self.assertEqual(output.read_bytes(), b"existing")
        output.unlink()
        target = self.root / "target"
        target.mkdir()
        output.symlink_to(target, target_is_directory=True)
        with self.assertRaises(release.VerificationError):
            release.verify_release(**self.args)
        self.assertEqual(list(target.iterdir()), [])

    def test_corrupt_zip_no_partial_outputs(self):
        self.args["zip_path"].write_bytes(b"not a ZIP")
        self.reject(zipfile.BadZipFile)

    def test_cli_arguments_and_error_status(self):
        argv = ["--tag", self.args["tag"]]
        for key in ("zip_path", "apk", "metadata", "certificate", "apksigner", "aapt2", "output"):
            argv.extend(["--zip" if key == "zip_path" else f"--{key}", str(self.args[key])])
        with contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(release.main(argv), 0)
        with contextlib.redirect_stderr(io.StringIO()) as stderr:
            self.assertEqual(release.main(argv), 1)
        self.assertIn("Release verification failed:", stderr.getvalue())


if __name__ == "__main__":
    unittest.main()
