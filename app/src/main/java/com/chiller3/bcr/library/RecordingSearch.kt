/*
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.library

import com.google.i18n.phonenumbers.PhoneNumberUtil
import java.text.Normalizer
import java.util.Locale

internal data class RecordingSearchFields(
    val name: String,
    val relativePath: String = name,
    val contactName: String? = null,
    val phoneNumber: String? = null,
    val format: String? = null,
    val direction: String? = null,
)

internal fun LibraryRecording.toSearchFields(): RecordingSearchFields = RecordingSearchFields(
    name = name,
    relativePath = relativePath,
    contactName = callInfo?.name,
    phoneNumber = callInfo?.phoneNumber,
    format = callInfo?.format,
    direction = callInfo?.direction,
)

internal fun filterRecordingsBySearch(
    recordings: List<LibraryRecording>,
    query: String,
): List<LibraryRecording> = filterByRecordingSearch(recordings, query) { it.toSearchFields() }

internal fun <T> filterByRecordingSearch(
    items: List<T>,
    query: String,
    toFields: (T) -> RecordingSearchFields,
): List<T> {
    val parsed = parseQuery(query)
    if (parsed.tokens.isEmpty()) return items
    return items.filter { matchesQuery(parsed, prepareFields(toFields(it))) }
}

internal fun matchesRecordingSearch(fields: RecordingSearchFields, query: String): Boolean {
    val parsed = parseQuery(query)
    if (parsed.tokens.isEmpty()) return true
    return matchesQuery(parsed, prepareFields(fields))
}

private const val MIN_PHONE_MATCH_DIGITS = 7

private data class SearchToken(
    val text: String,
    val phoneDigits: String?,
)

private data class ParsedQuery(
    val tokens: List<SearchToken>,
    val combinedPhoneDigits: String?,
)

private data class PhoneDigits(
    val digits: String,
    val isComplete: Boolean,
    val allowReverseMatch: Boolean = false,
)

private class PreparedFields(
    val haystacks: List<String>,
    val phoneDigits: List<PhoneDigits>,
)

private val phoneNumberUtil: PhoneNumberUtil by lazy { PhoneNumberUtil.getInstance() }

private val validCountryCodes: Set<Int> by lazy {
    phoneNumberUtil.supportedRegions.mapNotNullTo(HashSet()) { region ->
        val code = phoneNumberUtil.getCountryCodeForRegion(region)
        code.takeIf { it > 0 }
    }
}

private fun parseQuery(query: String): ParsedQuery {
    val tokens = ArrayList<SearchToken>()
    var tokenStart = -1
    var index = 0
    while (index < query.length) {
        val codePoint = query.codePointAt(index)
        val isWhitespace = Character.isWhitespace(codePoint) ||
            Character.isSpaceChar(codePoint)
        if (isWhitespace) {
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

    val allPhoneLike = tokens.isNotEmpty() && tokens.all { it.phoneDigits != null }
    val combinedPhoneDigits = if (allPhoneLike) {
        tokens.joinToString(separator = "") { it.phoneDigits.orEmpty() }
            .takeIf { it.isNotEmpty() }
    } else {
        null
    }
    return ParsedQuery(tokens, combinedPhoneDigits)
}

private fun addQueryToken(raw: String, output: MutableList<SearchToken>) {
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
    output.add(SearchToken(normalized, phoneDigits))
}

private fun prepareFields(fields: RecordingSearchFields): PreparedFields {
    val haystacks = ArrayList<String>()
    val phoneDigits = LinkedHashSet<PhoneDigits>()

    fun addField(value: String?, entireValueIsPhone: Boolean) {
        if (value.isNullOrBlank()) return
        val normalized = normalizeSearchText(value)
        if (normalized.isEmpty()) return
        haystacks.add(normalized)
        if (entireValueIsPhone) {
            val digits = digitsOnly(normalized)
            if (digits.isNotEmpty()) {
                if (value.trimStart().startsWith("+")) {
                    phoneDigits.add(
                        PhoneDigits(digits, isComplete = true, allowReverseMatch = false)
                    )
                    addNationalPhoneVariant(value.trim(), phoneDigits)
                } else {
                    phoneDigits.add(
                        PhoneDigits(digits, isComplete = true, allowReverseMatch = true)
                    )
                }
            }
            return
        }
        for (digits in extractPhoneDigitRuns(normalized)) {
            phoneDigits.add(PhoneDigits(digits, isComplete = false))
        }
    }

    addField(fields.name, false)
    addField(fields.relativePath, false)
    addField(fields.contactName, false)
    addField(fields.phoneNumber, true)
    addField(fields.format, false)
    addField(fields.direction, false)

    return PreparedFields(haystacks, phoneDigits.toList())
}

private fun addNationalPhoneVariant(raw: String, output: MutableSet<PhoneDigits>) {
    val nationalDigits = try {
        val parsed = phoneNumberUtil.parse(raw, "ZZ")
        val national = phoneNumberUtil.format(
            parsed,
            PhoneNumberUtil.PhoneNumberFormat.NATIONAL,
        )
        digitsOnly(normalizeSearchText(national))
    } catch (_: Exception) {
        return
    }
    if (nationalDigits.isNotEmpty()) {
        output.add(PhoneDigits(nationalDigits, isComplete = true, allowReverseMatch = false))
    }
}

private fun matchesQuery(parsed: ParsedQuery, fields: PreparedFields): Boolean {
    if (parsed.tokens.isEmpty()) return true

    val combined = parsed.combinedPhoneDigits
    if (combined != null) {
        return fields.phoneDigits.any { phoneDigitsMatch(combined, it) }
    }
    return parsed.tokens.all { tokenMatches(it, fields) }
}

private fun tokenMatches(token: SearchToken, fields: PreparedFields): Boolean {
    if (fields.haystacks.any { it.contains(token.text) }) return true
    val queryDigits = token.phoneDigits ?: return false
    return fields.phoneDigits.any { phoneDigitsMatch(queryDigits, it) }
}

private fun phoneDigitsMatch(queryDigits: String, candidate: PhoneDigits): Boolean {
    if (queryDigits.isEmpty() || candidate.digits.isEmpty()) return false
    if (candidate.digits.contains(queryDigits)) return true
    if (!candidate.isComplete || !candidate.allowReverseMatch) return false
    if (candidate.digits.length >= MIN_PHONE_MATCH_DIGITS &&
        queryDigits.endsWith(candidate.digits)
    ) {
        val countryCode = queryDigits.substring(0, queryDigits.length - candidate.digits.length)
        if (isValidCountryCode(countryCode)) return true
    }
    if (candidate.digits.startsWith('0') &&
        candidate.digits.length > MIN_PHONE_MATCH_DIGITS
    ) {
        val nationalDigits = candidate.digits.substring(1)
        if (queryDigits.endsWith(nationalDigits)) {
            val countryCode = queryDigits.substring(
                0,
                queryDigits.length - nationalDigits.length,
            )
            if (isValidCountryCode(countryCode)) return true
        }
    }
    return false
}

private fun isValidCountryCode(digits: String): Boolean {
    if (digits.isEmpty() || digits.length > 3) return false
    val code = digits.toIntOrNull() ?: return false
    return code in validCountryCodes
}

private fun normalizeSearchText(input: String): String {
    if (input.isEmpty()) return ""
    val decomposed = Normalizer.normalize(input, Normalizer.Form.NFKD)
    val filtered = StringBuilder(decomposed.length)
    var baseIsLatin = false
    var index = 0
    while (index < decomposed.length) {
        val codePoint = decomposed.codePointAt(index)
        index += Character.charCount(codePoint)
        val type = Character.getType(codePoint)
        if (isCombiningMark(type)) {
            if (!baseIsLatin) {
                filtered.appendCodePoint(codePoint)
            }
            continue
        }
        val digit = Character.digit(codePoint, 10)
        if (digit in 0..9) {
            filtered.append(('0'.code + digit).toChar())
            baseIsLatin = false
        } else {
            filtered.appendCodePoint(codePoint)
            baseIsLatin = Character.isLetter(codePoint) &&
                Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.LATIN
        }
    }
    val recomposed = Normalizer.normalize(filtered.toString(), Normalizer.Form.NFC)
    return recomposed.uppercase(Locale.ROOT).lowercase(Locale.ROOT)
}

private fun isCombiningMark(type: Int): Boolean =
    type == Character.NON_SPACING_MARK.toInt() ||
        type == Character.COMBINING_SPACING_MARK.toInt() ||
        type == Character.ENCLOSING_MARK.toInt()

private fun digitsOnly(text: String): String {
    val result = StringBuilder(text.length)
    var index = 0
    while (index < text.length) {
        val codePoint = text.codePointAt(index)
        index += Character.charCount(codePoint)
        val digit = Character.digit(codePoint, 10)
        if (digit in 0..9) {
            result.append(('0'.code + digit).toChar())
        }
    }
    return result.toString()
}

private fun extractPhoneDigitRuns(text: String): List<String> {
    val runs = ArrayList<String>()
    val current = StringBuilder()
    var hasDigit = false

    fun flush() {
        if (hasDigit && current.isNotEmpty()) {
            runs.add(current.toString())
        }
        current.setLength(0)
        hasDigit = false
    }

    var index = 0
    while (index < text.length) {
        val codePoint = text.codePointAt(index)
        index += Character.charCount(codePoint)
        val digit = Character.digit(codePoint, 10)
        if (digit in 0..9) {
            current.append(('0'.code + digit).toChar())
            hasDigit = true
        } else if (!isPhoneSeparator(codePoint) && !isPhoneWhitespace(codePoint)) {
            flush()
        }
    }
    flush()
    return runs
}

private fun isPhoneWhitespace(codePoint: Int): Boolean =
    Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint)

private fun isPhoneSeparator(codePoint: Int): Boolean = when (codePoint) {
    '+'.code, '-'.code, '.'.code, '('.code, ')'.code, '*'.code, '#'.code,
    '\u2010'.code, '\u2011'.code, '\u2012'.code, '\u2013'.code,
    '\u2014'.code, '\u2212'.code,
    -> true
    else -> false
}
