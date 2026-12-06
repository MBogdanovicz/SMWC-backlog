package com.capivaraec.smwc.core.api

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

/** Where [PendingUpdates] keeps what it learned: hack id → id of the version it replaces (null: none). */
interface PreviousVersionStore {
    suspend fun read(): Map<Long, Long?>
    suspend fun write(items: Map<Long, Long?>)
}

/**
 * Tells a new version of a hack (an update) from a first submission among the hacks waiting for
 * moderation. The list API does not say, so each hack's details are fetched once; the answer
 * never changes for a file, so it is kept in [store] and later lists need no requests for it.
 */
class PendingUpdates(
    private val client: SmwcClient,
    private val store: PreviousVersionStore,
) {
    private val mutex = Mutex()
    private var known: MutableMap<Long, Long?>? = null

    /** What is already known, without any request. */
    suspend fun known(): Map<Long, Long?> = mutex.withLock { loaded().toMap() }

    /** The id of the version [hackId] replaces, or null for a first submission; fetches the details when unknown. */
    suspend fun previousVersionOf(hackId: Long): Long? {
        mutex.withLock { loaded().let { if (hackId in it) return it[hackId] } }
        val previous = client.getHack(hackId).previousVersionId
        mutex.withLock {
            val map = loaded()
            map[hackId] = previous
            // Old submissions leave the waiting list; keep only the newest ones.
            if (map.size > MAX_ENTRIES) map.keys.sorted().take(map.size - MAX_ENTRIES).forEach(map::remove)
            store.write(map.toMap())
        }
        return previous
    }

    private suspend fun loaded(): MutableMap<Long, Long?> =
        known ?: runCatching { store.read() }.getOrDefault(emptyMap()).toMutableMap().also { known = it }

    companion object {
        private const val MAX_ENTRIES = 500
        private val json = Json

        fun toJson(items: Map<Long, Long?>): String =
            JsonObject(items.entries.associate { (id, previous) -> id.toString() to (previous?.let(::JsonPrimitive) ?: JsonNull) }).toString()

        fun fromJson(text: String): Map<Long, Long?> =
            json.parseToJsonElement(text).jsonObject.entries.mapNotNull { (key, value) ->
                val id = key.toLongOrNull() ?: return@mapNotNull null
                id to (value as? JsonPrimitive)?.takeUnless { it is JsonNull }?.let { it.longOrNull ?: it.contentOrNull?.toLongOrNull() }
            }.toMap()
    }
}
