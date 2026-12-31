package io.greycode.vos.host

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * Pure Kotlin GitHub Releases parser & version comparator (no Android classes so it can be unit tested).
 *
 * Adapted from Droidmony's Release.kt: ignores drafts/prereleases and refuses any URL outside
 * `https://github.com/GreyCodeNetwork/VOS/releases/`.
 */
object ReleaseCheck {
    const val REPO_URL = "https://github.com/GreyCodeNetwork/VOS"
    const val API_URL = "https://api.github.com/repos/GreyCodeNetwork/VOS/releases?per_page=15"

    data class Version(val major: Int, val minor: Int, val patch: Int) : Comparable<Version> {
        override fun compareTo(other: Version): Int {
            if (major != other.major) return major.compareTo(other.major)
            if (minor != other.minor) return minor.compareTo(other.minor)
            return patch.compareTo(other.patch)
        }

        override fun toString(): String = "$major.$minor.$patch"

        companion object {
            private val RE = Regex("""v?(\d{1,6})\.(\d{1,6})\.(\d{1,6})""")
            fun parse(raw: String): Version? {
                val head = raw.trim().substringBefore(' ').substringBefore('-')
                val m = RE.matchEntire(head) ?: return null
                return Version(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt())
            }
        }
    }

    data class Release(
        val version: Version,
        val tag: String,
        val body: String,
        val pageUrl: String,
        val apkUrl: String?,
        val apkSizeBytes: Long,
    )

    private val json = Json { ignoreUnknownKeys = true }

    /** Parses GitHub's `/releases` array, newest first. Drafts, prereleases, and foreign URLs are skipped. */
    fun parseReleases(rawJson: String): List<Release> {
        val arr = json.parseToJsonElement(rawJson).jsonArray
        return arr.mapNotNull { el ->
            val obj = runCatching { el.jsonObject }.getOrNull() ?: return@mapNotNull null
            if (obj["draft"]?.jsonPrimitive?.booleanOrNull == true) return@mapNotNull null
            if (obj["prerelease"]?.jsonPrimitive?.booleanOrNull == true) return@mapNotNull null
            val tag = obj["tag_name"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val version = Version.parse(tag) ?: return@mapNotNull null
            val pageUrl = obj["html_url"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (!pageUrl.startsWith("$REPO_URL/releases/")) return@mapNotNull null
            val body = obj["body"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val apkAsset = obj["assets"]?.jsonArray?.mapNotNull { runCatching { it.jsonObject }.getOrNull() }
                ?.firstOrNull { a ->
                    val name = a["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val dl = a["browser_download_url"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    name.endsWith(".apk", ignoreCase = true) && dl.startsWith("$REPO_URL/releases/download/")
                }
            Release(
                version = version,
                tag = tag,
                body = body,
                pageUrl = pageUrl,
                apkUrl = apkAsset?.get("browser_download_url")?.jsonPrimitive?.contentOrNull,
                apkSizeBytes = apkAsset?.get("size")?.jsonPrimitive?.longOrNull ?: 0L,
            )
        }.sortedByDescending { it.version }
    }

    /** Releases strictly newer than [currentVersion], newest first. */
    fun newerThan(rawJson: String, currentVersion: String): List<Release> {
        val cur = Version.parse(currentVersion) ?: Version(0, 0, 0)
        return parseReleases(rawJson).filter { it.version > cur }
    }
}
