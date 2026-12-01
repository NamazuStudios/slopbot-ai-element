package dev.slopbot.element.model

import dev.morphia.annotations.Entity
import dev.morphia.annotations.Id

/**
 * The persisted config state (the singleton doc). The reference's slop.json
 * — in the ELM it lives in the element's own database: the config surface
 * loads it at first use and saves on every configure. Without it every
 * element reload wiped the settings back to defaults (seen live).
 */
@Entity("slop_config")
class SlopConfigDoc {
    @Id
    var id: String = "singleton"

    var state: Map<String, Any?> = emptyMap()
}
