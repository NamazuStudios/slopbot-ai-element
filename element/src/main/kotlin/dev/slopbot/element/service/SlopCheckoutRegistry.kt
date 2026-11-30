package dev.slopbot.element.service

import jakarta.inject.Inject
import jakarta.inject.Singleton

/**
 * The Stripe checkout sessions this element created — sessionId → what it
 * is. A pure-state singleton (no platform services): the checkout stores,
 * a LATER request's claim reads, so the map must outlive any single
 * request.
 */
@Singleton
class SlopCheckoutRegistry @Inject constructor() {

    data class Entry(
        val sessionId: String,
        val userId: String,
        val kind: String,          // "pack" | "plan"
        val productId: String,
        val priceId: String,
        var paymentIntentId: String? = null,
        var subscriptionId: String? = null,
    )

    private val sessions = java.util.concurrent.ConcurrentHashMap<String, Entry>()

    fun put(entry: Entry) { sessions[entry.sessionId] = entry }

    fun get(sessionId: String): Entry? = sessions[sessionId]

    /** The typed-event confirmation (the webhook saw the session complete). */
    fun confirm(sessionId: String, paymentIntentId: String?, subscriptionId: String?) {
        sessions.computeIfAbsent(sessionId) {
            Entry(sessionId, userId = "", kind = "pack", productId = "", priceId = "")
        }.apply {
            this.paymentIntentId = paymentIntentId
            this.subscriptionId = subscriptionId
        }
    }
}
