#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 BCR contributors
# SPDX-License-Identifier: GPL-3.0-only

"""Verify fork release artifacts before staging public release assets.

No Android device, signing keys, network access, or third-party Python packages
are used. The caller supplies trusted Android SDK tool executable paths.
"""

import argparse
import hashlib
import io
import json
from pathlib import Path
import re
import shlex
import subprocess
import sys
import zipfile


APP_ID = "io.github.kagurazakairis.bcr"
PROJECT_URL = "https://github.com/KagurazakaIris/BCR"
APK_LICENSE_ASSETS = (
    "assets/licenses/GPL-3.0-only.txt",
    "assets/licenses/Apache-2.0.txt",
    "assets/licenses/kudzu-6.1.2-LICENSE.txt",
    "assets/THIRD-PARTY-NOTICES.txt",
)


class VerificationError(ValueError):
    """An artifact does not satisfy the release contract."""


def require(condition, message):
    if not condition:
        raise VerificationError(message)


def release_version(tag):
    match = re.fullmatch(r"v(0|[1-9][0-9]{0,2})\.(0|[1-9][0-9]{0,2})", tag)
    require(match is not None, "tag must be vMAJOR.MINOR (components 0..255)")
    major, minor = map(int, match.groups())
    require(major <= 255 and minor <= 255, "tag components must be 0..255")
    return tag[1:], (major << 16) | (minor << 8)


def certificate_digest(value):
    normalized = value.strip().replace(":", "").lower()
    require(re.fullmatch(r"[0-9a-f]{64}", normalized) is not None,
            "certificate SHA-256 must contain exactly 64 hex digits")
    return normalized


def unique_pairs(pairs):
    result = {}
    for key, value in pairs:
        require(key not in result, f"duplicate field: {key}")
        result[key] = value
    return result


def verify_signer_output(stdout, expected_digest):
    """Accept legacy output or one pinned signer per recognized APK scheme.

    Build Tools 37 reports certificate blocks per scheme rather than only the
    consolidated legacy Signer #1 block. Scheme repetition is not deduplicated:
    it could represent additional signers, even if the certificates are equal.
    Numbered scheme signers, SDK-range/rotation records, source stamps, and
    unknown certificate records are deliberately outside this release contract.
    """
    records = []
    for line in stdout.splitlines():
        if "certificate SHA-256 digest:" not in line:
            continue
        match = re.fullmatch(
            r"(Signer #1|V(?:1|2|3|3\.0|3\.1|4) Signer:) "
            r"certificate SHA-256 digest: (.+)", line.strip())
        require(match is not None, "cannot parse APK signer certificate")
        label, digest = match.groups()
        require(certificate_digest(digest) == expected_digest,
                "APK signer certificate does not match pinned certificate")
        # V3 and V3.0 refer to the same scheme, not two independent records.
        records.append(label.replace("V3 Signer:", "V3.0 Signer:"))
    require(records, "expected an APK signer certificate")
    require(len(records) == len(set(records)),
            "expected exactly one APK signer certificate per scheme")
    require("Signer #1" not in records or len(records) == 1,
            "ambiguous mixed legacy and scheme signer output")


def sources_apk_sync(service):
    for line in service.splitlines():
        tokens = shlex.split(line, comments=True)
        if (len(tokens) >= 2 and tokens[0] in (".", "source")
                and (tokens[1] == "apk_sync.sh"
                     or tokens[1].endswith("/apk_sync.sh"))):
            return True
    return False


def verify_release(*, tag, zip_path, apk, metadata, certificate, apksigner,
                   aapt2, output):
    """Validate all inputs, then stage three assets and sorted SHA256SUMS.

    Raises VerificationError (or an input/tool I/O exception) on failure.
    Validation failures never create the output directory or write output files.
    Existing output directories must be empty and must not be symbolic links.
    Returns the output directory Path.
    """
    version, code = release_version(tag)
    zip_path, apk, metadata, certificate, output = map(
        Path, (zip_path, apk, metadata, certificate, output))
    require(not output.is_symlink(), "output must not be a symbolic link")
    require(not output.exists() or
            (output.is_dir() and not any(output.iterdir())),
            "output must be absent or an empty directory")

    zip_bytes = zip_path.read_bytes()
    apk_bytes = apk.read_bytes()
    metadata_bytes = metadata.read_bytes()
    expected_digest = certificate_digest(certificate.read_text(encoding="utf-8"))
    info = json.loads(metadata_bytes, object_pairs_hook=unique_pairs)
    require(isinstance(info, dict), "metadata must be a JSON object")
    expected = {
        "version": version,
        "versionCode": code,
        "zipUrl": f"{PROJECT_URL}/releases/download/{tag}/BCR-{version}-release.zip",
        "changelog": f"{PROJECT_URL}/raw/{tag}/app/magisk/updates/release/changelog.txt",
    }
    for key, value in expected.items():
        require(type(info.get(key)) is type(value) and info[key] == value,
                f"metadata {key} does not match release")

    # Check packaged notices, not source-tree assets: only the delivered bytes
    # matter here. Exact license-text review remains a source/release obligation.
    with zipfile.ZipFile(io.BytesIO(apk_bytes)) as archive:
        names = archive.namelist()
        require(len(names) == len(set(names)), "APK contains duplicate member names")
        for name in APK_LICENSE_ASSETS:
            require(name in names, f"APK is missing {name}")
            require(archive.read(name).strip(), f"APK license asset is empty: {name}")

    with zipfile.ZipFile(io.BytesIO(zip_bytes)) as archive:
        names = archive.namelist()
        require(len(names) == len(set(names)), "ZIP contains duplicate member names")
        required = ("module.prop", "apk_sync.sh", "service.sh", "LICENSE",
                    f"system/priv-app/{APP_ID}/app-release.apk")
        for name in required:
            require(name in names, f"ZIP is missing {name}")
        license_text = archive.read("LICENSE").strip()
        require(b"GNU GENERAL PUBLIC LICENSE" in license_text
                and b"Version 3, 29 June 2007" in license_text,
                "ZIP LICENSE must contain the GPL version 3 header")
        props = []
        for line in archive.read("module.prop").decode("utf-8").splitlines():
            line = line.strip()
            if not line or line.startswith("#"):
                continue
            require("=" in line, "invalid module.prop line")
            key, value = line.split("=", 1)
            props.append((key.strip(), value.strip()))
        props = unique_pairs(props)
        for key, value in {
            "id": APP_ID,
            "name": "BCR (Iris)",
            "version": tag,
            "versionCode": str(code),
            "updateJson": f"{PROJECT_URL}/releases/latest/download/update.json",
        }.items():
            require(props.get(key) == value, f"module.prop {key} does not match release")
        require("KagurazakaIris" in props.get("author", ""),
                "module.prop author must contain KagurazakaIris")
        require(sources_apk_sync(archive.read("service.sh").decode("utf-8")),
                "service.sh must source apk_sync.sh")
        require(archive.read(required[-1]) == apk_bytes,
                "embedded APK differs from standalone APK")

    signed = subprocess.run(
        [str(apksigner), "verify", "--print-certs", str(apk)],
        check=True, capture_output=True, text=True)
    verify_signer_output(signed.stdout, expected_digest)

    badging = subprocess.run(
        [str(aapt2), "dump", "badging", str(apk)],
        check=True, capture_output=True, text=True)
    package_lines = [line for line in badging.stdout.splitlines()
                     if line.startswith("package:")]
    require(len(package_lines) == 1, "expected exactly one badging package line")
    tokens = shlex.split(package_lines[0])[1:]
    require(all("=" in token for token in tokens), "invalid badging package line")
    package = unique_pairs(token.split("=", 1) for token in tokens)
    for key, value in {"name": APP_ID, "versionCode": str(code),
                       "versionName": version}.items():
        require(package.get(key) == value, f"APK {key} does not match release")

    # Verify that the tools inspected the same APK bytes we compared and stage.
    require(apk.read_bytes() == apk_bytes, "APK changed during verification")
    require(not output.is_symlink(), "output must not be a symbolic link")
    if output.exists():
        require(output.is_dir() and not any(output.iterdir()),
                "output must remain empty")
    else:
        output.mkdir(parents=True)
    assets = {
        f"BCR-{version}-release.zip": zip_bytes,
        f"BCR-{version}-release.apk": apk_bytes,
        "update.json": metadata_bytes,
    }
    for name, content in sorted(assets.items()):
        with (output / name).open("xb") as stream:
            stream.write(content)
    sums = "".join(f"{hashlib.sha256(content).hexdigest()}  {name}\n"
                   for name, content in sorted(assets.items()))
    with (output / "SHA256SUMS").open("x", encoding="utf-8") as stream:
        stream.write(sums)
    return output


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--tag", required=True)
    parser.add_argument("--zip", dest="zip_path", type=Path, required=True)
    for option in ("apk", "metadata", "certificate", "apksigner", "aapt2", "output"):
        parser.add_argument(f"--{option}", type=Path, required=True)
    args = parser.parse_args(argv)
    try:
        verify_release(**vars(args))
    except (ValueError, OSError, zipfile.BadZipFile, RuntimeError,
            subprocess.SubprocessError) as exc:
        print(f"Release verification failed: {exc}", file=sys.stderr)
        return 1
    print(f"Verified release {args.tag}: {args.output}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
