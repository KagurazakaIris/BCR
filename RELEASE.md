# BCR (Iris)

Independent fork: [KagurazakaIris/BCR](https://github.com/KagurazakaIris/BCR), based on [chenxiaolong/BCR](https://github.com/chenxiaolong/BCR) by Andrew Gunnerson and contributors. No upstream endorsement is implied.

Version 4.2 (`versionCode` 262656) updates BCR (Iris) v4.1. Application and module ID: `io.github.kagurazakairis.bcr`. It uses the fork's existing APK signing key and is not an update to upstream BCR.

**What's new — 2027-01-01**

* Browse and play recordings in the app, view call details and transcripts, and search by phone number or transcript text.
* Transcribe recordings offline with Qwen3-ASR or TinyASR. Select a model and language, queue recordings in batches, and follow progress in the app.
* Optionally archive new recordings to WebDAV. If transcription is enabled, it runs on the device before archiving; files are read back and verified before local copies are removed.

* [Changelog](https://github.com/KagurazakaIris/BCR/blob/v4.2/CHANGELOG.md)
* [Installation and usage](https://github.com/KagurazakaIris/BCR/blob/v4.2/README.md#usage)
* [Migration from upstream](https://github.com/KagurazakaIris/BCR/blob/v4.2/docs/MIGRATING.md)
* [Verify downloads](https://github.com/KagurazakaIris/BCR/blob/v4.2/README.md#verifying-digital-signatures)
* [Report a bug](https://github.com/KagurazakaIris/BCR/issues)

Verify the APK certificate, `SHA256SUMS`, and GitHub artifact provenance before installing this privileged system app. Release assets include the APK, module ZIP, `BCR-4.2-source.bundle`, `update.json`, `LICENSE.txt`, third-party notices and license texts, and public certificate files, covered by checksums and provenance. Update metadata links to the tagged changelog. A draft or workflow run alone is not a published release.

GPL-3.0-only permits modification and redistribution under its terms, without additional restrictions from this fork. Original and applicable third-party notices remain intact. The self-contained source bundle includes the complete reachable release history and signed tag needed by the build; see [source and build instructions](https://github.com/KagurazakaIris/BCR/blob/v4.2/README.md#building-from-source).

Upstream BCR and BCR (Iris) may coexist, but must never record the same call simultaneously. Switching is manual; no upstream app is automatically disabled and no data is automatically migrated or cleared.
