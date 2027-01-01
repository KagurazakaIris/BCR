/*
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingSearchTest {
    @Test
    fun blankQueryMatchesEverything() {
        assertTrue(matchesRecordingSearch(null, null, ""))
        assertTrue(matchesRecordingSearch("555-1234", "hello", "   \t\n"))
        assertTrue(parseRecordingSearchQuery("   ").isEmpty)
    }

    @Test
    fun matchesTranscriptContent() {
        val transcript = "Project Alpha meeting notes about the budget"
        assertTrue(matchesRecordingSearch(null, transcript, "project"))
        assertTrue(matchesRecordingSearch(null, transcript, "ALPHA"))
        assertTrue(matchesRecordingSearch(null, transcript, "meeting"))
        assertTrue(matchesRecordingSearch(null, transcript, "alpha budget"))
        assertFalse(matchesRecordingSearch(null, transcript, "alpha gamma"))
        assertFalse(matchesRecordingSearch(null, transcript, "transcript"))
    }

    @Test
    fun matchesPhoneFragmentsIncludingUntranscribedRecordings() {
        val phone = "(555) 123-4567"
        assertTrue(matchesRecordingSearch(phone, null, "555"))
        assertTrue(matchesRecordingSearch(phone, null, "1234"))
        assertTrue(matchesRecordingSearch(phone, null, "555-123-4567"))
        assertTrue(matchesRecordingSearch(phone, null, "555 123 4567"))
        assertTrue(matchesRecordingSearch(phone, null, "5551234567"))
        assertFalse(matchesRecordingSearch(phone, null, "9999"))
        assertFalse(matchesRecordingSearch(null, null, "1234"))
    }

    @Test
    fun matchesInternationalNumberWithoutChangingDisplayNumber() {
        val info = requireNotNull(parseRecordingCallInfo(
            """{"calls":[{"phone_number_formatted":"(555) 123-4567",
                "phone_number_e164":"+15551234567"},
                {"phone_number":"+442079460123"}]}""",
        ))
        assertEquals("(555) 123-4567", info.phoneNumber)
        assertTrue(parseRecordingSearchQuery("+15551234567")
            .unmatchedTokens(info.searchPhoneNumbers).isEmpty())
        assertTrue(parseRecordingSearchQuery("+442079460123")
            .unmatchedTokens(info.searchPhoneNumbers).isEmpty())
        assertFalse(parseRecordingSearchQuery("+445551234567")
            .unmatchedTokens(info.searchPhoneNumbers).isEmpty())
    }

    @Test
    fun multiKeywordAndCanSpanPhoneAndTranscript() {
        val phone = "555-1234"
        val transcript = "Project Alpha meeting notes"
        assertTrue(matchesRecordingSearch(phone, transcript, "555 alpha"))
        assertTrue(matchesRecordingSearch(phone, transcript, "1234 meeting"))
        assertTrue(matchesRecordingSearch(phone, transcript, "project notes"))
        assertFalse(matchesRecordingSearch(phone, transcript, "555 beta"))
        assertFalse(matchesRecordingSearch(phone, null, "555 alpha"))

        val remaining = parseRecordingSearchQuery("555 alpha").unmatchedTokens(listOf(phone))
        assertEquals(listOf("alpha"), remaining.map { it.text })
    }

    @Test
    fun ignoresFileNameAndContactLikeText() {
        assertFalse(matchesRecordingSearch("555-1234", "Project Alpha", "call_alice.m4a"))
        assertFalse(matchesRecordingSearch("555-1234", "Project Alpha", "alice"))
        assertFalse(matchesRecordingSearch("555-1234", "Project Alpha", "opus"))
        assertFalse(matchesRecordingSearch("555-1234", "Project Alpha", "incoming"))
    }

    @Test
    fun handlesUnicodeCaseAndNormalization() {
        val transcript = "Café がっこう Йод ＡＬＩＣＥ"
        assertTrue(matchesRecordingSearch(null, transcript, "CAFÉ"))
        assertTrue(matchesRecordingSearch(null, transcript, "café"))
        assertTrue(matchesRecordingSearch(null, transcript, "alice"))
        assertTrue(matchesRecordingSearch(null, transcript, "が"))
        assertTrue(matchesRecordingSearch(null, transcript, "がっこう"))
        assertFalse(matchesRecordingSearch(null, transcript, "か"))
        assertTrue(matchesRecordingSearch(null, transcript, "йод"))
        assertTrue(matchesRecordingSearch(null, transcript, "ЙОД"))
        assertFalse(matchesRecordingSearch(null, transcript, "иод"))
    }

    @Test
    fun handlesFinalSigmaAndSharpSCaseFolding() {
        assertTrue(matchesRecordingSearch(null, "ΟΣ", "οσ"))
        assertTrue(matchesRecordingSearch(null, "οσ", "ΟΣ"))
        assertTrue(matchesRecordingSearch(null, "ς", "σ"))
        assertTrue(matchesRecordingSearch(null, "ΣΟΦΙΑ", "σοφια"))
        assertTrue(matchesRecordingSearch(null, "Straße", "STRASSE"))
        assertTrue(matchesRecordingSearch(null, "GROẞE", "grosse"))
    }

    @Test
    fun streamMatcherFindsKeywordsAcrossBufferBoundaries() {
        val tokens = parseRecordingSearchQuery("keyword alpha").tokens.map { it.text }
        val matcher = TranscriptSearchMatcher(tokens)
        assertFalse(matcher.feed("prefix key"))
        assertFalse(matcher.feed("word and al"))
        assertFalse(matcher.feed("pha suffix"))
        assertFalse(matcher.isComplete)
        assertTrue(matcher.finish())
        assertTrue(matcher.isComplete)
    }

    @Test
    fun streamMatcherHandlesChunkArraysAndLongTail() {
        val prefix = "x".repeat(4096 * 5 - 2)
        val text = prefix + "needle" + "y".repeat(10000)
        val matcher = TranscriptSearchMatcher(
            parseRecordingSearchQuery("needle").tokens.map { it.text }
        )
        val buffer = CharArray(4096)
        var offset = 0
        var matched = false
        while (offset < text.length) {
            val count = minOf(buffer.size, text.length - offset)
            for (i in 0 until count) {
                buffer[i] = text[offset + i]
            }
            if (matcher.feed(buffer, 0, count)) {
                matched = true
                break
            }
            offset += count
        }
        if (!matched) matched = matcher.finish()
        assertTrue(matched)
    }

    @Test
    fun streamMatcherDoesNotMatchMutableNormalizationTail() {
        val kana = TranscriptSearchMatcher(listOf("か"))
        assertFalse(kana.feed("か"))
        assertFalse(kana.feed("\u3099"))
        assertFalse(kana.finish())

        val voiced = TranscriptSearchMatcher(listOf("が"))
        assertFalse(voiced.feed("か"))
        assertFalse(voiced.feed("\u3099"))
        assertTrue(voiced.finish())

        val accented = TranscriptSearchMatcher(listOf("cafe"))
        assertFalse(accented.feed("caf"))
        assertFalse(accented.feed("e\u0301"))
        assertFalse(accented.finish())
    }

    @Test
    fun streamMatcherMatchesWholeTextForAnyChunking() {
        val cases = listOf(
            "か\u3099" to "か",
            "か\u3099" to "が",
            "café" to "cafe",
            "cafe\u0301" to "café",
            "ΟΣ" to "οσ",
            "Straße" to "STRASSE",
            "Alpha beta gamma" to "beta alpha",
            "Alpha beta gamma" to "beta delta",
        )
        val chunkSizes = listOf(1, 2, 3, 4, 5, 7, 16, 64, 1024)
        for ((text, query) in cases) {
            val expected = matchesRecordingSearch(null, text, query)
            for (size in chunkSizes) {
                assertEquals(
                    "query=$query size=$size",
                    expected,
                    streamSearchChunked(text, query, size),
                )
            }
        }
    }

    @Test
    fun streamMatcherFindsTokenBeforeTrailingGuardAfterLongText() {
        val text = "x".repeat(1200) + "prefix caf" + "e" + "y".repeat(1200)
        val expected = matchesRecordingSearch(null, text, "cafe")
        assertTrue(expected)
        val matcher = TranscriptSearchMatcher(listOf("cafe"))
        var matched = false
        var offset = 0
        while (offset < text.length) {
            val end = minOf(offset + 128, text.length)
            if (matcher.feed(text.substring(offset, end))) {
                matched = true
                break
            }
            offset = end
        }
        if (!matched) matched = matcher.finish()
        assertTrue(matched)
    }

    private fun streamSearchChunked(text: String, query: String, chunkSize: Int): Boolean {
        val matcher = TranscriptSearchMatcher(
            parseRecordingSearchQuery(query).tokens.map { it.text }
        )
        var offset = 0
        while (offset < text.length) {
            val end = minOf(offset + chunkSize, text.length)
            if (matcher.feed(text.substring(offset, end))) return true
            offset = end
        }
        return matcher.finish()
    }
}
