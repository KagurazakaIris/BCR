# Contributing

Contribute to [KagurazakaIris/BCR](https://github.com/KagurazakaIris/BCR), targeting `master`. This is an independent fork of [chenxiaolong/BCR](https://github.com/chenxiaolong/BCR) by Andrew Gunnerson and contributors. Preserve their copyright notices, GPL-3.0-only licensing, and applicable third-party dependency and asset notices.

* Use this fork's [issues](https://github.com/KagurazakaIris/BCR/issues) for bugs and feature discussions, and [pull requests](https://github.com/KagurazakaIris/BCR/pulls) for changes.
* Keep commits scoped and explain the change and its tests. A `Signed-off-by` trailer is preferred. GPG-sign commits when possible; maintainer release tags must be GPG-signed.
* Never submit private keys, keystores, passwords, tokens, call audio, phone numbers, contacts, or private logs. Review and redact diagnostics before sharing even when debug logging masks sensitive fields.

## AI transparency

This fork accepts AI-assisted contributions. We prefer that pull requests disclose the assistance, its scope, and the contributor's validation. Contributors remain responsible for correctness, licensing, and review.

These are this fork's contribution preferences, not additional license restrictions. Everyone retains the rights to modify and redistribute the software under GPL-3.0-only, independently of contributing here.

## Testing

Use Java 21 and Android SDK 37 (Build Tools 37.0.0). Run:

```bash
./gradlew build zipDebug -x assembleRelease
```

Report the results and any tests you could not run. For recording or module changes, also test on a supported, consenting test device: installation and reboot, permissions, incoming and outgoing calls, saved output, and the changed behavior. Test direct boot or module synchronization when relevant. Disable other recorders yourself before testing; do not silently disable apps or clear their data.

Debug builds use a different signing key from official releases. Follow [migration](./docs/MIGRATING.md) and [release signing](./docs/RELEASING.md) rather than attempting to overwrite an incompatible installation.
