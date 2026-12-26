package io.ingreio.forvalte

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ForvalteClientTest {
    private class Rec(val method: String, val url: String, val headers: Map<String, String>, val body: String?)

    private fun client(reply: HttpReply, rec: MutableList<Rec>, token: String? = "ut_1", id: String = "c1") =
        ForvalteClient("https://f.test/", "pk_x", id, token) { m, u, h, b -> rec += Rec(m, u, h, b); reply }

    @Test fun headersAndEscaping() {
        val rec = mutableListOf<Rec>()
        client(HttpReply(200, """{"plan":"pro","status":"active"}"""), rec, id = "a/b c?d").entitlement().also { assertEquals("pro", it.plan) }
        assertEquals("https://f.test/v1/customers/a%2Fb%20c%3Fd/entitlement", rec[0].url)
        assertEquals("Bearer pk_x", rec[0].headers["Authorization"])
        assertEquals("ut_1", rec[0].headers["X-Forvalte-User-Token"])
        val bare = mutableListOf<Rec>()
        client(HttpReply(200, "{}"), bare, token = null).entitlement()
        assertNull(bare[0].headers["X-Forvalte-User-Token"])
    }

    @Test fun identifySendsPutAndPreservesOmittedFields() {
        val rec = mutableListOf<Rec>()
        val res = client(HttpReply(200, """{"id":"a/b c?d"}"""), rec, id = "a/b c?d").identify()
        assertEquals("a/b c?d", res["id"]?.jsonPrimitive?.content)
        assertEquals("PUT", rec[0].method)
        assertEquals("https://f.test/v1/customers/a%2Fb%20c%3Fd", rec[0].url)
        assertEquals("Bearer pk_x", rec[0].headers["Authorization"])
        assertEquals("ut_1", rec[0].headers["X-Forvalte-User-Token"])
        assertNull(rec[0].headers["Idempotency-Key"])
        assertEquals("{}", rec[0].body)

        val c = client(HttpReply(200, """{"id":"c1"}"""), rec)
        c.identify(name = "Ada")
        c.identify(name = "", email = "")
        assertEquals("""{"name":"Ada"}""", rec[1].body)
        assertEquals("""{"name":"","email":""}""", rec[2].body)
    }

    @Test fun purchaseContextAndSubmitRoundTrip() {
        val rec = mutableListOf<Rec>()
        val ctx = client(HttpReply(200, """{"provider":"google","id":"i","productId":"p","basePlanId":"monthly","offerId":null,"appAccountToken":"t","capacity":3,"replacement":{"oldPurchaseToken":"o","replacementMode":"M"}}"""), rec)
            .purchaseContext("off", 3)
        assertEquals(PurchaseContext("google", "i", "p", "t", "monthly", null, 3, GoogleReplacement("o", "M")), ctx)
        assertTrue(rec[0].body!!.contains(""""provider":"google"""") && rec[0].body!!.contains(""""quantity":3"""))
        assertTrue(rec[0].headers.containsKey("Idempotency-Key"))
        val r2 = mutableListOf<Rec>()
        val ent = client(HttpReply(200, """{"state":"verified","entitlement":{"plan":"team"}}"""), r2).submitPurchase(null, Evidence("google", "tok"))
        assertEquals("team", ent.plan)
        assertEquals("""{"evidence":{"provider":"google","purchaseToken":"tok"}}""", r2[0].body)
        client(HttpReply(200, """{"entitlement":{}}"""), r2).submitPurchase(null, Evidence("google", "tok"))
        assertEquals(r2[0].headers["Idempotency-Key"], r2[1].headers["Idempotency-Key"])
    }

    @Test fun checkoutSupportsOptionalProvider() {
        val rec = mutableListOf<Rec>()
        val c = client(HttpReply(200, """{"provider":"paypal","url":"https://paypal.example.test/"}"""), rec)
        c.checkout("team", 2)
        c.checkout("team", 2, provider = "paypal")
        assertEquals("""{"offeringId":"team","quantity":2}""", rec[0].body)
        assertEquals("""{"offeringId":"team","quantity":2,"provider":"paypal"}""", rec[1].body)
        c.checkout("team", 2, provider = "polar")
        c.checkout("team", 2, provider = "paddle")
        c.checkout("team", 2, provider = "square")
        assertEquals("""{"offeringId":"team","quantity":2,"provider":"polar"}""", rec[2].body)
        assertEquals("""{"offeringId":"team","quantity":2,"provider":"paddle"}""", rec[3].body)
        assertEquals("""{"offeringId":"team","quantity":2,"provider":"square"}""", rec[4].body)
        assertTrue(rec[0].headers.containsKey("Idempotency-Key"))
    }

    @Test fun publicEndpointsSendNoCredentials() {
        val rec = mutableListOf<Rec>()
        val keys = client(HttpReply(200, """{"keys":[{"keyId":"k","publicKey":"abc"}]}"""), rec).licenseKeys("my app")
        assertEquals(listOf(PublicKeyEntry("k", "abc")), keys)
        assertEquals("https://f.test/v1/apps/my%20app/license-keys", rec[0].url)
        assertNull(rec[0].headers["Authorization"]); assertNull(rec[0].headers["X-Forvalte-User-Token"])
    }

    @Test fun errorEnvelopeAndNetwork() {
        val e = assertFailsWith<ForvalteError> {
            client(HttpReply(409, """{"error":{"code":"purchase_unbound","message":"nope","requestId":"r1","nextAction":"finish"}}"""), mutableListOf()).entitlement()
        }
        assertEquals(listOf(409, "purchase_unbound", "r1", "finish"), listOf(e.status, e.code, e.requestId, e.nextAction))
        assertTrue(e.shouldFinish && !e.isRetryable)
        val t = assertFailsWith<ForvalteError> { client(HttpReply(503, "bad gateway", "h1"), mutableListOf()).entitlement() }
        assertEquals(listOf("http_503", "h1", "retry"), listOf(t.code, t.requestId, t.nextAction)); assertTrue(t.isRetryable)
        val n = assertFailsWith<ForvalteError> {
            ForvalteClient("https://f.test", "k", "c", null) { _, _, _, _ -> throw java.io.IOException("down") }.entitlement()
        }
        assertEquals(0, n.status); assertTrue(n.isRetryable)
    }

    @Test fun defaultJdkTransportOverRealHttp() {
        val srv = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var seen: Map<String, String> = emptyMap()
        srv.createContext("/") { ex ->
            seen = ex.requestHeaders.entries.associate { it.key.lowercase() to it.value.first() }
            val b = """{"plan":"pro"}""".toByteArray()
            ex.responseHeaders.add("X-Request-Id", "rq"); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }
        }
        srv.start()
        try {
            val c = ForvalteClient("http://127.0.0.1:${srv.address.port}", "sk", "c", "ut")
            assertEquals("pro", c.entitlement().plan)
            assertEquals("Bearer sk", seen["authorization"]); assertEquals("ut", seen["x-forvalte-user-token"])
        } finally { srv.stop(0) }
    }
}
