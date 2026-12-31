package com.camoron.data.billing

import com.camoron.domain.model.PlusOwnership
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64

class PlusPurchasesTest {

    private fun purchase(state: PurchaseFacts.State, product: String = PLUS_PRODUCT_ID, json: String = "{}", signature: String = "") =
        PurchaseFacts(listOf(product), state, json, signature)

    @Test
    fun `a paid plus purchase owns plus`() {
        assertThat(plusOwnership(listOf(purchase(PurchaseFacts.State.PURCHASED)), licenseKey = ""))
            .isEqualTo(PlusOwnership.OWNED)
    }

    @Test
    fun `a pending payment doesn't unlock yet`() {
        assertThat(plusOwnership(listOf(purchase(PurchaseFacts.State.PENDING)), licenseKey = ""))
            .isEqualTo(PlusOwnership.PENDING)
    }

    @Test
    fun `other products and no purchases leave plus unowned`() {
        assertThat(plusOwnership(listOf(purchase(PurchaseFacts.State.PURCHASED, product = "something_else")), "")).isEqualTo(PlusOwnership.NOT_OWNED)
        assertThat(plusOwnership(emptyList(), "")).isEqualTo(PlusOwnership.NOT_OWNED)
    }

    @Test
    fun `a full query from play can take plus away, an update can't`() {
        assertThat(nextOwnership(PlusOwnership.OWNED, PlusOwnership.NOT_OWNED, fullQuery = true)).isEqualTo(PlusOwnership.NOT_OWNED)
        assertThat(nextOwnership(PlusOwnership.OWNED, PlusOwnership.NOT_OWNED, fullQuery = false)).isEqualTo(PlusOwnership.OWNED)
        assertThat(nextOwnership(PlusOwnership.PENDING, PlusOwnership.OWNED, fullQuery = false)).isEqualTo(PlusOwnership.OWNED)
    }

    @Test
    fun `with a licence key only purchases signed by play count`() {
        val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val publicKey = Base64.getEncoder().encodeToString(keys.public.encoded)
        val json = """{"productId":"camoron_plus","purchaseState":0}"""
        val signature = Base64.getEncoder().encodeToString(
            Signature.getInstance("SHA1withRSA").run {
                initSign(keys.private)
                update(json.toByteArray())
                sign()
            },
        )

        assertThat(plusOwnership(listOf(purchase(PurchaseFacts.State.PURCHASED, json = json, signature = signature)), publicKey))
            .isEqualTo(PlusOwnership.OWNED)
        assertThat(plusOwnership(listOf(purchase(PurchaseFacts.State.PURCHASED, json = json.replace('0', '1'), signature = signature)), publicKey))
            .isEqualTo(PlusOwnership.NOT_OWNED)
        assertThat(plusOwnership(listOf(purchase(PurchaseFacts.State.PURCHASED, json = json, signature = "")), publicKey))
            .isEqualTo(PlusOwnership.NOT_OWNED)
    }
}
