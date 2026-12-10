package dev.slopbot.element.model

import dev.morphia.annotations.Entity
import dev.morphia.annotations.Field
import dev.morphia.annotations.Id
import dev.morphia.annotations.Index
import dev.morphia.annotations.Indexes
import org.bson.types.ObjectId

/**
 * A channel's use of a PUBLIC slop — the **trigger assignment** that replaces
 * imports (the public-slops design, GREENLIT 2026-12-10). A public slop plays
 * on another channel ONLY through the triggers saved here: no copy, no alias,
 * no manual play, no `!slop` hit. One binding per (channel, slop) — no variants.
 *
 * Pass 1 lands the schema; pass 3 wires the DAO, the routes, and dispatch.
 */
@Entity("slop_bindings")
@Indexes(
    Index(fields = [Field("channel"), Field("slopId")], options = dev.morphia.annotations.IndexOptions(unique = true)),
    Index(fields = [Field("channel"), Field("enabled")]),
    Index(fields = [Field("slopId"), Field("enabled")]),
)
class SlopBinding {
    @Id
    var id: ObjectId = ObjectId()

    /** The using channel — the streamer's login. */
    var channel: String = ""

    /** The public slop's record id (hex). */
    var slopId: String = ""

    /** The slop's unique name — the route key. */
    var slopName: String = ""

    /** Saved to the streamer's list without triggers — it can never play. */
    var bookmarked: Boolean = false

    /** The streamer's OWN trigger list for this slop on this channel
     *  (`source = "streamer"` — always authoritative). */
    var triggers: MutableList<Trigger> = mutableListOf()

    /** The per-assignment cooldown, isolated to this channel (0–86400). */
    var cooldownSeconds: Int = 0

    var enabled: Boolean = true

    var createdAt: Long = 0

    var updatedAt: Long = 0
}
