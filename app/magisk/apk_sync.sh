# SPDX-FileCopyrightText: 2026 BCR contributors
# SPDX-License-Identifier: GPL-3.0-only

# Only inspect the active package, never a disabled system-package snapshot.
# dumpsys is deliberately treated as untrusted input: unknown output fails closed.
apk_sync_package_ready() {
    local state
    state=$(timeout 30 dumpsys package "${app_id}") || return 1
    state=$(echo "${state}" | awk '
        /^Packages:$/ { active = 1; next }
        /^[^ ]/ { active = 0 }
        active { print }
    ')
    echo "${state}" | grep -Eq '^[[:space:]]*flags=\[.* SYSTEM[[:space:]]' &&
        echo "${state}" | grep -Eq '^[[:space:]]*privateFlags=\[.* PRIVILEGED[[:space:]]' &&
        echo "${state}" | grep -Eq '^[[:space:]]*android\.permission\.CAPTURE_AUDIO_OUTPUT: granted=true$' &&
        echo "${state}" | grep -Eq '^[[:space:]]*android\.permission\.CONTROL_INCALL_EXPERIENCE: granted=true$' &&
        echo "${state}" | grep -Eq '^[[:space:]]*User 0: .* installed=true .*hidden=false .*suspended=false '
}

apk_sync_installed_path() {
    local path
    path=$(timeout 30 pm path --user 0 "${app_id}") || return 1
    case "${path}" in
        *'
'*) return 1 ;;
        package:/*) echo "${path#package:}" ;;
        *) return 1 ;;
    esac
}

# This must run outside the app: hiding the module APK can prevent Android from
# loading even Application.onCreate(). Keep the privileged system installation,
# but use an ordinary, PackageManager-verified update as the executable APK.
sync_apk() {
    local attempts=0 installed_apk result call_state

    # service.sh runs asynchronously during boot. Do not call PackageManager from
    # post-fs-data, or wait forever on a device that cannot finish booting.
    while [ "$(getprop sys.boot_completed)" != 1 ]; do
        attempts=$((attempts + 1))
        if [ "${attempts}" -ge 150 ]; then
            echo "APK sync skipped: boot did not complete within 300 seconds"
            return 1
        fi
        sleep 2
    done

    if [ ! -r "${cli_apk}" ] || [ ! -s "${cli_apk}" ]; then
        echo "APK sync skipped: expected one readable, nonempty module APK"
        return 1
    fi

    # Never turn a broken/missing system mount into a seemingly working user
    # app without the privileged permissions needed to record calls. Also do
    # not reinstall BCR for an owner who explicitly uninstalled it.
    if ! apk_sync_package_ready; then
        echo "APK sync skipped: owner package is unavailable or lacks system privileges"
        echo "Check the metamodule and system mount; APK installation alone cannot fix this"
        return 1
    fi

    installed_apk=$(apk_sync_installed_path) || {
        echo "APK sync skipped: cannot resolve one installed APK"
        return 1
    }
    case "${installed_apk}" in
        /data/app/*)
            if cmp -s "${cli_apk}" "${installed_apk}"; then
                echo "APK sync: installed data APK already matches the module"
                return 0
            fi
            ;;
    esac

    # Updating an APK can kill its process. Skip detected cellular calls. This
    # is best-effort: a call could still arrive after the state query.
    call_state=$(timeout 30 dumpsys telephony.registry) || {
        echo "APK sync skipped: cellular call state query failed or timed out"
        return 1
    }
    if ! echo "${call_state}" | grep -Eq 'mCallState=[0-9]+' ||
            echo "${call_state}" | grep -Eq 'mCallState=[1-9][0-9]*'; then
        echo "APK sync skipped: cellular calls are active or their state is unavailable"
        return 1
    fi

    # No -d, uninstall, permission grants or root-profile edits. PackageManager
    # enforces signatures and version ordering and preserves existing app data.
    # Limit installation to the owner instead of enabling BCR for every user.
    echo "APK sync: installing the module APK as a system-app update"
    result=$(timeout 120 pm install -r --user 0 "${cli_apk}" 2>&1)
    if [ "$?" -ne 0 ] || ! echo "${result}" | grep -Fxq Success; then
        echo "APK sync command failed or timed out; no uninstall or data-clear fallback was attempted"
        echo "An install timeout has an uncertain outcome; check the active APK before retrying"
        echo "${result}"
        return 1
    fi
    installed_apk=$(apk_sync_installed_path) || {
        echo "APK sync failed: cannot resolve one installed APK after installation"
        return 1
    }
    case "${installed_apk}" in
        /data/app/*)
            if cmp -s "${cli_apk}" "${installed_apk}" && apk_sync_package_ready; then
                echo "APK sync: verified data APK and privileged permissions"
                return 0
            fi
            ;;
    esac
    echo "APK sync failed: updated APK or privileged permissions could not be verified"
    return 1
}
