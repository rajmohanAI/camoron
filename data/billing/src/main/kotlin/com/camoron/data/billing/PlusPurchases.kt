package com.camoron.data.billing

import com.camoron.domain.model.PlusOwnership
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/** Camoron Plus's product id in Play Console (Monetise > In-app products). A one-time, non-consumable product. */
internal const val PLUS_PRODUCT_ID = "camoron_plus"

/** The parts of a Play purchase that decide ownership, kept apart from the Billing classes so they can be tested. */
internal data class PurchaseFacts(
    val products: List<String>,
    val state: State,
    val originalJson: String,
    val signature: String,
) {
    enum class State { PURCHASED, PENDING, OTHER }
}

/** Plus's ownership from the purchases Play reports, ignoring any whose signature doesn't check out. */
internal fun plusOwnership(purchases: List<PurchaseFacts>, licenseKey: String): PlusOwnership {
    val plus = purchases.filter { PLUS_PRODUCT_ID in it.products && PurchaseSignature.isValid(licenseKey, it.originalJson, it.signature) }
    return when {
        plus.any { it.state == PurchaseFacts.State.PURCHASED } -> PlusOwnership.OWNED
        plus.any { it.state == PurchaseFacts.State.PENDING } -> PlusOwnership.PENDING
        else -> PlusOwnership.NOT_OWNED
    }
}

/**
 * What to remember after Play reports purchases. A full query from Play is the truth (a refund takes Plus
 * away); a purchase update only lists what changed, so it can add ownership but never take it away.
 */
internal fun nextOwnership(stored: PlusOwnership, reported: PlusOwnership, fullQuery: Boolean): PlusOwnership =
    if (fullQuery) reported else maxOf(stored, reported)

/** Checks Play's signature on a purchase with the app's licence key. With no key set, every purchase passes. */
internal object PurchaseSignature {
    fun isValid(base64PublicKey: String, signedData: String, signature: String): Boolean {
        if (base64PublicKey.isBlank()) return true
        if (signature.isBlank()) return false
        return try {
            val key = KeyFactory.getInstance("RSA")
                .generatePublic(X509EncodedKeySpec(Base64.getMimeDecoder().decode(base64PublicKey)))
            Signature.getInstance("SHA1withRSA").run {
                initVerify(key)
                update(signedData.toByteArray(Charsets.UTF_8))
                verify(Base64.getMimeDecoder().decode(signature))
            }
        } catch (e: Exception) {
            // A malformed key or signature: treat the purchase as unverified.
            false
        }
    }
}
