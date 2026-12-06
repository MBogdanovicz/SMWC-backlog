package com.capivaraec.smwc.app.data

import com.capivaraec.smwc.core.api.PendingUpdates
import com.capivaraec.smwc.core.api.PreviousVersionStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Keeps which waiting hacks are updates in `previous_versions.json`; it can be rebuilt, so it lives in the cache. */
class FilePreviousVersionStore(dir: File) : PreviousVersionStore {
    private val file = File(dir, "previous_versions.json")

    override suspend fun read(): Map<Long, Long?> = withContext(Dispatchers.IO) {
        if (file.exists()) runCatching { PendingUpdates.fromJson(file.readText()) }.getOrDefault(emptyMap()) else emptyMap()
    }

    override suspend fun write(items: Map<Long, Long?>) = withContext(Dispatchers.IO) {
        file.writeText(PendingUpdates.toJson(items))
    }
}
