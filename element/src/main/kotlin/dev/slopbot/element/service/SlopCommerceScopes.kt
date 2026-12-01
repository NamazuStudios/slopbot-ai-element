package dev.slopbot.element.service

import com.google.inject.Inject
import dev.getelements.elements.sdk.Element
import dev.getelements.elements.sdk.ElementSupplier
import dev.getelements.elements.sdk.model.application.Application
import dev.getelements.elements.sdk.model.profile.Profile
import dev.getelements.elements.sdk.model.user.User
import dev.getelements.elements.sdk.util.SimpleAttributes
import dev.slopbot.element.AttrUnwrap
import jakarta.inject.Singleton

/**
 * The scope-entering constructor for [SlopCommerce] — the platform's
 * user-scoped service providers do their auth checks AT CONSTRUCTION (seen
 * live: a streamer's request died with "Unprivileged requests cannot
 * access Product SKU Schema records" because the provider resolved as the
 * user-level variant). So EVERY SlopCommerce construction happens inside
 * a synthetic SYSTEM-SUPERUSER scope, and user-targeting rides the
 * services' explicit userId parameters (the Item Ledger records the
 * target as userId and the system as the actor).
 *
 * Degrades gracefully when the element runtime is absent (the plain-JVM
 * tests): no scope, the provider's instance directly.
 */
@Singleton
class SlopCommerceScopes @Inject constructor(
    private val commerceProvider: jakarta.inject.Provider<SlopCommerce>,
) {

    private val element: Element? by lazy {
        try { ElementSupplier.getElementLocal(SlopCommerceScopes::class.java).get() } catch (_: Exception) { null }
    }

    /** The element's application id — the deployment attribute. */
    private fun applicationId(): String? = AttrUnwrap.unwrap(
        element?.getElementRecord()?.attributes()
            ?.getAttributeOptional("dev.slopbot.element.application.id")?.orElse(null)
    ) ?: null

    /** Enter the system scope and run the block with a freshly-constructed SlopCommerce. */
    fun <T> asSystem(block: (SlopCommerce) -> T): T {
        val handle = try {
            val appId = applicationId() ?: throw IllegalStateException(
                "dev.slopbot.element.application.id is not set on the deployment — the commerce surface cannot resolve the tenant's application")
            val app = Application()
            app.id = appId
            val system = User().apply {
                id = "slopbot-system"
                name = "slopbot-system"
                level = User.Level.SUPERUSER
            }
            val profile = Profile()
            profile.user = system
            profile.application = app
            // The platform's OWN services read the thread's scope via the
            // ElementScopes util — the same recipe the auth filter uses
            // (element.withScope() scopes only THIS element's beans; the
            // platform's providers never saw it — the freeze).
            val attrs = SimpleAttributes(mapOf(
                User.USER_ATTRIBUTE to system,
                Profile.PROFILE_ATTRIBUTE to profile,
                Application.APPLICATION_ATTRIBUTE to app,
            ))
            dev.getelements.elements.sdk.util.ElementScopes.builder()
                .withRegistry(element!!.getElementRegistry())
                .withAttributes(attrs)
                .withNameFrom(SlopCommerceScopes::class.java)
                .withElementsNamed("dev.getelements.elements.sdk.service")
                .build()
                .enter()
        } catch (_: Exception) { null }
        if (handle == null) return block(commerceProvider.get()) // no runtime (the tests) — the provider's instance
        handle.use { return block(commerceProvider.get()) }
    }
}
