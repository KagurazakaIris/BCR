#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 BCR contributors
# SPDX-License-Identifier: GPL-3.0-only

"""Read-only release identity and stable-version gate.

Run before building and again immediately before publication. Signature and
master-ancestry verification are separate workflow gates. Repository-wide
release serialization and protected tags are needed to close publication races.
"""

import argparse
import json
import re
import subprocess
import sys

from verify_release import VerificationError, release_version, require, unique_pairs


LATEST_ENDPOINT = "repos/KagurazakaIris/BCR/releases/latest"


def command(args):
    """Capture tool output without forwarding potentially sensitive diagnostics."""
    return subprocess.run(
        args, check=False, capture_output=True, text=True, timeout=120)


def git_output(*args):
    result = command(["git", *args])
    require(result.returncode == 0, "Git release-state query failed")
    return result.stdout.strip()


def object_id(value):
    require(re.fullmatch(r"(?:[0-9a-f]{40}|[0-9a-f]{64})", value) is not None,
            "Git returned an invalid object ID")
    return value


def http_response(stdout):
    """Parse included HTTP headers, accepting consecutive interim/header blocks."""
    remaining = stdout.replace("\r\n", "\n")
    while True:
        headers, separator, body = remaining.partition("\n\n")
        require(bool(separator), "GitHub API response is missing HTTP headers")
        lines = headers.splitlines()
        match = re.fullmatch(r"HTTP/\d+(?:\.\d+)? ([1-5][0-9]{2})(?: .*)?",
                             lines[0] if lines else "")
        require(match is not None, "GitHub API response has an invalid HTTP status")
        require(all(":" in line for line in lines[1:]),
                "GitHub API response has invalid HTTP headers")
        status = int(match.group(1))
        if body.startswith("HTTP/"):
            remaining = body
            continue
        return status, body


def check_release_state(tag):
    """Reject changed tags and candidates not newer than the latest stable release."""
    _, candidate_code = release_version(tag)
    ref = f"refs/tags/{tag}"
    head = object_id(git_output("rev-parse", "--verify", "HEAD"))
    tag_object = object_id(git_output("rev-parse", "--verify", ref))
    require(git_output("cat-file", "-t", tag_object) == "tag",
            "Release requires an annotated tag")
    tagged_commit = object_id(git_output("rev-parse", "--verify", f"{ref}^{{commit}}"))
    require(head == tagged_commit, "HEAD does not match the release tag commit")

    # Do not use --refs: the remote peeled commit is an independent identity gate.
    remote = git_output("ls-remote", "--tags", "origin", ref, f"{ref}^{{}}")
    remote_refs = {}
    for line in remote.splitlines():
        fields = line.split("\t")
        require(len(fields) == 2, "Remote tag response is malformed")
        oid, name = fields
        require(name in (ref, f"{ref}^{{}}") and name not in remote_refs,
                "Remote tag response contains unexpected or duplicate refs")
        remote_refs[name] = object_id(oid)
    require(remote_refs == {ref: tag_object, f"{ref}^{{}}": head},
            "Remote release tag is missing or differs from the local tag")

    response = command([
        "gh", "api", "--hostname", "github.com", "--method", "GET",
        "--include", LATEST_ENDPOINT,
    ])
    status, body = http_response(response.stdout)
    require(status in (200, 404), "GitHub latest-release query returned an HTTP error")
    require(response.returncode == 0 if status == 200
            else response.returncode in (0, 1),
            "GitHub latest-release query failed")
    try:
        latest = json.loads(body, object_pairs_hook=unique_pairs)
    except (ValueError, TypeError):
        raise VerificationError("GitHub latest-release response has invalid JSON") from None
    require(isinstance(latest, dict), "GitHub latest-release response must be an object")
    if status == 404:
        require(latest.get("message") == "Not Found",
                "GitHub latest-release 404 response is malformed")
        return
    require(latest.get("draft") is False and latest.get("prerelease") is False,
            "GitHub latest release is not a published stable release")
    stable_tag = latest.get("tag_name")
    require(isinstance(stable_tag, str), "GitHub latest release has no tag")
    _, stable_code = release_version(stable_tag)
    require(candidate_code > stable_code,
            "Candidate version must be newer than the current stable release")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--tag", required=True)
    args = parser.parse_args(argv)
    try:
        check_release_state(args.tag)
    except (ValueError, OSError, subprocess.SubprocessError):
        # Never echo tool stderr, API bodies, or exception-provided diagnostics.
        print("Release-state check failed", file=sys.stderr)
        return 1
    print("Release-state check passed")
    return 0


if __name__ == "__main__":
    sys.exit(main())
