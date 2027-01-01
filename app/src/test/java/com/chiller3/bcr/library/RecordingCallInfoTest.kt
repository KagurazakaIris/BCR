/*
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class RecordingCallInfoTest {
    @Test
    fun parsesCurrentBcrMetadata() {
        val info = parseRecordingCallInfo(
            """
            {
              "app_version_code": 1,
              "app_version_name": "2.0",
              "timestamp_unix_ms": 1714485769123,
              "timestamp": "2024-04-30T10:02:49.123-04:00",
              "package_name": "com.android.dialer",
              "direction": "in",
              "sim_slot": 1,
              "call_log_name": "Alice",
              "calls": [
                {
                  "phone_number": "+15551234567",
                  "phone_number_e164": "+15551234567",
                  "phone_number_formatted": "(555) 123-4567",
                  "caller_name": "Alice Caller",
                  "contact_name": "Alice Contact"
                }
              ],
              "output": {
                "format": {
                  "type": "Opus",
                  "mime_type_container": "audio/ogg",
                  "mime_type_audio": "audio/opus",
                  "parameter_type": "bitrate",
                  "parameter": 64000
                },
                "recording": {
                  "duration_secs_encoded": 12.5,
                  "duration_secs_total": 13.0,
                  "duration_secs_wall": 14.0
                }
              }
            }
            """.trimIndent()
        )

        assertNotNull(info)
        assertEquals(1714485769123L, info!!.timestamp!!)
        assertEquals("in", info.direction)
        assertEquals("Alice", info.name)
        assertEquals("(555) 123-4567", info.phoneNumber)
        assertEquals(12.5, info.durationSeconds!!, 0.0001)
        assertEquals("Opus", info.format)
        assertEquals(1, info.simSlot!!)
    }

    @Test
    fun toleratesMissingAndOlderFields() {
        val info = parseRecordingCallInfo(
            """
            {
              "timestamp": "2024-04-30T14:02:49.123Z",
              "direction": "out",
              "calls": [
                {"phone_number": "+15550001111", "caller_name": "Bob"},
                {"phone_number": "+15550002222", "contact_name": "Carol"}
              ],
              "output": {
                "format": {"type": "AMR-WB"},
                "recording": {
                  "duration_secs_wall": 3.25
                }
              }
            }
            """.trimIndent()
        )

        assertNotNull(info)
        assertEquals(1714485769123L, info!!.timestamp!!)
        assertEquals("out", info.direction)
        assertEquals("Carol", info.name)
        assertEquals("+15550001111", info.phoneNumber)
        assertEquals(3.25, info.durationSeconds!!, 0.0001)
        assertEquals("AMR-WB", info.format)
        assertNull(info.simSlot)
    }

    @Test
    fun fallsBackToTotalDurationWhenEncodedIsZero() {
        val info = parseRecordingCallInfo(
            """
            {
              "output": {
                "recording": {
                  "duration_secs_encoded": 0.0,
                  "duration_secs_total": 4.5,
                  "duration_secs_wall": 5.0
                }
              }
            }
            """.trimIndent()
        )

        assertNotNull(info)
        assertNull(info!!.timestamp)
        assertNull(info.name)
        assertEquals(4.5, info.durationSeconds!!, 0.0001)
    }

    @Test
    fun rejectsMalformedAndUnsafeJson() {
        assertNull(parseRecordingCallInfo(""))
        assertNull(parseRecordingCallInfo("{"))
        assertNull(parseRecordingCallInfo("[]"))
        assertNull(parseRecordingCallInfo("null"))
        assertNull(parseRecordingCallInfo("\"text\""))

        val tooDeep = "[".repeat(100) + "]".repeat(100)
        assertNull(parseRecordingCallInfo(tooDeep))
    }

    @Test
    fun emptyObjectYieldsEmptyInfo() {
        val info = parseRecordingCallInfo("{}")
        assertNotNull(info)
        assertNull(info!!.timestamp)
        assertNull(info.direction)
        assertNull(info.name)
        assertNull(info.phoneNumber)
        assertNull(info.durationSeconds)
        assertNull(info.format)
        assertNull(info.simSlot)
    }
}
