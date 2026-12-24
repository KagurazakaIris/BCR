# Migrating from upstream BCR

BCR (Iris) is a separate application and root module, not an in-place update to upstream BCR.

| | Upstream | BCR (Iris) |
| --- | --- | --- |
| Application/module ID | `com.chiller3.bcr` | `io.github.kagurazakairis.bcr` |
| Default app label | BCR | BCR (Iris) |
| Default recordings | `/sdcard/Android/data/com.chiller3.bcr/files` | `/sdcard/Android/data/io.github.kagurazakairis.bcr/files` |
| System APK | `/system/priv-app/com.chiller3.bcr/app-release.apk` | `/system/priv-app/io.github.kagurazakairis.bcr/app-release.apk` |

The source namespace and standalone Java classes remain `com.chiller3.bcr`. Do not replace those class names with the new application ID.

## Switch safely

1. Finish any active call or recording. Back up recordings before changing or removing an installation. Use the existing recording notification's `Open` or `Share` actions, or copy recordings from an accessible output directory. Verify the copies before continuing.
2. Note your upstream settings and recording rules so you can recreate them manually. There is no automatic settings or recording migration, and this guide does not provide a settings import/export feature.
3. Manually turn off call recording in upstream BCR and any other recorder. Installing this fork does not silently toggle or disable the original app, uninstall it, or clear its data.
4. Download and [verify](../README.md#verifying-digital-signatures) this fork's stable APK and module ZIP. Install its module following [Usage](../README.md#usage), then reboot.
5. Open BCR (Iris), grant permissions, select an output directory, recreate your settings, and enable recording. Make a consented test call and check the saved audio before relying on it.

Both apps can remain installed, but **never enable both to record the same call**. Their independent IDs do not prevent audio capture conflicts. The original app's private data is not automatically available to this fork. Removing an app may remove its app-specific recordings; keep verified copies elsewhere first.

## Signing and future updates

This fork uses a dedicated PKCS12 release key, incompatible with upstream's APK signing identity. Debug builds also use a different key. Neither is an in-place replacement for an APK signed by another key. Do not clear data or uninstall an installation just to bypass a signature error without first preserving its recordings and planning recovery.

Stable fork modules check:

```
https://github.com/KagurazakaIris/BCR/releases/latest/download/update.json
```

Metadata is published with each validated stable release, not by manually updating JSON on `master`. Prereleases are not offered through this update channel. If no stable release has been published, the endpoint may not yet exist.
