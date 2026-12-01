package dev.slopbot.element.model

import dev.morphia.annotations.Entity
import dev.morphia.annotations.Id
import dev.morphia.annotations.Indexed
import org.bson.types.ObjectId

/**
 * A workshop TEMPLATE (was "draft" — the designer's rename): the saved
 * prompt + the per-build overrides, loadable from a list. Per-streamer.
 */
@Entity("slop_template")
class SlopTemplate {
    @Id
    var id: ObjectId = ObjectId()

    /** The owning streamer (the tenant). */
    @Indexed
    var streamer: String = ""

    /** The template's name (unique per streamer). */
    var name: String = ""

    var prompt: String = ""

    /** The workshop's per-build overrides (moderationLevel/model/agentNotes/maxSeconds). */
    var overrides: Map<String, Any?> = emptyMap()

    var createdAt: Long = 0
    var updatedAt: Long = 0
}
