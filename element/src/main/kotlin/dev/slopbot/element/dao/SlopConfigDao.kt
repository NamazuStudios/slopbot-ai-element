package dev.slopbot.element.dao

import dev.slopbot.element.model.SlopConfigDoc

/** The config surface's persistence (the singleton doc). */
interface SlopConfigDao {
    fun find(): SlopConfigDoc?
    fun put(doc: SlopConfigDoc): SlopConfigDoc
}
