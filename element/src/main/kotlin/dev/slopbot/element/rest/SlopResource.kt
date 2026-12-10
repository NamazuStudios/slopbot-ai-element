package dev.slopbot.element.rest

import dev.slopbot.element.dao.SlopDao
import dev.slopbot.element.dao.SlopOverlayKeyDao
import dev.slopbot.element.engine.SlopEvents
import dev.slopbot.element.model.OverlayKey
import dev.slopbot.element.model.Participant
import dev.slopbot.element.service.SlopEngine
import dev.getelements.elements.sdk.Element
import dev.getelements.elements.sdk.ElementSupplier
import jakarta.inject.Inject
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.DELETE
import jakarta.ws.rs.GET
import jakarta.ws.rs.OPTIONS
import jakarta.ws.rs.POST
import jakarta.ws.rs.PUT
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.Context
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import jakarta.ws.rs.core.StreamingOutput
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicLong

/**
 * The slop surface — every route under `/slop/api/slop`. Overlay/viewer
 * routes stay OPEN (no session): snapshot, SSE events, bundles, heartbeat,
 * end reports, cameo plays. Everything else is management: 401 anonymous /
 * 403 viewer / 200 streamer-or-superuser.
 */
@Path("/slop")
@Produces(MediaType.APPLICATION_JSON)
class SlopResource {

    // The examples' pattern: resources resolve services through the element's
    // own service locator (the Jersey runtime doesn't inject Guice directly).
    private val element: Element = ElementSupplier.getElementLocal(SlopResource::class.java).get()

    private val engine: SlopEngine by lazy { element.getServiceLocator().getInstance(SlopEngine::class.java) }
    private val oidcIdentity: dev.slopbot.element.service.SlopOidcIdentity by lazy { element.getServiceLocator().getInstance(dev.slopbot.element.service.SlopOidcIdentity::class.java) }
    private val events: SlopEvents by lazy { element.getServiceLocator().getInstance(SlopEvents::class.java) }
    private val slopDao: SlopDao by lazy { element.getServiceLocator().getInstance(SlopDao::class.java) }
    private val auth: SlopAuth by lazy { element.getServiceLocator().getInstance(SlopAuth::class.java) }
    private val overlayKeys: SlopOverlayKeyDao by lazy { element.getServiceLocator().getInstance(SlopOverlayKeyDao::class.java) }
    private val auditor: dev.slopbot.element.dao.SlopAuditor by lazy { element.getServiceLocator().getInstance(dev.slopbot.element.dao.SlopAuditor::class.java) }

    // --- open (overlay) routes -----------------------------------------------------

    @GET
    fun snapshot(
        @QueryParam("streamer") streamer: String?,
        @Context request: jakarta.servlet.http.HttpServletRequest?,
    ): Response =
        // Signed-in callers get their mineEmote per entry (served copies, the
        // cached registry untouched); anonymous gets the plain entries.
        Response.ok(engine.snapshotMap(viewer = reactionActor(request))).build()

    /** The streamer's overlay URL — creates the key on first use. Session-authed. */
    @GET
    @Path("/overlay/url")
    fun overlayUrl(@Context request: jakarta.servlet.http.HttpServletRequest): Response {
        val user = auth.requireAuthenticated(request)
        val login = user.name ?: throw SlopAuth.unauthorized()
        var stored = overlayKeys.findByStreamer(login)
        if (stored == null) {
            val bytes = ByteArray(32)
            java.security.SecureRandom().nextBytes(bytes)
            stored = OverlayKey().apply {
                streamer = login
                key = bytes.joinToString("") { "%02x".format(it) }
                createdAt = System.currentTimeMillis()
            }
            overlayKeys.put(stored)
        }
        return Response.ok(
            mapOf(
                "streamer" to login,
                "key" to stored.key,
                "url" to "/slop.html?stream=$login&k=${stored.key}",
            )
        ).build()
    }

    /** Rotate the overlay key — every existing browser source is invalidated. */
    @POST
    @Path("/overlay/rotate")
    fun rotateOverlay(@Context request: jakarta.servlet.http.HttpServletRequest): Response {
        val user = auth.requireAuthenticated(request)
        val login = user.name ?: throw SlopAuth.unauthorized()
        val bytes = ByteArray(32)
        java.security.SecureRandom().nextBytes(bytes)
        val key = bytes.joinToString("") { "%02x".format(it) }
        val existing = overlayKeys.findByStreamer(login)
        val doc = existing ?: OverlayKey().apply { streamer = login; createdAt = System.currentTimeMillis() }
        doc.key = key
        overlayKeys.put(doc)
        return Response.ok(
            mapOf("streamer" to login, "key" to key, "url" to "/slop.html?stream=$login&k=$key")
        ).build()
    }

    /** The overlay's POLLING state (the SSE can't cross the platform's
     *  fronting proxy — the keyed pages fall back to this when the event
     *  stream dies). Same key validation as the events route. */
    @GET
    @Path("/overlay/state")
    fun overlayState(@QueryParam("stream") stream: String?, @QueryParam("k") overlayKey: String?): Response {
        if (!stream.isNullOrBlank() && !overlayKey.isNullOrBlank()) {
            val stored = overlayKeys.findByStreamer(stream)?.key
            if (stored == null || stored != overlayKey) return Response.status(403).build()
        }
        return Response.ok(engine.snapshotState()).build()
    }

    @GET
    @Path("/events")
    @Produces("text/event-stream")
    fun events(
        @QueryParam("stream") stream: String?,
        @QueryParam("k") overlayKey: String?,
    ): Response {
        // The overlay's keyed path (Pod Boot Mechanics §overlay): the OBS
        // browser source carries ?stream=<login>&k=<overlay-key> — the key is
        // validated against the streamer's stored overlay key and a mismatch
        // is refused (the keyed overlay never sees the stream without it).
        // The unkeyed path stays the dashboard's own (session or open view).
        if (!stream.isNullOrBlank() && !overlayKey.isNullOrBlank()) {
            val stored = overlayKeys.findByStreamer(stream)?.key
            if (stored == null || stored != overlayKey) {
                // status-only: the class @Produces is text/event-stream — a JSON
                // entity has no writer there (the OBS source just sees the refusal)
                return Response.status(403).build()
            }
        }
        val streamOut = StreamingOutput { output -> streamEvents(output) }
        return Response.ok(streamOut)
            .header("Cache-Control", "no-cache, no-transform")
            .build()
    }

    private fun streamEvents(output: OutputStream) {
        output.write("retry: 500\n\n".toByteArray(StandardCharsets.UTF_8))
        val state = "event: state\ndata: " + jacksonJson(engine.snapshotMap()) + "\n\n"
        output.write(state.toByteArray(StandardCharsets.UTF_8))
        output.flush()
        // The subscription writes events as they broadcast; the heartbeat keeps
        // the connection warm every 15s. (The servlet container owns the read
        // side — a closed connection reaps the listener through the failure path.)
        val closer = events.subscribe { type, payload ->
            val data = "event: $type\ndata: " + jacksonJson(payload) + "\n\n"
            output.write(data.toByteArray(StandardCharsets.UTF_8))
            output.flush()
        }
        try {
            while (true) {
                Thread.sleep(15_000)
                output.write(": hb\n\n".toByteArray(StandardCharsets.UTF_8))
                output.flush()
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            // connection closed — reaped below
        } finally {
            closer.close()
            try {
                output.close()
            } catch (e: Exception) {
            }
        }
    }

    private fun jacksonJson(payload: Any?): String =
        com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(payload)

    @GET
    @Path("/bundle/{name}")
    fun bundle(@PathParam("name") name: String, @QueryParam("chained") chained: String?, @QueryParam("playId") playId: String?): Response =
        try {
            Response.ok(engine.bundle(name, chained == "1", playId)).build()
        } catch (e: Exception) {
            Response.status(400).entity(mapOf("error" to (e.message ?: "bundle failed"))).build()
        }

    @POST
    @Path("/play/{name}")
    @Consumes(MediaType.APPLICATION_JSON)
    fun play(@PathParam("name") name: String, body: Map<String, Any?>?): Response {
        // Cameo requests from a playing slop's sandbox — routed through the
        // same play() rules as chat (cooldowns, repeats, suspends). Short names
        // resolve like !slop.
        val candidates = matchSlopNames(name)
        if (candidates.size != 1) {
            return Response.status(404)
                .entity(mapOf("ok" to false, "error" to if (candidates.size > 1) "ambiguous" else "no such slop"))
                .build()
        }
        val via = body?.get("via")?.toString() ?: "deck"
        val chained = body?.get("chained") == true
        return Response.ok(mapOf("ok" to engine.play(candidates[0], via, chained))).build()
    }

    private fun matchSlopNames(asked: String): List<String> {
        val query = asked.lowercase().trim().replace(Regex("""\.js$"""), "")
        if (query.isEmpty()) return emptyList()
        // Bound public slops play only through their triggers — never by search.
        val names = engine.searchableNames().sorted()
        val exact = "$query.js"
        if (names.contains(exact)) return listOf(exact)
        val exactShort = names.filter { n ->
            val entry = engine.registryEntry(n)
            entry?.short?.lowercase() == query
        }
        if (exactShort.isNotEmpty()) return exactShort
        return names.filter { n -> query.split("-").all { token -> n.contains(token) } }
    }

    @POST
    @Path("/plays/heartbeat")
    fun heartbeat(): Response {
        engine.noteOverlayAlive()
        return Response.ok(mapOf("ok" to true)).build()
    }

    @POST
    @Path("/ended")
    @Consumes(MediaType.APPLICATION_JSON)
    fun ended(body: Map<String, Any?>?, @Context request: jakarta.servlet.http.HttpServletRequest): Response {
        val ok = engine.playEnded(
            (body?.get("name") ?: "").toString(),
            body?.get("playId")?.toString(),
        )
        return Response.ok(mapOf("ok" to ok)).build()
    }

    @OPTIONS
    @Path("/ended")
    fun endedPreflight(): Response = Response.ok().build()

    @OPTIONS
    @Path("/play/{name}")
    fun playPreflight(): Response = Response.ok().build()

    // --- management routes -----------------------------------------------------------

    @POST
    @Path("/queue/{id}/{action}")
    fun queueAction(@PathParam("id") id: String, @PathParam("action") action: String, body: Map<String, Any?>?, @Context request: jakarta.servlet.http.HttpServletRequest): Response {
        auth.requireStreamerOrSuperuser(request)
        val ok = when (SlopEngineQueueActions.of(action)) {
            SlopEngineQueueActions.PRESENT -> engine.present(id)
            SlopEngineQueueActions.DISMISS -> engine.dismiss(id)
            SlopEngineQueueActions.REJECT -> engine.reject(id)
            SlopEngineQueueActions.APPROVE -> engine.approve(id)
            SlopEngineQueueActions.RESTART -> engine.restartJob(id)
            SlopEngineQueueActions.CANCEL -> engine.cancelJob(id)
            SlopEngineQueueActions.REMOVE -> engine.remove(id)
            // The completed build's review (the workshop's Pending Approval
            // cards — the designer's ruling: the queue permits moderation).
            SlopEngineQueueActions.ACCEPT -> engine.acceptBuild(id)
            SlopEngineQueueActions.DECLINE -> engine.declineBuild(id)
            null -> throw WebApplicationException(Response.status(404).entity(mapOf("error" to "no such action")).build())
        }
        return Response.ok(mapOf("ok" to ok)).build()
    }

    @POST
    @Path("/suspend/{name}")
    @Consumes(MediaType.APPLICATION_JSON)
    fun suspend(@PathParam("name") name: String, body: Map<String, Any?>?, @Context request: jakarta.servlet.http.HttpServletRequest): Response {
        auth.requireStreamerOrSuperuser(request)
        val suspended = body?.get("suspended")?.let { it == true || it == "true" } ?: true
        return Response.ok(mapOf("ok" to engine.suspend(name, suspended))).build()
    }

    /** The NSFW flag — glassed cards in the dashboard. Streamer-or-superuser. */
    @POST
    @Path("/nsfw/{name}")
    fun setNsfw(@PathParam("name") name: String, body: Map<String, Any?>?, @Context request: jakarta.servlet.http.HttpServletRequest): Response {
        auth.requireStreamerOrSuperuser(request)
        return Response.ok(mapOf("ok" to engine.setNsfw(name, body?.get("nsfw")?.let { it == true || it == "true" } ?: true))).build()
    }

    @GET
    @Path("/triggers/{name}")
    fun getTriggers(@PathParam("name") name: String, @Context request: jakarta.servlet.http.HttpServletRequest): Response {
        auth.requireStreamerOrSuperuser(request)
        val entry = engine.registryEntry(name)
            ?: throw WebApplicationException(Response.status(404).entity(mapOf("error" to "no such slop")).build())
        return Response.ok(mapOf(
            "triggers" to entry.triggers,
            "cooldownSeconds" to entry.cooldownSeconds,
            "slopCommand" to entry.slopCommand,
            // the pane's informational readout (the 2026-12-08 rulings): the
            // original prompt, the mulligan state, and the HTTP trigger key —
            // this read is manage-gated, the ONLY surface the key ever rides
            "prompt" to engine.promptFor(name),
            "mulligan" to engine.mulliganInfo(name),
            "triggerKey" to engine.triggerKeyFor(name),
        )).build()
    }

    @POST
    @Path("/triggers/{name}")
    @Consumes(MediaType.APPLICATION_JSON)
    fun saveTriggers(@PathParam("name") name: String, body: Map<String, Any?>?, @Context request: jakarta.servlet.http.HttpServletRequest): Response {
        auth.requireStreamerOrSuperuser(request)
        val rawList = body?.get("triggers") as? List<*>
        return Response.ok(engine.setTriggers(name, rawList, body?.get("cooldownSeconds"), body?.get("slopCommand"))).build()
    }

    @POST
    @Path("/triggers/{name}/rotate-key")
    fun rotateTriggerKey(@PathParam("name") name: String, @Context request: jakarta.servlet.http.HttpServletRequest): Response {
        // The HTTP trigger key design: rotation from the pane — the previous
        // key stops working immediately.
        auth.requireStreamerOrSuperuser(request)
        val fresh = engine.rotateTriggerKey(name)
            ?: return Response.status(404).entity(mapOf("error" to "no such slop (or no key to rotate)")).build()
        return Response.ok(mapOf("ok" to true, "triggerKey" to fresh)).build()
    }

    @POST
    @Path("/triggers/{name}/test")
    @Consumes(MediaType.APPLICATION_JSON)
    fun testTriggers(@PathParam("name") name: String, body: Map<String, Any?>?, @Context request: jakarta.servlet.http.HttpServletRequest): Response {
        auth.requireStreamerOrSuperuser(request)
        if (engine.registryEntry(name) == null) {
            return Response.ok(mapOf("ok" to false, "error" to "no such slop")).build()
        }
        val matched = engine.testTriggers(name, body?.get("text")?.toString() ?: "")
        return Response.ok(mapOf("ok" to true, "matched" to matched)).build()
    }

    @POST
    @Path("/cooldown/{name}/clear")
    fun cooldownClear(@PathParam("name") name: String, @Context request: jakarta.servlet.http.HttpServletRequest): Response {
        auth.requireStreamerOrSuperuser(request)
        return Response.ok(mapOf("ok" to engine.cooldownClear(name))).build()
    }

    @POST
    @Path("/trigger/dispatch")
    @Consumes(MediaType.APPLICATION_JSON)
    fun dispatchTrigger(body: Map<String, Any?>?, @Context request: jakarta.servlet.http.HttpServletRequest): Response {
        auth.requireStreamerOrSuperuser(request)
        val event = dev.slopbot.api.slop.SlopTriggerEvent(
            type = body?.get("type")?.toString() ?: "chat",
            userId = body?.get("userId")?.toString(),
            login = body?.get("login")?.toString(),
            text = body?.get("text")?.toString(),
            mod = body?.get("mod") == true,
            broadcaster = body?.get("broadcaster") == true,
            first = body?.get("first") == true,
            viewers = (body?.get("viewers") as? Number)?.toInt(),
            bits = (body?.get("bits") as? Number)?.toInt(),
            tier = (body?.get("tier") as? Number)?.toInt(),
            months = (body?.get("months") as? Number)?.toInt(),
            rewardId = body?.get("rewardId")?.toString(),
            synthetic = true,
        )
        return Response.ok(mapOf("ok" to engine.dispatchTrigger(event))).build()
    }

    @GET
    @Path("/config")
    fun configEcho(@Context request: jakarta.servlet.http.HttpServletRequest): Response {
        auth.requireStreamerOrSuperuser(request)
        return Response.ok(engine.config.snapshot()).build()
    }

    @POST
    @Path("/config")
    @Consumes(MediaType.APPLICATION_JSON)
    fun config(body: Map<String, Any?>?, @Context request: jakarta.servlet.http.HttpServletRequest): Response {
        auth.requireStreamerOrSuperuser(request)
        val result = engine.config.configure(body ?: emptyMap())
        return Response.ok(
            if (result.ok) {
                mapOf("ok" to true, "applied" to result.applied, "config" to engine.config.snapshot())
            } else {
                mapOf("ok" to false, "error" to result.error)
            },
        ).build()
    }

    @POST
    @Path("/plays/stop")
    fun stopCurrentPlay(@Context request: jakarta.servlet.http.HttpServletRequest): Response {
        // The 2026-12-09 ruling: the CURRENT slop leaves the stage NOW; the
        // queue behind it is untouched and the next play takes the stage.
        auth.requireStreamerOrSuperuser(request)
        return Response.ok(engine.stopCurrentPlay()).build()
    }

    @POST
    @Path("/plays/cancel-all")
    fun cancelAllPlays(@Context request: jakarta.servlet.http.HttpServletRequest): Response {
        // The 2026-12-09 ruling: IMMEDIATE cancellation of ALL playback —
        // the current slop leaves the stage and the upcoming queue drains.
        auth.requireStreamerOrSuperuser(request)
        return Response.ok(engine.cancelAllPlays()).build()
    }

    @POST
    @Path("/plays/pause")
    fun pause(@Context request: jakarta.servlet.http.HttpServletRequest): Response {
        auth.requireStreamerOrSuperuser(request)
        return Response.ok(mapOf("ok" to engine.setPaused(true))).build()
    }

    @POST
    @Path("/plays/resume")
    fun resume(@Context request: jakarta.servlet.http.HttpServletRequest): Response {
        auth.requireStreamerOrSuperuser(request)
        return Response.ok(mapOf("ok" to engine.setPaused(false))).build()
    }

    @POST
    @Path("/plays/remove")
    @Consumes(MediaType.APPLICATION_JSON)
    fun playsRemove(body: Map<String, Any?>?, @Context request: jakarta.servlet.http.HttpServletRequest): Response {
        auth.requireStreamerOrSuperuser(request)
        return Response.ok(mapOf("ok" to engine.playRemove((body?.get("name") ?: "").toString()))).build()
    }

    /** The element's own OIDC discovery (the proxy's contract: <issuer>/.well-known/… —
     *  the instance's root carries the static copy; this serves the same at the issuer's own root). */
    @GET
    @Path("/.well-known/openid-configuration")
    fun discovery(): Response = Response.ok(mapOf(
        "issuer" to oidcIdentity.issuer(),
        "jwks_uri" to oidcIdentity.issuer() + "/slop/jwks.json",
    )).build()

    /** The JWKS for the pod tokens (the proxy's discovery points here). */
    @GET
    @Path("jwks.json")
    fun jwksSlop(): Response = Response.ok(oidcIdentity.jwks()).build()

    @POST
    @Path("/pending/approve/{name}")
    fun pendingApprove(@PathParam("name") name: String, @Context request: jakarta.servlet.http.HttpServletRequest): Response {
        auth.requireStreamerOrSuperuser(request)
        return Response.ok(mapOf("ok" to engine.approvePending(name))).build()
    }

    // --- the workshop's queue controls --------------------------------------

    /** Stop/delete a build (a queued item leaves; a generating one fails + credits back). */
    @POST
    @Path("/queue/{id}/cancel")
    fun cancelQueued(@PathParam("id") id: String, @Context request: jakarta.servlet.http.HttpServletRequest): Response {
        auth.requireStreamerOrSuperuser(request)
        return Response.ok(engine.cancelItem(id)).build()
    }

    /** The mulligan: re-queue a FAILED build with an optionally-edited prompt. */
    @POST
    @Path("/queue/{id}/regenerate")
    @Consumes(MediaType.APPLICATION_JSON)
    fun regenerate(@PathParam("id") id: String, body: Map<String, Any?>?, @Context request: jakarta.servlet.http.HttpServletRequest): Response {
        auth.requireStreamerOrSuperuser(request)
        return Response.ok(engine.regenerateItem(id, body?.get("prompt")?.toString())).build()
    }

    // The templates feature was REMOVED outright (the 2026-12-09 ruling:
    // "remove the template feature altogether in workshop") — the REST
    // routes, the engine surface, and the workshop UI are all gone.

    @POST
    @Path("/regenerate/{name}")
    @Consumes(MediaType.APPLICATION_JSON)
    fun regenerateSlop(@PathParam("name") name: String, @Context request: jakarta.servlet.http.HttpServletRequest): Response {
        // The regenerate ruling (2026-12-08): re-run the build from the slop's
        // ORIGINAL prompt. Within the mulligan grace window up to 5 are free;
        // beyond it, each bills the streamer's slop account (fail-closed).
        val user = auth.requireStreamerOrSuperuser(request)
        return Response.ok(engine.regenerateSlop(name, Participant(login = user.name, displayName = user.displayName))).build()
    }

    @POST
    @Path("/title/{name}")
    @Consumes(MediaType.APPLICATION_JSON)
    fun renameSlop(
        @PathParam("name") name: String,
        body: Map<String, Any?>?,
        @Context request: jakarta.servlet.http.HttpServletRequest,
    ): Response {
        auth.requireStreamerOrSuperuser(request)
        // The pane's pencil edit (the 2026-12-08 ruling): the display title
        // patches through the same write-through the properties ride.
        val title = body?.get("title")?.toString()?.trim()
            ?: throw WebApplicationException(Response.status(400).entity(mapOf("error" to "title is required")).build())
        return Response.ok(mapOf("ok" to engine.setTitle(name, title))).build()
    }

    @POST
    @Path("/pending/reject/{name}")
    @Consumes(MediaType.APPLICATION_JSON)
    fun pendingReject(
        @PathParam("name") name: String,
        body: Map<String, Any?>?,
        @Context request: jakarta.servlet.http.HttpServletRequest,
    ): Response {
        auth.requireStreamerOrSuperuser(request)
        // The 2026-12-07 ruling: Reject RETAINS the slop (glassed, re-approvable),
        // the optional reason is recorded in the slop's remarks; {"delete": true}
        // rejects AND soft-deletes (hidden, copy retained).
        val reason = body?.get("reason")?.toString()
        val andDelete = body?.get("delete") == true
        val ok = if (andDelete) engine.rejectAndDelete(name, reason) else engine.rejectPending(name, reason)
        return Response.ok(mapOf("ok" to ok)).build()
    }

    @POST
    @Path("/delete/{name}")
    fun delete(@PathParam("name") name: String, @Context request: jakarta.servlet.http.HttpServletRequest): Response {
        auth.requireStreamerOrSuperuser(request)
        return Response.ok(mapOf("ok" to engine.deleteSlop(name))).build()
    }

    @POST
    @Path("/build")
    @Consumes(MediaType.APPLICATION_JSON)
    fun build(body: Map<String, Any?>?, @Context request: jakarta.servlet.http.HttpServletRequest): Response {
        auth.requireStreamerOrSuperuser(request)
        return Response.ok(mapOf("ok" to engine.buildDirect(body?.get("text")?.toString()))).build()
    }

    /** The formal build entry: the session user is the creator, the workshop's
     *  per-build overrides ride along. */
    @POST
    @Path("/generate")
    @Consumes(MediaType.APPLICATION_JSON)
    fun generate(body: Map<String, Any?>?, @Context request: jakarta.servlet.http.HttpServletRequest): Response {
        val user = auth.requireStreamerOrSuperuser(request)
        val overrides = linkedMapOf<String, Any?>()
        body?.get("moderationLevel")?.let { overrides["moderationLevel"] = it }
        body?.get("model")?.let { overrides["model"] = it }
        body?.get("agentNotes")?.let { overrides["agentNotes"] = it }
        body?.get("maxSeconds")?.let { overrides["maxSeconds"] = it }
        return Response.ok(
            mapOf("ok" to engine.generate(
                text = body?.get("text")?.toString(),
                user = Participant(login = user.name, displayName = user.displayName),
                overrides = overrides.ifEmpty { null },
            ))
        ).build()
    }

    /** The agent's build brief — the same payload the MCP builds.next verb
     *  returns, streamer-scoped so a human (or the dashboard) can drive the
     *  loop without the pod's OIDC chain. */
    @POST
    @Path("/builds/next")
    @Consumes(MediaType.APPLICATION_JSON)
    fun buildsNext(@Context request: jakarta.servlet.http.HttpServletRequest): Response {
        auth.requireStreamerOrSuperuser(request)
        val brief = engine.generationBrief()
        return Response.ok(brief ?: mapOf("empty" to true, "message" to "no build is waiting")).build()
    }

    /** The agent reports a build failure (the manual path of MCP builds.fail). */
    @POST
    @Path("/builds/fail")
    @Consumes(MediaType.APPLICATION_JSON)
    fun buildsFail(body: Map<String, Any?>?, @Context request: jakarta.servlet.http.HttpServletRequest): Response {
        auth.requireStreamerOrSuperuser(request)
        return Response.ok(mapOf("ok" to engine.failGeneration(body?.get("reason")?.toString()))).build()
    }

    /** The manual build path: create a slop from code directly (the same
     *  bouncer + meta pipeline the MCP slops.create verb runs). The demo's
     *  agent stand-in; the pod's real path stays MCP. */
    @POST
    @Path("/create")
    @Consumes(MediaType.APPLICATION_JSON)
    fun create(body: Map<String, Any?>?, @Context request: jakarta.servlet.http.HttpServletRequest): Response {
        val user = auth.requireStreamerOrSuperuser(request)
        val code = body?.get("code")?.toString()
            ?: throw WebApplicationException(Response.status(400).entity(mapOf("error" to "code is required")).build())
        val name = engine.createSlop(
            code = code,
            creator = Participant(login = user.name, displayName = user.displayName),
            streamerLogin = user.name ?: "",
        )
        return Response.ok(mapOf("name" to name, "moderation" to "PENDING")).build()
    }

    // --- publishing, share links & the public gallery (pass 2) -----------------------

    /** The owner's publish / unpublish. A non-owner streamer gets 403; the
     *  superuser may act on any slop. Every state change is audited. */
    @POST
    @Path("/{name}/visibility")
    @Consumes(MediaType.APPLICATION_JSON)
    fun setVisibility(
        @PathParam("name") name: String,
        body: Map<String, Any?>?,
        @Context request: jakarta.servlet.http.HttpServletRequest,
    ): Response {
        val entry = engine.registryEntry(name)
        auth.requireStreamerOrSuperuser(request, entry?.streamer?.login)
        val visibility = body?.get("visibility")?.toString()
            ?: throw WebApplicationException(Response.status(400).entity(mapOf("error" to "visibility is required")).build())
        val result = engine.setVisibility(name, visibility)
        if (result["ok"] != true) {
            return Response.status(409).entity(result).build()
        }
        auditor.record(
            actor = auth.currentUser(request)?.name,
            actingAs = null,
            action = "visibility",
            target = name,
            payload = mapOf("visibility" to visibility),
        )
        return Response.ok(result).build()
    }

    /** The owner's share-token rotation — the previous link dies instantly. */
    @POST
    @Path("/{name}/share/rotate")
    fun rotateShareToken(@PathParam("name") name: String, @Context request: jakarta.servlet.http.HttpServletRequest): Response {
        val entry = engine.registryEntry(name)
        auth.requireStreamerOrSuperuser(request, entry?.streamer?.login)
        val result = engine.rotateShareToken(name)
        if (result["ok"] != true) return Response.status(409).entity(result).build()
        auditor.record(actor = auth.currentUser(request)?.name, actingAs = null, action = "share-rotate", target = name, payload = null)
        return Response.ok(result).build()
    }

    /** The owner's share-link readout (manage-gated — the token never rides an open surface). */
    @GET
    @Path("/{name}/share")
    fun shareLink(@PathParam("name") name: String, @Context request: jakarta.servlet.http.HttpServletRequest): Response {
        val entry = engine.registryEntry(name)
        auth.requireStreamerOrSuperuser(request, entry?.streamer?.login)
        val result = engine.shareLink(name)
        if (result["ok"] != true) return Response.status(409).entity(result).build()
        return Response.ok(result).build()
    }

    /** The canonical share link `/slop/<name-or-token>` — a redirect to the
     *  open share page (the single-segment template loses to every literal
     *  route under /slop, so it never shadows them). */
    @GET
    @Path("/{tokenOrName}")
    fun shareRedirect(@PathParam("tokenOrName") tokenOrName: String): Response =
        Response.status(307).location(java.net.URI.create("/share.html?s=" + java.net.URLEncoder.encode(tokenOrName, "UTF-8"))).build()

    /** The share page payload — OPEN: a token resolves any non-private slop,
     *  the canonical name only a PUBLIC one. 404 for private/retired. */
    @GET
    @Path("/share/{tokenOrName}")
    fun sharePayload(
        @PathParam("tokenOrName") tokenOrName: String,
        @Context request: jakarta.servlet.http.HttpServletRequest?,
    ): Response {
        // The viewer is optional — anonymous sees the tally, no mineEmote.
        val payload = engine.sharePayload(tokenOrName, viewer = reactionActor(request))
            ?: return Response.status(404).entity(mapOf("error" to "no such slop")).build()
        return Response.ok(payload).build()
    }

    /** The open public gallery — every PUBLIC slop, filtered and ranked. */
    @GET
    @Path("/public")
    fun publicGallery(
        @QueryParam("sort") sort: String?,
        @QueryParam("q") q: String?,
        @QueryParam("tags") tags: String?,
        @QueryParam("moderationLevel") moderationLevel: String?,
        @QueryParam("nsfw") nsfw: String?,
        @QueryParam("scope") scope: String?,
        @QueryParam("cursor") cursorRaw: String?,
        @QueryParam("limit") limitRaw: String?,
        @Context request: jakarta.servlet.http.HttpServletRequest?,
    ): Response {
        // Anonymous → the public scopes only, and no mineEmote on any card.
        val me = auth.currentUser(request)
        val result = engine.publicGallery(
            sort = sort,
            q = q,
            tags = tags?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }?.ifEmpty { null },
            moderationLevel = moderationLevel,
            nsfw = nsfw?.equals("true", ignoreCase = true) ?: false,
            scope = scope,
            cursor = cursorRaw?.toIntOrNull() ?: 0,
            limit = limitRaw?.toIntOrNull() ?: 24,
            channel = me?.name,
            viewer = me?.let { reactionActor(request) },
        )
        return Response.ok(result).build()
    }


    /** Report a public slop from its share page — files into the superuser
     *  queue (an audit row); the queue's verdict actions apply from there. */
    @POST
    @Path("/report/{name}")
    @Consumes(MediaType.APPLICATION_JSON)
    fun report(@PathParam("name") name: String, body: Map<String, Any?>?, @Context request: jakarta.servlet.http.HttpServletRequest): Response {
        val user = auth.requireAuthenticated(request)
        if (engine.registryEntry(name) == null && engine.publicCard(name) == null) {
            return Response.status(404).entity(mapOf("error" to "no such slop")).build()
        }
        auditor.record(
            actor = user.name,
            actingAs = null,
            action = "report",
            target = name,
            payload = mapOf("reason" to body?.get("reason")?.toString(), "via" to "share-page"),
        )
        return Response.ok(mapOf("ok" to true)).build()
    }

    // --- trigger assignments (pass 3) — using a public slop on this channel ----------

    /** My bindings and bookmarks, each with the slop's card data. */
    @GET
    @Path("/bindings")
    fun bindings(@Context request: jakarta.servlet.http.HttpServletRequest): Response {
        val user = auth.requireAuthenticated(request)
        return Response.ok(mapOf("bindings" to engine.bindings(user.name ?: ""))).build()
    }

    /** Create or edit my binding on a public slop — the only "import" there is. */
    @PUT
    @Path("/bindings/{name}")
    @Consumes(MediaType.APPLICATION_JSON)
    fun upsertBinding(
        @PathParam("name") name: String,
        body: Map<String, Any?>?,
        @Context request: jakarta.servlet.http.HttpServletRequest,
    ): Response {
        val user = auth.requireAuthenticated(request)
        val result = engine.upsertBinding(
            channel = user.name ?: "",
            name = name,
            triggersRaw = body?.get("triggers") as? List<*>,
            cooldownSeconds = body?.get("cooldownSeconds"),
            enabled = body?.get("enabled"),
            bookmarked = body?.get("bookmarked"),
        )
        if (result["ok"] != true) return Response.status(409).entity(result).build()
        auditor.record(
            actor = user.name, actingAs = null, action = "assign", target = name,
            payload = mapOf("bookmarked" to result["binding"].let { (it as Map<*, *>)["bookmarked"] }),
        )
        return Response.ok(result).build()
    }

    /** Remove my binding — the slop stops playing on this channel. */
    @DELETE
    @Path("/bindings/{name}")
    fun removeBinding(@PathParam("name") name: String, @Context request: jakarta.servlet.http.HttpServletRequest): Response {
        val user = auth.requireAuthenticated(request)
        val result = engine.removeBinding(user.name ?: "", name)
        if (result["ok"] != true) return Response.status(404).entity(result).build()
        auditor.record(actor = user.name, actingAs = null, action = "unassign", target = name, payload = null)
        return Response.ok(result).build()
    }

    /** One public slop's card — OPEN; 404 unless public. */
    @GET
    @Path("/public/{name}")
    fun publicCard(
        @PathParam("name") name: String,
        @Context request: jakarta.servlet.http.HttpServletRequest?,
    ): Response {
        val card = engine.publicCard(name, viewer = reactionActor(request))
            ?: return Response.status(404).entity(mapOf("error" to "no such slop")).build()
        return Response.ok(card).build()
    }

    // --- reactions (the slop-reactions design, GREENLIT 2026-12-10, pass 2) --------
    //
    // One reaction per user per slop: PUT casts or switches, DELETE clears,
    // GET reads the tally (open — mineEmote with a session). The engine's
    // error slugs map 1:1 onto statuses; the write cap answers 429.

    /** The acting user as the reactions' identity — null when anonymous. */
    private fun reactionActor(request: jakarta.servlet.http.HttpServletRequest?): dev.slopbot.element.model.ReactionActor? {
        val user = auth.currentUser(request) ?: return null
        return dev.slopbot.element.model.ReactionActor(
            id = user.id ?: user.name ?: "",
            login = user.name,
            superuser = auth.isSuperuser(user),
        )
    }

    /** The engine's reaction error slug → the HTTP status. */
    private fun reactionStatus(result: Map<String, Any?>): Response = when (result["error"]) {
        "unknown emote" -> Response.status(400).entity(result).build()
        "no such slop" -> Response.status(404).entity(result).build()
        "not reactable" -> Response.status(403).entity(result).build()
        "slow down" -> Response.status(429).entity(result).build()
        else -> Response.ok(result).build()
    }

    /** Cast or switch my reaction — `{ "emote": "laugh" }`, case-insensitive. */
    @PUT
    @Path("/{name}/reaction")
    @Consumes(MediaType.APPLICATION_JSON)
    fun putReaction(
        @PathParam("name") name: String,
        body: Map<String, Any?>?,
        @Context request: jakarta.servlet.http.HttpServletRequest,
    ): Response {
        val user = auth.requireAuthenticated(request)
        val actor = dev.slopbot.element.model.ReactionActor(
            id = user.id ?: user.name ?: "",
            login = user.name,
            superuser = auth.isSuperuser(user),
        )
        return reactionStatus(engine.react(name, actor, body?.get("emote")?.toString()))
    }

    /** Clear my reaction — idempotent (already-clear answers 200). */
    @DELETE
    @Path("/{name}/reaction")
    fun deleteReaction(
        @PathParam("name") name: String,
        @Context request: jakarta.servlet.http.HttpServletRequest,
    ): Response {
        val user = auth.requireAuthenticated(request)
        val actor = dev.slopbot.element.model.ReactionActor(
            id = user.id ?: user.name ?: "",
            login = user.name,
            superuser = auth.isSuperuser(user),
        )
        return reactionStatus(engine.unreact(name, actor))
    }

    /** The tally — OPEN; `mineEmote` rides along when the caller is signed in. */
    @GET
    @Path("/{name}/reactions")
    fun getReactions(
        @PathParam("name") name: String,
        @Context request: jakarta.servlet.http.HttpServletRequest?,
    ): Response = reactionStatus(engine.reactionsOf(name, viewer = reactionActor(request)))
}
