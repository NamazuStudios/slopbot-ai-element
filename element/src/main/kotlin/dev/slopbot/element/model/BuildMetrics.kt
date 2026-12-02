package dev.slopbot.element.model

import dev.morphia.annotations.Embedded

/**
 * The build's cost/metrics record — recorded once per build (the driver reads
 * the opencode session's actuals and reports them via the `builds.metrics`
 * MCP tool).
 *
 * **The visibility split (the designer's ruling):** end users see ONLY
 * [totalSeconds] — the total generation time. Everything else here (the
 * cost, every token count, the turn's own duration) is admin-only: the
 * user-facing serializers never map this field, and the superuser registry
 * is the only surface that composes it.
 *
 * The purpose of the admin half: the per-model cost averages establish the
 * baseline pricing (the token packs / the burn amounts).
 */
@Embedded
class BuildMetrics(
    /** The model that actually drove the build (the brief's model as-run). */
    var model: String? = null,

    /** The provider half of the model id (e.g. `hyper`, `opencode`) — the
     * aggregation dimension for the provider-level cost comparison (the
     * designer's ask: the Economics panel groups by provider FIRST). Null
     * only for legacy rows (derive it from model). */
    var provider: String? = null,

    /** The agent turn's wall time (the opencode session's created→updated). */
    var durationMs: Long? = null,

    /** The streamer's whole wait: the item's enqueue → the slop created. */
    var totalMs: Long? = null,

    var tokensIn: Long? = null,
    var tokensOut: Long? = null,
    var tokensReasoning: Long? = null,
    var cacheRead: Long? = null,
    var cacheWrite: Long? = null,

    /** The session's cost, USD — admin-only. */
    var costUsd: Double? = null,
) {
    /** The user-facing slice: the total generation time, in whole seconds. */
    val totalSeconds: Int?
        get() = totalMs?.let { Math.round(it / 1000.0).toInt() }
}
