# BCR (Iris)

<img src="app/images/icon.svg" alt="BCR (Iris) icon" width="72" />

BCR (Iris) automatically records incoming and outgoing phone calls on Android. It pairs the recording engine from Basic Call Recorder with a searchable recording library, offline transcription, and optional WebDAV archiving.

[Download](https://github.com/KagurazakaIris/BCR/releases/latest) · [User guide](docs/USER-GUIDE.md) · [Changelog](CHANGELOG.md) · [Report an issue](https://github.com/KagurazakaIris/BCR/issues)

## Project and upstream

BCR (Iris) is maintained independently by KagurazakaIris, based on [chenxiaolong/BCR](https://github.com/chenxiaolong/BCR) by Andrew Gunnerson and upstream contributors. I develop features for my own recording workflow and periodically review upstream changes, bringing in applicable security, bug, and Android compatibility fixes. Releases follow this fork's own schedule.

BCR (Iris) uses its own application and module ID (`io.github.kagurazakairis.bcr`), APK signing key, and update channel. If you already use upstream BCR, follow the [migration guide](docs/MIGRATING.md) to keep your recordings and set up the new app.

## Features

| Feature | What you can do |
| --- | --- |
| Automatic recording | Use recording rules, choose your audio format and storage directory, and capture calls before the first unlock after reboot. |
| [Recording library](docs/USER-GUIDE.md#recording-library) | Play recordings, view call details, manage files, and search by phone number or transcript text. |
| [Offline transcription](docs/USER-GUIDE.md#offline-transcription) | Use Qwen3-ASR-0.6B or TinyASR to transcribe new recordings automatically or select existing recordings for individual or batch jobs. Audio stays on the device during transcription. |
| [WebDAV archiving](docs/USER-GUIDE.md#webdav-archiving) | Send new recordings, metadata, and available transcripts to your WebDAV server over HTTPS. BCR verifies the uploaded files before removing their local copies. |

## Usage

BCR requires **Android 9 or newer** and installation as a privileged system app. Use Magisk or KernelSU on a rooted device, or compatible custom firmware that supports system app installation. Installing the APK alone on stock, unrooted Android does not grant the permissions needed to capture call audio.

1. Download `BCR-<version>-release.zip` from the [latest stable release](https://github.com/KagurazakaIris/BCR/releases/latest) and [verify it](#verifying-digital-signatures).
2. Install the ZIP in your module manager and reboot. On KernelSU, make sure a metamodule is installed and **Unmount modules** is disabled in BCR's app profile. See the [installation guide](docs/USER-GUIDE.md#installation-and-first-run) for custom firmware and troubleshooting.
3. Open BCR (Iris), choose an output directory, grant the requested recording permissions, and enable call recording. Disable any other recorder for the same calls and check a test recording on your device.

BCR does not play a recording announcement into the call. See [recording announcement and consent](docs/USER-GUIDE.md#recording-announcement).

**Updating:** Check for updates in your module manager, or install the newer Iris module ZIP over the current version and reboot. Stable modules use this fork's [`update.json`](https://github.com/KagurazakaIris/BCR/releases/latest/download/update.json).

## Verifying digital signatures

Download `SHA256SUMS` and the release files from the same release, then run `sha256sum -c SHA256SUMS`. Checksums verify file integrity. To verify provenance, use [GitHub CLI](https://cli.github.com/manual/gh_attestation_verify) for each downloaded payload. Substitute the actual filename and tag:

```bash
gh attestation verify ./BCR-4.2-release.zip \
    --repo KagurazakaIris/BCR \
    --signer-workflow KagurazakaIris/BCR/.github/workflows/release.yml \
    --source-ref refs/tags/v4.2
```

To verify the APK certificate, extract the module ZIP and run:

```bash
apksigner verify --print-certs system/priv-app/io.github.kagurazakairis.bcr/app-release.apk
```

Compare the signer certificate SHA-256 digest with [`signing/release-certificate.sha256`](signing/release-certificate.sha256) at the corresponding signed tag. The separately published APK should match the APK inside the ZIP. The [maintainer's GPG key](.github/keys/maintainer.asc) (`9745A3E3BCBA2A4972ECD3868D44609B4EAABB77`) signs commits and release tags. The [release guide](docs/RELEASING.md#signing-identities) explains the separate APK, GPG, and GitHub signing identities.

## Building from source

Install Java 21, Android SDK 37 with Build Tools 37.0.0, NDK `28.2.13676358`, CMake `3.31.6`, and stable Rust with the Android targets. Make `cargo` available on `PATH`.

```bash
rustup toolchain install stable --profile minimal --target aarch64-linux-android,x86_64-linux-android
rustup default stable
```

For development, clone `https://github.com/KagurazakaIris/BCR.git`. To build a specific release, clone its tag from GitHub or from the verified source bundle attached to that release:

```bash
git clone --branch v4.2 https://github.com/KagurazakaIris/BCR.git BCR
# Or: git clone --branch v4.2 ./BCR-4.2-source.bundle BCR
cd BCR
./gradlew assembleDebug zipDebug
```

The module ZIP is written to `app/build/distributions/debug/`. The source bundle is self-contained and includes the signed tag and the Git history required by the build. Debug APKs use a different signing key from published releases. See the [release guide](docs/RELEASING.md#signing-identities) for signed builds.

## Contributing and license

Report bugs and discuss changes in [this fork's issue tracker](https://github.com/KagurazakaIris/BCR/issues). See [CONTRIBUTING.md](CONTRIBUTING.md) for testing and contribution guidelines.

BCR (Iris) is licensed under **[GPL-3.0-only](LICENSE)**. The original copyright and license notices from Andrew Gunnerson and upstream contributors are retained. Third-party dependencies and assets retain their respective licenses and notices.
