package com.capivaraec.smwc.core.update

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/** A release version, `major.minor.patch`, as in the release tags (v1.2.3). */
data class AppVersion(val major: Int, val minor: Int, val patch: Int) : Comparable<AppVersion> {
    override fun compareTo(other: AppVersion): Int =
        compareValuesBy(this, other, AppVersion::major, AppVersion::minor, AppVersion::patch)

    override fun toString() = "$major.$minor.$patch"

    companion object {
        private val PATTERN = Regex("""^v?(\d+)\.(\d+)\.(\d+)""")

        /** Reads "1.2.3", "v1.2.3" or "1.2.3-debug"; null for anything else. */
        fun parse(text: String): AppVersion? = PATTERN.find(text.trim())?.destructured?.let { (major, minor, patch) ->
            AppVersion(major.toInt(), minor.toInt(), patch.toInt())
        }
    }
}

/** A file attached to a release. [sha256] is the hex digest GitHub computed, when it gives one. */
data class ReleaseAsset(val name: String, val downloadUrl: String, val size: Long, val sha256: String?)

/** A published release: its version, its page on GitHub and its APK, if it has one. */
data class AppRelease(val tag: String, val version: AppVersion, val pageUrl: String, val apk: ReleaseAsset?)

class ReleaseCheckException(message: String) : Exception(message)

/**
 * Reads the app's releases from GitHub (https://docs.github.com/rest/releases/releases), as
 * published by .github/workflows/release.yml. No account is needed: the repository is public,
 * and 60 requests an hour per IP is plenty for a manual check.
 */
class AppReleaseClient(
    private val http: HttpClient,
    private val repository: String = DEFAULT_REPOSITORY,
    private val apiUrl: String = "https://api.github.com",
) {
    /** The latest release (GitHub leaves out drafts and pre-releases). */
    suspend fun latest(): AppRelease {
        val response = http.get("$apiUrl/repos/$repository/releases/latest") {
            header("Accept", "application/vnd.github+json")
            header("X-GitHub-Api-Version", "2022-11-28")
        }
        when (response.status.value) {
            in 200..299 -> return parseRelease(response.bodyAsText(), repository)
            404 -> throw ReleaseCheckException("No release has been published yet")
            403, 429 -> throw ReleaseCheckException("GitHub is limiting requests; try again later")
            else -> throw ReleaseCheckException("GitHub returned HTTP ${response.status.value}")
        }
    }

    companion object {
        const val DEFAULT_REPOSITORY = "MBogdanovicz/SMWC-backlog"
        private val json = Json { ignoreUnknownKeys = true }

        fun parseRelease(body: String, repository: String = DEFAULT_REPOSITORY): AppRelease {
            val release = json.parseToJsonElement(body).jsonObject
            val tag = release.string("tag_name") ?: throw ReleaseCheckException("The release has no tag")
            val version = AppVersion.parse(tag) ?: throw ReleaseCheckException("Unexpected release tag \"$tag\"")
            val apk = release["assets"]?.jsonArray.orEmpty()
                .map { it.jsonObject }
                .filter { it.string("name")?.endsWith(".apk", ignoreCase = true) == true }
                .mapNotNull { asset ->
                    val url = asset.string("browser_download_url") ?: return@mapNotNull null
                    ReleaseAsset(
                        name = asset.string("name")!!,
                        downloadUrl = url,
                        size = asset["size"]?.jsonPrimitive?.longOrNull ?: -1,
                        sha256 = asset.string("digest")?.takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:")?.lowercase(),
                    )
                }
                .firstOrNull()
            return AppRelease(
                tag = tag,
                version = version,
                pageUrl = release.string("html_url") ?: "https://github.com/$repository/releases/tag/$tag",
                apk = apk,
            )
        }

        private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
    }
}
