package io.ingreio.forvalte

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Server error. Codes and next actions are open strings: unknown values pass through. */
class ForvalteError(
    val status: Int, val code: String, message: String, val requestId: String = "", val nextAction: String? = null,
) : RuntimeException("forvalte $status ($code): $message") {
    /** Permanent refusal of an already-verified store purchase: the store transaction may be finished. */
    val shouldFinish get() = code in finishCodes
    val isRetryable get() = status == 0 || status == 503 || code == "provider_unavailable" || code == "storage_unavailable"

    companion object {
        private val finishCodes = setOf("purchase_owned_by_another_customer", "purchase_unbound", "purchase_not_eligible")
        fun network(cause: Throwable) = ForvalteError(0, "network_error", cause.message ?: cause.toString(), nextAction = "retry")
    }
}

/** Entitlement response. [raw] holds every field the server sent. */
data class Entitlement(val raw: JsonObject) {
    val plan get() = raw["plan"]?.jsonPrimitive?.content
    val status get() = raw["status"]?.jsonPrimitive?.content
}

data class GoogleReplacement(val oldPurchaseToken: String, val replacementMode: String) {
    override fun toString() = "GoogleReplacement([REDACTED], $replacementMode)"
}

/** What `POST /purchase-contexts` returned. Apple fields: [id] is sent back on submit. Google: [basePlanId], [offerId], [replacement]. */
data class PurchaseContext(
    val provider: String, val id: String, val productId: String, val appAccountToken: String,
    val basePlanId: String? = null, val offerId: String? = null, val capacity: Int? = null,
    val replacement: GoogleReplacement? = null,
)

/** Store proof for the server: an Apple signed transaction or a Google purchase token. */
data class Evidence(val provider: String, val proof: String) {
    override fun toString() = "Evidence($provider, [REDACTED])"
}

/** [finishToken] is what the store needs to acknowledge or consume the purchase. */
data class StoreTransaction(val finishToken: String, val evidence: Evidence) {
    override fun toString() = "StoreTransaction([REDACTED], $evidence)"
}

sealed interface PlayResult {
    data class Purchased(val transaction: StoreTransaction) : PlayResult
    data object Cancelled : PlayResult
    data object Pending : PlayResult
    /** The offer is missing or the buyer is ineligible for it; the base plan may still be bought. */
    data class OfferUnavailable(val message: String) : PlayResult
    data class Failed(val message: String) : PlayResult
}

/** Google Play Billing, supplied by the app. Methods block: call them off the main thread. */
interface PlayStore {
    fun purchase(
        productId: String, basePlanId: String?, offerId: String?, appAccountToken: String,
        oldPurchaseToken: String?, replacementMode: String?,
    ): PlayResult
    /** Purchases Play still reports as owned or unacknowledged. */
    fun restore(): List<StoreTransaction>
    /** Acknowledge a purchase. Only called after the server verified it or refused it permanently. */
    fun finish(finishToken: String)
    fun manageSubscriptions()
}

/** The Forvalte calls the purchase flow needs; [ForvalteClient] implements it. */
interface ForvalteBackend {
    fun purchaseContext(offeringId: String, quantity: Int?): PurchaseContext
    fun submitPurchase(purchaseContextId: String?, evidence: Evidence): Entitlement
    fun submitRestore(evidence: Evidence): Entitlement
    fun entitlement(): Entitlement
}
