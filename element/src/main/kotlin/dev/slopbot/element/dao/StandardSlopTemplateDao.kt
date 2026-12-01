package dev.slopbot.element.dao

import dev.slopbot.element.model.SlopTemplate
import dev.slopbot.element.spi.SlopbotDatabase
import dev.morphia.query.filters.Filters
import jakarta.inject.Inject
import jakarta.inject.Singleton

@Singleton
class StandardSlopTemplateDao @Inject constructor(
    private val database: SlopbotDatabase,
) : SlopTemplateDao {

    private val datastore get() = database.datastore

    override fun findByStreamer(streamer: String): List<SlopTemplate> =
        datastore.find(SlopTemplate::class.java)
            .filter(Filters.eq("streamer", streamer.lowercase()))
            .toList()
            .sortedByDescending { it.updatedAt }

    override fun find(streamer: String, name: String): SlopTemplate? =
        datastore.find(SlopTemplate::class.java)
            .filter(
                Filters.eq("streamer", streamer.lowercase()),
                Filters.eq("name", name),
            )
            .first()

    override fun put(template: SlopTemplate): SlopTemplate {
        datastore.save(template)
        return template
    }

    override fun delete(streamer: String, name: String) {
        datastore.find(SlopTemplate::class.java)
            .filter(
                Filters.eq("streamer", streamer.lowercase()),
                Filters.eq("name", name),
            )
            .delete()
    }
}
