package io.ingreio.forvalte

import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

data class HttpReply(val status: Int, val body: String, val requestId: String = "")

/** HTTP seam. The default uses `java.net.http`; on Android (which lacks it) pass one backed by OkHttp or similar. */
fun interface Transport {
    fun send(method: String, url: String, headers: Map<String, String>, body: String?): HttpReply
}

class JdkTransport(private val http: HttpClient = HttpClient.newHttpClient()) : Transport {
    override fun send(method: String, url: String, headers: Map<String, String>, body: String?): HttpReply {
        val b = HttpRequest.newBuilder(URI.create(url))
        headers.forEach { (k, v) -> b.header(k, v) }
        b.method(method, if (body == null) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofString(body))
        val r = http.send(b.build(), HttpResponse.BodyHandlers.ofString())
        return HttpReply(r.statusCode(), r.body(), r.headers().firstValue("x-request-id").orElse(""))
    }
}

/**
 * Thin client for one customer. Authenticate with a server key, or with an app's publishable key plus
 * the signed-in user's [userToken] (sent as `X-Forvalte-User-Token`). Calls block.
 */
class ForvalteClient(
    baseUrl: String, private val apiKey: String, val customerId: String,
    private val userToken: String? = null, private val transport: Transport = JdkTransport(),
) : ForvalteBackend {
    private val base = baseUrl.trimEnd('/')
    private val customer = "$base/v1/customers/${escape(customerId)}"

    fun offerings(): JsonObject = call("GET", "$base/v1/offerings")
    /** Records or updates this customer at signup, login, or backfill. Omitted (`null`) fields preserve stored values; `""` clears them. */
    fun identify(name: String? = null, email: String? = null): JsonObject =
        call("PUT", customer, buildJsonObject { name?.let { put("name", it) }; email?.let { put("email", it) } })
    override fun entitlement() = Entitlement(call("GET", "$customer/entitlement"))
    fun checkout(offeringId: String, quantity: Int? = null, email: String? = null, provider: String? = null): JsonObject =
        call("POST", "$customer/checkout", buildJsonObject {
            put("offeringId", offeringId); quantity?.let { put("quantity", it) }; email?.let { put("email", it) }; provider?.let { put("provider", it) }
        }, UUID.randomUUID().toString())
    fun portal(): JsonObject = call("POST", "$customer/portal", JsonObject(emptyMap()), UUID.randomUUID().toString())

    override fun purchaseContext(offeringId: String, quantity: Int?): PurchaseContext {
        val r = call("POST", "$customer/purchase-contexts", buildJsonObject {
            put("offeringId", offeringId); put("provider", "google"); quantity?.let { put("quantity", it) }
        }, UUID.randomUUID().toString())
        fun s(k: String) = r[k]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull
        val rep = r["replacement"]?.takeIf { it !is JsonNull }?.jsonObject
        return PurchaseContext(
            s("provider") ?: "google", s("id")!!, s("productId")!!, s("appAccountToken")!!, s("basePlanId"), s("offerId"),
            r["capacity"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.int,
            rep?.let { GoogleReplacement(it["oldPurchaseToken"]!!.jsonPrimitive.content, it["replacementMode"]!!.jsonPrimitive.content) },
        )
    }

    override fun submitPurchase(purchaseContextId: String?, evidence: Evidence) =
        Entitlement(call("POST", "$customer/purchases", buildJsonObject {
            purchaseContextId?.let { put("purchaseContextId", it) }; put("evidence", evidenceJson(evidence))
        }, evidenceKey(evidence)).getValue("entitlement").jsonObject)

    override fun submitRestore(evidence: Evidence) =
        Entitlement(call("POST", "$customer/restores", buildJsonObject { put("evidence", evidenceJson(evidence)) }, evidenceKey(evidence))
            .getValue("entitlement").jsonObject)

    /** Public: the app's license verification keys, for [LicenseVerifier]. */
    fun licenseKeys(app: String): List<PublicKeyEntry> =
        call("GET", "$base/v1/apps/${escape(app)}/license-keys", auth = false).getValue("keys").let {
            (it as kotlinx.serialization.json.JsonArray).map { k ->
                PublicKeyEntry(k.jsonObject.getValue("keyId").jsonPrimitive.content, k.jsonObject.getValue("publicKey").jsonPrimitive.content)
            }
        }

    /** Public: trades a license key for a freshly signed license. */
    fun refreshLicense(app: String, licenseKey: String): JsonObject =
        call("POST", "$base/v1/apps/${escape(app)}/licenses/refresh", buildJsonObject { put("licenseKey", licenseKey) }, auth = false)

    private fun call(method: String, url: String, body: JsonObject? = null, idempotencyKey: String? = null, auth: Boolean = true): JsonObject {
        val headers = mutableMapOf("Accept" to "application/json")
        if (auth) {
            headers["Authorization"] = "Bearer $apiKey"
            userToken?.let { headers["X-Forvalte-User-Token"] = it }
        }
        idempotencyKey?.let { headers["Idempotency-Key"] = it }
        if (body != null) headers["Content-Type"] = "application/json"
        val r = try { transport.send(method, url, headers, body?.toString()) } catch (e: IOException) { throw ForvalteError.network(e) }
        val json = runCatching { Json.parseToJsonElement(r.body) }.getOrNull()
        if (r.status in 200..299) return (json as? JsonObject) ?: throw ForvalteError(r.status, "decode_error", "response is not a JSON object", r.requestId)
        val e = (json as? JsonObject)?.get("error") as? JsonObject
        fun s(k: String) = e?.get(k)?.jsonPrimitive?.contentOrNull
        throw ForvalteError(
            r.status, s("code") ?: "http_${r.status}", s("message") ?: r.body.ifEmpty { "HTTP ${r.status}" },
            s("requestId") ?: r.requestId, s("nextAction") ?: if (r.status == 503) "retry" else null,
        )
    }

    private fun evidenceJson(ev: Evidence): JsonElement = buildJsonObject {
        put("provider", ev.provider); put(if (ev.provider == "apple") "signedTransaction" else "purchaseToken", ev.proof)
    }

    /** Same evidence always yields the same key, so a retried submit is replayed rather than re-run. */
    private fun evidenceKey(ev: Evidence) =
        "${ev.provider}:" + MessageDigest.getInstance("SHA-256").digest(ev.proof.toByteArray()).joinToString("") { "%02x".format(it) }

    private companion object {
        fun escape(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    }
}
