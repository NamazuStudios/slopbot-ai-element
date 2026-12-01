package dev.slopbot.element.rest

import dev.getelements.elements.sdk.Element
import dev.getelements.elements.sdk.ElementSupplier
import dev.slopbot.element.AttrUnwrap
import jakarta.inject.Singleton
import jakarta.ws.rs.GET
import jakarta.ws.rs.Path
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response

/**
 * The element-as-issuer's root surface: the OIDC discovery document at the
 * RS root (the proxy's discovery override points here — the instance's
 * root path is unavailable to elements: the static handler filters
 * dot-dirs, seen live). The jwks_uri points at the SlopResource's
 * jwks route under the /slop segment.
 */
@Singleton
@Path("")
@Produces(MediaType.APPLICATION_JSON)
class SlopOidcRootResource {

    private val element: Element = ElementSupplier.getElementLocal(SlopOidcRootResource::class.java).get()

    private fun issuer(): String {
        val elmUrl = AttrUnwrap.unwrap(
            element.getElementRecord().attributes()
                .getAttributeOptional("dev.slopbot.element.elm.url").orElse(null)
        ) ?: ""
        return elmUrl.trimEnd('/') + "/slop/api"
    }

    @GET
    @Path(".well-known/openid-configuration")
    fun discovery(): Response = Response.ok(mapOf(
        "issuer" to issuer(),
        "jwks_uri" to issuer() + "/slop/jwks.json",
    )).build()
}
