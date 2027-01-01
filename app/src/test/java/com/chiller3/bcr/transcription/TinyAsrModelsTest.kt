/*
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.transcription

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class TinyAsrModelsTest {
    @Test
    fun packsCoverUniqueLanguagesWithValidPinnedData() {
        val seen = HashSet<String>()
        for (pack in TinyAsrModels.packs) {
            assertEquals(pack.id + ".tzf", pack.path.substringAfterLast('/').removeSuffix(".gz"))
            assertTrue(pack.size > 0L)
            assertTrue(pack.unpackedSize > pack.size)
            assertEquals(64, pack.sha256.length)
            for (language in pack.languages) {
                assertTrue("duplicate language: $language", seen.add(language))
                assertEquals(pack.id, TinyAsrModels.packForLanguage(language)?.id)
            }
        }
        assertTrue(TinyAsrModels.languages.containsAll(listOf("en", "zh-Hans", "zh-Hant", "ja")))
    }

    @Test
    fun downloadSizeIncludesLanguagePackAndHelpers() {
        val pack = TinyAsrModels.packForLanguage("en")!!
        assertEquals(
            pack.size + TinyAsrModels.vad.size + TinyAsrModels.para.size,
            TinyAsrModels.downloadSizeBytes("en"),
        )
        assertEquals(
            pack.unpackedSize + TinyAsrModels.vad.unpackedSize + TinyAsrModels.para.unpackedSize,
            TinyAsrModels.installedSizeBytes("en"),
        )
    }

    @Test
    fun defaultLanguageFollowsDeviceLocale() {
        assertEquals("en", TinyAsrModels.defaultLanguage(Locale.US))
        assertEquals("zh-Hans", TinyAsrModels.defaultLanguage(Locale.SIMPLIFIED_CHINESE))
        assertEquals("zh-Hant", TinyAsrModels.defaultLanguage(Locale.TRADITIONAL_CHINESE))
        assertEquals("zh-Hant", TinyAsrModels.defaultLanguage(Locale.forLanguageTag("zh-HK")))
        assertEquals("no-Bokmål", TinyAsrModels.defaultLanguage(Locale.forLanguageTag("nb-NO")))
        assertEquals("he", TinyAsrModels.defaultLanguage(Locale.forLanguageTag("iw-IL")))
    }

    @Test
    fun languageCodeNormalizationAndDisplayName() {
        assertEquals("zh-Hans", TinyAsrModels.normalizeLanguage("zh_hans"))
        assertNotNull(TinyAsrModels.packForLanguage("zh-Hans"))
        val name = TinyAsrModels.displayName("zh-Hans", Locale.US)
        assertTrue(name.isNotBlank())
        assertTrue(name != "zh-Hans")
        assertTrue(TinyAsrModels.displayName("no-Bokmål", Locale.US).contains("Bokmål"))
    }

    @Test
    fun checkpointKeyIncludesPinnedModelIdentity() {
        val pack = TinyAsrModels.packForLanguage("en")!!
        assertEquals(
            "tinyasr:${TinyAsrModels.REVISION}:${pack.sha256.take(16)}:en",
            SelectedTranscriptionModel(TranscriptionEngine.TINYASR, "en").checkpointKey,
        )
        assertEquals(
            "qwen:${QwenAsr.MODEL_REVISION}:auto",
            SelectedTranscriptionModel(TranscriptionEngine.QWEN, null).checkpointKey,
        )
        assertEquals(
            "qwen:${QwenAsr.MODEL_REVISION}:English",
            SelectedTranscriptionModel(TranscriptionEngine.QWEN, "English").checkpointKey,
        )
    }

    @Test
    fun tinyAsrWordsJoinWithSpacesAndRespectJoinFlag() {
        val json = listOf(
            """[{"text":"Hello,","start":0.0,"end":0.4},{"text":"world.","start":0.4,"end":0.9}]""",
            """[{"text":"你","join":true},{"text":"好","join":true},{"text":"。","join":true}]""",
            """[{"text":"\n","join":true},{"text":"Next","start":1.0,"end":1.2}]""",
        ).joinToString("\n")
        assertEquals("Hello, world.你好。\nNext", tinyAsrWordsToText(json))
        assertEquals("", tinyAsrWordsToText(""))
    }
}
