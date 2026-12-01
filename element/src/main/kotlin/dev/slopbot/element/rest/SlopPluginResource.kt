package dev.slopbot.element.rest

import jakarta.inject.Singleton
import jakarta.ws.rs.GET
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import jakarta.ws.rs.core.StreamingOutput

/**
 * The element's OWN plugin surface — the admin SPA probes the element's
 * declared roots (the RS root / the WS root) for the plugin manifest
 * BEFORE (and in addition to) the static /app/ui mount; serving here makes
 * the plugin discovery independent of the static mount's flakiness (seen
 * live: the SPA never fired the /app/ui probe and the panel 404'd).
 *
 * OPEN by design: the manifest and the plugin bundles are the same static
 * content the /app/ui mount serves unauthenticated.
 */
@Singleton
@Path("/superuser")
@Produces(MediaType.APPLICATION_JSON)
class SlopPluginResource {

    private val loader = Thread.currentThread().contextClassLoader

    private fun classpathBytes(path: String): ByteArray? = try {
        loader.getResourceAsStream(path)?.use { it.readBytes() }
    } catch (_: Exception) { null }

    /** The plugin manifest. */
    @GET
    @Path("plugin.json")
    fun manifest(): Response {
        val bytes = classpathBytes("ui/superuser/plugin.json")
            ?: return Response.status(404).build()
        return Response.ok(bytes).build()
    }

    /** A plugin bundle (the JS the SPA injects). */
    @GET
    @Path("{bundle}")
    @Produces("text/javascript")
    fun bundle(@PathParam("bundle") bundle: String): Response {
        if (!bundle.endsWith(".js") || bundle.contains("..") || bundle.contains("/")) {
            return Response.status(404).build()
        }
        val bytes = classpathBytes("ui/superuser/$bundle")
            ?: return Response.status(404).build()
        return Response.ok(StreamingOutput { out -> out.write(bytes) }).build()
    }
}
