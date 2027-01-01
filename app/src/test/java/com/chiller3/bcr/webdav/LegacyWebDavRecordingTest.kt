// SPDX-License-Identifier: GPL-3.0-only

package com.chiller3.bcr.webdav

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LegacyWebDavRecordingTest {
    private val entryId = "12345678-1234-1234-1234-123456789abc"
    private val tempRoots = mutableListOf<File>()

    @After
    fun cleanUp() {
        tempRoots.forEach { it.deleteRecursively() }
    }

    private fun newTempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile().also { tempRoots.add(it) }

    private fun sourceSet(
        dir: File,
        audio: ByteArray = "audio-data".toByteArray(),
        metadata: ByteArray = """{"timestamp":"2024-01-01T00:00:00Z"}""".toByteArray(),
        transcript: ByteArray? = "hello\n".toByteArray(),
    ): List<Pair<File, String>> {
        val sources = mutableListOf<Pair<File, String>>()
        val audioFile = File(dir, "audio-source.m4a").also { it.writeBytes(audio) }
        sources += audioFile to "audio/mp4"
        val metadataFile = File(dir, "metadata-source.json").also { it.writeBytes(metadata) }
        sources += metadataFile to "application/json"
        if (transcript != null) {
            val transcriptFile = File(dir, "transcript-source.txt").also {
                it.writeBytes(transcript)
            }
            sources += transcriptFile to "text/plain"
        }
        return sources
    }

    @Test
    fun restoresGroupedFilesAndLeavesSourcesUntouched() {
        val output = newTempDir("legacy-out")
        val sources = sourceSet(newTempDir("legacy-src"))
        val before = sources.associate { (file, _) -> file to file.readBytes() }

        val restored = LegacyWebDavRecording.restoreToLocalDirectory(
            output,
            entryId,
            sources,
            listOf("nested", "call"),
            "m4a",
        )

        assertEquals("nested/call", restored.relativePath)
        val dir = File(output, "nested")
        assertEquals("call.m4a", restored.audioFile.name)
        assertEquals("audio-data", File(dir, "call.m4a").readText())
        assertEquals(
            """{"timestamp":"2024-01-01T00:00:00Z"}""",
            File(dir, "call.json").readText(),
        )
        assertEquals("hello\n", File(dir, "call.transcript.txt").readText())
        assertEquals(setOf("call.m4a", "call.json", "call.transcript.txt"),
            dir.listFiles()!!.map { it.name }.toSet())

        for ((file, bytes) in before) {
            assertTrue(file.isFile)
            assertEquals(bytes.toList(), file.readBytes().toList())
        }
    }

    @Test
    fun restoreWithoutTranscriptIsValid() {
        val output = newTempDir("legacy-out")
        val sources = sourceSet(newTempDir("legacy-src"), transcript = null)

        val restored = LegacyWebDavRecording.restoreToLocalDirectory(
            output, entryId, sources, listOf("call"), "m4a",
        )

        assertEquals("call", restored.relativePath)
        val names = output.listFiles()!!.map { it.name }.toSet()
        assertEquals(setOf("call.m4a", "call.json"), names)
    }

    @Test
    fun repeatedRestoreReusesMatchingFiles() {
        val output = newTempDir("legacy-out")
        val sources = sourceSet(newTempDir("legacy-src"))

        val first = LegacyWebDavRecording.restoreToLocalDirectory(
            output, entryId, sources, listOf("call"), "m4a",
        )
        val metadata = File(output, "call.json")
        val fixedTime = 1_700_000_000_000L
        metadata.setLastModified(fixedTime)

        val second = LegacyWebDavRecording.restoreToLocalDirectory(
            output, entryId, sources, listOf("call"), "m4a",
        )

        assertEquals(first, second)
        assertEquals(fixedTime, metadata.lastModified())
        assertEquals(setOf("call.m4a", "call.json", "call.transcript.txt"),
            output.listFiles()!!.map { it.name }.toSet())
    }

    @Test
    fun interruptedRestoreContinuesSameGroup() {
        val output = newTempDir("legacy-out")
        val sourceDir = newTempDir("legacy-src")
        val sources = sourceSet(sourceDir)
        File(output, "call.m4a").writeBytes(File(sourceDir, "audio-source.m4a").readBytes())

        val restored = LegacyWebDavRecording.restoreToLocalDirectory(
            output, entryId, sources, listOf("call"), "m4a",
        )

        assertEquals("call", restored.relativePath)
        assertEquals("call.m4a", restored.audioFile.name)
        assertEquals("hello\n", File(output, "call.transcript.txt").readText())
        assertFalse(File(output, "call-$entryId.m4a").exists())
    }

    @Test
    fun unrelatedCollisionUsesDeterministicSuffixAndIsPreserved() {
        val output = newTempDir("legacy-out")
        val sources = sourceSet(newTempDir("legacy-src"))
        val unrelated = File(output, "call.m4a").also { it.writeText("unrelated") }

        val restored = LegacyWebDavRecording.restoreToLocalDirectory(
            output, entryId, sources, listOf("call"), "m4a",
        )

        assertEquals("call-$entryId", restored.relativePath)
        assertEquals("call-$entryId.m4a", restored.audioFile.name)
        assertEquals("unrelated", unrelated.readText())
        assertEquals("audio-data", File(output, "call-$entryId.m4a").readText())
        assertEquals(
            """{"timestamp":"2024-01-01T00:00:00Z"}""",
            File(output, "call-$entryId.json").readText(),
        )
        assertEquals("hello\n", File(output, "call-$entryId.transcript.txt").readText())
    }

    @Test
    fun collisionOnMetadataAlsoMovesWholeGroup() {
        val output = newTempDir("legacy-out")
        val sources = sourceSet(newTempDir("legacy-src"))
        val unrelated = File(output, "call.json").also { it.writeText("unrelated") }

        val restored = LegacyWebDavRecording.restoreToLocalDirectory(
            output, entryId, sources, listOf("call"), "m4a",
        )

        assertEquals("call-$entryId", restored.relativePath)
        assertEquals("unrelated", unrelated.readText())
        assertFalse(File(output, "call.m4a").exists())
        assertTrue(File(output, "call-$entryId.m4a").isFile)
    }

    @Test
    fun repeatedCollisionAddsDeterministicCounter() {
        val output = newTempDir("legacy-out")
        val sources = sourceSet(newTempDir("legacy-src"))
        File(output, "call.m4a").writeText("unrelated-1")
        File(output, "call-$entryId.m4a").writeText("unrelated-2")

        val restored = LegacyWebDavRecording.restoreToLocalDirectory(
            output, entryId, sources, listOf("call"), "m4a",
        )

        assertEquals("call-$entryId-2", restored.relativePath)
        assertEquals("unrelated-1", File(output, "call.m4a").readText())
        assertEquals("unrelated-2", File(output, "call-$entryId.m4a").readText())
        assertEquals("audio-data", File(output, "call-$entryId-2.m4a").readText())
    }

    @Test
    fun rejectsTraversalAndScopeEscapes() {
        val output = newTempDir("legacy-out")
        val sources = sourceSet(newTempDir("legacy-src"))
        val escaped = File(output.parentFile!!, "escaped.m4a")

        for (path in listOf(
            listOf("..", "escaped"),
            listOf("nested/../../escaped"),
            listOf("nested\\..\\escaped"),
            listOf(""),
            listOf("   "),
            listOf("bad\u0000name"),
            emptyList(),
        )) {
            assertThrows(IllegalArgumentException::class.java) {
                LegacyWebDavRecording.restoreToLocalDirectory(
                    output, entryId, sources, path, "m4a",
                )
            }
        }
        assertFalse(escaped.exists())

        for (id in listOf("", "not-a-uuid", "../12345678-1234-1234-1234-123456789abc")) {
            assertThrows(IllegalArgumentException::class.java) {
                LegacyWebDavRecording.restoreToLocalDirectory(
                    output, id, sources, listOf("call"), "m4a",
                )
            }
        }
    }

    @Test
    fun classificationRequiresSingleAudioAndRejectsDuplicates() {
        val sourceDir = newTempDir("legacy-src")
        val sources = sourceSet(sourceDir)
        val classified = LegacyWebDavRecording.classifySources(sources)
        assertEquals(listOf(
            LegacyWebDavRole.AUDIO,
            LegacyWebDavRole.METADATA,
            LegacyWebDavRole.TRANSCRIPT,
        ), classified.map { it.role })

        val duplicateAudio = File(sourceDir, "other.m4a").also { it.writeText("x") }
        assertThrows(IllegalArgumentException::class.java) {
            LegacyWebDavRecording.classifySources(sources + (duplicateAudio to "audio/mp4"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            LegacyWebDavRecording.classifySources(
                listOf(sources[1]),
            )
        }
    }

    @Test
    fun candidateStemIsDeterministicAndFitsFilenameLimit() {
        assertEquals("call", LegacyWebDavRecording.candidateStem("call", entryId, 0))
        assertEquals("call-$entryId", LegacyWebDavRecording.candidateStem("call", entryId, 1))
        assertEquals("call-$entryId-3", LegacyWebDavRecording.candidateStem("call", entryId, 3))

        val longBase = "😀".repeat(200)
        val stem = LegacyWebDavRecording.candidateStem(longBase, entryId, 1)
        val transcriptName = "$stem.transcript.txt"
        assertTrue(transcriptName.toByteArray(Charsets.UTF_8).size <= 255)
        assertTrue(stem.endsWith("-$entryId"))
    }
}
