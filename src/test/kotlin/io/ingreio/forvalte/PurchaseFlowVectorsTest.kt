package io.ingreio.forvalte

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private fun JsonObject.s(k: String) = this[k]?.jsonPrimitive?.contentOrNull
private fun JsonObject.i(k: String) = this[k]?.jsonPrimitive?.int

private fun tx(o: JsonObject): StoreTransaction {
    val ev = o["evidence"]!!.jsonObject
    return StoreTransaction(o.s("finishToken")!!, Evidence(ev.s("provider")!!, ev.s("signedTransaction") ?: ev.s("purchaseToken")!!))
}

private fun error(sub: JsonObject) = ForvalteError(
    sub.i("status")!!, sub.s("code") ?: "http_${sub.i("status")}", "m", "req", sub.s("nextAction"),
)

private class FakeBackend(val ctx: PurchaseContext?, val submits: List<JsonObject>) : ForvalteBackend {
    var submitCalls = 0; var entitlementCalls = 0; var sentContextId: String? = "unset"
    override fun purchaseContext(offeringId: String, quantity: Int?) = ctx!!
    private fun next(): Entitlement {
        val sub = submits[submitCalls++]
        if (sub.i("status") == 200) return Entitlement(JsonObject(emptyMap()))
        throw error(sub)
    }
    override fun submitPurchase(purchaseContextId: String?, evidence: Evidence): Entitlement { sentContextId = purchaseContextId; return next() }
    override fun submitRestore(evidence: Evidence) = next()
    override fun entitlement(): Entitlement { entitlementCalls++; return Entitlement(JsonObject(emptyMap())) }
}

private class FakePlay(val steps: List<JsonObject>, val restored: List<StoreTransaction> = emptyList()) : PlayStore {
    class Call(val productId: String, val basePlanId: String?, val offerId: String?, val token: String, val old: String?, val mode: String?)
    val calls = mutableListOf<Call>(); val finished = mutableListOf<String>()
    override fun purchase(productId: String, basePlanId: String?, offerId: String?, appAccountToken: String, oldPurchaseToken: String?, replacementMode: String?): PlayResult {
        calls += Call(productId, basePlanId, offerId, appAccountToken, oldPurchaseToken, replacementMode)
        val st = steps[calls.size - 1]
        return when (st.s("result")) {
            "purchased" -> PlayResult.Purchased(tx(st))
            "cancelled" -> PlayResult.Cancelled
            "pending" -> PlayResult.Pending
            "offer_unavailable" -> PlayResult.OfferUnavailable(st.s("message")!!)
            else -> PlayResult.Failed("x")
        }
    }
    override fun restore() = restored
    override fun finish(finishToken: String) { finished += finishToken }
    override fun manageSubscriptions() {}
}

private fun kind(o: FlowOutcome) = when (o) {
    is FlowOutcome.Verified -> "verified"; FlowOutcome.Cancelled -> "cancelled"; FlowOutcome.Pending -> "pending"
    is FlowOutcome.Refused -> "refused"; is FlowOutcome.Retryable -> "retryable"; is FlowOutcome.StoreError -> "store_error"
}

class PurchaseFlowVectorsTest {
    private val vectors = Json.parseToJsonElement(File("testdata/flow-vectors.json").readText()).jsonObject

    @Test fun googleBuyRows() {
        val cases = vectors["buy_cases"]!!.jsonArray.map { it.jsonObject }
            .filter { it["context"]!!.jsonObject.s("provider") == "google" }
        assertEquals(5, cases.size, "expected the google rows, got ${cases.size}")
        for (c in cases) {
            val name = c.s("name")!!; val x = c["context"]!!.jsonObject; val exp = c["expect"]!!.jsonObject
            val rep = x["replacement"]?.jsonObject?.let { GoogleReplacement(it.s("oldPurchaseToken")!!, it.s("replacementMode")!!) }
            val ctx = PurchaseContext("google", x.s("id")!!, x.s("productId")!!, x.s("appAccountToken")!!, x.s("basePlanId"), x.s("offerId"), x.i("capacity"), rep)
            val play = FakePlay(c["storeSteps"]!!.jsonArray.map { it.jsonObject })
            val backend = FakeBackend(ctx, listOfNotNull(c["serverSubmit"]?.jsonObject))
            val out = PurchaseFlow(play, backend).buy(c.s("offeringId")!!, c.i("seats"))

            assertEquals(exp.s("outcome"), kind(out), name)
            assertEquals(exp["finishCalled"]!!.jsonPrimitive.content.toBoolean(), play.finished.isNotEmpty(), name)
            exp.s("finishedToken")?.let { assertEquals(listOf(it), play.finished, name) }
            assertEquals(exp.i("storePurchaseCalls"), play.calls.size, name)
            assertEquals(exp.i("submitCalls"), backend.submitCalls, name)
            exp.s("code")?.let { code ->
                val err = (out as? FlowOutcome.Refused)?.error ?: (out as FlowOutcome.Retryable).error
                assertEquals(code, err.code, name)
            }
            exp["purchaseContextIdSent"]?.let { assertNull(backend.sentContextId, name) }
            exp["secondAttemptOfferIdPresent"]?.let {
                assertNull(play.calls[1].offerId, name); assertEquals(exp.s("secondAttemptBasePlanId"), play.calls[1].basePlanId, name)
            }
            exp["expectedReplacement"]?.jsonObject?.let { r ->
                for (call in play.calls) { assertEquals(r.s("oldPurchaseToken"), call.old, name); assertEquals(r.s("replacementMode"), call.mode, name) }
            }
            assertEquals(ctx.appAccountToken, play.calls[0].token, name)
            if (out is FlowOutcome.Refused) assertEquals(play.finished.isNotEmpty(), out.finished, name)
        }
    }

    @Test fun drainRows() {
        for (c in vectors["restore_drain_cases"]!!.jsonArray.map { it.jsonObject }) {
            val txs = c["transactions"]!!.jsonArray.map { it.jsonObject }
            val play = FakePlay(emptyList(), txs.map(::tx))
            val backend = FakeBackend(null, txs.map { it["serverSubmit"]!!.jsonObject })
            val out = PurchaseFlow(play, backend).restore()
            val exp = c["expect"]!!.jsonObject
            assertEquals(exp["outcomes"]!!.jsonArray.map { it.jsonPrimitive.content }, out.results.map(::kind), c.s("name"))
            assertEquals(exp["finishedTokens"]!!.jsonArray.map { it.jsonPrimitive.content }, play.finished, c.s("name"))
            assertEquals(exp.i("entitlementCalls"), backend.entitlementCalls, c.s("name"))
            assertTrue(out.entitlement.isSuccess)
        }
    }

    @Test fun contextFailureNeverTouchesPlay() {
        val play = FakePlay(emptyList())
        val backend = object : ForvalteBackend {
            override fun purchaseContext(offeringId: String, quantity: Int?): PurchaseContext = throw ForvalteError(503, "storage_unavailable", "x")
            override fun submitPurchase(purchaseContextId: String?, evidence: Evidence) = error("unused")
            override fun submitRestore(evidence: Evidence) = error("unused")
            override fun entitlement() = error("unused")
        }
        assertIs<FlowOutcome.Retryable>(PurchaseFlow(play, backend).buy("o"))
        assertEquals(0, play.calls.size)
    }
}
