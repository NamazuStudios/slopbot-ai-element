package dev.slopbot.element.spi

import dev.getelements.elements.sdk.dao.EntityRegistry
import dev.getelements.elements.sdk.annotation.ElementServiceExport
import dev.getelements.elements.sdk.annotation.ElementServiceImplementation
import dev.slopbot.element.model.Slop
import dev.slopbot.element.model.SlopAsset
import dev.slopbot.element.model.SlopAudit
import dev.slopbot.element.model.SlopPlan
import dev.slopbot.element.model.SlopTemplate
import dev.slopbot.element.dao.SlopModification

/**
 * Declares this element's MongoDB entity classes to the platform — the
 * pre-registration that makes the element-owned Morphia entities resolvable
 * (the reference's `slops` / `slopAssets` / `slop_audit` / `slop_mod_history`
 * collections, all in the shared `slopbot` database).
 */
@ElementServiceImplementation
@ElementServiceExport(EntityRegistry::class)
class SlopbotEntityRegistry : EntityRegistry {

    override fun entityClasses(): List<Class<*>> = listOf(
        Slop::class.java,
        SlopAsset::class.java,
        SlopAudit::class.java,
        SlopModification::class.java,
        SlopPlan::class.java,
        SlopTemplate::class.java,
        dev.slopbot.element.model.SlopConfigDoc::class.java,
        // The public-slops design (pass 1): the credit trail, its rollups, and
        // the trigger-assignment schema (bindings are wired in pass 3).
        dev.slopbot.element.model.SlopPlay::class.java,
        dev.slopbot.element.model.SlopPlayDay::class.java,
        dev.slopbot.element.model.SlopBinding::class.java,
        // The slop-reactions design (GREENLIT 2026-12-10, pass 1): one
        // document per (user, slop), unique on (slopId, userId).
        dev.slopbot.element.model.SlopReaction::class.java,
    )
}
