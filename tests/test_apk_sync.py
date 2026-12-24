# SPDX-FileCopyrightText: 2026 BCR contributors
# SPDX-License-Identifier: GPL-3.0-only

"""Host-only regression tests; no Android tools or device access are needed."""

import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


SCRIPT = Path(__file__).resolve().parents[1] / "app/magisk/apk_sync.sh"
APP_ID = "com.chiller3.bcr"
SYSTEM_PATH = "/system/priv-app/BCR/base.apk"
DATA_PATH = "/data/app/~~test/com.chiller3.bcr-test/base.apk"

READY = """Packages:
  Package [com.chiller3.bcr] (123):
    flags=[ SYSTEM HAS_CODE UPDATED_SYSTEM_APP ]
    privateFlags=[ PRIVILEGED ]
    install permissions:
      android.permission.CAPTURE_AUDIO_OUTPUT: granted=true
      android.permission.CONTROL_INCALL_EXPERIENCE: granted=true
    User 0: ceDataInode=123 installed=true hidden=false suspended=false stopped=false enabled=0 instant=false
"""

# Every potentially device-facing command is replaced, including timeout itself.
# The fake timeout executes only another mock, never a host Android executable.
MOCK = r'''
import json
import os
from pathlib import Path
import sys

root = Path(os.environ["APK_SYNC_TEST_ROOT"])
name = Path(sys.argv[0]).name
args = sys.argv[1:]
config = json.loads((root / "config.json").read_text())
with (root / "calls.jsonl").open("a") as stream:
    stream.write(json.dumps([name] + args) + "\n")

def choose(key, default):
    values = config.get(key, [default])
    counter = root / (key + ".count")
    index = int(counter.read_text()) if counter.exists() else 0
    counter.write_text(str(index + 1))
    return values[min(index, len(values) - 1)]

if name == "timeout":
    target = root / "bin" / args[1]
    if args[1] not in ("pm", "dumpsys"):
        sys.exit(90)
    os.execv(str(target), [str(target)] + args[2:])
elif name == "getprop":
    assert args == ["sys.boot_completed"], args
    print(choose("boot", "1"))
elif name == "sleep":
    assert args == ["2"], args
elif name == "dumpsys":
    if args == ["package", config["app_id"]]:
        print(choose("states", config["ready"]), end="")
        sys.exit(choose("package_exits", config.get("dumpsys_exit", 0)))
    elif args == ["telephony.registry"]:
        print(config.get("telephony_state", "mCallState=0"))
        sys.exit(config.get("telephony_exit", 0))
    else:
        sys.exit(93)
elif name == "pm":
    if args == ["path", "--user", "0", config["app_id"]]:
        print(choose("paths", "package:" + config["data_path"]), end="\n")
        sys.exit(config.get("path_exit", 0))
    elif args == ["install", "-r", "--user", "0", config["cli_apk"]]:
        assert Path(config["cli_apk"]).read_bytes(), "must install a real module APK"
        print(config.get("install_output", "Success"))
        sys.exit(config.get("install_exit", 0))
    else:
        sys.exit(91)
elif name == "cmp":
    assert args[0] == "-s" and args[1] == config["cli_apk"], args
    assert Path(args[1]).read_bytes(), "must compare a real module APK"
    sys.exit(0 if choose("cmp_matches", True) else 1)
else:
    sys.exit(92)
'''


class ApkSyncTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="bcr-apk-sync-")
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.bin = self.root / "bin"
        self.bin.mkdir()
        self.apk = self.root / "module with spaces" / "BCR.apk"
        self.apk.parent.mkdir()
        self.apk.write_bytes(b"test module APK contents\n")
        for name in ("getprop", "timeout", "pm", "dumpsys", "cmp", "sleep"):
            command = self.bin / name
            command.write_text("#!" + sys.executable + "\n" + MOCK)
            command.chmod(0o755)

    def run_sync(self, *, cli_apk=None, function="sync_apk", **overrides):
        # Reset counters so subtests are independent.
        for counter in self.root.glob("*.count"):
            counter.unlink()
        log = self.root / "calls.jsonl"
        if log.exists():
            log.unlink()
        cli_apk = str(self.apk) if cli_apk is None else str(cli_apk)
        config = {
            "app_id": APP_ID,
            "cli_apk": cli_apk,
            "ready": READY,
            "data_path": DATA_PATH,
            "paths": ["package:" + SYSTEM_PATH, "package:" + DATA_PATH],
        }
        config.update(overrides)
        (self.root / "config.json").write_text(json.dumps(config))
        env = os.environ.copy()
        env.update(
            PATH=str(self.bin) + os.pathsep + os.defpath,
            APK_SYNC_TEST_ROOT=str(self.root),
        )
        result = subprocess.run(
            [
                "/bin/sh", "-c",
                '. "$1"; app_id=$2; cli_apk=$3; "$4"',
                "apk-sync-test", str(SCRIPT), APP_ID, cli_apk, function,
            ],
            env=env, text=True, capture_output=True, timeout=30,
        )
        self.calls = (
            [json.loads(line) for line in log.read_text().splitlines()]
            if log.exists() else []
        )
        # These invariants apply to every scenario, not just successful installs.
        for call in self.calls:
            if call[0] == "pm" and call[1] != "path":
                self.assertEqual(call, ["pm", "install", "-r", "--user", "0", cli_apk])
            self.assertNotIn("-d", call)
            self.assertNotIn("-g", call)
            self.assertNotIn("uninstall", call)
            self.assertNotIn("clear", call)
            if call[0] == "timeout":
                self.assertEqual(call[1], "120" if call[2:4] == ["pm", "install"] else "30")
            if call[0] in ("pm", "dumpsys"):
                bound = "120" if call[1] == "install" else "30"
                self.assertIn(["timeout", bound] + call, self.calls)
        return result

    def installs(self):
        return [call for call in self.calls if call[:2] == ["pm", "install"]]

    def assert_skipped(self, result):
        self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(self.installs(), [])

    def test_identical_system_apk_still_installs_and_verifies(self):
        result = self.run_sync(cmp_matches=[True])
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(self.installs(), [
            ["pm", "install", "-r", "--user", "0", str(self.apk)]
        ])
        self.assertNotIn(["cmp", "-s", str(self.apk), SYSTEM_PATH], self.calls)
        self.assertEqual(self.calls.count(["dumpsys", "package", APP_ID]), 2)
        self.assertEqual(self.calls.count(["pm", "path", "--user", "0", APP_ID]), 2)
        self.assertIn(["cmp", "-s", str(self.apk), DATA_PATH], self.calls)
        telephony = self.calls.index(["dumpsys", "telephony.registry"])
        install = self.calls.index(self.installs()[0])
        self.assertLess(telephony, install)
        self.assertEqual(self.calls.count(["dumpsys", "telephony.registry"]), 1)
        self.assertIn("verified data APK", result.stdout)

    def test_equal_data_apk_skips_install(self):
        result = self.run_sync(paths=["package:" + DATA_PATH])
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(self.installs(), [])
        self.assertEqual(self.calls.count(["dumpsys", "package", APP_ID]), 1)
        self.assertNotIn(["dumpsys", "telephony.registry"], self.calls)

    def test_different_data_apk_installs_then_checks_new_bytes(self):
        result = self.run_sync(
            paths=["package:" + DATA_PATH], cmp_matches=[False, True]
        )
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(len(self.installs()), 1)
        self.assertEqual(self.calls.count(["cmp", "-s", str(self.apk), DATA_PATH]), 2)

    def test_failed_installs_never_fallback_or_verify(self):
        for reason in (
            "INSTALL_FAILED_UPDATE_INCOMPATIBLE",
            "INSTALL_FAILED_VERSION_DOWNGRADE",
            "INSTALL_PARSE_FAILED_NOT_APK",
        ):
            for exit_code in (0, 1):
                with self.subTest(reason=reason, exit_code=exit_code):
                    result = self.run_sync(
                        install_output="Failure [" + reason + "]", install_exit=exit_code
                    )
                    self.assertNotEqual(result.returncode, 0)
                    self.assertEqual(len(self.installs()), 1)
                    self.assertEqual(self.calls.count(["dumpsys", "package", APP_ID]), 1)
                    self.assertEqual(self.calls.count(["pm", "path", "--user", "0", APP_ID]), 1)

    def test_success_text_with_nonzero_exit_is_failure(self):
        for output in ("Success", "Warning: test warning\nSuccess"):
            with self.subTest(output=output):
                result = self.run_sync(install_exit=1, install_output=output)
                self.assertNotEqual(result.returncode, 0)
                self.assertEqual(len(self.installs()), 1)
                self.assertEqual(self.calls.count(["dumpsys", "package", APP_ID]), 1)
                self.assertEqual(self.calls.count(["pm", "path", "--user", "0", APP_ID]), 1)

    def test_warning_and_exact_success_line_are_accepted(self):
        result = self.run_sync(
            install_output="Warning: test warning before\nSuccess\nWarning: test warning after"
        )
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(len(self.installs()), 1)
        self.assertEqual(self.calls.count(["dumpsys", "package", APP_ID]), 2)
        self.assertIn("verified data APK", result.stdout)

    def test_nonexact_success_line_is_not_accepted(self):
        for output in ("Warning: Success", " Success", "Success ", "Success extra"):
            with self.subTest(output=output):
                result = self.run_sync(install_output=output)
                self.assertNotEqual(result.returncode, 0)
                self.assertEqual(len(self.installs()), 1)
                self.assertEqual(self.calls.count(["dumpsys", "package", APP_ID]), 1)

    def test_failed_initial_dumpsys_rejects_valid_looking_payload(self):
        self.assert_skipped(self.run_sync(package_exits=[1]))
        self.assertNotIn(["pm", "path", "--user", "0", APP_ID], self.calls)
        self.assertNotIn(["dumpsys", "telephony.registry"], self.calls)

    def test_failed_post_install_dumpsys_rejects_valid_looking_payload(self):
        result = self.run_sync(package_exits=[0, 1])
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(len(self.installs()), 1)
        self.assertEqual(self.calls.count(["dumpsys", "package", APP_ID]), 2)
        self.assertNotIn("verified data APK", result.stdout)

    def test_active_call_prevents_install(self):
        for state in (
            "mCallState=1", "mCallState=2", "mCallState=10",
            "Phone Id=0\n  mCallState=0\nPhone Id=1\n  mCallState=2",
            "Phone Id=0\n  mCallState=1\nPhone Id=1\n  mCallState=0",
        ):
            with self.subTest(state=state):
                self.assert_skipped(self.run_sync(telephony_state=state))
                self.assertEqual(self.calls.count(["dumpsys", "telephony.registry"]), 1)
                self.assertEqual(self.calls.count(["dumpsys", "package", APP_ID]), 1)

    def test_unknown_call_state_prevents_install(self):
        for state in ("", "Permission Denial", "mCallState=unknown", "mCallState="):
            with self.subTest(state=state):
                self.assert_skipped(self.run_sync(telephony_state=state))
                self.assertEqual(self.calls.count(["dumpsys", "telephony.registry"]), 1)

    def test_failed_telephony_query_rejects_even_idle_payload(self):
        self.assert_skipped(self.run_sync(telephony_exit=1, telephony_state="mCallState=0"))
        self.assertEqual(self.calls.count(["dumpsys", "telephony.registry"]), 1)

    def test_all_sim_slots_idle_allow_install(self):
        result = self.run_sync(
            telephony_state="Phone Id=0\n  mCallState=0\nPhone Id=1\n  mCallState=0"
        )
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(len(self.installs()), 1)

    def test_unavailable_owner_states_are_not_reinstalled(self):
        states = {
            "missing": READY.replace("User 0:", "User 10:"),
            "uninstalled": READY.replace("installed=true", "installed=false"),
            "hidden": READY.replace("hidden=false", "hidden=true"),
            "suspended": READY.replace("suspended=false", "suspended=true"),
        }
        for label, state in states.items():
            with self.subTest(label=label):
                self.assert_skipped(self.run_sync(states=[state]))
                self.assertFalse(any(call[:2] == ["pm", "path"] for call in self.calls))

    def test_apk_sync_does_not_depend_on_enabled_state(self):
        for enabled in (0, 1, 2, 3, 4):
            with self.subTest(enabled=enabled):
                result = self.run_sync(
                    states=[READY.replace("enabled=0", "enabled=" + str(enabled))]
                )
                self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
                self.assertFalse(any(
                    call[:2] in (["pm", "enable"], ["pm", "disable-user"], ["pm", "default-state"])
                    for call in self.calls
                ))

    def test_hidden_system_snapshot_cannot_supply_missing_privileges(self):
        snapshot = "\nHidden system packages:\n" + READY.partition("\n")[2]
        for fragment in (
            " SYSTEM", " PRIVILEGED",
            "      android.permission.CAPTURE_AUDIO_OUTPUT: granted=true\n",
            "      android.permission.CONTROL_INCALL_EXPERIENCE: granted=true\n",
        ):
            with self.subTest(missing=fragment):
                state = READY.replace(fragment, "") + snapshot
                self.assert_skipped(self.run_sync(states=[state]))

    def test_hidden_snapshot_alone_is_not_ready(self):
        state = READY.replace("Packages:", "Hidden system packages:")
        self.assert_skipped(self.run_sync(states=[state]))

    def test_missing_empty_and_ambiguous_module_paths(self):
        empty = self.apk.parent / "empty.apk"
        empty.touch()
        other = self.apk.parent / "other.apk"
        other.write_bytes(b"another APK")
        for path in (
            self.apk.parent / "missing.apk", empty, "",
            str(self.apk) + "\n" + str(other),
            str(self.apk) + " " + str(other),
            str(self.apk.parent / "*.apk"),
        ):
            with self.subTest(path=str(path)):
                self.assert_skipped(self.run_sync(cli_apk=path))
                self.assertFalse(any(call[0] in ("pm", "dumpsys") for call in self.calls))

    def test_split_and_malformed_package_paths_fail_closed(self):
        for path in (
            "", DATA_PATH, "package:relative/base.apk", "unexpected output",
            "package:" + DATA_PATH + "\npackage:/data/app/test/split.apk",
        ):
            with self.subTest(path=path):
                self.assert_skipped(self.run_sync(paths=[path]))

    def test_failed_path_query_is_not_trusted(self):
        self.assert_skipped(self.run_sync(path_exit=1))

    def test_boot_timeout_is_bounded_without_package_manager_calls(self):
        result = self.run_sync(boot=["0"])
        self.assert_skipped(result)
        self.assertEqual(self.calls.count(["getprop", "sys.boot_completed"]), 150)
        self.assertEqual(self.calls.count(["sleep", "2"]), 149)
        self.assertFalse(any(call[0] in ("pm", "dumpsys") for call in self.calls))
        self.assertIn("boot did not complete", result.stdout)

    def test_boot_eventually_completes_before_package_queries(self):
        result = self.run_sync(boot=["", "0", "1"])
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(self.calls[:5], [
            ["getprop", "sys.boot_completed"], ["sleep", "2"],
            ["getprop", "sys.boot_completed"], ["sleep", "2"],
            ["getprop", "sys.boot_completed"],
        ])
        self.assertEqual(len(self.installs()), 1)

    def test_post_install_wrong_or_ambiguous_path_is_failure(self):
        for path in (
            "package:" + SYSTEM_PATH, "", "not a package path",
            "package:" + DATA_PATH + "\npackage:/data/app/test/split.apk",
        ):
            with self.subTest(path=path):
                result = self.run_sync(paths=["package:" + SYSTEM_PATH, path])
                self.assertNotEqual(result.returncode, 0)
                self.assertEqual(len(self.installs()), 1)

    def test_post_install_missing_grants_is_failure(self):
        for permission in ("CAPTURE_AUDIO_OUTPUT", "CONTROL_INCALL_EXPERIENCE"):
            with self.subTest(permission=permission):
                state = READY.replace(
                    permission + ": granted=true", permission + ": granted=false"
                )
                result = self.run_sync(states=[READY, state])
                self.assertNotEqual(result.returncode, 0)
                self.assertEqual(len(self.installs()), 1)

    def test_post_install_different_bytes_is_failure(self):
        result = self.run_sync(cmp_matches=[False])
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(len(self.installs()), 1)


if __name__ == "__main__":
    unittest.main()
