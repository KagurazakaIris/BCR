# BCR (Iris)

Independent fork: [KagurazakaIris/BCR](https://github.com/KagurazakaIris/BCR), based on [chenxiaolong/BCR](https://github.com/chenxiaolong/BCR) by Andrew Gunnerson and contributors. No upstream endorsement is implied.

The first published fork release is v4.1 (`versionCode` 262400). Application and module ID: `io.github.kagurazakairis.bcr`. It uses its own APK signing key and is not an update to upstream BCR. The earlier v4.0 tag remains immutable without a release because its workflow failed before building.

**Fork modifications — 2026-12-24:** boot-time APK synchronization, independent application/module ID, update channel and APK signing identity, and build compatibility fixes. Fork debug module validated on a rooted OnePlus CPH2447 (Android 17) for installation, launch and outgoing call capture; see the README for test limits.

* [Changelog](https://github.com/KagurazakaIris/BCR/blob/v4.1/CHANGELOG.md)
* [Installation and usage](https://github.com/KagurazakaIris/BCR/blob/v4.1/README.md#usage)
* [Migration from upstream](https://github.com/KagurazakaIris/BCR/blob/v4.1/docs/MIGRATING.md)
* [Verify downloads](https://github.com/KagurazakaIris/BCR/blob/v4.1/README.md#verifying-digital-signatures)
* [Report a bug](https://github.com/KagurazakaIris/BCR/issues)

Verify the APK certificate, `SHA256SUMS`, and GitHub artifact provenance before installing this privileged system app. Release assets include the APK, module ZIP, `BCR-4.1-source.bundle`, `update.json`, `LICENSE.txt`, third-party notices and license texts, and public certificate files, covered by checksums and provenance. Update metadata links to the tagged changelog. A draft or workflow run alone is not a published release.

GPL-3.0-only permits modification and redistribution under its terms, without additional restrictions from this fork. Original and applicable third-party notices remain intact. The self-contained source bundle includes the complete reachable release history and signed tag needed by the build; see [source and build instructions](https://github.com/KagurazakaIris/BCR/blob/v4.1/README.md#building-from-source).

Upstream BCR and BCR (Iris) may coexist, but must never record the same call simultaneously. Switching is manual; no upstream app is automatically disabled and no data is automatically migrated or cleared.
