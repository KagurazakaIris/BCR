# SPDX-FileCopyrightText: 2026 BCR contributors
# SPDX-License-Identifier: GPL-3.0-only

import contextlib
import importlib.util
import io
import json
from pathlib import Path
import subprocess
import sys
import unittest
from unittest.mock import patch


TOOLS = Path(__file__).resolve().parents[1] / "tools"
with patch.object(sys, "path", [str(TOOLS), *sys.path]):
    SPEC = importlib.util.spec_from_file_location(
        "check_release_state", TOOLS / "check_release_state.py")
    release_state = importlib.util.module_from_spec(SPEC)
    SPEC.loader.exec_module(release_state)


HEAD = "a" * 40
TAG_OBJECT = "b" * 40
OTHER = "c" * 40
REF = "refs/tags/v4.0"


def result(stdout, returncode=0):
    return subprocess.CompletedProcess([], returncode, stdout, "private diagnostic")


def response(status=200, body=None, returncode=None):
    if body is None:
        body = {"tag_name": "v3.12", "draft": False, "prerelease": False}
    if not isinstance(body, str):
        body = json.dumps(body)
    if returncode is None:
        returncode = 0 if status == 200 else 1
    return result(f"HTTP/2.0 {status} Status\r\nContent-Type: application/json\r\n"
                  f"\r\n{body}", returncode)


class ReleaseStateTests(unittest.TestCase):
    def setUp(self):
        self.head = HEAD
        self.tag_object = TAG_OBJECT
        self.kind = "tag"
        self.commit = HEAD
        self.remote = f"{TAG_OBJECT}\t{REF}\n{HEAD}\t{REF}^{{}}\n"
        self.api = response()
        self.git_failure = None
        self.calls = []
        self.run = patch.object(release_state.subprocess, "run", side_effect=self.fake_run)
        self.run.start()
        self.addCleanup(self.run.stop)

    def fake_run(self, args, **kwargs):
        self.calls.append(args)
        self.assertEqual(kwargs, {
            "check": False, "capture_output": True, "text": True, "timeout": 120,
        })
        if args[0] == "gh":
            self.assertEqual(args, [
                "gh", "api", "--hostname", "github.com", "--method", "GET",
                "--include", "repos/KagurazakaIris/BCR/releases/latest",
            ])
            return self.api
        self.assertEqual(args[0], "git")
        if self.git_failure:
            return self.git_failure
        outputs = {
            ("rev-parse", "--verify", "HEAD"): self.head,
            ("rev-parse", "--verify", REF): self.tag_object,
            ("cat-file", "-t", TAG_OBJECT): self.kind,
            ("rev-parse", "--verify", f"{REF}^{{commit}}"): self.commit,
            ("ls-remote", "--tags", "origin", REF, f"{REF}^{{}}"): self.remote,
        }
        return result(outputs[tuple(args[1:])])

    def check(self):
        release_state.check_release_state("v4.0")

    def reject(self):
        with self.assertRaises(ValueError):
            self.check()

    def test_newer_candidate_passes(self):
        self.check()
        self.assertEqual(len(self.calls), 6)

    def test_first_release_404_passes(self):
        self.api = response(404, {"message": "Not Found"})
        self.check()

    def test_head_mismatch_rejected_before_network(self):
        self.commit = OTHER
        self.reject()
        self.assertFalse(any(call[1] in ("ls-remote", "api") for call in self.calls))

    def test_lightweight_tag_rejected(self):
        self.kind = "commit"
        self.reject()

    def test_remote_commit_moved(self):
        self.remote = f"{TAG_OBJECT}\t{REF}\n{OTHER}\t{REF}^{{}}\n"
        self.reject()

    def test_remote_tag_object_moved_on_same_commit(self):
        self.remote = f"{OTHER}\t{REF}\n{HEAD}\t{REF}^{{}}\n"
        self.reject()

    def test_missing_deleted_duplicate_or_unexpected_remote_refs(self):
        for remote in ("", f"{TAG_OBJECT}\t{REF}\n",
                       self.remote + f"{HEAD}\t{REF}^{{}}\n",
                       self.remote + f"{OTHER}\trefs/tags/v4.1\n",
                       "malformed\n"):
            with self.subTest(remote=remote):
                self.remote = remote
                self.reject()

    def test_equal_or_older_candidate_rejected(self):
        for stable in ("v4.0", "v4.1", "v5.0"):
            with self.subTest(stable=stable):
                self.api = response(body={
                    "tag_name": stable, "draft": False, "prerelease": False,
                })
                self.reject()

    def test_http_errors_fail_closed(self):
        for status in (301, 401, 403, 429, 500, 503):
            with self.subTest(status=status):
                self.api = response(status, {"message": "error"})
                self.reject()

    def test_network_failure_without_headers_rejected(self):
        self.api = result("", 1)
        self.reject()

    def test_success_status_with_failed_command_rejected(self):
        self.api = response(returncode=1)
        self.reject()

    def test_404_with_abnormal_command_failure_rejected(self):
        self.api = response(404, {"message": "Not Found"}, returncode=2)
        self.reject()

    def test_bad_json_and_incorrect_types_rejected(self):
        for body in ("not JSON", "[]", "null", "{}",
                     '{"draft":false,"draft":true}', '{"draft":false}'):
            with self.subTest(body=body):
                self.api = response(body=body)
                self.reject()

    def test_404_requires_valid_not_found_response(self):
        for body in ("bad JSON", "[]", {}, {"message": "Unauthorized"}):
            with self.subTest(body=body):
                self.api = response(404, body)
                self.reject()

    def test_stable_requires_canonical_tag_and_boolean_flags(self):
        baseline = {"tag_name": "v3.12", "draft": False, "prerelease": False}
        for field, value in (
                ("tag_name", "v3.12.0"), ("tag_name", "v03.12"),
                ("tag_name", "v256.0"), ("tag_name", None),
                ("tag_name", 3), ("draft", True), ("draft", 0),
                ("prerelease", True), ("prerelease", 0)):
            with self.subTest(field=field, value=value):
                self.api = response(body={**baseline, field: value})
                self.reject()

    def test_missing_stable_flags_rejected(self):
        for field in ("draft", "prerelease"):
            body = {"tag_name": "v3.12", "draft": False, "prerelease": False}
            del body[field]
            self.api = response(body=body)
            self.reject()

    def test_candidate_validation_precedes_commands(self):
        for tag in ("v4.0.0", "v04.0", "v256.0", "--help"):
            with self.subTest(tag=tag), self.assertRaises(ValueError):
                release_state.check_release_state(tag)
        self.assertEqual(self.calls, [])

    def test_git_errors_fail_closed(self):
        self.git_failure = result("", 128)
        self.reject()

    def test_invalid_object_ids_fail_closed(self):
        self.head = "not-an-object"
        self.reject()

    def test_consecutive_http_header_blocks_use_final_status(self):
        self.api.stdout = "HTTP/1.1 100 Continue\r\n\r\n" + self.api.stdout
        self.check()
        self.api = response(500, {})
        self.api.stdout = "HTTP/1.1 200 Connection established\r\n\r\n" + self.api.stdout
        self.reject()

    def test_malformed_http_headers_rejected(self):
        for stdout in ('{"message":"Not Found"}', "HTTP/2.0 200\n\n",
                       "HTTP/2.0 200\ninvalid-header\n\n{}",
                       "NOTHTTP 404\n\n{}"):
            with self.subTest(stdout=stdout):
                self.api = result(stdout)
                self.reject()

    def test_cli_success_and_failure_do_not_echo_tool_diagnostics(self):
        stdout, stderr = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
            self.assertEqual(release_state.main(["--tag", "v4.0"]), 0)
            self.api = result("secret response body", 1)
            self.assertEqual(release_state.main(["--tag", "v4.0"]), 1)
        self.assertEqual(stdout.getvalue(), "Release-state check passed\n")
        self.assertEqual(stderr.getvalue(), "Release-state check failed\n")

    def test_cli_command_exceptions_fail_without_diagnostics(self):
        for error in (OSError("secret"), subprocess.TimeoutExpired("secret", 120)):
            with self.subTest(error=type(error).__name__):
                stderr = io.StringIO()
                with patch.object(release_state, "command", side_effect=error), \
                        contextlib.redirect_stderr(stderr):
                    self.assertEqual(release_state.main(["--tag", "v4.0"]), 1)
                self.assertEqual(stderr.getvalue(), "Release-state check failed\n")


if __name__ == "__main__":
    unittest.main()
