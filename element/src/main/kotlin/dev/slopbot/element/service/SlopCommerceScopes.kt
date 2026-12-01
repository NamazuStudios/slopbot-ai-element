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
 * The scope-entering constructor for [SlopCommerce] — for the contexts
 * with NO request scope (the watchdog thread, the event consumers): enter
 * an explicit ElementScope for the target user, THEN construct the
 * per-request commerce ops inside it, so their platform-service
 * injections resolve with the scope's identity. The REST surface doesn't
 * need this (the request's auth scope does the same job).
 */
@Singleton
class SlopCommerceScopes @Inject constructor(
    private val injector: com.google.inject.Injector,
) {

    private val element: Element by lazy {
        ElementSupplier.getElementLocal(SlopCommerceScopes::class.java).get()
    }

    /** The element's application id — the deployment attribute. */
    private fun applicationId(): String = AttrUnwrap.unwrap(
        element.getElementRecord().attributes()
            .getAttributeOptional("dev.slopbot.element.application.id").orElse(null)
    ) ?: ""

    /** Enter the user's scope and run the block with a freshly-constructed SlopCommerce. */
    fun <T> with(user: User, block: (SlopCommerce) -> T): T {
        val appId = applicationId()
        if (appId.isEmpty()) throw IllegalStateException(
            "dev.slopbot.element.application.id is not set on the deployment — the commerce surface cannot resolve the tenant's application")
        val app = Application()
        app.id = appId
        val profile = Profile()
        profile.user = user
        profile.application = app
        element.withScope().named("dev.getelements.elements.sdk.service")
            .with(SimpleAttributes(mapOf(
                User.USER_ATTRIBUTE to user,
                Profile.PROFILE_ATTRIBUTE to profile,
                Application.APPLICATION_ATTRIBUTE to app,
            )))
            .enter().use { return block(injector.getInstance(SlopCommerce::class.java)) }
    }
}
