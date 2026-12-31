package com.camoron.data.billing

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.Serializer
import com.camoron.domain.model.PlusOwnership
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.InputStream
import java.io.OutputStream

/**
 * The last ownership Play reported, so Plus stays unlocked offline or when Play can't be reached.
 * Rechecked with Play on every start and return to the app.
 */
@Serializable
internal data class StoredPurchase(val ownership: PlusOwnership = PlusOwnership.NOT_OWNED)

internal object StoredPurchaseSerializer : Serializer<StoredPurchase> {
    private val json = Json { ignoreUnknownKeys = true }

    override val defaultValue = StoredPurchase()

    override suspend fun readFrom(input: InputStream): StoredPurchase = try {
        json.decodeFromString(StoredPurchase.serializer(), input.readBytes().decodeToString())
    } catch (e: SerializationException) {
        throw CorruptionException("Unreadable purchase record", e)
    } catch (e: IllegalArgumentException) {
        throw CorruptionException("Unreadable purchase record", e)
    }

    override suspend fun writeTo(t: StoredPurchase, output: OutputStream) {
        output.write(json.encodeToString(StoredPurchase.serializer(), t).encodeToByteArray())
    }
}
