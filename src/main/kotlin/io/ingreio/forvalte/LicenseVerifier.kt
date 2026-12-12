package io.ingreio.forvalte

import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/** One verification key from `GET /v1/apps/{app}/license-keys`. [publicKey] is unpadded base64url of the raw 32 bytes. */
data class PublicKeyEntry(val keyId: String, val publicKey: String)

data class LicenseClaims(
    val iss: String, val app: String, val jti: String, val plan: String, val entitlements: List<String>,
    val capacity: Int?, val label: String?, val iat: Long, val exp: Long?,
)

/** [reason] is a stable snake_case code, e.g. `invalid_signature`, `expired`, `app_mismatch`. */
class LicenseException(val reason: String) : Exception(reason)

/** Offline Ed25519 verification of a Forvalte license with the JDK's own provider (JDK 15+; Android API 33+). */
object LicenseVerifier {
    private val spkiPrefix = byteArrayOf(0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00)

    fun verify(
        token: String, expectedApp: String, keys: List<PublicKeyEntry>,
        nowUnix: Long = System.currentTimeMillis() / 1000,
    ): LicenseClaims {
        val parts = token.split(".")
        if (parts.size != 3 || parts.any { it.isEmpty() }) throw LicenseException("malformed_token")
        val header = obj(parts[0])
        if (header.str("alg") != "EdDSA") throw LicenseException("unsupported_algorithm")
        if (header.str("typ") != "forvalte-license+jwt") throw LicenseException("invalid_type")
        val key = keys.firstOrNull { it.keyId == header.str("kid") } ?: throw LicenseException("unknown_key")
        val raw = b64(key.publicKey)
        if (raw.size != 32) throw LicenseException("invalid_public_key")
        val sig = b64(parts[2])
        val ok = try {
            Signature.getInstance("Ed25519").run {
                initVerify(KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(spkiPrefix + raw)))
                update("${parts[0]}.${parts[1]}".toByteArray(Charsets.US_ASCII))
                verify(sig)
            }
        } catch (e: java.security.GeneralSecurityException) { false }
        if (!ok) throw LicenseException("invalid_signature")
        val c = obj(parts[1])
        val claims = try {
            LicenseClaims(
                c.str("iss")!!, c.str("app")!!, c.str("jti")!!, c.str("plan")!!,
                c["entitlements"]!!.jsonArray.map { it.jsonPrimitive.content },
                c["capacity"]?.jsonPrimitive?.intOrNull, c.str("label"),
                c["iat"]!!.jsonPrimitive.longOrNull!!, c["exp"]?.jsonPrimitive?.longOrNull,
            )
        } catch (e: RuntimeException) { throw LicenseException("malformed_token") }
        if (claims.iss != "forvalte") throw LicenseException("invalid_issuer")
        if (claims.app != expectedApp) throw LicenseException("app_mismatch")
        if (claims.exp != null && nowUnix >= claims.exp) throw LicenseException("expired")
        return claims
    }

    private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.contentOrNull

    private fun b64(s: String): ByteArray =
        try { Base64.getUrlDecoder().decode(s) } catch (e: IllegalArgumentException) { throw LicenseException("malformed_token") }

    private fun obj(s: String): JsonObject =
        try { Json.parseToJsonElement(String(b64(s), Charsets.UTF_8)).jsonObject } catch (e: RuntimeException) { throw LicenseException("malformed_token") }
}
