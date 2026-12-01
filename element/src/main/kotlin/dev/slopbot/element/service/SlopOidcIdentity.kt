package dev.slopbot.element.service

import dev.getelements.elements.sdk.Element
import dev.getelements.elements.sdk.ElementSupplier
import dev.slopbot.element.AttrUnwrap
import jakarta.inject.Inject
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * The element's OWN OIDC identity: an RSA keypair (persisted in the
 * element's config store), the JWT minting for the pod tokens, and the
 * JWKS document. This is what lets the pod's security proxy validate the
 * agent's MCP calls WITHOUT the platform acting as an issuer (the
 * platform serves no OIDC endpoints — the design's original assumption).
 *
 * The trust chain: the discovery document (a static file at the instance's
 * /.well-known/openid-configuration) declares this element's RS root as
 * the issuer and points jwks_uri at this element's jwks route; the proxy
 * fetches the JWKS, and every dispatched pod's token is signed by this
 * keypair with iss/aud matching the proxy's contract.
 */
class SlopOidcIdentity @Inject constructor(
    private val config: dev.slopbot.element.engine.SlopConfig,
) {

    private val log = org.slf4j.LoggerFactory.getLogger(SlopOidcIdentity::class.java)

    companion object {
        private val b64url = Base64.getUrlEncoder().withoutPadding()
        private val b64urlDecode = Base64.getUrlDecoder()
        const val KEY_STATE = "oidc.keypair"     // the config-state keys (internal, never echoed)
        const val KID_STATE = "oidc.kid"
        const val AUDIENCE_STATE = "oidc.audience"
    }

    private val element: Element by lazy {
        ElementSupplier.getElementLocal(SlopOidcIdentity::class.java).get()
    }

    private fun stateValue(key: String): String? = AttrUnwrap.unwrap(
        element.getElementRecord().attributes()
            .getAttributeOptional(key).orElse(null)
    ) ?: config.rawState(key)?.toString()

    /** The issuer: this element's RS root (the deployment attribute elm.url + /slop/api). */
    fun issuer(): String {
        val elmUrl = AttrUnwrap.unwrap(
            element.getElementRecord().attributes()
                .getAttributeOptional("dev.slopbot.element.elm.url").orElse(null)
        ) ?: ""
        return elmUrl.trimEnd('/') + "/slop/api"
    }

    /** The audience the element's MCP validator enforces (the element attribute's default). */
    fun audience(): String = AttrUnwrap.unwrap(
        element.getElementRecord().attributes()
            .getAttributeOptional("dev.slopbot.element.oidc.audience").orElse(null)
    ) ?: "slopbot-ai"

    /** The keypair: loaded from the config store, generated on first use. */
    @Synchronized
    private fun keypair(): Pair<String, java.security.PrivateKey> {
        val privatePem = stateValue(KEY_STATE)
        val kid = stateValue(KID_STATE)
        if (privatePem != null && kid != null) {
            val pk = KeyFactory.getInstance("RSA")
                .generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(privatePem)))
            return kid to pk
        }
        // generate + persist (the private PKCS8 + the public X509 + the kid)
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val newKid = "slopbot-" + java.util.UUID.randomUUID().toString().substring(0, 8)
        config.setRawState(KEY_STATE, Base64.getEncoder().encodeToString(kp.private.encoded))
        config.setRawState("oidc.publicKey", Base64.getEncoder().encodeToString(kp.public.encoded))
        config.setRawState(KID_STATE, newKid)
        log.info("generated the OIDC signing keypair (kid {})", newKid)
        return newKid to kp.private
    }

    /** The JWKS document (the public key half). */
    fun jwks(): Map<String, Any?> {
        val (kid, _) = keypair()
        val publicPem = stateValue("oidc.publicKey")
        val pk = KeyFactory.getInstance("RSA")
            .generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(publicPem))) as RSAPublicKey
        return mapOf(
            "keys" to listOf(mapOf(
                "kty" to "RSA",
                "kid" to kid,
                "use" to "sig",
                "alg" to "RS256",
                "n" to b64url.encodeToString(pk.modulus.toByteArray()),
                "e" to b64url.encodeToString(pk.publicExponent.toByteArray()),
            )),
        )
    }

    /** Mint a pod token: the signed JWT (RS256) with the issuer/audience/sub —
     * the aud list covers BOTH validators (the pod proxy's audience + the
     * element's MCP validator's), and the scope claim satisfies the MCP's
     * 403-scope check. The TTL: 24h — the pod outlives a 1h token (the
     * stream-mode pods run for hours; the lease is the real arbiter). */
    fun mintPodToken(streamer: String, ttlSeconds: Long = 86_400): String {
        val (kid, privateKey) = keypair()
        val now = System.currentTimeMillis() / 1000
        val header = mapOf("alg" to "RS256", "kid" to kid, "typ" to "JWT")
        val payload = mapOf(
            "iss" to issuer(),
            "aud" to listOf(audience(), "slopbot-test"),
            "scope" to "slop:mcp",
            "sub" to streamer,
            "iat" to now,
            "exp" to now + ttlSeconds,
            "jti" to java.util.UUID.randomUUID().toString(),
        )
        val signingInput = b64url.encodeToString(mapper.writeValueAsBytes(header)) + "." +
            b64url.encodeToString(mapper.writeValueAsBytes(payload))
        val sig = Signature.getInstance("SHA256withRSA")
        sig.initSign(privateKey)
        sig.update(signingInput.toByteArray())
        return signingInput + "." + b64url.encodeToString(sig.sign())
    }

    private val mapper = com.fasterxml.jackson.databind.ObjectMapper()
}
