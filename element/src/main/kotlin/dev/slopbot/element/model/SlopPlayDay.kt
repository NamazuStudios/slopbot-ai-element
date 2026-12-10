package dev.slopbot.element.model

import dev.morphia.annotations.Entity
import dev.morphia.annotations.Field
import dev.morphia.annotations.Id
import dev.morphia.annotations.Index
import dev.morphia.annotations.Indexes
import org.bson.types.ObjectId

/**
 * The daily qualified-play rollup — one document per (slop, day). The rolling
 * windows (`qualifiedPlays7d` / `qualifiedPlays30d`) and the public gallery's
 * "Current popular" sort read these rollups; ranking never scans the raw
 * [SlopPlay] events.
 */
@Entity("slop_play_days")
@Indexes(Index(fields = [Field("slopId"), Field("day")], options = dev.morphia.annotations.IndexOptions(unique = true)))
class SlopPlayDay {
    @Id
    var id: ObjectId = ObjectId()

    var slopId: String = ""

    /** The local day, `yyyy-MM-dd`. */
    var day: String = ""

    /** The day's qualified plays. */
    var qualified: Long = 0
}
