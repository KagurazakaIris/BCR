/*
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.library

import java.text.Normalizer
import java.util.Locale

internal data class RecordingSearchToken(
    val text: String,
    val phoneDigits: String?,
)

internal data class RecordingSearchQuery(
    val tokens: List<RecordingSearchToken>,
) {
    val isEmpty: Boolean
        get() = tokens.isEmpty()

    fun unmatchedTokens(phoneNumbers: List<String>): List<RecordingSearchToken> {
        if (tokens.isEmpty()) return emptyList()
        val phoneDigits = phoneNumbers.mapNotNull(::phoneDigitsOnly)
        return tokens.filterNot { token -> phoneDigits.any { tokenMatchesPhone(token, it) } }
    }

    fun matches(phoneNumber: String?, transcriptText: String?): Boolean {
        if (tokens.isEmpty()) return true
        val remaining = unmatchedTokens(listOfNotNull(phoneNumber))
        if (remaining.isEmpty()) return true
        val transcript = normalizeSearchText(transcriptText.orEmpty())
        return remaining.all { transcript.contains(it.text) }
    }
}

internal class TranscriptSearchMatcher(tokens: List<String>) {
    private val remaining = tokens.distinct().toMutableList()
    private val rawTailLimit = maxOf(
        MIN_RAW_TAIL_CHARS,
        (remaining.maxOfOrNull { it.length } ?: 0) * 8 + 512,
    )
    private val rawTail = StringBuilder()

    val isComplete: Boolean
        get() = remaining.isEmpty()

    fun feed(chunk: String): Boolean {
        if (remaining.isEmpty()) return true
        if (chunk.isEmpty()) return false

        val combined = if (rawTail.isEmpty()) chunk else rawTail.toString() + chunk
        val normalized = normalizeSearchText(combined)
        val stableLength = (normalized.length - NORMALIZED_TAIL_GUARD).coerceAtLeast(0)
        if (stableLength > 0) {
            val stable = normalized.substring(0, stableLength)
            remaining.removeAll { stable.contains(it) }
            if (remaining.isEmpty()) {
                rawTail.setLength(0)
                return true
            }
        }

        val keepFrom = (combined.length - rawTailLimit).coerceAtLeast(0)
        rawTail.setLength(0)
        rawTail.append(combined, keepFrom, combined.length)
        return false
    }

    fun feed(buffer: CharArray, offset: Int, length: Int): Boolean {
        if (length <= 0) return remaining.isEmpty()
        return feed(String(buffer, offset, length))
    }

    fun finish(): Boolean {
        if (remaining.isEmpty()) return true
        val normalizedTail = normalizeSearchText(rawTail.toString())
        remaining.removeAll { normalizedTail.contains(it) }
        return remaining.isEmpty()
    }

    companion object {
        private const val MIN_RAW_TAIL_CHARS = 1024
        private const val NORMALIZED_TAIL_GUARD = 256
    }
}

internal fun parseRecordingSearchQuery(query: String): RecordingSearchQuery {
    val tokens = ArrayList<RecordingSearchToken>()
    var tokenStart = -1
    var index = 0
    while (index < query.length) {
        val codePoint = query.codePointAt(index)
        if (isWhitespace(codePoint)) {
            if (tokenStart >= 0) {
                addQueryToken(query.substring(tokenStart, index), tokens)
                tokenStart = -1
            }
        } else if (tokenStart < 0) {
            tokenStart = index
        }
        index += Character.charCount(codePoint)
    }
    if (tokenStart >= 0) {
        addQueryToken(query.substring(tokenStart), tokens)
    }
    return RecordingSearchQuery(tokens)
}

internal fun matchesRecordingSearch(
    phoneNumber: String?,
    transcriptText: String?,
    query: String,
): Boolean = parseRecordingSearchQuery(query).matches(phoneNumber, transcriptText)

private fun addQueryToken(raw: String, output: MutableList<RecordingSearchToken>) {
    val normalized = normalizeSearchText(raw)
    if (normalized.isEmpty()) return

    var hasLetterOrDigit = false
    var allPhoneCharacters = true
    val digits = StringBuilder()
    var index = 0
    while (index < normalized.length) {
        val codePoint = normalized.codePointAt(index)
        index += Character.charCount(codePoint)
        val digit = Character.digit(codePoint, 10)
        if (digit in 0..9) {
            hasLetterOrDigit = true
            digits.append(('0'.code + digit).toChar())
        } else if (Character.isLetter(codePoint) || Character.isDigit(codePoint)) {
            hasLetterOrDigit = true
            allPhoneCharacters = false
        } else if (!isPhoneSeparator(codePoint)) {
            allPhoneCharacters = false
        }
    }
    if (!hasLetterOrDigit) return

    val phoneDigits = if (allPhoneCharacters && digits.isNotEmpty()) {
        digits.toString()
    } else {
        null
    }
    output.add(RecordingSearchToken(normalized, phoneDigits))
}

private fun tokenMatchesPhone(token: RecordingSearchToken, phoneDigits: String): Boolean {
    val queryDigits = token.phoneDigits ?: return false
    return queryDigits.isNotEmpty() && phoneDigits.contains(queryDigits)
}

private fun phoneDigitsOnly(phoneNumber: String?): String? {
    if (phoneNumber.isNullOrBlank()) return null
    val normalized = normalizeSearchText(phoneNumber)
    val result = StringBuilder(normalized.length)
    var index = 0
    while (index < normalized.length) {
        val codePoint = normalized.codePointAt(index)
        index += Character.charCount(codePoint)
        val digit = Character.digit(codePoint, 10)
        if (digit in 0..9) {
            result.append(('0'.code + digit).toChar())
        }
    }
    return result.toString().takeIf { it.isNotEmpty() }
}

private fun normalizeSearchText(input: String): String {
    if (input.isEmpty()) return ""
    val lower = Normalizer.normalize(input, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
    if (lower.indexOf('\u03C2') < 0 && lower.indexOf('\u00DF') < 0) {
        return lower
    }
    val folded = StringBuilder(lower.length + 4)
    var index = 0
    while (index < lower.length) {
        val codePoint = lower.codePointAt(index)
        index += Character.charCount(codePoint)
        when (codePoint) {
            '\u03C2'.code -> folded.append('\u03C3')
            '\u00DF'.code -> folded.append("ss")
            else -> folded.appendCodePoint(codePoint)
        }
    }
    return folded.toString()
}

private fun isWhitespace(codePoint: Int): Boolean =
    Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint)

private fun isPhoneSeparator(codePoint: Int): Boolean = when (codePoint) {
    '+'.code, '-'.code, '.'.code, '('.code, ')'.code,
    '\u2010'.code, '\u2011'.code, '\u2012'.code, '\u2013'.code,
    '\u2014'.code, '\u2212'.code,
    -> true
    else -> false
}
