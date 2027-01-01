# Basic Call Recorder — BCR (Iris)

<img src="app/images/icon.svg" alt="app icon" width="72" />

BCR is a simple Android call recording app for rooted devices or devices running custom firmware. Once enabled, it stays out of the way and automatically records incoming and outgoing calls in the background.

This is [KagurazakaIris/BCR](https://github.com/KagurazakaIris/BCR), an independently maintained fork of [chenxiaolong/BCR](https://github.com/chenxiaolong/BCR) by Andrew Gunnerson and upstream contributors. The default app label is **BCR (Iris)**. Its application and module ID is `io.github.kagurazakairis.bcr`; the original source namespace and Java class names remain `com.chiller3.bcr`.

The first published fork release is **v4.1**, with a dedicated APK signing key. It is not an upstream update and is not endorsed by the upstream authors. See [migration](./docs/MIGRATING.md) before switching from upstream.

**Fork modifications — 2026-12-24:** added boot-time APK synchronization for root-hiding compatibility, introduced the independent application/module ID, stable update channel and APK signing identity, and fixed build compatibility. Original Andrew Gunnerson/chenxiaolong and contributor copyright notices are retained. Validated on a rooted OnePlus CPH2447 running Android 17: module installation, boot-time APK synchronization, app launch, and an outgoing 10000 call recorded to Ogg/Opus with metadata. FFmpeg decoded the audio but reported a trailing-packet warning; incoming calls and human two-way audio were not verified.

* [Downloads](https://github.com/KagurazakaIris/BCR/releases)
* [Bug reports](https://github.com/KagurazakaIris/BCR/issues)
* [Source (master)](https://github.com/KagurazakaIris/BCR/tree/master)
* [Contributing](./CONTRIBUTING.md)

<img src="app/images/light.png" alt="light mode screenshot" width="200" /> <img src="app/images/dark.png" alt="dark mode screenshot" width="200" />

## Features

* Supports Android 9 and newer
* Supports output in various formats:
  * OGG/Opus - Lossy, smaller files, default on Android 10+
  * M4A/AAC - Lossy, smaller files, default on Android 9
  * FLAC - Lossless, larger files
  * WAV/PCM - Lossless, largest files, least CPU usage
  * AMR-WB/AMR-NB - Lossy, smallest files, mono-only
* Supports stereo recording (separate uplink and downlink channels)
  * NOTE: This is only known to work on Pixel devices running newer versions of Android. Other devices may have unexpected behavior, such as lack of separation between uplink and downlink or even no audio at all. Try recording test calls before relying on this feature.
* Supports Android's Storage Access Framework (can record to SD cards, USB devices, etc.)
* Direct boot aware (records calls prior to first unlock after a reboot)
* Auto-record rules
* Quick settings toggle
* No persistent notification unless a recording is in progress
* In-app recording library with playback, metadata, and transcripts
* Optional offline call transcription with Qwen3-ASR-0.6B or TinyASR
* Optional WebDAV archiving
* Supports both Magisk and KernelSU

## Non-features

As the name alludes, BCR intends to be a basic as possible. The project will have succeeded at its goal if the only updates it ever needs are for compatibility with new Android versions. Thus, many potentially useful features will never be implemented, such as:

* Support for old Android versions (support is dropped as soon as maintenance becomes cumbersome)
* Workarounds for [OEM-specific battery optimization and app killing behavior](https://dontkillmyapp.com/)
* Workarounds for devices that don't support the [`VOICE_CALL` audio source](https://developer.android.com/reference/android/media/MediaRecorder.AudioSource#VOICE_CALL) (eg. using microphone + speakerphone)
* Support for stock, unrooted firmware

## Usage

1. Download the latest stable version from this fork's [releases page](https://github.com/KagurazakaIris/BCR/releases). Before installing, follow [verifying digital signatures](#verifying-digital-signatures).

2. Install BCR as a system app.

    * **For devices rooted with Magisk/KernelSU**, simply flash the zip as a Magisk/KernelSU module from within the respective application.
        * **If you use KernelSU**, ensure that a metamodule is installed. Then, in KernelSU Manager, change BCR's app profile to "Custom" and disable the "Unmount modules" option. BCR's files must remain mounted or else the app will crash.
        * After boot, the module installs its APK as a system-app update for the device owner (user 0), preserving app data. This works around root hiding that makes the system APK inaccessible. Matching data APKs are left alone; Android checks signatures and rejects downgrades. Failures are logged to `/data/local/tmp/io.github.kagurazakairis.bcr_service.log`. The update changes shared package code but does not install BCR for additional users.
        * **The system module must still be mounted.** The data APK cannot replace missing system privileges and is not automatically removed when the module is uninstalled. Detected cellular calls postpone synchronization until another boot, but calls arriving during installation are not protected. After an installation timeout, check the installed APK before retrying. Recovery installs do not run synchronization; install the APK manually if root hiding makes the system APK inaccessible.
        * **For LineageOS (and LineageOS-based OS) users**, there is a rare OS bug where Android will sometimes fail to create BCR's app data directory, leading to a crash with a `Failed to prepare` log message. This can be fixed by manually creating BCR's app data directory via adb:
          ```bash
          adb shell mkdir -p /sdcard/Android/data/io.github.kagurazakairis.bcr/files
          adb shell chmod -R 777 /sdcard/Android/data/io.github.kagurazakairis.bcr
          ```

    * **For unrooted custom firmware**, flash the zip while booted into recovery.
        * **NOTE**: The `READ_CALL_LOG` permission is hard restricted in Android 10+, which prevents it from being granted, even via Android's settings. To remove this restriction, run via adb after rebooting back into Android:
          ```bash
          # If rooted, run inside of `su`:
          CLASSPATH=/system/priv-app/io.github.kagurazakairis.bcr/app-release.apk app_process / com.chiller3.bcr.standalone.RemoveHardRestrictionsKt

          # If unrooted, install BCR as both a user app and a system app:
          pm install /system/priv-app/io.github.kagurazakairis.bcr/app-release.apk
          ```
        * Manually extracting the files from the `system/` folder in the zip will also work as long as files have `644` permissions, directories have `755` permissions, and both have the `u:object_r:system_file:s0` SELinux label. This can be done by modifying the `system` image on a PC and then reflashing it. This method is required if `system` is formatted as erofs since erofs is always read-only.

3. Reboot and open BCR.

    If other call recorders are installed, make sure to disable their phone call recording functionality. On most devices, a phone call cannot be recorded by two apps at the same time. However, it is fine to have BCR record phone calls and another app record eg. VOIP calls.

    Also, disable any AI-related functionality in the dialer app. These features also rely on Android's call recording APIs.

4. Enable call recording and pick an output directory.

    If no output directory is selected or if the output directory is no longer accessible, then recordings will be saved to `/sdcard/Android/data/io.github.kagurazakairis.bcr/files`. Note that on Android 12+, `/sdcard/Android/data/` is only accessible via USB or DocumentsUI (AOSP's built in file manager). The output directory can be opened in the system file manager by long pressing the output directory setting.

    When enabling call recording the first time, BCR will prompt for microphone, notification (Android 13+), call log, contacts, and phone permissions. Only microphone and notification permissions are required for basic call recording functionality. If additional permissions are granted, more information is added to the output filename. For example, the contacts permission will allow the contact name to be added to the filename.

    See the [permissions section](#permissions) below for more details about the permissions.

## Recording library

Open **Recordings** from the main screen to play local recordings, view call details and transcripts, or rename and delete files. Calls appear with their saved details when metadata is available; older recordings without metadata still appear by filename. You can request offline transcription for one recording, selected recordings, or the entire library once the model is installed. When renaming or deleting audio, you can explicitly include the matching metadata and transcript. The library reads the selected output directory and BCR's fallback directory. Recordings already archived to WebDAV are stored on the server.

Search the local library by transcript content or phone number. Search is case-insensitive and supports multiple keywords; filenames, paths, and contact names are not searched. Select-all and batch transcription apply only to the current results. When selected recordings already have transcripts, BCR asks whether to overwrite all of them or skip the existing transcripts. Batch TinyASR transcription can run up to three jobs in parallel; Qwen3-ASR runs one job at a time.

Choose the offline transcription model and its language from **Settings → Transcription**. TinyASR uses smaller per-language packs and can run several batch jobs in parallel; Qwen3-ASR offers higher accuracy and can detect the language automatically or use a forced language.

Open **Transcription tasks** from the library to follow queued and running work. The task view shows queue position, processing stage, elapsed time, and measured segment progress when available. Progress updates at segment boundaries; it does not estimate word-by-word progress inside a segment.

## Recording announcement

Unlike the built-in call recording functionality of the preinstalled dialer app on some devices, BCR does not announce that the call is being recorded to the other party. BCR never outputs audio of any kind to the call audio stream.

When BCR is enabled, avoid using the dialer's built-in call recorder at all. There's a very good chance that using it will cause unexpected behavior, like both recordings failing or the dialer announcing that the call is being recorded.

If you live in a jurisdiction where two-party consent is required, you are responsible for informing the other party that the call is being recorded. If needed, auto-record rules can be used to discard recordings by default. However, note that if you choose to preserve the recording during the middle of the call, the recording will contain full call, not just the portion after the other party consented.

## Direct boot

BCR is direct boot aware, meaning that it's capable of running and recording calls before the device is initially unlocked following a reboot. In this state, most of BCR's functionality will still work, aside from features that require the contact list or call log. In practice, this means:

* If auto-record rules are set up, the contact and contact group conditions will not match.
* It's not possible to manually preserve the recording if an auto-record rule is set to discard it because BCR's notification is not accessible before the initial unlock.
* The output filename, if using the default template, will only contain the caller ID, not the contact name or call log name.

However, if the device is unlocked before the call ends, then none of these limitations apply.

The output directory is not available before the device is unlocked for the first time. BCR stores recordings internally and moves them to the output directory or processes the WebDAV queue after the first unlock.

## WebDAV archiving

In **Output directory → WebDAV**, enable archiving and enter the HTTPS URL of an existing directory. If the server uses HTTP Basic authentication, enter the username and password for that directory. The server must allow full `GET` requests and conditional `PUT` requests (`If-None-Match: *`).

BCR queues new, completed recordings and their JSON metadata in private storage. If offline transcription is enabled, BCR finishes the transcript on the device before uploading the recording and its `*.transcript.txt` file. A transcription failure keeps the recording in the queue; select **Retry** in the WebDAV settings to try again. Uploads use the final filenames, and BCR reads each file back to verify SHA-256 before removing the local copies. Uploads wait for network access and for the first device unlock. Archiving does not upload old recordings or debug logs. Local file retention does not apply to queued recordings or remote files.

The WebDAV settings show pending and blocked recordings. If the server already has a different file at the upload path, BCR keeps the local recording instead of replacing the remote file. Resolve the conflict on the server and select **Retry**. Disabling archiving leaves queued recordings on the device. Changing the destination does not send those recordings to the new server; restore the previous directory URL and username to resume them. Recordings interrupted before they could enter the queue can be recovered to `WebDAV recovery` in the default local storage directory.

## Permissions

* `CAPTURE_AUDIO_OUTPUT` (**automatically granted by system app permissions**)
  * Needed to capture the call audio stream.
* `CONTROL_INCALL_EXPERIENCE` (**automatically granted by system app permissions**)
  * Needed to monitor the phone call state for starting and stopping the recording and gathering call information for the output filename.
* `RECORD_AUDIO` (**must be granted by the user**)
  * Needed to capture the call audio stream.
* `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MICROPHONE` (**automatically granted at install time**)
  * Needed to run the call recording service.
* `POST_NOTIFICATIONS` (**must be granted by the user on Android 13+**)
  * Needed to show notifications.
  * A notification is required for running the call recording service in foreground mode or else Android will not allow access to the call audio stream.
* `READ_CALL_LOG` (**optional**)
  * If allowed, the name as shown in the call log can be added to the output filename.
  * This is also required to show the correct phone number when using call redirection apps.
* `READ_CONTACTS` (**optional**)
  * If allowed, the contact name can be added to the output filename. It also allows auto-record rules to match contacts and contact groups.
* `RECEIVE_BOOT_COMPLETED`, `FOREGROUND_SERVICE_SPECIAL_USE` (**automatically granted at install time**)
  * Needed to automatically move recordings made before the initial device unlock to the output directory.
* `READ_PHONE_STATE` (**optional**)
  * If allowed, the SIM slot for devices with multiple active SIMs is added to the output filename.
* `VIBRATE` (**automatically granted at install time**)
  * If vibration is enabled for BCR's notifications in Android's settings, BCR will perform the vibration. Android itself does not respect the vibration option when a phone call is active.
* `INTERNET`, `ACCESS_NETWORK_STATE` (**automatically granted at install time**)
  * Used by optional WebDAV archiving to upload and verify recordings on the configured server.
  * `INTERNET` is also used to download the optional offline transcription model after confirmation. Transcription runs on the device.

BCR grants another app access to a recording or transcript only when you open or share that file.

## Call redirection

BCR has limited support for call redirection apps, like Google Voice. Redirected calls can be recorded only if the call redirection service uses standard telephone calls behind the scenes (instead of VOIP).

There are several limitations when recording redirected calls compared to regular calls:

* The call must not be a conference call. Otherwise, the filename will only show the call redirection service's proxy phone number.
* Auto-record rules will not work properly. Redirected calls will never match any rules for specified contacts and will only match the `All other calls` rule.
* During the call, BCR's notification will only show the call redirection service's proxy phone number.
* BCR must be granted the call logs permission.
* The dialer app must put the original phone number into the system call log. The AOSP and Google dialer apps do, but other OEM dialer apps might not.

These limitations exist because when a call is redirected, only the dialer app itself is aware of the original phone number. The Android telephony system is not aware of it. BCR can only find the original phone number by searching the system call log when the dialer adds the entry at the end of the call.

## Filename template

BCR supports customizing the template used for determining the output filenames of recordings. The default template is:

```
{date}[_{direction}|][_sim{sim_slot}|][_{phone_number}|][_[{contact_name}|{caller_name}|{call_log_name}]|]
```

### Template syntax

* Curly braces (`{var}`) are used to refer to variables. Variables are replaced by the value they represent. For example, `{phone_number}` is replaced by the actual phone number of the call.
* Square brackets (`[{var}|default]`) are used for specifying fallbacks. For example, `[{contact_name}|{caller_name}|Unknown]` will insert the contact name if the number is in the contacts. Otherwise, it'll fall back to the caller ID or `Unknown` if neither the contact name nor caller ID exist. Falling back to an empty string is perfectly valid too. For example, `[{contact_name}|]` evaluates to either the contact name or nothing.

### Template variables

* `{date}`: The timestamp of the call. The default timestamp format tries to be as unambiguous as possible and is in the form: `20230414_215701.088-0400`. A custom timestamp format can be specified with `{date:<format string>}`. For example, `{date:yyyy-MM-dd @ h.mm.ss a}` would produce `2023-04-14 @ 9.57.01 PM`. A full list of timestamp formatting characters can be found in [Android's documentation](https://developer.android.com/reference/java/time/format/DateTimeFormatterBuilder#appendPattern(java.lang.String)).
  * The special `{date:unix_s}` and `{date:unix_ms}` variables can be used for Unix timestamps in seconds and milliseconds, respectively.
  * For the file retention feature to work, the date must not immediately follow another variable. For example, `{phone_number}{date}` will cause file retention to be disabled, but `{phone_number} ({date})` works because there's some text ` (` between the two variables.
  * If the date format is changed, the old recordings should be manually renamed or moved to another directory to ensure that they won't inadvertently be deleted. For example, if `yyMMdd_HHmmss` was changed to `HHmmss_yyMMdd`, the timestamps from the old recording's filenames would be parsed incorrectly and may get deleted.
* `{direction}`: **[Android 10+ only]** For 1-on-1 calls, either `in` or `out` depending on if the call is an incoming or outgoing call. If the call is a conference call, then `conference` is used instead.
* `{sim_slot}`: **[Android 11+ only]** The SIM slot number for the call (counting from 1). This is only defined for multi-SIM devices that have multiple SIMs active and if BCR is granted the Phone permission.
  * To include the SIM slot even if there's only one active SIM, use `{sim_slot:always}`.
* `{phone_number}`: The phone number for the call. This is undefined for private calls. The default formatting is unspecified and the number is presented however Android decides to do so. To format with a specific format:
  * `{phone_number:E.164}`: International E.164 format (`+<country code><subscriber>` with no whitespace or separators).
  * `{phone_number:international}`: Country code followed by country-specific style.
  * `{phone_number:national}`: Country-specific style without country code.
  * Sometimes, there is not enough information to format the phone number in these specific formats. It's best to specify a fallback to the default format, such as `[{phone_number:E.164}|{phone_number}|]`.
* `{caller_name}`: The caller ID as provided by CNAP from the carrier.
* `{contact_name}` The name of the (first) contact associated with the phone number. This is only defined if BCR is granted the Contacts permission.
* `{call_log_name}`: The name shown in the call log. This may include more information, like the name of the business, if the system dialer performs reverse lookups. This is only defined if BCR is granted the Read Call Logs permission.

### Subdirectories

The filename template supports specifying subdirectories using the `/` character. Slashes are allowed anywhere inside the filename template, including `{date}` (eg. `{date:yyyy/MM/dd}`). However, any slashes that appear after expanding other variables will be replaced with underscores. For example, if the caller ID for a call is `First/Last`, then `{caller_name}` is expanded to `First_Last`.

Note that due to Android Storage Access Framework's poor performance, using subdirectories may significantly slow down the saving of the recording on some devices. On Android builds with a good SAF implementation, this may only be a few seconds. On the OEM Android build with the worst known SAF implementation, this could take several minutes. The delay is proportional to the number of files in the output directory.

## Offline transcription

Offline transcription is off by default. Choose **Qwen3-ASR-0.6B** ([official Hugging Face repository](https://huggingface.co/Qwen/Qwen3-ASR-0.6B), approximately 1.88 GB, about 3.8 GB during installation, at least 5 GiB RAM reported by Android) or **TinyASR** ([TelegramMessenger/TinyASR](https://huggingface.co/TelegramMessenger/TinyASR), about 30–45 MB per language pack including helpers). TinyASR uses exactly one selected language at a time, so choosing TinyASR or changing its language prompts to download the corresponding language pack. Qwen3-ASR can detect the language automatically or use a selected language. Downloads wait for an unmetered connection. Transcription requires an arm64 or x86-64 device.

Open **Transcription tasks** to see queued and running work, including the current processing stage and progress. Finished jobs leave the list; saved transcripts appear with their recordings in **Recordings**.

After the model is ready, BCR transcribes newly saved recordings in the background and saves a UTF-8 `*.transcript.txt` file next to each recording. Recordings made before the first device unlock are eligible after they move to the output directory or the WebDAV queue becomes accessible. The job may be delayed while the battery is low, and processing on the CPU can take longer than the call itself. Turning transcription off cancels pending local-only jobs and pauses WebDAV entries already waiting for a transcript until transcription is enabled again. Verified models are kept for later use; when switching models or languages, downloaded models remain available.

## Metadata file

BCR writes a JSON file beside each saved recording with the call details and audio information it has. The file uses the same base name as the audio, with a `.json` extension.

The JSON structure is shown in the following example. Note that only `app_version_code`, `app_version_name`, `timestamp_unix_ms`, `timestamp`, and `output.format.*` are guaranteed to exist. If the value for a field can't be determined (eg. when an error occurs or a required permission is denied), then it is set to `null`. Fields that are guaranteed to exist will never be removed in a minor release of BCR, only in a major release.

```jsonc
{
    // BCR version code.
    "app_version_code": 196608,

    // BCR version name.
    "app_version_name": "3.0",

    // The timestamp represented as milliseconds since the Unix epoch in UTC.
    "timestamp_unix_ms": 1689817988931,

    // The timestamp represented as ISO8601 (+ offset) in the local time zone.
    "timestamp": "2023-07-19T21:53:08.931-04:00",

    // The Android app handling the call. "com.android.phone" is a native
    // cellular call.
    "package_name": "com.android.phone",

    // The call direction ("in", "out", or "conference").
    // [Android 10+ only]
    "direction": "in",

    // The SIM slot used for the call.
    // [Android 11+ only; requires the Phone permission]
    "sim_slot": 1,

    // The name shown in the dialer's call log. This may include the business'
    // name for dialers that perform reverse lookups.
    // [Requires the Call Log permission]
    "call_log_name": "John Doe",

    // Details about the other party or parties in the call. There will be
    // multiple entries for conference calls.
    "calls": [
        {
            // The raw phone number as reported by Android. For outgoing calls,
            // this is usually what the user typed. For incoming calls, this is
            // usually E.164 formatted. This will be null for private calls.
            "phone_number": "+11234567890",

            // The phone number formatted as E.164. This will be null for
            // private calls.
            "phone_number_e164": "+11234567890",

            // The phone number formatted using the country-specific style. This
            // will be null for private calls or if Android cannot determine the
            // country.
            "phone_number_formatted": "(123) 456-7890",

            // The caller name/ID as reported by CNAP from the carrier.
            "caller_name": "John Doe",

            // The contact name associated with the phone number.
            // [Requires the Contacts permission]
            "contact_name": "John Doe"
        }
    ],

    // Details about the output file.
    "output": {
        // Details about the output file format.
        "format": {
            // The audio encoding format.
            "type": "OGG/Opus",

            // The MIME type of the container format (eg. OGG).
            "mime_type_container": "audio/ogg",

            // The MIME type of the raw audio stream (eg. Opus).
            "mime_type_audio": "audio/opus",

            // The type of the parameter value below. Either "bitrate",
            // "compression_level", or "none".
            "parameter_type": "bitrate",

            // The encoder quality/size parameter.
            "parameter": 48000
        },

        // Details about the recording and encoding process. If the recording
        // process fails, this is set to null.
        "recording": {
            // The total number of audio frames that BCR read from the audio
            // device. A frame is defined as a bundle of samples, with one
            // sample per channel. This value includes the periods of time where
            // the recording was paused or on hold.
            "frames_total": 40000,

            // The number of audio frames that were actually saved to the output
            // file. A frame is defined as a bundle of samples, with one sample
            // per channel. This value excludes the periods of time where the
            // recording was paused or on hold.
            "frames_encoded": 32000,

            // The number of samples per second of audio.
            "sample_rate": 16000,

            // The number of channels in the audio.
            "channel_count": 1,

            // The total wall time from when the recording process began to when
            // it ended. If duration_secs_total is significantly lower than this
            // value, then Android sent less audio to BCR than expected.
            "duration_secs_wall": 3.0,

            // The total time in seconds that BCR read from the audio device.
            // (Equal to: frames_total / sample_rate)
            "duration_secs_total": 2.5,

            // The time in seconds of audio actually saved to the output file.
            // (Equal to: frames_encoded / sample_rate)
            "duration_secs_encoded": 2.0,

            // The size of the recording buffer in frames. This is the maximum
            // number of audio frames read from the audio driver before it is
            // passed to the audio encoder.
            "buffer_frames": 3840,

            // The number of buffer overruns. This is the number of times that
            // the CPU or storage couldn't keep up while encoding the raw audio,
            // resulting in skips (loss of audio). This value cannot be
            // calculated accurately and is just an estimate.
            "buffer_overruns": 0,

            // Whether the call was ever paused by the user.
            "was_ever_paused": false,

            // Whether the call was ever placed on hold (call waiting).
            "was_ever_holding": false
        }
    }
}
```

## Advanced features

This section describes BCR's hidden advanced features.

### Debug mode

BCR has a hidden debug mode that can be enabled or disabled by long pressing the version number.

When debug mode is enabled, BCR will write a log file to the output directory after a call recording completes. It is named the same way as the audio file. The log file contains the same messages as what `adb logcat` would show, except messages not relevant to BCR are filtered out (BCR does not have permission to access those messages anyway).

Within the log file, BCR aims to never log any sensitive information. Information about the current call, like the phone number, are replaced with placeholders instead, like `<phone number>`. However, other information can't be easily redacted this way will be truncated instead. For example, when the file retention feature cleans up old files, filenames like `20230101_010203.456+0000_out_1234567890_John_Doe.oga` are logged as `20<...>ga`.

When reporting bugs, please include the log file as it is extremely helpful for identifying what might be wrong. (But please double check the log file to ensure there's no sensitive information!)

## How it works

BCR relies heavily on system app permissions in order to function properly. This is primarily because of two permissions:

* `CONTROL_INCALL_EXPERIENCE`

    This permission allows Android's telephony service to bind to BCR's `InCallService` without BCR being a wearable companion app, a car UI, or the default dialer. Once bound, the service will receive callbacks for call change events (eg. incoming call in the ringing state). This method is much more reliable than using the `READ_PHONE_STATE` permission and relying on `android.intent.action.PHONE_STATE` broadcasts.

    This method has a couple additional benefits. Due to the way that the telephony service binds to BCR's `InCallService`, the service can bring itself in and out of the foreground as needed when a call is in progress and access the audio stream without hitting Android 12+'s background microphone access limitations. It also does not require the service to be manually started from an `ACTION_BOOT_COMPLETED` broadcast receiver and thus is not affected by that broadcast's delays during initial boot.

* `CAPTURE_AUDIO_OUTPUT`

    This permission is used to record from the `VOICE_CALL` audio stream. This stream, along with some others, like `VOICE_DOWNLINK` and `VOICE_UPLINK`, cannot be accessed without this system permission.

With these two permissions, BCR can reliably detect phone calls and record from the call's audio stream. The recording process pulls PCM s16le raw audio and uses Android's built-in encoders to produce the compressed output file.

## Verifying digital signatures

Fork releases use a dedicated APK signing key, `SHA256SUMS`, and GitHub artifact provenance attestations. Upstream's APK certificate and SSH ZIP signature instructions do **not** authenticate this fork. For historical upstream releases, use their corresponding documentation, including version 1.30's [`README.md`](https://github.com/chenxiaolong/BCR/blob/v1.30/README.md#verifying-digital-signatures).

### Verifying release files and provenance

Download the APK, module ZIP, source bundle, metadata, `LICENSE.txt`, third-party notices and license texts, public certificate files, and `SHA256SUMS` from the same stable release. In that directory, check the file hashes:

```bash
sha256sum -c SHA256SUMS
```

Checksums alone do not establish who built a file. Verify each downloaded payload with [GitHub CLI](https://cli.github.com/manual/gh_attestation_verify), substituting its actual filename and release tag:

```bash
gh attestation verify ./BCR-4.2-release.zip \
    --repo KagurazakaIris/BCR \
    --signer-workflow KagurazakaIris/BCR/.github/workflows/release.yml \
    --source-ref refs/tags/v4.2
```

Repeat for the APK, source bundle, metadata, `LICENSE.txt`, third-party notices and license texts, and public certificate files. Require successful verification for the expected repository, workflow, and tag; missing attestations are not a successful verification.

### Verifying apk signature

First, extract the apk from the zip and then run:

```
apksigner verify --print-certs system/priv-app/io.github.kagurazakairis.bcr/app-release.apk
```

Compare the reported APK signer certificate SHA-256 digest with [`signing/release-certificate.sha256`](./signing/release-certificate.sha256). The public X.509 certificate is [`signing/release-certificate.pem`](./signing/release-certificate.pem). Use the certificate files from the signed release tag, not an unrelated build. The separately published APK must match the APK inside the module ZIP.

The maintainer's public GPG key is [`.github/keys/maintainer.asc`](./.github/keys/maintainer.asc), fingerprint `9745A3E3BCBA2A4972ECD3868D44609B4EAABB77`. It signs commits and release tags only; it is **not** the APK signing key or a detached ZIP signature. See [releasing](./docs/RELEASING.md) for the signing model.

## Building from source

BCR can be built using Android Studio or the Gradle command line, with Git history and tags available. Install Java 21, Android SDK 37 (Build Tools 37.0.0), NDK `28.2.13676358`, and CMake `3.31.6`. Install the stable Rust toolchain with both native transcription targets and make its `cargo` executable available on `PATH`:

```bash
rustup toolchain install stable --profile minimal --target aarch64-linux-android,x86_64-linux-android
rustup default stable
```

Obtain the source for v4.2 from its immutable release tag:

```bash
git clone --branch v4.2 https://github.com/KagurazakaIris/BCR.git BCR
cd BCR
```

Alternatively, download and verify `BCR-4.2-source.bundle` from the same release, then clone it locally without accessing GitHub:

```bash
git clone --branch v4.2 ./BCR-4.2-source.bundle BCR
cd BCR
```

The self-contained source bundle includes the complete Git history reachable from the release tag, the tag itself, and the Git metadata needed by the build; it has no prerequisite bundle. An ordinary source ZIP without Git metadata is not a substitute. Building still requires the SDK, JDK, and build dependencies. These steps reproduce source access, not a guarantee of byte-identical signed APKs; private signing keys are not distributed.

To build the APK:

```bash
./gradlew assembleDebug
```

To build the Magisk module zip (which automatically runs the `assembleDebug` task if needed):

```bash
./gradlew zipDebug
```

The output file is written to `app/build/distributions/debug/`. The APK will be signed with the default autogenerated debug key.

To create a release build with a specific signing key, set up the following environment variables:

```bash
export RELEASE_KEYSTORE=/path/to/release-keystore.p12
export RELEASE_KEY_ALIAS=bcr-release

read -r -s RELEASE_KEYSTORE_PASSPHRASE
read -r -s RELEASE_KEY_PASSPHRASE
export RELEASE_KEYSTORE_PASSPHRASE
export RELEASE_KEY_PASSPHRASE
```

and then build the release zip:

```bash
./gradlew zipRelease
```

Use a dedicated PKCS12 APK release key, never the maintainer's GPG private key. For official signed-tag builds, publication, and Actions secrets, see [releasing](./docs/RELEASING.md). Debug-key builds cannot update release-key builds.

## Contributing

Bug fixes and translations are welcome. Discuss new features in this fork's [issue tracker](https://github.com/KagurazakaIris/BCR/issues) first. Read [CONTRIBUTING.md](./CONTRIBUTING.md) for testing, privacy, signing, and this fork's [AI transparency preference](./CONTRIBUTING.md#ai-transparency).

## License

BCR, including this fork's modifications, is licensed under **GPL-3.0-only**. You may redistribute and modify it under those terms; this fork adds no further restrictions. See [`LICENSE`](./LICENSE) for the full text, also supplied as `LICENSE.txt` with releases.

Retain the original copyright and license notices. Third-party dependencies and assets retain their respective licenses and notices; GPL licensing does not itself grant trademark rights. Contribution preferences describe submissions to this repository, not additional conditions on your GPL rights.
