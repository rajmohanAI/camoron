package com.camoron.data.settings

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.Serializer
import com.camoron.domain.repository.TrialRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.InputStream
import java.io.OutputStream
import javax.inject.Inject

/** When the free trial started. Stored on-device only, like the rest of the app's data. */
@Serializable
internal data class StoredTrial(val startedAtMillis: Long? = null)

internal object StoredTrialSerializer : Serializer<StoredTrial> {
    private val json = Json { ignoreUnknownKeys = true }

    override val defaultValue = StoredTrial()

    override suspend fun readFrom(input: InputStream): StoredTrial = try {
        json.decodeFromString(StoredTrial.serializer(), input.readBytes().decodeToString())
    } catch (e: SerializationException) {
        throw CorruptionException("Unreadable trial record", e)
    }

    override suspend fun writeTo(t: StoredTrial, output: OutputStream) {
        output.write(json.encodeToString(StoredTrial.serializer(), t).encodeToByteArray())
    }
}

internal class DataStoreTrialRepository @Inject constructor(
    private val store: DataStore<StoredTrial>,
) : TrialRepository {

    override val trialStartedAtMillis: Flow<Long> = flow {
        // The first read starts the trial; later reads keep the first start.
        store.updateData { if (it.startedAtMillis == null) it.copy(startedAtMillis = System.currentTimeMillis()) else it }
        emitAll(store.data.mapNotNull { it.startedAtMillis })
    }
}
