# BCR (Iris)

Independent fork: [KagurazakaIris/BCR](https://github.com/KagurazakaIris/BCR), based on [chenxiaolong/BCR](https://github.com/chenxiaolong/BCR) by Andrew Gunnerson and contributors. No upstream endorsement is implied.

Version 4.3 (`versionCode` 262912) updates BCR (Iris) v4.2. Application and module ID: `io.github.kagurazakairis.bcr`. It uses the fork's existing APK signing key and is not an update to upstream BCR.

**What's new — 2027-01-01**

* **Test WebDAV uploads before saving.** BCR uploads and verifies a temporary file, then attempts to remove it. The test uses the settings currently entered and leaves recordings and the upload queue alone.
* **Separate local storage from WebDAV uploads.** Automatic upload has its own switch and destination settings. Local recording retention controls only on-device cleanup; remote retention is managed by the server.
* **Clearer upload status.** See why an upload failed or which recordings need the previous destination. Retry appears only when available, and test results leave the dialog in place.

* [Changelog](https://github.com/KagurazakaIris/BCR/blob/v4.3/CHANGELOG.md)
* [Installation and usage](https://github.com/KagurazakaIris/BCR/blob/v4.3/README.md#usage)
* [Migration from upstream](https://github.com/KagurazakaIris/BCR/blob/v4.3/docs/MIGRATING.md)
* [Verify downloads](https://github.com/KagurazakaIris/BCR/blob/v4.3/README.md#verifying-digital-signatures)
* [Report a bug](https://github.com/KagurazakaIris/BCR/issues)

Verify the APK certificate, `SHA256SUMS`, and GitHub artifact provenance before installing this privileged system app. Release assets include the APK, module ZIP, `BCR-4.3-source.bundle`, `update.json`, `LICENSE.txt`, third-party notices and license texts, and public certificate files, covered by checksums and provenance. Update metadata links to the tagged changelog. A draft or workflow run alone is not a published release.

GPL-3.0-only permits modification and redistribution under its terms, without additional restrictions from this fork. Original and applicable third-party notices remain intact. The self-contained source bundle includes the complete reachable release history and signed tag needed by the build; see [source and build instructions](https://github.com/KagurazakaIris/BCR/blob/v4.3/README.md#building-from-source).

Upstream BCR and BCR (Iris) may coexist, but must never record the same call simultaneously. Switching is manual; no upstream app is automatically disabled and no data is automatically migrated or cleared.
