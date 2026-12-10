package dev.slopbot.element.rest

import dev.getelements.elements.sdk.Element
import dev.getelements.elements.sdk.ElementSupplier
import dev.slopbot.element.dao.SlopAuditDao
import dev.slopbot.element.dao.SlopAuditor
import dev.slopbot.element.dao.SlopDao
import dev.slopbot.element.model.Participant
import dev.slopbot.element.service.SlopAssetAdmin
import dev.slopbot.element.service.SlopEngine
import jakarta.inject.Inject
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.core.Context
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response

/**
 * The admin surface — SUPERUSER + acting-identity header. Every mutating
 * admin route records `actingAs` + `actor` in an append-only `slop_audit`
 * collection (who, whom, what, when, payload digest).
 */
@Path("/admin/slop")
@Produces(MediaType.APPLICATION_JSON)
class AdminResource {

    private val element: Element = ElementSupplier.getElementLocal(AdminResource::class.java).get()

    private val engine: SlopEngine by lazy { element.getServiceLocator().getInstance(SlopEngine::class.java) }
    private val slopDao: SlopDao by lazy { element.getServiceLocator().getInstance(SlopDao::class.java) }
    private val auditDao: SlopAuditDao by lazy { element.getServiceLocator().getInstance(SlopAuditDao::class.java) }
    private val auth: SlopAuth by lazy { element.getServiceLocator().getInstance(SlopAuth::class.java) }
    private val assetAdmin: SlopAssetAdmin by lazy { element.getServiceLocator().getInstance(SlopAssetAdmin::class.java) }
    private val auditor: SlopAuditor by lazy { element.getServiceLocator().getInstance(SlopAuditor::class.java) }

    @POST
    @Path("/impersonate")
    @Consumes(MediaType.APPLICATION_JSON)
    fun impersonate(@HeaderParam(SlopAuth.ACTING_IDENTITY_HEADER) actingAs: String?, body: Map<String, Any?>?): Response {
        val user = auth.requireSuperuser()
        val streamer = (body?.get("streamer")?.toString() ?: actingAs ?: "")
            .trim()
            .lowercase()
        if (streamer.isEmpty()) {
            throw WebApplicationException(Response.status(400).entity(mapOf("error" to "streamer required")).build())
        }
        audit(
            actor = user.name,
            actingAs = streamer,
            action = "impersonate",
            target = streamer,
            payload = body,
        )
        return Response.ok(mapOf("ok" to true, "actingAs" to streamer)).build()
    }

    @POST
    @Path("/impersonate/exit")
    fun impersonateExit(@HeaderParam(SlopAuth.ACTING_IDENTITY_HEADER) actingAs: String?): Response {
        val user = auth.requireSuperuser()
        audit(
            actor = user.name,
            actingAs = actingAs?.trim()?.lowercase(),
            action = "impersonate-exit",
            target = actingAs?.trim()?.lowercase(),
            payload = null,
        )
        return Response.ok(mapOf("ok" to true)).build()
    }

    @GET
    @Path("/queues")
    fun queues(@HeaderParam(SlopAuth.ACTING_IDENTITY_HEADER) actingAs: String?): Response {
        auth.requireSuperuser()
        return Response.ok(engine.snapshotMap()["queue"] ?: emptyList<Any>()).build()
    }

    @GET
    @Path("/registry")
    fun registry(@HeaderParam(SlopAuth.ACTING_IDENTITY_HEADER) actingAs: String?): Response {
        auth.requireSuperuser()
        return Response.ok(engine.snapshotMap()["registered"] ?: emptyList<Any>()).build()
    }

    /** The builds' full cost/metrics records — ADMIN-ONLY (the cost and the
     * tokens never surface on any user-facing route). */
    @GET
    @Path("/build-metrics")
    fun buildMetrics(
        @HeaderParam(SlopAuth.ACTING_IDENTITY_HEADER) actingAs: String?,
        @Context request: jakarta.servlet.http.HttpServletRequest,
    ): Response {
        // Cookie-aware (the 2026-12-09 fix): the Settings analytics card
        // fetches this from the browser session (cookie), not the API
        // header — the plain requireSuperuser() can't see the cookie.
        val user = auth.requireStreamerOrSuperuser(request)
        if (!auth.isSuperuser(user)) throw SlopAuth.forbidden()
        return Response.ok(
            slopDao.list()
                .filter { it.buildMetrics != null }
                .map { doc ->
                    val m = doc.buildMetrics!!
                    mapOf(
                        "name" to doc.name,
                        "displayName" to doc.displayName,
                        "model" to m.model,
                        "durationMs" to m.durationMs,
                        "totalMs" to m.totalMs,
                        "tokensIn" to m.tokensIn,
                        "tokensOut" to m.tokensOut,
                        "tokensReasoning" to m.tokensReasoning,
                        "cacheRead" to m.cacheRead,
                        "cacheWrite" to m.cacheWrite,
                        "costUsd" to m.costUsd,
                        "createdAt" to doc.timestamp,
                    )
                }
        ).build()
    }

    /** The per-model rate averages — the baseline-pricing view (admin-only). */
    @GET
    @Path("/model-rates")
    fun modelRates(@HeaderParam(SlopAuth.ACTING_IDENTITY_HEADER) actingAs: String?): Response {
        auth.requireSuperuser()
        return Response.ok(engine.modelRates()).build()
    }

    @POST
    @Path("/{name}/suspend")
    fun suspend(@PathParam("name") name: String, @HeaderParam(SlopAuth.ACTING_IDENTITY_HEADER) actingAs: String?): Response =
        moderationAction(name, "suspend", actingAs) { engine.suspend(it, true) }

    @POST
    @Path("/{name}/reinstate")
    fun reinstate(@PathParam("name") name: String, @HeaderParam(SlopAuth.ACTING_IDENTITY_HEADER) actingAs: String?): Response =
        moderationAction(name, "reinstate", actingAs) { engine.suspend(it, false) }

    @POST
    @Path("/{name}/remove")
    fun remove(@PathParam("name") name: String, @HeaderParam(SlopAuth.ACTING_IDENTITY_HEADER) actingAs: String?): Response =
        moderationAction(name, "remove", actingAs) { engine.deleteSlop(it) }

    /** The reaction-counter recount (the slop-reactions design): the record —
     *  the `slop_reactions` documents — repairs the counter cache on the
     *  slop. SUPERUSER maintenance; audited with the acting identity. */
    @POST
    @Path("/{name}/reactions/recount")
    fun reactionRecount(@PathParam("name") name: String, @HeaderParam(SlopAuth.ACTING_IDENTITY_HEADER) actingAs: String?): Response {
        val user = auth.requireSuperuser()
        val result = engine.recountReactions(name)
        if (result["ok"] != true) return Response.status(404).entity(result).build()
        audit(
            actor = user.name,
            actingAs = actingAs?.trim()?.lowercase(),
            action = "reaction-recount",
            target = name,
            payload = result["reactions"] as? Map<String, Any?>,
        )
        return Response.ok(result).build()
    }

    /** Admin delete — ANY slop, archived/deleted included (the comprehensive
     *  SUPERUSER ruling). The soft delete: hidden, retained, never erased. */
    @POST
    @Path("/{name}/delete")
    fun adminDelete(@PathParam("name") name: String, @HeaderParam(SlopAuth.ACTING_IDENTITY_HEADER) actingAs: String?): Response {
        val user = auth.requireSuperuser()
        val result = engine.adminDelete(name)
        if (result["ok"] != true) return Response.status(404).entity(result).build()
        audit(
            actor = user.name,
            actingAs = actingAs?.trim()?.lowercase() ?: engine.registryEntry(name)?.streamer?.login?.lowercase(),
            action = "admin-delete",
            target = name,
            payload = null,
        )
        return Response.ok(result).build()
    }

    /** Admin restore — an archived/deleted slop comes back PRIVATE. */
    @POST
    @Path("/{name}/restore")
    fun adminRestore(@PathParam("name") name: String, @HeaderParam(SlopAuth.ACTING_IDENTITY_HEADER) actingAs: String?): Response {
        val user = auth.requireSuperuser()
        val result = engine.adminRestore(name)
        if (result["ok"] != true) return Response.status(404).entity(result).build()
        audit(
            actor = user.name,
            actingAs = actingAs?.trim()?.lowercase(),
            action = "admin-restore",
            target = name,
            payload = null,
        )
        return Response.ok(result).build()
    }

    /** The report queue: every share-page report, newest first — the superuser
     *  works them with the existing verdict actions (a verdict auto-unpublishes). */
    @GET
    @Path("/reports")
    fun reports(@HeaderParam(SlopAuth.ACTING_IDENTITY_HEADER) actingAs: String?): Response {
        auth.requireSuperuser()
        val rows = auditDao.list().filter { it.action == "report" }.take(100)
        return Response.ok(rows).build()
    }

    /** The admin visibility lever (the public-slops design): a SUPERUSER sets
     *  ANY slop's visibility to any state — the platform's moderation pull and
     *  restore path alike. Audited with the acting identity. */
    @POST
    @Path("/{name}/visibility")
    @Consumes(MediaType.APPLICATION_JSON)
    fun visibility(
        @PathParam("name") name: String,
        body: Map<String, Any?>?,
        @HeaderParam(SlopAuth.ACTING_IDENTITY_HEADER) actingAs: String?,
    ): Response {
        val user = auth.requireSuperuser()
        val visibility = body?.get("visibility")?.toString()
            ?: throw WebApplicationException(Response.status(400).entity(mapOf("error" to "visibility is required")).build())
        val result = engine.setVisibility(name, visibility)
        if (result["ok"] != true) return Response.status(409).entity(result).build()
        audit(
            actor = user.name,
            actingAs = actingAs?.trim()?.lowercase() ?: engine.registryEntry(name)?.streamer?.login?.lowercase(),
            action = "admin-visibility",
            target = name,
            payload = mapOf("visibility" to visibility),
        )
        return Response.ok(result).build()
    }

    @GET
    @Path("/moderation-queue")
    fun moderationQueue(@HeaderParam(SlopAuth.ACTING_IDENTITY_HEADER) actingAs: String?): Response {
        auth.requireSuperuser()
        val pending = slopDao.list().filter { it.moderation == dev.slopbot.element.model.Slop.MODERATION_PENDING }
        return Response.ok(pending).build()
    }

    @GET
    @Path("/audit")
    fun audit(@HeaderParam(SlopAuth.ACTING_IDENTITY_HEADER) actingAs: String?): Response {
        auth.requireSuperuser()
        return Response.ok(auditDao.list()).build()
    }

    /**
     * The content-attribution repair: reassigns a slop's owner (the tenant
     * streamer) and/or creator (the chat user who prompted) — body
     * `{owner?, creator?}` (creator: `{id?, login, displayName}`). Audited
     * with the payload digest.
     */
    @POST
    @Path("/{name}/reassign")
    @Consumes(MediaType.APPLICATION_JSON)
    fun reassign(
        @PathParam("name") name: String,
        @HeaderParam(SlopAuth.ACTING_IDENTITY_HEADER) actingAs: String?,
        body: Map<String, Any?>?,
    ): Response {
        val user = auth.requireSuperuser()
        val ownerLogin = body?.get("owner")?.toString()?.takeIf { it.isNotBlank() }
        @Suppress("UNCHECKED_CAST")
        val creator = (body?.get("creator") as? Map<String, Any?>)?.takeIf { it.isNotEmpty() }?.let {
            Participant(
                id = it["id"]?.toString(),
                login = it["login"]?.toString(),
                displayName = it["displayName"]?.toString(),
            )
        }
        if (ownerLogin == null && creator == null) {
            throw WebApplicationException(
                Response.status(400).entity(mapOf("error" to "nothing to reassign (owner?, creator?)")).build(),
            )
        }
        val updated = try {
            assetAdmin.reassign(name, ownerLogin, creator, user.name, actingAs?.trim()?.lowercase(), body)
        } catch (e: NoSuchElementException) {
            throw WebApplicationException(
                Response.status(404).entity(mapOf("error" to (e.message ?: "not found"))).build(),
            )
        }
        // The registry entry must reflect the reassignment immediately: the
        // dashboard's tenancy filter keys on the ENTRY's streamer, and the
        // in-memory registry kept the stale attribution (seen live — the
        // reassign updated the DB but the tenant's gallery stayed empty).
        try { engine.register(updated) } catch (e: Exception) { /* the registry refresh is best-effort */ }
        return Response.ok(
            mapOf(
                "ok" to true,
                "name" to updated.name,
                "owner" to updated.streamer,
                "creator" to updated.creator,
            ),
        ).build()
    }

    private fun moderationAction(
        name: String,
        action: String,
        actingAs: String?,
        actionFn: (String) -> Boolean,
    ): Response {
        val user = auth.requireSuperuser()
        val ok = actionFn(name)
        audit(
            actor = user.name,
            actingAs = actingAs?.trim()?.lowercase() ?: engine.registryEntry(name)?.streamer?.login?.lowercase(),
            action = action,
            target = name,
            payload = null,
        )
        return Response.ok(mapOf("ok" to ok)).build()
    }

    /** The append-only audit row (the shared [SlopAuditor]). */
    private fun audit(actor: String?, actingAs: String?, action: String, target: String?, payload: Map<String, Any?>?) {
        auditor.record(actor, actingAs, action, target, payload)
    }
}
