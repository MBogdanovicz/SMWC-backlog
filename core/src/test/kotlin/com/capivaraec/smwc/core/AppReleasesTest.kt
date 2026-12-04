package com.capivaraec.smwc.core

import com.capivaraec.smwc.core.update.AppRelease
import com.capivaraec.smwc.core.update.AppReleaseClient
import com.capivaraec.smwc.core.update.AppVersion
import com.capivaraec.smwc.core.update.ReleaseCheckException
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppReleasesTest {
    private val releaseBody = """
        {"tag_name":"v0.11.0","html_url":"https://github.com/o/r/releases/tag/v0.11.0","draft":false,
         "assets":[
           {"name":"notes.txt","size":10,"browser_download_url":"https://example.com/notes.txt"},
           {"name":"smwc-backlog-v0.11.0.apk","size":4184414,
            "digest":"sha256:47695BE8b7634e732f963e83d125550a7a6edb742f7a940f25e5b0b876967b1e",
            "browser_download_url":"https://github.com/o/r/releases/download/v0.11.0/smwc-backlog-v0.11.0.apk"}
         ]}
    """.trimIndent()

    @Test
    fun parsesVersions() {
        assertEquals(AppVersion(1, 2, 3), AppVersion.parse("v1.2.3"))
        assertEquals(AppVersion(0, 11, 0), AppVersion.parse("0.11.0-debug"))
        assertNull(AppVersion.parse("latest"))
        assertTrue(AppVersion(0, 11, 0) > AppVersion(0, 9, 9))
        assertTrue(AppVersion(1, 0, 0) > AppVersion(0, 99, 99))
        assertEquals(0, AppVersion(1, 2, 3).compareTo(AppVersion.parse("1.2.3")!!))
    }

    @Test
    fun readsTheLatestReleaseAndItsApk() = runTest {
        val urls = mutableListOf<Url>()
        val client = AppReleaseClient(HttpClient(MockEngine { urls += it.url; respond(releaseBody) }), repository = "o/r")

        val release: AppRelease = client.latest()

        assertEquals("/repos/o/r/releases/latest", urls.single().encodedPath)
        assertEquals(AppVersion(0, 11, 0), release.version)
        assertEquals("https://github.com/o/r/releases/tag/v0.11.0", release.pageUrl)
        val apk = release.apk!!
        assertEquals("smwc-backlog-v0.11.0.apk", apk.name)
        assertEquals(4184414, apk.size)
        assertEquals("47695be8b7634e732f963e83d125550a7a6edb742f7a940f25e5b0b876967b1e", apk.sha256)
    }

    @Test
    fun aReleaseWithoutAnApkHasNone() {
        val release = AppReleaseClient.parseRelease("""{"tag_name":"v1.0.0","assets":[]}""", repository = "o/r")
        assertNull(release.apk)
        assertEquals("https://github.com/o/r/releases/tag/v1.0.0", release.pageUrl)
    }

    @Test
    fun reportsMissingReleasesAndRateLimits() = runTest {
        for ((status, message) in listOf(HttpStatusCode.NotFound to "No release", HttpStatusCode.Forbidden to "limiting")) {
            val client = AppReleaseClient(HttpClient(MockEngine { respond("{}", status) }))
            val error = assertFailsWith<ReleaseCheckException> { client.latest() }
            assertTrue(message in error.message!!, error.message)
        }
    }
}
