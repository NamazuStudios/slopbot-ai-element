package dev.slopbot.element.rest

import dev.slopbot.element.service.SlopCommerceScopes
import io.swagger.v3.oas.annotations.Operation
import jakarta.inject.Inject
import jakarta.inject.Singleton
import jakarta.ws.rs.GET
import jakarta.ws.rs.Path
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response

/**
 * The inference provider introspection: the provider's OWN model list,
 * proxied through the ELM (the providers don't send CORS headers, so the
 * browser can't fetch them directly — and the stored key never leaves the
 * server).
 */
@Singleton
@Path("/inference")
@Produces(MediaType.APPLICATION_JSON)
class SlopInferenceResource @Inject constructor(
    private val scopes: SlopCommerceScopes,
    private val auth: SlopAuth,
) {

    /** The provider's model ids, provider-qualified, sorted. */
    @GET
    @Path("models")
    @Operation(summary = "List a provider's models (the ELM proxies the provider's /models)")
    fun models(@jakarta.ws.rs.core.Context request: jakarta.servlet.http.HttpServletRequest,
               @jakarta.ws.rs.QueryParam("provider") provider: String?): Response {
        auth.requireStreamerOrSuperuser(request)
        if (provider.isNullOrBlank()) {
            throw jakarta.ws.rs.WebApplicationException(
                jakarta.ws.rs.core.Response.status(400).entity(mapOf("error" to "provider required")).build())
        }
        val models = scopes.asSystem { it.listProviderModels(provider) }
        return Response.ok(mapOf("provider" to provider.trim().lowercase(), "models" to models)).build()
    }
}
