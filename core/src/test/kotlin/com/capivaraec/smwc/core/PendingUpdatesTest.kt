package com.capivaraec.smwc.core

import com.capivaraec.smwc.core.api.PendingUpdates
import com.capivaraec.smwc.core.api.PreviousVersionStore
import com.capivaraec.smwc.core.api.RateLimiter
import com.capivaraec.smwc.core.api.SmwcClient
import com.capivaraec.smwc.core.api.SmwcParser
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PendingUpdatesTest {
    // An update waiting for moderation lists the accepted version after itself.
    private val update = """{"id":43964,"name":"Legacy","moderated":false,
        "versions":[{"id":43964,"name":"Legacy","obsolete":false},{"id":43939,"name":"Legacy","obsolete":false}]}"""
    private val firstSubmission = """{"id":43754,"name":"Die.bps","moderated":false,"versions":[{"id":43754,"obsolete":false}]}"""

    @Test
    fun parserFindsTheVersionBefore() {
        val detail = SmwcParser.parseHackDetail(update)
        assertEquals(43939, detail.previousVersionId)
        assertTrue(detail.isPendingUpdate)

        val first = SmwcParser.parseHackDetail(firstSubmission)
        assertNull(first.previousVersionId)
        assertFalse(first.isPendingUpdate)

        // Several older versions: the newest of them.
        val third = """{"id":43372,"name":"D","versions":[{"id":43372},{"id":42495},{"id":42366,"obsolete":true}]}"""
        assertEquals(42495, SmwcParser.parseHackDetail(third).previousVersionId)
    }

    @Test
    fun fetchesEachHackOnceAndRemembersIt() = runTest {
        var requests = 0
        val client = SmwcClient(
            HttpClient(MockEngine { request ->
                requests++
                respond(if (request.url.parameters["id"] == "43964") update else firstSubmission)
            }),
            RateLimiter(0),
        )
        val store = MemoryStore()
        val updates = PendingUpdates(client, store)

        assertEquals(43939, updates.previousVersionOf(43964))
        assertNull(updates.previousVersionOf(43754))
        assertNull(updates.previousVersionOf(43754))
        assertEquals(2, requests)
        assertEquals(mapOf(43964L to 43939L, 43754L to null), store.items)

        // A new instance (next app start) reads the store and needs no request.
        val restarted = PendingUpdates(client, store)
        assertEquals(mapOf(43964L to 43939L, 43754L to null), restarted.known())
        assertEquals(43939, restarted.previousVersionOf(43964))
        assertEquals(2, requests)
    }

    @Test
    fun jsonRoundTrip() {
        val items = mapOf(43964L to 43939L, 43754L to null)
        assertEquals(items, PendingUpdates.fromJson(PendingUpdates.toJson(items)))
    }

    private class MemoryStore : PreviousVersionStore {
        var items: Map<Long, Long?> = emptyMap()
        override suspend fun read() = items
        override suspend fun write(items: Map<Long, Long?>) {
            this.items = items
        }
    }
}
