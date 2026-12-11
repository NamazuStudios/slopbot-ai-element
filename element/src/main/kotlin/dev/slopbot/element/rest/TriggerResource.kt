package dev.slopbot.element.rest

import dev.getelements.elements.sdk.Element
import dev.getelements.elements.sdk.ElementSupplier
import dev.slopbot.element.service.SlopEngine
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response

/**
 * The HTTP trigger ('HTTP Trigger Key' design, greenlit 2026-12-05): an
 * external, chat-less trigger for hotkeys, stream-deck software, and other
 * bots — a single secret key per slop that both IDENTIFIES and PLAYS it.
 *
 * `POST /trigger` (this element's main-port root: /slop/api/trigger). The
 * request body is EXACTLY the key — a single token, `text/plain`, nothing
 * else. No name, no JSON, no session: the key is both the slop's identifier
 * and the credential. This route is deliberately OPEN — like the snapshot,
 * SSE, and bundle routes — with the key doing all the authentication.
 *
 * Responses: 200 played (queued or immediate as configured) / 404 unknown
 * key / 409 refused (rejected or pending moderation, cooling down — with
 * Retry-After) / 429 flood-capped / 415 not text/plain (the @Consumes gate)
 * / 400 empty body. The distinction is deliberate: an integration should
 * be able to tell "my key is wrong" from "the slop is on cooldown".
 */
@Path("/trigger")
class TriggerResource {

    private val element: Element = ElementSupplier.getElementLocal(TriggerResource::class.java).get()

    private val engine: SlopEngine by lazy { element.getServiceLocator().getInstance(SlopEngine::class.java) }

    @POST
    @Consumes(MediaType.TEXT_PLAIN)
    fun trigger(body: String?): Response {
        if (body == null || body.isBlank()) return Response.status(400).build()
        val (status, retryAfter) = engine.playByTriggerKey(body)
        return when (status) {
            "played" -> Response.ok("played").build()
            "not_found" -> Response.status(404).build()
            "refused" -> {
                val b = Response.status(409)
                retryAfter?.let { b.header("Retry-After", it) }
                b.build()
            }
            "capped" -> Response.status(429).build()
            else -> Response.status(400).build()
        }
    }
}
