# Host regression tests

From the repository root:

```sh
python3 -m unittest discover -s tests -v
```

Requires Python 3, `/bin/sh`, and standard host `awk`/`grep`; no extra Python
dependencies, Android SDK, root, or connected phone are needed.

`test_apk_sync.py` sources the actual `app/magisk/apk_sync.sh` in `/bin/sh`.
Temporary PATH mocks intercept `getprop`, `timeout`, `pm`, `dumpsys`, `cmp`,
and `sleep`. The module APK is a real temporary file; installed APK paths and
comparisons are simulated. Commands are recorded to check install arguments,
timeouts, boot bounds, and the absence of destructive fallbacks.
Package and telephony dumpsys responses and exit statuses are simulated separately,
including active/unknown calls, failed pre/post verification, and install warnings.

`test_release_verification.py` checks release identity, signing-tool output,
update metadata, and required license payloads using synthetic artifacts.
`test_release_state.py` mocks Git and GitHub responses to check tag identity and
stable-version ordering. Neither test contacts GitHub or uses private signing keys.
