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
    fun multiKeywordAndCanSpanPhoneAndTranscript() {
        val phone = "555-1234"
        val transcript = "Project Alpha meeting notes"
        assertTrue(matchesRecordingSearch(phone, transcript, "555 alpha"))
        assertTrue(matchesRecordingSearch(phone, transcript, "1234 meeting"))
        assertTrue(matchesRecordingSearch(phone, transcript, "project notes"))
        assertFalse(matchesRecordingSearch(phone, transcript, "555 beta"))
        assertFalse(matchesRecordingSearch(phone, null, "555 alpha"))

        val remaining = parseRecordingSearchQuery("555 alpha").unmatchedTokens(phone)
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
    fun streamMatcherFindsKeywordsAcrossBufferBoundaries() {
        val tokens = parseRecordingSearchQuery("keyword alpha").tokens.map { it.text }
        val matcher = TranscriptSearchMatcher(tokens)
        assertFalse(matcher.feed("prefix key"))
        assertFalse(matcher.feed("word and al"))
        assertTrue(matcher.feed("pha suffix"))
        assertTrue(matcher.isComplete)
        assertTrue(matcher.finish())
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
        assertTrue(matched)
    }

    @Test
    fun streamMatcherNormalizesUnicodeAcrossBuffers() {
        val tokens = parseRecordingSearchQuery("が CAFE").tokens.map { it.text }
        val matcher = TranscriptSearchMatcher(tokens)
        assertFalse(matcher.feed("xxx か"))
        assertFalse(matcher.feed("\u3099 yyy caf"))
        assertTrue(matcher.feed("e"))
    }
}
