package dev.slopbot.element.model

import dev.morphia.annotations.Embedded


/**
 * Metadata block carried by slops and assets. Searchable via the MetadataSpec.
 */
@Embedded
class Metadata(
    var short: String? = null,
    var author: String? = null,
    var summary: String? = null,
    var controls: String? = null,
    var moderationLevel: String? = null,
    var originalFilename: String? = null,
    /** The ORIGINAL build prompt (the streamer's authored input that produced
     *  this slop) — captured at creation from the live build brief. Displayed
     *  in the pane's informational readout; never a secret. */
    var prompt: String? = null,
)
