package com.example.kennys_dokidoki_wallpaper

import java.net.URLDecoder
import java.util.Locale

/**
 * 閲覧中の生成画像を、クエリの token が変わっても同じ画像として扱うための識別子。
 */
object GeneratedImageIdentity {
    private val FILE_PATH = Regex("""/api/v1/files/([^/?#]+)/([^/?#]+)""")
    private val DRIVE_FILE_PATH = Regex("""https://www\.googleapis\.com/drive/v3/files/([^/?#]+)""")
    private val DRIVE_FRAGMENT_REF = Regex("""#generated/([^/?#]+)/([^/?#]+)""")
    private val DATE = Regex("""^\d{4}-\d{2}-\d{2}$""")
    private val TIMESTAMP_GEN_NAME = Regex(
        """^(20\d{6})_(\d{6}(?:_\d{3})?)_(GEN|THUMB)_(.+)$""",
        RegexOption.IGNORE_CASE
    )
    private val UNIQUE_GEN_TAIL = Regex(
        """(?:^|_)(GEN_[0-9a-fA-F]{6,}_[0-9]+\.[A-Za-z0-9]+)$""",
        RegexOption.IGNORE_CASE
    )
    private val DUPLICATE_SUFFIX = Regex("""\s*\(\d+\)(?=\.[A-Za-z0-9]+$)""")

    data class RemoteRef(val date: String, val name: String)

    fun canonicalKey(uriString: String?): String {
        if (uriString.isNullOrBlank()) return ""
        remoteRef(uriString)?.let { return key(it) }
        return stripQueryAndFragment(uriString)
    }

    fun key(ref: RemoteRef): String = "generated:${ref.date}/${ref.name}"

    fun remoteRef(uriString: String?): RemoteRef? {
        if (uriString.isNullOrBlank()) return null
        val path = stripQueryAndFragment(uriString)
        val match = FILE_PATH.find(path) ?: DRIVE_FRAGMENT_REF.find(uriString) ?: return null
        val date = decode(match.groupValues[1])
        val name = decode(match.groupValues[2])
        if (!DATE.matches(date) || name.isBlank()) return null
        return RemoteRef(date, name)
    }

    fun driveFileId(uriString: String?): String? {
        if (uriString.isNullOrBlank()) return null
        val path = stripQueryAndFragment(uriString)
        return DRIVE_FILE_PATH.find(path)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
    }

    /**
     * 旧形式 (GEN_YYYYMMDD_HHmmss_...) と My Digital Record 形式 (YYYYMMDD_HHmmss_..._GEN_...)
     * の両方を同一画像として照合できるよう候補名セットを返す。
     */
    fun equivalentNames(name: String): Set<String> {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return emptySet()
        val result = linkedSetOf(trimmed)
        val deduped = DUPLICATE_SUFFIX.replace(trimmed, "").trim()
        if (deduped.isNotEmpty()) {
            result.add(deduped)
        }
        for (base in result.toList()) {
            ImageTimestampPolicy.toCleanTimestampName(base, null)?.let { result.add(it) }
            TIMESTAMP_GEN_NAME.matchEntire(base)?.let { m ->
                val ymd = m.groupValues[1]
                val hms = m.groupValues[2]
                val tag = m.groupValues[3].uppercase(Locale.US)
                val rest = m.groupValues[4]
                result.add("${tag}_${ymd}_${hms}_$rest")
            }
        }
        return result
    }

    /**
     * 保存済みファイル名から、日付一致キー・大小文字不問ファイル名キー・
     * 一意な生成ハッシュ末尾キー（GEN_<hash>_<idx>.ext）を生成する。
     */
    fun savedMatchKeys(date: String, fileName: String): Set<String> {
        val names = equivalentNames(fileName)
        if (names.isEmpty()) return emptySet()
        val keys = linkedSetOf<String>()
        for (candidate in names) {
            keys.add(key(RemoteRef(date, candidate)))
            keys.add("generated-name:${candidate.lowercase(Locale.US)}")
            UNIQUE_GEN_TAIL.find(candidate)?.groupValues?.getOrNull(1)?.let { tail ->
                keys.add("generated-tail:${tail.lowercase(Locale.US)}")
            }
        }
        return keys
    }

    /** リモート参照に対して保存済みセットと照合する候補キーを返す。 */
    fun savedLookupKeys(ref: RemoteRef): Set<String> = savedMatchKeys(ref.date, ref.name)

    /** file:// や content:// URI から末尾のファイル名を取り出す。 */
    fun extractFileNameFromUri(uriString: String?): String? {
        if (uriString.isNullOrBlank()) return null
        val cleaned = stripQueryAndFragment(uriString)
        val decoded = decode(cleaned)
        val tail = decoded.substringAfterLast('/').substringAfterLast(':').trim()
        return tail.takeIf { it.isNotEmpty() && '.' in it }
    }

    fun stripQueryAndFragment(uriString: String): String =
        uriString.substringBefore('?').substringBefore('#')

    private fun decode(value: String): String = try {
        URLDecoder.decode(value, "UTF-8")
    } catch (_: Exception) {
        value
    }
}
