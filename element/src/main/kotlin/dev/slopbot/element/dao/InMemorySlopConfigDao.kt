package dev.slopbot.element.dao

import dev.slopbot.element.model.SlopConfigDoc

/** The in-memory config store — the tests and the no-persistence secondary constructor. */
class InMemorySlopConfigDao : SlopConfigDao {
    private var doc: SlopConfigDoc? = null
    override fun find(): SlopConfigDoc? = doc
    override fun put(d: SlopConfigDoc): SlopConfigDoc { doc = d; return d }
}
