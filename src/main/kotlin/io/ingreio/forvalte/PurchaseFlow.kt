package io.ingreio.forvalte

sealed interface FlowOutcome {
    data class Verified(val entitlement: Entitlement) : FlowOutcome
    data object Cancelled : FlowOutcome
    data object Pending : FlowOutcome
    /** The server said no. [finished] is true when the store purchase was acknowledged because the refusal is permanent. */
    data class Refused(val error: ForvalteError, val finished: Boolean) : FlowOutcome
    /** Nothing was finished: call [PurchaseFlow.restore] or [PurchaseFlow.drain] later. */
    data class Retryable(val error: ForvalteError) : FlowOutcome
    data class StoreError(val message: String) : FlowOutcome
}

data class DrainOutcome(val results: List<FlowOutcome>, val entitlement: Result<Entitlement>)

/** Drives a Google Play purchase through Forvalte. A purchase is acknowledged only after the server verifies it or refuses it permanently. */
class PurchaseFlow(private val play: PlayStore, private val backend: ForvalteBackend) {

    fun buy(offeringId: String, quantity: Int? = null): FlowOutcome {
        val ctx = try { backend.purchaseContext(offeringId, quantity) } catch (e: ForvalteError) { return refusedOrRetry(e) }
        var result = attempt(ctx)
        if (result is PlayResult.OfferUnavailable && ctx.offerId != null) result = attempt(ctx.copy(offerId = null))
        val tx = when (result) {
            is PlayResult.Purchased -> result.transaction
            PlayResult.Cancelled -> return FlowOutcome.Cancelled
            PlayResult.Pending -> return FlowOutcome.Pending
            is PlayResult.OfferUnavailable -> return FlowOutcome.StoreError(result.message)
            is PlayResult.Failed -> return FlowOutcome.StoreError(result.message)
        }
        val contextId = if (ctx.provider == "apple") ctx.id else null
        return settle(tx.finishToken) { backend.submitPurchase(contextId, tx.evidence) }
    }

    /** Re-submits every purchase Play still holds, then reads the entitlement once. */
    fun restore(): DrainOutcome = drain(play.restore())

    fun drain(transactions: List<StoreTransaction>): DrainOutcome {
        val results = transactions.map { tx -> settle(tx.finishToken) { backend.submitRestore(tx.evidence) } }
        return DrainOutcome(results, runCatching { backend.entitlement() })
    }

    private fun attempt(ctx: PurchaseContext) = play.purchase(
        ctx.productId, ctx.basePlanId, ctx.offerId, ctx.appAccountToken,
        ctx.replacement?.oldPurchaseToken, ctx.replacement?.replacementMode,
    )

    private fun settle(finishToken: String, submit: () -> Entitlement): FlowOutcome {
        val e = try {
            return FlowOutcome.Verified(submit()).also { finish(finishToken) }
        } catch (e: ForvalteError) { e }
        if (e.shouldFinish) { finish(finishToken); return FlowOutcome.Refused(e, true) }
        return refusedOrRetry(e)
    }

    private fun refusedOrRetry(e: ForvalteError) =
        if (e.isRetryable) FlowOutcome.Retryable(e) else FlowOutcome.Refused(e, false)

    private fun finish(token: String) { runCatching { play.finish(token) } }
}
