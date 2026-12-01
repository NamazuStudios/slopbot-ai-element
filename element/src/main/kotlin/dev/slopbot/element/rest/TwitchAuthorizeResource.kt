package dev.slopbot.element.rest

import dev.getelements.elements.sdk.Element
import dev.getelements.elements.sdk.ElementSupplier
import dev.slopbot.element.dao.SlopTwitchAuthDao
import dev.slopbot.element.model.TwitchAuth
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.GET
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

/**
 * The Twitch bot authorization (Pod Boot Mechanics §credentials): the BOT
 * is a SECOND Twitch user — its own account, entirely separate from the
 * operator who performs the connect and from the streamer whose channel the
 * bot serves. The operator connects it once from the admin panel; the bot's
 * own Twitch account approves the consent screen; the ELM holds the token
 * and injects it at dispatch (`SLOP_TWITCH_*`) into every worker pod. The
 * bot posts chat in the streamer's channel AS THE BOT and listens to
 * EventSub there — the streamer must grant the bot moderator for the
 * redemption/follow scopes to function.
 *
 * Flow: the admin panel's `Connect bot` → the Twitch consent screen (the
 * browser logs in AS the bot) → `GET /slop/api/twitch/callback?code=...` →
 * token exchange → stored as the global bot record → the dispatch reads it.
 * Without one, pods run with anonymous chat capture and dormant EventSub.
 */
@Path("/twitch")
@Produces(MediaType.APPLICATION_JSON)
class TwitchAuthorizeResource {

    private val log = org.slf4j.LoggerFactory.getLogger(TwitchAuthorizeResource::class.java)

    private val element: Element = ElementSupplier.getElementLocal(TwitchAuthorizeResource::class.java).get()

    private val auth: SlopAuth by lazy { element.getServiceLocator().getInstance(SlopAuth::class.java) }
    private val twitchAuthDao: SlopTwitchAuthDao by lazy { element.getServiceLocator().getInstance(SlopTwitchAuthDao::class.java) }

    companion object {
        private val SCOPES = listOf(
            "channel:read:redemptions", "channel:manage:redemptions",
            "user:write:chat", "moderator:read:followers",
        )
        private const val AUTHORIZE_URL = "https://id.twitch.tv/oauth2/authorize"
        private const val TOKEN_URL = "https://id.twitch.tv/oauth2/token"
        private const val REVOKE_URL = "https://id.twitch.tv/oauth2/revoke"
        private const val ME_URL = "https://api.twitch.tv/helix/users"
    }

    /** The app credentials from the element attributes (the same Twitch app the login uses). */
    private fun providerCredentials(): AppCredentials? {
        val elementRecord = element.getElementRecord()
        val attrs = elementRecord.attributes()
        fun attr(name: String): String? =
            dev.slopbot.element.AttrUnwrap.unwrap(attrs.getAttributeOptional(name).orElse(null))
        val clientId = attr("dev.slopbot.element.twitch.app.client-id") ?: return null
        val clientSecret = attr("dev.slopbot.element.twitch.app.client-secret") ?: return null
        return AppCredentials(clientId, clientSecret)
    }

    /** The Twitch app credentials (the OIDC provider record's client id/secret pair). */
    private data class AppCredentials(val clientId: String, val clientSecret: String)

    /** Parse an application/x-www-form-urlencoded body. */
    private fun parseForm(body: String): Map<String, String> =
        body.split('&').mapNotNull { pair ->
            val kv = pair.split('=', limit = 2)
            if (kv.size == 2) URLDecoder.decode(kv[0], Charsets.UTF_8) to URLDecoder.decode(kv[1], Charsets.UTF_8) else null
        }.toMap()

    /** Parse the Helix /users response's first entry. */
    private fun parseHelixUser(body: String): Map<String, String>? = try {
        val mapper = com.fasterxml.jackson.databind.ObjectMapper()
        val root = mapper.readTree(body)
        val user = root.get("data").get(0)
        mapOf(
            "id" to (user.get("id")?.asText() ?: ""),
            "login" to (user.get("login")?.asText() ?: ""),
            "display_name" to (user.get("display_name")?.asText() ?: ""),
        )
    } catch (e: Exception) {
        null
    }

    /**
     * Step 1: the session-authed authorize redirect. The `state` carries the
     * streamer login through the consent screen (CSRF-safe enough for the
     * one-time authorization; the callback re-authenticates the session).
     */
    @GET
    @Path("authorize")
    fun authorize(@jakarta.ws.rs.core.Context request: jakarta.servlet.http.HttpServletRequest): Response {
        val user = auth.currentUser(request) ?: throw SlopAuth.unauthorized()
        val app = providerCredentials() ?: throw SlopAuth.unauthorized()
        return Response.temporaryRedirect(URI(authorizeUrl(app, stateToken(user.name ?: "operator", app.clientSecret)))).build()
    }

    /**
     * The authorize URL itself — the control-panel plugin fetches this
     * (Elements-session-authed) and sends the browser straight to
     * id.twitch.tv, so the OIDC walkthrough starts at Twitch, not at the
     * element's own redirect hop (which a bare navigation can't
     * authenticate).
     */
    @GET
    @Path("authorize-url")
    fun authorizeUrl(@jakarta.ws.rs.core.Context request: jakarta.servlet.http.HttpServletRequest): Response {
        val user = auth.currentUser(request) ?: throw SlopAuth.unauthorized()
        val app = providerCredentials() ?: throw SlopAuth.unauthorized()
        return Response.ok(mapOf(
            "authorizeUrl" to authorizeUrl(app, stateToken(user.name ?: "operator", app.clientSecret)),
            "redirectUri" to callbackUri(),
        )).build()
    }

    private fun authorizeUrl(app: AppCredentials, state: String): String =
        "$AUTHORIZE_URL?client_id=${app.clientId}&redirect_uri=${URLEncoder.encode(callbackUri(), Charsets.UTF_8)}" +
            "&response_type=code&scope=${URLEncoder.encode(SCOPES.joinToString(" "), Charsets.UTF_8)}&state=$state"

    /**
     * Step 2: the callback. NO session required — the operator's browser
     * leg ends at Twitch, and the return leg authenticates purely by the
     * signed state (CSRF + freshness, HMAC'd with the app secret). That is
     * what decouples the bot from whoever clicked Connect: the operator
     * never needs a dashboard session, and the consenting account is the
     * bot. Exchanges the code, resolves the bot identity, stores the global
     * bot record.
     */
    @GET
    @Path("callback")
    fun callback(@jakarta.ws.rs.core.Context request: jakarta.servlet.http.HttpServletRequest): Response {
        val app = providerCredentials() ?: run { log.info("bot callback: no app credentials"); return callbackRedirect("failed-credentials") }
        if (request.getParameter("error") != null) {
            log.info("bot callback: Twitch refused: {}", request.getParameter("error_description"))
            return callbackRedirect("failed-twitch-refused")
        }
        val code = request.getParameter("code") ?: run { log.info("bot callback: no code"); return callbackRedirect("failed-no-code") }
        if (!verifyState(request.getParameter("state"), app.clientSecret)) {
            log.info("bot callback: the signed state did not verify (expired/mangled/forged)")
            return callbackRedirect("failed-state")
        }
        val form = mapOf(
            "client_id" to app.clientId,
            "client_secret" to app.clientSecret,
            "code" to code,
            "grant_type" to "authorization_code",
            "redirect_uri" to callbackUri(),
        )
        val client = HttpClient.newHttpClient()
        val tokenReq = HttpRequest.newBuilder()
            .uri(URI.create(TOKEN_URL))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(form.entries.joinToString("&") { (k, v) ->
                "${URLEncoder.encode(k, Charsets.UTF_8)}=${URLEncoder.encode(v, Charsets.UTF_8)}"
            }))
            .build()
        val tokenResp = client.send(tokenReq, HttpResponse.BodyHandlers.ofString())
        if (tokenResp.statusCode() != 200) {
            log.info("bot callback: the token exchange failed ({}) {}", tokenResp.statusCode(), tokenResp.body().take(300))
            return callbackRedirect("failed-exchange-${tokenResp.statusCode()}")
        }
        val tokens = try {
            // Twitch's token endpoint answers JSON (application/json) — the
            // old form parse silently lost every field (200 + no access_token
            // → failed-no-token).
            val node = com.fasterxml.jackson.databind.ObjectMapper().readTree(tokenResp.body())
            mapOf(
                "access_token" to node.get("access_token")?.asText(),
                "refresh_token" to node.get("refresh_token")?.asText(),
                "scope" to node.get("scope")?.asText(),
                "expires_in" to node.get("expires_in")?.asText(),
            )
        } catch (_: Exception) {
            log.info("bot callback: could not parse the token response body: {}", tokenResp.body().take(300))
            emptyMap()
        }
        val accessToken = tokens["access_token"] ?: run {
            log.info("bot callback: the token response carried no access_token")
            return callbackRedirect("failed-no-token")
        }

        val meReq = HttpRequest.newBuilder()
            .uri(URI.create(ME_URL))
            .header("Authorization", "Bearer $accessToken")
            .header("Client-Id", app.clientId)
            .GET()
            .build()
        val meResp = client.send(meReq, HttpResponse.BodyHandlers.ofString())
        if (meResp.statusCode() != 200) log.info("bot callback: the helix users lookup failed ({}) {}", meResp.statusCode(), meResp.body().take(300))
        val me = parseHelixUser(meResp.body()) ?: return callbackRedirect("failed-helix-${meResp.statusCode()}")

        // The consenting Twitch account IS the bot — a second user, entirely
        // separate from the operator whose session performed the connect and
        // from the streamer whose channel the bot serves. Store it as the
        // global bot record (streamer == "" sentinel); the dispatch hands
        // these credentials to every worker pod.
        val authDoc = TwitchAuth()
        authDoc.streamer = ""
        authDoc.accessToken = accessToken
        authDoc.refreshToken = tokens["refresh_token"] ?: ""
        authDoc.scope = tokens["scope"] ?: SCOPES.joinToString(" ")
        authDoc.broadcasterId = me["id"] ?: ""
        authDoc.broadcasterLogin = me["login"] ?: ""
        authDoc.broadcasterDisplayName = me["display_name"] ?: ""
        authDoc.obtainedAt = System.currentTimeMillis()
        authDoc.expiresAt = System.currentTimeMillis() + (tokens["expires_in"]?.toLongOrNull() ?: 14400) * 1000
        twitchAuthDao.put(authDoc)

        return callbackRedirect("authorized")
    }

    /** The bot's stored credentials (the dispatch reads these). */
    @GET
    @Path("status")
    fun status(@jakarta.ws.rs.core.Context request: jakarta.servlet.http.HttpServletRequest): Response {
        auth.currentUser(request) ?: throw SlopAuth.unauthorized()
        val bot = twitchAuthDao.findBot()
        val body = linkedMapOf<String, Any?>(
            "authorized" to (bot != null),
            "broadcasterLogin" to (bot?.broadcasterLogin ?: ""),
            "obtainedAt" to (bot?.obtainedAt ?: 0L),
        )
        return Response.ok(body).build()
    }

    /** The Twitch avatar for a login (the bot's Helix credentials; 302 to the CDN image). */
    @GET
    @Path("avatar/{login}")
    fun avatar(@jakarta.ws.rs.core.Context request: jakarta.servlet.http.HttpServletRequest,
               @PathParam("login") login: String): Response {
        auth.currentUser(request) ?: throw SlopAuth.unauthorized()
        val bot = twitchAuthDao.findBot()
        val clientId = providerCredentials()?.clientId
        if (bot == null || clientId.isNullOrEmpty()) return Response.status(404).build()
        val client = HttpClient.newHttpClient()
        val req = HttpRequest.newBuilder()
            .uri(URI.create("https://api.twitch.tv/helix/users?login=${URLEncoder.encode(login, Charsets.UTF_8)}"))
            .header("Authorization", "Bearer ${bot.accessToken}")
            .header("Client-Id", clientId)
            .GET()
            .build()
        val resp = client.send(req, HttpResponse.BodyHandlers.ofString())
        if (resp.statusCode() != 200) return Response.status(404).build()
        val me = parseHelixUser(resp.body()) ?: return Response.status(404).build()
        val image = me["profile_image_url"] ?: return Response.status(404).build()
        return Response.temporaryRedirect(URI.create(image)).build()
    }

    /**
     * Disconnect the bot: the stored credentials are dropped (Twitch's
     * revocation endpoint is called best-effort) and the status flips to
     * unauthorized. The pod simply runs without chat-posting/EventSub until
     * a fresh authorization round-trip.
     */
    @POST
    @Path("revoke")
    fun revoke(@jakarta.ws.rs.core.Context request: jakarta.servlet.http.HttpServletRequest): Response {
        auth.currentUser(request) ?: throw SlopAuth.unauthorized()
        val bot = twitchAuthDao.findBot()
        if (bot != null) {
            try {
                val clientId = providerCredentials()?.clientId ?: ""
                val client = HttpClient.newHttpClient()
                val req = HttpRequest.newBuilder()
                    .uri(URI.create(REVOKE_URL))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(
                        "client_id=${URLEncoder.encode(clientId, Charsets.UTF_8)}" +
                        "&token=${URLEncoder.encode(bot.accessToken, Charsets.UTF_8)}"))
                    .build()
                client.send(req, HttpResponse.BodyHandlers.discarding())
            } catch (_: Exception) {
                // best-effort — the local record is dropped regardless
            }
            twitchAuthDao.delete("")
        }
        return Response.ok(mapOf("authorized" to false)).build()
    }

    private fun callbackRedirect(flag: String): Response =
        Response.temporaryRedirect(URI("/twitch-callback.html?result=$flag")).build()

    /** A signed, 10-minute state token: base64url(payload) + "." + HMAC. */
    private fun stateToken(operator: String, secret: String): String {
        val payload = "$operator|${System.currentTimeMillis() + 10 * 60 * 1000}"
        return java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(payload.toByteArray(Charsets.UTF_8)) + "." + hmac(payload, secret)
    }

    /** Verify the state: the HMAC must match and the token must be unexpired. */
    private fun verifyState(state: String?, secret: String): Boolean {
        if (state.isNullOrBlank() || !state.contains('.')) return false
        val idx = state.lastIndexOf('.')
        val payload = try {
            String(java.util.Base64.getUrlDecoder().decode(state.substring(0, idx)), Charsets.UTF_8)
        } catch (_: Exception) { return false }
        val expiry = payload.substringAfterLast('|', "").toLongOrNull() ?: return false
        return expiry > System.currentTimeMillis() && hmac(payload, secret) == state.substring(idx + 1)
    }

    private fun hmac(payload: String, secret: String): String {
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(payload.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    /** The registered redirect: the ELM's public REST root + the callback path. */
    private fun callbackUri(): String {
        val elementRecord = element.getElementRecord()
        val raw = elementRecord.attributes().getAttributeOptional("dev.slopbot.element.elm.url").orElse(null)
        val base = dev.slopbot.element.AttrUnwrap.unwrap(raw) ?: ""
        val trimmed = (base.ifEmpty { "http://localhost:8080" }).replace("/+$", "")
        return "$trimmed/slop/api/twitch/callback"
    }
}
