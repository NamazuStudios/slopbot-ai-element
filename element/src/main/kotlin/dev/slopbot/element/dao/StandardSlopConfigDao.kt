package dev.slopbot.element.dao

import dev.slopbot.element.model.SlopConfigDoc
import dev.slopbot.element.spi.SlopbotDatabase
import dev.morphia.query.filters.Filters
import jakarta.inject.Inject
import jakarta.inject.Singleton

@Singleton
class StandardSlopConfigDao @Inject constructor(
    private val database: SlopbotDatabase,
) : SlopConfigDao {

    private val datastore get() = database.datastore

    override fun find(): SlopConfigDoc? =
        datastore.find(SlopConfigDoc::class.java).filter(Filters.eq("id", "singleton")).first()

    override fun put(doc: SlopConfigDoc): SlopConfigDoc {
        datastore.save(doc)
        return doc
    }
}
