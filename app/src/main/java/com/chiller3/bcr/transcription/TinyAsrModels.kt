/*
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.transcription

import java.util.Locale

/**
 * Pinned TinyASR language-pack catalog.
 *
 * The model files are downloaded at runtime from the pinned Hugging Face revision. Only one
 * language is used per recognition, so downloading a language downloads the pack that contains it
 * together with the shared VAD and paragraphing helpers.
 */
object TinyAsrModels {
    const val REPOSITORY = "TelegramMessenger/TinyASR"
    const val REVISION = "a0af25f631486ab93cc7dcc692123e968d31830d"
    const val LIBRARY_VERSION = 10
    const val MODELS_PAGE = "https://huggingface.co/$REPOSITORY"
    const val DIRECTORY_NAME = ".tinyasr"
    private const val RESOLVE_BASE = "https://huggingface.co/$REPOSITORY/resolve/$REVISION/"

    data class Pack(
        val id: String,
        val languages: List<String>,
        val path: String,
        val size: Long,
        val unpackedSize: Long,
        val sha256: String,
    ) {
        val url: String get() = RESOLVE_BASE + path
    }

    data class Helper(
        val path: String,
        val size: Long,
        val unpackedSize: Long,
        val sha256: String,
    ) {
        val url: String get() = RESOLVE_BASE + path
    }

    val vad = Helper(
        "models/silero_vad.onnx.gz",
        1_936_861L,
        2_204_103L,
        "4f4fd094f7d05a852d037c5c190c91fd2c0b87047f4f788da63ad7322e7fbc13",
    )
    val para = Helper(
        "models/tinypar.tpar.gz",
        714_826L,
        809_036L,
        "cc84c450dd4e4fd84932e09f1e4154cced22ce2026a2e949d26ceeca072a4d50",
    )

    val packs: List<Pack> = listOf(
        Pack("en-ru-uk", listOf("en", "ru", "uk"), "models/en-ru-uk.tzf.gz", 33400935L, 38257705L, "5215d4e6c90b9c119f1267862d83833ba5b6ea9c28c5df4ebefe4265e26f2f53"),
        Pack("en-es-it-pt", listOf("es", "it", "pt"), "models/en-es-it-pt.tzf.gz", 32201841L, 36923569L, "7f2dcfcf16abd076769291aff538afa48ae08697c1ec69b90c7b9896f28b2e20"),
        Pack("fr-de", listOf("fr", "de"), "models/fr-de.tzf.gz", 32274593L, 37013290L, "bad824503ae2250abab9004e36e863746e540209e01200a2294314e185a6b226"),
        Pack("pl-cs-sk", listOf("pl", "cs", "sk"), "models/pl-cs-sk.tzf.gz", 31813763L, 39697123L, "66ecf9a7b787e9dc77e8b1eb56357e38f309101ea8c531825b34961f8da891fd"),
        Pack("nl-sv-no-da-is-af", listOf("nl", "sv", "no-Bokmål", "no-Nynorsk", "da", "is", "af"), "models/nl-sv-no-da-is-af.tzf.gz", 38278216L, 42774575L, "f3953e13b986071c11fc333ae6d9ca973fc0a67e9364fb5203e4ac7082e8d234"),
        Pack("ro-sq", listOf("ro", "sq"), "models/ro-sq.tzf.gz", 36809390L, 41175750L, "3ded1e7a2330cf38ebabbf1521d90f91ab6f3c32fbf01be009910fc190546d91"),
        Pack("hu-fi-et", listOf("hu", "fi", "et"), "models/hu-fi-et.tzf.gz", 37774766L, 42240304L, "1a9748a89206e1dd0d34111d36e9c26e6ce81118da9258287601adcaaebca353"),
        Pack("el", listOf("el"), "models/el.tzf.gz", 35845004L, 40113843L, "d3f8672c1908d2bcc34c92ee33b32ea89deea0c0e94559b923d5b4a7f3cc2361"),
        Pack("bg-sr-hr-bs-sl-mk", listOf("bg", "sr", "sr-Latn", "hr", "bs", "sl", "mk"), "models/bg-sr-hr-bs-sl-mk.tzf.gz", 36792910L, 41178617L, "5a0818f88129b4ca15a6e5684901329a056661d9b8b8025d69ac8bb242d9d189"),
        Pack("be", listOf("be"), "models/be.tzf.gz", 36771925L, 41182431L, "550c75a2e67f7d9a8f9a294a30d174ea3d4e6823035ce7905581f034c406f744"),
        Pack("lt-lv", listOf("lt", "lv"), "models/lt-lv.tzf.gz", 36807639L, 41175992L, "908d833e27a77289c20ff114b9567e45836d33eb7b79af037df649906b7d6991"),
        Pack("hi-mr-ur", listOf("hi", "hi-Deva", "mr", "mr-Deva", "ur"), "models/hi-mr-ur.tzf.gz", 31845582L, 42916681L, "e3e961db0dfb0fc7508b70015280a1e7aae97d5a458840ca08b7d475e59a94ed"),
        Pack("bn", listOf("bn"), "models/bn.tzf.gz", 35834382L, 40115488L, "acf676cdf33b97072f83224a5af7af105f1a4d86d7e448b6a4afc5d387cba791"),
        Pack("gu-bn-pa-si-or-as", listOf("gu", "pa", "si", "or", "as"), "models/gu-bn-pa-si-or-as.tzf.gz", 38290793L, 42788832L, "5199fb8981ed019731d7baa1b078043607814b9c10ee76f0ef741a4583d9c83d"),
        Pack("ta-te-kn-ml", listOf("ta", "te", "kn", "ml"), "models/ta-te-kn-ml.tzf.gz", 38749394L, 43324246L, "650a602c38c3472f0edc7aed79419fa059dc1b8887dc2e49e2333503add04853"),
        Pack("zh", listOf("zh-Hans", "zh-Hant"), "models/zh.tzf.gz", 37248428L, 49852403L, "533cd1ccf30fc6f4e0308dfa81f80f0323bacc51a927c1850a24e7a8e176bb59"),
        Pack("ja", listOf("ja", "ja-Hira", "ja-Kana"), "models/ja.tzf.gz", 38764152L, 43302166L, "a45ae9ceefd835f445129186d305162ee40a2c7603b2c8bd762e4a51cbb303d7"),
        Pack("yue", listOf("yue"), "models/yue.tzf.gz", 39728127L, 44359429L, "8e7cce5aed5c546930259bb7f0eb5073b72194c2a403775b5b30e00c32fec29e"),
        Pack("ko", listOf("ko"), "models/ko.tzf.gz", 37771646L, 42241406L, "90628502ceb88b0d06f7d47a0d01f2a2c5be7ff5df940050c8a58837396a24f0"),
        Pack("ar", listOf("ar", "ar-EG", "ar-Levantine", "ar-Gulf", "ar-IQ", "ar-MA", "ar-DZ", "ar-TN", "ar-LY", "ar-SD", "ar-YE", "ar-MR"), "models/ar.tzf.gz", 31288180L, 47732701L, "ab77dcb6a17fd2b4b0d0ecf1534f6b1147ab28dbabcd6e5a4c4340bdd5eeb4e3"),
        Pack("fa", listOf("fa"), "models/fa.tzf.gz", 35815690L, 40114515L, "88dce8f9af55e337f325834222808017fe5764a35e5a8ac52375b4779808e71f"),
        Pack("am", listOf("am"), "models/am.tzf.gz", 36730123L, 41182851L, "51a75b6df8bdc1b1d220015c5a9849499dfe63b8e1c59b7e9d4fa5777f6bb827"),
        Pack("ku", listOf("ku-Kurmanji", "ku-Sorani"), "models/ku.tzf.gz", 36787158L, 41178347L, "142e1985f19571e75761fecd7d40d27d67f6c21090e4245cdebbb28205b08ae8"),
        Pack("he", listOf("he"), "models/he.tzf.gz", 37799563L, 42249722L, "dcda824d137c690816796803af6dfccaab82beb3a1d9387e446803b12aa2d365"),
        Pack("id-ms", listOf("id", "ms"), "models/id-ms.tzf.gz", 31307736L, 37020915L, "5f4dc3a9a59b4ffbac3dfcef3cbd487c1859cb3967f38c1400e7a85230ae7eac"),
        Pack("vi", listOf("vi"), "models/vi.tzf.gz", 36794068L, 41179177L, "57435cb0ccc03aabd571b15fe550dcb5474f7abc75d4e7f541aaa7d5cf6d25fe"),
        Pack("th-lo", listOf("th", "lo"), "models/th-lo.tzf.gz", 36804870L, 41183271L, "0293cfe94a3a344c308365e348570427d6436f7bcc737da961d69eedc4c2b7d8"),
        Pack("my", listOf("my"), "models/my.tzf.gz", 35838550L, 40117529L, "d0deec7b8c745e5f66424c3b98e745d300b0c5f881372a040216dfcbdffda7ce"),
        Pack("en-km", listOf("km"), "models/en-km.tzf.gz", 30127841L, 34618350L, "3c967ecf85208ef859f8610084df306b844f01a82f072aeda1413f960774d590"),
        Pack("tr-az", listOf("tr", "az"), "models/tr-az.tzf.gz", 31313496L, 37020527L, "8c24de3262e4615cb0734a32be7ebf9e48eaddf60d9a9bfd4f95d16bb0691a78"),
        Pack("uz", listOf("uz-Latn", "uz-Latin-Russian", "uz-Cyrl"), "models/uz.tzf.gz", 34192838L, 39151265L, "28593eb4d94907077162a508c3953913e25ee1ae7e1c49888812e86e4a955546"),
        Pack("kk-ky", listOf("kk", "ky"), "models/kk-ky.tzf.gz", 37766858L, 42249763L, "9af0bc3bb49824d7c5e02a9f81118b19d5d8984af75479a8ab18e8e0ccc7bd12"),
        Pack("tg", listOf("tg"), "models/tg.tzf.gz", 36742394L, 41182427L, "362f72d70df36b7c7dfeb78b440165d2c3035468dcb39eed0997aa371ebe2f69"),
        Pack("tk", listOf("tk"), "models/tk.tzf.gz", 36778359L, 41178490L, "17c8a03f92f6a80f3d20536fea81b685b8fe801f7b2226c767cf0f27fb27c967"),
        Pack("mn", listOf("mn"), "models/mn.tzf.gz", 36715471L, 41184009L, "4ad0c074a4996f2e7de27a96504b5967fb53dc218b1c701c7c7b34d87f50f295"),
        Pack("tt-ba", listOf("tt", "ba"), "models/tt-ba.tzf.gz", 37754681L, 42248672L, "3417ec872ce7cd9fff0935534a01d788d05b66d5c3e1b6c84f2b46d020442052"),
        Pack("ka-hy", listOf("ka", "hy"), "models/ka-hy.tzf.gz", 36813389L, 41183471L, "28977ea8f4dae34968e1bc8f717dc8c34773fdbad97e5991c4fa369e22e5d73b"),
    )

    val languages: List<String> = packs.flatMap { it.languages }

    private val packByLanguage: Map<String, Pack> = buildMap {
        for (pack in packs) {
            for (language in pack.languages) {
                putIfAbsent(language, pack)
            }
        }
    }

    fun packForLanguage(code: String): Pack? {
        packByLanguage[code]?.let { return it }
        val normalized = code.replace('_', '-')
        return packByLanguage.entries.firstOrNull { it.key.equals(normalized, ignoreCase = true) }?.value
    }

    fun normalizeLanguage(code: String?): String? {
        if (code.isNullOrBlank()) return null
        packByLanguage.keys.firstOrNull { it.equals(code, ignoreCase = true) }?.let { return it }
        val normalized = code.replace('_', '-')
        return packByLanguage.keys.firstOrNull { it.equals(normalized, ignoreCase = true) }
    }

    fun downloadSizeBytes(code: String): Long {
        val pack = packForLanguage(code) ?: return 0L
        return pack.size + vad.size + para.size
    }

    fun installedSizeBytes(code: String): Long {
        val pack = packForLanguage(code) ?: return 0L
        return pack.unpackedSize + vad.unpackedSize + para.unpackedSize
    }

    fun defaultLanguage(locale: Locale = Locale.getDefault()): String {
        val base = when (val raw = locale.language.lowercase(Locale.ROOT)) {
            "iw" -> "he"
            "in" -> "id"
            else -> raw
        }
        val script = locale.script.lowercase(Locale.ROOT)
        val country = locale.country.uppercase(Locale.ROOT)
        val candidates = when (base) {
            "zh" -> if (script == "hant" || country in setOf("TW", "HK", "MO")) {
                listOf("zh-Hant", "zh-Hans")
            } else {
                listOf("zh-Hans", "zh-Hant")
            }
            "sr" -> if (script == "latn") listOf("sr-Latn", "sr") else listOf("sr", "sr-Latn")
            "uz" -> if (script == "cyrl") {
                listOf("uz-Cyrl", "uz-Latn")
            } else {
                listOf("uz-Latn", "uz-Cyrl")
            }
            "no", "nb", "nn" -> if (base == "nn") {
                listOf("no-Nynorsk", "no-Bokmål")
            } else {
                listOf("no-Bokmål", "no-Nynorsk")
            }
            else -> listOf(base)
        }
        for (candidate in candidates) {
            if (candidate in packByLanguage) return candidate
        }
        val baseMatch = languages.firstOrNull { code ->
            code.substringBefore('-').substringBefore('_').equals(base, ignoreCase = true)
        }
        return baseMatch ?: "en"
    }

    fun displayName(code: String, locale: Locale = Locale.getDefault()): String {
        val tag = code.replace('_', '-')
        val parsed = Locale.forLanguageTag(tag)
        val display = parsed.getDisplayName(locale).takeIf { it.isNotBlank() && it != tag } ?: tag
        if (!tag.contains('-')) return display
        val base = Locale.forLanguageTag(tag.substringBefore('-')).getDisplayLanguage(locale)
        if (display != base) return display
        val suffix = tag.substringAfter('-')
        return if (base.isNotBlank()) "$base ($suffix)" else display
    }
}
