/*
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingSearchTest {
    private fun fields(
        name: String = "call.m4a",
        relativePath: String = name,
        contactName: String? = null,
        phoneNumber: String? = null,
        format: String? = null,
        direction: String? = null,
    ) = RecordingSearchFields(
        name = name,
        relativePath = relativePath,
        contactName = contactName,
        phoneNumber = phoneNumber,
        format = format,
        direction = direction,
    )

    @Test
    fun blankQueryMatchesEverything() {
        val item = fields(name = "anything.m4a")
        assertTrue(matchesRecordingSearch(item, ""))
        assertTrue(matchesRecordingSearch(item, "   \t\n"))

        val items = listOf("one", "two")
        assertEquals(
            items,
            filterByRecordingSearch(items, "  ") { fields(name = it) },
        )
    }

    @Test
    fun matchesFileNameRelativePathAndMetadata() {
        val item = fields(
            name = "20240501_1234.m4a",
            relativePath = "Work/Clients/20240501_1234.m4a",
            contactName = "张伟 Alice",
            phoneNumber = "13800138000",
            format = "Opus",
            direction = "conference",
        )

        assertTrue(matchesRecordingSearch(item, "20240501"))
        assertTrue(matchesRecordingSearch(item, "clients"))
        assertTrue(matchesRecordingSearch(item, "张伟"))
        assertTrue(matchesRecordingSearch(item, "alice"))
        assertTrue(matchesRecordingSearch(item, "opus"))
        assertTrue(matchesRecordingSearch(item, "conference"))
        assertFalse(matchesRecordingSearch(item, "工作"))
        assertTrue(matchesRecordingSearch(item, "clients 张伟 opus"))
    }

    @Test
    fun requiresEveryKeywordToMatch() {
        val item = fields(
            name = "20240501_alice.m4a",
            relativePath = "work/20240501_alice.m4a",
            contactName = "Alice",
            phoneNumber = "(555) 123-4567",
        )

        assertTrue(matchesRecordingSearch(item, "2024 alice"))
        assertTrue(matchesRecordingSearch(item, "work 555"))
        assertFalse(matchesRecordingSearch(item, "2024 bob"))
        assertFalse(matchesRecordingSearch(item, "alice 999"))
    }

    @Test
    fun supportsE164AndNationalLeadingZeroSymmetrically() {
        val item = fields(
            name = "call.m4a",
            phoneNumber = "+44 20 7946 0958",
        )

        assertTrue(matchesRecordingSearch(item, "02079460958"))
        assertTrue(matchesRecordingSearch(item, "020 7946 0958"))
        assertTrue(matchesRecordingSearch(item, "+44 20 7946 0958"))
        assertTrue(matchesRecordingSearch(item, "442079460958"))
        assertTrue(matchesRecordingSearch(item, "2079460958"))
        assertFalse(matchesRecordingSearch(item, "12079460958"))
        assertFalse(matchesRecordingSearch(item, "+1 20 7946 0958"))
        assertFalse(matchesRecordingSearch(item, "02079460959"))

        val countryCodeBypass = fields(
            name = "call.m4a",
            phoneNumber = "+44 20 7946 0951",
        )
        assertTrue(matchesRecordingSearch(countryCodeBypass, "+44 20 7946 0951"))
        assertTrue(matchesRecordingSearch(countryCodeBypass, "020 7946 0951"))
        assertFalse(matchesRecordingSearch(countryCodeBypass, "+1 20 7946 0951"))
        assertFalse(matchesRecordingSearch(countryCodeBypass, "1 20 7946 0951"))
    }

    @Test
    fun handlesUnicodeCaseAndDiacritics() {
        val item = fields(
            name = "通话_CAFÉ_ＡＬＩＣＥ.m4a",
            relativePath = "归档/通话_CAFÉ_ＡＬＩＣＥ.m4a",
            contactName = "İnce",
        )

        assertTrue(matchesRecordingSearch(item, "通话"))
        assertTrue(matchesRecordingSearch(item, "cafe"))
        assertTrue(matchesRecordingSearch(item, "CAFÉ"))
        assertTrue(matchesRecordingSearch(item, "alice"))
        assertTrue(matchesRecordingSearch(item, "ＡＬＩＣＥ"))
        assertTrue(matchesRecordingSearch(item, "ince"))
        assertTrue(matchesRecordingSearch(item, "通话 alice"))
        assertFalse(matchesRecordingSearch(item, "ице"))
    }

    @Test
    fun preservesNonLatinCombiningMarks() {
        val japanese = fields(contactName = "がっこう")
        assertTrue(matchesRecordingSearch(japanese, "がっこう"))
        assertTrue(matchesRecordingSearch(japanese, "が"))
        assertFalse(matchesRecordingSearch(japanese, "か"))
        assertFalse(matchesRecordingSearch(japanese, "がつこう"))

        val handakuten = fields(contactName = "ぱんだ")
        assertTrue(matchesRecordingSearch(handakuten, "ぱ"))
        assertFalse(matchesRecordingSearch(handakuten, "は"))

        val cyrillic = fields(contactName = "Йод")
        assertTrue(matchesRecordingSearch(cyrillic, "йод"))
        assertTrue(matchesRecordingSearch(cyrillic, "ЙОД"))
        assertFalse(matchesRecordingSearch(cyrillic, "иод"))

        val latin = fields(contactName = "café")
        assertTrue(matchesRecordingSearch(latin, "CAFE"))
        assertTrue(matchesRecordingSearch(latin, "café"))
    }

    @Test
    fun normalizesPhoneNumberFormats() {
        val item = fields(
            name = "call.m4a",
            contactName = "Alice",
            phoneNumber = "(555) 123-4567",
        )

        assertTrue(matchesRecordingSearch(item, "5551234567"))
        assertTrue(matchesRecordingSearch(item, "555-123-4567"))
        assertTrue(matchesRecordingSearch(item, "(555) 123-4567"))
        assertTrue(matchesRecordingSearch(item, "555 123 4567"))
        assertTrue(matchesRecordingSearch(item, "+1 555 123 4567"))
        assertTrue(matchesRecordingSearch(item, "+1 (555) 123-4567"))
        assertTrue(matchesRecordingSearch(item, "15551234567"))
        assertTrue(matchesRecordingSearch(item, "alice 555-123-4567"))
        assertFalse(matchesRecordingSearch(item, "999-123-4567"))
    }

    @Test
    fun doesNotMatchShortTailAgainstLongerPhoneQuery() {
        val item = fields(
            name = "call.m4a",
            phoneNumber = "(555) 123-4567",
        )

        assertFalse(matchesRecordingSearch(item, "999-123-4567"))
        assertFalse(matchesRecordingSearch(item, "9991234567"))
        assertFalse(matchesRecordingSearch(item, "999 123 4567"))
        assertTrue(matchesRecordingSearch(item, "555-123-4567"))
        assertTrue(matchesRecordingSearch(item, "123-4567"))

        val fragmentedName = fields(name = "call 1234567.m4a")
        assertFalse(matchesRecordingSearch(fragmentedName, "9991234567"))
        assertTrue(matchesRecordingSearch(fragmentedName, "123-4567"))
    }

    @Test
    fun matchesPhoneNumbersInFileNamesAndNationalPrefix() {
        val item = fields(
            name = "call_555-123-4567.m4a",
            relativePath = "archive/call_555-123-4567.m4a",
        )
        assertTrue(matchesRecordingSearch(item, "5551234567"))
        assertTrue(matchesRecordingSearch(item, "555 123 4567"))

        val local = fields(
            name = "call.m4a",
            phoneNumber = "020 7946 0958",
        )
        assertTrue(matchesRecordingSearch(local, "+44 20 7946 0958"))
        assertTrue(matchesRecordingSearch(local, "+442079460958"))
    }

    @Test
    fun extractsSpacedPhoneNumbersWithoutCrossingBoundaries() {
        val spaced = fields(
            name = "call_555 123 4567.m4a",
            relativePath = "dir/call_555 123 4567.m4a",
        )
        assertTrue(matchesRecordingSearch(spaced, "5551234567"))
        assertTrue(matchesRecordingSearch(spaced, "555-123-4567"))
        assertTrue(matchesRecordingSearch(spaced, "555 123 4567"))

        val splitAcrossFields = fields(
            name = "call_555.m4a",
            phoneNumber = "123 4567",
        )
        assertFalse(matchesRecordingSearch(splitAcrossFields, "5551234567"))

        val lettersBetweenGroups = fields(name = "call 555a123b4567.m4a")
        assertFalse(matchesRecordingSearch(lettersBetweenGroups, "5551234567"))
    }

    @Test
    fun doesNotJoinDigitsAcrossPathSeparators() {
        val slashed = fields(
            name = "call.m4a",
            relativePath = "2024/05/01/call.m4a",
        )
        assertFalse(matchesRecordingSearch(slashed, "20240501"))

        val backslashed = fields(
            name = "call.m4a",
            relativePath = "2024\\05\\01\\call.m4a",
        )
        assertFalse(matchesRecordingSearch(backslashed, "20240501"))

        val slashedDirectory = fields(
            name = "call.m4a",
            relativePath = "dir/555/1234567/call.m4a",
        )
        assertFalse(matchesRecordingSearch(slashedDirectory, "5551234567"))

        val backslashedDirectory = fields(
            name = "call.m4a",
            relativePath = "dir\\555\\1234567\\call.m4a",
        )
        assertFalse(matchesRecordingSearch(backslashedDirectory, "5551234567"))
    }

    @Test
    fun avoidsLooseSubsequenceAndCrossFieldMatches() {
        val item = fields(
            name = "call_12345.m4a",
            relativePath = "recordings/call_12345.m4a",
            contactName = "Alice",
            phoneNumber = "(555) 123-4567",
        )

        assertFalse(matchesRecordingSearch(item, "alce"))
        assertFalse(matchesRecordingSearch(item, "alice5551234567"))
        assertFalse(matchesRecordingSearch(item, "callalice"))
        assertFalse(matchesRecordingSearch(item, "123459"))
        assertFalse(matchesRecordingSearch(item, "555999"))
    }

    @Test
    fun filtersInOriginalOrder() {
        val entries = listOf(
            "z/alice.m4a" to fields(name = "alice.m4a", relativePath = "z/alice.m4a"),
            "a/bob.m4a" to fields(name = "bob.m4a", relativePath = "a/bob.m4a"),
            "m/ALICE.m4a" to fields(name = "ALICE.m4a", relativePath = "m/ALICE.m4a"),
        )
        val filtered = filterByRecordingSearch(entries, "alice") { it.second }
        assertEquals(listOf("z/alice.m4a", "m/ALICE.m4a"), filtered.map { it.first })
    }
}
