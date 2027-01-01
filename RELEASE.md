# BCR (Iris)

Independent fork: [KagurazakaIris/BCR](https://github.com/KagurazakaIris/BCR), based on [chenxiaolong/BCR](https://github.com/chenxiaolong/BCR) by Andrew Gunnerson and contributors. No upstream endorsement is implied.

Version 4.4 (`versionCode` 263168) updates BCR (Iris) v4.3. Application and module ID: `io.github.kagurazakairis.bcr`. It uses the fork's existing APK signing key and is not an update to upstream BCR.

**What's new — 2027-01-01**

* **Keep local recordings after WebDAV upload.** BCR uploads separate private copies and verifies them before removing those copies, leaving recordings and transcripts in your local library.
* **Manage uploads in one place.** Open **WebDAV uploads** from WebDAV settings or a notification to see file progress, recent history, error reasons, and retry individual or failed uploads.
* **Recover pending recordings.** Recordings left only in the private WebDAV queue by earlier versions are restored to local storage. Notifications also show active upload progress.

* [Changelog](https://github.com/KagurazakaIris/BCR/blob/v4.4/CHANGELOG.md)
* [Installation and usage](https://github.com/KagurazakaIris/BCR/blob/v4.4/README.md#usage)
* [Migration from upstream](https://github.com/KagurazakaIris/BCR/blob/v4.4/docs/MIGRATING.md)
* [Verify downloads](https://github.com/KagurazakaIris/BCR/blob/v4.4/README.md#verifying-digital-signatures)
* [Report a bug](https://github.com/KagurazakaIris/BCR/issues)

Verify the APK certificate, `SHA256SUMS`, and GitHub artifact provenance before installing this privileged system app. Release assets include the APK, module ZIP, `BCR-4.4-source.bundle`, `update.json`, `LICENSE.txt`, third-party notices and license texts, and public certificate files, covered by checksums and provenance. Update metadata links to the tagged changelog. A draft or workflow run alone is not a published release.

GPL-3.0-only permits modification and redistribution under its terms, without additional restrictions from this fork. Original and applicable third-party notices remain intact. The self-contained source bundle includes the complete reachable release history and signed tag needed by the build; see [source and build instructions](https://github.com/KagurazakaIris/BCR/blob/v4.4/README.md#building-from-source).

Upstream BCR and BCR (Iris) may coexist, but must never record the same call simultaneously. Switching is manual; no upstream app is automatically disabled and no data is automatically migrated or cleared.
