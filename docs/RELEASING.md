# Releasing BCR (Iris)

Repository: [KagurazakaIris/BCR](https://github.com/KagurazakaIris/BCR), branch `master`. The first published independent release is **v4.1**, not a continuation under upstream's signing identity. The immutable v4.0 tag has no release because its workflow failed setup before building.

## Signing identities

* **APK:** a dedicated PKCS12 release keystore, alias `bcr-release`. Keep the private keystore and recovery copies locally protected, outside the repository. The keystore and key use the same strong passphrase. Preserve this key for future APK updates.
* **Public APK identity:** commit only [`signing/release-certificate.pem`](../signing/release-certificate.pem) and its certificate SHA-256 fingerprint, [`signing/release-certificate.sha256`](../signing/release-certificate.sha256). Check the actual certificate and APK against that fingerprint before tagging; never use a placeholder.
* **Commits and tags:** the maintainer's GPG key, fingerprint `9745A3E3BCBA2A4972ECD3868D44609B4EAABB77`, with public key [`.github/keys/maintainer.asc`](../.github/keys/maintainer.asc). Keep its private key local. **Never upload the existing GPG private key to Actions**, use it as an APK key, or confuse it with an artifact attestation.
* **Artifact provenance:** GitHub Actions attestations identify the repository, release workflow, source tag, and artifact digests. They are separate from the APK certificate and GPG tag signature.

Configure these Actions secrets through GitHub's secure settings, never in tracked files, workflow literals, logs, issues, or shell history:

| Secret | Value |
| --- | --- |
| `RELEASE_KEYSTORE_BASE64` | Base64 encoding of the dedicated PKCS12 keystore; base64 is not encryption |
| `RELEASE_KEYSTORE_PASSPHRASE` | Keystore passphrase |
| `RELEASE_KEY_PASSPHRASE` | The same passphrase for the signing key |

`RELEASE_KEY_ALIAS=bcr-release` is a nonsecret workflow environment literal, not a secret. The workflow decodes the keystore into temporary runner storage and supplies its path as `RELEASE_KEYSTORE`; never persist the private keystore as an artifact or cache.

To build a release ZIP locally with your own PKCS12 signing key, run the following in a Bash shell. The passphrase prompts do not echo input.

```bash
export RELEASE_KEYSTORE=/path/to/release-keystore.p12
export RELEASE_KEY_ALIAS=bcr-release
read -r -s -p 'Keystore passphrase: ' RELEASE_KEYSTORE_PASSPHRASE
printf '\n'
read -r -s -p 'Key passphrase: ' RELEASE_KEY_PASSPHRASE
printf '\n'
export RELEASE_KEYSTORE_PASSPHRASE RELEASE_KEY_PASSPHRASE
./gradlew zipRelease
unset RELEASE_KEYSTORE_PASSPHRASE RELEASE_KEY_PASSPHRASE
```

## Prepare and tag

1. Review the intended commit on `master`, release workflow, dependency changes, changelog, public certificates, and migration notes. Preserve Andrew Gunnerson/chenxiaolong attribution, GPL-3.0-only, historical changelog links, and applicable third-party notices. Do not add license restrictions or imply upstream endorsement.
2. Install the toolchain listed under [Building from source](../README.md#building-from-source), including Java 21, the Android SDK, NDK, CMake, and the Rust Android targets. Then run:

   ```bash
   ./gradlew build zipDebug -x assembleRelease
   ```

3. Validate installation and recording on a supported test device with consent. Check root-module mounting and reboot behavior when affected. Never enable another recorder simultaneously; do not silently change another app or clear its data. Document actual results rather than treating upstream-ID tests as validation. The fork debug module was checked on a rooted OnePlus CPH2447 (Android 17) for boot synchronization, launch, and outgoing 10000 call capture; FFmpeg reported a trailing-packet warning on the Ogg/Opus recording, and incoming calls and human two-way audio remain untested.
4. Run `./gradlew preRelease` and review its changes before committing the release freeze. Freeze the version header and dated modifications in `CHANGELOG.md`, release notes, and `changelog.txt` so all release links reference the intended immutable tag (`v4.1` initially), not `master`. Preserve historical upstream links.
5. Create a GPG-signed annotated tag on the reviewed release commit on `master`, using exactly `v<major>.<minor>`. For the first published release this is `v4.1`; at that exact tag, `versionName` must be `4.1` and `versionCode` must be `262400`. Verify the tag locally with the expected maintainer key before pushing it. Do not use a three-component tag or tag an unreviewed branch.

## Build, validate, publish

The release workflow [`.github/workflows/release.yml`](../.github/workflows/release.yml) runs on release tags or via `workflow_dispatch` with a selected existing release tag. A manual run must build that tag, not the dispatch branch's current application code.

Before publishing it must:

1. Serialize releases repository-wide. Validate the tag format, GPG signature, trusted maintainer identity, and that the tagged commit belongs to `master`. Reject non-increasing stable versions and check the remote tag's peeled commit against the selected source before publication. Protect `v*` tags against updates and deletion.
2. Check out that exact tag with history available, run the tests and checks, and build the release APK and module ZIP with the dedicated release key.
3. Verify the APK signature and public certificate fingerprint, application/module ID `io.github.kagurazakairis.bcr`, version, ZIP contents, and that the ZIP contains the same APK as the standalone asset.
4. Generate release-local `update.json` linking to the tagged changelog. The update metadata must identify this tag's version/code and immutable release ZIP URL, not an upstream asset or a development build.
5. Prepare `BCR-<version>-source.bundle` (for v4.1, `BCR-4.1-source.bundle`) containing the signed tag and all Git history reachable from it, with no prerequisites. Verify it can be cloned independently and that its tag resolves to the release commit. Include the complete tracked source and build scripts; never include the private APK keystore, local signing paths, passwords, or GPG private key.
6. Include `LICENSE.txt` and the public APK certificate and fingerprint as release assets. Generate `SHA256SUMS` covering the APK, module ZIP, source bundle, metadata, license, and public certificate files, and create GitHub artifact provenance attestations covering those payloads. Validate hashes and provenance for the files to be published.
7. Publish all payloads, checksums, and provenance bundle together only after every gate succeeds. A failed check must not expose a new stable update.

The module's update endpoint is:

```
https://github.com/KagurazakaIris/BCR/releases/latest/download/update.json
```

Do **not** manually mutate update JSON on `master`. Prereleases and unvalidated builds must never become stable module updates. Do not overwrite an existing published tag or replace its assets with different bytes; prepare a new version instead.

After publication, download the assets from the release and repeat the [user verification procedure](../README.md#verifying-digital-signatures). Confirm the latest stable metadata resolves to that release and all referenced assets exist. Record publication as complete only after these checks succeed.

Follow the tagged [source-access instructions](../README.md#building-from-source) using both the repository and the downloaded source bundle. Keep the immutable tag and corresponding source available with the binaries. Third-party dependencies and assets retain their applicable licenses and notices; this checklist is not a third-party legal audit.
