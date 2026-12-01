package dev.slopbot.element.rest

import dev.slopbot.element.service.SlopCommerceScopes
import io.swagger.v3.oas.annotations.Operation
import jakarta.inject.Inject
import jakarta.inject.Singleton
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.GET
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response

/**
 * The commerce surface (Commerce §SlopBot element additions): the plan +
 * balances view, the Stripe checkout/portal, the checkout claim, and the
 * Bits transaction claim. All session-authed (streamer-or-superuser).
 *
 * EVERY route constructs the commerce ops inside the SYSTEM scope (the
 * platform's user-scoped providers demand SUPERUSER at construction — a
 * streamer's request would die in the constructor otherwise); the
 * user-targeting rides the explicit user params (the caller's identity
 * from the auth gate).
 */
@Singleton
@Path("/commerce")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
class SlopCommerceResource @Inject constructor(
    private val scopes: SlopCommerceScopes,
    private val auth: SlopAuth,
) {

    /** The plan + balances: the wallet, the quota remaining/max, the renewal. */
    @GET
    @Path("plan")
    @Operation(summary = "The current plan + balances")
    fun plan(@jakarta.ws.rs.core.Context request: jakarta.servlet.http.HttpServletRequest): Response {
        val user = auth.requireStreamerOrSuperuser(request)
        return Response.ok(scopes.asSystem { it.planView(user) }).build()
    }

    /** Create a Stripe Checkout Session for a catalog price. */
    @POST
    @Path("checkout")
    @Operation(summary = "Start a checkout (a PAYG pack or the subscription)")
    fun checkout(@jakarta.ws.rs.core.Context request: jakarta.servlet.http.HttpServletRequest, body: Map<String, Any>): Response {
        val user = auth.requireStreamerOrSuperuser(request)
        val priceId = body["priceId"]?.toString()
            ?: throw jakarta.ws.rs.WebApplicationException(
                jakarta.ws.rs.core.Response.status(400).entity(mapOf("error" to "priceId required")).build())
        val session = scopes.asSystem { it.checkout(user, priceId) }
        return Response.ok(mapOf("sessionId" to session.sessionId(), "url" to session.url())).build()
    }

    /**
     * The confirmation page's claim: the checkout's session id → the
     * idempotent fulfillment (processVerifiedPurchase + redeem). Retries
     * and the webhook fallback can never double-deposit.
     */
    @POST
    @Path("claim")
    @Operation(summary = "Claim a completed checkout session")
    fun claim(@jakarta.ws.rs.core.Context request: jakarta.servlet.http.HttpServletRequest, body: Map<String, Any>): Response {
        auth.requireStreamerOrSuperuser(request)
        val sessionId = body["sessionId"]?.toString()
            ?: throw jakarta.ws.rs.WebApplicationException(
                jakarta.ws.rs.core.Response.status(400).entity(mapOf("error" to "sessionId required")).build())
        return Response.ok(scopes.asSystem { commerce ->
            val session = commerce.checkoutSession(sessionId)
                ?: return@asSystem mapOf("error" to "unknown or not-yet-confirmed session — retry")
            val paymentIntentId = session.paymentIntentId
                ?: return@asSystem mapOf("error" to "the webhook has not confirmed the payment yet — retry")
            val target = commerce.userById(session.userId)
                ?: return@asSystem mapOf("error" to "the session's user no longer exists")
            mapOf("granted" to commerce.fulfill(target, "stripe", session.productId, paymentIntentId))
        }).build()
    }

    /** The Stripe Customer Portal session URL (plan management/cancellation). */
    @POST
    @Path("portal")
    @Operation(summary = "The billing portal session URL")
    fun portal(@jakarta.ws.rs.core.Context request: jakarta.servlet.http.HttpServletRequest): Response {
        val user = auth.requireStreamerOrSuperuser(request)
        return Response.ok(mapOf("url" to scopes.asSystem { it.billingPortal(user) })).build()
    }

    /**
     * The Bits transaction claim (the extension frontend's post-transaction
     * call): the viewer's Bits deposit into the streamer's wallet.
     * Idempotent by the Twitch transaction id.
     */
    @POST
    @Path("bits/claim")
    @Operation(summary = "Claim a Twitch Bits transaction (the extension frontend)")
    fun bitsClaim(@jakarta.ws.rs.core.Context request: jakarta.servlet.http.HttpServletRequest, body: Map<String, Any>): Response {
        auth.requireStreamerOrSuperuser(request)
        val transactionId = body["transactionId"]?.toString()
            ?: throw jakarta.ws.rs.WebApplicationException(
                jakarta.ws.rs.core.Response.status(400).entity(mapOf("error" to "transactionId required")).build())
        val sku = body["sku"]?.toString()
            ?: throw jakarta.ws.rs.WebApplicationException(
                jakarta.ws.rs.core.Response.status(400).entity(mapOf("error" to "sku required")).build())
        val broadcasterLogin = body["broadcasterLogin"]?.toString()
            ?: throw jakarta.ws.rs.WebApplicationException(
                jakarta.ws.rs.core.Response.status(400).entity(mapOf("error" to "broadcasterLogin required")).build())
        val bits = (body["bits"] as? Number)?.toInt() ?: 0
        val balances = scopes.asSystem { it.bitsClaim(transactionId, sku, broadcasterLogin, bits) }
        return Response.ok(mapOf("wallet" to balances.wallet, "quota" to balances.quota)).build()
    }

    /**
     * The administrative credit (support/refunds/testing): a direct wallet
     * grant, ledger-audited like every other mutation.
     */
    @POST
    @Path("grant")
    @Operation(summary = "Grant wallet tokens (superuser)")
    fun grant(@jakarta.ws.rs.core.Context request: jakarta.servlet.http.HttpServletRequest, body: Map<String, Any>): Response {
        val user = auth.requireStreamerOrSuperuser(request)
        if (user.level != dev.getelements.elements.sdk.model.user.User.Level.SUPERUSER) throw SlopAuth.forbidden()
        val login = body["login"]?.toString()
            ?: throw jakarta.ws.rs.WebApplicationException(
                jakarta.ws.rs.core.Response.status(400).entity(mapOf("error" to "login required")).build())
        val amount = (body["amount"] as? Number)?.toInt() ?: 1
        val balance = scopes.asSystem { it.creditWallet(login, amount) }
        return Response.ok(mapOf("login" to login, "wallet" to balance)).build()
    }
}
