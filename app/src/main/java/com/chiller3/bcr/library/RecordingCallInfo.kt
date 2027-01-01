/*
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.library

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.Locale

/**
 * Call details parsed best-effort from a BCR recording's companion metadata JSON file.
 *
 * All fields are optional so metadata written by older versions, partially written files, or
 * unrelated JSON files degrade gracefully.
 */
internal data class RecordingCallInfo(
    val timestamp: Long? = null,
    val direction: String? = null,
    val name: String? = null,
    val phoneNumber: String? = null,
    val durationSeconds: Double? = null,
    val format: String? = null,
    val simSlot: Int? = null,
    val searchPhoneNumbers: List<String> = emptyList(),
)

private const val MAX_JSON_DEPTH = 64
private const val MAX_FIELD_CHARS = 1024

private val metadataJson = Json {
    isLenient = true
}

internal fun parseRecordingCallInfo(raw: String): RecordingCallInfo? {
    val text = raw.removePrefix("\uFEFF").trim()
    if (text.isEmpty() || !hasBoundedJsonNesting(text)) return null

    val root = try {
        metadataJson.parseToJsonElement(text)
    } catch (_: Exception) {
        return null
    } as? JsonObject ?: return null

    val callObjects = (root["calls"] as? JsonArray)
        .orEmpty()
        .mapNotNull { it as? JsonObject }

    val timestamp = root.longValue("timestamp_unix_ms")?.takeIf { it >= 0L }
        ?: root.stringValue("timestamp")?.let(::parseIsoTimestampMillis)

    val direction = root.stringValue("direction")
        ?.lowercase(Locale.ROOT)
        ?.let { value ->
            when (value) {
                "in", "incoming" -> "in"
                "out", "outgoing" -> "out"
                "conference" -> "conference"
                else -> null
            }
        }

    val name = root.stringValue("call_log_name")
        ?: callObjects.firstNotNullOfOrNull { it.stringValue("contact_name") }
        ?: callObjects.firstNotNullOfOrNull { it.stringValue("caller_name") }

    val phoneNumber = callObjects.firstNotNullOfOrNull { it.stringValue("phone_number_formatted") }
        ?: callObjects.firstNotNullOfOrNull { it.stringValue("phone_number") }
        ?: callObjects.firstNotNullOfOrNull { it.stringValue("phone_number_e164") }
    val searchPhoneNumbers = callObjects.flatMap { call ->
        listOfNotNull(
            call.stringValue("phone_number_formatted"),
            call.stringValue("phone_number"),
            call.stringValue("phone_number_e164"),
        )
    }.distinct()

    val output = root["output"] as? JsonObject
    val recording = output?.get("recording") as? JsonObject
    val durations = listOf(
        recording?.get("duration_secs_encoded"),
        recording?.get("duration_secs_total"),
        recording?.get("duration_secs_wall"),
    ).map { it.doubleValue()?.takeIf { value -> value.isFinite() && value >= 0.0 } }
    val durationSeconds = durations.firstOrNull { it != null && it > 0.0 }
        ?: durations.firstOrNull { it != null }

    val format = (output?.get("format") as? JsonObject)?.stringValue("type")
    val simSlot = root.intValue("sim_slot")?.takeIf { it >= 0 }

    return RecordingCallInfo(
        timestamp = timestamp,
        direction = direction,
        name = name,
        phoneNumber = phoneNumber,
        durationSeconds = durationSeconds,
        format = format,
        simSlot = simSlot,
        searchPhoneNumbers = searchPhoneNumbers,
    )
}

private fun hasBoundedJsonNesting(text: String): Boolean {
    var depth = 0
    var inString = false
    var escaped = false

    for (ch in text) {
        if (inString) {
            when {
                escaped -> escaped = false
                ch == '\\' -> escaped = true
                ch == '"' -> inString = false
            }
            continue
        }

        when (ch) {
            '"' -> inString = true
            '{', '[' -> {
                depth++
                if (depth > MAX_JSON_DEPTH) return false
            }
            '}', ']' -> if (depth > 0) depth--
        }
    }

    return true
}

private fun parseIsoTimestampMillis(value: String): Long? {
    val parsers = listOf(
        { OffsetDateTime.parse(value).toInstant().toEpochMilli() },
        { ZonedDateTime.parse(value).toInstant().toEpochMilli() },
        { Instant.parse(value).toEpochMilli() },
        { LocalDateTime.parse(value).toInstant(ZoneOffset.UTC).toEpochMilli() },
    )
    for (parser in parsers) {
        try {
            return parser()
        } catch (_: Exception) {
        }
    }
    return null
}

private fun JsonObject.stringValue(key: String): String? =
    this[key].stringValue()

private fun JsonElement?.stringValue(): String? {
    if (this == null || this is JsonNull) return null
    val primitive = this as? JsonPrimitive ?: return null
    if (!primitive.isString) return null
    return primitive.content.cleanField()
}

private fun JsonObject.longValue(key: String): Long? =
    this[key].longValue()

private fun JsonElement?.longValue(): Long? {
    if (this == null || this is JsonNull) return null
    val primitive = this as? JsonPrimitive ?: return null
    val content = primitive.content.trim()
    if (content.isEmpty()) return null
    return content.toLongOrNull()
        ?: content.toDoubleOrNull()
            ?.takeIf { value ->
                value.isFinite() &&
                    value >= Long.MIN_VALUE.toDouble() &&
                    value <= Long.MAX_VALUE.toDouble()
            }
            ?.toLong()
}

private fun JsonObject.intValue(key: String): Int? =
    this[key].longValue()?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()

private fun JsonElement?.doubleValue(): Double? {
    if (this == null || this is JsonNull) return null
    val primitive = this as? JsonPrimitive ?: return null
    if (!primitive.isString && (primitive.content == "true" || primitive.content == "false")) {
        return null
    }
    return primitive.content.trim().toDoubleOrNull()
}

private fun String.cleanField(): String? {
    val trimmed = trim()
    if (trimmed.isEmpty()) return null
    return if (trimmed.length > MAX_FIELD_CHARS) {
        trimmed.substring(0, MAX_FIELD_CHARS)
    } else {
        trimmed
    }
}
