package io.ingreio.forvalte

import java.io.File
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class LicenseVerifierTest {
    private val v = Json.parseToJsonElement(File("testdata/license-vectors.json").readText()).jsonObject
    private val keys = listOf(PublicKeyEntry(v["keyId"]!!.jsonPrimitive.content, v["publicKey"]!!.jsonPrimitive.content))
    private val now = v["verificationTime"]!!.jsonPrimitive.content.toLong()
    private val cases = v["cases"]!!.jsonArray.associate { it.jsonObject["name"]!!.jsonPrimitive.content to it.jsonObject }
    private fun lic(name: String) = cases.getValue(name)["license"]!!.jsonPrimitive.content
    private fun reason(token: String, app: String = "vector-app", k: List<PublicKeyEntry> = keys) =
        assertFailsWith<LicenseException> { LicenseVerifier.verify(token, app, k, now) }.reason
    private fun b64u(s: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray())

    @Test fun allVectors() {
        assertEquals(4, cases.size)
        for ((name, c) in cases) {
            if (c["valid"]!!.jsonPrimitive.content.toBoolean()) assertEquals("vector-app", LicenseVerifier.verify(lic(name), "vector-app", keys, now).app)
            else assertFailsWith<LicenseException>(name) { LicenseVerifier.verify(lic(name), "vector-app", keys, now) }
        }
    }

    @Test fun claimsAndReasons() {
        val sub = LicenseVerifier.verify(lic("subscription"), "vector-app", keys, now)
        assertEquals(listOf("export", "sync"), sub.entitlements); assertEquals(4, sub.capacity); assertEquals("team", sub.plan)
        val once = LicenseVerifier.verify(lic("one_time"), "vector-app", keys, 9_000_000_000_000)
        assertNull(once.exp); assertEquals("Example buyer", once.label)
        assertEquals("invalid_signature", reason(lic("tampered")))
        assertEquals("expired", reason(lic("expired")))
        assertEquals("app_mismatch", reason(lic("subscription"), app = "other-app"))
        assertEquals("unknown_key", reason(lic("subscription"), k = listOf(PublicKeyEntry("x", keys[0].publicKey))))
    }

    @Test fun wrongHeaderFieldsAndMalformed() {
        val (h, p, s) = lic("subscription").split(".")
        val hdr = String(Base64.getUrlDecoder().decode(h))
        fun with(from: String, to: String) = "${b64u(hdr.replace(from, to))}.$p.$s"
        assertEquals("unsupported_algorithm", reason(with("EdDSA", "HS256")))
        assertEquals("invalid_type", reason(with("forvalte-license+jwt", "JWT")))
        assertEquals("unknown_key", reason(with("test-ed25519-1", "other")))
        assertEquals("malformed_token", reason("a.b"))
        assertEquals("malformed_token", reason("$h.$p."))
        assertEquals("malformed_token", reason("!!.$p.$s"))
    }
}
