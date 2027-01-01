/*
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.library

import android.content.Context
import com.chiller3.bcr.output.PhoneNumber
import com.google.i18n.phonenumbers.PhoneNumberUtil
import java.util.Locale

/**
 * Human-readable call information shown by the recordings library.
 *
 * All fields are optional so legacy metadata files and partially populated metadata still render
 * whatever useful information is available.
 */
internal data class RecordingDisplayInfo(
    val timestampMs: Long? = null,
    val direction: String? = null,
    val name: String? = null,
    val phoneNumber: String? = null,
    val durationSeconds: Double? = null,
) {
    val hasUsefulInfo: Boolean
        get() = timestampMs != null ||
            direction != null ||
            name != null ||
            phoneNumber != null ||
            durationSeconds != null
}

internal fun RecordingCallInfo.toDisplayInfo(): RecordingDisplayInfo? {
    val info = RecordingDisplayInfo(
        timestampMs = timestamp?.takeIf { it > 0L },
        direction = normalizeDirection(direction),
        name = name?.trim()?.takeIf { it.isNotEmpty() },
        phoneNumber = phoneNumber?.trim()?.takeIf { it.isNotEmpty() },
        durationSeconds = durationSeconds?.takeIf { it.isFinite() && it >= 0.0 },
    )
    return info.takeIf { it.hasUsefulInfo }
}

internal fun normalizeDirection(raw: String?): String? = when (raw?.trim()?.lowercase(Locale.ROOT)) {
    "in", "incoming" -> "in"
    "out", "outgoing" -> "out"
    "conference" -> "conference"
    else -> null
}

internal fun formatPhoneNumber(context: Context, raw: String?): String? {
    val number = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return runCatching {
        PhoneNumber(number).format(context, PhoneNumberUtil.PhoneNumberFormat.NATIONAL)
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: number
}
